(ns nido.platform.launch
  "Starts processes, and nothing else in nido does (the factory design, ws-20261205-0d3cbd). Every
   process it starts sits on two independent axes, and each entry point is one point on them.

   WHOSE it is. A recorded Owner: the start asks first through the recorder port — `*recorder*`,
   which each process's composition root binds (the core daemon to its writer; the verb that sets
   up a clutch, and an upgrade and its restore, to a read of the store they open; every other
   process to the core client) — starts nothing on any answer but :committed, and places the
   process in that Owner's Enclosure (a bounded call in its caller's). Or, for the desk alone on a
   machine that holds no clutch, the desk's own lifetime, unrecorded and in no Enclosure. An
   unbound recorder answers :unreachable, so nothing starts unrecorded by omission.

   WHAT ENDS it. Its Launcher, awaiting it to one Outcome: a one-shot Attempt (`start-attempt!`,
   `await-outcome!`), given its run directory and watched against its start-to-close and
   heartbeat clocks, each counted from the Attempt's committed start, and — where its Enclosure's
   driver enforces caps by watchdog — sampled and ended past its memory cap. Its Session: a session
   service's Attempt (`start-service!`), awaited by none and watched against no clock. Its
   Enclosure, and its caller's process where the caller asks: an owned process that is no Job's
   Attempt (`start-owned!`), each standard stream kept by the wrapper, piped back to its caller or
   inherited. The desk's end: the tethered process `start-tethered!` starts. Its deadline: a
   bounded call (`call!`), run synchronously and ended with its own descendants at the deadline.

   Every process but a bounded call runs under one wrapper, which takes a session and process
   group of its own, writes its pid and when it launched, forks the program with its streams
   connected, forwards SIGTERM, SIGHUP and SIGINT to it, and once it ends writes its exit — on
   every way it ends but SIGKILL — and, on Linux, the forks its own cgroup refused it. A tethered
   process's wrapper, and an owned one's whose caller asks, also ends its program's group when the
   process that started it is gone. The wrapper carries its Enclosure's id in its argv, which is
   how a driver that reconstructs membership finds a group whose binaries hide their environment.

   HIDES the launch order on each pair of axes, the run directory protocol, the deadline,
   heartbeat and watchdog watch, the wrapper and its record, and the process API."
  (:require [babashka.process :as process]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [nido.platform.core :as core]
            [nido.platform.enclosure :as enclosure])
  (:import (java.io File)
           (java.lang ProcessBuilder$Redirect)
           (java.net URLDecoder URLEncoder)
           (java.nio.channels Channels FileChannel)
           (java.nio.charset StandardCharsets)
           (java.nio.file Files LinkOption NoSuchFileException OpenOption StandardOpenOption)
           (java.nio.file.attribute FileAttribute)
           (java.util Base64)
           (java.util.concurrent TimeUnit)))

(def ^:dynamic *recorder*
  "The recorder port, bound by each process's composition root: a map of
   :attempt — (fn [{:job :attempt :enclosure :bound}]) committing an Attempt's record — and
   :owner — (fn [owner]) answering whether an Owner is durable — each answering a Recorded. nil
   until bound, which every start reads as the core unreachable. A composition root may bind it to
   a delay of that map, made on first use."
  nil)

(def ^:dynamic *operator*
  "The operator port, bound by each composition root that starts an owned process for its clutch:
   (fn []) answering a fresh Enclosure of its clutch's operator — of class :operator, owned by the
   :operator Owner its clutch's core store records. nil until bound."
  nil)

(def ^:dynamic *enclosure*
  "The Enclosure this process runs in when it was started inside none, bound by its composition
   root — bb.edn's :init for a verb, the dashboard and the intake host, the core's -main for the
   core — to its clutch's operator Enclosure, or to a delay of it made on first use: every bounded
   call the process makes runs inside it [bounded-call-in-caller-enclosure], once the recorder
   port has answered its Owner durable, and is refused until it has [owned-before-it-exists] — but
   for the one call that sets its clutch's store up (`*bootstrapping*`). A process started
   inside an Enclosure — by this launcher, or by a bounded call made in one — runs in that one
   whatever this holds (`inherited-enclosure`). nil until bound, which a bounded call reads as no
   Enclosure: it refuses, unless the process is the desk on a machine that holds no clutch
   (`desk-unenclosed!`)."
  nil)

(def ^:dynamic *bootstrapping*
  "Whether this thread makes the one call that sets its clutch up — the store's `setup`, which opens
   the clutch's core store and records its operator (`nido.core.release/set-up!`), the first act of
   a verb that sets up a clutch, made while that store records no Owner to confirm. While true, the
   Enclosure the composition root bound (`*enclosure*`) authorizes that call with no durable-Owner
   answer; it still runs inside it, wrapped by its driver. Bound around that call alone: every call
   the verb makes after it asks the recorder port, which the record it wrote answers. It touches
   nothing else: an owned process, an Attempt and a hand-off still ask the recorder port
   [owned-before-it-exists]."
  false)

(def ^:private enclosure-var
  "The environment variable naming the Enclosure a process was started inside: every process this
   launcher starts in an Enclosure, and every bounded call, carries it, and what they start
   inherits it."
  "NIDO_ENCLOSURE")

(defonce ^:private desk-without-clutch
  ;; Whether this process declared itself the desk on a machine that holds no clutch.
  (atom false))

(defn ^{:malli/schema [:=> [:cat] :nil]}
  desk-unenclosed!
  "Declare this process the desk on a machine that holds no clutch, which runs in no Enclosure: a
   bounded call it makes then runs under its deadline alone [desk-owned-by-its-lifetime]. Offered
   to the desk alone, as `start-tethered!` is; a process started inside an Enclosure stays in it."
  []
  (reset! desk-without-clutch true)
  nil)

(defn ^{:malli/schema [:=> [:cat] :Enclosure]}
  operator-enclosure
  "Its clutch's operator Enclosure, as this process's composition root gives it (`*operator*`), for
   an owned process a person's verb, or the dashboard, starts past itself. Throws when no root
   bound one: such a process never starts in no Enclosure by omission."
  []
  (if-let [f *operator*]
    (f)
    (throw (ex-info "No operator port is bound in this process: an owned process starts only in its clutch's operator Enclosure"
                    {:reason :no-operator-port}))))

;; ── the wrapper ──────────────────────────────────────────────────────────────

(def ^:private wrapper-source
  "argv: <dir or empty> <flags k=v,…> <NIDO_ENCLOSURE=id> -- <program…>. Flags: lock, piddir,
   tether, refusals (0/1) and in, out, err (kept or other). Tethered, the program runs in a process
   group of its own, which the wrapper ends once its parent is gone — SIGTERM, then after a 5s
   grace SIGKILL — and outlives until no process of it is left."
  (str/join
   "\n"
   ["import fcntl,os,signal,sys,threading,time"
    "d=sys.argv[1]"
    "f=dict(kv.split('=',1) for kv in sys.argv[2].split(',') if kv)"
    "cmd=sys.argv[5:]"
    "parent=os.getppid()"
    "os.setsid()"
    "if d and f.get('piddir')=='1':"
    " d=os.path.join(d,str(os.getpid()))"
    " os.makedirs(d,exist_ok=True)"
    "def put(n,v):"
    " if not d: return"
    " t=os.path.join(d,n+'.tmp')"
    " with open(t,'w') as h: h.write(v)"
    " os.rename(t,os.path.join(d,n))"
    "if d and f.get('lock')=='1':"
    " lk=os.open(os.path.join(d,'lock'),os.O_RDWR|os.O_CREAT,0o644)"
    " fcntl.lockf(lk,fcntl.LOCK_EX|fcntl.LOCK_NB,1,0)"
    "put('pid',str(os.getpid()))"
    "put('launched',str(int(time.time()*1000)))"
    "p=None"
    "pending=[]"
    "def fwd(n,_):"
    " if p is None: pending.append(n); return"
    " try: os.kill(p,n)"
    " except OSError: pass"
    "for s in (signal.SIGTERM,signal.SIGHUP,signal.SIGINT): signal.signal(s,fwd)"
    "tethered=threading.Event()"
    "def alive(g):"
    " try: os.killpg(g,0); return True"
    " except OSError: return False"
    "def tether():"
    " while True:"
    "  time.sleep(1)"
    "  if os.getppid()!=parent:"
    "   tethered.set()"
    "   try: os.killpg(p,signal.SIGTERM)"
    "   except OSError: pass"
    "   end=time.time()+5"
    "   while time.time()<end and alive(p): time.sleep(0.1)"
    "   try: os.killpg(p,signal.SIGKILL)"
    "   except OSError: pass"
    "   while alive(p): time.sleep(0.1)"
    "   return"
    "def stream(fd,name,mode):"
    " if f.get(name)!='kept': return"
    " path=os.path.join(d,name) if d and name!='in' else os.devnull"
    " h=os.open(path,mode,0o644)"
    " os.dup2(h,fd)"
    "p=os.fork()"
    "if p==0:"
    " try:"
    "  for s in (signal.SIGTERM,signal.SIGHUP,signal.SIGINT): signal.signal(s,signal.SIG_DFL)"
    "  if f.get('tether')=='1': os.setpgid(0,0)"
    "  stream(0,'in',os.O_RDONLY)"
    "  stream(1,'out',os.O_WRONLY|os.O_CREAT|os.O_APPEND)"
    "  stream(2,'err',os.O_WRONLY|os.O_CREAT|os.O_APPEND)"
    "  os.execvp(cmd[0],cmd)"
    " except BaseException as e:"
    "  try: os.write(2,('could not start %r: %s\\n' % (cmd[0],e)).encode())"
    "  except BaseException: pass"
    "  os._exit(127)"
    "for n in pending:"
    " try: os.kill(p,n)"
    " except OSError: pass"
    "t=None"
    "if f.get('tether')=='1':"
    " try: os.setpgid(p,p)"
    " except OSError: pass"
    " t=threading.Thread(target=tether,daemon=True); t.start()"
    "while True:"
    " try: s=os.waitpid(p,0)[1]; break"
    " except InterruptedError: pass"
    "if t is not None and tethered.is_set(): t.join()"
    "e=os.waitstatus_to_exitcode(s)"
    "e=e if e>=0 else 128-e"
    "if f.get('refusals')=='1':"
    " try:"
    "  g=[l[3:].strip() for l in open('/proc/self/cgroup') if l.startswith('0::')][0]"
    "  n=[int(l.split()[1]) for l in open('/sys/fs/cgroup'+g+'/pids.events') if l.startswith('max ')][0]"
    "  put('pid-refusals',str(n))"
    " except Exception: pass"
    "put('exit',str(e))"
    "sys.exit(e)"]))

