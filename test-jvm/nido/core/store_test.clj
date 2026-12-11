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
            [nido.core.legacy-store :as legacy]
            [nido.core.migrate :as migrate]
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
                           (and (= (#'migrate/comparable st) (#'migrate/comparable (store/state s "w")))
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
    (commit! s "p/w" "k1" {:command :open-unit :unit "u" :project "p" :goal "g"})
    (let [n (count (txs home))
          [st pos] (commit! s "p/w" "k2" {:command :record-provision-attempt :unit "u" :attempt "a1" :want :up})]
      (is (= {:id "a1" :want :up} (get-in st [:units "u" :session :attempt])) "step opened the attempt")
      (is (int? pos) "a change control alone keeps is published like any other")
      (is (= n (count (txs home))) "and written to no transaction")
      (is (= {:id "a1" :want :up} (get-in (store/state s "p/w") [:units "u" :session :attempt])))
      (let [r (store/open-reader (db-of home))]
        (try (is (= (store/state s "p/w") (store/state r "p/w")) "read again with control's overlay")
             (finally (store/close r))))
      (testing "the outcome closes it, and the log carries the want it answered"
        (commit! s "p/w" "k3" {:command :record-provision-outcome :unit "u" :attempt "a1" :outcome :failed
                               :detail {:why "x"}})
        (is (nil? (get-in (store/state s "p/w") [:units "u" :session :attempt])))
        (is (= :up (some #(when (= :session-outcome (:rel %)) (get-in % [:row :want])) (:changes (last (txs home))))))))))

(deftest paths-under-the-home-are-kept-relative-and-read-under-the-home-that-reads-them
  (let [a (temp-home)
        b (temp-home)]
    (let [s (store/open (db-of a))]
      (try
        (commit! s "p/w" "k1" {:command :open-unit :unit "u" :project "p" :goal "g"})
        (commit! s "p/w" "k2" {:command :record-provision-attempt :unit "u" :attempt "a1" :want :up})
        (commit! s "p/w" "k3" {:command :record-provision-outcome :unit "u" :attempt "a1"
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

(deftest a-store-the-log-does-not-hold-is-refused-until-it-is-migrated
  (let [home (temp-home)
        db (db-of home)
        old (legacy/open db)]
    (try
      (let [before (legacy/state old "p/w")
            [st evs] (d/step before {:command :open-unit :unit "u" :project "p" :goal "g" :now 1})]
        (legacy/commit! old [{:key "k1" :ws "p/w" :events evs :state st :outcome {:events evs}}]))
      (finally (legacy/close old)))
    (is (= :unmigrated (:refused (try (store/open db) nil (catch clojure.lang.ExceptionInfo e (ex-data e))))))
    (migrate/migrate! {:from db :to (str home "/core")})
    (let [s (store/open db)]
      (try (is (= :open (get-in (store/state s "p/w") [:units "u" :status])))
           (testing "and once it runs on the log, what the old store holds is never read again"
             (commit! s "p/w" "k2" {:command :open-unit :unit "v" :project "p" :goal "g"})
             (is (= 2 (count (:units (store/state s "p/w"))))))
           (finally (store/close s))))
    (let [s (store/open db)]
      (try (is (= 2 (count (:units (store/state s "p/w"))))) (finally (store/close s))))))

(deftest a-change-only-control-keeps-is-answered-again-by-its-key
  (with-store [s home]
    (commit! s "p/w" "k1" {:command :open-unit :unit "u" :project "p" :goal "g"})
    (let [[_ pos] (commit! s "p/w" "k2" {:command :record-provision-attempt :unit "u" :attempt "a1" :want :up})
          outcome (store/command-outcome s "k2")]
      (is (= [:provision-attempted] (map :event (:events outcome))))
      (is (= pos (store/command-position s "k2")))
      (let [r (store/open-reader (db-of home))]
        (try (is (= outcome (store/command-outcome r "k2")) "and after the store is opened again")
             (is (= pos (store/command-position r "k2")))
             (finally (store/close r)))))))

(deftest an-overlay-written-ahead-of-a-transaction-the-log-never-took-reads-as-before
  (let [home (temp-home)
        s (store/open (db-of home))]
    (try
      (commit! s "p/w" "k1" {:command :open-unit :unit "u" :project "p" :goal "g"})
      (commit! s "p/w" "k2" {:command :record-provision-attempt :unit "u" :attempt "a1" :want :up})
      ;; as a commit killed between control's write and the log's append leaves it
      (jdbc/execute! (:control s) ["UPDATE overlay SET prev = data, data = '{}', cmd = 'never-appended' WHERE ws = 'p/w'"])
      (finally (store/close s)))
    (let [r (store/open-reader (db-of home))]
      (try (is (= {:id "a1" :want :up} (get-in (store/state r "p/w") [:units "u" :session :attempt])))
           (finally (store/close r))))))

(defn- legacy-commit! [db ws key command]
  (let [old (legacy/open db)]
    (try (let [before (legacy/state old ws)
               [st evs refused] (d/step before (assoc command :now 1 :stream ws))]
           (when-not refused
             (legacy/commit! old [{:key key :ws ws :events evs :state st :outcome {:events evs}}])))
         (finally (legacy/close old)))))

(deftest a-history-ending-in-commands-the-log-keeps-nothing-of-opens-once-carried
  (let [home (temp-home)
        db (db-of home)]
    (legacy-commit! db "p/w" "k1" {:command :open-unit :unit "u" :project "p" :goal "g"})
    (legacy-commit! db "p/w" "k2" {:command :record-provision-attempt :unit "u" :attempt "a1" :want :up})
    (migrate/migrate! {:from db :to (str home "/core")})
    (let [s (store/open db)]
      (try (is (= :open (get-in (store/state s "p/w") [:units "u" :status])))
           (finally (store/close s))))
    (let [{:keys [differ opened]} (migrate/verify {:from db :to (str home "/core")})]
      (is (empty? differ))
      (is (= {:differ {}} opened) "and the core opens it to the states the old store held"))))

(deftest a-log-the-core-already-commits-to-is-never-translated-onto-again
  (let [home (temp-home)
        db (db-of home)]
    (legacy-commit! db "p/w" "k1" {:command :open-unit :unit "u" :project "p" :goal "g"})
    (migrate/migrate! {:from db :to (str home "/core")})
    (let [s (store/open db)]
      (try (commit! s "p/w" "k2" {:command :open-unit :unit "v" :project "p" :goal "g"})
           (finally (store/close s))))
    (doseq [fresh [false true]]
      (is (= :live-log (:refused (try (migrate/migrate! {:from db :to (str home "/core") :fresh fresh}) nil
                                      (catch clojure.lang.ExceptionInfo e (ex-data e)))))
          (str "refused, :fresh " fresh)))
    (let [s (store/open db)]
      (try (is (= 2 (count (:units (store/state s "p/w")))) "and the log is as the core left it")
           (finally (store/close s))))))

(deftest what-the-old-store-answered-without-a-transaction-is-answered-again-after-the-migration
  (let [home (temp-home)
        db (db-of home)
        old (legacy/open db)
        put! (fn [ws key command]
               (let [before (legacy/state old ws)
                     [st evs refused] (d/step before (assoc command :now 1 :stream ws))]
                 (legacy/commit! old [{:key key :ws ws :events (or evs []) :state st
                                       :outcome (if refused {:refused refused} {:events evs})}])))]
    (try
      (put! "p/w" "k1" {:command :open-unit :unit "u" :project "p" :goal "g"})
      (put! "p/w" "k2" {:command :open-unit :unit "u" :project "p" :goal "g"})
      (put! "p/w" "k3" {:command :record-provision-attempt :unit "u" :attempt "a1" :want :up})
      (finally (legacy/close old)))
    (let [r (legacy/open-reader db)
          answers (try (mapv #(legacy/command-outcome r %) ["k2" "k3"]) (finally (legacy/close r)))]
      (migrate/migrate! {:from db :to (str home "/core")})
      (let [s (store/open db)]
        (try (is (= answers (mapv #(store/command-outcome s %) ["k2" "k3"])))
             (is (:refused (store/command-outcome s "k2")))
             (finally (store/close s)))))))

(deftest answers-written-after-the-cutover-never-shadow-what-the-log-committed
  (let [home (temp-home)
        db (db-of home)
        old (legacy/open db)
        put! (fn [ws key command]
               (let [before (legacy/state old ws)
                     [st evs refused] (d/step before (assoc command :now 1 :stream ws))]
                 (legacy/commit! old [{:key key :ws ws :events (or evs []) :state st
                                       :outcome (if refused {:refused refused} {:events evs})}])))]
    (try
      (put! "p/w" "k1" {:command :open-unit :unit "v" :project "p" :goal "g"})
      ;; refused by the old store: no such unit yet
      (put! "p/w" "k2" {:command :hold-unit :unit "u"})
      (put! "p/w" "k3" {:command :hold-unit :unit "v"})
      (finally (legacy/close old)))
    (migrate/migrate! {:from db :to (str home "/core")})
    ;; as a store cut over before migrations carried answers: none taken yet
    (.delete (io/file home "core" "answers.edn"))
    (let [s (store/open db)]
      (try (commit! s "p/w" "k4" {:command :open-unit :unit "u" :project "p" :goal "g"})
           (finally (store/close s))))
    (migrate/write-answers! {:from db :to (str home "/core")})
    (let [s (store/open db)]
      (try (is (:refused (store/command-outcome s "k2")) "the old refusal is answered again")
           (is (:events (store/command-outcome s "k4")) "and what the log committed is answered from the log")
           (finally (store/close s))))))
