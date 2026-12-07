(ns nido.core.turn
  "The Turn: one bounded stretch of agent work, and the executor port it runs through.

   An executor is a map of these functions, and nothing above this namespace names a provider:
     :launch    (fn [run] -> {:argv [...] :env {...} :files {abs-path content}})
                what to start for `run`; `run` is {:turn-dir :run-dir :run :spec :resolution
                :resolved-call}, and a run past the first resumes the turn with :resolution
     :outcome   (fn [run-dir] -> outcome or nil)
                the one outcome a finished run's output carries, or nil when it carries none
     :settled?  optional (fn [run-dir] -> bool)
                whether the run's output is at rest at a final answer, with nothing it waits for
   An outcome is {:outcome :completed|:asked|:failed|:cancelled ...}; an asked one carries
   :call {:id ...}. `outcome` is where executor output is parsed: anything that is not one of
   the four is :failed.

   The runner starts what the store says should run, after the commit that says so:
     - a turn :running whose current run has no directory is launched, and only then
     - a turn the store cancelled (a hold's takeover, an operator ask concerning its unit) whose
       run still runs is cancelled
   and reports each run's end as a :record-outcome command keyed by workstream, turn and run, so
   a report the writer already holds is answered, not recorded twice.

   A run's directory is its handle: <root>/<ws>/<turn>/run-<n>, fixed by the store before launch,
   so a daemon that starts later can always find it. The run is started detached in a session of
   its own by a wrapper that holds the directory's lock for the run's whole life and writes its
   pid. Its end is an event: the process exit for a run this daemon started, and the lock coming
   free for one it took back. Nothing polls. The outcome reported for a run is kept there too, by
   name, so `run-facts` can say from the directory alone what a turn's runs did — which is also
   why this namespace loads under babashka, where a reader outside the core calls it.

   Take-back, at start, for each turn the store records running:
     - no run directory: the run never started, recorded :failed {:reason :never-started}
     - lock held: the run still runs; it is watched as if this daemon had started it
     - lock free: the run ended while no daemon held it, recorded with its output's outcome, or
       :failed with its actions unknown when the output carries none
   It starts nothing again.

   On Linux each run is started in a transient systemd scope of its own (`systemd-run --user
   --scope`) capped at `run-tasks-max` processes, so one run that storms is refused at its own cap
   and nothing beside it is. Where no user systemd manager answers, and on macOS, runs start as
   before, in the core's cgroup. The scope changes nothing else: the run is still the wrapper's pid,
   its lock and its directory, so it is watched, cancelled and taken back the same way.

   A run that failed while the host refused it resources — its err says so, its scope refused it a
   fork, or the cgroups the core is in refused one while it ran — is reported :failed
   {:reason :resource-exhausted}, as is a launch the host refused; the domain retries those later
   rather than counting them.

   Every run has a deadline (the spec's :deadline-ms, else the runner's default). A run past it is
   cancelled and recorded :cancelled {:reason :deadline}.

   A run that has given its final answer is ended, whatever it left running: an agent can hold its
   process open after it is done (a background watcher it never stopped). Every :check-ms the runner
   asks the executor's :settled? of each run whose output changed since it last asked, and ends one
   that has read settled for :settle-ms, whatever is still written to its output meanwhile. Its
   outcome is the one its output carries, as for any run that ends. A run that exits on its own is
   not cleaned up after: what outlives it was detached from it, and may be meant to (a session's
   services, started from a turn).

   Ending a run — at its deadline, by a cancel, or settled — kills it and everything it started,
   trying again while its process cannot be reached yet.
   A run still alive :kill-grace-ms after that is reported stuck, as a :record-stuck command, so
   that what cannot be ended reads as stuck and not as working; its outcome is still recorded when
   it does end."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [nido.core.domain :as d]
            [nido.platform.admission :as admission]
            [nido.platform.clutch :as clutch]
            [nido.platform.presence :as presence]
            [nido.platform.process :as proc])
  (:import [java.io File]
           [java.lang ProcessHandle]
           [java.net URLDecoder URLEncoder]
           [java.nio.channels FileChannel]
           [java.nio.charset StandardCharsets]
           [java.nio.file OpenOption StandardOpenOption]
           [java.util.concurrent LinkedBlockingQueue ScheduledExecutorService ScheduledThreadPoolExecutor TimeUnit]))

;; ── the port: what an outcome may be ─────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :any] :map]} parse-outcome
  "`x`, an executor's report, as one of the four outcomes; anything else is :failed, saying why."
  [x]
  (let [o (:outcome x)]
    (cond
      (and (= :asked o) (string? (get-in x [:call :id])))     (select-keys x [:outcome :call])
      (= :asked o)                                             {:outcome :failed :detail {:reason :ask-without-call}}
      (#{:completed :failed :cancelled} o)                     (select-keys x [:outcome :detail])
      :else {:outcome :failed :detail {:reason :not-an-outcome :reported (pr-str x)}})))

;; ── handles ──────────────────────────────────────────────────────────────────

(defn- path-part [s] (URLEncoder/encode (str s) StandardCharsets/UTF_8))

(def ^:private renamed-prefixes
  "The stream-key prefixes the stored history named in the old vocabulary, by today's
   (resources/nido/core/legacy-names.edn): a stream's directory made before the change is under
   the key it had then."
  (delay (into {} (map (fn [[old new]] [new old]))
               (:stream-prefixes (edn/read-string (slurp (io/resource "nido/core/legacy-names.edn")))))))

(defn ^{:malli/schema [:=> [:cat :string :string :string] :string]} turn-dir
  "The directory of Job `turn` of the stream keyed `stream` — a workstream's or a UnitOfWork's with
   no workstream — under `root`: the one made under the key the stream had before the factory
   vocabulary when that one exists, else the one under `stream`."
  [root stream turn]
  (let [dir #(str (io/file root (path-part %) (path-part turn)))
        old (some (fn [[new old]] (when (str/starts-with? stream new) (str old (subs stream (count new)))))
                  @renamed-prefixes)]
    (if (and old (.exists (io/file (dir old)))) (dir old) (dir stream))))

