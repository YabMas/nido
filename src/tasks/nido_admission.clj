(ns tasks.nido-admission
  "Bb task entry points for the memory admission gate.

     bb nido:admission:run :kind :fukan [:class :person|:unit|:background] [:nested-in <lease-id>] [:end-grace-ms n] -- <argv…>
     bb nido:admission:status

   `wrap-command` runs `run` as `bb --classpath <nido>/src:<nido>/resources -m tasks.nido-admission
   run …` rather than as a task: a core release carries no bb.edn, and a wrapper that resolved
   none would refuse every run the core starts. Without bb.edn's :init, `run` is its own
   composition root: it binds the launcher's ports itself (`nido.boot.launcher/bind!`), so every
   Enclosure it makes is owned by its clutch's operator, an Owner the recorder confirms
   [owned-before-it-exists].

   `run` is what `nido.platform.admission/wrap-command` prefixes a launch with: it waits for a
   lease of `:kind`, runs the command holding it, covers the command's process with it, and exits
   with the command's exit code. While it waits, the file `NIDO_ADMISSION_WAIT_FILE` names (when the environment names
   one) exists; it is gone once the command is admitted, and the command does not inherit the
   variable, so a start nested in it cannot mark its caller waiting."
  (:require
   [babashka.fs :as fs]
   [clojure.pprint]
   [clojure.string :as str]
   [nido.boot.launcher :as launcher]
   [nido.design.check :as design]
   [nido.platform.admission :as admission]
   [nido.platform.launch :as launch]
   [nido.platform.task-args :as task-args]))

(def ^:private wait-file-env "NIDO_ADMISSION_WAIT_FILE")
(def ^:private lease-env "NIDO_ADMISSION_LEASE")

(defn- err! [& xs]
  (binding [*out* *err*] (apply println xs) (flush)))

(defn- hold-terminal-signals!
  "Leave SIGINT and SIGQUIT to the command. It shares the wrapper's process group, so a Ctrl-C or
   Ctrl-\\ at a terminal reaches it directly, and it decides what they mean — to an interactive
   agent, Ctrl-C interrupts a generation. The wrapper only waits it out. A no-op handler rather
   than SIG_IGN, because an ignored signal stays ignored across the command's exec."
  []
  (doseq [s ["INT" "QUIT"]]
    (sun.misc.Signal/handle (sun.misc.Signal. s) (reify sun.misc.SignalHandler (handle [_ _] nil)))))

