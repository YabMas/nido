(ns tasks.nido-runs
  "Bb task entry points for inspecting Run records and review loops.

   A Run is read from its run.edn; a review loop from its loop stream in the core, which is the
   only place what a loop did is kept.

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
   [nido.coordinator.record.runs :as runs]
   [nido.coordinator.record.state :as cstate]
   [nido.platform.task-args :as task-args]
   [nido.review.frontend :as frontend]))

(defn- all-runs []
  (let [d (cstate/runs-dir)]
    (when (fs/exists? d)
      (->> (fs/list-dir d)
           (filter fs/directory?)
           (map (comp str fs/file-name))
           sort
           (keep runs/read-run)))))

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
          (name status) (:project lp) (name (:kind lp)) (:run-id lp)
          (if rounds (str " · " rounds " round" (when (not= 1 rounds) "s")) "")))

(defn- show-loop
  "Print loop `k`: its summary, then its report — as JSON alone when `json?`, for a reader that
   pipes it (`records/report-command`)."
  [k sm json?]
  (let [r (frontend/stream-report k)]
    (if json?
      (println (json/generate-string (frontend/sealed r) {:pretty true}))
      (do (pp/pprint sm)
          (println "\n--- report ---")
          (println (json/generate-string (frontend/sealed r) {:pretty true}))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  list-runs
  "bb nido:runs:list [:state <kw>] [:trigger <kw>] [:project <kw>]"
  [& args]
  (let [[_ {:keys [state trigger project]}] (task-args/split-args args)
        filter-fn (every-pred
                    (if state   #(= (keyword (str state))   (:state %))   (constantly true))
                    (if trigger #(= (keyword (str trigger)) (:trigger %)) (constantly true))
                    (if project #(= (keyword (str project)) (:project %)) (constantly true)))
        rs        (filter filter-fn (or (all-runs) []))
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
  "bb nido:runs:show <run-id> [:json true] — a review loop is read from its stream in the core,
   any other run from its run.edn."
  [& args]
  (let [[positionals opts] (task-args/split-args args)
        run-id          (some-> (first positionals) str)
        lp              (when run-id (try (records/loop-of-run run-id) (catch Exception _ nil)))]
    (if-let [[k sm] lp]
      (show-loop k sm (= "true" (str (:json opts))))
     (if-let [r (and run-id (runs/read-run run-id))]
      (do
        (pp/pprint r)
        (let [log (cstate/run-agent-log run-id)]
          (when (fs/exists? log)
            (println "\n--- last 50 lines of agent.log ---")
            (->> (slurp log) str/split-lines (take-last 50)
                 (run! println)))))
      (do (println "No run" run-id) (System/exit 4))))))

(defn ^{:malli/schema [:=> [:cat [:* :any]] :any]}
  import-loops
  "bb nido:runs:import-loops — import every review loop under ~/.nido/runs from before loops had
   streams into the core (`loop-import/import-all!`). Idempotent: a loop already imported is not
   read again. The intake host runs the same pass every hour."
  [& _args]
  (let [{:keys [imported skipped]} (loop-import/import-all! (cstate/runs-dir))]
    (println (str "imported " (count imported) " loop" (when (not= 1 (count imported)) "s")))
    (doseq [[id why] skipped] (println (str "  left " id " — " why)))))