(def ^:private wrapper-argv-prefix
  ;; One line, so a process listing reads the wrapper as one row: the source travels base64-encoded.
  ["python3" "-c"
   (str "import base64;exec(base64.b64decode('"
        (.encodeToString (Base64/getEncoder) (.getBytes ^String wrapper-source StandardCharsets/UTF_8))
        "'))")])

(defn- wrapper-argv
  [dir flags enclosure-id argv]
  (-> wrapper-argv-prefix
      (conj (str dir)
            (str/join "," (map (fn [[k v]] (str (name k) "=" (if (keyword? v) (name v) v))) flags))
            (str "NIDO_ENCLOSURE=" (or enclosure-id ""))
            "--")
      (into argv)))

;; ── paths ────────────────────────────────────────────────────────────────────

(defn- part [s] (URLEncoder/encode (str s) StandardCharsets/UTF_8))

(defn- attempt-dir
  "The run directory of Attempt `n` of Job `job`: the Attempt's record, which this namespace alone
   reads and writes."
  ^File [job n]
  (io/file (core/nido-root) "launch" "jobs" (part job) (str "attempt-" n)))

(defn- owned-dir ^File [enclosure-id]
  (io/file (core/nido-root) "launch" "owned" (part enclosure-id)))

(defn- file-in ^File [dir name] (io/file dir name))

(defn- read-trimmed [^File f]
  (when (.exists f) (some-> (slurp f) str/trim not-empty)))

;; ── the host and this process ────────────────────────────────────────────────

(def ^:private host-name
  (delay (or (System/getenv "HOSTNAME")
             (try (.getHostName (java.net.InetAddress/getLocalHost)) (catch Exception _ nil))
             "localhost")))

(defn- self-launcher []
  (let [h (java.lang.ProcessHandle/current)]
    {:host @host-name
     :pid (.pid h)
     :process-started (or (some-> (.. h info startInstant (orElse nil)) .toEpochMilli) 0)}))

(defn ^{:malli/schema [:=> [:cat] [:map [:host :string] [:pid :int] [:process-started :int]]]}
  launcher
  "This process as a Launcher — its host, pid and when it started — as an Attempt's record binds
   it, for a Job's opener to record itself before any Attempt of the Job is recorded."
  []
  (self-launcher))

