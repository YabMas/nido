(ns nido.core.migrate-test
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [nido.core.domain :as d]
            [nido.core.domain-test :as dt]
            [nido.core.fold :as fold]
            [nido.core.migrate :as migrate]
            [nido.core.legacy-store :as store]
            [nido.core.vocab :as vocab]
            [nido.libraries.murmur.blob :as blob]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.log :as mlog]
            [nido.libraries.murmur.vocab :as mvocab])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- temp-dir [] (str (Files/createTempDirectory "nido-migrate-" (make-array FileAttribute 0))))

(defn- commit!
  "Decide `command` against the stored state of `ws` and commit it under `key`, as the writer does."
  [s ws key command]
  (let [before (store/state s ws)
        [state events refused] (d/step before (dt/resolve-command before command))]
    (store/commit! s [{:key key :ws ws :events (or events []) :state state
                       :outcome (or refused {:events (count events)})}])
    refused))

(def ^:private checked (delay (:ok (mvocab/vocabulary vocab/declaration))))

(defn- log-txs
  "Every transaction of the log under `dir`, and the blob store beside it."
  [dir]
  (let [log (mlog/open (str dir "/murmur.db") @checked {:read-only true})]
    (try (mlog/read-from log 0) (finally (mlog/close! log)))))

(defn- rows-of [txs rel]
  (for [{:keys [changes]} txs, c changes :when (= rel (:rel c))] (:row c)))

(defn- blob-value [dir d]
  (vocab/blob-value (blob/fetch (blob/directory (str dir "/blobs")) d)))