(defn ^{:malli/schema [:=> [:cat :string :int] :string]} run-dir
  "The directory of run `n` of the turn whose directory is `tdir`: the run's handle."
  [tdir n]
  (str (io/file tdir (str "run-" n))))

(def ^:private wrapper
  "Becomes the run: a session of its own, so it outlives the daemon and a cancel reaches all of it;
   the run's lock, held for its whole life because a POSIX record lock survives exec and the
   descriptor is inheritable; its pid; then exec. Its stdout and stderr are the run's out and err.

   Given a refusals path (argv[3], empty for none) it forks the run instead of becoming it, waits,
   and writes there how many forks the cgroup it is in refused — the run's own scope, which goes
   when its last process does, so this is the one moment its count can still be read."
  (str "import fcntl,os,sys\n"
       "os.setsid()\n"
       "fd=os.open(sys.argv[1],os.O_RDWR|os.O_CREAT,0o644)\n"
       "fcntl.lockf(fd,fcntl.LOCK_EX|fcntl.LOCK_NB,1,0)\n"
       "os.set_inheritable(fd,True)\n"
       "open(sys.argv[2]+'.tmp','w').write(str(os.getpid()))\n"
       "os.rename(sys.argv[2]+'.tmp',sys.argv[2])\n"
       "if not sys.argv[3]: os.execvp(sys.argv[4],sys.argv[4:])\n"
       "c=os.fork()\n"
       "if c==0:\n"
       " try: os.execvp(sys.argv[4],sys.argv[4:])\n"
       " except BaseException as e: os.write(2,(str(e)+'\\n').encode()); os._exit(127)\n"
       "s=os.waitpid(c,0)[1]\n"
       "try:\n"
       " g=[l[3:].strip() for l in open('/proc/self/cgroup') if l.startswith('0::')][0]\n"
       " n=[int(l.split()[1]) for l in open('/sys/fs/cgroup'+g+'/pids.events') if l.startswith('max ')][0]\n"
       " open(sys.argv[3]+'.tmp','w').write(str(n))\n"
       " os.rename(sys.argv[3]+'.tmp',sys.argv[3])\n"
       "except Exception: pass\n"
       "e=os.waitstatus_to_exitcode(s)\n"
       "os._exit(e if e>=0 else 128-e)\n"))

(defn- lock-file [rdir] (io/file rdir "lock"))
(defn- pid-file [rdir] (io/file rdir "pid"))
(defn- launched-file [rdir] (io/file rdir "launched"))
(defn- waiting-file
  "Present while the run waits for memory, before its agent starts: the admission wrapper makes it
   as it starts waiting and removes it once admitted (`NIDO_ADMISSION_WAIT_FILE`)."
  [rdir] (io/file rdir "waiting-memory"))
(defn- refusals-file [rdir] (io/file rdir "pid-refusals"))
(defn- refusals-before-file
  "Where the forks refused at the core's cgroups just before the run's launch are kept, so that a
   daemon taking the run back counts from its launch, not from when it started watching."
  [rdir]
  (io/file rdir "pid-refusals-before"))
(defn- ended-by-file [rdir] (io/file rdir "ended-by"))
(defn- outcome-file
  "Where the outcome the runner reported for the run is kept, by name (`completed`, `asked`,
   `failed`, `cancelled`): what a reader of the directory alone can tell of how the run ended."
  [rdir]
  (io/file rdir "outcome"))
(defn- conversation-file
  "Where the executor keeps the conversation it runs a turn in, written at the turn's first run
   and resumed by every later one: the Claude executor's session id, the one turn executor there
   is."
  [tdir]
  (io/file tdir "claude-session-id"))

(declare report!)

(defn- read-kept
  "What run file `f` keeps, read by `parse` from its trimmed text, or nil when it keeps nothing or
   cannot be read: an unreadable file is one run's state unknown, never a failure of whatever
   reads it, so recovery and outcomes go on for that run and every other."
  [^File f parse]
  (when (.exists f)
    (try (some-> (slurp f) str/trim not-empty parse)
         (catch Throwable t (report! (str "reading " f) t) nil))))

(defn- ended-by
  "Why the runner ended run `k` ([ws turn run]) in `rdir` (`end-run!`), or nil when it did not end
   it: the reason it decided, held in `live` the moment it decides, else the one kept in the run's
   directory, which survives the daemon."
  [{:keys [live]} k rdir]
  (or (get-in @live [k :ended-by])
      (let [f (ended-by-file rdir)]
        (read-kept f keyword))))