(defn- refusals-above
  "Forks the pids controller refused at cgroup `cgroup` (its path, as /proc/self/cgroup names it)
   of the hierarchy mounted at `root` and at each ancestor, each counted once, at the level whose
   limit refused it — its pids.events.local where the kernel keeps one, else pids.events; nil
   where no level keeps a count."
  [root cgroup]
  (let [root (io/file root)
        count-at (fn [^File dir]
                   (let [local (io/file dir "pids.events.local")
                         f     (if (.exists local) local (io/file dir "pids.events"))]
                     (when (.exists f)
                       (some #(some-> (re-find #"^max (\d+)" %) second parse-long)
                             (str/split-lines (slurp f))))))]
    (loop [^File dir (io/file root (str/replace cgroup #"^/+" "")), total nil]
      (let [total (if-let [n (count-at dir)] (+ (or total 0) n) total)]
        (if (or (= dir root) (nil? (.getParentFile dir)))
          total
          (recur (.getParentFile dir) total))))))

(defn- cgroup-pid-refusals
  "Forks the pids controller refused at this process's cgroup and each ancestor (`refusals-above`);
   nil where there is no cgroup v2 (not Linux)."
  []
  (try
    (when-let [line (some #(when (str/starts-with? % "0::") %)
                          ;; read as bytes: slurp's buffered stream throws on a /proc file under babashka
                          (str/split-lines
                           (String. (java.nio.file.Files/readAllBytes
                                     (java.nio.file.Paths/get "/proc/self/cgroup" (make-array String 0)))
                                    "UTF-8")))]
      (refusals-above "/sys/fs/cgroup" (subs line 3)))
    (catch Exception _ nil)))

;; ── starting ─────────────────────────────────────────────────────────────────

(defn- recorder-answer
  "What the recorder port answers for `op` called with `arg`: its Recorded, or :unreachable when no
   recorder is bound or it threw."
  [op arg]
  (if-let [f (get (let [r *recorder*] (if (delay? r) @r r)) op)]
    (try (or (f arg) {:recorded :unreachable :cause "the recorder answered nothing"})
         (catch Throwable t {:recorded :unreachable :cause (or (ex-message t) (str t))}))
    {:recorded :unreachable :cause "no recorder port is bound in this process"}))

(defn- redirect [mode]
  (case mode
    :pipe    ProcessBuilder$Redirect/PIPE
    :inherit ProcessBuilder$Redirect/INHERIT
    :kept    ProcessBuilder$Redirect/DISCARD))

(defn- start-dir
  "The directory a process started with no directory of its own runs in: the one this process was
   started in, entered again by its path — a child inheriting the directory itself would run in it
   even once it has been removed —, or the person's home directory where that path names none."
  ^File []
  (let [d (io/file (System/getProperty "user.dir"))]
    (if (.isDirectory d) d (io/file (System/getProperty "user.home")))))

(defn- spawn!
  "Start `argv` with `env` added (a nil value removing the variable), in `dir`, its streams per `streams` ({:in :out :err}); the
   Process, or {:host-refused why}."
  [argv env dir {:keys [in out err]}]
  (try
    (let [pb (ProcessBuilder. ^java.util.List (vec argv))]
      (.directory pb (if dir (io/file dir) (start-dir)))
      (let [e (.environment pb)]
        (doseq [[k v] env] (if (nil? v) (.remove e (str k)) (.put e (str k) (str v)))))
      (.redirectInput pb (cond (= :kept in)        (ProcessBuilder$Redirect/from (io/file "/dev/null"))
                               (instance? File in) (ProcessBuilder$Redirect/from ^File in)
                               :else               (redirect in)))
      (.redirectOutput pb ^ProcessBuilder$Redirect (redirect out))
      (.redirectError pb ^ProcessBuilder$Redirect (redirect err))
      (.start pb))
    (catch Exception e {:host-refused (or (ex-message e) (str e))})))

(defn- process-start-of
  "When the started Process `p` began, in epoch ms, or nil where the host will not say."
  [^Process p]
  (try (some-> p .toHandle .info .startInstant (.orElse nil) .toEpochMilli) (catch Exception _ nil)))

(defn- note-spawned!
  "Keep in run directory `dir` the pid the wrapper of the just started Process `p` runs as, and when:
   what tells it runs until it has kept its own (`wrapper-alive?`), which it does only once its
   driver and its interpreter are up."
  [^File dir ^Process p]
  (spit (file-in dir "spawned") (str (.pid p) " " (System/currentTimeMillis))))

(def ^:private live-attempts
  "The Process of every Attempt this process started and has not yet seen end, by [job n]."
  (atom {}))

(defn- start-recorded!
  "Start a Job's Attempt — one-shot (`awaited?`) or a session service's — in `enc`, once its record
   is committed, bound as `bound`."
  [{:keys [id attempt argv dir env timeouts stdin] :as job} enc bound awaited?]
  (let [rec (recorder-answer :attempt {:job id :attempt attempt :enclosure (:id enc) :bound bound})]
    (if-not (= :committed (:recorded rec))
      {:started false :refused :unrecorded
       :because (str "the core did not commit the Attempt's record: "
                     (or (some-> (:reason rec) name) (:cause rec) (pr-str rec)))}
      (let [rdir (attempt-dir id attempt)]
        (.mkdirs rdir)
        (spit (file-in rdir "spec.edn")
              (pr-str {:enclosure enc :timeouts (or timeouts {}) :started-at (:committed-at rec)}))
        (when awaited?
          (when-let [n (cgroup-pid-refusals)] (spit (file-in rdir "pid-refusals-before") (str n))))
        (let [wrapped (try (enclosure/wrap enc (wrapper-argv (str rdir)
                                                             {:lock (if awaited? 1 0) :piddir 0 :tether 0
                                                              :refusals 1 :in (if (string? stdin) :given :kept)
                                                              :out :kept :err :kept}
                                                             (:id enc) argv))
                           (catch Exception e {:failed (or (ex-message e) (str e))}))]
          (if-let [why (:failed wrapped)]
            {:started false :refused :enclosure-failed :because why}
            ;; Given a standard input, the wrapper reads it from the file kept beside the record.
            (let [in (if (string? stdin) (doto (file-in rdir "stdin") (spit stdin)) :kept)
                  p  (spawn! (:argv wrapped) (merge env {enclosure-var (:id enc)} (:env wrapped)) dir
                             {:in in :out :kept :err :kept})]
              (if-let [why (:host-refused p)]
                {:started false :refused :host-refused :because why}
                (let [^Process p p]
                  (note-spawned! rdir p)
                  (when awaited?
                    (swap! live-attempts assoc [id attempt] p)
                    ;; Said once its top process runs, so its Job's lease holds from now on while
                    ;; that process or its Enclosure lives — never past work that ended before the
                    ;; Enclosure was named its container. A recorder that keeps no lease answers
                    ;; nothing it is asked here; the Attempt has started either way.
                    (recorder-answer :began {:job id :attempt attempt :enclosure (:id enc)
                                             :process (cond-> {:pid (.pid p)}
                                                        (process-start-of p) (assoc :start (process-start-of p)))}))
                  {:started true :job id :attempt attempt :enclosure (:id enc)
                   :started-at (:committed-at rec)})))))))))

(defn ^{:malli/schema [:=> [:cat :map :map] :Started]}
  start-attempt!
  "Start a one-shot Job's admitted Attempt in its Enclosure once its record is durable, bound to the
   calling process as its Launcher; answers the Attempt's handle, or why nothing started. `job` is
   {:id :attempt :argv, optional :dir :env :timeouts :stdin}: its argv runs in :dir with :env added — a nil
   value removes the variable —, reading :stdin (a string, kept in its run directory) as its standard input where one is given,
   and :timeouts' :start-to-close and :heartbeat are the clocks `await-outcome!` watches."
  [job enclosure]
  (start-recorded! job enclosure {:launcher (self-launcher)} true))

(defn ^{:malli/schema [:=> [:cat :map :map] :Started]}
  start-service!
  "Start a session service Job's admitted Attempt in its Enclosure once its record is durable,
   bound to its Session (`job`'s :session), its program in the wrapper's foreground and never
   detached from it; answers its handle at once, or why nothing started. Nothing awaits it and no
   clock is armed on it; how it ended is `exit-of` its run directory, `kept-record`'s to read."
  [job enclosure]
  (start-recorded! job enclosure {:session (str (:session job))} false))

(def ^:private no-job-identity
  "The variables that tell a process which core Job it runs as (`nido.coordinator.agent`'s
   NIDO_CORE_JOB, _WS, _WORK), each removed: an owned process is no Job's Attempt, so it inherits
   none of its starter's, and a Job it opens is never filed under one it does not run as."
  {"NIDO_CORE_JOB" nil "NIDO_CORE_WS" nil "NIDO_CORE_WORK" nil})

(defn ^{:malli/schema [:=> [:cat :map [:sequential :string] :Streams [:enum :enclosure :caller]] :Spawned]}
  start-owned!
  "Start a process that is no Job's Attempt in `enclosure` once the recorder port answers that its
   Owner is durable, under the wrapper, its standard streams connected as `streams` says; it ends
   when it exits or its Enclosure is ended, and, when `ends` is :caller, also with its tree when
   the calling process ends. It inherits no Job identity of its starter's (`no-job-identity`).
   Answers its pid and the streams piped back to the caller — :in an
   OutputStream, :out and :err InputStreams — or why nothing started. Its record is kept under
   the launch directory by Enclosure and pid, which `exit-of` reads as \"<enclosure>/<pid>\"."
  [enclosure argv streams ends]
  (let [rec (recorder-answer :owner (:owner enclosure))]
    (case (:recorded rec)
      :refused     {:started false :refused :unowned
                    :because (str "the core does not hold the Enclosure's Owner: " (name (:reason rec)))}
      :unreachable {:started false :refused :unreachable :because (str (:cause rec))}
      :committed
      (let [dir     (owned-dir (:id enclosure))
            _       (.mkdirs dir)
            wrapped (try (enclosure/wrap enclosure
                                         (wrapper-argv (str dir)
                                                       {:lock 0 :piddir 1 :tether (if (= :caller ends) 1 0)
                                                        :refusals 0 :in (:in streams) :out (:out streams)
                                                        :err (:err streams)}
                                                       (:id enclosure) argv))
                         (catch Exception e {:failed (or (ex-message e) (str e))}))]
        (if-let [why (:failed wrapped)]
          {:started false :refused :enclosure-failed :because why}
          (let [p (spawn! (:argv wrapped) (merge no-job-identity {enclosure-var (:id enclosure)} (:env wrapped))
                          nil streams)]
            (if-let [why (:host-refused p)]
              {:started false :refused :host-refused :because why}
              (let [^Process p p]
                (cond-> {:started true :enclosure (:id enclosure) :pid (.pid p)}
                  (= :pipe (:in streams))  (assoc :in (.getOutputStream p))
                  (= :pipe (:out streams)) (assoc :out (.getInputStream p))
                  (= :pipe (:err streams)) (assoc :err (.getErrorStream p))))))))
      {:started false :refused :unreachable :because (str "the recorder answered " (pr-str rec))})))

(defn ^{:malli/schema [:=> [:cat [:sequential :string] :Streams] :Tethered]}
  start-tethered!
  "Start a process tied to the calling process's lifetime, with no recorder port asked and in no
   Enclosure, ended with its group when the caller ends; offered to the desk alone, on a machine
   that holds no clutch. A stream :kept here is discarded. Answers its pid and the streams piped
   back to the caller, or that the host refused to start it."
  [argv streams]
  (let [p (spawn! (wrapper-argv "" {:lock 0 :piddir 0 :tether 1 :refusals 0
                                    :in (:in streams) :out (:out streams) :err (:err streams)}
                                nil argv)
                  {enclosure-var nil} nil streams)]
    (if-let [why (:host-refused p)]
      {:started false :refused :host-refused :because why}
      (let [^Process p p]
        (cond-> {:started true :pid (.pid p)}
          (= :pipe (:in streams))  (assoc :in (.getOutputStream p))
          (= :pipe (:out streams)) (assoc :out (.getInputStream p))
          (= :pipe (:err streams)) (assoc :err (.getErrorStream p)))))))

(defn ^{:malli/schema [:=> [:cat [:maybe :string] [:maybe :map] [:sequential :string]] [:vector :string]]}
  argv-in
  "The argv that runs `argv` in directory `dir` with `env` added to the environment it inherits (a
   nil value removing the variable), for a start that takes neither — start-owned!'s."
  [dir env argv]
  (let [unset (for [[k v] env :when (nil? v)] ["-u" (str k)])
        sets  (for [[k v] env :when (some? v)] (str k "=" v))]
    (cond-> (vec argv)
      dir         (->> (into ["sh" "-c" "cd \"$0\" && exec \"$@\"" (str dir)]))
      (seq env)   (->> (into (-> ["env"] (into (apply concat unset)) (into sets)))))))

(defn ^{:malli/schema [:function [:=> [:cat [:sequential :string] [:maybe :string]] :any]
                       [:=> [:cat [:sequential :string] [:maybe :string] :map] :any]]}
  exec!
  "Replace this process with `argv`, run in `dir` (this one's when nil) — a person's terminal
   hand-off to an agent. No new process starts, so without `enclosure` it stays in whatever
   Enclosure this one runs in. With one, `argv` is started inside it, wrapped by its driver since
   a running process cannot be moved into one, once the recorder port answers that its Owner is
   durable, and inherits no Job identity of this process's (`no-job-identity`); a recorder that
   does not answer so throws, and nothing is started. Never returns otherwise."
  ([argv dir] (process/exec (mapv str (argv-in dir nil argv))))
  ([argv dir enclosure]
   (let [rec (recorder-answer :owner (:owner enclosure))]
     (when-not (= :committed (:recorded rec))
       (throw (ex-info (str "The Enclosure's Owner is not held by the core, so nothing is started in it: "
                            (or (some-> (:reason rec) name) (:cause rec)))
                       {:reason :unowned :recorded rec})))
     (let [wrapped (enclosure/wrap enclosure (mapv str argv))]
       (process/exec (mapv str (argv-in dir (merge no-job-identity {enclosure-var (:id enclosure)} (:env wrapped))
                                        (:argv wrapped))))))))

;; ── a bounded call ───────────────────────────────────────────────────────────

(defn- descendants-of [^java.lang.ProcessHandle ph]
  (into #{} (iterator-seq (.iterator (.descendants ph)))))

(defn- stream-lines!
  "Read `in` line by line, handing each to `on-line`; once it answers :stop, deliver `stop` and read
   no further. Answers \"\": what the caller reads of a stream it took line by line."
  [^java.io.InputStream in on-line stop]
  (with-open [r (io/reader in :encoding "UTF-8")]
    (loop []
      (when-let [line (.readLine ^java.io.BufferedReader r)]
        (if (= :stop (on-line line))
          (deliver stop true)
          (recur)))))
  "")

(def ^:private group-prefix
  "What a bounded call is started under: a process group of its own, which its program then
   becomes by exec — so what it starts stays in the group after the program itself exits, and the
   group is what its deadline ends [bounded-call-in-caller-enclosure]. A program that cannot be
   exec'd exits 127."
  ["perl" "-e" "setpgrp(0,0); exec {$ARGV[0]} @ARGV; print STDERR \"could not start $ARGV[0]: $!\\n\"; exit 127"])

(def ^:private inherit-group-prefix
  "What a bounded call that reads this process's own stdin is started under: `group-prefix`'s
   process group of its own, so its deadline ends what it starts — what forked and was left behind
   included — as any call's does [bounded-call-in-caller-enclosure]. Where that stdin is a
   terminal, the group is made the terminal's foreground one as well, since a group that is not is
   stopped as it reads; SIGTTOU is ignored only for that and put back before the program runs.
   `take-terminal-back!` returns the foreground to this process's group once the call ends."
  ["perl" "-MPOSIX" "-e"
   "setpgrp(0,0); if (-t STDIN) { $SIG{TTOU}='IGNORE'; POSIX::tcsetpgrp(0, $$); $SIG{TTOU}='DEFAULT'; } exec {$ARGV[0]} @ARGV; print STDERR \"could not start $ARGV[0]: $!\\n\"; exit 127"])

(defn- take-terminal-back!
  "Make this process's own group the foreground group of the terminal its stdin is, where it is
   one — after a call that took the foreground (`inherit-group-prefix`) — so this process reads it
   again. A stdin that is no terminal is left alone. Never throws."
  []
  (try (let [pb (doto (ProcessBuilder. ^java.util.List
                                       ["perl" "-MPOSIX" "-e"
                                        "if (-t STDIN) { $SIG{TTOU}='IGNORE'; POSIX::tcsetpgrp(0, getpgrp()); }"])
                  (.directory (start-dir))
                  (.redirectInput ProcessBuilder$Redirect/INHERIT)
                  (.redirectOutput (ProcessBuilder$Redirect/to (io/file "/dev/null")))
                  (.redirectError (ProcessBuilder$Redirect/to (io/file "/dev/null"))))
             k  (.start pb)]
         (when-not (.waitFor k 5 TimeUnit/SECONDS) (.destroyForcibly k)))
       (catch Exception _ nil)))

(defn- runnable?
  "Whether `prog` names a program an exec would start: a path (relative to `dir`, the directory the
   call runs in) to an executable file, else an executable of that name on `path`, the PATH the
   call runs under."
  [prog dir path]
  (let [exe? #(let [f ^File %] (and (.isFile f) (.canExecute f)))]
    (if (str/includes? prog "/")
      (exe? (let [f (io/file prog)] (if (or (.isAbsolute f) (nil? dir)) f (io/file (str dir) prog))))
      (boolean (some #(exe? (io/file % prog)) (remove str/blank? (str/split (str path) #":")))))))

(defn- end-group!
  "SIGKILL every process left in process group `pgid`."
  [pgid]
  (try (let [k (.start (doto (ProcessBuilder. ^java.util.List ["kill" "-KILL" "--" (str "-" pgid)])
                          (.directory (start-dir))))]
         (.waitFor k 5 TimeUnit/SECONDS))
       (catch Exception _ nil)))

;; ── ending a bounded call ────────────────────────────────────────────────────

(declare call!)

(def ^:private ^:dynamic *ending*
  ;; Whether this thread is ending a bounded call: one made to read what that call left is, at its
  ;; own deadline, ended with its group alone, so an end never waits on a reading of its own.
  false)

(def ^:private sort-ms
  "How long an end may take, in all, to read which Enclosure what the call left is in, before it
   ends what it may without knowing."
  5000)

(defn- group-pids
  "The live pids in process group `pgid`, read through `call`, or nil where they could not be."
  [call pgid]
  (let [r (call ["ps" "-A" "-o" "pid=,pgid="] {:timeout-ms sort-ms})]
    (when (= 0 (:exit r))
      (into #{} (keep #(when-let [[_ pid g] (re-matches #"\s*(\d+)\s+(\d+)\s*" %)]
                         (when (= (parse-long g) pgid) (parse-long pid))))
            (str/split-lines (:out r))))))

(defn- end-call!
  "End the bounded call `p`, placed as `placed` says, with `known`, its descendants seen while it
   ran. The call's own process goes at once, before anything is read. Then its process group and
   its descendants, but any in another Enclosure than the call's — a Job opened beneath it, a
   Session's service it started, a process adopted into one without leaving the group — which are
   that one's to end [never-kills-to-make-room-stops-for-own-reasons]. One started while they were
   read is read too, a few times over. Where which Enclosure they are in could not be read within
   `sort-ms`, the group is ended and those outside it are left: an unread membership never widens
   what is ended. The host probe, placed nowhere, is what decides which driver could be asked, so
   all it started is ended."
  [^Process p placed known]
  (let [root  (.pid p)
        known (into (descendants-of (.toHandle p)) known)
        kill! (fn [^java.lang.ProcessHandle h] (try (.destroyForcibly h) (catch Exception _ nil)))]
    (.destroyForcibly p)
    ;; gone before anything is read, so no process is taken for another Enclosure's by descending
    ;; from this process through it
    (.waitFor p 1 TimeUnit/SECONDS)
    (cond
      (empty? placed) (do (end-group! root) (run! kill! known))
      *ending*        (end-group! root)
      :else
      (binding [*ending* true]
        (let [until (+ (System/currentTimeMillis) (long sort-ms))
              call  (fn [argv opts]
                      (let [ms (- until (System/currentTimeMillis))]
                        (if (pos? ms)
                          (call! argv (update opts :timeout-ms min ms))
                          {:timed-out true})))
              home  (or (:id (:enclosure placed))
                        {:pid    (.pid (java.lang.ProcessHandle/current))
                         :marker (get (:env placed) enclosure-var)})]
          (loop [known known, judged #{}, spared #{}, n 0]
            (let [known  (into known (mapcat descendants-of) known)
                  group  (disj (or (group-pids call root) #{}) root)
                  fresh  (into #{} (remove judged)
                               (into group (map #(.pid ^java.lang.ProcessHandle %)) known))
                  others (if (empty? fresh)
                           #{}
                           ;; waited for no longer than is left, whatever it takes: for a call in no
                           ;; Enclosure it may wait on the host probe, which has deadlines of its
                           ;; own and runs on to decide for the next that asks
                           (let [reading (future (try (:elsewhere (enclosure/elsewhere call home (vec fresh)))
                                                      (catch Throwable _ nil)))]
                             (some-> (deref reading (max 0 (- until (System/currentTimeMillis))) nil)
                                     set)))
                  spared (into spared others)
                  ours?  #(and (contains? fresh %) (not (spared %)))]
              ;; a whole group is ended at once where none of it is known to be another's
              (if (empty? spared)
                (end-group! root)
                (doseq [pid group :when (not (spared pid))]
                  (some-> (java.lang.ProcessHandle/of pid) (.orElse nil) kill!)))
              (when (and others (seq fresh))
                (doseq [^java.lang.ProcessHandle h known :when (ours? (.pid h))] (kill! h))
                (when (< n 2)
                  (recur known (into judged fresh) spared (inc n)))))))))))

(defn- inherited-enclosure
  "The id of the Enclosure this process was started inside, as its environment names it — set by
   this launcher on every process it starts in one and on every bounded call — or nil where it
   names none: a process its supervisor, a person's shell or a session's terminal started, or one
   whose marker is no Enclosure's (a background boot's tag of its own), which proves no placement."
  []
  (when-let [id (not-empty (System/getenv enclosure-var))]
    (when (enclosure/class-of id) id)))

(defonce ^:private owners-confirmed
  ;; #{[recorder owner]}: the Owners of a bound Enclosure the recorder port answered durable — an
  ;; Owner once durable stays so, so each is asked once per recorder and process.
  (atom #{}))

(def ^:private ^:dynamic *confirming*
  ;; Whether this thread is inside the recorder port's answer for a bound Enclosure's Owner: a
  ;; bounded call the answer itself makes — the store read that establishes it — is not asked
  ;; about again.
  false)

(defn- owner-durable
  "nil when the recorder port answers `enc`'s Owner durable, or for the one call that sets its
   clutch's store up (`*bootstrapping*`), else why not [owned-before-it-exists]: an
   Enclosure bound by a composition root authorizes a bounded call only once its Owner is, never by
   being bound. What `*bootstrapping*` lets through is not remembered as confirmed."
  [enc]
  (let [r   *recorder*
        r   (try (if (delay? r) @r r) (catch Throwable _ nil))
        k   [(System/identityHashCode r) (:owner enc)]]
    (when-not (or *confirming* *bootstrapping* (contains? @owners-confirmed k))
      (let [rec (binding [*confirming* true] (recorder-answer :owner (:owner enc)))]
        (if (= :committed (:recorded rec))
          (do (swap! owners-confirmed conj k) nil)
          (str "this process's Enclosure's Owner is not confirmed durable in the core store: "
               (case (:recorded rec)
                 :refused (str "the core refused it, " (some-> (:reason rec) name)
                               (some->> (:cause rec) (str ": ")))
                 :unreachable (str "the core could not be reached, " (:cause rec))
                 (pr-str rec))))))))

(defn- placement
  "Where a bounded call this process makes runs: inside the Enclosure the process was started in
   ({:env} carrying its id, nothing to wrap — what the process starts is in it already); inside
   the one its composition root bound (`*enclosure*`), {:enclosure}, each call wrapped into it by
   its driver, once the recorder port has answered its Owner durable or for the call that sets its
   clutch's store up (`owner-durable`); for the
   desk on a machine that holds no clutch, in none ({:env {}}); else {:refused why}. The root's
   Enclosure is made here, on the first call that needs it."
  []
  (cond
    (inherited-enclosure)  {:env {enclosure-var (inherited-enclosure)}}
    @desk-without-clutch   {:env {}}
    :else
    (let [port *enclosure*
          enc  (try (if (delay? port) @port port)
                    (catch Throwable t {::failed (or (ex-message t) (str t))}))]
      (cond
        (::failed enc) {:refused (str "this process's Enclosure could not be made: " (::failed enc))}
        (map? enc)     (if-let [why (owner-durable enc)]
                         {:refused why}
                         {:enclosure enc})
        :else          {:refused (str "no Enclosure is bound in this process, and it was started in none: "
                                      "a bounded call runs only inside its caller's Enclosure")}))))

;; What a bounded call writes is read through a pipe of the launcher's own. The one ProcessBuilder
;; makes is closed by the JDK the moment the program exits, unless a reader is blocked on it right
;; then: what a process it left behind writes later is lost, and one still holding the output reads
;; as an output that ended. A JVM can make no other pipe, so these are named ones, made by `mkfifo`
;; some at a time, each used by one call and its name deleted once that call has it open. Where none
;; is to be had — a full disk, no `mkfifo`, this process on its way out — a call reads through
;; ProcessBuilder's all the same: what frees a full disk is started by such calls too.

(defonce ^:private !pipes
  ;; {:dir this process's directory of named pipes, :unused the Files made and not yet taken, :next
  ;; how many are made when those run out, :failed {:at :why} when and why the last batch could not be
  ;; made, :failing? the last pipe asked for was not to be had,
  ;; :hooked? they are deleted as this process exits,
  ;; :exiting? this process has begun to delete them as it exits, and makes no more}. A few at first: most processes make a call or two.
  (atom {:dir nil :unused () :next 4}))

(def ^:private mkfifo "mkfifo")

(def ^:private no-links (into-array LinkOption [LinkOption/NOFOLLOW_LINKS]))

(defn- delete-pipes!
  "Delete directory `dir` with the named pipes in it, and nothing else that may be there."
  [^File dir]
  (doseq [^File f (.listFiles dir) :when (parse-uuid (.getName f))] (.delete f))
  (.delete dir))

(defn- drop-abandoned!
  "Delete the directories of pipes beside `mine` that a process killed outright left: this user's, of
   a pid that runs no more, and untouched for a day, since a pid of a container sharing the directory
   names nothing here. One still used after all is only made again by its process."
  [^File mine]
  (let [owner (Files/getOwner (.toPath mine) no-links)
        old   (- (System/currentTimeMillis) (* 24 60 60 1000))]
    (doseq [nm    (.list (.getParentFile mine))
            :let  [[_ pid] (re-matches #"nido-pipes-(\d{1,18})-\d+" nm)
                   dir     (io/file (.getParentFile mine) nm)]
            :when (and pid
                       (not (.isPresent (java.lang.ProcessHandle/of (parse-long pid))))
                       (Files/isDirectory (.toPath dir) no-links)
                       (= owner (Files/getOwner (.toPath dir) no-links))
                       (< 0 (.lastModified dir) old))]
      (delete-pipes! dir))))

(defn- delete-unused-at-exit!
  "Delete the pipes no call has taken, and have no more made, as this process exits. One a call has
   taken keeps its name: the program it is for opens it by that name as it starts. The directory goes
   with the last of them (`hand-over!`)."
  []
  (locking !pipes
    (let [[{:keys [^File dir unused]}] (swap-vals! !pipes assoc :unused () :exiting? true)]
      (run! #(.delete ^File %) unused)
      (some-> dir .delete))))

(defn- at-exit!
  "Run `f` as this process exits. Throws in one already exiting."
  [f]
  (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable f)))

(defn- pipe-dir!
  "This process's directory of named pipes, made where there is none — the machine's own cleaning of
   temporary files may have taken it — and deleted as this process exits. Throws in one already
   exiting."
  ^File []
  (let [{:keys [^File dir]} @!pipes]
    (if (and dir (.isDirectory dir))
      dir
      (do
        ;; once a process, and not once for each try at a directory that cannot be made
        (when-not (:hooked? @!pipes)
          (try (at-exit! delete-unused-at-exit!)
               (swap! !pipes assoc :hooked? true)
               (catch IllegalStateException e
                 (swap! !pipes assoc :exiting? true)
                 (throw e))))
        (let [made (.toFile (Files/createTempDirectory
                             (.toPath (io/file (System/getProperty "java.io.tmpdir")))
                             (str "nido-pipes-" (.pid (java.lang.ProcessHandle/current)) "-")
                             (make-array FileAttribute 0)))]
          (swap! !pipes assoc :dir made)
          (when-not dir (try (drop-abandoned! made) (catch Exception _ nil)))
          made)))))

(declare uninterrupted!)

(defn- make-pipes!
  "Make named pipes only this user may open and keep them as the unused ones. Throws when they cannot
   be made."
  []
  (let [dir   (pipe-dir!)
        n     (:next @!pipes)
        files (vec (repeatedly n #(io/file dir (str (random-uuid)))))
        p     (.start (doto (ProcessBuilder. ^java.util.List (into [mkfifo "-m" "600"] (map str) files))
                        (.directory (start-dir))
                        (.redirectErrorStream true)
                        (.redirectOutput (ProcessBuilder$Redirect/to (io/file "/dev/null")))))]
    (when-not (.waitFor p 5 TimeUnit/SECONDS) (.destroyForcibly p))
    (when-not (and (not (.isAlive p)) (zero? (.exitValue p)))
      (run! #(.delete ^File %) files)
      (throw (ex-info "the pipes a call's output is read through could not be made" {:dir (str dir)})))
    (swap! !pipes assoc :unused (seq files) :next (min 64 (* 2 n)))))

(def ^:private pipes-retry-ms
  "How long after a batch of pipes could not be made another is tried: calls started meanwhile do not
   wait, one after the other, for a `mkfifo` that hangs."
  10000)

(defn- next-pipe!
  "A named pipe no call has used, taken: no other call is given it. Nil once this process deletes them
   as it exits. Throws when none can be made, and, without trying, for `pipes-retry-ms` after that."
  ^File []
  (locking !pipes
    (when-not (:exiting? @!pipes)
      (when (empty? (:unused @!pipes))
        (let [now #(quot (System/nanoTime) 1000000)
              {:keys [at why]} (:failed @!pipes)]
          (when (and at (< (- (now) at) pipes-retry-ms)) (throw (ex-info why {})))
          (try (uninterrupted! make-pipes!)
               (swap! !pipes dissoc :failed)
               (catch Exception e
                 (swap! !pipes assoc :failed {:at (now) :why (or (ex-message e) (str e))})
                 (throw e)))))
      (let [f (first (:unused @!pipes))]
        (swap! !pipes update :unused rest)
        f))))

(defn- delete-name!
  "Delete the name of a pipe a call took, and with the last one the directory, once this process exits."
  [^File f]
  (.delete f)
  (when (:exiting? @!pipes) (.delete (.getParentFile f))))

(defn- open-ends
  "Both ends of named pipe `f` as this process holds them until its program is started: :read, and
   :hold, open for reading and writing, which keeps :read's opening from waiting for a writer and its
   first read from finding none."
  [^File f]
  (let [open #(FileChannel/open (.toPath f) (into-array OpenOption %))
        hold (open [StandardOpenOption/READ StandardOpenOption/WRITE])]
    (try {:file f :hold hold :read (open [StandardOpenOption/READ])}
         (catch Throwable t (.close ^FileChannel hold) (throw t)))))

(defn- open-pipe!
  "A pipe for one stream of a call (`open-ends`). One whose name is gone is passed over, with the
   others made with it. Nil once this process deletes them as it exits. Throws, leaving none open, when
   there is none to be had."
  []
  (loop [again? true]
    (when-let [f (next-pipe!)]
      (let [ends (try (open-ends f)
                      (catch NoSuchFileException e
                        (when-not again? (throw e))
                        (locking !pipes (swap! !pipes assoc :unused ())))
                      (catch Throwable t (delete-name! f) (throw t)))]
        (if (:read ends) ends (recur false))))))

(defn- pipe-or-none!
  "A pipe for one stream of a call, or nil when none is to be had and the call reads through
   ProcessBuilder's. Says so once, until one is to be had again."
  []
  (try
    (when-let [pipe (open-pipe!)]
      (when (:failing? @!pipes) (swap! !pipes dissoc :failing?))
      pipe)
    (catch Exception e
      (let [[was now] (swap-vals! !pipes #(cond-> % (not (:exiting? %)) (assoc :failing? true)))]
        (when (and (:failing? now) (not (:failing? was)))
          (binding [*out* *err*]
            (println (str "nido launcher: no pipe of its own for a call's output (" (or (ex-message e) (str e))
                          "): what a call leaves running may go unread until there is")))))
      nil)))

(defn- hand-over!
  "Let go of `pipe` but for its reading end: what the program was started with is then all that writes
   to it, so its output ends when the last process holding that does."
  [{:keys [^FileChannel hold ^File file]}]
  (.close hold)
  (delete-name! file))

(defn- run-call
  "A bounded call of `argv` under `opts`, as `call!` describes it, placed as `placed` says — its
   `placement`, or {} for the host probe. Whatever cuts the wait short once it has started — an
   interrupt of the calling thread, an :on-start that throws — ends it as its deadline would before
   that is thrown on: nobody is left to hold it to its deadline."
  [argv {:keys [timeout-ms dir env clear-env? in out err out-file on-line on-start]} placed]
  (if-not (and (int? timeout-ms) (pos? timeout-ms))
    {:not-started true :message "a bounded call runs only under a positive :timeout-ms deadline"}
    (let [argv  (mapv str argv)
          pipes (atom {})
          pipe! (fn [stream] (when-let [pipe (pipe-or-none!)]
                               (swap! pipes assoc stream pipe)
                               (ProcessBuilder$Redirect/to (:file pipe))))
          close! #(doseq [{:keys [read]} (vals @pipes)] (.close ^FileChannel read))
          p (try
              (let [wrapped (when-let [enc (:enclosure placed)] (enclosure/wrap enc argv))
                    env     (merge env
                                   (:env placed)
                                   (when-let [enc (:enclosure placed)] {enclosure-var (:id enc)})
                                   (:env wrapped))
                    pb      (ProcessBuilder. ^java.util.List (into (if (= :inherit in) inherit-group-prefix group-prefix)
                                                                   (or (:argv wrapped) argv)))]
                (.directory pb (if dir (io/file (str dir)) (start-dir)))
                (let [e (.environment pb)]
                  (when clear-env? (.clear e))
                  (doseq [[k v] env] (if (nil? v) (.remove e (str k)) (.put e (str k) (str v))))
                  ;; checked against the directory it will run in, the fallback included
                  (when-not (runnable? (str (first argv)) (.directory pb) (.get e "PATH"))
                    (throw (ex-info (str "Cannot run program \"" (first argv) "\": no such executable") {}))))
                (cond (nil? in)        (.redirectInput pb (ProcessBuilder$Redirect/from (io/file "/dev/null")))
                      (= :inherit in)  (.redirectInput pb ProcessBuilder$Redirect/INHERIT))
                (cond out-file         (.redirectOutput pb (ProcessBuilder$Redirect/to (io/file (str out-file))))
                      (= :inherit out) (.redirectOutput pb ProcessBuilder$Redirect/INHERIT)
                      :else            (.redirectOutput pb (or (pipe! :out) ProcessBuilder$Redirect/PIPE)))
                (case err
                  :inherit (.redirectError pb ProcessBuilder$Redirect/INHERIT)
                  :out     (.redirectErrorStream pb true)
                  (.redirectError pb (or (pipe! :err) ProcessBuilder$Redirect/PIPE)))
                (.start pb))
              (catch Exception e {:not-started (or (ex-message e) (str e))})
              (finally (run! hand-over! (vals @pipes))))]
      (if-let [why (:not-started p)]
        (do (close!) {:not-started true :message why})
        (let [^Process p p
              ;; Every descendant seen while it ran: one the direct process leaves behind when it
              ;; exits — still holding its output — is no longer its descendant, and is ended at the
              ;; deadline all the same, unless it is another Enclosure's
              ;; [bounded-call-in-caller-enclosure].
              known (volatile! #{})
              note! #(vswap! known into (descendants-of (.toHandle p)))
              ;; at most once, and whole: an interrupt part-way would leave some of it running
              ending   (delay (uninterrupted! #(end-call! p placed @known)))
              end-all! #(deref ending)]
          (try
            (let [deadline (+ (System/currentTimeMillis) (long timeout-ms))
                  left #(max 0 (- deadline (System/currentTimeMillis)))
                  _    (when on-start (on-start (.toHandle p)))
                  stop (promise)
                  ;; the JDK's own stream where it has no pipe, empty where the stream is sent elsewhere
                  in-of (fn [stream jdks] (if-let [read (:read (get @pipes stream))]
                                            (Channels/newInputStream ^FileChannel read)
                                            jdks))
                  out  (in-of :out (.getInputStream p))
                  er   (in-of :err (.getErrorStream p))
                  o    (future (if on-line (stream-lines! out on-line stop) (slurp out :encoding "UTF-8")))
                  e    (future (slurp er :encoding "UTF-8"))]
              (when (string? in)
                (future (try (with-open [w (io/writer (.getOutputStream p) :encoding "UTF-8")] (.write w ^String in))
                             (catch Exception _ nil))))
              (loop [n 0]
                (when (zero? (mod n 5)) (try (note!) (catch Exception _ nil)))
                (cond
                  (.waitFor p 50 TimeUnit/MILLISECONDS)
                  ;; Its output drained under the same deadline: a descendant holding a stream open
                  ;; past it is ended with the rest, and the call answered timed out.
                  (let [out (deref o (left) ::pending)
                        er  (deref e (left) ::pending)]
                    (if (or (= ::pending out) (= ::pending er))
                      (do (end-all!) {:timed-out true})
                      {:exit (.exitValue p) :out out :err er}))

                  (realized? stop)
                  (do (end-all!)
                      (.waitFor p 5 TimeUnit/SECONDS)
                      {:exit (if (.isAlive p) -1 (.exitValue p)) :out (deref o 5000 "") :err (deref e 5000 "")})

                  (> (System/currentTimeMillis) deadline)
                  (do (end-all!)
                      (.waitFor p 5 TimeUnit/SECONDS)
                      {:timed-out true})

                  :else (recur (inc n)))))
            (catch Throwable t
              (end-all!)
              (throw t))
            ;; its pipes are closed however it ended — a reader still blocked is let go, since nothing
            ;; it reads is answered — and a call that took the terminal's foreground gives it back to
            ;; this process's group
            (finally (close!)
                     (doseq [s [(.getInputStream p) (.getErrorStream p)]]
                       (try (.close ^java.io.Closeable s) (catch Exception _ nil)))
                     (when (= :inherit in) (uninterrupted! take-terminal-back!)))))))))

(defn ^{:malli/schema [:=> [:cat [:sequential :string] :map] :CallResult]}
  call!
  "Run a short command to its end or its deadline, inside the caller's Enclosure: `opts` carries
   :timeout-ms, required — a call without one does not start — and optionally :dir, :env (added to
   this process's, or, with :clear-env?, to none; a nil value removes the variable) and :in (a
   string written to its stdin, or :inherit, this process's own; else it reads nothing). Its output is answered as strings unless `opts` says otherwise: :out
   :inherit and :err :inherit pass a stream through to this process's own, :err :out merges
   stderr into stdout, :out-file sends stdout to that file, and :on-line takes stdout line by line
   — a line it answers :stop for ends the call and what it started, as its deadline would,
   answered as the exit it then has. :on-start is handed the started process's ProcessHandle
   before it is waited for. A stream not answered as a string reads \"\". Answers its
   exit and output, that its deadline ended it — with its process group and every descendant it had
   but those in another Enclosure (`end-call!`) — or that it could not
   be started and why — :refused :unenclosed among those, for a process that runs in no Enclosure
   and is not the desk on a machine that holds no clutch [bounded-call-in-caller-enclosure].

   The caller's Enclosure is the one this process was started inside, else the one its
   composition root bound (`*enclosure*`), into which its driver wraps the call; the call carries
   its id in NIDO_ENCLOSURE, so what it starts is in it too. It runs in a process group of its own
   (`group-prefix`), which an end ends whole — one that reads this process's own stdin (:in
   :inherit) too, made the terminal's foreground group where that stdin is a terminal and handed
   back when it ends (`inherit-group-prefix`)."
  [argv opts]
  (let [placed (if (and (int? (:timeout-ms opts)) (pos? (:timeout-ms opts))) (placement) {})]
    (if-let [why (:refused placed)]
      {:not-started true :refused :unenclosed :message why}
      (run-call argv opts placed))))

(defn ^{:malli/schema [:=> [:cat :map [:* :any]] [:map [:exit :int] [:out :string] [:err :string]]]}
  sh!
  "`call!` of `argv` under `opts`, answered as an exit and its output whatever became of it, for a
   caller that reads nothing else: a call its deadline ended reads exit 124 and :timed-out true, one
   that could not be started exit 127, each with why on :err. With :check? in `opts`, any exit
   but 0 throws instead, carrying the answer as its data. `argv`'s parts are made strings."
  [opts & argv]
  (let [argv (mapv str (flatten argv))
        r    (call! argv opts)
        a    (cond (:timed-out r)   {:exit 124 :out "" :err (str (first argv) " did not end within "
                                                                  (:timeout-ms opts) " ms")
                                     :timed-out true}
                   (:not-started r) {:exit 127 :out "" :err (str (:message r))}
                   :else            r)]
    (when (and (:check? opts) (not= 0 (:exit a)))
      (throw (ex-info (str (str/join " " argv) " exited " (:exit a)
                           (when-let [e (not-empty (str/trim (:err a)))] (str ": " e)))
                      (assoc a :argv argv))))
    a))

;; ── reading what was kept ────────────────────────────────────────────────────

(defn- lock-free?
  "Whether no process holds `dir`'s lock — the wrapper's, which it holds while it runs."
  [^File dir]
  (with-open [ch (FileChannel/open (.toPath (file-in dir "lock"))
                                   (into-array OpenOption [StandardOpenOption/CREATE StandardOpenOption/WRITE]))]
    (try (if-let [l (.tryLock ch 0 1 false)] (do (.release l) true) false)
         (catch IllegalStateException _ false))))

(defn- wrapper-alive?
  "Whether the wrapper of run directory `dir` still runs, by the pid it recorded or, until it has
   recorded one, the pid it was spawned as (`note-spawned!`), and it is that process: its start no
   later than the launch recorded with it."
  [^File dir]
  (let [[spawned at] (some-> (read-trimmed (file-in dir "spawned")) (str/split #" "))
        own      (some-> (read-trimmed (file-in dir "pid")) parse-long)
        pid      (or own (some-> spawned parse-long))
        launched (or (some-> (read-trimmed (file-in dir "launched")) parse-long)
                     (some-> at parse-long))]
    (boolean
     (when pid
       (when-let [h (.orElse (java.lang.ProcessHandle/of pid) nil)]
         (and (.isAlive ^java.lang.ProcessHandle h)
              (let [st (some-> (.. ^java.lang.ProcessHandle h info startInstant (orElse nil)) .toEpochMilli)]
                (or (nil? st) (nil? launched) (<= st (+ launched 1000))))))))))

(defn- kept-dir ^File [kept]
  (let [f (io/file kept)]
    (cond
      (.isAbsolute f) f
      (str/starts-with? (str kept) "attempt:")
      (let [[_ n job] (str/split (str kept) #":" 3)]
        (attempt-dir job (parse-long n)))
      :else
      (let [[enc pid] (str/split (str kept) #"/" 2)]
        (io/file (owned-dir enc) (str pid))))))

(defn ^{:malli/schema [:=> [:cat :string] :Exit]}
  exit-of
  "How a service Attempt or an owned process ended, from the exit record its wrapper kept. `kept`
   names an Attempt — \"attempt:<n>:<job>\", Attempt n of the Job it was started under, or its run
   directory's absolute path — or an owned process, \"<enclosure>/<pid>\".
   Its exit code once it has ended; :running while its wrapper still runs, an Attempt's from the
   moment its start was answered; :unrecorded once it is gone with no exit written — a SIGKILL or
   an out-of-memory kill."
  [kept]
  (let [dir  (kept-dir kept)
        code #(some-> (read-trimmed (file-in dir "exit")) parse-long)]
    (if-let [c (code)]
      {:exit c}
      (if (wrapper-alive? dir)
        {:running true}
        ;; Read again: a wrapper that ended since the first look wrote its exit before it went.
        (if-let [c (code)] {:exit c} {:unrecorded true})))))

(defn- tail [^String s n]
  (when s (subs s (max 0 (- (count s) n)))))

(defn ^{:malli/schema [:=> [:cat :string :int] :KeptRecord]}
  kept-record
  "What the launcher kept of Attempt `attempt` of Job `job`, read from its run directory, which no
   other module reads: when it started, when its output was last written, all its stdout, the last
   of its stderr and all of it, and the forks the host refused it — its own cgroup's count as the wrapper kept
   it, plus the rise at the launcher's cgroups from launch to the end the launcher saw — and the
   usage its Enclosure was sampled at while it lived and at its end (`await-outcome!`), each
   figure {:value :partial}, with every path that could not be read named, and why."
  [job attempt]
  (let [dir (attempt-dir job attempt)
        bad (atom [])
        safe (fn [name f]
               (try (f (file-in dir name))
                    (catch Throwable t (swap! bad conj {:file name :why (or (ex-message t) (str t))}) nil)))
        num  (fn [name] (safe name #(some-> (read-trimmed %) parse-long)))
        err  (safe "err" #(when (.exists ^File %) (slurp %)))
        out  (safe "out" #(when (.exists ^File %) (slurp %)))
        mt   (fn [name] (safe name #(when (.exists ^File %) (.lastModified ^File %))))
        own  (num "pid-refusals")
        before (num "pid-refusals-before")
        after  (num "pid-refusals-after")
        shared (when (and before after (> after before)) (- after before))]
    {:started-ms    (num "launched")
     :last-write-ms (let [ts (remove nil? [(mt "out") (mt "err")])] (when (seq ts) (apply max ts)))
     :stdout        out
     :stderr-tail   (tail err 1500)
     :stderr        err
     :forks-refused (when (or (and own (pos? own)) shared) (+ (or own 0) (or shared 0)))
     :usage         (or (safe "usage.edn" #(when (.exists ^File %) (edn/read-string (slurp %)))) {})
     :unreadable    @bad}))

;; ── expiring ─────────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :string :int :int] [:map [:files :int] [:bytes :int]]]}
  expire-outputs!
  "Delete the stdout kept of every Attempt of a Job of type `job-type` that wrote its exit more
   than `min-age-ms` before `now-ms`, and answer how many files went and the bytes they held.
   Every other file of the record stays, so `kept-record` and `exit-of` still say how it went. An
   Attempt with no exit written is left alone: it may still run. For a JobType whose output nobody
   reads back once its Job has ended: an agent turn's is read again when it is resumed."
  [job-type min-age-ms now-ms]
  (let [cutoff (- now-ms min-age-ms)
        ;; a Job's id is its stream, then its type and eight hex digits
        of-type? (let [re (re-pattern (str ".*/" (java.util.regex.Pattern/quote job-type) "-[0-9a-f]{8}"))]
                   #(re-matches re (URLDecoder/decode (str %) "UTF-8")))]
    (reduce (fn [acc ^File out]
              (let [size (.length out)]
                (if (.delete out) (-> acc (update :files inc) (update :bytes + size)) acc)))
            {:files 0 :bytes 0}
            (for [^File job     (.listFiles (io/file (core/nido-root) "launch" "jobs"))
                  :when (of-type? (.getName job))
                  ^File attempt (.listFiles job)
                  :let [out (file-in attempt "out") exit (file-in attempt "exit")]
                  :when (and (.exists out) (pos? (.length exit)) (< (.lastModified exit) cutoff))]
              out))))

;; ── awaiting ─────────────────────────────────────────────────────────────────

(def ^:private poll-ms 250)
(def ^:private watchdog-ms 5000)

(defn- ended?
  "Whether the Attempt in `dir` has ended: its Process, when this process started it, else its
   wrapper's lock, once the wrapper has written its pid."
  [k ^File dir]
  (if-let [^Process p (get @live-attempts k)]
    (not (.isAlive p))
    (and (.exists (file-in dir "pid")) (lock-free? dir))))

(def ^:dynamic *kill-grace-ms*
  "How long an Attempt asked to stop — its clock run out, or its awaiting thread interrupted — is
   given to stop on its own before its tree is killed: 10000ms unless a caller binds it
   [timing-seams-default-unchanged]."
  10000)

(defn- container?
  "Whether Enclosure `enc` is a container, whose members' pids are the runtime's VM's: on this
   host the same number names no process of it, and may name one of another Enclosure."
  [enc]
  (= :container (:driver enc)))

(defn- driver-ends?
  "Whether the driver of Enclosure `enc` ends its members alone, the launcher signalling none: one
   whose membership is reconstructed from the processes still running, so a member signalled here
   could take with it all that names another."
  [enc]
  (= :reconstructed (get-in enc [:capabilities :membership])))

(defn- own-members
  "Every host process of the Attempt's own Enclosure `enc` but its wrapper `ph`, as its driver reads
   them: one whose parent has already exited, so in no process tree, is among them, and one in
   another Enclosure — a Job opened from inside this one, a Session's service started beneath it —
   is not: it is that one's, and its end is not this Attempt's
   [nested-work-runs-on-its-allocation]. A reading answered Unavailable is made again until
   `until-ms`; one never answered establishes no member, so the answer is nil, not none — an
   Unavailable reading never widens what is ended [reap-converges]. None for a container (`container?`): its members
   are its driver's alone to end. The descendants of `ph` where the Attempt names no
   Enclosure, so has no other member to find."
  [^java.lang.ProcessHandle ph enc until-ms]
  (cond
    (nil? enc)       (vec (iterator-seq (.iterator (.descendants ph))))
    (container? enc) []
    :else
    (loop []
      (let [m (try (enclosure/members call! (:id enc)) (catch Throwable _ nil))]
        (cond (:members m) (into [] (comp (remove #{(.pid ph)})
                                          (keep #(.orElse (java.lang.ProcessHandle/of (long %)) nil)))
                                 (:members m))
              (< (System/currentTimeMillis) until-ms) (do (Thread/sleep 200) (recur))
              :else nil)))))

(defn- end-enclosure!
  "End Enclosure `enc-id` through its driver, which finds every member, one in no process tree
   among them, and leaves another Enclosure's alone. Asked again until the driver confirms the
   end: for up to `*kill-grace-ms*` here, then in the background for as long as this process
   lives."
  [enc-id]
  (let [ended? #(try (true? (:ended (enclosure/end! call! enc-id)))
                     (catch Exception _ false))
        until  (+ (System/currentTimeMillis) (long *kill-grace-ms*))]
    (loop []
      (when-not (ended?)
        (if (< (System/currentTimeMillis) until)
          (do (Thread/sleep 200) (recur))
          (future (loop [] (when-not (ended?) (Thread/sleep 5000) (recur)))))))
    nil))

(defn- uninterrupted!
  "Run `f` to its end on a thread nothing interrupts, and answer what it does. An interrupt of the
   calling thread meanwhile cuts neither `f` nor this wait short: it is kept, set again on return."
  [f]
  (let [work (future (f))]
    (loop [interrupted? false]
      (let [r (try {:value @work}
                   (catch InterruptedException _ ::interrupted)
                   (catch java.util.concurrent.ExecutionException e {:thrown (or (.getCause e) e)}))]
        (if (= ::interrupted r)
          (recur true)
          (do (when interrupted? (.interrupt (Thread/currentThread)))
              (if-let [t (:thrown r)] (throw t) (:value r))))))))

(defn- end-attempt!
  "End the Attempt in `dir` whole. Where its Enclosure's driver ends the members alone
   (`driver-ends?`), end the Enclosure (`end-enclosure!`), its wrapper a member of it. Elsewhere ask
   its wrapper — which forwards it to the Attempt's process — and every other member of its own
   Enclosure (`own-members`) to stop, give them `*kill-grace-ms*` to, then kill the wrapper and what
   a new reading still names a member, wait up to ten seconds for its wrapper to go, and end its
   Enclosure, which holds what no process tree names any more
   [never-kills-to-make-room-stops-for-own-reasons]. A container's
   wrapper records its pid inside the container, so there only the process this launcher started is
   asked. Where its driver never named its members, none is signalled, the wrapper neither: the
   driver ends both. Called through `uninterrupted!`: an interrupt part-way would leave members alive that
   nothing asks to end again."
  [k ^File dir]
  (let [enc (try (:enclosure (edn/read-string (slurp (file-in dir "spec.edn"))))
                 (catch Exception _ nil))
        ^java.lang.ProcessHandle ph
        (or (some-> ^Process (get @live-attempts k) .toHandle)
            (when-not (container? enc)
              (some-> (read-trimmed (file-in dir "pid")) parse-long java.lang.ProcessHandle/of (.orElse nil))))
        gone? #(not (.isAlive ph))]
    (when-let [ds (when (and ph (not (driver-ends? enc))) (own-members ph enc (+ (System/currentTimeMillis) (long *kill-grace-ms*))))]
      (let [until (+ (System/currentTimeMillis) (long *kill-grace-ms*))]
        (.destroy ph)
        (doseq [^java.lang.ProcessHandle c ds] (.destroy c))
        (loop [] (when (and (or (not (gone?)) (some #(.isAlive ^java.lang.ProcessHandle %) ds))
                            (< (System/currentTimeMillis) until))
                   (Thread/sleep 100) (recur)))
        ;; What outlived its grace goes now, by a new reading: a member of the first may be another
        ;; Enclosure's since. With no Enclosure there is no other's, and a descendant the wrapper's
        ;; end orphaned is only in the first.
        (.destroyForcibly ph)
        (doseq [^java.lang.ProcessHandle c (distinct (concat (when-not enc ds) (own-members ph enc (+ (System/currentTimeMillis) (long *kill-grace-ms*)))))]
          (.destroyForcibly c)))
      (loop [n 0] (when (and (< n 40) (not (gone?))) (Thread/sleep 250) (recur (inc n)))))
    (when-let [id (:id enc)] (end-enclosure! id))))

(defn- over-cap?
  "Whether a watchdog-enforced Enclosure's members use more memory than its cap, by its sample
   `usage`."
  [{:keys [caps capabilities]} usage]
  (when (and (= :watchdog (:enforcement capabilities)) (:memory caps))
    (let [v (or (get-in usage [:mem-peak :value]) (get-in usage [:mem-bytes :value]))]
      (and v (> v (:memory caps))))))

(defn- larger-figure
  "Two readings of one usage figure of one Enclosure as one: the larger value — a consumption only
   grows over a life, and the largest level is its peak — partial where either was."
  [x y]
  {:value   (let [u (:value x) v (:value y)] (if (and (int? u) (int? v)) (max u v) (or u v)))
   :partial (boolean (or (:partial x) (:partial y)))})

(defn- retain-usage!
  "Sample Enclosure `enc` now and keep the reading in run directory `dir`, merged figure by figure
   with what was kept before (`larger-figure`), so what an Attempt used while it lived outlasts its
   end — a sample after it exits finds its members gone. Answers the merged reading. An interrupt
   of the awaiting thread is never swallowed here: it is what ends the Attempt on request."
  [^File dir enc]
  (let [f    (file-in dir "usage.edn")
        kept (try (edn/read-string (slurp f)) (catch Exception _ nil))
        now  (try (:usage (enclosure/sample call! (:id enc)))
                  (catch InterruptedException e (throw e))
                  (catch Exception _ nil))
        u    (merge-with larger-figure (or kept {}) (or now {}))]
    (when (seq u) (spit f (pr-str u)))
    u))

(defn ^{:malli/schema [:=> [:cat :Started [:? [:map [:quiet-excused? {:optional true} fn?]]]] :Outcome]}
  await-outcome!
  "Block until a one-shot Attempt ends, watching its start-to-close and heartbeat clocks from its
   committed start — the :started-at its Started carries — and, where its Enclosure's driver
   enforces caps by watchdog, its memory against its cap; its one Outcome. Its Enclosure's usage is
   sampled as it lives and once more at its end, kept for `kept-record` (`retain-usage!`). An Attempt a clock ran
   out on, or whose awaiting thread is interrupted (answered :on-request, the interrupt kept), is
   ended with its tree first.

   `:quiet-excused?`, a no-argument predicate asked once per silence the heartbeat would end, says
   that silence is no stall — an agent composing an answer it does not stream — so only
   start-to-close ends it; should the Attempt write again, its next silence is judged afresh."
  [{:keys [job attempt started-at]} & [{:keys [quiet-excused?]}]]
  (let [k     [job attempt]
        dir   (attempt-dir job attempt)
        spec  (try (edn/read-string (slurp (file-in dir "spec.edn"))) (catch Exception _ {}))
        {:keys [start-to-close heartbeat]} (:timeouts spec)
        enc   (:enclosure spec)
        done! (fn [outcome]
                (when-let [n (cgroup-pid-refusals)] (spit (file-in dir "pid-refusals-after") (str n)))
                ;; an Attempt ended on request is not sampled again: the interrupt is kept
                (when (and enc (not (.isInterrupted (Thread/currentThread)))) (retain-usage! dir enc))
                (swap! live-attempts dissoc k)
                outcome)
        exited (fn []
                 (when-let [^Process p (get @live-attempts k)] (.waitFor p 10 TimeUnit/SECONDS))
                 {:ended :exited :exit (or (some-> (read-trimmed (file-in dir "exit")) parse-long) -1)})]
    (try
      ;; its first sample a second in, so a short Attempt is measured while it lives too
      (loop [last-watch (- (System/currentTimeMillis) (- watchdog-ms 1000)) excused-since nil]
        (let [now (System/currentTimeMillis)
              quiet-since (when heartbeat
                            (let [{:keys [started-ms last-write-ms]} (kept-record job attempt)]
                              (max started-at (or started-ms 0) (or last-write-ms 0))))
              ;; a silence past the heartbeat that was not ended was excused
              excused-next (if (and heartbeat (> (- now quiet-since) heartbeat)) quiet-since excused-since)]
          (cond
            (ended? k dir)
            (done! (exited))

            (and start-to-close (> (- now started-at) start-to-close))
            (do (uninterrupted! #(end-attempt! k dir)) (done! {:ended :clock :clock :start-to-close}))

            (and heartbeat (> (- now quiet-since) heartbeat) (not= excused-since quiet-since)
                 (not (and quiet-excused? (try (quiet-excused?) (catch Exception _ false)))))
            (do (uninterrupted! #(end-attempt! k dir)) (done! {:ended :clock :clock :heartbeat}))

            (and enc (> (- now last-watch) watchdog-ms))
            (do (when (over-cap? enc (retain-usage! dir enc)) (enclosure/end! call! (:id enc)))
                (Thread/sleep poll-ms)
                (recur now excused-next))

            :else
            (do (Thread/sleep poll-ms)
                (recur (if (> (- now last-watch) watchdog-ms) now last-watch) excused-next)))))
      (catch InterruptedException _
        (uninterrupted! #(end-attempt! k dir))
        (.interrupt (Thread/currentThread))
        (done! {:ended :on-request})))))

;; The Enclosure port probes which driver encloses on this host through this launcher's bounded
;; call — once per process, at the first Enclosure it makes [no-manager-no-scope]. That probe is
;; the one bounded call made in no Enclosure on a machine that holds a clutch: it decides how any
;; Enclosure is made, so it precedes the first, the process's own among them; systemd's places
;; the program it runs in a probe scope of its own.
(defn ^{:malli/schema [:=> [:cat [:sequential :string] :map] :CallResult]}
  probe-call!
  "A bounded call of `argv` under `opts`, as `call!` describes it, made in no Enclosure: the host
   probe's alone, which decides how any Enclosure is made and so precedes the first. Handed to the
   Enclosure port below; nothing else calls it."
  [argv opts]
  (run-call argv opts {}))

(enclosure/bind-call! probe-call!)
