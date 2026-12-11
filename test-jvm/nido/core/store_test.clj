(ns nido.core.store-test
  "The core's store over its Murmur log: what a commit leaves is what a replay of the log folds to,
   what control keeps outlives a reopening, and history a migration has not carried is refused."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [nido.core.domain :as d]
            [nido.core.domain-test :as dt]
            [nido.core.store :as store]
            [nido.libraries.murmur.log :as mlog]
            [next.jdbc :as jdbc])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- temp-home [] (str (.getCanonicalFile (io/file (str (Files/createTempDirectory "nido-store-" (make-array FileAttribute 0)))))))

(defn- db-of [home] (str home "/core/core.db"))

(defn- commit!
  "Decide `command` against the stored state of `ws` and commit it under `key`, as the writer
   does. Answers [state-step-folded position refusal]."
  [s ws key command]
  (let [before (store/state s ws)
        [state events refused] (d/step before (assoc (dt/resolve-command before command) :now 1000 :stream ws))
        [pos] (store/commit! s [{:key key :ws ws :events (or events []) :state state
                                 :outcome (if refused {:refused refused} {:events (vec events)})}])]
    [state pos refused]))

(defmacro with-store [[s home] & body]
  `(let [~home (temp-home)
         ~s (store/open (db-of ~home))]
     (try ~@body (finally (store/close ~s)))))

(defn- txs [home]
  (let [lg (mlog/open (str home "/core/murmur.db") (#'store/vocabulary) {:read-only true})]
    (try (vec (mlog/read-from lg 0)) (finally (mlog/close! lg)))))

(defn- comparable
  "Stream state `st` with its inbox items and the items a Job heard counted without their ids,
   which the row they were heard from renames, and without the inbox counter."
  [st]
  (let [items (fn [m] (frequencies (map #(dissoc % :id) (vals m))))]
    (-> st
        (update :inbox items)
        (dissoc :inbox-seq)
        (update :jobs (fn [js] (update-vals js #(cond-> % (:hears %) (update :hears items))))))))

;; ── the property ─────────────────────────────────────────────────────────────

(def every-commit-is-what-step-folds-and-a-replay-reads
  (prop/for-all [commands (gen/vector dt/gen-command 0 40)]
    (let [home (temp-home)
          s (store/open (db-of home))]
      (try
        (let [each (for [[i c] (map-indexed vector commands)]
                     (let [[st _ refused] (commit! s "w" (str "k" i) c)]
                       (or refused
                           ;; the state the log folds to is the one `step` folded, but for the
                           ;; names the rows give the items, and keeps what control keeps
                           (and (= (comparable st) (comparable (store/state s "w")))
                                (= (#'store/control-of st) (#'store/control-of (store/state s "w")))))))
              ok (every? identity (doall each))
              r (store/open-reader (db-of home))]
          (try (and ok (= (store/state s "w") (store/state r "w")))
               (finally (store/close r))))
        (finally (store/close s))))))

(deftest every-commit-is-what-step-folds-and-a-replay-reads-test
  (let [r (tc/quick-check 60 every-commit-is-what-step-folds-and-a-replay-reads)]
    (is (:pass? r) (pr-str (select-keys r [:shrunk :result-data])))))

;; ── what one commit writes ───────────────────────────────────────────────────

(deftest a-command-is-one-transaction-naming-its-key
  (with-store [s home]
    (let [[_ pos] (commit! s "p/w" "k1" {:command :open-unit :unit "u" :project "p" :goal "g"})
          [t] (txs home)]
      (is (int? pos))
      (is (= #{:unit :tx-meta} (set (map :rel (:changes t)))))
      (is (= {:cmd "k1" :ws "p/w"} (select-keys (:row (first (filter #(= :tx-meta (:rel %)) (:changes t)))) [:cmd :ws])))
      (testing "a resent key is answered with what its facts fold to, where its stream stands"
        (is (= {:events [{:event :unit-opened :unit "u" :project "p" :goal "g"}]} (store/command-outcome s "k1")))
        (is (= pos (store/command-position s "k1")))))))

(deftest a-refusal-is-kept-by-control-and-writes-no-transaction
  (with-store [s home]
    (commit! s "p/w" "k1" {:command :open-unit :unit "u" :project "p" :goal "g"})
    (let [[_ pos refused] (commit! s "p/w" "k2" {:command :open-unit :unit "u" :project "p" :goal "g"})]
      (is refused)
      (is (nil? pos))
      (is (= 1 (count (txs home))))
      (let [r (store/open-reader (db-of home))]
        (try (is (= {:refused refused} (store/command-outcome r "k2")))
             (is (nil? (store/command-position r "k2")))
             (finally (store/close r)))))))

(deftest what-control-keeps-outlives-a-reopening-and-the-log-never-holds-it
  (with-store [s home]
    (let [n (count (txs home))
          [st pos] (commit! s "sources" "k1" {:command :record-running-sources :sources ["a" "b"]})]
      (is (= #{"a" "b"} (:running-sources st)) "step recorded them")
      (is (int? pos) "a change control alone keeps is published like any other")
      (is (= n (count (txs home))) "and written to no transaction")
      (is (= #{"a" "b"} (:running-sources (store/state s "sources"))))
      (let [r (store/open-reader (db-of home))]
        (try (is (= (store/state s "sources") (store/state r "sources")) "read again with control's overlay")
             (finally (store/close r)))))))

(deftest a-provision-outcome-carries-its-own-want-into-the-log
  ;; No attempt is opened in the log before it is made: the outcome names the want it answered.
  (with-store [s home]
    (commit! s "p/w" "k1" {:command :open-unit :unit "u" :project "p" :goal "g"})
    (commit! s "p/w" "k2" {:command :record-provision-outcome :unit "u" :attempt "a1" :want :up :outcome :failed
                           :detail {:why "x"}})
    (is (= :failed (get-in (store/state s "p/w") [:units "u" :session :status])))
    (is (= :up (some #(when (= :session-outcome (:rel %)) (get-in % [:row :want])) (:changes (last (txs home))))))
    (let [r (store/open-reader (db-of home))]
      (try (is (= (store/state s "p/w") (store/state r "p/w")) "and a replay folds the same")
           (finally (store/close r))))))

(deftest control-keeps-a-units-failed-provision-attempts-until-they-are-forgotten
  (let [home (temp-home)
        a {:want :destroyed :n 2 :next-at 5000 :reason "jj lock"}]
    (let [s (store/open (db-of home))]
      (try
        (is (nil? (store/attempt s "p/w" "u")) "none failed")
        (store/attempt! s "p/w" "u" a)
        (is (= a (store/attempt s "p/w" "u")))
        (is (nil? (store/attempt s "p/w" "v")) "kept per unit")
        (is (nil? (store/attempt s "p/x" "u")) "and per stream")
        (finally (store/close s))))
    (let [s (store/open (db-of home))]
      (try
        (is (= a (store/attempt s "p/w" "u")) "outliving a reopening")
        (store/attempt! s "p/w" "u" (assoc a :n 3 :reason nil))
        (is (= (assoc a :n 3 :reason nil) (store/attempt s "p/w" "u")) "replaced whole")
        (store/attempt! s "p/w" "u" nil)
        (is (nil? (store/attempt s "p/w" "u")) "and forgotten")
        (finally (store/close s))))))

(deftest paths-under-the-home-are-kept-relative-and-read-under-the-home-that-reads-them
  (let [a (temp-home)
        b (temp-home)]
    (let [s (store/open (db-of a))]
      (try
        (commit! s "p/w" "k1" {:command :open-unit :unit "u" :project "p" :goal "g"})
        (commit! s "p/w" "k3" {:command :record-provision-outcome :unit "u" :attempt "a1" :want :up
                               :outcome :done :cwd (str a "/sessions/p/s") :writable [(str a "/sessions/p/s") "/elsewhere"]})
        (is (= (str a "/sessions/p/s") (get-in (store/state s "p/w") [:units "u" :session :cwd])))
        (finally (store/close s))))
    (is (= "sessions/p/s" (some #(when (= :session-outcome (:rel %)) (get-in % [:row :cwd])) (:changes (last (txs a)))))
        "the log keeps it relative to the home")
    ;; the home moved whole: its core directory read under the other home
    (.delete (io/file b "core"))
    (Files/move (.toPath (io/file a "core")) (.toPath (io/file b "core")) (make-array java.nio.file.CopyOption 0))
    (let [r (store/open-reader (db-of b))]
      (try (is (= (str b "/sessions/p/s") (get-in (store/state r "p/w") [:units "u" :session :cwd])))
           (is (= [(str b "/sessions/p/s") "/elsewhere"] (get-in (store/state r "p/w") [:units "u" :session :writable])))
           (finally (store/close r))))))

(deftest records-and-entries-are-read-from-their-blobs
  (with-store [s home]
    (commit! s "journal:p/j" "k0" {:command :open-journal :journal {:project "p" :name "j"}})
    (commit! s "journal:p/j" "k1" {:command :append-record :after 0 :record {:kind :note :text (str "see " home "/runs/r")}})
    (commit! s "journal:p/j" "k2" {:command :append-record :after 1 :record {:kind :other :path (str home "/runs/r")}})
    (is (= [{:kind :note :text (str "see " home "/runs/r") :seq 1} {:kind :other :path (str home "/runs/r") :seq 2}]
           (store/records s "journal:p/j")))
    (is (= [2] (map :seq (store/records s "journal:p/j" {:kinds [:other]}))))
    (is (= {"journal:p/j" [{:kind :note :text (str "see " home "/runs/r") :seq 1}]}
           (store/prefix-records s "journal:" {:kinds [:note]})))))

(deftest an-ended-job-is-accounted-when-it-commits
  (with-store [s home]
    (commit! s "p/w" "c" {:command :create-workstream :identity {:project :p :created-at "2026-12-11T00:00:00Z"}})
    (is (nil? (last (commit! s "p/w" "k0" {:command :open-job :job "j1" :owner {:kind :workstream :id "p/w"} :type :review-judge
                                            :budget-ms 60000 :spec {:cwd "/w"}}))))
    (commit! s "p/w" "k1" {:command :admit-job :job "j1"})
    (is (nil? (last (commit! s "p/w" "k2" {:command :record-outcome :job "j1" :attempt 1 :outcome :failed}))))
    (let [rows (store/accounting s 0 Long/MAX_VALUE)]
      (is (= ["j1"] (map :job rows)))
      (is (= "p/w" (:ws (first rows)))))))

;; ── a store the log does not hold whole ──────────────────────────────────────

(deftest an-old-store-the-log-does-not-hold-is-refused
  (let [home (temp-home)
        db (db-of home)
        dir (io/file home "core")
        refused #(:refused (try (store/close (store/open db)) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))]
    (.mkdirs dir)
    (spit db "old")
    (.setLastModified (io/file db) 1000000)
    (is (= :unmigrated (refused)) "never carried onto its log")
    (spit (io/file dir "migrate.edn") (pr-str {:finished? false}))
    (is (= :unmigrated (refused)) "carried by a migration that did not finish")
    (spit (io/file dir "migrate.edn") (pr-str {:finished? true}))
    (is (nil? (refused)) "carried whole: the old store is never read again")
    (let [wal (io/file (str db "-wal")) later (+ 60000 (.lastModified (io/file dir "migrate.edn")))]
      (spit wal "")
      (.setLastModified wal later)
      (is (nil? (refused)) "a WAL a reader left, holding no frames, says nothing was written")
      (spit wal (apply str (repeat 64 "x")))
      (.setLastModified wal later)
      (is (= :unmigrated (refused)) "a WAL holding frames past the migration was written")
      (.delete wal))
    (.setLastModified (io/file db) (+ 60000 (.lastModified (io/file dir "migrate.edn"))))
    (is (= :unmigrated (refused)) "written after its migration finished")
    (is (= :unmigrated (:refused (try (store/close (store/open-reader db)) nil
                                      (catch clojure.lang.ExceptionInfo e (ex-data e)))))
        "a reader is refused alike")))

(deftest history-the-migration-wrote-reads-with-what-it-kept-beside-the-log
  ;; A transaction the migration wrote carries :src-pos on its :tx-meta: its AccountingRows are
  ;; those `accounting.edn` kept, never folded again, and a claim's lease comes from `control.edn`
  ;; while control holds no overlay.
  (let [src (temp-home)
        _ (with-store [s h] (commit! s "p/w" "k0" {:command :create-workstream :identity {:project :p :created-at "2026-12-05"}})
            (commit! s "p/w" "k1" {:command :open-unit :unit "u" :project "p" :goal "g"})
            (let [[_ _ refused] (commit! s "p/w" "k2" {:command :take-review-claim :loop "r" :kind :diff-review :target nil :lease-ms 60000})]
              (is (nil? refused) (pr-str refused)))
            (spit (str src "/changes.edn") (pr-str (mapv :changes (txs h)))))
        home (temp-home)
        dir (io/file home "core")]
    (.mkdirs dir)
    (let [lg (mlog/open (str dir "/murmur.db") (#'store/vocabulary) {})]
      (try (doseq [cs (read-string (slurp (str src "/changes.edn")))]
             (mlog/append! lg (mapv #(cond-> % (= :tx-meta (:rel %)) (assoc-in [:row :src-pos] 7)) cs)))
           (finally (mlog/close! lg))))
    (spit (io/file dir "accounting.edn")
          (pr-str [{:ws "p/w" :ref "j1" :type "agent" :ended-at 5000 :row {:type :agent :cpu-ms 3}}]))
    (spit (io/file dir "control.edn") (pr-str {:review-claims {"p/w" {:lease-until 99999}}}))
    (let [s (store/open (db-of home))]
      (try (is (= :open (get-in (store/state s "p/w") [:units "u" :status])))
           (is (= 99999 (get-in (store/state s "p/w") [:review-claim :lease-until])) "the lease control.edn kept")
           (is (= [{:ws "p/w" :cpu-ms 3}] (map #(select-keys % [:ws :cpu-ms]) (store/accounting s 0 10000)))
               "the rows accounting.edn kept, and no other")
           (finally (store/close s))))))

(deftest a-change-only-control-keeps-is-answered-again-by-its-key
  (with-store [s home]
    (let [[_ pos] (commit! s "sources" "k2" {:command :record-running-sources :sources ["a"]})
          outcome (store/command-outcome s "k2")]
      (is (= [:running-sources-recorded] (map :event (:events outcome))))
      (is (= pos (store/command-position s "k2")))
      (let [r (store/open-reader (db-of home))]
        (try (is (= outcome (store/command-outcome r "k2")) "and after the store is opened again")
             (is (= pos (store/command-position r "k2")))
             (finally (store/close r)))))))

(deftest an-overlay-written-ahead-of-a-transaction-the-log-never-took-reads-as-before
  (let [home (temp-home)
        s (store/open (db-of home))]
    (try
      (commit! s "sources" "k2" {:command :record-running-sources :sources ["a"]})
      ;; as a commit killed between control's write and the log's append leaves it
      (jdbc/execute! (:control s) ["UPDATE overlay SET prev = data, data = '{}', cmd = 'never-appended' WHERE ws = 'sources'"])
      (finally (store/close s)))
    (let [r (store/open-reader (db-of home))]
      (try (is (= #{"a"} (:running-sources (store/state r "sources"))))
           (finally (store/close r))))))
