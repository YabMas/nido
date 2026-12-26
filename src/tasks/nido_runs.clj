(ns tasks.nido-runs
  "Bb task entry points for inspecting runs and review loops, both read from the core: a run
   as the core summarises it, a review loop from its loop stream, which is the only place what a
   loop did is kept.

   Usage:
     bb nido:runs:list [:state <kw>] [:trigger <kw>] [:project <kw>]
     bb nido:runs:show <run-id> [:json true]
     bb nido:runs:import-loops"
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.pprint :as pp]
   [clojure.string :as str]
   [nido.coordinator.record.loop-import :as loop-import]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.view.runs :as runs-view]
   [nido.platform.task-args :as task-args]))

(defn- all-loops
  "Every review loop the core holds, oldest start first, each its summary — none when the core
   cannot be reached, which is said on stderr."
  []
  (try (sort-by #(str (get-in % [:loop :started-at])) (vals (records/all-loops)))
       (catch Exception e
         (binding [*out* *err*] (println "runs: the core did not answer for the review loops —" (ex-message e)))
         [])))

(defn- loop-line [{lp :loop :keys [status rounds]}]
  (format "[%-15s] %s · %s · %s%s"
          (name status) (:project lp) (name (:kind lp)) (:id lp)
          (if rounds (str " · " rounds " round" (when (not= 1 rounds) "s")) "")))

(defn- show-loop
  "Print loop `k`: its summary, then the report it was sealed with — as JSON alone when `json?`,
   for a reader that pipes it (`records/report-command`) — or, for a loop that sealed none, its
   records."
  [k sm json?]
  (let [r (or (:report (records/newest-record k :report-final))
              (records/loop-records k))]
    (if json?
      (println (json/generate-string r {:pretty true}))
      (do (pp/pprint sm)
          (println "\n--- report ---")
          (println (json/generate-string r {:pretty true}))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  list-runs
  "bb nido:runs:list [:state <kw>] [:trigger <kw>] [:project <kw>]"
  [& args]
  (let [[_ {:keys [state trigger project]}] (task-args/split-args args)
        filter-fn (every-pred
                    (if state   #(= (keyword (str state))   (:state %))   (constantly true))
                    (if trigger #(= (keyword (str trigger)) (:trigger %)) (constantly true))
                    (if project #(= (keyword (str project)) (:project %)) (constantly true)))
        rs        (filter filter-fn (runs-view/read-all-runs))
        ls        (when-not trigger
                    (filter (every-pred
                             (if state   #(= (keyword (str state)) (:status %)) (constantly true))
                             (if project #(= (str project) (get-in % [:loop :project])) (constantly true)))
                            (all-loops)))]
    (if (and (empty? rs) (empty? ls))
      (println "No runs.")
      (do
        (doseq [r rs]
          (println (format "[%-15s] %s · %s · %s"
                           (name (:state r))
                           (name (:project r))
                           (name (:trigger r))
                           (:id r))))
        (doseq [l ls] (println (loop-line l)))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  show
  "bb nido:runs:show <run-id> [:json true] — a review loop is read from its stream in the core, a
   loop nested in one from its records on the enclosing loop's stream, any other run from the
   core's summary of it, followed by its agent log's tail."
  [& args]
  (let [[positionals opts] (task-args/split-args args)
        run-id          (some-> (first positionals) str)
        lp              (when run-id (try (records/loop-of-run run-id) (catch Exception _ nil)))]
    (if-let [[k sm] lp]
      (show-loop k sm (= "true" (str (:json opts))))
      (if-let [r (and run-id (some #(when (= run-id (:id %)) %) (runs-view/read-all-runs)))]
        (do
          (pp/pprint r)
          ;; an old run's log may be history a cutover left on the host (`launch/history-file`)
          (let [log (str ((requiring-resolve 'nido.platform.launch/history-file) (cstate/run-agent-log run-id)))]
            (when (fs/exists? log)
              (println "\n--- last 50 lines of agent.log ---")
              (->> (slurp log) str/split-lines (take-last 50)
                   (run! println)))))
        (if-let [[k recs] (when run-id (try (records/within-run run-id) (catch Exception _ nil)))]
          (let [out (json/generate-string recs {:pretty true})]
            (if (= "true" (str (:json opts)))
              (println out)
              (do (pp/pprint {:run-id run-id :within-run k})
                  (println "\n--- records ---")
                  (println out))))
          (do (println "No run" run-id) (System/exit 4)))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  import-loops
  "bb nido:runs:import-loops — import every review loop under ~/.nido/runs from before loops had
   streams into the core (`loop-import/import-all!`). Idempotent: a loop already imported is not
   read again. The intake host runs the same pass every hour."
  [& _args]
  (let [{:keys [imported skipped]} (loop-import/import-all! (cstate/runs-dir))]
    (println (str "imported " (count imported) " loop" (when (not= 1 (count imported)) "s")))
    (doseq [[id why] skipped] (println (str "  left " id " — " why)))))
