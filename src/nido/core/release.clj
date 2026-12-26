(ns nido.core.release
  "The core daemon as it runs: one release of the code, assembled from the core's modules, started
   by the supervisor, and replaced only through a gated restart.

   Where it lives, under the nido home's `core/`:
     core.db               the store
     core.sock             the command socket
     read.sock             the read socket: every read and the feed (`nido.core.read`)
     turns/                the turns' run directories
     workstreams/<ws>/     a conductor turn's working directory
     releases/<rev>/       one release: deps.edn, src/, resources/
     current, previous     links to the release the core and the intake host run and the one
                           before it
     dashboard,            links to the release the dashboard runs and the one before it: the
     dashboard-previous    same as current, but after a Surface-only landing (`move-dashboard!`)
     release.edn           {:rev :pid :started-at}, written once the socket is bound
     readings/             what the readings' engine keeps of its state, made again from the log
     derivation.edn        what that engine is doing (`nido.core.derivation`)
     stopped.edn           {:at epoch-ms}, written as a daemon that served stops; read and removed
                           by the next start

   A START is the only recovery path (see `run!`): open the store, pass the health gate, take what
   the last stop left in the core's cgroup (`sweep!`), run the reaper once — every Job the last core
   launched is ended with its Enclosure, its Launcher gone —
   resume every review claim that held at the last stop (`resume-claims!`), hand the rules and the
   provisioner every workstream not closed, and only then bind the socket. Nothing is committed before the gate passes
   but its clutch's operator, recorded once so the gate's probes run in its Enclosure, and nothing
   needs a shutdown step.

   An UPGRADE (`upgrade!`) is one restart of all three of a clutch's services onto a new release
   that keeps the previous one: the new release goes live only once its daemon binds the socket
   and the intake host and the dashboard both serve on it, and otherwise the previous release is
   restored and all three started on it. A DASHBOARD MOVE (`move-dashboard!`) installs a release
   and restarts the dashboard alone onto it, through its own link, leaving the core, the intake
   host and `current` as they are. Every state is folded from the log when the store opens, so a
   release that changes the fold needs nothing rebuilt. The restart ends the turns that were
   running; the core that starts records their outcomes, as any start does.

   This namespace loads under bb, for the upgrade verb; the daemon's parts are required only when
   it runs."
  (:refer-clojure :exclude [run!])
  (:require [clojure.edn :as edn]
            [nido.core.code-key :as code-key]
            [nido.core.readings :as readings]
            [nido.core.policy :as policy]
            [nido.core.sqlite :as sqlite]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.string :as str]
            [nido.platform.clutch :as clutch]
            [nido.platform.launch :as launch]
            [nido.platform.process :as proc]))

;; ── where it lives ───────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat] :string]} nido-home
  "The current clutch's home, as platform-clutch resolves it."
  []
  (let [[tag v] (clutch/current)]
    (case tag :clutch (:home v) :legacy v :refused (throw (ex-info (:why v) (assoc v :refused :no-clutch))))))

(defn ^{:malli/schema [:=> [:cat [:? :string]] :map]} paths
  "The core's paths under nido home `home`."
  ([] (paths (nido-home)))
  ([home]
   (let [core (str home "/core")]
     {:home home :core core :db (str core "/core.db") :socket (str core "/core.sock") :read-socket (str core "/read.sock")
      :turns (str core "/turns") :workstreams (str core "/workstreams") :images (str core "/images")
      :releases (str core "/releases") :current (str core "/current") :previous (str core "/previous")
      :dashboard (str core "/dashboard") :dashboard-previous (str core "/dashboard-previous")
      :release-file (str core "/release.edn") :stopped-file (str core "/stopped.edn")
      :operator-file (str core "/operator.edn")})))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe [:map [:id :string] [:at :int]]]]} operator-of
  "Its clutch's :operator Owner as the store under nido home `home` holds it — {:id :at}, read from
   the record the core writes once its store holds that Owner (`:operator-file`), in this process —
   or nil when the store holds none yet, or none was ever opened there: what a verb run while no
   core answers confirms the Owner durable by, without starting a process [owned-before-it-exists]."
  [home]
  (let [f (io/file (:operator-file (paths home)))]
    (when (.isFile f)
      (let [m (try (edn/read-string (slurp f)) (catch Exception _ nil))]
        (when (and (string? (:id m)) (int? (:at m))) (select-keys m [:id :at]))))))