(defn- opt-class
  "The admission class `:class` names — :person, :unit or :background — or nil where it names none
   of them."
  [opts]
  (some #{(keyword (str/replace (str (:class opts)) #"^:" ""))} admission/classes))

(defn- end-grace-ms
  "How long a command asked to stop has before it is killed: the `:end-grace-ms` its wrap-command
   was given, else `admission/wrapper-end-grace-ms` — never longer, so it lies inside the
   `admission/wrapper-stop-ms` every caller that stops the wrapper gives it before killing the
   wrapper, and the wrapper has killed what it ran before it is killed."
  [opts]
  (let [g (some-> (:end-grace-ms opts) str parse-long)]
    (if (and g (<= 0 g admission/wrapper-end-grace-ms)) g admission/wrapper-end-grace-ms)))

(defn- end-tree!
  "Stop `h` and everything under it, as the wrapper is stopped: SIGTERM to the whole tree, then,
   past `grace-ms`, a kill to whatever lives on — and return only once none does, so the
   wrapper, whose end ends the lease and any lock it holds, never ends before the command."
  [^java.lang.ProcessHandle h grace-ms]
  (when (.isAlive h)
    (let [tree     (cons h (iterator-seq (.iterator (.descendants h))))
          deadline (+ (System/currentTimeMillis) grace-ms)]
      (doseq [^java.lang.ProcessHandle x tree] (.destroy x))
      (loop []
        (when (and (some #(.isAlive ^java.lang.ProcessHandle %) tree)
                   (< (System/currentTimeMillis) deadline))
          (Thread/sleep 100)
          (recur)))
      (doseq [^java.lang.ProcessHandle x tree :when (.isAlive x)] (.destroyForcibly x))
      (deref (.onExit h)))))

(def ^:private unbounded-ms
  "The deadline the wrapper's call runs under: none it would reach — the command's own bound is
   its caller's, which ends the wrapper."
  (* 365 24 3600 1000))

(defn- run-holding!
  "Run `argv` holding `lease` — its process descends from this wrapper, the lease's container — and
   answer its exit code: a call
   through platform-launch inside the wrapper's own Enclosure, its streams this process's. A
   lease the wrapper `owns?` ends with the command; one adopted from its caller's scope is the
   scope's to end. A command that cannot be started at all answers 127, its reason as the last
   line on stderr — what a caller reading the command's output reads as why it failed.

   The hook that ends the command's tree is in place before the command starts, and the start and
   the hook take one lock: a stop that lands as the command starts still ends it, never leaving it
   running past the wrapper, unleased. A stop before the start starts nothing. The command finds
   the admission class it was launched in, `cls`, in `NIDO_ADMISSION_CLASS`, so a start it makes
   that states none waits in it."
  [lease argv owns? grace-ms cls]
  (hold-terminal-signals!)
  ;; The lock is taken before the call and let go by :on-start, which the call runs on this thread
  ;; once the command has started: a hook that fires meanwhile waits for the handle, and ends it.
  (let [guard    (java.util.concurrent.locks.ReentrantLock.)
        started  (volatile! nil)
        stopping (volatile! false)
        hook     (Thread. ^Runnable (fn []
                                      (when-let [h (do (.lock guard)
                                                       (try (vreset! stopping true) @started
                                                            (finally (.unlock guard))))]
                                        (end-tree! h grace-ms))))
        _        (.addShutdownHook (Runtime/getRuntime) hook)
        _        (.lock guard)
        r        (try
                   (if @stopping
                     {:stopped true}
                     (launch/call! (vec argv)
                                   {:timeout-ms unbounded-ms :in :inherit :out :inherit :err :inherit
                                    :env {wait-file-env nil lease-env (:id lease) admission/class-env (name cls)}
                                    :on-start (fn [^java.lang.ProcessHandle h]
                                                (vreset! started h)
                                                (.unlock guard))}))
                   (finally (when (.isHeldByCurrentThread guard) (.unlock guard))))]
    (cond
      (:stopped r)
      (do (try (.removeShutdownHook (Runtime/getRuntime) hook) (catch IllegalStateException _ nil))
          127)

      (:not-started r)
      (do (try (.removeShutdownHook (Runtime/getRuntime) hook) (catch IllegalStateException _ nil))
          (when owns? (admission/release! lease))
          (err! (str "could not start " (first argv) ": " (:message r)))
          127)

      ;; A shutdown under way (the hook already runs, so it cannot be removed) is still stopping
      ;; what the command left: the lease ends with the wrapper, once `end-tree!` has.
      :else
      (do (when (and (try (.removeShutdownHook (Runtime/getRuntime) hook)
                          (catch IllegalStateException _ false))
                     owns?)
            (admission/release! lease))
          (or (:exit r) 1)))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  run
  "Wait for a lease of `:kind`, then run the argv after `--` holding it."
  [& args]
  (let [[before after] (split-with #(not= "--" %) args)
        argv           (vec (rest after))
        [_ opts]       (task-args/split-args before)
        kind           (keyword (str/replace (str (:kind opts)) #"^:" ""))
        wait-file      (System/getenv wait-file-env)]
    (when (empty? argv)
      (err! "nido:admission:run: nothing to run — usage: :kind <kind> -- <argv…>")
      (System/exit 2))
    ;; The composition root's ports, as bb.edn's :init binds them for a verb: its clutch's
    ;; operator and the recorder that confirms that Owner durable [owned-before-it-exists].
    (launcher/bind!)
    ;; Inside an allocation — launched by a verb that entered admission, or by anything running in
    ;; one — the command is a helper of it: it runs on that allocation, never admitted again
    ;; [nested-work-runs-on-its-allocation].
    (when-let [id (admission/allocation)]
      ;; `enter!` answers `:inside` here, and places this helper's bounded calls in that
      ;; allocation — a helper handed no Enclosure tag (found inside by its cgroup or ancestry)
      ;; would otherwise run its calls in the operator Enclosure its root bound, outside the
      ;; allocation and its cap.
      (admission/enter! kind {:owner {:kind :verb :id "nido:admission:run"}})
      (System/exit (run-holding! {:id id} argv false (end-grace-ms opts) (or (opt-class opts) (admission/own-class)))))
    (when wait-file (fs/create-dirs (fs/parent wait-file)) (spit wait-file (str (System/currentTimeMillis))))
    (let [lease (try
                  ;; This wrapper's start is an allocation, under a memory cap: placed in a Job's
                  ;; allocation cgroup of its own, that cgroup (the Job's capped Enclosure), held
                  ;; while it has a process; else an allocation made of this wrapper, capped (or
                  ;; watched to its cap), held while it lives — so the helpers that find themselves
                  ;; inside it and skip admission run under its cap [nested-work-runs-on-its-allocation].
                  (admission/admit! kind (cond-> {:container (try (binding [*err* (java.io.PrintWriter. (java.io.Writer/nullWriter))]
                                                                   ;; the launcher's one line naming its driver is
                                                                   ;; not the wrapped command's stderr
                                                                   (admission/wrapper-container!
                                                                    {:kind :verb :id "nido:admission:run"}))
                                                                 (catch clojure.lang.ExceptionInfo e
                                                                   (err! (str "nido admission: could not make "
                                                                              (name kind) " an allocation — "
                                                                              (ex-message e)))
                                                                   (System/exit 75)))
                                                  :on-wait #(err! (str "nido admission: waiting to start "
                                                                       (name kind) " — " %))}
                                           (opt-class opts)  (assoc :class (opt-class opts))
                                           (:nested-in opts) (assoc :nested-in (str (:nested-in opts)))))
                  (finally (when wait-file (fs/delete-if-exists wait-file))))]
      (System/exit (run-holding! lease argv true (end-grace-ms opts) (or (opt-class opts) (admission/own-class)))))))

(def ^:private root
  "This checkout, or the release this code runs from: where the bb.edn naming its tasks is."
  (str (fs/parent (fs/parent (fs/parent (fs/canonicalize *file*))))))

(defn- beneath-argv
  "The argv that runs nido verb `task` with `args` again as a process beneath this one, where this
   process is the allocation `id`'s own; nil where it runs beneath one already — `inherited`, the
   lease its environment names, is `id` — or inside none."
  [task args id inherited]
  (when (and id (not= id inherited))
    (into ["bb" "--config" (str root "/bb.edn") task] (map str) args)))

(defn ^{:malli/schema [:=> [:cat :string [:maybe [:sequential :any]] fn?] :any]}
  replacing
  "Run `f`, the body of the admitted nido verb `task` called with `args`, which replaces its process
   with another program (`launch/exec!`). Where no kernel enforces an allocation's cap, a watchdog
   thread of the process that became the allocation holds it, and a replaced process has no such
   thread. So a process that became an allocation as it started is never replaced: it stays, its
   watchdog with it, and runs the verb again beneath itself, where `f` replaces that process — a
   helper the watchdog holds to the cap [nested-work-runs-on-its-allocation] — and exits with its
   exit code."
  [task args f]
  (let [id (admission/allocation)]
    (if-let [argv (beneath-argv task args id (System/getenv lease-env))]
      (System/exit (run-holding! {:id id} argv false admission/wrapper-end-grace-ms (admission/own-class)))
      (f))))

(defn- gib [b] (when b (format "%.1f GiB" (/ (double b) 1073741824))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  status
  "Print the gate now: its readings, the live leases and the waiters in admission order."
  [& _args]
  (let [{:keys [measured? unmeasured pressure available-bytes leases waiters unparsed]} (admission/status)]
    (when (seq unparsed)
      (println (str "UNPARSED descriptions (no start is read from them): " (str/join ", " unparsed))))
    (println (str "gate: " (if measured? "measured" (str "UNMEASURED — could not read "
                                                         (str/join ", " (map name (sort unmeasured)))))
                  " · available " (or (gib available-bytes) "?")
                  " · pressure " (if pressure (format "%.2f" pressure) "?")))
    (println (str "leases: " (count leases)))
    (doseq [{:keys [id kind cost-bytes holder container nested-in]} leases]
      (println (str "  " id "  " (name kind) "  "
                    (gib cost-bytes)
                    "  pid " holder
                    (when container (str "  in " (pr-str container)))
                    (when nested-in (str "  in " nested-in)))))
    (println (str "waiters: " (count waiters)))
    (doseq [{:keys [kind class holder nested-in]} waiters]
      (println (str "  " (name kind) "  " (some-> class name) "  pid " holder
                    (when nested-in (str "  nested in " nested-in)))))))

(declare demo)

(defn -main
  "`run` or `status`, for a `bb -m tasks.nido-admission` that has no bb.edn to find the tasks in."
  [& [verb & args]]
  (case verb
    "run"    (apply run args)
    "status" (apply status args)
    "demo"   (apply demo args)
    (do (err! "usage: bb -m tasks.nido-admission run|status …") (System/exit 2))))

;; ---------------------------------------------------------------------------
;; The on-host demonstration
;; ---------------------------------------------------------------------------

(defn- slurp-proc
  "A /proc file read as bytes: it reports size 0, and slurp's stream throws on it under babashka."
  [path]
  (String. ^bytes (fs/read-all-bytes path) "UTF-8"))

(defn- meminfo-kib [label]
  (some->> (slurp-proc "/proc/meminfo") (re-find (re-pattern (str "(?m)^" label ":\\s+(\\d+) kB"))) second parse-long))

(defn- oom-kills []
  (some->> (slurp-proc "/proc/vmstat") (re-find #"(?m)^oom_kill (\d+)") second parse-long))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  demo
  "Run two heavy fukan checks over this checkout's canvas at once, each as the :fukan-check Job
   every fukan verb runs as (`nido.design.check/*runner*`, bound by bb.edn's :init) — so the core's
   dispatcher admits each on the machine's memory, in a capped :job Enclosure — and record when
   each started and ended, the host's OOM kills and its swap. Writes the record to `:out` (EDN)
   and prints it."
  [& args]
  (let [[_ {:keys [out]}] (task-args/split-args args)
        dir        (System/getProperty "user.dir")
        cost       (-> ((deref #'admission/*read-cost-table*)) :fukan :peak-bytes)
        avail      (* 1024 (meminfo-kib "MemAvailable"))
        fukan      ["clojure" "-M:fukan" "-m" "fukan.cli" "check" "--src" "src" "--spec-dirs" "canvas"]
        run        (or design/*runner*
                       (throw (ex-info "no job port is bound in this process: a fukan check runs only as a Job" {})))
        job        (fn [n]
                     (let [argv ["sh" "-c" (str "echo START $(date +%s%3N); "
                                                (str/join " " fukan) " >/dev/null 2>&1; "
                                                "echo END $(date +%s%3N)")]
                           t0   (System/currentTimeMillis)]
                       (future
                         (let [r     (run argv {:dir dir :timeout-ms (* 60 60 1000) :caps design/fukan-caps})
                               lines (str/split-lines (str (:out r)))
                               ts    (into {} (keep #(when-let [[_ k v] (re-find #"^(START|END) (\d+)" %)]
                                                       [(keyword (str/lower-case k)) (parse-long v)]))
                                           lines)]
                           (assoc ts :job n :launched t0
                                  :exit (cond (:timed-out r) :timed-out (:not-started r) :not-started :else (:exit r))
                                  :log (vec (remove #(re-find #"^(START|END) " %)
                                                    (concat lines (str/split-lines (str (or (:message r) (:err r))))))))))))
        swap0      (* 1024 (- (meminfo-kib "SwapTotal") (meminfo-kib "SwapFree")))
        oom0       (oom-kills)
        swap-peak  (atom swap0)
        sampler    (future (loop [] (reset! swap-peak (max @swap-peak (* 1024 (- (meminfo-kib "SwapTotal") (meminfo-kib "SwapFree")))))
                             (Thread/sleep 1000) (recur)))
        a          (job 1)
        _          (Thread/sleep 1500)
        b          (job 2)
        ra @a rb @b
        _          (future-cancel sampler)
        record     {:at                (str (java.time.Instant/now))
                    :host              (str/trim (slurp "/etc/hostname"))
                    :kind              :fukan
                    :cost-bytes        cost
                    :mem-available     avail
                    :combined-cost     (* 2 cost)
                    :jobs              [ra rb]
                    :serialized?       (boolean (and (:end ra) (:start rb) (>= (:start rb) (:end ra))))
                    :oom-kills         (- (oom-kills) oom0)
                    :swap-used-before  swap0
                    :swap-used-peak    @swap-peak
                    :swap-growth-bytes (- @swap-peak swap0)}]
    (when out (spit out (with-out-str (clojure.pprint/pprint record))))
    (clojure.pprint/pprint record)
    record))
