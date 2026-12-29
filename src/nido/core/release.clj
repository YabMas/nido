(ns nido.core.release
  "The core daemon as it runs: one release of the code, assembled from the core's modules, run in
   its role's container on nido's runtime, and replaced only through a gated upgrade.

   Where it lives, under the nido home's `core/`:
     murmur.db, control.db the store, with blobs/ beside it
     core.sock             the command socket
     read.sock             the read socket: every read and the feed (`nido.core.read`)
     turns/                the turns' run directories
     workstreams/<ws>/     a conductor turn's working directory
     release.edn           {:rev :pid :started-at}, written once the socket is bound
     readings/             what the readings' engine keeps of its state, made again from the log
     derivation.edn        what that engine is doing (`nido.core.derivation`)
     stopped.edn           {:at epoch-ms}, written as a daemon that served stops; read and removed
                           by the next start

   A START is the only recovery path (see `run!`): wait until no other process writes the store
   (`store-lock`), open it, pass the health gate, run the
   reaper once — every Job the last core
   launched is ended with its Enclosure, its Launcher gone —
   resume every review claim that held at the last stop (`resume-claims!`), hand the rules and the
   provisioner every workstream not closed, and only then bind the socket. Nothing is committed before the gate passes
   but its clutch's operator, recorded once so the gate's probes run in its Enclosure, and nothing
   needs a shutdown step.

   A release is an image, `nido:<commit>`, and the core runs in a container of it on nido's
   runtime: an UPGRADE is the runtime's (`nido.platform.runtime/upgrade!`), which starts the new
   release's core on the same home and keeps it only once it serves (`serving?`).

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
            [nido.platform.sealed :as sealed]))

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
      :current (str core "/current")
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
  "The first act of a verb that sets up the clutch under nido home `home` — `bb nido:clutch:adopt`,
   `bb nido:clutch:import`: where its store records no operator yet, open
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
   `read-hooks`, nido's own checkout gives no commit gate to put on the runs; else `{:hooks h}`."
  [problems read-hooks]
  (if (seq problems)
    {:refused problems}
    (if-let [hooks (read-hooks)]
      {:hooks hooks}
      {:refused [{:problem :no-commit-gate}]})))

(def ^:private refusal-line "gate refused:")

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
      (let [f (io/file (:operator-file (paths home)))]
        (io/make-parents f)
        (sealed/write-new! f (pr-str {:id (:id op) :at (or (:at op) 0)}))))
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

