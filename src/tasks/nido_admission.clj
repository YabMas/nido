(ns tasks.nido-admission
  "Bb task entry points for the memory admission gate.

     bb nido:admission:run :kind :fukan [:nested-in <lease-id>] [:priority n] -- <argv…>
     bb nido:admission:status

   `wrap-command` runs `run` as `bb --classpath <nido>/src:<nido>/resources -m tasks.nido-admission
   run …` rather than as a task: a core release carries no bb.edn, and a wrapper that resolved
   none would refuse every run the core starts.

   `run` is what `nido.platform.admission/wrap-command` prefixes a launch with: it waits for a
   lease of `:kind`, runs the command holding it, covers the command's process with it, and exits
   with the command's exit code — or 3, without running anything, when the kind has no measured
   cost. While it waits, the file `NIDO_ADMISSION_WAIT_FILE` names (when the environment names
   one) exists; it is gone once the command is admitted, and the command does not inherit the
   variable, so a start nested in it cannot mark its caller waiting."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [nido.platform.admission :as admission]
   [nido.platform.task-args :as task-args]))

(def ^:private wait-file-env "NIDO_ADMISSION_WAIT_FILE")
(def ^:private lease-env "NIDO_ADMISSION_LEASE")

(defn- err! [& xs]
  (binding [*out* *err*] (apply println xs) (flush)))

(defn- run-holding!
  "Run `argv` holding `lease`, with its process covered by it, and answer its exit code."
  [lease argv]
  (let [pb    (doto (ProcessBuilder. ^java.util.List (vec argv)) (.inheritIO))
        env   (.environment pb)
        _     (.remove env wait-file-env)
        _     (.put env lease-env (:id lease))
        p     (.start pb)
        ;; Killed while the command runs, the wrapper takes the command with it rather than leave
        ;; it running unleased.
        hook  (Thread. ^Runnable (fn [] (when (.isAlive p)
                                          (doseq [^java.lang.ProcessHandle d (iterator-seq (.iterator (.descendants (.toHandle p))))]
                                            (.destroy d))
                                          (.destroy p))))]
    (.addShutdownHook (Runtime/getRuntime) hook)
    (let [lease (admission/cover! lease #{(.pid p)})
          code  (.waitFor p)]
      (admission/release! lease)
      code)))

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
    (when wait-file (fs/create-dirs (fs/parent wait-file)) (spit wait-file (str (System/currentTimeMillis))))
    (let [lease (try
                  (admission/admit! kind (cond-> {:on-wait #(err! (str "nido admission: waiting to start "
                                                                       (name kind) " — " %))}
                                           (:priority opts)  (assoc :priority (long (:priority opts)))
                                           (:nested-in opts) (assoc :nested-in (str (:nested-in opts)))))
                  (finally (when wait-file (fs/delete-if-exists wait-file))))]
      (if (:refused lease)
        (do (err! (str "nido admission: refused " (name kind) " — no measured cost for it in the "
                       "cost table; measure it with bb nido:bench:costs"))
            (System/exit 3))
        (System/exit (run-holding! lease argv))))))

(defn- gib [b] (when b (format "%.1f GiB" (/ (double b) 1073741824))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  status
  "Print the gate now: its readings, the live leases and the waiters in admission order."
  [& _args]
  (let [{:keys [measured? unmeasured pressure available-bytes leases waiters]} (admission/status)]
    (println (str "gate: " (if measured? "measured" (str "UNMEASURED — could not read "
                                                         (str/join ", " (map name (sort unmeasured)))))
                  " · available " (or (gib available-bytes) "?")
                  " · pressure " (if pressure (format "%.2f" pressure) "?")))
    (println (str "leases: " (count leases)))
    (doseq [{:keys [id kind cost-bytes holder covers nested-in]} leases]
      (println (str "  " id "  " (name kind) "  " (gib cost-bytes) "  pid " holder
                    (when (seq covers) (str "  covers " (str/join "," (sort covers))))
                    (when nested-in (str "  in " nested-in)))))
    (println (str "waiters: " (count waiters)))
    (doseq [{:keys [kind priority holder nested-in]} waiters]
      (println (str "  " (name kind) "  priority " priority "  pid " holder
                    (when nested-in (str "  nested in " nested-in)))))))

(defn -main
  "`run` or `status`, for a `bb -m tasks.nido-admission` that has no bb.edn to find the tasks in."
  [& [verb & args]]
  (case verb
    "run"    (apply run args)
    "status" (apply status args)
    (do (err! "usage: bb -m tasks.nido-admission run|status …") (System/exit 2))))
