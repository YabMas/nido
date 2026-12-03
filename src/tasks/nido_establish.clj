;; src/tasks/nido_establish.clj
(ns tasks.nido-establish
  "bb-task entrypoints: an Establish workstream's verbs — the person's (start, confirm, reject) and
   its session's (propose). Who may run each is lane-establish's and the commit gate's to refuse."
  (:require
   [clojure.string :as str]
   [nido.coordinator.lane.establish :as establish-lane]
   [nido.coordinator.work :as work]
   [nido.platform.task-args :as task-args]
   [nido.review.stages :as stages]
   [nido.session.lifecycle :as lifecycle]))

(defn- target
  "[project ws-id] of the Establish workstream the options name — `:project`/`:ws-id` when both are
   given, else the workstream the working directory resolves to — or nil."
  [{:keys [project ws-id]}]
  (if (and project ws-id)
    [(keyword (name project)) (str ws-id)]
    (let [here (System/getProperty "user.dir")]
      (stages/project+ws-from-cwd (or (lifecycle/worktree-from-cwd here) here)))))

(defn- must-target [opts]
  (or (target opts)
      (do (println "No workstream resolves here — pass :project <p> :ws-id <ws-id>")
          (System/exit 1))))

(defn- int-arg [v] (if (string? v) (parse-long (str/replace v #"^:" "")) v))

(defn- answered
  "Print what an act answered; a refusal is printed and exits 1."
  [{:keys [ok refused]}]
  (if refused
    (do (println (str "Refused — " refused)) (System/exit 1))
    (prn ok)))

(defn start-cmd
  "The person starting an Establish workstream: `:project <p> :candidate \"…\"`."
  [& args]
  (let [[_ {:keys [project candidate]}] (task-args/split-args args #{:candidate})]
    (when-not (and project candidate)
      (println "Pass :project <p> :candidate \"the pattern to stress-test\"")
      (System/exit 1))
    (answered (work/start-establish! (name project) {:candidate (str candidate)}))))

(defn propose-cmd
  "The Establish session proposing its outcome: `:file <proposal.edn>` or `:proposal '<edn>'`."
  [& args]
  (let [[_ opts] (task-args/split-args args #{:proposal})
        [p id]   (must-target opts)
        text     (cond (:file opts)     (slurp (str (:file opts)))
                       (:proposal opts) (str (:proposal opts)))]
    (when-not text
      (println "Pass :file <proposal.edn> or :proposal '<edn>'")
      (System/exit 1))
    (answered
     (try
       (let [r (establish-lane/propose! p id text)]
         (if (:refused r) {:refused (:why r)} {:ok r}))
       (catch clojure.lang.ExceptionInfo e {:refused (ex-message e)})))))

(defn confirm-cmd
  "The person confirming proposal `:proposal <seq>`."
  [& args]
  (let [[_ opts] (task-args/split-args args)
        [p id]   (must-target opts)]
    (answered (work/establish-act! p id :confirm (str (int-arg (:proposal opts)))))))

(defn reject-cmd
  "The person rejecting proposal `:proposal <seq>` with `:reason \"…\"`."
  [& args]
  (let [[_ opts] (task-args/split-args args #{:reason})
        [p id]   (must-target opts)]
    (answered (work/establish-act! p id :reject (str (int-arg (:proposal opts)) " " (:reason opts))))))