(defn- with-awaited-attempts
  "The streams of `wss` ({:ws :state}) whose state records a Job whose Attempt the core awaits
   (`nido.core.domain/attempt-awaited?`): the ones a starting executor is handed. Closed ones too —
   a workstream can close while its Job runs, as a landing's own `land:record` closes it."
  [wss]
  (filter (fn [{:keys [state]}] (some (requiring-resolve 'nido.core.domain/attempt-awaited?) (vals (:jobs state)))) wss))

(defn- host-boot-id
  "This host boot's id as the kernel gives it — /proc/sys/kernel/random/boot_id, the runtime's — or
   nil when it cannot be read. The id, never the boot time."
  []
  (try (not-empty (str/trim (slurp (io/file "/proc/sys/kernel/random/boot_id"))))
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

(defn ^{:malli/schema [:=> [:cat :string [:sequential :map] :int] [:sequential :map]]} presence-lost
  "The keyed commands taking down, at host boot `boot-id`, every session a Session of `wss` holds up
   at `at`: the boot stopped it, and one brought up since beats again. Keyed as `sessions-lost` is."
  [boot-id wss at]
  (for [{:keys [ws state]} wss
        n (sort ((requiring-resolve 'nido.core.domain/session-members-up) state))]
    {:key (str "boot/" boot-id "/" ws "/" n) :ws ws
     :command {:command :record-session-silence :name n :heard-at at :why :host-booted}}))

(defn- account-for-boot!
  "Record lost every ready session of an open unit, and down every session held up, when the host
   booted since the boot recorded in `boot-file`, then record this one. The boot is recorded only once those commands are
   answered, so a daemon killed before then records them at its next start. A home with no boot
   recorded yet assumes nothing: it records this boot and loses no session."
  [boot-file submit wss]
  (when-let [boot (host-boot-id)]
    (let [was (try (:id (edn/read-string (slurp boot-file))) (catch Exception _ nil))]
      (when (and was (not= was boot))
        (let [lost (sessions-lost boot wss)
              cs   (into (vec lost) (presence-lost boot wss (System/currentTimeMillis)))]
          (log "host booted since the last start: recording" (count lost) "sessions lost and"
               (- (count cs) (count lost)) "down")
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
   :fukan kind's request, never the agent's; an :explorer Job a fukan process that stays up,
   admitted against what one is measured to use."
  {:fukan-check :fukan :explorer :explorer})

(def ^:private ^:dynamic *probe-ms*
  "How often the machine port asks an Enclosure a lease awaits whether a process runs in it yet. A
   test seam: only a test binds it shorter, around the port's construction."
  5000)

(defn- machine-port
  "The dispatcher's machine port over the machine's gate (platform-admission), for each Job's
   memory and CPU as one start: `:hold!` takes a lease at once or answers that it cannot, {:never-fits why} that the host
   never could, or {:shut-out? true} that only what is up keeps it out — once per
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
   again. A lease no running Job wants is withdrawn a minute after the first sync that found it so —
   never counted from when it was taken, since the pass that took it submits its admission only once
   every other Job has been asked for — while the admission it was taken for commits; and never while
   an Attempt's start is taking hold of it, which would find it on the gate still and go on under a
   lease about to end. One naming an Enclosure is left to end with it. A start's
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
        ;; Held while a lease is withdrawn, and while one is found or taken and claimed.
        handover (Object.)
        gate-key (let [home (try (nido-home) (catch Throwable _ ""))] #(str home "#" %))
        ;; A lease a core before this one took under the same key, still held: adopted, not taken
        ;; again.
        adopt!  (fn [k]
                  (when-let [l (try ((req 'nido.platform.admission/keyed) (gate-key k))
                                    (catch Throwable t (log "reading the gate's leases failed:" (.getMessage t)) nil))]
                    (swap! leases assoc k {:lease l :contained? (boolean (:container l))})
                    l))
        ;; Nested only in the lease of the Job that owns it, never in whatever lease this process
        ;; happens to hold: independent Jobs reserve side by side.
        take!   (fn [k {:keys [kind parent cpu type declared? class arrival cap-bytes request-bytes]}]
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
                                 (pos-int? cap-bytes) (assoc :cap-bytes cap-bytes)
                                 ;; what its opener declared it takes, over what its kind measured
                                 (pos-int? request-bytes) (assoc :request-bytes request-bytes)))]
                        (when-not (:starved r)
                          (swap! leases assoc k {:lease r}))
                        r)))
        ;; Lease `k`'s Enclosure named as its container where a process runs in it now — never an
        ;; empty one, which reads as ended. True once named; a lease withdrawn meanwhile is not
        ;; taken back.
        name!   (fn [k enclosure]
                  (let [{:keys [lease contained?]} (get @leases k)]
                    (cond
                      (nil? lease) false
                      contained?   true
                      ;; an Enclosure nothing here can read: its lease stays this process's, and is
                      ;; withdrawn once its Job ended
                      (not ((req 'nido.platform.enclosure/made-here?) enclosure)) false
                      (empty? (:members ((req 'nido.platform.enclosure/members) (req 'nido.platform.launch/call!) enclosure)))
                      false
                      :else
                      (if-let [named ((req 'nido.platform.admission/contain!) lease {:enclosure enclosure})]
                        (do (swap! leases (fn [m] (cond-> m (contains? m k) (update k assoc :lease named :contained? true))))
                            true)
                        ;; it stopped holding before its process was seen: let go of, so the next
                        ;; sync takes one for the Job that runs
                        (do (swap! leases dissoc k) false)))))
        ;; Asked every `probe-ms` until a process runs in the Enclosure and it is named, or the lease
        ;; is withdrawn: naming waits on no commit, so a Job whose process starts after the last
        ;; sync has its Enclosure named all the same.
        await!  (fn [k enclosure]
                  (when ((req 'nido.platform.enclosure/made-here?) enclosure)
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
                    (.start))))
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
               (locking handover
                 (when-let [k (ensure! ws job)]
                   (claim! k)
                   k)))
     ;; The Enclosure an Attempt of Job `job` of stream `ws` is recorded to run in, named on that
     ;; Job's lease as awaited before its process can start: a core that stops before naming it
     ;; once a process runs there leaves a lease the kernel still holds [held-is-read-off-the-kernel].
     :expect! (fn [ws job enclosure]
                (let [[k claimed]
                      ;; Claimed for this Attempt in the same step that reads it, so a sync that
                      ;; would withdraw it — its Job's admission is committed, but not yet in the
                      ;; states the sync was handed, and the lease is past its grace — leaves it
                      ;; held: it is this Attempt's, and the Attempt's record is committed.
                      (locking handover (when-let [k (ensure! ws job)] [k (claim! k)]))]
                  (when (and k (nil? claimed))
                    ;; let go of between finding it and claiming it: no lease covers the Attempt
                    (throw (ex-info (str "the lease " k " was withdrawn before its Attempt's Enclosure was named")
                                    {:key k :enclosure enclosure})))
                  (when-let [{:keys [lease contained?]} claimed]
                    ;; Thrown, never logged and passed over: a lease that does not await the
                    ;; Enclosure must not let its Attempt's process start (`attempt-awaited`).
                    (when-not contained?
                      ((req 'nido.platform.admission/contain!) lease {:enclosure enclosure :awaiting? true})
                      (await! k enclosure)))))
     :hold! (fn [k start]
              (if (contains? @leases k)
                ;; Dispatched again before its admission was published: the lease it took holds.
                true
                (let [r (locking handover (or (:lease (get @leases k)) (take! k start)))]
                  (cond
                    (:never-fits r) {:never-fits (:never-fits r)}
                    (:shut-out? r)  {:shut-out? true}
                    :else           (not (:starved r))))))
     :sync! (fn [desired]
              (let [now (System/currentTimeMillis)
                    ;; One no sync has seen its Job run under has its grace from the first sync
                    ;; that found it unwanted, and again from an Attempt's claim (`:expect!`): its
                    ;; Job's admission is committed, only not yet in the states handed here.
                    stale? (fn [k {:keys [unwanted-at seen? expected-at]}]
                             (and (not (contains? desired k))
                                  (or seen?
                                      (and unwanted-at
                                           (> (- now (max unwanted-at (or expected-at 0))) grace)))))]
                ;; Off this process's hold and off the gate as one, so no start finds on the gate,
                ;; and goes on under, a lease that is being withdrawn.
                (locking handover
                  (let [[before _] (swap-vals! leases #(into {} (comp (remove (fn [[k v]] (stale? k v)))
                                                                      (map (fn [[k v]] [k (if (or (contains? desired k) (:unwanted-at v))
                                                                                            v
                                                                                            (assoc v :unwanted-at now))])))
                                                             %))]
                    (doseq [[k {:keys [lease] :as v}] before
                            :when (stale? k v)]
                      ;; Withdrawn only where no Enclosure is named: a named one ends with its work.
                      (try ((req 'nido.platform.admission/release!) lease)
                           (catch Throwable t (log "releasing a memory lease failed:" (.getMessage t)))))))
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

(defn- attempt-awaited
  "`submit` with every Attempt's record (`:record-attempt`), once committed, naming the Enclosure it
   records as awaited on its Job's lease (`expect!`, fn [ws job enclosure]) — before its outcome is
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
                            (expect! ws (:job command) (:enclosure command))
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
            (try (expect! ws (:job command) (:enclosure command))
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

(declare release-code-keys)

(defn- code-keys
  "Every namespace's code key of the release this process runs: the ones recorded at install; run
   from a checkout, which records none, they are computed from its source."
  []
  (let [root (str (release-root))] (or (release-code-keys root) (code-key/of-tree root))))

(defn- lock-of
  "The open channel holding the OS file lock on `file` of the clutch's core directory, or nil where
   another holds it, in this process or in any container of the clutch. Closed, it is let go."
  ^java.nio.channels.FileChannel [ps file]
  (let [f (io/file (:core ps) file)
        _ (io/make-parents f)
        ch (java.nio.channels.FileChannel/open
            (.toPath f)
            ^"[Ljava.nio.file.OpenOption;"
            (into-array java.nio.file.OpenOption [java.nio.file.StandardOpenOption/CREATE
                                                  java.nio.file.StandardOpenOption/WRITE]))]
    (if (try (.tryLock ch) (catch Exception _ nil))
      ch
      (do (.close ch) nil))))

(def ^:private store-lock
  "The file whose lock every writer of the clutch's store holds for as long as it has the store open: the
   core until its process ends, `setup`, `gate` and an import (`relocate-store!`) until they close it. A reader takes none. The lock is
   the kernel's and the process's: closing any descriptor of the file gives it up, so nothing in a
   process that holds it may open that file again, to read it either."
  "serving.lock")

(defonce ^:private store-held (atom nil))

(defn- hold-store!
  "Take `store-lock` for this process. Where another holds it, say so once and wait until it is let go: a
   core that waits serves nothing and opens nothing, and goes on looking for a cut-off upgrade."
  [ps]
  (loop [said? false]
    (if-let [ch (lock-of ps store-lock)]
      ;; kept: a channel nobody holds is closed, and its lock with it
      (reset! store-held ch)
      (do (when-not said? (log "another process has this clutch's store open to write: this core waits until that one ends"))
          (Thread/sleep 1000)
          (recur true)))))

(defn- with-store
  "Call `f` with the store of `ps` open to write, or, where another process has it so, say so and exit 1."
  [ps f]
  (if-let [ch (lock-of ps store-lock)]
    (with-open [_ ch]
      (let [s ((requiring-resolve 'nido.core.store/open) (:db ps))]
        (try (f s) (finally ((requiring-resolve 'nido.core.store/close) s)))))
    (do (log "refused: another process, a core of this clutch, has the store" (:db ps) "open to write, and only one may")
        (System/exit 1))))

(defn ^{:malli/schema [:=> [:cat :string [:map-of :string :string]] :map]} relocate-store!
  "Rewrite every path `moves` relocates in the store of the clutch under nido home `home`, which a move
   between machines carried here (`nido.core.store/relocate!`), holding `store-lock` meanwhile, and answer
   what it answers. Where another process has the store open to write it throws, saying so, and rewrites
   nothing."
  [home moves]
  (let [ps (paths home)]
    (if-let [ch (lock-of ps store-lock)]
      (with-open [_ ch] ((requiring-resolve 'nido.core.store/relocate!) (:core ps) moves))
      (throw (ex-info (str "another process, a core of this clutch, has the store " (:db ps) " open to write, and only one may")
                      {:refused :store-held :home home})))))

(def ^:private swap-lock
  "The file whose lock whoever puts a release in place of another holds for as long as it does
   (`while-swapping`), and whoever deletes a store for as long as that takes (`when-settled`)."
  "swap.lock")

(defn- when-settled
  "Call `f` where no release is being put in place of another, and let none begin until it ended: true;
   else nil, as where that cannot be told."
  [ps f]
  (when-let [ch (try (lock-of ps swap-lock) (catch Exception _ nil))]
    (with-open [_ ch] (f) true)))

(defn ^{:malli/schema [:=> [:cat :map fn? [:? :int]] :any]} while-swapping
  "Call `f`, which puts a release in place of another in the clutch of `ps`, and answer what it answers.
   No store of the readings is deleted meanwhile (`when-settled`): one being deleted as this is called
   is waited for, `wait-ms` at most; after that it throws, `f` never called, saying so (::not-begun).
   The lock is the kernel's, so it ends with the process."
  [ps f & [wait-ms]]
  (let [end (+ (System/currentTimeMillis) (or wait-ms 600000))
        ch  (loop []
              (or (lock-of ps swap-lock)
                  (if (< (System/currentTimeMillis) end)
                    (do (Thread/sleep 200) (recur))
                    (throw (ex-info "the board's data is being deleted, or another upgrade runs, and did not end" {::not-begun true})))))]
    (with-open [_ ch] (f))))

(defn- start-derivation!
  "Start the readings' engine over the log under `home`, or say why it did not and answer nil: a core
   that serves goes on serving without it. The code keys are the ones the release recorded as
   its image was built; run from a checkout, which records none, they are computed from its source.
   What another release's engine kept is kept while an upgrade is under way, since that release may be
   put back. `mark` is this core's own (`readings-refusal`)."
  [{:keys [home] :as ps} writer mark]
  (try
    ((requiring-resolve 'nido.core.derivation/start)
     {:home home :commits (:commit-times writer) :code code-keys :mark mark :when-settled #(when-settled ps %)})
    (catch Throwable t (log "the readings' engine did not start:" (or (ex-message t) (str (class t)))) nil)))

(def ^{:malli/schema :int} stays-owed-exit
  "What the verb of the owed upgrade exits with where it moved nothing for want of the board's data and
   told no landing so: the upgrade stays owed, the core has the data made again, and it was no try."
  3)

(def ^:private upgrade-runs
  "What the verb of the owed upgrade is started for: where each run is kept and what the core's log says."
  {:upgrade {:dir "landing-upgrades" :said "starting the upgrade the landings owe, onto"}
   :prepare {:dir "landing-prepares" :said "making the readings' stores for the upgrade onto"}
   :settle  {:dir "landing-settles" :said "reading main for a landing by hand nobody answered for:"}})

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
   none to wait for; with the image it was made by (:image ps, a content id) and that image's release
   name (:release ps), which the upgrade goes onto. With a `commit` of nil, that none does. A store named counts as one more making
   (`readings-made`) but where it was found standing (:stood? ps), which only its making can tell
   (`make-readings!`): a store made again has the name of the one that was deleted."
  [ps commit]
  ;; two may say so at once, and neither making may go uncounted
  (let [end (+ (System/currentTimeMillis) 10000)]
    (with-open [_ (loop [] (or (lock-of ps "prepared.lock")
                               (if (< (System/currentTimeMillis) end)
                                 (do (Thread/sleep 50) (recur))
                                 (throw (ex-info "another process says what was prepared, and did not end" {})))))]
      (let [made (readings-made ps commit)
            part (io/file (str (prepared-file ps) ".part"))]
        (io/make-parents part)
        ;; whole or as it was: a full disk leaves what was said last
        (spit part (pr-str (cond-> {:commit commit :groups (:readings ps) :onto (:onto ps)
                                                  :made (cond-> made (and (:readings ps) (not (:stood? ps))) inc)}
                                           (:image ps) (assoc :image (:image ps) :release (:release ps)))))
        (java.nio.file.Files/move (.toPath part) (.toPath (prepared-file ps))
                                  (into-array java.nio.file.CopyOption [java.nio.file.StandardCopyOption/ATOMIC_MOVE
                                                                        java.nio.file.StandardCopyOption/REPLACE_EXISTING])))))
  nil)

(defn ^{:malli/schema [:=> [:cat :map :string] [:maybe [:map [:groups [:maybe :string]] [:onto [:maybe :string]]
                                                                 [:image {:optional true} :string] [:release {:optional true} [:maybe :string]]]]]} readings-prepared
  "What `readings-prepared!` last said of `commit`, :groups naming the store and :onto the commit it was made of and
   :image and :release the image that made it, while that store stands;
   nil where it said nothing of it, or another release's making has deleted the store since."
  [ps commit]
  (let [{:keys [groups] :as said} (prepared ps)]
    (when (and (= commit (:commit said)) (or (nil? groups) (readings-stand? ps groups)))
      (select-keys said [:groups :onto :image :release]))))

(defn ^{:malli/schema [:=> [:cat :map :string] :boolean]} readings-prepared?
  "Whether `readings-prepared!` last said so of `commit`, and the store it named stands still."
  [ps commit]
  (some? (readings-prepared ps commit)))

(defn ^{:malli/schema [:=> [:cat :map :int] [:maybe :string]]} readings-refusal
  "Why release `rev`, whose core serves, is not kept for want of the readings' store it was to go on
   from, or nil once its engine says it goes on from it. Read of what that core itself wrote, never
   the one before it — told by the mark it made at its start, written beside both, since two cores in
   containers of their own can have one pid: that it makes a store anew, that it failed, or nothing within `timeout-ms`."
  [{:keys [home release-file rev]} timeout-ms]
  (let [read-edn #(try (edn/read-string (slurp %)) (catch Exception _ nil))
        end (+ (System/currentTimeMillis) timeout-ms)]
    (loop []
      (let [{:keys [mark state making? failure]} (read-edn (io/file home "core" "derivation.edn"))
            its-own? (and mark (= mark (:mark (read-edn release-file))))]
        (cond
          (and its-own? (= :failed state)) (str "release " rev " could not open the board's data: " (:why failure))
          (and its-own? making?)           (str "release " rev " had to make the board's data again")
          (and its-own? (false? making?))  nil
          (< (System/currentTimeMillis) end) (do (Thread/sleep 200) (recur))
          :else (str "release " rev " did not say within " (quot timeout-ms 1000) " s whether it has the board's data"))))))

(defn ^{:malli/schema [:=> [:cat :map :string] :any]} forget-readings!
  "Have the readings' store named `groups` stand as ready no longer: it is deleted, and no commit is said
   to have its stores made. Throws where one of its files could not be deleted."
  [ps groups]
  ;; what says it is whole goes first: a kill on the way leaves none that says so of a store that is gone
  (doseq [^java.io.File f (sort-by #(let [n (.getName ^java.io.File %)] (cond (str/ends-with? n ".whole") 0 (str/ends-with? n ".db") 1 :else 2))
                                   (mapcat #(.listFiles (io/file (:core ps) %)) ["readings" "readings-next"]))
          :when (str/starts-with? (.getName f) groups)]
    (java.nio.file.Files/deleteIfExists (.toPath f)))
  (java.nio.file.Files/deleteIfExists (.toPath (prepared-file ps))))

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
  "How long `make-readings!` may take: both tries, each to its bound and ended there. What a try waits
   for the machine's memory comes on top."
  []
  (* 2 (+ (policy/of [:landing :readings-budget-ms]) 60000)))

(defn- last-said [out] (last (remove str/blank? (str/split-lines (str out)))))

(defn- made-readings
  "One try of `make-readings!`: {:ready <the store's name>}, :stood? where it was found
   standing, or {:failed why}, :again? where the cause is not of the release's own code, or nothing was
   said of it."
  [run]
  (try (let [budget-ms (policy/of [:landing :readings-budget-ms])
             {:keys [exit out err timed-out not-started message]}
             (run ["clojure" "-J--enable-native-access=ALL-UNNAMED" "-J-Xmx4g" "-M" "-m" "nido.core.release" "prepare"]
                  {:env (clutch/child-env) :timeout-ms budget-ms})]
         (cond
           ;; neither has an exit, nor anything on stderr
           not-started {:failed (str "it could not be started: " message) :again? true}
           timed-out   {:failed (str "it did not end within " (quot budget-ms 60000) " min") :again? true}
           (= 0 exit)  (let [{:keys [prepared groups]} (edn/read-string (last-said out))]
                         (cond-> {:ready groups} (= :stands prepared) (assoc :stood? true)))
           :else
           (cond-> {:failed (or (last-said out) (last-said err) (str "it exited " exit))}
             ;; `-main` exits 1 for the release's own code, as clojure does for source that does not load;
             ;; a JVM the machine had no memory for says so on its stdout. Both say why: an exit 1 that
             ;; says nothing is neither's
             (or (not= 1 exit) (not (or (last-said out) (last-said err))) (before-main? (str err "\n" out))) (assoc :again? true))))
       (catch Exception e {:failed (or (ex-message e) (str (class e))) :again? true})))

(defn ^{:malli/schema [:=> [:cat fn? fn?] :map]} make-readings!
  "Make the stores the readings of a release go on from, beside the core that runs and over the clutch
   this process acts for, in a JVM of that release's own code (`-main`'s prepare), which `run` (fn [argv
   {:env :timeout-ms}]) runs in a container of its image, answering as platform-launch's bounded call
   does: {:ready <the store's name>} once they stand, :stood? where they did already and none was made,
   or {:failed why}, with :again? where the cause is not of the release's own code — the machine, a kill,
   memory, one that never started. That is tried once more here, and is no failure of the release after
   it. `say!` is told of each failure."
  [run say!]
  (let [failed (fn [why then] (say! (str "The board's data could not be prepared (" why "). The current release goes on; " then)))
        a (made-readings run)
        b (if (:again? a) (do (failed (:failed a) "nido tries once more.") (made-readings run)) a)]
    (when (:failed b) (failed (:failed b) (if (:again? b) "nothing says the release is at fault." "the release is at fault.")))
    b))

(defn- upgrade-port
  "How the core starts the upgrade its landings owe, kept past itself: {:running? :start! :ended :another? :served?} for
   `nido.core.reconcile/pay-upgrade!`. Each run is a verb container of this release's
   (`nido.platform.runtime/start-landing-upgrade!`), which the upgrade it asks for leaves running,
   and is kept as a file of its own in the directory `upgrade-runs` gives `run`, named for when it started and the
   commit it was for, holding what the runtime answered: one runs while the newest file's container
   does. `:ended` is that newest run once it does not — {:at :commit :words}, its commit cut to twelve
   characters and why it did not start, or that it said nothing — or nil, for one whose verb exited
   saying how it went too (0, or `stays-owed-exit`): a core started since reads
   the same run and counts it as the one before would have. `:another?` says whether an upgrade
   somebody else began is under way, and `:served?` whether the release that serves holds a landing.
   A run whose file could not be written — the disk is full — is held in this process instead, its
   reason naming why, so it is counted like any other and the queue goes on.
   `run` is one of `upgrade-runs`. A :settle that left the same push unanswered is not repeated for
   [:landing :upgrade-retry-ms]."
  [ps run]
  (let [{:keys [said] run-dir :dir} (upgrade-runs run)
        dir    (io/file (:core ps) run-dir)
        req    requiring-resolve
        runs   (fn [] (sort-by #(.getName ^java.io.File %)
                               (filter #(str/ends-with? (.getName ^java.io.File %) ".edn") (.listFiles dir))))
        commit (fn [owed] (subs (:commit owed) 0 (min 12 (count (:commit owed)))))
        answer (fn [f] (try (edn/read-string (slurp f)) (catch Exception _ nil)))
        ;; the newest run whose file could not be written: {:at :commit :answer :unkept why}
        unkept (atom nil)
        newest (fn []
                 (let [^java.io.File f (last (runs))
                       kept (when f
                              {:at     (parse-long (first (str/split (.getName f) #"-")))
                               :commit (str/replace (.getName f) #"^\d+-|\.edn$" "")
                               :answer (answer f)})]
                   (last (sort-by :at (remove nil? [kept @unkept])))))
        runs?  (fn [run] (boolean (some-> (:started (:answer run)) ((req 'nido.platform.runtime/verb-running?)))))]
    {:running? (fn [owed]
                 (boolean
                  (when-let [last-run (newest)]
                    (or (runs? last-run)
                        (and (= :settle run)
                             (= (commit owed) (:commit last-run))
                             (< (- (System/currentTimeMillis) (:at last-run)) (policy/of [:landing :upgrade-retry-ms])))))))
     :another? (fn [] ((req 'nido.platform.runtime/upgrading?) launch/call!))
     :served?  (fn [{:keys [commit dashboard-only]}]
                 ((req 'nido.platform.runtime/landing-served?) launch/call! commit (boolean dashboard-only)))
     :ended    (fn []
                 (when-let [{a :answer :keys [at commit unkept] :as last-run} (newest)]
                   (when-not (or (runs? last-run)
                                 (and (:started a) (#{0 stays-owed-exit} ((req 'nido.platform.runtime/verb-exit) (:started a)))))
                     {:at     at
                      :commit commit
                      :words  (str (when (= :prepare run) "the board's data could not be prepared: ")
                                   (if (:started a)
                                     "it ended without saying how it went"
                                     (str "it did not start: "
                                          (or (:refused a) (:message a) (get-in a [:unavailable :message])
                                              (some-> a pr-str) "nothing was answered")))
                                   (when unkept (str "; and its record could not be written: " unkept)))})))
     :start!   (fn [owed]
                 (.mkdirs dir)
                 (doseq [^java.io.File old (drop-last 20 (runs))] (.delete old))
                 (log said (commit owed))
                 (let [r  (cond-> (try ((req 'nido.platform.runtime/start-landing-upgrade!) launch/call!
                                        {:commit (commit owed) :run run})
                                       (catch Throwable t {:refused (or (ex-message t) (str (class t)))}))
                            ;; what one that starts no container was to move, which its output would say
                            (:dashboard-only owed) (assoc :dashboard-only true))
                       at (System/currentTimeMillis)
                       f  (io/file dir (str at "-" (commit owed) ".edn"))]
                   (when-not (:started r) (log "it did not start:" (pr-str (or (:refused r) r))))
                   (try (spit f (pr-str r))
                        (reset! unkept nil)
                        (catch Exception e
                          (log "its record could not be written:" (ex-message e))
                          ;; what a full disk left of it says less than what is held here
                          (.delete f)
                          (reset! unkept {:at at :commit (commit owed) :answer r :unkept (or (ex-message e) (str (class e)))})))))}))

(defn- reaper-passes
  "The reaper's passes over `port` (`nido.core.reconcile/reap!`'s options): `:before-serving` (fn
   [stop?]), the one a start makes to its end before the core serves, and `:serving` (fn []), every one
   after it. The first removes and brings down no session: each is a verb of up to many minutes, which
   a core that does not serve yet must not wait for, so what is owed of either is the next one's."
  [{:keys [remove! stop!] :as port}]
  (let [reap! (fn [opts] ((requiring-resolve 'nido.core.reconcile/reap!) opts))
        port  (dissoc port :remove! :stop!)]
    {:before-serving (fn [stop?] (reap! (assoc port :stop? stop?)))
     :serving        (fn [] (reap! (assoc port :remove! remove! :stop! stop!)))}))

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

(defn- state-sessions
  "`ws-sessions` of a workstream's (or UnitOfWork's) core state `st`. Pure."
  [st]
  (into (set (for [u (vals (:units st)) :when (:project u)]
               (str (:project u) "/" ((requiring-resolve 'nido.core.provision/unit-session-name) u))))
        (remove str/blank?)
        (some-> (get-in st [:unit-of-work :payload :sessions]) str (str/split #","))))

(defn- ws-sessions
  "The sessions of workstream (or UnitOfWork) `ws`'s units in store `s`, and those a UnitOfWork's
   payload names as the sessions it acts on (`:sessions`, \"<project>/<session>,…\": a session
   recovery's, every session its cause failed to start), as #{\"<project>/<session>\" …}: what a
   turn's Job of it may ask session verbs of on core.sock
   (`nido.platform.runtime/session-scope-refusal`)."
  [s ws]
  (state-sessions ((requiring-resolve 'nido.core.store/state) s ws)))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]}
  store-refusal?
  "Whether `e`, thrown opening the store, is a refusal the store or its log names (`ex-data`'s
   :refused or :murmur/rule: never migrated, a history this release cannot fold), which another try
   only meets again — never a disk or a database that failed, which one may pass. Pure."
  [e]
  (boolean (some (or (ex-data e) {}) [:refused :murmur/rule])))

(defn- stay-stopped!
  "Serve nothing, as a core whose store could not be opened for `e`: where the store refused it
   (`store-refusal?`) in the runtime, whose restart policy would only have it refused again and
   again, this process stays, idle and saying so, until it is stopped or replaced; otherwise it
   exits 3, for that policy to try again."
  [e]
  (if (and (System/getenv "NIDO_CTL_SOCKET") (store-refusal? e))
    (do (log "this core serves nothing and is not started again by itself: upgrade it onto a release that reads its store, or repair the store and restart it")
        @(promise))
    (System/exit 3)))

(defn- reaches-runtime?
  "Whether this core drives its clutch's containers: in nido's runtime, itself, beside the control
   volume."
  []
  (boolean (and (System/getenv "NIDO_CTL_SOCKET")
                ((requiring-resolve 'nido.platform.enclosure.container/runtime?))
                (not ((requiring-resolve 'nido.platform.enclosure.container/delegated?))))))

(defn- look-for-cut-off-upgrades!
  "Look for an upgrade of the clutch cut off — its upgrader gone between setting a container aside and
   its verdict — and have it recovered: once now, before anything a core may fail at, its store the
   first, then every five minutes for as long as this process runs. So a new release's core that
   ends, or stays up serving nothing, still has the release before it put back. It does nothing
   while an upgrade runs. Intake puts back a core one left set aside where none runs.

   Its calls run before the store is open, so their Owner is confirmed by the record the store's
   core wrote of it (`operator-of`), as a verb's are while no core answers [owned-before-it-exists]."
  [home]
  (when (reaches-runtime?)
    (let [rec  {:attempt (fn [_] {:recorded :refused :reason :not-a-job-attempt})
                :owner   (fn [{:keys [id]}]
                           (let [op (operator-of home)]
                             (if (and op (= id (:id op)))
                               {:recorded :committed :position 0 :committed-at (:at op)}
                               {:recorded :refused :reason :owner-not-held})))}
          call (fn [argv opts] (binding [launch/*recorder* rec] (launch/call! argv opts)))
          req  requiring-resolve]
      (try ((req 'nido.platform.runtime/recover-if-cut-off!) call)
           (catch Throwable t (log "a cut-off upgrade could not be looked for:" (or (ex-message t) (str (class t))))))
      ((req 'nido.platform.runtime/watch-cut-off-upgrades!) call 300000)))
  nil)

(declare release-tag)

(defn ^{:malli/schema [:=> [:cat :map] :any]} run!
  "Run the core daemon until the process is killed. Options:
     :home       the nido home (default `nido-home`)
     :rev        this release's name, written to release.edn
     :nido-dir   the nido checkout whose bb.edn holds the session verb, and whose skills every
                 turn is given; the conductor tools run from this release, not from it
     :bb-bin     bb's path
     :probes     {what argv} the gate runs; default `gate-probes`
     :wake-cap   see nido.core.buffer/start
   Exits 3 without binding the socket when the gate refuses, or when the commit gate every run
   carries (`commit-gate-hooks`) cannot be read; one its store refuses binds none either
   (`stay-stopped!`)."
  [{:keys [home rev nido-dir bb-bin probes wake-cap] :as opts}]
  (look-for-cut-off-upgrades! (or home (nido-home)))
  (let [ps (paths (or home (nido-home)))
        req #(requiring-resolve %)
        _ (hold-store! ps)
        s (try ((req 'nido.core.store/open) (:db ps))
               (catch Exception e
                 ;; it opened nothing: another core may
                 (.close ^java.nio.channels.FileChannel @store-held)
                 ;; A store the log does not hold whole — not migrated — or that holds what this
                 ;; release cannot fold is never served.
                 (log (if (store-refusal? e) "the store refused:" "the store could not be opened:")
                      (or (ex-message e) (str (class e))))
                 (stay-stopped! e)))
        ;; Its clutch's operator, durable before any bounded call the core makes in its Enclosure
        ;; — the gate's probes the first [owned-before-it-exists].
        _ (alter-var-root #'launch/*recorder* (constantly (operator-recorded! s (:home ps))))
        probes (or probes (gate-probes nido-dir bb-bin))
        {:keys [refused hooks]} (start-gate (gate s {:probes probes})
                                            #(commit-gate-hooks nido-dir bb-bin))]
    (when (seq refused)
      (log refusal-line (pr-str refused))
      ((req 'nido.core.store/close) s)
      (System/exit 3))
    (let [parts (atom nil)
          ;; this start's own: what tells its words from those of the core before it
          mark  (str (random-uuid))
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
          executors ((req 'nido.executor.registry/executors)
                     {:add-dirs (when nido-dir [nido-dir])
                      :hooks hooks
                      :image #((req 'nido.core.images/fetch) (:images ps) %)})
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
          ;; A Job's Attempt that outlived the Launcher that started it — a stopped core's turn, a
          ;; dead opener's Job, each running in a container of its own — is awaited here from now on.
          adopt   (fn [ws t] ((req 'nido.core.turn/adopt!) runner ws t))
          all-wss ((req 'nido.core.store/changed-since) s 0)
          ;; Each at its own last commit's position, so a rule's key comes out as it did then.
          ;; A closed one too while its sessions are still to be destroyed.
          open-ws? #(let [st (:state %)]
                      (or (not (:closed? st))
                          (seq ((req 'nido.core.domain/sessions-owed) st))))]
      (reset! parts {:runner runner :buffer buffer :provision prov})
      ;; What a publish already handed it is newer than this read, and is kept.
      (swap! reaped #(merge (into {} (map (juxt :ws :state)) all-wss) %))
      ;; The reaper's first pass takes back every Job a stopped core launched in a container of
      ;; its own, and ends every other, with its Enclosure — its Launcher no longer runs — before
      ;; a session they ran in is recorded lost.
      ;; Run here, before anything below reads the units, and to its end: it returns only once
      ;; every reading and every end it makes has answered [reap-converges]. Only this process
      ;; stopping cuts it short; every pass after it is the reaper thread's.
      (let [stopping (atom false)
            {:keys [before-serving serving]} (reaper-passes {:states #(deref reaped) :submit submit
                                                             :remove! remove! :stop! stop!
                                                             :control control :adopt adopt})]
        (.addShutdownHook (Runtime/getRuntime) (Thread. ^Runnable #(reset! stopping true)))
        (before-serving #(deref stopping))
        (swap! parts assoc :reaper
               ((req 'nido.core.reconcile/start)
                {:name "nido-reaper" :resync-ms (policy/of [:reaper :resync-ms])
                 :converge (fn [_] (serving))})))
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
        ;; which sessions are up, off their heartbeats, on a thread of its own: never the writer's
        (let [look ((req 'nido.core.reconcile/presence-look)
                    {:states #(deref reaped) :submit submit
                     :beats (fn [sessions] ((req 'nido.platform.heartbeat/beats) (:home ps) sessions))})
              ex (java.util.concurrent.Executors/newSingleThreadScheduledExecutor
                  (reify java.util.concurrent.ThreadFactory
                    (newThread [_ r] (doto (Thread. ^Runnable r "nido-presence") (.setDaemon true)))))
              every (policy/of [:presence :look-ms])]
          (.scheduleWithFixedDelay ex ^Runnable (fn [] (try (look) (catch Throwable t (log "looking which sessions are up failed:" (.getMessage t)))))
                                   0 every java.util.concurrent.TimeUnit/MILLISECONDS))
        ;; the upgrade the landings owe: a commit makes one due and so does time, so it is looked
        ;; for on a clock, every [:landing :upgrade-check-ms]
        (let [port (assoc (upgrade-port ps :upgrade)
                          :prepare (assoc (upgrade-port ps :prepare) :ready? ready?)
                          :settle (upgrade-port ps :settle))]
          (swap! parts assoc :upgrades
                 ((req 'nido.core.reconcile/start)
                  {:name "nido-landing-upgrade" :resync-ms (policy/of [:landing :upgrade-check-ms])
                   :converge (fn [_] ((req 'nido.core.reconcile/pay-upgrade!) (assoc port :submit submit :states #(deref reaped))))})))
        ((req 'nido.core.buffer/changed!) buffer (rules-seed open-ws? all-wss))
        ((req 'nido.core.provision/changed!) prov open-wss)
        ;; commands only: every read is the read socket's (`nido.core.read`)
        ((req 'nido.core.api/serve!) (cond-> {:socket (:socket ps) :submit submit
                                              :position #((req 'nido.core.store/position) s)}
                                       ;; In nido's runtime the core makes the runtime commands of
                                       ;; every process of its clutch that reaches no runtime — a Job
                                       ;; opening a Job, an upgrade begun from the cli.
                                       ;; On this socket every container of the clutch reaches the
                                       ;; core: a Job's own Jobs alone, for the container its token
                                       ;; names.
                                       (and ((req 'nido.platform.enclosure.container/runtime?))
                                            (not ((req 'nido.platform.enclosure.container/delegated?))))
                                       (assoc :runtime #((req 'nido.platform.runtime/answer)
                                                         launch/call! % {:privileged? false
                                                                         :prepared (partial readings-prepared ps)
                                                                         :ws-sessions (fn [ws] (ws-sessions s ws))}))))
        ;; The control socket, on a volume only the clutch's privileged containers mount (the
        ;; dashboard, the cli, intake): every runtime command, an upgrade's included.
        (when-let [ctl (not-empty (System/getenv "NIDO_CTL_SOCKET"))]
          (when (and ((req 'nido.platform.enclosure.container/runtime?))
                     (not ((req 'nido.platform.enclosure.container/delegated?))))
            ((req 'nido.core.api/serve!) {:socket ctl
                                          :position #((req 'nido.core.store/position) s)
                                          :runtime #((req 'nido.platform.runtime/answer) launch/call! % {:privileged? true :prepared (partial readings-prepared ps)})})
            ;; old release images pruned, and what verbs, builds and upgrades left swept, hourly
            ((req 'nido.platform.runtime/watch-housekeeping!) launch/call!)))
        (spit (:release-file ps)
              (let [pid (.pid (java.lang.ProcessHandle/current))]
                (pr-str {:rev rev :pid pid :mark mark
                         ;; read off this process, which only its own container can do
                         :sqlite (sqlite/line (str (release-root)) pid)
                         ;; the core's own: a cli container kept through an upgrade holds another's
                         :tag (release-tag (str (release-root)))
                         :started-at (str (java.time.Instant/now))})))
        ;; Only a daemon that served records its stop: a start the gate or the store refused held no
        ;; claim, and its exit would date the stop after the one the claims were live at.
        (.addShutdownHook (Runtime/getRuntime)
                          (Thread. ^Runnable #(spit (:stopped-file ps)
                                                    (pr-str {:at (System/currentTimeMillis)}))))
        ;; what the core itself runs around the host's admission gate, which only its container sees
        ((req 'nido.platform.admission/watch-census!))
        (log "serving" (:socket ps) "release" rev "with" (count open-wss) "open workstreams")
        ;; Last, and on a thread of its own: the core serves already, and nothing waits for it.
        (when-let [d (start-derivation! ps w mark)] (swap! parts assoc :derivation d))
        @(promise)))))

;; ── releases and the upgrade ─────────────────────────────────────────────────

(def ^:private code-keys-file
  "The file a release holds every namespace's code key in."
  "code-keys.edn")

(def ^:private tag-mark
  "The file a release holds the release tag naming its base in."
  ".nido-release-tag")

(def ^:private release-tag-re #"^release/\d{4}-\d{2}-\d{2}-\d+$")

(defn- refusal-text [{:keys [reading rule ns path name in root]}]
  (str reading " " rule " "
       (cond path (str/join " → " path)
             root (str root)
             :else (str ns " " name (when in (str " in " in))))))

(defn ^{:malli/schema [:=> [:cat :string [:? [:maybe :string]]] :string]} record-release-facts!
  "Record in release source tree `dir` — a release image's own copy of nido's source, written as
   the image is built (resources/runtime/release.Dockerfile) — what the release carries beside its
   code: every namespace's code key, computed over that tree (`nido.core.code-key/of-tree`), which
   `release-code-keys` reads back; and, when given, `tag`, the release tag
   (`release/<yyyy-mm-dd>-<n>`) naming the commit it was built from, which `release-tag` reads
   back. A blank tag records none; a tag of any other shape is refused. A tree whose declared
   readings `nido.core.readings/check` refuses — a reading whose code reaches I/O or an unfollowed
   resolve — is refused: it throws, naming what was found, so the image is never built; a tree that
   declares no readings is never refused. Answers `dir`."
  [dir & [tag]]
  (let [tag (some-> tag str/trim not-empty)]
    (when (and tag (not (re-matches release-tag-re tag)))
      (throw (ex-info (str "a release records a release tag release/<yyyy-mm-dd>-<n>, not " (pr-str tag)) {:tag tag})))
    (let [r (readings/check (str dir))]
      (when-let [found (:refused r)]
        (throw (ex-info (str "the release is refused: a reading it declares reaches I/O or an unfollowed resolve — "
                             (str/join "; " (map refusal-text (take 5 found))))
                        {:refused found}))))
    (spit (io/file dir code-keys-file) (pr-str (code-key/of-tree (str dir))))
    (if tag
      (spit (io/file dir tag-mark) (str tag "\n"))
      (io/delete-file (io/file dir tag-mark) true))
    (str dir)))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe [:map-of :symbol :string]]]} release-code-keys
  "Every namespace of release `release-dir` to its code key (`nido.core.code-key`), as the release
   recorded them when its image was built (`record-release-facts!`) — what a vocabulary checked out of the
   release declares as :code, and what the core starts its readings' engine with
   (`start-derivation!`) — or nil for a release built before releases recorded them."
  [release-dir]
  (let [f (io/file release-dir code-keys-file)]
    (when (.isFile f) (edn/read-string (slurp f)))))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :string]]} release-tag
  "The release tag (`release/<yyyy-mm-dd>-<n>`) naming the commit release `release-dir` was built
   from, as `record-release-facts!` recorded it, or nil when it recorded none — no release tag named that
   commit, or the release was built before releases recorded one."
  [release-dir]
  (let [f (io/file release-dir tag-mark)]
    (when (.isFile f) (not-empty (str/trim (slurp f))))))

;; ── the upgrade lock ─────────────────────────────────────────────────────────

;; The upgrade lock this process holds — its open channel — while it holds it, so a step run under
;; the hold takes it again for free.
(defonce ^:private held (atom nil))

(defonce ^:private lock-monitor (Object.))

(defn- try-lock
  "The OS file lock on the open channel `ch`, or nil where another holds it, in this process or
   another. Throws where the lock could not be asked for: that says nothing of another holder."
  [^java.nio.channels.FileChannel ch]
  (try (.tryLock ch)
       (catch Exception e
         ;; by name: babashka knows no such class to catch
         (when-not (= "java.nio.channels.OverlappingFileLockException" (.getName (class e))) (throw e)))))

(defn ^{:malli/schema [:=> [:cat :map :any] :any]} with-upgrade-lock
  "Run thunk `f` holding the current clutch's upgrade lock, answering what it answers, or
   {:refused <why> :held-by <who>} without running it while another process holds it. The lock is
   an OS file lock on core/upgrade.lock under the home — the kernel's, which holds between the
   containers sharing the home's volume and is released the moment its holder ends, so it is never
   stale and names no pid, whose number means nothing in another container. A process that holds
   it already runs `f` under its hold; the file names the holder's container (its hostname) for the
   refusal to say. The upgrade itself is held apart by the upgrader's container, its name its lock
   (`nido.platform.runtime/start-upgrader!`).

   Taking the lock never throws: a lock file that cannot be opened, or a lock that cannot be asked
   for, answers {:refused <why>}, naming no holder, without running `f`, a refusal before anything was stopped."
  [ps f]
  (if @held
    (f)
    (let [file (io/file (:core ps) "upgrade.lock")
          taken (try
                  (io/make-parents file)
                  (let [ch (java.nio.channels.FileChannel/open
                            (.toPath file)
                            ^"[Ljava.nio.file.OpenOption;"
                            (into-array java.nio.file.OpenOption
                                        [java.nio.file.StandardOpenOption/CREATE
                                         java.nio.file.StandardOpenOption/READ
                                         java.nio.file.StandardOpenOption/WRITE]))
                        l (try (try-lock ch) (catch Exception e (.close ch) (throw e)))]
                    (if l
                      {:ch ch}
                      (do (.close ch)
                          (let [who (try (str/trim (slurp file)) (catch Exception _ ""))]
                            {:refused (str "another upgrade of this clutch runs"
                                           (when (seq who) (str " (" who ")")))
                             :held-by (if (seq who) who "another process")}))))
                  (catch Exception e
                    {:refused (str "the upgrade lock could not be taken: " (or (ex-message e) (str (class e))))}))]
      (if-let [^java.nio.channels.FileChannel ch (:ch taken)]
        (locking lock-monitor
          (reset! held ch)
          (try
            (try (.truncate ch 0)
                 (.write ch (java.nio.ByteBuffer/wrap
                             (.getBytes (str (or (System/getenv "HOSTNAME") "this host") "\n") "UTF-8")))
                 (catch Exception _ nil))
            (f)
            (finally (reset! held nil)
                     (try (.close ch) (catch Exception _ nil)))))
        taken))))

(defn ^{:malli/schema [:=> [:cat :map :int] :boolean]} serving?
  "Whether the daemon answers on the socket within `timeout-ms`, as release `rev` when given. Any
   reply is an answer: a core from before `:position` refuses it as an unknown op, and still serves.
   One that takes the connection and never replies does not serve: each question ends by itself."
  [{:keys [socket release-file rev]} timeout-ms]
  (let [end (+ (System/currentTimeMillis) timeout-ms)
        answer-of (requiring-resolve 'nido.core.api/answer-of)]
    (loop []
      (let [ok (try (and (map? (answer-of socket))
                         (or (nil? rev)
                             (= rev (:rev (edn/read-string (slurp release-file))))))
                    (catch Exception _ false))]
        (cond ok true
              (< (System/currentTimeMillis) end) (do (Thread/sleep 500) (recur))
              :else false)))))

(def upgrade-timeout-ms
  "How long an upgrade gives a new release's core to bind the socket before it restores the one
   that ran."
  180000)

(defn- message [^Throwable e] (or (ex-message e) (str (class e))))

(defn- whole-message
  "What `t` and its causes say, in one line: a compiler's exception names the place alone, and its
   cause what is wrong there."
  [t]
  (->> (take-while some? (iterate ex-cause t))
       (map #(str/join " " (remove str/blank? (map str/trim (str/split-lines (message %))))))
       (reduce (fn [said m] (if (str/includes? said m) said (str said ": " m))))))

(defn ^{:export true :malli/schema [:=> [:cat [:* :any]] :any]} -main
  "`run <nido-dir>`: run the daemon, as the release its container names (NIDO_RELEASE), else as
   its working directory's real name. `rebuild`: nothing — every state is folded from the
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
    ;; A release is an image, and the core runs as the release its container names.
    "run"     (run! {:rev (or (not-empty (System/getenv "NIDO_RELEASE"))
                              (str (.getFileName (.toRealPath (.toPath (io/file (System/getProperty "user.dir")))
                                                              (make-array java.nio.file.LinkOption 0)))))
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
    "setup"   (let [ps (paths)]
                (with-store ps
                  (fn [s]
                    (operator-recorded! s (:home ps))
                    (println "its clutch's operator is recorded in" (:db ps) (pr-str (operator-of (:home ps)))))))
    "gate"    (let [ps (paths)]
                (with-store ps
                  (fn [s]
                    (alter-var-root #'launch/*recorder* (constantly (operator-recorded! s (:home ps))))
                    (prn (gate s {:probes {:session-verb ["bb" "--config" (str a "/bb.edn") "nido:session:provision" ":check" "true"]
                                           :commit-gate (commit-gate-argv a nil)}})))))))