(defmacro ^:private with-migration
  "Commit `commands` (each [ws command]) to a new store, migrate it, and bind `txs` to the log's
   transactions, `report` to the run's answer and `dir` to its target."
  [[txs report dir] commands & body]
  `(let [home# (temp-dir)
         st# (store/open (str home# "/core.db"))
         ~dir (str home# "/murmur/core")]
     (try
       (doseq [[i# [ws# c#]] (map-indexed vector ~commands)] (commit! st# ws# (str "k" i#) c#))
       (let [~report (migrate/migrate! {:from (str home# "/core.db") :to ~dir})
             ~txs (log-txs ~dir)]
         ~@body)
       (finally (store/close st#)))))

(deftest a-command-is-one-transaction-and-ids-are-named-by-rows
  (with-migration [txs report dir]
    [["w" {:command :open-unit :unit "u1" :project "u1" :goal "g"}]
     ["w" {:command :post-chat :message "m1" :text "hello"}]
     ["w" {:command :start-job :job "t1" :unit nil :spec dt/spec :hears :whole-inbox :now 100}]]
    (is (= 3 (count txs)) "each admitted command one transaction")
    (is (= #{["k0" 1] ["k1" 2] ["k2" 3]} (set (map (juxt :cmd :tx) (rows-of txs :tx-meta)))))
    (testing "a Job hears the chat by the name its row gives it"
      (let [job (first (rows-of txs :job))]
        (is (= ["#2.0 chat"] (:hears job)))
        (is (= dt/spec (blob-value dir (:spec job))) "its spec is kept whole as a blob")))
    (testing "a Job requesting capacity is not admitted by its opening"
      (is (empty? (rows-of txs :job-step))))))

(deftest a-repeated-failure-is-written-once
  (with-migration [txs report _dir]
    (concat [["w" {:command :open-unit :unit "u1" :project "u1" :goal "g"}]
             ["w" {:command :record-provision-attempt :unit "u1" :attempt "up" :want :up}]
             ["w" {:command :record-provision-outcome :unit "u1" :attempt "up" :outcome :done :cwd "/w"}]
             ["w" {:command :record-merge :unit "u1"}]]
            (apply concat (repeat 3 [["w" {:command :record-provision-attempt :unit "u1" :attempt "p" :want :stopped}]
                                     ["w" {:command :record-provision-outcome :unit "u1" :attempt "p"
                                           :outcome :failed :detail "no such verb"}]])))
    (let [outs (rows-of txs :session-outcome)]
      (is (= [:up :stopped] (map :want outs)) "the same failure again changes nothing but the inbox")
      (is (= {:want :stopped :outcome :failed :detail "no such verb"}
             (select-keys (last outs) [:want :outcome :detail])))
      (is (= {:provision-attempted 4 :provision-recorded 2} (select-keys (:dropped report) [:provision-attempted :provision-recorded]))))))

(deftest a-rebase-is-its-entry-with-unit-and-onto-lifted
  (with-migration [txs report _dir]
    [["w" {:command :create-workstream :identity {:project :nido :created-at "2026-12-10T00:00:00Z"}}]
     ["w" {:command :open-unit :unit "u1" :project "u1" :goal "g"}]
     ["w" {:command :note-main-moved :project "u1" :commit "c2" :observed-at 5 :holding []}]
     ["w" {:command :record-rebase :unit "u1" :onto "c2" :at "t"}]]
    (is (= [{:kind :rebased :unit "u1" :onto "c2"}]
           (map #(select-keys % [:kind :unit :onto]) (rows-of txs :ledger-entry))))
    (is (= 1 (get-in report [:dropped :rebase-recorded])))))

(deftest a-run-continues-after-what-an-earlier-run-wrote
  (let [home (temp-dir)
        st (store/open (str home "/core.db"))
        dir (str home "/a/core")
        whole (str home "/b/core")]
    (try
      (commit! st "w" "k0" {:command :open-unit :unit "u1" :project "u1" :goal "g"})
      (commit! st "w" "k1" {:command :post-chat :message "m1" :text "hi"})
      (is (= 2 (:written (migrate/migrate! {:from (str home "/core.db") :to dir}))))
      (is (= 0 (:written (migrate/migrate! {:from (str home "/core.db") :to dir}))) "a run again writes nothing")
      (commit! st "w" "k2" {:command :start-job :job "t1" :unit nil :spec dt/spec :hears ["#1 chat"]})
      (is (= 1 (:written (migrate/migrate! {:from (str home "/core.db") :to dir}))))
      (migrate/migrate! {:from (str home "/core.db") :to whole})
      (is (= (log-txs whole) (log-txs dir)) "continuing writes what one run over the whole store writes")
      (finally (store/close st)))))

(def ^:private dropped-kinds
  "Every event kind the translation may write as nothing."
  #{:provision-attempted :provision-recorded :review-claim-renewed :attempt-waiting
    :running-sources-recorded :job-accounted :job-metered :session-accounted
    :rebase-recorded :rebase-failure-recorded :job-admitted :job-ended})

(def every-admitted-history-migrates
  (prop/for-all [commands (gen/vector dt/gen-command 0 40)]
    (with-migration [txs report dir] (map #(vector "w" %) commands)
      (and (every? #(or (dropped-kinds %) (= "hears-unnamed" (namespace %))) (keys (:dropped report)))
           (= (:written report) (count txs))
           (= (count txs) (count (rows-of txs :tx-meta)))
           ;; every entry's content reads back as the text appended
           (every? #(string? (blob-value dir (:content %))) (rows-of txs :ledger-entry))))))

(deftest every-admitted-history-migrates-test
  (let [r (tc/quick-check 40 every-admitted-history-migrates)]
    (is (:pass? r) (pr-str (select-keys r [:shrunk :result-data])))))

(def every-stream-folds-from-its-facts-to-its-state
  (prop/for-all [commands (gen/vector dt/gen-command 0 40)]
    (let [home (temp-dir)
          st (store/open (str home "/core.db"))
          dir (str home "/murmur/core")]
      (try
        (doseq [[i c] (map-indexed vector commands)] (commit! st "w" (str "k" i) c))
        (migrate/migrate! {:from (str home "/core.db") :to dir})
        (let [{:keys [differ]} (migrate/verify {:from (str home "/core.db") :to dir})
              lg (mlog/open (str dir "/murmur.db") @checked {:read-only true})]
          (try
            (binding [fold/*fetch* (partial blob-value dir)]
              (let [e (engine/engine {:log lg :vocab @checked :policies {}})
                    _ (engine/step! e)
                    facts (sort-by fold/order (for [{:keys [changes]} (mlog/read-from lg 0)
                                                    {:keys [rel row]} changes :when (not= :tx-meta rel)]
                                                row))]
                (and (empty? differ)
                     ;; the engine's accumulator is the fold of the stream's facts
                     (= (fold/state (reduce fold/add nil facts))
                        (fold/state (engine/fold-accumulator (engine/value e) :ws-state ["w"]))))))
            (finally (mlog/close! lg))))
        (finally (store/close st))))))

(deftest every-stream-folds-from-its-facts-to-its-state-test
  (let [r (tc/quick-check 40 every-stream-folds-from-its-facts-to-its-state)]
    (is (:pass? r) (pr-str (select-keys r [:shrunk :result-data])))))

(def ^:private ws-owner {:kind :workstream :id "w"})
(def ^:private identity* {:project :nido :created-at "2026-12-10T00:00:00Z"})
(defn- open-job [id owner & {:as more}]
  (merge {:command :open-job :job id :type :review-judge :owner owner :budget-ms 60000 :spec {:cwd "/w"} :now 1000}
         more))

(defn- refusals
  "Every refusal `d/step` answers `commands` (each [ws command]) with, in order."
  [commands]
  (second (reduce (fn [[states rs] [ws c]]
                    (let [s (get states ws d/empty-state)
                          [s' _ refused] (d/step s (dt/resolve-command s c))]
                      [(assoc states ws s') (cond-> rs refused (conj [ws c refused]))]))
                  [{} []] commands)))

(defmacro ^:private verified
  "Migrate `commands` (each [ws command]) as `with-migration` does, assert that every stream folds
   from its facts to the state its events fold to, and bind `txs` and `report` for `body`."
  [[txs report] commands & body]
  `(with-migration [~txs ~report dir#] ~commands
     (is (empty? (refusals ~commands)) "every command of the history is admitted")
     (is (= {} (:differ (migrate/verify {:from (str (.getParent (io/file dir#)) "/../core.db") :to dir#}))))
     ~@body))

(deftest what-the-translation-drops-the-fold-derives-again
  (testing "a client Job's end cancels what it owns, and theirs, in the same command"
    (verified [txs report]
      (map #(vector "w" %)
           [{:command :create-workstream :identity identity*}
            (open-job "p" ws-owner) {:command :admit-job :job "p" :now 1001}
            (open-job "c" {:kind :job :id "p"}) {:command :admit-job :job "c" :now 1002}
            (open-job "g" {:kind :job :id "c"})
            {:command :record-outcome :job "p" :attempt 1 :outcome :failed}])
      (is (= ["p"] (map :job (filter #(= :ended (:op %)) (rows-of txs :job-step))))
          "only the end the command decided is written")))
  (testing "a workstream's close ends the Jobs it owns"
    (verified [_ _]
      (map #(vector "w" %)
           [{:command :create-workstream :identity identity*}
            (open-job "j" ws-owner) {:command :admit-job :job "j" :now 1001}
            {:command :close-workstream :at "t"}])))
  (testing "a hold that cancels a unit's Job ends what it owns"
    (verified [_ _]
      (map #(vector "w" %)
           [{:command :open-unit :unit "u" :project "u" :goal "g"}
            {:command :record-provision-attempt :unit "u" :attempt "up" :want :up}
            {:command :record-provision-outcome :unit "u" :attempt "up" :outcome :done :cwd "/w"}
            {:command :start-job :job "t1" :unit "u" :spec dt/spec :now 1000}
            {:command :admit-job :job "t1" :now 1001}
            (open-job "c" {:kind :job :id "t1"} :now 1002)
            {:command :hold-unit :unit "u" :now 5000}])))
  (testing "a landing refused under the merge grant marks the open unit, read from the entry's content"
    (verified [_ _]
      (map #(vector "w" %)
           [{:command :create-workstream :identity identity*}
            {:command :open-unit :unit "u" :project "u" :goal "g"}
            {:command :record-provision-attempt :unit "u" :attempt "up" :want :up}
            {:command :record-provision-outcome :unit "u" :attempt "up" :outcome :done :cwd "/w"}
            {:command :give-grant :grant :merge :by "nido"}
            {:command :append-entry :after 0 :row {:kind :landing :at "t" :ext "edn"}
             :content "{:format :landing :step :refused :words \"no\"}"}])))
  (testing "a journal's records fold whole"
    (verified [_ _]
      (map #(vector "j" %)
           [{:command :open-journal :journal {:project "p" :name "n"}}
            {:command :append-record :after 0 :record {:kind :note :text "one"}}
            {:command :append-record :after 1 :record {:kind :note :text "two"}}]))))

(deftest a-session-service-job-is-admitted-in-the-command-that-opens-it
  (verified [txs _]
    [["s" {:command :open-session :session {:id "s" :project "p" :instance-id "i"}}]
     ["s" (open-job "svc" {:kind :session :id "s"} :budget-ms nil :type :service)]]
    (is (empty? (filter #(= :admitted (:op %)) (rows-of txs :job-step))) "its admission is not written")))

(deftest verify-sees-a-fact-the-events-do-not-hold
  (with-migration [_txs _report dir]
    [["w" {:command :open-unit :unit "u1" :project "u1" :goal "g"}]]
    (let [lg (mlog/open (str dir "/murmur.db") @checked {:blobs (blob/directory (str dir "/blobs"))})]
      (try (is (:ok (mlog/append! lg [{:op :assert :rel :notice :key ["w" 99 0]
                                       :row {:ws "w" :tx 99 :i 0 :f :notice :notice "n1" :text "not in core.db"}}])))
           (finally (mlog/close! lg))))
    (is (= ["w"] (keys (:differ (migrate/verify {:from (str (.getParent (io/file dir)) "/../core.db") :to dir})))))))

(deftest a-failure-heard-before-it-repeats-is-written-again
  (verified [txs _]
    [["w" {:command :open-unit :unit "u1" :project "u1" :goal "g"}]
     ["w" {:command :record-provision-attempt :unit "u1" :attempt "up" :want :up}]
     ["w" {:command :record-provision-outcome :unit "u1" :attempt "up" :outcome :done :cwd "/w"}]
     ["w" {:command :record-merge :unit "u1"}]
     ["w" {:command :record-provision-attempt :unit "u1" :attempt "p" :want :stopped}]
     ["w" {:command :record-provision-outcome :unit "u1" :attempt "p" :outcome :failed :detail "no"}]
     ["w" {:command :start-job :job "t1" :unit nil :spec dt/spec :hears :whole-inbox}]
     ["w" {:command :record-outcome :job "t1" :outcome :completed}]
     ["w" {:command :record-provision-attempt :unit "u1" :attempt "p2" :want :stopped}]
     ["w" {:command :record-provision-outcome :unit "u1" :attempt "p2" :outcome :failed :detail "no"}]]
    (is (= [:up :stopped :stopped] (map :want (rows-of txs :session-outcome)))
        "the conductor heard the first, so the second wakes it")))

(def continuing-at-any-command-writes-what-one-run-writes
  (prop/for-all [commands (gen/vector dt/gen-command 1 30)
                 cut gen/nat]
    (let [home (temp-dir)
          st (store/open (str home "/core.db"))
          cut (mod cut (inc (count commands)))
          commit-all! (fn [cs from] (doseq [[i c] (map-indexed vector cs)] (commit! st "w" (str "k" (+ from i)) c)))]
      (try
        (commit-all! (take cut commands) 0)
        (migrate/migrate! {:from (str home "/core.db") :to (str home "/a/core")})
        (commit-all! (drop cut commands) cut)
        (migrate/migrate! {:from (str home "/core.db") :to (str home "/a/core")})
        (migrate/migrate! {:from (str home "/core.db") :to (str home "/b/core")})
        (let [a (log-txs (str home "/a/core")) b (log-txs (str home "/b/core"))]
          (and (= a b)
               ;; every row and its :tx-meta carry the position the log gave the transaction
               (every? (fn [{:keys [pos changes]}] (every? #(= pos (get-in % [:row :tx])) changes)) a)))
        (finally (store/close st))))))

(deftest continuing-at-any-command-writes-what-one-run-writes-test
  (let [r (tc/quick-check 25 continuing-at-any-command-writes-what-one-run-writes)]
    (is (:pass? r) (pr-str (select-keys r [:shrunk :result-data])))))

(defn- refusal [f] (try (f) nil (catch clojure.lang.ExceptionInfo e (ex-message e))))

(deftest a-log-is-continued-only-by-a-finished-run-of-the-same-translation
  (let [home (temp-dir)
        st (store/open (str home "/core.db"))
        dir (str home "/core-out")
        run! #(migrate/migrate! (apply merge {:from (str home "/core.db") :to dir} %&))
        run-file (io/file dir "migrate.edn")
        finished (fn [] (read-string (slurp run-file)))]
    (try
      (commit! st "w" "k0" {:command :open-unit :unit "u1" :project "u1" :goal "g"})
      (commit! st "w" "k1" {:command :post-chat :message "m1" :text "hi"})
      (run!)
      (let [good (finished)]
        (testing "a run that did not finish, whatever its log holds"
          (spit run-file (pr-str (assoc good :finished? false)))
          (is (re-find #"did not finish" (str (refusal run!))))
          (.delete (io/file dir "murmur.db"))
          (is (re-find #"did not finish" (str (refusal run!))) "its blobs may be cut short"))
        (testing "another translation, another home"
          (spit run-file (pr-str (assoc good :translator "another")))
          (is (re-find #"another version" (str (refusal run!))))
          (spit run-file (pr-str (assoc good :home "/elsewhere")))
          (is (re-find #"another home" (str (refusal run!)))))
        (testing "files no recorded run wrote"
          (.delete run-file)
          (is (re-find #"no recorded run" (str (refusal run!)))))
        (testing ":fresh removes the translation's own files, and nothing else"
          (spit (io/file dir "core.db") "the live store")
          (is (= 2 (:written (run! {:fresh true}))))
          (is (= "the live store" (slurp (io/file dir "core.db"))))
          (is (:finished? (finished)))))
      (finally (store/close st)))))

(deftest a-store-that-lost-events-is-refused-before-anything-is-written
  (let [home (temp-dir)
        st (store/open (str home "/core.db"))
        dir (str home "/core-out")
        run! #(migrate/migrate! {:from (str home "/core.db") :to dir})]
    (try
      (commit! st "w" "k0" {:command :open-unit :unit "u1" :project "u1" :goal "g"})
      (commit! st "w" "k1" {:command :post-chat :message "m1" :text "hi"})
      (run!)
      (with-open [stmt (.createStatement ^java.sql.Connection (:conn st))]
        (.executeUpdate stmt "DELETE FROM events WHERE cmd_key = 'k0'"))
      (commit! st "w" "k2" {:command :post-chat :message "m2" :text "again"})
      (is (re-find #"does not reach" (str (refusal run!))))
      (is (= 2 (count (log-txs dir))) "the log holds what it held")
      (finally (store/close st)))))

(deftest an-old-absolute-path-is-read-as-the-store-reads-it
  (let [home (temp-dir)
        st (store/open (str home "/core.db"))
        dir (str home "/core-out")]
    (try
      (commit! st "w" "k0" {:command :open-unit :unit "u1" :project "u1" :goal "g"})
      (commit! st "w" "k1" {:command :record-provision-attempt :unit "u1" :attempt "up" :want :up})
      (commit! st "w" "k2" {:command :record-provision-outcome :unit "u1" :attempt "up" :outcome :done
                            :cwd "/legacy/sessions/u1"})
      (migrate/migrate! {:from (str home "/core.db") :to dir :home "/now"
                         :rehome #(clojure.string/replace % #"^/legacy/" "/now/")})
      (is (= ["sessions/u1"] (map :cwd (rows-of (log-txs dir) :session-outcome))))
      (finally (store/close st)))))

(deftest a-claim-still-taken-is-handed-to-control
  (let [home (temp-dir)
        st (store/open (str home "/core.db"))
        dir (str home "/core-out")]
    (try
      (commit! st "w" "k0" {:command :create-workstream :identity {:project :nido :created-at "2026-12-10T00:00:00Z"}})
      (commit! st "w" "k1" {:command :take-review-claim :loop "L" :kind :diff-review :target "t" :now 100 :lease-ms 10})
      (commit! st "w" "k2" {:command :renew-review-claim :loop "L" :kind :diff-review :target "t" :now 105 :lease-ms 10})
      (let [r (migrate/migrate! {:from (str home "/core.db") :to dir})]
        (is (= 1 (:claims-held r)))
        (is (= 115 (get-in (read-string (slurp (io/file dir "control.edn"))) [:review-claims "w" :lease-until]))
            "with the lease its last renewal set")
        (is (= [:taken] (map :op (rows-of (log-txs dir) :review-claim)))))
      (finally (store/close st)))))