(defn- run-number
  "The run number a run directory's name `run-<n>` carries, or nil for any other entry."
  [^File f]
  (when (.isDirectory f)
    (some-> (re-matches #"run-(\d+)" (.getName f)) second parse-long)))

(defn ^{:malli/schema [:=> [:cat :string :string :string]
                       [:map [:conversation [:maybe :string]]
                        [:runs [:vector [:map [:run :int] [:launched-ms [:maybe :int]]
                                         [:last-write-ms [:maybe :int]] [:asked? :boolean]]]]
                        [:unreadable [:vector [:map [:file :string] [:why :string]]]]]]}
  run-facts
  "Turn `turn` of the stream keyed `stream` — a workstream's or a trigger run's — under turns root
   `root`, as its directory holds it: the
   conversation the executor ran it in (nil where it kept none), and each run in run order — when
   it was launched, when its output was last written, and whether it ended asking. A run ended
   asking when the outcome kept for it is `asked`, or when a later run of the turn exists, since
   only an asked turn is resumed. Whatever the directory is known not to hold reads nil; a path in
   it that could not be looked at or does not read reads nil too and is named under :unreadable —
   its path in the turn's directory and why, \".\" for the directory itself when whether it exists
   cannot be told or it does not list — so a reader can say what it could not tell. It never
   throws."
  [root stream turn]
  (let [tdir (turn-dir root stream turn)
        bad (atom [])
        rel (fn [^File f] (let [r (str (.relativize (.toPath (io/file tdir)) (.toPath f)))] (if (= "" r) "." r)))
        failed! (fn [^File f t] (swap! bad conj {:file (rel f) :why (or (ex-message t) (.getSimpleName (class t)))}))
        ;; Only a path known not to exist reads as nothing (`presence`): one that could not be
        ;; looked at — a directory that does not list, an ancestor that denies search — hides
        ;; what it holds, and is named, never read as none.
        listed (let [d (io/file tdir)]
                 (try (if-not (presence/directory? d)
                        []
                        (or (.listFiles d)
                            (do (swap! bad conj {:file "." :why "the turn's directory does not list"}) [])))
                      (catch Throwable t (failed! d t) [])))
        nums (->> listed
                  (keep (fn [^File f]
                          (when-let [n (some-> (re-matches #"run-(\d+)" (.getName f)) second parse-long)]
                            (try (when (presence/directory? f) n) (catch Throwable t (failed! f t) nil)))))
                  sort vec)
        last-n (peek nums)
        mtime (fn [^File f]
                (try (when (presence/present? f)
                       (let [m (.lastModified f)]
                         (if (pos? m) m (throw (java.io.IOException. "its time does not read")))))
                     (catch Throwable t (failed! f t) nil)))
        kept (fn [^File f parse]
               (try (when (presence/present? f) (some-> (slurp f) str/trim not-empty parse))
                    (catch Throwable t (failed! f t) nil)))
        facts {:conversation (kept (conversation-file tdir) identity)
               :runs (mapv (fn [n]
                             (let [rdir (run-dir tdir n)]
                               {:run n
                                :launched-ms (kept (launched-file rdir) parse-long)
                                :last-write-ms (mtime (io/file rdir "out"))
                                :asked? (boolean (or (not= n last-n)
                                                     (= :asked (kept (outcome-file rdir) keyword))))}))
                           nums)}]
    (assoc facts :unreadable @bad)))

(defn- lock-free?
  "Whether no process holds the run's lock: true once the run has ended."
  [rdir]
  (with-open [ch (FileChannel/open (.toPath ^File (lock-file rdir))
                                   (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/WRITE]))]
    ;; An OverlappingFileLockException, caught as the IllegalStateException it is: babashka, which
    ;; loads this namespace for `run-facts`, has no class of that name. The channel is open for
    ;; writing, so no other IllegalStateException can come from this lock.
    (try (if-let [l (.tryLock ch 0 1 false)] (do (.release l) true) false)
         (catch IllegalStateException _ false))))

(defn- await-lock-free!
  "Block until the run holding `rdir`'s lock has ended."
  [rdir]
  (with-open [ch (FileChannel/open (.toPath ^File (lock-file rdir))
                                   (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/WRITE]))]
    (.release (.lock ch 0 1 false))))

(defn- run-pid [rdir]
  (read-kept (pid-file rdir) parse-long))

(defn- kill-run!
  "End the run in `rdir` and everything it started. Answers whether there was a process to end."
  [rdir]
  (if-let [ph (some-> (run-pid rdir) ProcessHandle/of (.orElse nil))]
    ;; The tree is read first and its root ended first, so no descendant is started past the kill.
    (let [ds (vec (iterator-seq (.iterator (.descendants ^ProcessHandle ph))))]
      (.destroyForcibly ^ProcessHandle ph)
      (doseq [^ProcessHandle c ds] (.destroyForcibly c))
      true)
    false))

;; ── resource exhaustion ──────────────────────────────────────────────────────

(def ^:private exhaustion-signature
  "What a process says when the host refused it a process or thread: errno 11 under its names, and
   the JVM's, Bun's and bash's words for it."
  #"EAGAIN|Resource temporarily unavailable|error: 11\b|errno 11\b|thread limit|pthread_create|unable to create native thread|fork: retry|Cannot fork")

(defn- ^{:malli/schema [:=> [:cat [:maybe :string]] :boolean]} exhaustion-message?
  "Whether `s`, a run's stderr or a launch error, says the host refused a process or thread."
  [s]
  (boolean (and s (re-find exhaustion-signature s))))

(defn- pids-events-max
  "The `max` count in `dir`'s `file` (pids.events or pids.events.local), or nil when there is none."
  [^File dir file]
  (let [f (io/file dir file)]
    (when (.exists f)
      (some #(some-> (re-find #"^max (\d+)" %) second parse-long) (str/split-lines (slurp f))))))

(defn- level-refusals
  "The forks refused at the cgroup `dir` by its own limit, counted once. A kernel with
   pids.events.local keeps pids.events hierarchical — a level's `max` there includes every refusal
   below it, a sibling run's scope's included — so the local count is the level's own; an older
   kernel has no local file, and its pids.events counts the forks refused inside the level alone."
  [^File dir]
  (if (.exists (io/file dir "pids.events.local"))
    (pids-events-max dir "pids.events.local")
    (pids-events-max dir "pids.events")))

(defn ^{:malli/schema [:=> [:cat :string :string] [:maybe :int]]} pid-refusals-above
  "How many forks the cgroup v2 pids controller has refused at the cgroup `cgroup` (a path as
   /proc/<pid>/cgroup names it) under the hierarchy mounted at `root`, and at each of its ancestors,
   each refusal counted at the one level whose limit refused it; nil when no level has a count.
   These are the limits a run in that cgroup or beside it under the same slices can be refused by.
   A refusal at a sibling's own cap — another run's scope — is not among them."
  [root cgroup]
  (let [root (io/file root)]
    (loop [^File dir (io/file root (str/replace cgroup #"^/+" "")), total nil]
      (let [total (if-let [n (level-refusals dir)] (+ (or total 0) n) total)]
        (if (or (= dir root) (nil? (.getParentFile dir)))
          total
          (recur (.getParentFile dir) total))))))

(defn- ^{:malli/schema [:=> [:cat] [:maybe :int]]} cgroup-pid-refusals
  "`pid-refusals-above` this process's cgroup; nil where there is no cgroup v2 (not Linux). It
   rising while a run ran says the host refused that run, or something beside it, a process: an
   unscoped run shares the core's service cgroup, and a scoped one the slices above it."
  []
  (try
    (when-let [line (some #(when (str/starts-with? % "0::") %)
                          (str/split-lines (slurp "/proc/self/cgroup")))]
      (pid-refusals-above "/sys/fs/cgroup" (subs line 3)))
    (catch Exception _ nil)))

(defn- run-err
  "The run's stderr, all of it: a refusal may come after any amount of output."
  [rdir]
  (let [f (io/file rdir "err")]
    (when (.exists f) (slurp f))))

(defn- run-refusals-before
  "The count `refusals-before-file` kept for the run in `rdir`, or nil when none was kept."
  [rdir]
  (let [f (refusals-before-file rdir)]
    (when (.exists f) (some-> (slurp f) str/trim parse-long))))

(defn- refusal-excerpt
  "The lines of `err` that carry the refusal signature, at most 2000 characters of them: what a
   reader of the outcome needs, without carrying a whole stderr into the store."
  [err]
  (let [s (str/join "\n" (filter #(re-find exhaustion-signature %) (str/split-lines err)))]
    (subs s 0 (min 2000 (count s)))))

(defn- run-refusals
  "How many forks the run in `rdir` was refused at its own scope's cap, as its wrapper wrote it, or
   nil when it wrote none (an unscoped run) or none were refused."
  [rdir]
  (let [f (refusals-file rdir)]
    (when (.exists f)
      (some-> (slurp f) str/trim parse-long (#(when (pos? %) %))))))

(defn- refused-count
  "Forks refused while a run ran: what its own scope refused it, and what the cgroups the core is in
   refused from `before` to `after`; nil when neither moved."
  [own before after]
  (let [shared (when (and before after (> after before)) (- after before))]
    (when (or own shared) (+ (or own 0) (or shared 0)))))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :string] [:maybe :int] :int] :map]} classify-exhaustion
  "`outcome`, a finished run's, as `:resource-exhausted` when it failed and the host refused it
   resources: its `err` says so, or `refused` forks were refused it while it ran — at its own
   scope's cap, or in the cgroups beside it. A run that completed or asked stays as it was, whatever
   the host did beside it. `now` is when it was seen, from which the conductor's backoff is counted."
  [outcome err refused now]
  (let [refused (when (and refused (pos? refused)) refused)]
    (if (and (= :failed (:outcome outcome))
             (or refused (exhaustion-message? err)))
      (cond-> (assoc outcome :detail (cond-> {:reason :resource-exhausted :at now}
                                       (:detail outcome) (assoc :was (:detail outcome))
                                       refused           (assoc :pid-refusals refused)
                                       (exhaustion-message? err) (assoc :message (refusal-excerpt err)))))
      outcome)))

;; ── a scope per run ──────────────────────────────────────────────────────────

(def run-tasks-max
  "The processes and threads one run may hold at once, set as its own scope's `TasksMax`.

   Per run, so that a run which storms is refused at its own cap — recorded :resource-exhausted and
   retried — while every other run, and the core, go on forking. One cap on the core's service
   shared by every run is what failed on 2026-11-25: one storm at 96,330 refused the core and every
   seat beside it. 8,000 is far above what a working seat holds (an agent, its tool shells, and the
   threads of a JVM it starts), and far below the host's threads-max, so a few runs at their cap at
   once leave the host forking. The value is `nido.platform.process/run-limits`', which a headless
   agent's scope is placed under too."
  (:tasks-max proc/run-limits))

(def run-memory-max
  "The memory one run may hold, set as its own scope's MemoryMax beside `run-tasks-max`, with no
   swap. A run past it is killed whole by the kernel inside its scope, and nothing outside it is.
   12G against the clj-kondo jobs of 2026-11-27, with a run's own agent and shells at about 1-2 GB
   beside them: it kills the 13 and 18 GB ones and lets the 10 GB one through. The value is
   `nido.platform.process/run-limits`'."
  (:memory-max proc/run-limits))

(defn- stream-key-of
  "The stream key run directory `rdir` was made for: `turn-dir` names it, URL-encoded, two levels
   above the run; empty for a directory with no such ancestor."
  [rdir]
  (if-let [d (some-> (io/file rdir) .getParentFile .getParentFile)]
    (URLDecoder/decode (.getName d) StandardCharsets/UTF_8)
    ""))

(defn ^{:malli/schema [:=> [:cat [:maybe :map] :string :string :int] [:sequential :string]]} scope-argv
  "What to run in front of the wrapper so the run in `rdir` (turn `turn`, run `run`) is placed as a
   job (`nido.platform.process/place`) in a scope of its own, under `scope`'s `:tasks-max` and
   `:memory-max` (default `run-memory-max`), through the systemd-run its probe answered; empty
   without a scope. The scope is owned by {:kind :run :parts [<stream key> <turn> <run>]} and
   platform-process names it, so the run is read back from the scope's name alone. The command
   after it reaches the run verbatim: systemd-run otherwise expands `$NAME` and `$$` in it,
   rewriting any argument — an agent's prompt — that holds a `$`."
  [scope rdir turn run]
  (if-let [{:keys [systemd-run tasks-max memory-max]} scope]
    (proc/place :job {:systemd-run systemd-run :tasks-max tasks-max
                      :memory-max (or memory-max run-memory-max)}
                {:kind :run :parts [(stream-key-of rdir) (str turn) (str run)]})
    []))

(defn ^{:malli/schema [:=> [:cat [:maybe :string] :int [:? :string]] [:maybe :map]]} probe-scope
  "A scope for runs — {:systemd-run :tasks-max :memory-max} — when `systemd-run` (a path, or nil
   for none on PATH) can place a job under a user systemd manager; nil when it cannot, and runs
   start as they did before scopes: in the core's own cgroup, under its limits. Asked once, by
   placing a job that runs `true` with every property a run's scope is started with
   (`nido.platform.process/placement-available?`), since a binary on PATH proves no manager
   answers, and a systemd too old to take one starts runs unscoped rather than failing each."
  ([systemd-run tasks-max] (probe-scope systemd-run tasks-max run-memory-max))
  ([systemd-run tasks-max memory-max]
   (when (proc/placement-available? systemd-run {:tasks-max tasks-max :memory-max memory-max})
     {:systemd-run systemd-run :tasks-max tasks-max :memory-max memory-max})))

(defn- default-scope
  "A scope per run on Linux, where a user systemd manager can give one; nil elsewhere (macOS keeps
   every run in the core's own process group)."
  []
  (probe-scope (proc/host-systemd-run) run-tasks-max))

;; ── the runner ───────────────────────────────────────────────────────────────

(defn- report! [what ^Throwable t]
  (binding [*out* *err*] (println "nido.core.turn:" what "-" (.getMessage t))))

(defn- outcome-key [ws turn run] (str "outcome/" ws "/" turn "/" run))

(defn- submit-stuck!
  "Report that run [ws turn run], which the runner ended because of `why`, is still alive."
  [{:keys [submit]} ws turn run why]
  (submit {:key (str "stuck/" ws "/" turn "/" run) :ws ws
           :command {:command :record-stuck :job turn :attempt run :reason why}}))

(defn- watch-waiting!
  "While run [ws turn run] lives, tell the core whenever it starts or stops waiting for memory —
   whether the admission wrapper's file in `rdir` is there — so a surface reads a waiting run as
   waiting, not as an agent working. One command per change, keyed by the run and the change,
   counted from `committed`, whether the store already reads the run as waiting: a wait that ended
   while no daemon watched is told on the first look."
  [{:keys [live submit ^ScheduledExecutorService timer]} ws turn run rdir committed]
  (let [k        [ws turn run]
        told     (atom (boolean committed))
        task     (promise)
        check    (fn []
                   (try
                     (if-not (contains? @live k)
                       (some-> (deref task 0 nil) (.cancel false))
                       (let [now (.exists (waiting-file rdir))]
                         (when (not= now @told)
                           (reset! told now)
                           (submit {:key (str "waiting/" ws "/" turn "/" run "/" (if now "on" "off")) :ws ws
                                    :command {:command :record-waiting :job turn :attempt run :waiting? now}}))))
                     (catch Throwable t (report! (str "watching " rdir " wait for memory") t))))]
    (deliver task (.scheduleWithFixedDelay timer ^Runnable check 500 2000 TimeUnit/MILLISECONDS))))

(defn- keep-outcome!
  "Keep `outcome`'s name in run [ws turn run]'s directory, when it has one, for a reader of the
   directory alone (`run-facts`). Never stops the report: a run whose kept outcome is lost reads
   only as not asked."
  [root ws turn run outcome]
  (try (let [rdir (run-dir (turn-dir root ws turn) run)]
         (when (and root (.isDirectory (io/file rdir)) (keyword? (:outcome outcome)))
           (spit (outcome-file rdir) (name (:outcome outcome)))))
       (catch Throwable t (report! (str "keeping the outcome of " ws " " turn " run " run) t))))

(defn- submit-outcome!
  [{:keys [submit root]} ws turn run outcome]
  (keep-outcome! root ws turn run outcome)
  (submit {:key (outcome-key ws turn run) :ws ws
           :command (merge {:command :record-outcome :job turn :attempt run} outcome)}))

(def ^:private stderr-tail-chars 1500)

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :string]]} stderr-tail
  "The last of what the run in `rdir` wrote to its stderr — its last lines, at most
   `stderr-tail-chars` — or nil when it wrote nothing. What a run that died says about why."
  [rdir]
  (let [f (io/file rdir "err")]
    (when (.exists f)
      (let [s (str/trim (try (slurp f) (catch Exception _ "")))]
        (when-not (str/blank? s)
          (let [lines (remove str/blank? (str/split-lines s))
                tail  (str/join "\n" (take-last 12 lines))]
            (if (> (count tail) stderr-tail-chars)
              (subs tail (- (count tail) stderr-tail-chars))
              tail)))))))

(defn- finished-outcome
  "The outcome of the run in `rdir`, which has ended: its output's, or :failed with its actions
   unknown when the output carries none — saying, under :stderr, the last its run wrote to stderr,
   which is the only word on why an agent that crashed died."
  [executor rdir]
  (if-let [o (try ((:outcome executor) rdir)
                  (catch Throwable t (report! (str "reading " rdir) t) nil))]
    (parse-outcome o)
    {:outcome :failed
     :detail (cond-> {:reason :ended-without-outcome}
               (stderr-tail rdir) (assoc :stderr (stderr-tail rdir)))
     :actions-unknown? true}))

(defn- ended-outcome
  "The outcome of run `k` in `rdir`, which has ended, by why the runner ended it (`ended-by`): a
   deadline cancels it, and otherwise it is its output's, read as :resource-exhausted when it
   failed and the host refused it (`classify-exhaustion`) — `refused` forks while it ran, or its
   err saying so — whether it exited on its own or the runner ended it."
  [runner executor k rdir refused]
  (case (ended-by runner k rdir)
    :deadline {:outcome :cancelled :detail {:reason :deadline}}
    (classify-exhaustion (finished-outcome executor rdir) (run-err rdir) refused
                         (System/currentTimeMillis))))

(defn- on-end!
  "The run [ws turn run] has ended: stop its deadline, and report its outcome."
  [{:keys [live refusals] :as runner} executor ws turn run rdir]
  (let [{:keys [deadline]} (get @live [ws turn run])
        before (or (run-refusals-before rdir) (get-in @live [[ws turn run] :refusals-before]))
        ;; Read while the run is still live, so a reason decided in memory is seen.
        outcome (ended-outcome runner executor [ws turn run] rdir
                               (refused-count (run-refusals rdir) before (refusals)))]
    (some-> deadline (.cancel false))
    (swap! live dissoc [ws turn run])
    (submit-outcome! runner ws turn run outcome)))

(defn- kill-until-delivered!
  "Kill live run `k` in `rdir` and everything it started. While no process can be reached — its
   pid not yet published — try again every :kill-retry-ms for as long as the run is live, so an
   end decided before the run could be reached still reaches it."
  [{:keys [live ^ScheduledExecutorService timer kill-retry-ms] :as runner} k rdir]
  (when (and (contains? @live k) (not (kill-run! rdir)))
    (.schedule timer ^Runnable (fn [] (try (kill-until-delivered! runner k rdir)
                                           (catch Throwable t (report! (str "ending " k) t))))
               (long kill-retry-ms) TimeUnit/MILLISECONDS)))

(defn- end-run!
  "End the live run [ws turn run] because of `why` (:deadline, :settled, or the reason the store
   cancelled it): kill it and everything it started, and report it stuck if it is still alive
   :kill-grace-ms later. Its outcome is reported when its process ends (`on-end!`). Ending a run
   already being ended does nothing."
  [{:keys [live ^ScheduledExecutorService timer kill-grace-ms] :as runner} ws turn run why]
  (let [k [ws turn run]
        [old _] (swap-vals! live #(if (and (contains? % k) (not (get-in % [k :ended-by])))
                                    (assoc-in % [k :ended-by] why)
                                    %))]
    (when (and (contains? old k) (not (get-in old [k :ended-by])))
      ;; Kept before the kill, so its exit reads it; a failure to keep it never spares the run.
      (try (spit (ended-by-file (get-in old [k :rdir])) (name why))
           (catch Throwable t (report! (str "keeping why " k " ended") t)))
      (kill-until-delivered! runner k (get-in old [k :rdir]))
      (.schedule timer ^Runnable (fn []
                                   (when (contains? @live k)
                                     (submit-stuck! runner ws turn run why)))
                 (long kill-grace-ms) TimeUnit/MILLISECONDS))))

(defn- watch!
  "Watch the run [ws turn run] in `rdir` until it ends, from `process` when this daemon started it,
   else from its lock; arm its deadline for what remains of `deadline-ms`. A run the runner had
   already ended (`ended-by`) is ended again for the same reason, so it is reported stuck while it
   lives on and its outcome is the one that reason gives. `waiting?` is whether the store reads the
   run as waiting for memory."
  [{:keys [live refusals ^ScheduledExecutorService timer] :as runner} executor ws turn run rdir ^Process process deadline-ms waiting?]
  (let [launched (or (read-kept (launched-file rdir) parse-long)
                     (System/currentTimeMillis))
        remaining (max 0 (- (+ launched deadline-ms) (System/currentTimeMillis)))]
    ;; Registered before its deadline is armed: a deadline already past fires at once, and ending a
    ;; run that is not registered does nothing. Refusals are counted from the count its launch kept
    ;; in its directory; :refusals-before stands in only for a run launched before that count was
    ;; kept.
    (swap! live assoc [ws turn run] {:rdir rdir :executor executor :refusals-before (refusals)})
    (some->> (ended-by runner [ws turn run] rdir) (end-run! runner ws turn run))
    (let [dl (.schedule timer ^Runnable (fn [] (end-run! runner ws turn run :deadline))
                        (long remaining) TimeUnit/MILLISECONDS)]
      (swap! live assoc-in [[ws turn run] :deadline] dl))
    ;; The deadline counts a run's wait for memory: it is armed from the launch, not the admission.
    (watch-waiting! runner ws turn run rdir waiting?)
    (doto (Thread. ^Runnable (fn []
                               (try (if process (.waitFor process) (await-lock-free! rdir))
                                    (on-end! runner executor ws turn run rdir)
                                    (catch Throwable t (report! (str "watching " rdir) t))))
                   (str "nido-turn-" turn "-" run))
      (.setDaemon true)
      (.start))))

(defn- executor-of
  "The executor turn `t` runs on: the one its spec names, else the runner's default."
  [{:keys [executors default-executor]} t]
  (get executors (or (get-in t [:spec :executor]) default-executor)))

(defn- with-paths
  "`spec` with each `{{path/<n>}}` in its instructions replaced by the path its `:paths` names
   under `n`. Those paths are whole values of the spec, which the store answers under the home
   reading it, so a turn adopt or split carried into another home before it ran is told that
   home's paths; the text itself is never rewritten where it is kept."
  [{:keys [paths] :as spec}]
  (if (and (seq paths) (string? (:instructions spec)))
    (update spec :instructions
            str/replace #"\{\{path/([^}]+)\}\}" (fn [[m n]] (or (some-> (get paths n) str) m)))
    spec))

(defn- launch!
  "Start run `run` of turn `t` of stream `ws`, run `run-id`'s stream when it is given. The run's
   directory is made first, so a directory that is absent proves the run was never started."
  [{:keys [root default-deadline-ms scope refusals] :as runner} ws t run-id]
  (let [{turn :id run :attempt} t
        run-stream? (some? run-id)
        ;; The spec is as the store answers it: what it names under the home it was committed
        ;; in is already resolved under this one (core-store), so launch! rebases nothing; the
        ;; paths it keeps whole are written into its instructions here (`with-paths`). A turn
        ;; whose text names its home's paths without keeping them is never carried before it
        ;; starts: adopt and split refuse while one waits.
        spec     (with-paths (:spec t))
        executor (executor-of runner t)
        tdir (turn-dir root ws turn)
        rdir (run-dir tdir run)]
    (if-not executor
      (submit-outcome! runner ws turn run {:outcome :failed :detail {:reason :no-such-executor
                                                                     :executor (:executor spec)}})
      (let [_ (.mkdirs (io/file rdir))
            launched (System/currentTimeMillis)
            deadline-ms (or (:deadline-ms spec) default-deadline-ms)
            {:keys [argv env files]} ((:launch executor) {:turn-dir tdir :run-dir rdir :run run :spec spec
                                                          :resolution (:resolution t)
                                                          :resolved-call (:resolved-call t)})]
        (doseq [[path content] files] (io/make-parents (io/file path)) (spit (io/file path) content))
        (spit (launched-file rdir) (str launched))
        (when-let [n (refusals)] (spit (refusals-before-file rdir) (str n)))
        (let [pb (doto (ProcessBuilder. ^java.util.List (-> (scope-argv scope rdir turn run)
                                                            (into ["python3" "-c" wrapper
                                                                   (str (lock-file rdir)) (str (pid-file rdir))
                                                                   (if scope (str (refusals-file rdir)) "")])
                                                            ;; the agent waits for memory here, inside its run
                                                            (into ((:admit runner) (vec argv)))))
                   (.directory (io/file (or (:cwd spec) tdir)))
                   (.redirectInput (java.lang.ProcessBuilder$Redirect/from (io/file "/dev/null")))
                   (.redirectOutput (io/file rdir "out"))
                   (.redirectError (io/file rdir "err")))
              ;; Which turn this is, for what runs inside it — a commit gate judging a person's
              ;; act — whatever the executor: no executor needs to know to say it. A run's turn is
              ;; told its run, never a workstream: it has none to write to. NIDO_CORE_DEADLINE is
              ;; the epoch millisecond the run is ended at, so work inside it (a review loop) can
              ;; end on its own terms before then rather than be killed mid-step. And the clutch
              ;; this core acts for (`clutch/child-env`): the run works in a worktree outside the
              ;; home, so a nido verb under it would otherwise resolve no clutch from its cwd.
              _ (.putAll (.environment pb) (update-keys (merge env (clutch/child-env)
                                                               (cond-> {(if run-stream? "NIDO_CORE_RUN" "NIDO_CORE_WS") ws
                                                                        "NIDO_CORE_TURN" (:id t)
                                                                        "NIDO_CORE_DEADLINE" (str (+ launched deadline-ms))
                                                                        "NIDO_ADMISSION_WAIT_FILE" (str (waiting-file rdir))}
                                                                 (:unit t) (assoc "NIDO_CORE_UNIT" (:unit t))))
                                                        str))
              ;; A start the host refuses — the core's own fork, under the same limit as every
              ;; run — is that run's outcome. Unreported, the turn would stay running with a
              ;; directory, which nothing launches again, until the core restarted.
              p (try (.start pb)
                     (catch java.io.IOException e
                       (submit-outcome! runner ws (:id t) run
                                        (classify-exhaustion
                                         {:outcome :failed :detail {:reason :launch-failed :message (.getMessage e)}}
                                         (.getMessage e)
                                         (refused-count nil (run-refusals-before rdir) (refusals))
                                         (System/currentTimeMillis)))
                       nil))]
          (when p
            (watch! runner executor ws (:id t) run rdir p deadline-ms false)))))))

(defn- converge!
  "Start or cancel what workstream `ws`'s committed `state` says, that this runner has not."
  [{:keys [root live] :as runner} ws state]
  (doseq [t (vals (:jobs state))
          :let [rdir (run-dir (turn-dir root ws (:id t)) (or (:attempt t) 1))]]
    (cond
      (and (= :running (:status t)) (d/attempt-awaited? t) (not (.exists (io/file rdir))))
      (launch! runner ws t (:id (:unit-of-work state)))

      (and (= :cancelled (:status t)) (:ended-by t) (contains? @live [ws (:id t) (:attempt t)]))
      (end-run! runner ws (:id t) (:attempt t) (:ended-by t)))))

(defn- settle!
  "End every live run that has given its final answer: its executor has read it settled at every
   check for :settle-ms. The window runs from the first settled reading, not from the output's last
   change, so a child still writing to the run's output after the answer cannot hold it open.
   Output is read again only once it changes."
  [{:keys [live settle-ms] :as runner}]
  (let [now (System/currentTimeMillis)]
    (doseq [[[ws turn run :as k] {:keys [rdir executor ended-by read-at settled-since]}] @live
            :let [settled? (:settled? executor)
                  out (io/file rdir "out")
                  modified (.lastModified out)]
            :when (and settled? (not ended-by) (.exists out))]
      (let [since (if (= read-at modified)
                    settled-since
                    (when (try (settled? rdir) (catch Throwable t (report! (str "settling " rdir) t) false))
                      (or settled-since now)))]
        (if (and since (<= settle-ms (- now since)))
          (end-run! runner ws turn run :settled)
          (swap! live #(cond-> % (contains? % k)
                         (update k assoc :read-at modified :settled-since since))))))))

(defn ^{:malli/schema [:=> [:cat :map] :map]} start
  "Start a runner. Options:
     :root                 directory the turns' runs live under
     :executors            {executor-kw executor}
     :default-executor     the executor-kw a turn whose spec names none runs on
     :submit               (fn [envelope]) a command to the writer (`nido.core.writer/submit!`)
     :default-deadline-ms  a run's deadline when its spec names none (default 2 hours)
     :refusals             (fn [] -> int or nil) forks the host has refused so far
                           (default `cgroup-pid-refusals`); a failed run during which it rose is
                           reported :resource-exhausted
     :scope                {:systemd-run path :tasks-max n :memory-max size} to place each run as a
                           job in a transient scope of its own under those caps, or nil to start
                           runs in the core's cgroup;
                           absent, `probe-scope` with `run-tasks-max` on Linux, nil elsewhere
     :settle-ms            how long a run reads settled before it is ended
                           (default 2 minutes)
     :check-ms             how often runs are checked for that (default 15 seconds)
     :kill-grace-ms        how long a run the runner ended may live on before it is reported
                           stuck (default 30 seconds)
     :kill-retry-ms        how often a run being ended is tried again while no process of it can
                           be reached yet (default 200 ms)
     :admit                (fn [argv] -> argv) what a run's argv is launched through so it waits
                           for memory inside itself (default: platform-admission's wrap-command
                           with the agent-run kind)
   Feed it committed changes with `changed!`; take back what a previous daemon left with
   `take-back!`."
  [{:keys [root executors default-executor submit default-deadline-ms refusals settle-ms check-ms kill-grace-ms kill-retry-ms admit]
    :as opts
    :or {default-deadline-ms (* 2 60 60 1000) refusals cgroup-pid-refusals
         settle-ms (* 2 60 1000) check-ms 15000 kill-grace-ms 30000 kill-retry-ms 200
         admit #(admission/wrap-command :agent-run %)}}]
  (let [runner {:root root :executors executors :default-executor default-executor :submit submit :admit admit
                :default-deadline-ms default-deadline-ms
                :refusals refusals
                :scope (if (contains? opts :scope)
                         (:scope opts)
                         (let [sc (default-scope)]
                           (binding [*out* *err*]
                             (println "nido.core.turn:" (if sc
                                                          (str "each run starts as a job in a scope of its own, TasksMax=" (:tasks-max sc)
                                                               " MemoryMax=" (:memory-max sc))
                                                          "no user systemd scope; runs start in the core's cgroup")))
                           sc))
                :settle-ms settle-ms :kill-grace-ms kill-grace-ms :kill-retry-ms kill-retry-ms
                :live (atom {})
                :queue (LinkedBlockingQueue.)
                :timer (doto (ScheduledThreadPoolExecutor.
                              1 (reify java.util.concurrent.ThreadFactory
                                  (newThread [_ r] (doto (Thread. r "nido-turn-deadlines") (.setDaemon true)))))
                         (.setRemoveOnCancelPolicy true))}
        t (doto (Thread. ^Runnable (fn []
                                     (loop []
                                       (let [x (.take ^LinkedBlockingQueue (:queue runner))]
                                         (when-not (= ::stop x)
                                           (doseq [{:keys [ws state]} x]
                                             (try (converge! runner ws state)
                                                  (catch Throwable e (report! (str "converging " ws) e))))
                                           (recur)))))
                         "nido-turn-runner")
            (.setDaemon true) (.start))]
    (.scheduleWithFixedDelay ^ScheduledExecutorService (:timer runner)
                             ^Runnable (fn [] (try (settle! runner)
                                                   (catch Throwable e (report! "settling" e))))
                             (long check-ms) (long check-ms) TimeUnit/MILLISECONDS)
    (assoc runner :thread t)))

(defn ^{:malli/schema [:=> [:cat :map [:sequential :map]] :nil]} changed!
  "Hand the runner a commit's changes [{:ws :state} ...]. Never blocks: the runner converges on
   them on its own thread, so this may be the writer's publish."
  [runner changes]
  (.put ^LinkedBlockingQueue (:queue runner) (vec changes))
  nil)

(defn ^{:malli/schema [:=> [:cat :map :string :map] :nil]} take-back!
  "Take back every turn of workstream `ws`'s committed `state` whose run the core awaits
   (`d/attempt-awaited?`), as a starting daemon does: watch a run that still runs, report one that
   ended while no daemon held it, and report a run that never started as failed. A run of a turn
   the store cancelled that still runs is watched and ended again. Starts nothing."
  [{:keys [root default-deadline-ms] :as runner} ws state]
  (doseq [t (vals (:jobs state))
          :when (d/attempt-awaited? t)
          :let [{turn :id run :attempt} t
                rdir (run-dir (turn-dir root ws turn) run)
                executor (executor-of runner t)]]
    ;; Each run on its own: what one run's directory keeps going wrong is that run's, and every
    ;; other is still taken back.
    (try
     (cond
       (= :cancelled (:status t))
       (when (and executor (.exists (launched-file rdir)))
         (if (lock-free? rdir)
           ;; Its exit is recorded, which clears a stuck report.
           (submit-outcome! runner ws turn run (ended-outcome runner executor [ws turn run] rdir (run-refusals rdir)))
           (do (watch! runner executor ws turn run rdir nil (or (get-in t [:spec :deadline-ms]) default-deadline-ms)
                   (= run (:waiting-memory t)))
               (end-run! runner ws turn run (:ended-by t)))))

       (or (nil? executor) (not (.exists (launched-file rdir))))
       ;; The directory is claimed first, so no change converged before this outcome commits can
       ;; start the run after all.
       (do (.mkdirs (io/file rdir))
           (submit-outcome! runner ws turn run {:outcome :failed :detail {:reason :never-started}}))

       ;; Ended while no daemon held it: nothing counted the core's cgroups at its end, so only its
       ;; err and its own scope's count can say the host refused it.
       (lock-free? rdir)
       (submit-outcome! runner ws turn run (ended-outcome runner executor [ws turn run] rdir (run-refusals rdir)))

       :else
       (watch! runner executor ws turn run rdir nil (or (get-in t [:spec :deadline-ms]) default-deadline-ms)
               (= run (:waiting-memory t))))
     (catch Throwable e (report! (str "taking back " ws " " turn " run " run) e))))
  nil)

(defn ^{:malli/schema [:=> [:cat :string] [:vector :int]]} live-run-pids
  "The wrapper pids of every run under `root` still live — its lock held — as the core's start
   sweep reads them to spare each run's processes: the wrapper and its descendants. A run whose
   directory keeps no lock or pid, or whose lock is free, has none to spare."
  [root]
  (vec (for [^File wd (or (.listFiles (io/file root)) [])
             ^File td (or (.listFiles wd) [])
             ^File rd (or (.listFiles td) [])
             :when (and (.isDirectory rd) (str/starts-with? (.getName rd) "run-")
                        (.exists (lock-file rd)) (.exists (pid-file rd)))
             :let [pid (run-pid rd)]
             :when (and pid (not (try (lock-free? rd) (catch Exception _ true))))]
         pid)))

(defn ^{:malli/schema [:=> [:cat :map] :nil]} stop!
  "Stop converging. Runs keep running; the daemon that starts next takes them back."
  [runner]
  (.put ^LinkedBlockingQueue (:queue runner) ::stop)
  (.shutdownNow ^ScheduledExecutorService (:timer runner))
  nil)
