;; Part of the token survey's collector. Reads every EDN record collect.py
;; hands it — ledger entries and summaries, the core's entry, provision and
;; run-started events, run.edn files and each project's triggers.edn — with Clojure's reader, and prints, per record,
;; the fields the attributor needs, as JSON lines. Every attribution key is a
;; top-level field of the parsed record, never a match in its serialized text.
;; Reads only; prints to stdout.
;;
;; usage: bb ledger_export.clj <ledger-raw.jsonl>
(require '[cheshire.core :as json]
         '[clojure.edn :as edn]
         '[clojure.java.io :as io]
         '[clojure.string :as str])

(defn read-edn [s]
  (try (edn/read-string {:default (fn [_ v] v)} s)
       (catch Exception _ ::unreadable)))

(defn kw [x] (when (keyword? x) (name x)))
(defn s [x] (when (string? x) x))

(defn stamps
  "The runs that stamped entry `m`: its :run-id and :within-run, which
   `nido.review.record/stamp-run` writes for the run that appended it. A
   :review-analysis entry's :run-id is instead the run it analyses, written
   onto the analysis's own workstream, so it stamps nothing."
  [m]
  (if (= :review-analysis (:format m))
    []
    (vec (sort (set (keep s [(:run-id m) (:within-run m)]))))))

(defn entry-row [{:strs [ws seq file]} m]
  {:table        "entry"
   :ws           ws
   :seq          seq
   :file         file
   :format       (kw (:format m))
   :at           (s (:at m))
   :verdict      (kw (:verdict m))
   :recommend    (kw (:recommend m))
   :status       (kw (:status m))
   :rounds       (when (number? (:rounds m)) (:rounds m))
   :commit       (s (:commit m))
   :session      (s (:session m))
   :goal         (s (:goal m))
   :title        (s (:title m))
   :summary      (some-> (s (:summary m)) (subs 0 (min 600 (count (:summary m)))))
   :determination (or (kw (:determination m)) (s (:determination m)))
   ;; The fields standing reads (`report/review-holds?`, `standing/of-baseline`):
   ;; which baseline a review names, the checks it left unruled or read once, and
   ;; the :seq a retraction, a goal citation and a :supersedes citation name.
   :baseline-seq (when (integer? (:baseline-seq m)) (:baseline-seq m))
   :unruled      (when (= :baseline-review (:format m)) (count (:unruled m)))
   :read-once    (when (= :baseline-review (:format m)) (count (:read-once m)))
   :amendment-read-once (when (= :baseline-review (:format m)) (boolean (:amendment-read-once m)))
   :retracts-seq (let [n (get-in m [:retracts :seq])] (when (integer? n) n))
   :intent-seq   (let [n (get-in m [:intent :seq])] (when (integer? n) n))
   :supersedes-seq (let [n (get-in m [:supersedes :seq])] (when (integer? n) n))
   :run-ids      (stamps m)})

(defn summary-row [{:strs [ws]} m]
  {:table        "ws"
   :ws           ws
   :project      (s (:project m))
   :title        (s (:title m))
   :closed       (boolean (:closed? m))
   :discarded    (boolean (:discarded? m))
   :intake       (boolean (:intake? m))
   :created-at   (s (:created-at m))
   :last-at      (s (:last-at m))
   :external-refs (vec (keep (fn [r] (when (map? r) (s (:id r)))) (:external-refs m)))})

(defn event-row
  "A core event: an :entry-appended row's time and :amended-by stamp (the
   index's stamp for an amender's entry), or a :provision-recorded unit's cwd."
  [{:strs [ws]} m]
  (case (:event m)
    :entry-appended     (let [row (:row m)]
                          (when (and (map? row) (integer? (:seq row)) (s (:at row)))
                            {:table "entry_at" :ws ws :seq (:seq row) :at (:at row)
                             :amended-by (s (:amended-by row))}))
    :provision-recorded (when (and (s (:cwd m)) (s (:unit m)))
                          {:table "unit_cwd" :ws ws :unit (:unit m) :cwd (:cwd m)})
    :run-started        (let [run (:run m)]
                          (when (and (map? run) (s (:id run)))
                            {:table "run_started" :ws ws :run_id (:id run)
                             :project (or (s (:project run)) (kw (:project run)))
                             :trigger (or (s (:trigger run)) (kw (:trigger run)))}))
    nil))

(defn trigger-rows
  "A project's triggers.edn: each trigger's name and the skill it fires."
  [{:strs [project]} m]
  (vec (for [t (:triggers m)
             :when (and (map? t) (kw (:name t)))]
         {:table "trigger_def" :project project :name (kw (:name t))
          :skill (or (kw (:skill t)) (s (:skill t)))})))

(defn run-edn-row
  "A run.edn's keys, as the run wrote them."
  [{:strs [run_dir run_id]} m]
  {:table             "run_edn"
   :run_dir           run_dir
   :run_id            (or (s (:id m)) run_id)
   :claude_session_id (s (:claude-session-id m))
   :workstream_id     (s (:workstream-id m))
   :trigger           (kw (:trigger m))
   :skill             (kw (:skill m))
   :project           (kw (:project m))
   :fired_at          (s (:fired-at m))})

(defn source-of
  "Where record `row` was read from, for its failure row."
  [{:strs [ws seq file summary event run_edn run_dir triggers]}]
  (cond triggers file
        run_edn  (str run_dir "/run.edn")
        event    (str "core.db events " ws)
        summary  (str "core.db summaries " ws)
        file     (str "core.db legacy_entries " ws "/" file)
        :else    (str "core.db entries " ws "#" seq)))

(defn record-lines
  "The JSON lines record `row` prints as: its data rows, none for an event that
   is not one of those read, or one failure row naming where it was read from.
   Reading, converting and serializing all happen inside one catch, so a record
   that fails any of them costs only itself."
  [row]
  (try
    (let [m   (read-edn (get row "content"))
          ;; Every record is read here, once: one the reader cannot make a map of
          ;; is a failure naming it, never a data row.
          out (cond (not (map? m))      {:table "failure" :file (source-of row)
                                         :why "edn: unreadable record"}
                    (get row "summary") (summary-row row m)
                    (get row "event")   (event-row row m)
                    (get row "run_edn") (run-edn-row row m)
                    (get row "triggers") (trigger-rows row m)
                    :else               (entry-row row m))]
      (mapv #(json/generate-string (into {} (remove (comp nil? val)) %))
            (cond (map? out) [out] out out :else [])))
    (catch Exception e
      (let [why (str "edn: unconvertible record: " (.getName (class e)) " " (ex-message e))]
        [(json/generate-string {:table "failure" :file (source-of row)
                                :why (subs why 0 (min 200 (count why)))})]))))

(with-open [r (io/reader (first *command-line-args*))]
  (doseq [[i line] (map-indexed vector (line-seq r))
          :when (not (str/blank? line))]
    (let [row (try (json/parse-string line)
                   (catch Exception _ ::unparsed))
          out (if (map? row)
                (record-lines row)
                [(json/generate-string {:table "failure" :file "ledger-raw.jsonl" :line (inc i)
                                        :why "json: unreadable hand-off line"})])]
      (run! println out))))
