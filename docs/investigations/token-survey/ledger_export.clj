;; Part of the token survey's collector. Reads the ledger rows collect.py
;; extracted from the core store (JSON lines of raw EDN content) with Clojure's
;; reader and prints, per row, the fields the attributor needs, as JSON lines.
;; Reads only; prints to stdout.
;;
;; usage: bb ledger_export.clj <ledger-raw.jsonl>
(require '[cheshire.core :as json]
         '[clojure.edn :as edn]
         '[clojure.java.io :as io]
         '[clojure.string :as str])

(def run-id-re
  #"(?:baseline-loop|design-loop|design-outside-gate|review|review-analysis|recover|review-queue)-[0-9a-f]{8}(?:-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{4}-[0-9a-f]{12})?|\d{4}-\d{2}-\d{2}-[a-z-]+-[0-9a-f]{8}")

(defn read-edn [s]
  (try (edn/read-string {:default (fn [_ v] v)} s)
       (catch Exception _ ::unreadable)))

(defn kw [x] (when (keyword? x) (name x)))
(defn s [x] (when (string? x) x))

(defn entry-row [{:strs [ws seq file content]}]
  (let [m (read-edn content)
        m (if (map? m) m {})]
    {:table        "entry"
     :ws           ws
     :seq          seq
     :file         file
     :unreadable   (when-not (map? (read-edn content)) true)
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
     :run-ids      (vec (sort (set (re-seq run-id-re content))))}))

(defn summary-row [{:strs [ws content]}]
  (let [m (read-edn content)
        m (if (map? m) m {})]
    {:table        "ws"
     :ws           ws
     :project      (s (:project m))
     :title        (s (:title m))
     :closed       (boolean (:closed? m))
     :discarded    (boolean (:discarded? m))
     :intake       (boolean (:intake? m))
     :created-at   (s (:created-at m))
     :last-at      (s (:last-at m))
     :external-refs (vec (keep (fn [r] (when (map? r) (s (:id r)))) (:external-refs m)))}))

(with-open [r (io/reader (first *command-line-args*))]
  (doseq [line (line-seq r)
          :when (not (str/blank? line))]
    (let [row (json/parse-string line)
          out (if (get row "summary") (summary-row row) (entry-row row))]
      (println (json/generate-string (into {} (remove (comp nil? val)) out))))))