(defn ^{:malli/schema [:=> [:cat :string :string [:map-of :string :string]] :nil]} set-up!
  "The first act of a verb that sets up the clutch under nido home `home` — `bb nido:core:install`,
   `bb nido:clutch:adopt`, `bb nido:clutch:import`: where its store records no operator yet, open
   that store and record its :operator Owner in it, by this namespace's `setup` run from nido
   checkout `dir`, acting for the clutch `env` names (`nido.platform.clutch/child-env`) — the
   store opens only in a JVM — before the verb starts any of the clutch's
   services or helpers or makes any other bounded call [operator-enclosure]. That one call is the
   setup itself, made while no Owner can be confirmed (`launch/*bootstrapping*`); every call after
   it asks the recorder port, which the record it wrote answers. Throws, saying why, when the
   setup fails or records no operator, and — making nothing — when `home` is no existing directory:
   a setup never creates the home it sets up, so no machine directory reads as a home for it.
   Does nothing where the store records one."
  [home dir env]
  (when-not (.isDirectory (io/file home))
    (throw (ex-info (str "no clutch home at " home " to set up — a setup makes none")
                    {:refused :no-home :home home})))
  (when-not (operator-of home)
    (let [r (binding [launch/*bootstrapping* true]
              (launch/call! ["clojure" "-M" "-m" "nido.core.release" "setup"]
                            {:timeout-ms (* 10 60 1000) :dir dir
                             :env (assoc env "NIDO_HOME" home)}))]
      (when-not (and (zero? (or (:exit r) -1)) (operator-of home))
        (throw (ex-info (str "setting up the clutch under " home " failed: "
                             (str/trim (str (or (:message r) "") (:err r) (:out r))))
                        {:refused :setup-failed :home home})))))
  nil)

(defn- link-target [link]
  (let [p (.toPath (io/file link))]
    (when (java.nio.file.Files/isSymbolicLink p)
      (str (java.nio.file.Files/readSymbolicLink p)))))

(defn- relink! [link target]
  (let [p (.toPath (io/file link))]
    (java.nio.file.Files/deleteIfExists p)
    (when target
      (java.nio.file.Files/createSymbolicLink p (.toPath (io/file target))
                                              (make-array java.nio.file.attribute.FileAttribute 0)))))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :string]]} current-release
  "The directory of the release `current` points at, or nil."
  [ps]
  (link-target (:current ps)))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :string]]} dashboard-release
  "The directory of the release the dashboard runs: the one its own link `dashboard` points at, or,
   where that link is absent — a clutch installed before the dashboard had one — the one `current`
   points at; nil when neither points anywhere."
  [ps]
  (or (link-target (:dashboard ps)) (current-release ps)))

;; ── the health gate ──────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :string :string] [:maybe :string]]} on-path
  "The executable `cmd` names as a process whose PATH is `path-env` would find it: `cmd` itself when
   it names a directory, else the first executable file of that name in `path-env`'s directories;
   nil when there is none."
  [cmd path-env]
  (if (str/includes? cmd "/")
    (when (.canExecute (io/file cmd)) cmd)
    (some (fn [d] (let [f (io/file d cmd)] (when (and (.isFile f) (.canExecute f)) (str f))))
          (remove str/blank? (str/split (str path-env) #":")))))

(defn- answers? [argv env]
  (try (= 0 (:exit (launch/call! (vec argv) {:timeout-ms 120000 :err :out :env env})))
       (catch Exception _ false)))

(defn- commit-gate-argv [nido-dir bb-bin]
  [(or bb-bin "bb") "--config" (str nido-dir "/bb.edn") "nido:commit:gate:settings"])

(defn ^{:malli/schema [:=> [:cat [:maybe :string] [:maybe :string]] [:maybe :map]]} commit-gate-hooks
  "The hook entries that put nido's commit gate on a run, by event, as `nido:commit:gate:settings`
   of nido checkout `nido-dir` prints them, run with `bb-bin` (bb on the PATH when nil); nil when it
   fails or prints none. The gate is the session band's, which the core may not require, so it is
   asked of nido's own verb. A run loads no local settings, so the gate a session's directory holds
   never reaches it: a core without these entries would run every turn ungated."
  [nido-dir bb-bin]
  (try
    (let [r (launch/call! (commit-gate-argv nido-dir bb-bin) {:timeout-ms 120000 :env (clutch/child-env)})
          h (when (= 0 (:exit r))
              (:hooks ((requiring-resolve 'clojure.data.json/read-str) (str (:out r)) :key-fn keyword)))]
      (when (seq (:PreToolUse h)) h))
    (catch Exception _ nil)))

(defn ^{:malli/schema [:=> [:cat [:maybe :string] [:maybe :string]] :map]} gate-probes
  "The probes the gate of a core run from nido checkout `nido-dir` asks, as {what argv}: the
   check of each provider that runs Turns, the session verb and the verb that prints the commit
   gate's settings, run with `bb-bin` (bb on the PATH when nil)."
  [nido-dir bb-bin]
  (assoc ((requiring-resolve 'nido.executor.registry/probes))
         :commit-gate (commit-gate-argv nido-dir bb-bin)
         :session-verb [(or bb-bin "bb") "--config" (str nido-dir "/bb.edn")
                        "nido:session:provision" ":check" "true"]))

(defn ^{:malli/schema [:=> [:cat :any :map] [:sequential :map]]} gate
  "Why this release may not serve, as data; empty when it may: each executor and the session verb
   answer. The store `s` opened (its log replayed, every stream folded from it) before it is asked.
   `probes` names the executors' and verb's argv. Given `path-env`, each probe is run as a process
   whose PATH is that would run it — its command found on that PATH, or {:problem :not-on-path} —
   which is how an upgrade asks, before it stops anything, whether the PATH it gives the services
   reaches what this gate asks for; without it, under this process's own."
  [_s {:keys [probes path-env]}]
  (vec (for [[what argv] probes
             :let [found (if path-env (on-path (first argv) path-env) (first argv))]
             :when (or (nil? found)
                       (not (answers? (assoc (vec argv) 0 found)
                                      (cond-> (clutch/child-env) path-env (assoc "PATH" path-env)))))]
         (if found
           {:problem :does-not-answer :what what}
           {:problem :not-on-path :what what :command (first argv)}))))

;; ── a start ──────────────────────────────────────────────────────────────────

(defn- start-gate
  "What a start comes to: `{:refused problems}` when the gate found `problems` or, asked by
   `read-hooks`, nido's own checkout gives no commit gate to put on the runs; else `{:hooks h}`. A
   nil `read-hooks` is a core handed its executors, which carry what their maker gave them."
  [problems read-hooks]
  (if (seq problems)
    {:refused problems}
    (let [hooks (when read-hooks (read-hooks))]
      (if (and read-hooks (nil? hooks))
        {:refused [{:problem :no-commit-gate}]}
        {:hooks hooks}))))

(def ^:private refusal-line "gate refused:")

(defn- core-log [ps] (io/file (:core ps) "core.log"))

(defn- start-refusal
  "What the core said in its log, from byte `from` on, of why it would not serve, or nil."
  [ps from]
  (try
    (with-open [f (java.io.RandomAccessFile. (core-log ps) "r")]
      (let [b (byte-array (max 0 (- (.length f) from)))]
        (.seek f from)
        (.readFully f b)
        (some->> (str/split-lines (String. b "UTF-8"))
                 (filter #(str/includes? % refusal-line))
                 last
                 (re-find (re-pattern (str refusal-line ".*"))))))
    (catch Exception _ nil)))

(defn- operator-recorded!
  "Record its clutch's :operator Owner in store `s`, under nido home `home`, once — by a writer
   started over `s` for that one command and stopped once it is answered, before the core's own
   writer starts, since the gate's probes already run in its Enclosure: so even this commit is
   core-writer's [one-coordination-writer] — then
   write the record `operator-of` reads, and answer the recorder port this core binds
   platform-launch to: an Owner is durable when `s` holds its stream, its clutch's operator or a
   Session; any other owns no process that is no Job's Attempt [owned-before-it-exists]. A Job's
   Attempt binds its own recorder."
  [s home]
  (let [req   #(requiring-resolve %)
        k     ((req 'nido.core.client/operator-key))
        state #((req 'nido.core.store/state) s %)]
    (when-not (:operator-stream (state k))
      (let [w ((req 'nido.core.writer/start) s {})]
        (try (deref ((req 'nido.core.writer/submit!) w {:key (str "open-operator/" k) :ws k
                                                        :command {:command :open-operator :operator {:id k}}})
                    60000 nil)
             (finally ((req 'nido.core.writer/stop!) w)))))
    ;; Written only once the store holds it, and replaced whole, so a reader sees it or nothing.
    (when-let [op (get-in (state k) [:operator-stream])]
      (let [f   (io/file (:operator-file (paths home)))
            tmp (io/file (str f ".tmp"))]
        (io/make-parents f)
        (spit tmp (pr-str {:id (:id op) :at (or (:at op) 0)}))
        (java.nio.file.Files/move (.toPath tmp) (.toPath f)
                                  (into-array java.nio.file.CopyOption
                                              [java.nio.file.StandardCopyOption/REPLACE_EXISTING
                                               java.nio.file.StandardCopyOption/ATOMIC_MOVE]))))
    {:attempt (fn [_] {:recorded :refused :reason :not-a-job-attempt})
     :owner   (fn [{:keys [kind id]}]
                (let [st (try (state (str id)) (catch Exception _ ::unread))
                      at (cond (= ::unread st) ::unread
                               (= :operator kind) (when (= id (get-in st [:operator-stream :id]))
                                                    (get-in st [:operator-stream :at] 0))
                               (= :session kind)  (when (= id (get-in st [:session-stream :id])) 0))]
                  (cond (= ::unread at) {:recorded :unreachable :cause "the core store could not be read"}
                        (nil? at)       {:recorded :refused :reason :owner-not-held}
                        :else           {:recorded :committed :position 0 :committed-at at})))}))

(defn- log [& xs] (binding [*out* *err*] (apply println "nido.core.release:" xs) (flush)))

;; ── what a stop left ─────────────────────────────────────────────────────────

(defn- pids-in
  "Every integer :pid anywhere in `x`, a session record's service or member states, each with the
   key it sits under — the service whose state holds it: [[pid service] …]."
  ([x] (pids-in x nil))
  ([x k]
   (cond (map? x) (concat (when (pos-int? (:pid x)) [[(:pid x) k]])
                          (mapcat (fn [[k' v]] (pids-in v (if (keyword? k') (name k') (str k')))) x))
         (coll? x) (mapcat #(pids-in % k) x)
         :else nil)))

(defn- postmaster-pid [^java.io.File pg-data]
  (try (some-> (io/file pg-data "postmaster.pid") slurp str/split-lines first str/trim parse-long)
       (catch Exception _ nil)))

(def ^:private cluster-homes
  "The homes under the nido home that keep Postgres clusters, each at <home>/<id>/pg-data."
  ["state" "shared" "templates" "test-pg"])

(defn ^{:malli/schema [:=> [:cat :string] [:map-of :int :map]]} session-claims
  "The processes live sessions claim under nido home `home`, each with the owner the record that
   claims it names (`nido.platform.process/scope-name`'s owner): every service pid a session record
   (state/<instance>/session.edn) names, as {:kind :service :parts [<instance> <service>]}, and the
   postmaster of every cluster under the home — the shared clusters', whose sessions name them by
   mode and not by pid, the per-session ones, the templates' and the test clusters' — as
   {:kind :pg :parts [<home> <directory>]}."
  [home]
  (let [kids (fn [d] (or (.listFiles (io/file d)) []))]
    (into {}
          (concat
           (for [^java.io.File d (kids (str home "/state"))
                 :let [f (io/file d "session.edn")]
                 :when (.exists f)
                 [pid svc] (try (pids-in (select-keys (edn/read-string (slurp f)) [:service-states :member-states]))
                                (catch Exception _ nil))]
             [pid {:kind :service :parts [(.getName d) (str svc)]}])
           (for [base cluster-homes
                 ^java.io.File d (kids (str home "/" base))
                 :let [pid (postmaster-pid (io/file d "pg-data"))]
                 :when pid]
             [pid {:kind :pg :parts [base (.getName d)]}])))))

(defn ^{:malli/schema [:=> [:cat :string] [:set :int]]} session-claimed-pids
  "The processes live sessions claim under nido home `home` (`session-claims`)."
  [home]
  (set (keys (session-claims home))))

(defn ^{:malli/schema [:=> [:cat :map] [:vector :int]]} leftovers
  "Of `in-cgroup`, the pids in the core's cgroup, those the start sweep takes: every one but the
   core's own (`own`) and its descendants, and the roots `claimed` — running runs' wrappers, live
   sessions' services — with theirs, each read through `descendants` (pid -> pids) at this moment."
  [{:keys [own in-cgroup claimed descendants]}]
  (let [spared (into #{} (mapcat #(cons % (descendants %))) (cons own claimed))]
    (vec (remove spared in-cgroup))))

(defn- descendants-of [pid]
  (if-let [ph (.orElse (java.lang.ProcessHandle/of pid) nil)]
    (mapv #(.pid ^java.lang.ProcessHandle %) (iterator-seq (.iterator (.descendants ^java.lang.ProcessHandle ph))))
    []))

(defn ^{:malli/schema [:=> [:cat :map [:sequential :int]] :any]} sweep!
  "Take what a stop left in the core's unit — the current clutch's core service
   (`nido.platform.clutch/service-name`), nido-core.service for the legacy home: end every process in the core's cgroup other than this
   JVM that neither a run in `run-pids` (its wrapper with its descendants; the start names none,
   since it takes no run back) nor a live session (`session-claimed-pids`) claims, judged now — a SIGTERM, then a kill five seconds
   on. The unit keeps KillMode=process, so its stop only ever kills the JVM; whatever any stop left
   goes here. Only the unit's own main process sweeps — systemd names it in SYSTEMD_EXEC_PID,
   which its children inherit but whose value is not theirs — and only in that unit: run
   anywhere else, or as anything the core started, its cgroup is somebody else's."
  [ps run-pids]
  (let [own (.pid (java.lang.ProcessHandle/current))
        cg (proc/cgroup-of own)
        unit (try (str (:unit (clutch/service-name :core)) ".service") (catch Exception _ nil))]
    (when (and cg unit (str/ends-with? cg (str "/" unit))
               (= (str own) (System/getenv "SYSTEMD_EXEC_PID")))
      (let [takes (leftovers {:own own :in-cgroup (proc/cgroup-pids cg)
                              :claimed (into (vec run-pids) (session-claimed-pids (:home ps)))
                              :descendants descendants-of})
            hs (keep #(.orElse (java.lang.ProcessHandle/of %) nil) takes)]
        (when (seq takes)
          (log "taking" (count takes) "processes a stop left in" (str unit ":") (pr-str takes))
          (doseq [^java.lang.ProcessHandle h hs] (.destroy h))
          (let [end (+ (System/currentTimeMillis) 5000)]
            (loop [] (when (and (some #(.isAlive ^java.lang.ProcessHandle %) hs) (< (System/currentTimeMillis) end))
                       (Thread/sleep 100) (recur))))
          (doseq [^java.lang.ProcessHandle h hs :when (.isAlive h)] (.destroyForcibly h)))
        takes))))

(defn- with-awaited-attempts
  "The streams of `wss` ({:ws :state}) whose state records a Job whose Attempt the core awaits
   (`nido.core.domain/attempt-awaited?`): the ones a starting executor is handed. Closed ones too —
   a workstream can close while its Job runs, as a landing's own `land:record` closes it."
  [wss]
  (filter (fn [{:keys [state]}] (some (requiring-resolve 'nido.core.domain/attempt-awaited?) (vals (:jobs state)))) wss))

(defn- host-boot-id
  "This host boot's id as the kernel gives it — Linux's /proc/sys/kernel/random/boot_id, macOS's
   kern.bootsessionuuid — or nil when it cannot be read. `nido.platform.process/host-boot` reads
   the same under bb; this JVM has no babashka to load it with. The id, never the boot time: macOS
   moves kern.boottime when it corrects the clock, within one boot."
  []
  (try
    (let [f (io/file "/proc/sys/kernel/random/boot_id")
          raw (if (.exists f)
                (slurp f)
                (let [r (launch/call! ["/usr/sbin/sysctl" "-n" "kern.bootsessionuuid"] {:timeout-ms 30000})]
                  (str (:out r))))]
      (not-empty (str/trim raw)))
    (catch Exception _ nil)))

(defn ^{:malli/schema [:=> [:cat :string [:sequential :map]] [:sequential :map]]} sessions-lost
  "The keyed commands recording lost, at host boot `boot-id`, the session of every open unit
   `wss` ([{:ws :state}]) records ready: nothing a host ran survives its boot. Keyed by the boot,
   so a daemon started again within it records nothing twice."
  [boot-id wss]
  (for [{:keys [ws state]} wss
        :when (not (:closed? state))
        u (sort-by :id (vals (:units state)))
        :when (and (= :open (:status u)) (= :ready (get-in u [:session :status])))]
    {:key (str "boot/" boot-id "/" ws "/" (:id u)) :ws ws
     :command {:command :record-session-lost :unit (:id u)}}))

(defn- account-for-boot!
  "Record lost every ready session of an open unit when the host booted since the boot recorded
   in `boot-file`, then record this one. The boot is recorded only once those commands are
   answered, so a daemon killed before then records them at its next start. A home with no boot
   recorded yet assumes nothing: it records this boot and loses no session."
  [boot-file submit wss]
  (when-let [boot (host-boot-id)]
    (let [was (try (:id (edn/read-string (slurp boot-file))) (catch Exception _ nil))]
      (when (and was (not= was boot))
        (let [cs (sessions-lost boot wss)]
          (log "host booted since the last start: recording" (count cs) "sessions lost")
          (doseq [p (mapv submit cs)] (deref p 60000 nil))))
      (spit boot-file (pr-str {:id boot})))))

(defn- resume-claims!
  "Resume every review claim's lease that held when the daemon last stopped, as `stopped-file`
   records it, then remove the record: the core heard no renewal while it was stopped. Each is its
   holder's renewal for the time it had left, a command `submit` hands the writer, so control's
   leases are written by the writer alone [one-coordination-writer]. Removed first, so a daemon
   killed meanwhile never resumes a lease twice; one that resumed none, like a stop that left no
   record — a crash, or a kill — still lapses no lease in the grace after its start, which its
   holder renews within."
  [stopped-file store submit]
  (when-let [at (try (:at (edn/read-string (slurp stopped-file))) (catch Exception _ nil))]
    (io/delete-file stopped-file true)
    (let [cmds ((requiring-resolve 'nido.core.domain/claims-resuming)
                ((requiring-resolve 'nido.core.store/leases) store) at)
          n (count (filter #(contains? (deref % 60000 nil) :events) (mapv submit cmds)))]
      (when (pos? n) (log "resuming" n "review claims that held at the last stop")))))

(defn- parent-depth
  "How many owning Jobs' leases lie above `k` in `desired` ({lease-key {:parent …}}): a lease is
   taken after its parent's, so it nests in it."
  [desired k]
  (loop [k k n 0]
    (if-let [p (and (< n 64) (get-in desired [k :parent]))] (recur p (inc n)) n)))

(def ^:private measured-cpu-ms
  "How long a JobType's measured CPU figure is kept before its rows are read again."
  600000)

(def ^:private measured-window-ms
  "The span of AccountingRows a JobType's CPU figure is measured over: fourteen days."
  (* 14 86400000))

(defn- measured-cpu
  "(fn [type]) -> the centicores a Job of `type` requests as its rows of the last fourteen days
   measured it (`nido.core.job/cpu-request`) — never below its static figure — read through
   `rows-of` (fn [from to]) at most once every `measured-cpu-ms` for every JobType at once. A read
   that throws keeps the figures it had, and with none, the static figure stands."
  [rows-of]
  (let [cache (atom nil)]
    (fn [type]
      (let [now (System/currentTimeMillis)
            {:keys [at by-type]} @cache]
        (when (or (nil? at) (> (- now at) measured-cpu-ms))
          (reset! cache {:at now
                         :by-type (try (group-by :type (rows-of (- now measured-window-ms) now))
                                       (catch Throwable t
                                         (log "reading the rows CPU is measured from failed:" (.getMessage t))
                                         by-type))}))
        (:amount ((requiring-resolve 'nido.core.job/cpu-request) type (vec (get (:by-type @cache) type))))))))

(def ^:private job-type-kinds
  "The admission kind a Job of each JobType runs as on the machine's gate, where it is not the
   kind its memory Request names: a :fukan-check Job runs a fukan process, admitted against the
   :fukan kind's request, never the agent's."
  {:fukan-check :fukan})

(def ^:private ^:dynamic *probe-ms*
  "How often the machine port asks an Enclosure a lease awaits whether a process runs in it yet. A
   test seam: only a test binds it shorter, around the port's construction."
  5000)

(defn- machine-port
  "The dispatcher's machine port over the machine's gate (platform-admission), for each Job's
   memory and CPU as one start: `:hold!` takes a lease at once or answers that it cannot — once per
   key, a key already held answering held, and nested only in the lease of the Job that owns it,
   never in another this process holds — and `:sync!` names, for each running Job whose Attempt is
   recorded, its Enclosure as its lease's container, once a process runs in it — as `:expect!`'s
   probe does, every few seconds from the Attempt's record on, with no commit to prompt it. From then on whether
   the lease holds is the kernel's to say: it holds while that Enclosure has a process [held-is-read-off-the-kernel], so it
   outlives this process, and what the Enclosure uses is netted off what it owes. Each lease is
   taken under its key, prefixed with this clutch's home, so a core that starts again finds the
   leases a core before it took (`admission/keyed`) and admits none of them twice; a running Job
   whose lease is gone — taken by a core that stopped before naming its container — has one taken
   for it, nested as `:hold!` nests, and where the gate cannot admit it at once the next sync asks
   again. A lease no running Job wants is withdrawn once it is past a minute's grace, while the
   admission it was taken for commits; one naming an Enclosure is left to end with it. A start's
   CPU is the centicores its Job requests — as declared where its opener declared them, else raised
   to what `cpu-of` (fn [type]) measured its JobType at. A kind the gate's cost table lacks
   requests the memory cap of the Enclosure the Job's opener starts it in, where its memory Request
   names one, else the gate's own :job cap [request-is-the-kinds-peak]. Its kind is its JobType's
   (`job-type-kinds`), else the one its memory Request names; its admission class the one the
   dispatcher stamped from the Job's committed state, which orders it among the gate's waiters
   [order-is-class-then-arrival-core-stamps-class]. `held-of` (fn [ws]) answers the starts stream
   `ws`'s committed state holds now ({key start}, as a sync is handed them): what `:expect!` reads
   of a Job it holds no lease for, since its Attempt's record is committed before it is asked.
   Absent, or throwing, every such Job's Attempt is refused."
  [cpu-of & [held-of]]
  (let [req     #(requiring-resolve %)
        leases  (atom {})
        grace   (policy/of [:machine :lease-grace-ms])
        probe-ms *probe-ms*
        gate-key (let [home (try (nido-home) (catch Throwable _ ""))] #(str home "#" %))
        ;; A lease a core before this one took under the same key, still held: adopted, not taken
        ;; again.
        adopt!  (fn [k]
                  (when-let [l (try ((req 'nido.platform.admission/keyed) (gate-key k))
                                    (catch Throwable t (log "reading the gate's leases failed:" (.getMessage t)) nil))]
                    (swap! leases assoc k {:lease l :at (System/currentTimeMillis) :contained? (boolean (:container l))})
                    l))
        ;; Nested only in the lease of the Job that owns it, never in whatever lease this process
        ;; happens to hold: independent Jobs reserve side by side.
        take!   (fn [k {:keys [kind parent cpu type declared? class arrival cap-bytes]}]
                  (or (adopt! k)
                      (let [kind (get job-type-kinds type kind)
                            nest (when parent
                                   ;; its owner's lease, held here or — a core that started
                                   ;; again before a sync adopted it — still on the gate
                                   (:id (or (some-> (@leases parent) :lease) (adopt! parent))))
                            cpu  (cond
                                   (nil? cpu) nil
                                   declared?  cpu
                                   :else      (max cpu (or (try (cpu-of type) (catch Throwable _ nil)) 0)))
                            r ((req 'nido.platform.admission/try-admit!) kind
                               (cond-> {:nest? false :key (gate-key k)}
                                 ;; the class the core stamped from the Job's committed state
                                 class (assoc :class class)
                                 ;; its opening, so the gate orders the Jobs as this dispatcher asks
                                 arrival (assoc :arrival arrival)
                                 nest (assoc :nested-in nest)
                                 cpu  (assoc :cpu cpu)
                                 ;; the cap of the Enclosure its opener starts it in: what a kind
                                 ;; the cost table lacks requests [request-is-the-kinds-peak]
                                 (pos-int? cap-bytes) (assoc :cap-bytes cap-bytes)))]
                        (when-not (:starved r)
                          (swap! leases assoc k {:lease r :at (System/currentTimeMillis)}))
                        r)))
        ;; Lease `k`'s Enclosure named as its container where a process runs in it now — never an
        ;; empty one, which reads as ended. True once named; a lease withdrawn meanwhile is not
        ;; taken back.
        name!   (fn [k enclosure]
                  (let [{:keys [lease contained?]} (get @leases k)]
                    (cond
                      (nil? lease) false
                      contained?   true
                      (seq (:members ((req 'nido.platform.enclosure/members) (req 'nido.platform.launch/call!) enclosure)))
                      (let [named ((req 'nido.platform.admission/contain!) lease {:enclosure enclosure})]
                        (swap! leases (fn [m] (cond-> m (contains? m k) (update k assoc :lease named :contained? true))))
                        true)
                      :else false)))
        ;; Asked every `probe-ms` until a process runs in the Enclosure and it is named, or the lease
        ;; is withdrawn: naming waits on no commit, so a Job whose process starts after the last
        ;; sync has its Enclosure named all the same.
        await!  (fn [k enclosure]
                  (doto (Thread. ^Runnable
                                 (fn []
                                   (loop []
                                     (Thread/sleep (long probe-ms))
                                     (when (and (contains? @leases k)
                                                (not (try (name! k enclosure)
                                                          (catch Throwable t
                                                            (log "naming a lease's Enclosure failed:" (.getMessage t))
                                                            false))))
                                       (recur))))
                                 (str "nido-lease-await-" k))
                    (.setDaemon true)
                    (.start)))
        newest  (fn [prefix ks]
                  (->> ks
                       (filter #(str/starts-with? % prefix))
                       (sort-by #(or (parse-long (subs % (count prefix))) -1))
                       last))
        ;; The key of the lease Job `job` of stream `ws` holds here, taken now where it holds none
        ;; and its stream's committed state says it has machine-scope Requests; nil for a Job that
        ;; has none. A Job a core before this one took a lease for and stopped, or whose lease was
        ;; withdrawn, is admitted now if the gate admits it at once — never left to start
        ;; unadmitted for a later sync to lease [bypass-is-closed]: which Jobs have them is read
        ;; off the stream's committed state, never off a sync, whose snapshot can omit a Job it
        ;; has not been handed yet. Nothing here waits — an Attempt's clock runs from its record
        ;; [waiting-spends-no-wall-clock-turn] — so one the gate cannot admit now, or one whose
        ;; state cannot be read, throws.
        ensure! (fn [ws job]
                  (let [prefix (str ws "/" job "/")]
                    (or (newest prefix (keys @leases))
                        (let [d (if held-of
                                  (held-of ws)
                                  (throw (ex-info (str "nothing reads whether Job " job " holds a lease")
                                                  {:ws ws :job job})))]
                          (when-let [dk (newest prefix (keys d))]
                            (if (:starved (take! dk (get d dk)))
                              (throw (ex-info (str "the gate did not admit Job " job "'s lease: its Attempt does not start unadmitted")
                                              {:ws ws :job job :key dk :not-admitted true}))
                              dk))))))
        ;; Lease `k` claimed for an Attempt about to be recorded or just recorded: a sync does not
        ;; withdraw it before its grace runs again from now. Answers what was held under `k`.
        claim!  (fn [k]
                  (get (first (swap-vals! leases #(cond-> % (contains? % k)
                                                    (assoc-in [k :expected-at] (System/currentTimeMillis)))))
                       k))]
    {;; Before Job `job` of stream `ws`'s Attempt is recorded: its lease held — taken now where
     ;; none is held here (`ensure!`) — and claimed, so the record that follows finds it. Throws,
     ;; recording nothing, where the gate does not admit it at once: the record is then never
     ;; submitted, so no Attempt is committed that could start unadmitted, and its starter gives the
     ;; Job's admission back (`:unadmit-job`), so it waits Starved and the dispatcher asks again.
     :admit! (fn [ws job]
               (when-let [k (ensure! ws job)]
                 (claim! k)
                 k))
     ;; The Enclosure an Attempt of Job `job` of stream `ws` is recorded to run in, named on that
     ;; Job's lease as awaited before its process can start: a core that stops before naming it
     ;; once a process runs there leaves a lease the kernel still holds [held-is-read-off-the-kernel].
     ;; `starter`, where its record names one on this host, is the process that will start it
     ;; ({:pid :start}): the lease awaits it for as long as that process lives.
     :expect! (fn [ws job enclosure & [starter]]
                (let [k (ensure! ws job)
                      ;; Claimed for this Attempt in the same step that reads it, so a sync that
                      ;; would withdraw it — its Job's admission is committed, but not yet in the
                      ;; states the sync was handed, and the lease is past its grace — leaves it
                      ;; held: it is this Attempt's, and the Attempt's record is committed.
                      claimed (when k (claim! k))]
                  (when (and k (nil? claimed))
                    ;; withdrawn between finding it and claiming it: no lease covers the Attempt
                    (throw (ex-info (str "the lease " k " was withdrawn before its Attempt's Enclosure was named")
                                    {:key k :enclosure enclosure})))
                  (when-let [{:keys [lease contained?]} claimed]
                    ;; Thrown, never logged and passed over: a lease that does not await the
                    ;; Enclosure must not let its Attempt's process start (`attempt-awaited`).
                    (when-not contained?
                      ((req 'nido.platform.admission/contain!) lease
                       (cond-> {:enclosure enclosure :awaiting? true}
                         starter (assoc :starter starter)))
                      (await! k enclosure)))))
     :hold! (fn [k start]
              (if (contains? @leases k)
                ;; Dispatched again before its admission was published: the lease it took holds.
                true
                (not (:starved (take! k start)))))
     :sync! (fn [desired]
              (let [now (System/currentTimeMillis)
                    ;; A lease an Attempt's record claimed (`:expect!`) and no sync has seen yet
                    ;; gets its grace again from that claim: its Job's admission is committed,
                    ;; only not yet in the states handed here.
                    stale? (fn [k {:keys [at seen? expected-at]}]
                             (and (not (contains? desired k))
                                  (or seen?
                                      (> (- now (max at (or expected-at 0))) grace))))
                    ;; Withdrawn in one step against `:expect!`'s claim, so a lease is never
                    ;; withdrawn between that claim and the naming it was claimed for.
                    [before _] (swap-vals! leases #(into {} (remove (fn [[k v]] (stale? k v))) %))]
                (doseq [[k {:keys [lease] :as v}] before
                        :when (stale? k v)]
                  ;; Withdrawn only where no Enclosure is named: a named one ends with its work.
                  (try ((req 'nido.platform.admission/release!) lease)
                       (catch Throwable t (log "releasing a memory lease failed:" (.getMessage t)))))
                (doseq [k (sort-by #(parent-depth desired %) (keys desired))
                        :when (not (contains? @leases k))]
                  (try (take! k (get desired k))
                       (catch Throwable t (log "taking a running Job's memory lease failed:" (.getMessage t)))))
                (doseq [[k {:keys [enclosure]}] desired
                        :let [{:keys [lease contained?]} (get @leases k)]
                        :when lease]
                  (swap! leases assoc-in [k :seen?] true)
                  ;; Named once a process runs in it: an empty Enclosure reads as ended. Asked
                  ;; again no sooner than `probe-ms`, so an Attempt yet to start costs one reading.
                  (when (and enclosure (not contained?)
                             (> (- now (or (:probed-at (get @leases k)) 0)) probe-ms))
                    (swap! leases assoc-in [k :probed-at] now)
                    (try (name! k enclosure)
                         (catch Throwable t (log "naming a lease's Enclosure failed:" (.getMessage t))))))))}))

(defn- record-release!
  "Record release `rev` as the one this core runs, on the domain's release stream, once its writer
   runs and before it serves: what a reader of the running release reads, rather than the home's
   core/current. A release already recorded as running is refused as unchanged and records nothing;
   any other answer is logged, and the core serves regardless."
  [submit rev]
  (when (and (string? rev) (seq rev))
    (let [o (deref (submit {:key (str "release/" rev "/" (System/currentTimeMillis))
                            :ws @(requiring-resolve 'nido.core.domain/release-stream)
                            :command {:command :record-running-release :release rev}})
                   60000 nil)]
      (when-not (or (contains? o :events) (= :release-unchanged (get-in o [:refused :reason])))
        (log "recording the running release" rev "failed:" (pr-str o))))))

(defn- transcript-metered
  "`submit` with every command that reports the end of an Attempt (one carrying :measured and naming
   its :job) metered from its conversation's transcript [every-attempt-is-metered]: the tokens
   `tokens-of` (fn [conversation since-ms]) reads of the conversation the command names, else the
   one the Attempt's record names in `state-of` (fn [ws]), since that record's committed start.
   `tokens-of` answers nil where the host holds no transcript of the conversation, and the tokens
   it spent — none, as {}, where it spent none since that start — where it does. Where neither names
   a conversation, or the host holds no transcript of it, the tokens the executor read stand; a
   transcript held is the count even when it reads none. A read that throws is a read of nothing."
  [submit state-of tokens-of]
  (fn [{:keys [ws command] :as envelope}]
    (submit
     (let [{:keys [job attempt measured]} command
           t      (when (and job (map? measured)) (get-in (state-of ws) [:jobs job]))
           ;; the Attempt reported, which a late report names below its Job's latest
           rec    (or (when (int? attempt) (get-in t [:machine :attempts (dec attempt)]))
                      (some-> (:launch t) (set/rename-keys {:at :started-at})))
           conv   (when (and job (map? measured))
                    (or (:conversation measured) (get-in rec [:executor-state :conversation])))
           since  (:started-at rec)
           read   (when (and (string? conv) (seq conv)
                             ;; with no start to count from, only a first Attempt's whole
                             ;; conversation is its own
                             (or since (= 1 (or attempt 1))))
                    (try (tokens-of conv since) (catch Throwable _ nil)))]
       (if (map? read)
         (assoc-in envelope [:command :measured :tokens] read)
         envelope)))))

(defn- transcript-held?
  "Whether the host holds a transcript of conversation `id`: a Claude Code conversation's under
   `claude-root`, or a Codex conversation's rollout under `codex-root`."
  [claude-root codex-root id]
  (boolean
   (or (some (fn [^java.io.File d] (.isFile (io/file d (str id ".jsonl"))))
             (.listFiles (io/file claude-root)))
       (some (fn [^java.io.File f] (let [n (.getName f)]
                                     (and (str/starts-with? n "rollout-") (str/ends-with? n (str id ".jsonl")))))
             (file-seq (io/file codex-root))))))

(def ^:private this-host
  (delay (or (System/getenv "HOSTNAME")
             (try (.getHostName (java.net.InetAddress/getLocalHost)) (catch Exception _ nil))
             "localhost")))

(defn- starter-of
  "The process that will start an Attempt recorded as `bound`, as a lease names it ({:pid :start}):
   its Launcher where that runs on this host, else nil."
  [bound]
  (let [{:keys [host pid process-started]} (:launcher bound)]
    (when (and (int? pid) (= host @this-host))
      (cond-> {:pid pid} (and (int? process-started) (pos? process-started)) (assoc :start process-started)))))

(defn- attempt-awaited
  "`submit` with every Attempt's record (`:record-attempt`), once committed, naming the Enclosure it
   records as awaited on its Job's lease (`expect!`, fn [ws job enclosure starter]) — awaited for as
   long as the Launcher it records lives, so one slow to start its process finds its lease held —
   before its outcome is
   answered — so before whoever recorded it can start a process there: whatever runs in that
   Enclosure holds the lease through a core that stops before the dispatcher names it. Where
   naming it fails, the record is answered refused (`:lease-not-awaited`) and, the record having
   committed, its Attempt is recorded ended :failed for want of the host's resources
   (`:resource-exhausted`), so its Job is tried again later rather than left running with no process;
   where its commit is not answered in time, unanswered: neither lets a process start.

   Given `admit!` (fn [ws job]), the whole handoff happens before the record is submitted: its
   Job's lease is held — taken now for a Job whose lease a core before this one took and lost —
   and the Enclosure named on it as awaited, so a Job the gate does not admit at once, or whose
   lease cannot await its Enclosure, is answered refused (`:not-admitted`) with nothing committed:
   no Attempt is recorded that could start unadmitted, nor ended to fail its Job for good — the
   domain retries only a conductor's Job an Attempt ended so — and its starter, told so, starts it
   again later, whatever kind of Job it is. Nothing is then left to fail once the record commits.
   A record whose key `decided?` (fn [key]) says the core has already answered is handed to the
   writer with no handoff, so it is answered as it was first, whatever the gate would say now
   [commands-are-keyed]."
  [submit expect! & [admit! decided?]]
  (fn [{:keys [key ws command] :as envelope}]
    (if-let [refused (when (and admit! (= :record-attempt (:command command)) (string? (:enclosure command))
                                (not (and decided? (decided? key))))
                       (try (admit! ws (:job command))
                            (expect! ws (:job command) (:enclosure command) (starter-of (:bound command)))
                            nil
                            (catch Throwable t
                              (log "admitting an Attempt before its record failed:" (.getMessage t))
                              {:refused {:reason :not-admitted :cause (.getMessage t)}})))]
      (doto (promise) (deliver refused))
    (let [p (submit envelope)]
      (if-not (and (nil? admit!) (= :record-attempt (:command command)) (string? (:enclosure command)))
        ;; handed off before the record, where `admit!` is given
        p
        ;; The answer is what lets whoever recorded the Attempt start its process: it is answered
        ;; committed only once the lease awaits the Enclosure. Where that handoff fails — or the
        ;; record's commit is not known — it is answered refused or unanswered, never committed,
        ;; so no process starts outside its Job's lease.
        (let [o (deref p 60000 ::timeout)]
          (cond
            (= ::timeout o)
            (doto (promise) (deliver {:error "the core's writer did not answer in 60s"}))

            (seq (:events o))
            (try (expect! ws (:job command) (:enclosure command) (starter-of (:bound command)))
                 p
                 (catch Throwable t
                   (log "naming an Attempt's Enclosure on its lease failed:" (.getMessage t))
                   ;; The record committed, and no process will start for it: end the Attempt, as
                   ;; its starter would have, so its Job is tried again rather than left running.
                   (try (let [n (:attempt command)]
                          (deref (submit {:key (str "outcome/" ws "/" (:job command) "/" n) :ws ws
                                          :command {:command :record-outcome :job (:job command) :attempt n
                                                    :outcome :failed
                                                    :detail {:reason :resource-exhausted
                                                             :at (System/currentTimeMillis)
                                                             :message (str "not admitted: " (.getMessage t))}}})
                                 60000 nil))
                        (catch Throwable t2
                          (log "ending an Attempt the gate did not admit failed:" (.getMessage t2))))
                   (doto (promise) (deliver {:refused {:reason :lease-not-awaited
                                                       :cause  (.getMessage t)}}))))

            :else p)))))))

(defn- release-root
  "The directory of the release this process runs: the one its source root is in."
  ^java.io.File []
  (some-> (io/resource "nido/core/release.clj") io/file
          .getParentFile .getParentFile .getParentFile .getParentFile))

(defn- release-bb-edn
  "The bb.edn of the release this process runs — beside the source root it was loaded from — whose
   verbs the core's landing Jobs, the owed upgrade and the core's rebase Jobs run
   [rebase-step-runs-the-cores-release]."
  []
  (some-> (release-root) (io/file "bb.edn") str))

(declare release-code-keys holder alive? under-guard)

(defn- code-keys
  "Every namespace's code key of the release this process runs: the ones recorded at install; run
   from a checkout, which records none, they are computed from its source."
  []
  (let [root (str (release-root))] (or (release-code-keys root) (code-key/of-tree root))))

(defn- upgrading?
  "Whether a release is being put in place of another: a live process holds the upgrade lock, or the
   lock cannot be read."
  [ps]
  (try (let [pid (holder ps)] (boolean (and pid (alive? pid)))) (catch Exception _ true)))

(defn- when-settled
  "Call `f` where no release is being put in place of another, and let none begin until it ended: true;
   else nil. Held by the guard the upgrade lock is taken under, so nobody takes that lock between the
   look and the end of `f`."
  [ps f]
  (try (under-guard ps #(when-not (upgrading? ps) (f) true))
       (catch java.io.IOException _ nil)))

(defn- start-derivation!
  "Start the readings' engine over the log under `home`, or say why it did not and answer nil: a core
   that serves goes on serving without it. What another release's engine kept is kept while the
   upgrade runs, since that release may be put back."
  [{:keys [home] :as ps} writer]
  (try
    ((requiring-resolve 'nido.core.derivation/start)
     {:home home :commits (:commit-times writer) :code code-keys :when-settled #(when-settled ps %)})
    (catch Throwable t (log "the readings' engine did not start:" (or (ex-message t) (str (class t)))) nil)))

(def ^:private upgrade-runs
  "What the upgrade verb is started for: where each run's output is kept, what the verb is given and
   what the core's log says."
  {:upgrade {:dir "landing-upgrades" :args [] :said "starting the upgrade the landings owe, onto"}
   :prepare {:dir "landing-prepares" :args [":prepare" "true"] :said "making the readings' stores for the upgrade onto"}
   :settle  {:dir "landing-settles" :args [":settle" "true"] :said "reading main for a landing by hand nobody answered for:"}})

(defn- prepared-file
  "The file naming the commit whose release the readings' stores were last made for, and the store."
  ^java.io.File [ps]
  (io/file (:core ps) "readings-next" "prepared.edn"))

(defn ^{:malli/schema [:=> [:cat :map :string] :boolean]} readings-stand?
  "Whether the readings' store named `groups` stands whole in the clutch of `ps`
   (`nido.core.derivation/stands?`, which bb cannot load)."
  [ps groups]
  (let [there? (fn [dir n] (.exists (io/file (:core ps) dir n)))
        mark   (str groups ".whole")]
    (boolean (or (and (there? "readings" mark) (there? "readings" groups))
                 ;; a core that takes one over moves the store before its mark
                 (and (there? "readings-next" mark) (or (there? "readings-next" groups) (there? "readings" groups)))))))

(defn- prepared [ps] (try (edn/read-string (slurp (prepared-file ps))) (catch Exception _ nil)))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :string]] :int]} readings-made
  "How often the stores `readings-prepared!` says of `commit` were made for it: a making that found them
   standing made none. 0 where it last spoke of another."
  [ps commit]
  (let [said (prepared ps)] (if (and commit (= commit (:commit said))) (:made said 1) 0)))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :string]] :nil]} readings-prepared!
  "Say that the readings' stores a release of `commit` goes on from stand in the clutch of `ps`: the
   store named (:readings ps), made of the release of (:onto ps), or, without it, that such a release has
   none to wait for. With a `commit` of nil, that none does. A store named counts as one more making
   (`readings-made`) but where it was found standing (:stood? ps), which only its making can tell
   (`make-readings!`): a store made again has the name of the one that was deleted."
  [ps commit]
  ;; two may say so at once, and neither making may go uncounted
  (under-guard ps
    #(let [made (readings-made ps commit)]
       (io/make-parents (prepared-file ps))
       (spit (prepared-file ps) (pr-str {:commit commit :groups (:readings ps) :onto (:onto ps)
                                         :made (cond-> made (and (:readings ps) (not (:stood? ps))) inc)}))))
  nil)

(defn ^{:malli/schema [:=> [:cat :map :string] [:maybe [:map [:groups [:maybe :string]] [:onto [:maybe :string]]]]]} readings-prepared
  "What `readings-prepared!` last said of `commit`, :groups naming the store and :onto the commit it was made of, while that store stands;
   nil where it said nothing of it, or another release's making has deleted the store since."
  [ps commit]
  (let [{:keys [groups] :as said} (prepared ps)]
    (when (and (= commit (:commit said)) (or (nil? groups) (readings-stand? ps groups)))
      (select-keys said [:groups :onto]))))

(defn ^{:malli/schema [:=> [:cat :map :string] :boolean]} readings-prepared?
  "Whether `readings-prepared!` last said so of `commit`, and the store it named stands still."
  [ps commit]
  (some? (readings-prepared ps commit)))

(defn- readings-refusal
  "Why release `rev`, whose core serves, is not kept for want of the readings' store it was to go on
   from, or nil once its engine says it goes on from it. Read of what that core's own process wrote, never
   the one before it: that it makes a store anew, that it failed, or nothing within `timeout-ms`."
  [{:keys [home release-file rev]} timeout-ms]
  (let [read-edn #(try (edn/read-string (slurp %)) (catch Exception _ nil))
        end (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (let [{:keys [pid state making? failure]} (read-edn (io/file home "core" "derivation.edn"))
            its-own? (and pid (= pid (:pid (read-edn release-file))))]
        (cond
          (and its-own? (= :failed state)) (str "release " rev " could not open the board's data: " (:why failure))
          (and its-own? making?)           (str "release " rev " had to make the board's data again")
          (and its-own? (false? making?))  nil
          (< (System/currentTimeMillis) end) (do (Thread/sleep 200) (recur))
          :else (str "release " rev " did not say within " (quot timeout-ms 1000) " s whether it has the board's data"))))))

(defn- forget-readings!
  "Have the readings' store named `groups` stand as ready no longer: it is deleted, and no commit is said
   to have its stores made."
  [ps groups]
  ;; what says it is whole goes first: a kill on the way leaves none that says so of a store that is gone
  (doseq [^java.io.File f (sort-by #(let [n (.getName ^java.io.File %)] (cond (str/ends-with? n ".whole") 0 (str/ends-with? n ".db") 1 :else 2))
                                   (mapcat #(.listFiles (io/file (:core ps) %)) ["readings" "readings-next"]))
          :when (str/starts-with? (.getName f) groups)]
    (io/delete-file f true))
  (io/delete-file (prepared-file ps) true))

(defn- before-main?
  "Whether a JVM that exited 1 and wrote `err` was ended by the machine before the release's `-main` could
   tell: it did not start, memory or the disk ran out while the source loaded, or its libraries could
   not be fetched. A deps.edn that does not read, or names what is nowhere, is the release's own."
  [err]
  (let [err (str err)]
    (boolean
     (or (re-find #"Error occurred during initialization of VM|insufficient memory for the Java Runtime|OutOfMemoryError|No space left on device|Too many open files" err)
         (and (str/includes? err "Error building classpath")
              (not (re-find #"Error building classpath\. (Error reading|Error validating|Coord of unknown type|Local lib )|Could not find artifact" err)))))))

(defn ^{:malli/schema [:=> [:cat] :int]} readings-ms
  "How long `make-readings!` may take: both tries, each to its bound and ended there."
  []
  (* 2 (+ (policy/of [:landing :readings-budget-ms]) 60000)))

(defn- last-said [out] (last (remove str/blank? (str/split-lines (str out)))))

(defn- made-readings
  "One try of `make-readings!`: {:ready <the store's name>}, :stood? where it was found
   standing, or {:failed why}, :again? where the cause is not of the release's own code."
  [dir]
  (try (let [budget-ms (policy/of [:landing :readings-budget-ms])
             {:keys [exit out err timed-out not-started message]}
             (launch/call! ["clojure" "-J--enable-native-access=ALL-UNNAMED" "-J-Xmx4g" "-M" "-m" "nido.core.release" "prepare"]
                           {:dir (str dir) :env (clutch/child-env) :timeout-ms budget-ms})]
         (cond
           ;; neither has an exit, nor anything on stderr
           not-started {:failed (str "it could not be started: " message) :again? true}
           timed-out   {:failed (str "it did not end within " (quot budget-ms 60000) " min") :again? true}
           (= 0 exit)  (let [{:keys [prepared groups]} (edn/read-string (last-said out))]
                         (cond-> {:ready groups} (= :stands prepared) (assoc :stood? true)))
           :else
           {:failed (or (last-said out) (last-said err) (str "it exited " exit))
            ;; `-main` exits 1 for the release's own code, as clojure does for source that does not load
            ;; a JVM the machine had no memory for says so on its stdout
            :again? (or (not= 1 exit) (before-main? (str err "\n" out)))}))
       (catch Exception e {:failed (or (ex-message e) (str (class e))) :again? true})))

(defn ^{:malli/schema [:=> [:cat :string fn?] :map]} make-readings!
  "Make the stores the readings of the nido tree in `dir` go on from, beside the core that runs and over
   the clutch this process acts for, in a JVM run from that tree (`-main`'s prepare): {:ready <the
   store's name>} once they stand, :stood? where they did already and none was made, or {:failed why}. Tried once more where the cause is not of the
   release's own code — the machine, a kill, memory. `say!` is told of each failure."
  [dir say!]
  (let [failed (fn [why then] (say! (str "The board's data could not be prepared (" why "). The current release goes on; " then)))
        a (made-readings dir)
        b (if (:again? a) (do (failed (:failed a) "nido tries once more.") (made-readings dir)) a)]
    (when (:failed b) (failed (:failed b) "nido tries again with the next landing."))
    (dissoc b :again?)))

(defn- upgrade-port
  "How the core starts the upgrade verb for `run`, one of `upgrade-runs`, kept past itself: {:running?
   :start!} for `nido.core.reconcile/pay-upgrade!`. Each run's output is kept in a file of its own
   named for when it started and the commit it was for: one runs while the
   newest file's run does, and a run that left the same commit owed is not repeated for
   [:landing :upgrade-retry-ms]."
  [ps bb-bin operator run]
  (let [{:keys [args said] run-dir :dir} (upgrade-runs run)
        dir    (io/file (:core ps) run-dir)
        label  "upgrade"
        req    requiring-resolve
        logs   (fn [] (sort-by #(.getName ^java.io.File %)
                               (filter #(str/ends-with? (.getName ^java.io.File %) ".log") (.listFiles dir))))
        commit (fn [owed] (subs (:commit owed) 0 (min 12 (count (:commit owed)))))]
    {:running? (fn [owed]
                 (boolean
                  (when-let [^java.io.File f (last (logs))]
                    (or (:running ((req 'nido.platform.kept-run/outcome) (str f) label))
                        (and (str/ends-with? (.getName f) (str "-" (commit owed) ".log"))
                             (< (- (System/currentTimeMillis) (parse-long (first (str/split (.getName f) #"-"))))
                                (policy/of [:landing :upgrade-retry-ms])))))))
     :start!   (fn [owed]
                 (.mkdirs dir)
                 (doseq [^java.io.File old (drop-last 20 (logs))] (.delete old))
                 (log said (commit owed))
                 ((req 'nido.platform.kept-run/start!)
                  {:argv (into [(or bb-bin "bb") "--config" (release-bb-edn) "nido:land:upgrade"] args)
                   :dir (:home ps) :label label :env (clutch/child-env) :enclosure operator
                   :log (str (io/file dir (str (System/currentTimeMillis) "-" (commit owed) ".log")))}))}))

(defn- rules-seed
  "The workstreams of `all-wss` ([{:ws :pos :state} …]) a start hands the conductor's rules: each
   `open-ws?` holds of; each holding a job not ended, closed between phases as it may be, whose
   question or resume a kill may have left owed with no other commit to come there
   [start-is-recovery]; and each whose landings the services are not upgraded onto yet, closed as a
   landed workstream is — the rules start no landing while an upgrade is due, and what is due is read
   off every unpaid landing [due-upgrade-goes-before-the-next-landing]."
  [open-ws? all-wss]
  (let [active? (requiring-resolve 'nido.core.domain/active-statuses)]
    (filter #(or (open-ws? %)
                 (some (comp @active? :status) (vals (:jobs (:state %))))
                 (seq (:unpaid-landings (:state %))))
            all-wss)))

(defn- held-in-store
  "Workstream `ws` as store `s` holds it, {:state :pos}, or nil where no commit made it: what the
   conductor's rules read of one a start did not hand them (`rules-seed`), so a watch naming a closed
   workstream is decided over it all the same [every-watch-lapses]."
  [s ws]
  (when-let [pos ((requiring-resolve 'nido.core.store/stamp) s ws)]
    {:state ((requiring-resolve 'nido.core.store/state) s ws) :pos pos}))

(defn ^{:malli/schema [:=> [:cat :map] :any]} run!
  "Run the core daemon until the process is killed. Options:
     :home       the nido home (default `nido-home`)
     :rev        this release's name, written to release.edn
     :nido-dir   the nido checkout whose bb.edn holds the session verb, and whose skills every
                 turn is given; the conductor tools run from this release, not from it
     :bb-bin     bb's path
     :executors  {kw executor}; default every executor `nido.executor.registry` installs
     :probes     {what argv} the gate runs; default `gate-probes`
     :wake-cap   see nido.core.buffer/start
   Exits 3 without binding the socket when the gate refuses, or when the commit gate every run
   carries (`commit-gate-hooks`) cannot be read."
  [{:keys [home rev nido-dir bb-bin executors probes wake-cap] :as opts}]
  (let [ps (paths (or home (nido-home)))
        req #(requiring-resolve %)
        s (try ((req 'nido.core.store/open) (:db ps))
               (catch clojure.lang.ExceptionInfo e
                 ;; A store the log does not hold whole — not migrated — is never served.
                 (log "the store refused:" (ex-message e))
                 (System/exit 3)))
        ;; Its clutch's operator, durable before any bounded call the core makes in its Enclosure
        ;; — the gate's probes the first [owned-before-it-exists].
        _ (alter-var-root #'launch/*recorder* (constantly (operator-recorded! s (:home ps))))
        probes (or probes (gate-probes nido-dir bb-bin))
        {:keys [refused hooks]} (start-gate (gate s {:probes probes})
                                            (when-not executors #(commit-gate-hooks nido-dir bb-bin)))]
    (when (seq refused)
      (log refusal-line (pr-str refused))
      ((req 'nido.core.store/close) s)
      (System/exit 3))
    (let [parts (atom nil)
          ;; every read and the feed, on the read socket, from what the writer publishes
          rd ((req 'nido.core.read/serve!)
              {:store s :socket (:read-socket ps)
               :follow (fn [rel where from]
                         (if-let [d (:derivation @parts)]
                           ((req 'nido.core.derivation/subscribe!) d rel where from)
                           {:failed {:rel rel :rule :unavailable :why "no engine runs"}}))})
          reaped (atom {})
          publish (fn [cs]
                    (swap! reaped into (map (juxt :ws :state)) cs)
                    ((:publish rd) cs)
                    ((req 'nido.core.turn/changed!) (:runner @parts) cs)
                    ((req 'nido.core.provision/changed!) (:provision @parts) cs)
                    (when-let [d (:derivation @parts)] ((req 'nido.core.derivation/changed!) d cs)))
          ;; the rules hear every commit, a batch's in one message: a landing step one commit owes
          ;; is opened though the next no longer owes it, and a watch is read at the batch's end
          committed (fn [cs] ((req 'nido.core.buffer/changed!) (:buffer @parts) cs))
          w ((req 'nido.core.writer/start) s {:publish publish :committed committed})
          home-dir (System/getProperty "user.home")
          machine (machine-port (measured-cpu #((req 'nido.core.store/accounting) s %1 %2))
                                ;; a stream's leases as its committed state holds them, read off
                                ;; the store the writer committed the Attempt's record to
                                (fn [ws] ((req 'nido.core.buffer/machine-held)
                                          {ws {:state ((req 'nido.core.store/state) s ws)}})))
          submit (attempt-awaited
                  (transcript-metered
                   #((req 'nido.core.writer/submit!) w %)
                   #(get @reaped %)
                   (fn [conv since]
                     (let [claude (str (io/file home-dir ".claude" "projects"))
                           codex  (str (io/file home-dir ".codex" "sessions"))]
                       (when (transcript-held? claude codex conv)
                         ((req 'nido.metrology.sample/conversation-tokens) claude codex conv since)))))
                  (:expect! machine)
                  (:admit! machine)
                  #(some? ((req 'nido.core.store/command-outcome) s %)))
          ;; The nido checkout's skills reach every turn: a unit's turn runs in its bare worktree.
          ;; The images a relay names are read from the core's image store at launch.
          executors (or executors ((req 'nido.executor.registry/executors)
                                   {:add-dirs (when nido-dir [nido-dir])
                                    :hooks hooks
                                    :image #((req 'nido.core.images/fetch) (:images ps) %)}))
          runner ((req 'nido.core.turn/start)
                  {:root (:turns ps) :executors executors :submit submit
                   :default-executor ((req 'nido.executor.registry/default-executor))})
          ;; whether the readings' stores stand for the release of a landed commit
          ready? #(readings-prepared? ps %)
          buffer ((req 'nido.core.buffer/start)
                  {:submit submit :upgrade-ready? ready? :wake-cap (or wake-cap (policy/of [:conductor :wake-cap]))
                   :machine machine
                   :read-ws #(held-in-store s %)
                   ;; the release's own verb, so what rebases a working copy is never that copy's code
                   :rebase-argv (fn [ws unit onto]
                                  (let [[project ws-id] ((req 'nido.core.client/split-key) ws)]
                                    [(or bb-bin "bb") "--config" (release-bb-edn) "nido:rebase:step" ":project" project
                                     ":ws-id" ws-id ":unit" unit ":onto" onto]))
                   ;; the release's own verb, so what lands a change is never the change's code
                   :landing-argv (fn [ws unit step]
                                   (let [[project ws-id] ((req 'nido.core.client/split-key) ws)]
                                     [(or bb-bin "bb") "--config" (release-bb-edn) "nido:land:step" ":project" project
                                      ":ws-id" ws-id ":unit" unit ":step" (name step)]))
                   :spec-fn ((req 'nido.core.buffer/conductor-spec-fn)
                             ;; No :src: the conductor's tools speak this daemon's wire, so they run
                             ;; from the release it loaded, as the executor's hook and ask tool do —
                             ;; not from the checkout, which moves ahead of it on every landing.
                             {:socket (:socket ps) :bb-bin bb-bin
                              ;; send_back runs nido's send-back verb in the checkout, as the owed
                              ;; reader runs nido:owed there.
                              :nido-dir nido-dir
                              ;; What the recipe owes past clearance is the pipeline's reading, asked
                              ;; of nido's own verb in the checkout, as the session verb is.
                              :owed (when nido-dir
                                      ((req 'nido.core.buffer/owed-reader) {:bb-bin bb-bin :nido-dir nido-dir}))
;; A drain's conductor is told its coordinator brief, which is lane-drain's, asked
                              ;; of nido's own verb in the checkout when the turn's spec is made.
                              :drain-brief (when nido-dir
                                             ((req 'nido.core.buffer/drain-brief-reader) {:bb-bin bb-bin :nido-dir nido-dir}))
                              :ws-dir (fn [ws] (let [d (io/file (:workstreams ps) ws)] (.mkdirs d) (str d)))})})
          ;; the provision attempts being made, shared by the provisioner and the reaper, and what
          ;; failed of them, kept in control — written by the writer, from a command, as every
          ;; change to the core's database is [one-coordination-writer]
          control {:in-flight (atom #{})
                   :attempt  (fn [ws unit] ((req 'nido.core.store/attempt) s ws unit))
                   :attempt! (fn [ws unit a]
                               (deref (submit {:key (str "provision-attempts/" ws "/" unit "/" (random-uuid)) :ws ws
                                               :command {:command :keep-provision-attempts :unit unit :record a}})
                                      60000 nil))}
          prov ((req 'nido.core.provision/start) {:submit submit :control control :nido-dir nido-dir :bb-bin bb-bin})
          ;; The reaper's removal port: an ended Owner's sessions are destroyed by the session verb.
          remove! ((req 'nido.core.provision/remover) {:nido-dir nido-dir :bb-bin bb-bin})
          ;; …each brought down first, so what its Session holds is ended before it is removed.
          stop!   ((req 'nido.core.provision/stopper) {:nido-dir nido-dir :bb-bin bb-bin})
          all-wss ((req 'nido.core.store/changed-since) s 0)
          ;; Each at its own last commit's position, so a rule's key comes out as it did then.
          ;; A closed one too while its sessions are still to be destroyed.
          open-ws? #(let [st (:state %)]
                      (or (not (:closed? st))
                          (seq ((req 'nido.core.domain/sessions-owed) st))))]
      (reset! parts {:runner runner :buffer buffer :provision prov})
      ;; What a publish already handed it is newer than this read, and is kept.
      (swap! reaped #(merge (into {} (map (juxt :ws :state)) all-wss) %))
      ;; Whatever a stop left in the core's own cgroup that no live session claims goes: every
      ;; Attempt runs in an Enclosure of its own, outside it, and none has started yet.
      (try (sweep! ps [])
           (catch Throwable t (log "the start sweep failed:" (.getMessage t))))
      ;; The reaper's first pass ends every Job a stopped core launched, and their Enclosures —
      ;; its Launcher no longer runs — before a session they ran in is recorded lost.
      ;; Run here, before anything below reads the units, and to its end: it returns only once
      ;; every reading and every end it makes has answered [reap-converges]. Only this process
      ;; stopping cuts it short; every pass after it is the reaper thread's.
      (let [stopping (atom false)]
        (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable #(reset! stopping true)))
        ((req 'nido.core.reconcile/reap!) {:states #(deref reaped) :submit submit :remove! remove! :stop! stop!
                                           :control control :stop? #(deref stopping)}))
      (swap! parts assoc :reaper
             ((req 'nido.core.reconcile/start)
              {:name "nido-reaper" :resync-ms (policy/of [:reaper :resync-ms])
               :converge (fn [_] ((req 'nido.core.reconcile/reap!) {:states #(deref reaped) :submit submit
                                                                    :remove! remove! :stop! stop!
                                                                    :control control}))}))
      ;; Read again: the reaper's pass committed, and published, newer states than the read
      ;; above; every consumer below is seeded with what the store holds now.
      (let [all-wss  ((req 'nido.core.store/changed-since) s 0)
            open-wss (filter open-ws? all-wss)]
        (account-for-boot! (io/file (:core ps) "host-boot.edn") submit all-wss)
        (record-release! submit rev)
        ;; The executor is handed every open stream as a commit would: an admitted Attempt not yet
        ;; started starts, and one a core before the factory design left running is ended.
        ((req 'nido.core.turn/changed!) runner (with-awaited-attempts all-wss))
        (resume-claims! (io/file (:stopped-file ps)) s submit)
        ;; a claim whose lease passed lapses by a fact control posts — never in the grace after
        ;; this start, or after a look that came long after the one before (the host slept), so
        ;; a holder that could not renew meanwhile renews first
        (let [floor (atom (System/currentTimeMillis))
              last-look (atom @floor)
              ex (java.util.concurrent.Executors/newSingleThreadScheduledExecutor
                  (reify java.util.concurrent.ThreadFactory
                    (newThread [_ r] (doto (Thread. ^Runnable r "nido-claim-lapses") (.setDaemon true)))))
              every (policy/of [:claim :check-ms])]
          (.scheduleWithFixedDelay ex ^Runnable (fn [] (try (let [t (System/currentTimeMillis)]
                                                                  (when (> (- t @last-look) (* 3 every)) (reset! floor t))
                                                                  (reset! last-look t)
                                                                  ((req 'nido.core.reconcile/lapse-claims!)
                                                                   {:leases #((req 'nido.core.store/leases) s) :submit submit
                                                                    :floor @floor}))
                                                                (catch Throwable t (log "lapsing claims failed:" (.getMessage t)))))
                                   every every java.util.concurrent.TimeUnit/MILLISECONDS))
        ;; the upgrade the landings owe: a commit makes one due and so does time, so it is looked
        ;; for on a clock, every [:landing :upgrade-check-ms]
        (let [operator ((req 'nido.platform.enclosure/make)
                        {:kind :operator :id ((req 'nido.core.client/operator-key))} :operator {})
              port     (assoc (upgrade-port ps bb-bin operator :upgrade)
                              :prepare (assoc (upgrade-port ps bb-bin operator :prepare) :ready? ready?)
                              :settle (upgrade-port ps bb-bin operator :settle))]
          (swap! parts assoc :upgrades
                 ((req 'nido.core.reconcile/start)
                  {:name "nido-landing-upgrade" :resync-ms (policy/of [:landing :upgrade-check-ms])
                   :converge (fn [_] ((req 'nido.core.reconcile/pay-upgrade!) (assoc port :states #(deref reaped))))})))
        ((req 'nido.core.buffer/changed!) buffer (rules-seed open-ws? all-wss))
        ((req 'nido.core.provision/changed!) prov open-wss)
        ;; commands only: every read is the read socket's (`nido.core.read`)
        ((req 'nido.core.api/serve!) {:socket (:socket ps) :submit submit
                                     :position #((req 'nido.core.store/position) s)})
        (spit (:release-file ps) (pr-str {:rev rev :pid (.pid (java.lang.ProcessHandle/current))
                                          :started-at (str (java.time.Instant/now))}))
        ;; Only a daemon that served records its stop: a start the gate or the store refused held no
        ;; claim, and its exit would date the stop after the one the claims were live at.
        (.addShutdownHook (Runtime/getRuntime)
                          (Thread. ^Runnable #(spit (:stopped-file ps)
                                                    (pr-str {:at (System/currentTimeMillis)}))))
        (log "serving" (:socket ps) "release" rev "with" (count open-wss) "open workstreams")
        ;; Last, and on a thread of its own: the core serves already, and nothing waits for it.
        (when-let [d (start-derivation! ps w)] (swap! parts assoc :derivation d))
        @(promise)))))

;; ── releases and the upgrade ─────────────────────────────────────────────────

(def ^:private base-mark
  "The file install-release! writes into a release naming the newest commit of nido's main its tree
   contains."
  ".nido-base")

(def ^:private code-keys-file
  "The file install-release! writes into a release holding every namespace's code key."
  "code-keys.edn")

(defn- refusal-text [{:keys [reading rule ns path name in root]}]
  (str reading " " rule " "
       (cond path (str/join " → " path)
             root (str root)
             :else (str ns " " name (when in (str " in " in))))))

(def ^:private tag-mark
  "The file install-release! writes into a release naming the release tag that names its base."
  ".nido-release-tag")

(def copied-parts
  "What a release copies of the tree it is made of."
  ["bb.edn" "deps.edn" "src" "resources" "libraries"])

(defn- derived-base
  "The newest commit of origin's main that commit `commit` of jj checkout `dir` contains, as the checkout last
   fetched main@origin, or nil when it knows no main@origin. Runs under bb: platform-jj is resolved
   at the call, as install-release! resolves platform-core."
  [dir commit]
  (let [{:keys [exit out]} ((requiring-resolve 'nido.platform.jj/jj!) dir "log" "--no-graph" "-r"
                            (str "heads(::" commit " & ::present(main@origin))") "-T" "commit_id")]
    (when (zero? exit)
      (let [c (str/trim (str out))]
        (when (re-matches #"[0-9a-f]{40,}" c) c)))))

(defn ^{:malli/schema [:=> [:cat :map :string :string [:? [:maybe :string]] [:? [:maybe :string]] [:? :map]] :string]} install-release!
  "Copy checkout `from-dir`'s bb.edn, deps.edn, src/, resources/ and libraries/ (the libraries its
   deps name by :local/root) into release `rev`, recording in
   it, through platform-core's mark-source!, the checkout it was copied from — what nido-source-dir
   answers in the intake host and the dashboard that run it — and its base: the newest commit of
   origin's main the checkout's working copy contains, as the checkout then knew main@origin, which
   `release-base` reads back. From a jj checkout under bb the base is derived here
   (`derived-base`), whatever the caller gave, so no caller can record another commit or omit it;
   anywhere else it is `base` as given, if any — and, when given, `tag`: the release tag
   (`release/<yyyy-mm-dd>-<n>`) naming that base, which `release-tag` reads back; and every
   namespace's code key, computed over the release's own tree, which `release-code-keys` reads back.
   Answers its directory. A release whose declared readings `nido.core.readings/check` refuses is
   not installed: its copy is removed and the refusal thrown, naming what was found; a release that
   declares no readings is never refused. A release already
   installed is left as it is. Runs under bb, the upgrade verb's process: platform-core is resolved
   at the call, since the core's JVM, which loads this namespace too, cannot load it — a JVM, where
   no upgrade runs but a test may, writes no source mark.
   With `:tree` the files are copied from there instead, the tree commit `:commit` of the checkout holds
   or a copy of a checkout's own files: the marks still name the checkout, and the base is that commit's."
  [ps from-dir rev & [given tag {:keys [tree commit]}]]
  (let [dest (io/file (:releases ps) rev)
        base (if (and (System/getProperty "babashka.version") (.exists (io/file from-dir ".jj")))
               (derived-base from-dir (or commit "@"))
               given)]
    (when-not (.exists dest)
      (let [tmp (io/file (:releases ps) (str "." rev ".tmp"))]
        (doseq [part copied-parts
                :let [src (io/file (or tree from-dir) part)]
                :when (.exists src)]
          (doseq [^java.io.File f (file-seq src) :when (.isFile f)]
            (let [rel (subs (.getPath f) (count (str (or tree from-dir))))
                  out (io/file tmp (str/replace rel #"^/" ""))]
              (io/make-parents out)
              (io/copy f out))))
        (.mkdirs tmp)
        (when (System/getProperty "babashka.version")
          ((requiring-resolve 'nido.platform.core/mark-source!) (str tmp) (str from-dir)))
        (when-not (str/blank? base)
          (io/make-parents (io/file tmp base-mark))
          (spit (io/file tmp base-mark) (str (str/trim base) "\n")))
        (when-not (str/blank? tag)
          (io/make-parents (io/file tmp tag-mark))
          (spit (io/file tmp tag-mark) (str (str/trim tag) "\n")))
        (spit (io/file tmp code-keys-file) (pr-str (code-key/of-tree (str tmp))))
        (let [r (readings/check (str tmp))]
          (when-let [found (:refused r)]
            (doseq [^java.io.File f (reverse (file-seq tmp))] (.delete f))
            (throw (ex-info (str "release " rev " is refused: a reading it declares reaches I/O or an unfollowed resolve — "
                                 (str/join "; " (map refusal-text (take 5 found))))
                            {:release rev :refused found}))))
        (.renameTo tmp dest)))
    (str dest)))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe [:map-of :symbol :string]]]} release-code-keys
  "Every namespace of release `release-dir` to its code key (`nido.core.code-key`), as the release
   recorded them at install — what a vocabulary checked out of the release declares as :code — or
   nil for a release installed before releases recorded them."
  [release-dir]
  (let [f (io/file release-dir code-keys-file)]
    (when (.isFile f) (edn/read-string (slurp f)))))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :string]]} release-source
  "The checkout release `release-dir` records it was copied from — the mark platform-core's
   mark-source! wrote at install — or nil when it records none."
  [release-dir]
  (let [f (io/file release-dir ".nido-source")]
    (when (.isFile f) (not-empty (str/trim (slurp f))))))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :string]]} release-tag
  "The release tag (`release/<yyyy-mm-dd>-<n>`) naming the base release `release-dir` recorded at
   install, or nil when it recorded none — its base carried no release tag, or it was installed
   before releases recorded one."
  [release-dir]
  (let [f (io/file release-dir tag-mark)]
    (when (.isFile f) (not-empty (str/trim (slurp f))))))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :string]]} release-base
  "The newest commit of nido's main release `release-dir`'s tree contains, as the release recorded
   it at install, or nil when it recorded none — a release installed before releases recorded one,
   or from a checkout that knew no main@origin."
  [release-dir]
  (let [f (io/file release-dir base-mark)]
    (when (.isFile f) (not-empty (str/trim (slurp f))))))

;; ── the upgrade lock ─────────────────────────────────────────────────────────

(defn- lock-file [ps] (io/file (:core ps) "upgrade.lock"))

(defn- this-pid [] (.pid (java.lang.ProcessHandle/current)))

(defn- alive? [pid]
  (boolean (some-> (.orElse (java.lang.ProcessHandle/of pid) nil) .isAlive)))

(defn- ancestors-of-this []
  (loop [h (.orElse (.parent (java.lang.ProcessHandle/current)) nil) acc #{}]
    (if h (recur (.orElse (.parent ^java.lang.ProcessHandle h) nil) (conj acc (.pid ^java.lang.ProcessHandle h))) acc)))

(defn- holder
  "The pid the lock file names, or nil when there is no lock file or what it holds names no pid —
   a write that never finished, since every writer names itself under the guard and gives up
   rather than holding it with a partial record. A lock file that exists but cannot be read
   THROWS: whether it names a live holder is unknown, and only a known absence may be taken as
   permission to reclaim it."
  [ps]
  (let [f (lock-file ps)]
    (when (.exists f)
      (let [text (slurp f)]
        (try (let [pid (:pid (edn/read-string text))] (when (int? pid) pid))
             (catch Exception _ nil))))))

(defn- take-lock!
  "Create the lock file naming this process, atomically; true when this call made it."
  [ps]
  (let [f (lock-file ps)]
    (io/make-parents f)
    (try (java.nio.file.Files/write (.toPath f) (.getBytes (pr-str {:pid (this-pid)}) "UTF-8")
                                    ^"[Ljava.nio.file.OpenOption;"
                                    (into-array java.nio.file.OpenOption
                                                [java.nio.file.StandardOpenOption/CREATE_NEW
                                                 java.nio.file.StandardOpenOption/WRITE]))
         true
         (catch java.nio.file.FileAlreadyExistsException _ false))))

(defonce ^:private guard-monitor (Object.))

(defn- under-guard
  "Run `g` holding the lock file's guard: an OS file lock on core/upgrade.lock.guard, which the
   kernel releases when its process ends, so no holder of it is ever stale. Every reading of the
   lock file that decides to take, reclaim or release it runs under the guard, so no process can
   delete a lock another made after it decided its holder was gone."
  [ps g]
  (let [f (io/file (:core ps) "upgrade.lock.guard")]
    (io/make-parents f)
    (locking guard-monitor
      (with-open [ch (java.nio.channels.FileChannel/open
                      (.toPath f)
                      ^"[Ljava.nio.file.OpenOption;"
                      (into-array java.nio.file.OpenOption
                                  [java.nio.file.StandardOpenOption/CREATE
                                   java.nio.file.StandardOpenOption/WRITE]))]
        (.lock ch)
        (g)))))

(defn ^{:malli/schema [:=> [:cat :map :any] :any]} with-upgrade-lock
  "Run thunk `f` holding the current clutch's upgrade lock, answering what it answers, or
   {:refused <why> :held-by <pid>} without running it while another live process holds the lock.
   A process that holds it already, or one its live holder runs as a child (or further down) —
   the hold is handed down to every process the holder starts — runs `f` under that hold, and a
   lock whose holder is gone, or that names none, is taken. The lock is a file under the home's
   core/ naming its holder; it is read, reclaimed, made and removed only under `under-guard`, so
   two processes reclaiming one dead holder's lock cannot both end up holding it.

   Taking the lock never throws: a lock or guard that cannot be read or made answers
   {:refused <why>} without running `f`, which is a refusal before anything was stopped. Nor does
   releasing it: a release that fails leaves the file naming this process, which a later taker
   reclaims once it has ended, and answers what `f` answered."
  [ps f]
  (let [decision (try
                  (under-guard
                  ps
                  #(let [pid (holder ps)]
                     (cond
                       (and pid (or (= pid (this-pid))
                                    (and (alive? pid) (contains? (ancestors-of-this) pid))))
                       {:hold :handed}

                       (and pid (alive? pid))
                       {:refused (str "another upgrade of this clutch runs (pid " pid ")") :held-by pid}

                       :else
                       ;; A dead holder's lock, or one naming nobody — every writer names itself
                       ;; under the guard, so nobody is mid-write: it holds nothing.
                       (do (.delete (lock-file ps))
                           (if (take-lock! ps)
                             {:hold :taken}
                             {:refused "the upgrade lock could not be taken" :held-by (holder ps)})))))
                  (catch Exception e
                    {:refused (str "the upgrade lock could not be taken: " (or (ex-message e) (str (class e))))}))]
    (case (:hold decision)
      :handed (f)
      :taken (try (f)
                  (finally
                    (try (under-guard ps #(when (= (this-pid) (holder ps)) (.delete (lock-file ps))))
                         (catch Exception _ nil))))
      decision)))

(defn ^{:malli/schema [:=> [:cat [:maybe :string] :string] :boolean]} fold-changed?
  "Whether release `b` folds events differently from release `a`: their domains differ."
  [a b]
  (let [dom #(let [f (io/file % "src/nido/core/domain.clj")] (when (.exists f) (slurp f)))]
    (not= (some-> a dom) (dom b))))

(defn- declared-format
  "The number release `dir`'s store defines as `what`, or nil when it defines none."
  [dir what]
  (let [f (some-> dir (io/file "src/nido/core/store.clj"))]
    (when (and f (.exists f))
      (some->> (slurp f) (re-find (re-pattern (str "(?m)^\\(def " what " (\\d+)\\)"))) second parse-long))))

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] :int]} store-format
  "The store format release `dir` writes: the `format-version` its store declares, or 0 for a
   release from before the store declared one (`nido.core.store/format-version`)."
  [dir]
  (or (declared-format dir "format-version") 0))

(defn- reads-format
  "The latest store format release `dir` reads: the `reads-format` its store declares, or the one it
   writes (`nido.core.store/reads-format`)."
  [dir]
  (or (declared-format dir "reads-format") (store-format dir)))

(defn- converts-back?
  "Whether release `dir` can convert the store it writes back to the format of the release before
   it: its store declares `converts-back?` true (`nido.core.store/converts-back?`). A release that
   declares nothing converts nothing back."
  [dir]
  (let [f (some-> dir (io/file "src/nido/core/store.clj"))]
    (boolean (when (and f (.exists f))
               (re-find #"(?m)^\(def converts-back\? true\)" (slurp f))))))

(defn ^{:malli/schema [:=> [:cat :map :int] :boolean]} serving?
  "Whether the daemon answers on the socket within `timeout-ms`, as release `rev` when given. Any
   reply is an answer: a core from before `:position` refuses it as an unknown op, and still serves."
  [{:keys [socket release-file rev]} timeout-ms]
  (let [end (+ (System/currentTimeMillis) timeout-ms)
        connect (requiring-resolve 'nido.core.api/connect)
        request (requiring-resolve 'nido.core.api/request)
        disconnect (requiring-resolve 'nido.core.api/disconnect)]
    (loop []
      (let [ok (try (let [c (connect socket)]
                      (try (and (map? (request c {:op :position}))
                                (or (nil? rev)
                                    (= rev (:rev (edn/read-string (slurp release-file))))))
                           (finally (disconnect c))))
                    (catch Exception _ false))]
        (cond ok true
              (< (System/currentTimeMillis) end) (do (Thread/sleep 500) (recur))
              :else false)))))

(def upgrade-timeout-ms
  "How long `upgrade!` gives a new release to bind the socket before it restores the one that ran."
  180000)

(defn- message [^Throwable e] (or (ex-message e) (str (class e))))

(defn- whole-message
  "What `t` and its causes say, in one line: a compiler's exception names the place alone, and its
   cause what is wrong there."
  [t]
  (->> (take-while some? (iterate ex-cause t))
       (map #(str/join " " (remove str/blank? (map str/trim (str/split-lines (message %))))))
       (reduce (fn [said m] (if (str/includes? said m) said (str said ": " m))))))

(defn- prepare
  "upgrade!'s steps before it stops anything: install the release and decide what the swap must do.
   {:new :rebuild? :decode?} or {:refused why}; never a throw."
  [ps old {:keys [from-dir rev base tag made-of decode-store! start-others! restore-others! preflight!]}]
  (try
    (cond
      (not (and (fn? start-others!) (fn? restore-others!)))
      {:refused "upgrade! restarts all three services: :start-others! and :restore-others! are required"}

      :else
      (let [new (install-release! ps from-dir rev base tag made-of)
            ;; a previous release that reads what this one writes is put back on the store as it is
            decode? (and old (> (store-format new) (reads-format old)))]
        (cond
          (and decode? (pos? (store-format old)))
          {:refused (str "release " rev " writes store format " (store-format new) " over format "
                         (store-format old) ", and no conversion back to it exists: only to format 0")}

          (and decode? (not (converts-back? new)))
          {:refused (str "release " rev " writes store format " (store-format new) " over format "
                         (store-format old) ", and converts no store back to it")}

          (and decode? (not (fn? decode-store!)))
          {:refused (str "release " rev " writes a later store format than the one that runs: "
                         "upgrade! needs :decode-store! to roll the store back if it does not serve")}

          :else
          (if-let [why (when preflight! (try (preflight! new) (catch Exception e (str "the check threw: " (message e)))))]
            {:refused (str "release " rev " would not pass its gate: " why)}
            {:new new :rebuild? (fold-changed? old new) :decode? decode?}))))
    (catch Exception e {:refused (str "installing release " rev " failed: " (message e))})))

(defn- restore!
  "Put the previous release `old` back after a failed swap to `new`: stop the core, convert the store
   back when the swap brought it to a later format, rebuild the old fold when it changed, relink
   `old` — and the dashboard's own link onto the release it pointed at before the swap — start the
   core on it unless the conversion failed, and put the others back. Every step
   runs even when one before it threw — the check that the core serves included — and the others
   are put back whether or not there is a previous release; with none, current is unlinked rather
   than left on `new`. Answers the steps that did not come back, empty when the core serves as
   `old` again and :restore-others! answered nil. When the previous core is not started — there is
   none, or the store could not be converted back — its definition is still given back, through
   :put-back-core!, so what the upgrade wrote does not outlive the restore. `:forget` names the readings'
   store the new release could not go on from, which is deleted once its core stopped. Whether the
   previous one has its own is not asked: it makes it where it has none."
  [ps old new {:keys [stop! start! start-previous! put-back-core! rebuild! decode-store! restore-others! timeout-ms]} {:keys [rebuild? decode? old-dashboard forget]}]
  (let [failed (atom [])
        step!  (fn [what f] (try (f) true
                                 (catch Exception e (swap! failed conj (str what " failed: " (message e))) false)))]
    (step! "stopping the core" stop!)
    (when forget (step! "deleting the board's data the release could not go on from" #(forget-readings! ps forget)))
    (let [decoded? (or (not decode?) (step! "converting the store back" #(decode-store! new)))]
      (when (and rebuild? old) (step! "rebuilding the previous fold" #(rebuild! old)))
      (if-not old
        (do (swap! failed conj "there is no previous release for the core to serve as")
            ;; each link its own step, so one that throws leaves the other still put back
            (step! "unlinking the failed release" #(relink! (:current ps) nil))
            (step! "relinking the dashboard's previous release" #(relink! (:dashboard ps) old-dashboard))
            (when put-back-core! (step! "putting back the core's definition" put-back-core!)))
        (do
          (step! "relinking the previous release" #(relink! (:current ps) old))
          (step! "relinking the dashboard's previous release" #(relink! (:dashboard ps) (or old-dashboard old)))
          (if-not decoded?
            (do (swap! failed conj "the previous core was not started, since its store could not be converted back")
                (when put-back-core! (step! "putting back the core's definition" put-back-core!)))
            (when (step! "starting the previous core" (or start-previous! start!))
              (let [served (atom nil)]
                (when (step! "checking that the previous core serves"
                             #(reset! served (serving? (assoc ps :rev (.getName (io/file old))) timeout-ms)))
                  (when-not @served
                    (swap! failed conj (str "the previous release " (.getName (io/file old))
                                            " did not serve within " (quot timeout-ms 1000) "s")))))))))
      (let [again (try (restore-others!)
                       (catch Exception e (str "it threw: " (message e))))]
        (when again
          (swap! failed conj (str "restarting the intake host and the dashboard on the previous release: " again)))))
    @failed))

(defn ^{:malli/schema [:=> [:cat :map] :map]} upgrade!
  "Make release `rev` of checkout `from-dir` live for all three of a clutch's services, or restore
   the one that ran for all three. It points `current` and the dashboard's own link `dashboard` at
   the new release (`previous` and `dashboard-previous` at what each pointed at), so the upgrade
   leaves all three on one release whatever a dashboard move (`move-dashboard!`) left the
   dashboard on; a restore puts each link back. Options:
     :home :from-dir :rev
     :base          the newest commit of origin's main the checkout contains, recorded in the
                    release (`release-base`); optional
     :tag           the release tag naming that base, recorded in the release (`release-tag`);
                    optional
     :made-of       {:tree :commit}, what the release is copied from in place of `from-dir` as it is now
                    (`install-release!`); optional
     :stop!         (fn []) stop the supervised daemon and wait for it to exit
     :start!        (fn []) start it again; it runs whatever `current` points at
     :start-previous! (fn []) start the core again in a restore, as the previous release ran it —
                    its service's definition as it was before the upgrade, not as :start! writes
                    it now; optional, :start! by default
     :put-back-core! (fn []) give the core back the definition it had before the upgrade without
                    starting it — what a restore does in place of :start-previous! when it does
                    not start the previous core; optional
     :preflight!    (fn [release-dir]) why the installed release could not serve under what the
                    upgrade would run it with, or nil; asked before anything is stopped. Optional
     :rebuild!      (fn [release-dir]) rebuild the stored state under that release's fold
     :decode-store! (fn [release-dir]) convert the store back to the format before that release's,
                    with that release's code (`nido.core.store/decode-store!`). Required only when
                    the new release writes a later store format than the one that ran.
     :start-others! (fn []) start the intake host and the dashboard, which run whatever `current`
                    and `dashboard` point at, answering nil once both serve, or why either does
                    not. Run once the core serves.
     :restore-others! (fn []) put the intake host and the dashboard back on the previous release
                    after a restore, answering as :start-others! does.
     :readings      the name of the readings' store the new release goes on from (`make-readings!`);
                    nil where the person goes without, and it is not asked for
     :timeout-ms    how long a release has to bind the socket, and then to say that it goes on from
                    that store (default `upgrade-timeout-ms`)
   The release is kept only when the core serves, goes on from the store :readings names, and
   :start-others! answers that both serve. Once
   the core has been stopped, every failure leads to the restore — a core that does not serve in
   time, :start-others! answering why, or an exception from :start!, :rebuild! or :start-others! —
   and each restore step runs even when one before it threw, except that the previous core is not
   started when converting the store back failed.
   Answers {:live rev}; {:restored previous-rev :why} only when the core then serves as the
   previous release and :restore-others! answers nil; otherwise {:unrestored previous-rev :why},
   :why naming each step that did not come back. A failure before it stops the core — reading the
   clutch's release, installing the release, a store format it has no way back from, a
   :preflight! that answers why — is
   {:refused why}, with current left on the release that ran and nothing stopped: nothing before
   the stop throws."
  [{:keys [home rev stop! start! rebuild! start-others! readings timeout-ms] :or {timeout-ms upgrade-timeout-ms} :as opts}]
  (let [opts (assoc opts :timeout-ms timeout-ms)
        [ps old old-dashboard refused]
        (try (let [ps (paths (or home (nido-home)))] [ps (current-release ps) (dashboard-release ps) nil])
             (catch Exception e [nil nil nil (str "the clutch's release could not be read: " (message e))]))
        plan (if refused {:refused refused} (prepare ps old opts))]
    (if (:refused plan)
      plan
      (let [{:keys [new rebuild?]} plan
            ;; one that stands among the running release's stores is that release's too
            shared?  (and readings (.exists (io/file (:core ps) "readings" (str readings ".whole"))))
            without  (atom nil)
            stopped? (try (stop!) true (catch Exception e (message e)))
            logged   (.length ^java.io.File (core-log ps))]
        (if (string? stopped?)
          {:refused (str "stopping the core failed: " stopped?)}
          (let [why (try
                      (when rebuild? (rebuild! new))
                      (relink! (:previous ps) old)
                      (relink! (:current ps) new)
                      (relink! (:dashboard-previous ps) old-dashboard)
                      (relink! (:dashboard ps) new)
                      (start!)
                      (if (serving? (assoc ps :rev rev) timeout-ms)
                        (or (when readings (reset! without (readings-refusal (assoc ps :rev rev) timeout-ms)))
                            (some->> (start-others!) (str "release " rev " served, but the intake host and the dashboard did not both serve: ")))
                        (str "release " rev " did not bind the socket within " (quot timeout-ms 1000) "s"
                             (some->> (start-refusal ps logged) (str ": its "))))
                      (catch Exception e (str "release " rev ": " (message e))))]
            (if-not why
              {:live rev}
              (let [failed (restore! ps old new opts (assoc plan :old-dashboard old-dashboard
                                                                 :forget (when (and @without (not shared?)) readings)))
                    prev   (some-> old io/file .getName)]
                (if (empty? failed)
                  {:restored prev :why why}
                  {:unrestored prev :why (str why "; " (str/join "; " failed))})))))))))

(def dashboard-timeout-ms
  "How long `move-dashboard!` gives the dashboard to serve once restarted, on either release."
  180000)

(defn ^{:malli/schema [:=> [:cat :map] :map]} move-dashboard!
  "Move the dashboard alone onto release `rev` of checkout `from-dir` — what follows a Surface-only
   landing — keeping it there only once it serves. Options:
     :home :from-dir :rev
     :base :tag :made-of  as `upgrade!` takes them; optional
     :restart!      (fn []) restart the dashboard alone; it runs whatever `dashboard` points at
     :serves?       (fn [timeout-ms]) whether the dashboard serves within `timeout-ms`
     :restore!      (fn []) put the dashboard back as it ran before the move, on the release it ran,
                    its link already put back; answers nil once it does, or why not. Run even when
                    there is no such release. Default: :restart! again and ask :serves?
     :timeout-ms    default `dashboard-timeout-ms`
   Installs the release (`install-release!`), points `dashboard-previous` at the release the
   dashboard ran (`dashboard-release`) and `dashboard` at the new one, restarts it and waits for it
   to serve: {:live rev}. When it does not — or :restart! or :serves? throws — `dashboard` is
   pointed back at the release it ran and the dashboard put back there by :restore!, which runs
   whether or not the relink threw: {:restored previous-rev :why} once both came back, else {:unrestored previous-rev :why}. A failure before anything moved —
   reading the clutch's release, installing the release — is {:refused why}, which says so when
   the dashboard, left as it was, does not serve either. It never stops,
   restarts or relinks the core, the intake host, `current` or `previous`."
  [{:keys [home from-dir rev base tag made-of restart! restore! serves? timeout-ms] :or {timeout-ms dashboard-timeout-ms}}]
  (let [[ps prev refused] (try (let [ps (paths (or home (nido-home)))] [ps (dashboard-release ps) nil])
                               (catch Exception e [nil nil (str "the clutch's release could not be read: " (message e))]))
        [new refused] (if refused
                        [nil refused]
                        (try [(install-release! ps from-dir rev base tag made-of) nil]
                             (catch Exception e [nil (str "installing release " rev " failed: " (message e))])))
        secs   (quot timeout-ms 1000)
        served (fn [] (try (if (serves? timeout-ms) true false)
                           (catch Exception e (str "checking that it serves threw: " (message e)))))]
    (if refused
      ;; nothing moved, and the dashboard may have been down before: the verb says so
      (let [ok (served)]
        {:refused (cond-> refused
                    (not (true? ok)) (str "; the dashboard serves on neither release"
                                          (when (string? ok) (str " (" ok ")"))))})
      (let [why    (try (relink! (:dashboard-previous ps) prev)
                        (relink! (:dashboard ps) new)
                        (restart!)
                        (let [ok (served)]
                          (cond (true? ok) nil
                                (string? ok) (str "release " rev ": " ok)
                                :else (str "the dashboard did not serve on release " rev " within " secs "s")))
                        (catch Exception e (str "release " rev ": " (message e))))
            pname  (some-> prev io/file .getName)]
        (if-not why
          {:live rev}
          (let [restore! (or restore!
                             (fn []
                               (when prev
                                 (restart!)
                                 (let [ok (served)]
                                   (cond (true? ok) nil
                                         (string? ok) ok
                                         :else (str "the previous release " pname " did not serve within " secs "s"))))))
                step     (fn [what f]
                           (try (f) (catch Exception e (str what " failed: " (message e)))))
                back     (->> [(step "relinking the dashboard's previous release"
                                     #(do (relink! (:dashboard ps) prev) nil))
                               (step "putting the dashboard back on the previous release" restore!)
                               (when-not prev
                                 "there is no previous release for the dashboard to serve as")]
                              (remove nil?)
                              (str/join "; ")
                              not-empty)]
            (if back
              {:unrestored pname :why (str why "; " back)}
              {:restored pname :why why})))))))

(defn ^{:export true :malli/schema [:=> [:cat [:* :any]] :any]} -main
  "`run <nido-dir>`: run the daemon, as the release it runs from (its working directory's real
   name — the supervisor runs it in `current`). `rebuild`: nothing — every state is folded from the
   log when the store opens. `decode-store`: refused — the log has no earlier format.
   `gate <nido-dir>`: print what the gate would refuse. `prepare`: make the stores this release's
   readings go on from, beside the core that runs (`nido.core.derivation/prepare!`). `setup`: the command a person types to set
   up a clutch — open its store, creating it where there is none, and record its :operator Owner in
   it, before anything of the clutch is started or called; nothing else [operator-enclosure]."
  [& [cmd a]]
  ;; Before any of them opens a database.
  (sqlite/use-own!)
  ;; The core's composition root: the core, and its rebuild, decode and gate, run in their
  ;; clutch's operator Enclosure, made at the first bounded call, which runs there
  ;; [operator-enclosure].
  (alter-var-root #'launch/*enclosure*
                  (constantly (delay ((requiring-resolve 'nido.platform.enclosure/make)
                                      {:kind :operator :id ((requiring-resolve 'nido.core.client/operator-key))}
                                      :operator {}))))
  (case cmd
    "run"     (run! {:rev (str (.getFileName (.toRealPath (.toPath (io/file (System/getProperty "user.dir")))
                                                          (make-array java.nio.file.LinkOption 0))))
                     :nido-dir a})
    "decode-store" (do (println "the core's log has no earlier format to convert back to") (System/exit 2))
    ;; Every state is folded from the log when the store opens: nothing is kept to rebuild.
    "rebuild" (println "rebuilt 0 workstreams: the log's states are folded when the store opens")
    "prepare" (let [ps (paths)]
                (try (prn ((requiring-resolve 'nido.core.derivation/prepare!)
                           {:home (:home ps) :code code-keys :when-settled #(when-settled ps %)}))
                     (catch Throwable t
                       (.printStackTrace t)
                       (println (whole-message t))
                       (flush)
                       (System/exit (if ((requiring-resolve 'nido.core.derivation/of-the-machine?) t) 3 1))))
                (System/exit 0))
    "setup"   (let [ps (paths)
                    s  ((requiring-resolve 'nido.core.store/open) (:db ps))]
                (try (operator-recorded! s (:home ps))
                     (println "its clutch's operator is recorded in" (:db ps) (pr-str (operator-of (:home ps))))
                     (finally ((requiring-resolve 'nido.core.store/close) s))))
    "gate"    (let [ps (paths)
                    s  ((requiring-resolve 'nido.core.store/open) (:db ps))]
                (alter-var-root #'launch/*recorder* (constantly (operator-recorded! s (:home ps))))
                (prn (gate s {:probes {:session-verb ["bb" "--config" (str a "/bb.edn") "nido:session:provision" ":check" "true"]
                                         :commit-gate (commit-gate-argv a nil)}}))
                ((requiring-resolve 'nido.core.store/close) s))))
