(ns nido.coordinator.record.loop-import
  "The one-time import of the review loops that ran before loops had streams.

   Every run directory under ~/.nido/runs that holds a loop's report.json becomes an ended loop
   stream in the core, in one commit (`records/import-loop!`): its kind, its status, its round
   count and its end time, and the report itself as the stream's one record (:report-final), so
   trend, replay and every other reader of a loop's history show it beside the loops run since.
   This is the only reader of a report.json there is, and importing again adds nothing — a run
   whose stream the core already holds is never read.

   The stream's project is read from the worktree path the report recorded (`project-of-path`).
   Its workstream is named only where the ledger recovers it: an entry citing the run, by run id
   or by its report path (`cited-runs`). Where none does the stream is imported with no
   workstream — the one stream that may have none, since a live loop with no workstream is
   refused. A report whose worktree belongs to no registered project is not imported: a stream
   is keyed by its project.

   A report still saying `running` is imported as :abandoned — its process is gone — unless an
   activity lock still names its run, which is a loop from before the switch still going; that
   one is left for the next pass."
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.string :as str]
   [nido.coordinator.record.activity :as activity]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]
   [nido.core.client :as client]
   [nido.platform.config :as config]
   [nido.session.lifecycle :as lifecycle]))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :keyword]]}
  loop-kind
  "The loop a run id names, as a loop stream's :kind, or nil for a run that is no review loop."
  [run-id]
  (condp #(str/starts-with? %2 %1) run-id
    "design-loop-"   :design-round
    "baseline-loop-" :baseline-round
    "review-"        :diff-review
    nil))

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] [:maybe :keyword]]}
  project-of-path
  "The registered project whose checkout or worktrees directory holds `path`, or nil. The longest
   match wins, so a project nested inside another resolves to the inner one."
  [path]
  (when-not (str/blank? (str path))
    (->> (config/read-projects)
         (mapcat (fn [[p {:keys [directory]}]]
                   (when directory
                     (for [root (distinct
                                 [(str directory)
                                  ;; The default, and what the project's session.edn says when it
                                  ;; says otherwise: a loop ran in either.
                                  (str (fs/path (str (fs/parent (str directory))) (str (name p) "-worktrees")))
                                  (try (lifecycle/worktrees-dir p (str directory))
                                       (catch Exception _ nil))])
                           :when root]
                       [p root]))))
         (filter (fn [[_ root]] (or (= (str path) root) (str/starts-with? (str path) (str root "/")))))
         (sort-by (fn [[_ root]] (- (count root))))
         ffirst
         (#(some-> % name keyword)))))

(def ^:private citing-kinds
  "The ledger kinds a loop writes about itself, naming its run."
  [:review :review-settled :design-decision :baseline-review])

(defn ^{:malli/schema [:=> [:cat :keyword] [:map-of :string :string]]}
  cited-runs
  "Every run the ledgers of `project` cite, by run id or by report path, to the workstream whose
   ledger cites it: {run-id ws-id}. A run two workstreams cite is left out — which one it ran on
   cannot be recovered. Throws when the core is unreachable."
  [project]
  (let [pairs (for [id   (ws/list-ids project)
                    kind citing-kinds
                    e    (ws/entries-of project id kind)
                    :let [run (records/entry-loop-id e)]
                    :when run]
                [run id])]
    (->> (group-by first pairs)
         (keep (fn [[run ps]]
                 (let [ids (distinct (map second ps))]
                   (when (= 1 (count ids)) [run (first ids)]))))
         (into {}))))

(defn- locked-runs
  "The run id of every activity lock held now — a loop from before the switch, still going."
  []
  (let [projects (fs/path (cstate/nido-root) "projects")]
    (into #{}
          (keep (fn [lock]
                  (let [ws-dir  (fs/parent lock)
                        project (keyword (str (fs/file-name (fs/parent (fs/parent ws-dir)))))
                        ws-id   (str (fs/file-name ws-dir))]
                    (when (activity/lock-held? project ws-id)
                      (:run-id (activity/read-live-lock project ws-id))))))
          (when (fs/directory? projects)
            (fs/glob projects "*/workstreams/*/activity.lock")))))

(defn- read-report [path]
  (try (json/parse-string (slurp (str path)) true) (catch Exception _ nil)))

(defn- status-of [report]
  (let [s (some-> (:status report) name)]
    (if (or (nil? s) (= "running" s)) :abandoned (keyword s))))

(defn ^{:malli/schema [:=> [:cat :Path] [:map [:imported [:vector :string]]
                                         [:skipped [:vector [:tuple :string :string]]]]]}
  import-all!
  "Import every loop under `runs-dir` the core holds no stream of, answering the run ids imported
   and, for each one left, why. Idempotent; reads no report of a run already imported. Throws
   when the core is unreachable."
  [runs-dir]
  (let [held    (into #{} (map #(get-in % [:loop :run-id])) (vals (records/all-loops)))
        dirs    (when (fs/directory? runs-dir)
                  (->> (fs/list-dir runs-dir)
                       (filter #(let [id (str (fs/file-name %))]
                                  (and (loop-kind id) (not (held id))
                                       (fs/exists? (fs/path % "report.json")))))
                       (sort-by #(str (fs/file-name %)))))
        locked  (delay (locked-runs))
        cited   (memoize (fn [p] (try (cited-runs p) (catch Exception _ {}))))]
    (reduce
     (fn [acc dir]
       (let [run-id (str (fs/file-name dir))
             path   (fs/path dir "report.json")
             r      (read-report path)
             cwd    (or (get-in r [:target :code-cwd]) (get-in r [:target :cwd]))
             p      (project-of-path cwd)]
         (cond
           (nil? r)
           (update acc :skipped conj [run-id "its report.json does not parse"])

           (nil? p)
           (update acc :skipped conj [run-id (str "its worktree " (pr-str cwd) " belongs to no registered project")])

           (and (= "running" (some-> (:status r) name)) (contains? @locked run-id))
           (update acc :skipped conj [run-id "an activity lock still names it: a loop from before the switch is running"])

           :else
           (let [ws-id (get (cited p) run-id)
                 at    (or (:ended-at r)
                           (str (java.time.Instant/ofEpochMilli (.toMillis (fs/last-modified-time path)))))
                 o     (records/import-loop! p run-id
                                             (cond-> {:kind (loop-kind run-id)}
                                               ws-id           (assoc :ws (client/ws-key p ws-id))
                                               (:target r)     (assoc :target (:target r))
                                               (:started-at r) (assoc :started-at (str (:started-at r))))
                                             [{:kind :report-final :report r}]
                                             (status-of r) (str at) (count (:rounds r)))]
             (if (= :imported o)
               (update acc :imported conj run-id)
               (update acc :skipped conj [run-id "the core already holds its stream"]))))))
     {:imported [] :skipped []}
     dirs)))
