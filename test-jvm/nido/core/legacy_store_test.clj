(ns nido.core.legacy-store-test
  (:require [clojure.java.io :as io]
            [clojure.string]
            [clojure.test :refer [deftest is testing]]
            [clojure.test.check :as tc]
            [clojure.test.check.generators :as gen]
            [clojure.test.check.properties :as prop]
            [next.jdbc :as jdbc]
            [next.jdbc.result-set]
            [nido.core.domain :as d]
            [nido.core.domain-test :as dt]
            [nido.core.legacy-store :as store])
  (:import [java.nio.file Files]
           [java.nio.file.attribute FileAttribute]))

(defn- temp-dir [] (str (Files/createTempDirectory "nido-core-" (make-array FileAttribute 0))))

(defmacro with-store [[sym] & body]
  `(let [dir# (temp-dir)
         ~sym (store/open (str dir# "/core.db"))]
     (try ~@body (finally (store/close ~sym)))))

(defn- commit-command!
  "Decide `command` against the stored state of `ws` and commit it as a batch of its own, as
   core-writer will. Answers the refusal, or nil."
  [s ws key command]
  (let [before (store/state s ws)
        [state events refused] (d/step before (dt/resolve-command before command))]
    (store/commit! s [{:key key :ws ws :events (or events []) :state state
                       :outcome (or refused {:events (count events)})}])
    refused))

(deftest a-commit-is-read-back-and-a-repeated-key-answered
  (with-store [s]
    (commit-command! s "ws1" "k1" {:command :open-unit :unit "u" :project "p" :goal "g"})
    (is (= :open (get-in (store/state s "ws1") [:units "u" :status])))
    (is (= {:events 1} (store/command-outcome s "k1")))
    (is (nil? (store/command-outcome s "never-sent")))
    (is (= 1 (store/position s)))
    (is (= ["ws1"] (store/workstreams s)))
    (is (= [{:ws "ws1" :pos 1 :state (store/state s "ws1")}] (store/changed-since s 0)))
    (is (empty? (store/changed-since s 1)) "nothing changed after the last position")
    (is (empty? (store/verify s)))))

(deftest a-repeated-key-s-position-is-read-through-an-index
  ;; the writer answers every re-sent command by its key: a scan of the whole log per answer
  ;; stalled a writer over a store of gigabytes
  (with-store [s]
    (commit-command! s "ws1" "k1" {:command :open-unit :unit "u" :project "p" :goal "g"})
    (is (= 1 (store/command-position s "k1")))
    (let [plan (->> (jdbc/execute! (:conn s) ["EXPLAIN QUERY PLAN SELECT max(pos) AS pos FROM events WHERE cmd_key = ?" "k1"]
                                   {:builder-fn next.jdbc.result-set/as-unqualified-lower-maps})
                    (map :detail) (clojure.string/join "; "))]
      (is (re-find #"USING (COVERING )?INDEX events_by_cmd" plan) plan))))

(deftest commit-answers-each-entry-s-position
  (with-store [s]
    (is (= [1 nil 3]
           (store/commit! s [{:key "a" :ws "w1" :outcome {} :state (d/fold [{:event :unit-opened :unit "u" :project "p" :goal "g"}])
                              :events [{:event :unit-opened :unit "u" :project "p" :goal "g"}]}
                             {:key "b" :ws "w1" :outcome {:refused {}} :events [] :state nil}
                             {:key "c" :ws "w2" :outcome {} :state (d/fold [{:event :unit-opened :unit "v" :project "p" :goal "g"}
                                                                          {:event :unit-opened :unit "x" :project "p" :goal "g"}])
                              :events [{:event :unit-opened :unit "v" :project "p" :goal "g"}
                                       {:event :unit-opened :unit "x" :project "p" :goal "g"}]}])))
    (is (= [["w1" 1] ["w2" 3]] (map (juxt :ws :pos) (store/changed-since s 0))))))

(deftest the-store-refuses-illegal-rows-written-around-the-domain
  (with-store [s]
    (let [c (:conn s)
          refused? (fn [sql] (try (jdbc/execute! c sql) false
                                  (catch java.sql.SQLException _ true)))]
      (jdbc/execute! c ["INSERT INTO units(ws,id,status,held) VALUES ('w','u','open',0)"])
      (jdbc/execute! c ["INSERT INTO units(ws,id,status,held) VALUES ('w','h','open',1)"])
      (jdbc/execute! c ["INSERT INTO jobs(ws,id,unit,status,call_id) VALUES ('w','t1','u','asked','c1')"])
      (testing "two active jobs on one unit"
        (is (refused? ["INSERT INTO jobs(ws,id,unit,status) VALUES ('w','t2','u','running')"])))
      (testing "an asked job without its call, and a call on a job not asked"
        (is (refused? ["INSERT INTO jobs(ws,id,unit,status) VALUES ('w','t3',NULL,'asked')"]))
        (is (refused? ["INSERT INTO jobs(ws,id,unit,status,call_id) VALUES ('w','t4',NULL,'running','c')"])))
      (testing "two running conductor jobs"
        (jdbc/execute! c ["INSERT INTO jobs(ws,id,unit,status) VALUES ('w','k1',NULL,'running')"])
        (is (refused? ["INSERT INTO jobs(ws,id,unit,status) VALUES ('w','k2',NULL,'running')"])))
      (testing "client Jobs run beside the conductor, and beside each other"
        (is (not (refused? ["INSERT INTO jobs(ws,id,unit,status,client) VALUES ('w','c1',NULL,'running',1)"])))
        (is (not (refused? ["INSERT INTO jobs(ws,id,unit,status,client) VALUES ('w','c2',NULL,'running',1)"]))))
      (testing "an active job on a held unit"
        (is (refused? ["INSERT INTO jobs(ws,id,unit,status) VALUES ('w','t5','h','running')"])))
      (testing "an open ask binding a job that is not asked, or a call bound twice"
        (jdbc/execute! c ["INSERT INTO operator_asks(ws,id,status) VALUES ('w','a1','open')"])
        (jdbc/execute! c ["INSERT INTO operator_asks(ws,id,status) VALUES ('w','a2','open')"])
        (is (refused? ["INSERT INTO ask_jobs(ws,ask,job) VALUES ('w','a1','k1')"]))
        (jdbc/execute! c ["INSERT INTO ask_jobs(ws,ask,job) VALUES ('w','a1','t1')"])
        (is (refused? ["INSERT INTO ask_jobs(ws,ask,job) VALUES ('w','a2','t1')"])))
      (testing "an open ask concerning a unit with a running job, seen at commit"
        (let [bad (-> d/empty-state
                      (assoc-in [:units "u"] {:id "u" :status :open :held? false :unknowns #{}})
                      (assoc-in [:jobs "t1"] {:id "t1" :unit "u" :status :running})
                      (assoc-in [:jobs "t2"] {:id "t2" :unit nil :status :asked :call {:id "c"}})
                      (assoc-in [:operator-asks "a"] {:id "a" :binds #{"t2"} :concerns "u" :status :open}))]
          (is (thrown? Exception (store/commit! s [{:key "k" :ws "w2" :outcome {} :state bad
                                                   :events [{:event :x}]}]))))))))

(deftest a-batch-that-breaks-a-constraint-writes-nothing
  (with-store [s]
    (commit-command! s "ws1" "k1" {:command :open-unit :unit "u" :project "p" :goal "g"})
    (let [bad (-> (store/state s "ws1")
                  (assoc-in [:jobs "t1"] {:id "t1" :unit "u" :status :running})
                  (assoc-in [:jobs "t2"] {:id "t2" :unit "u" :status :running}))]
      (is (thrown? Exception
                   (store/commit! s [{:key "k2" :ws "ws1" :outcome {} :state bad
                                      :events [{:event :job-started :job "t1" :unit "u"}
                                               {:event :job-started :job "t2" :unit "u"}]}])))
      (is (= 1 (store/position s)) "no event of the refused batch was written")
      (is (nil? (store/command-outcome s "k2")))
      (is (empty? (store/verify s))))))

(def stored-state-equals-the-fold
  (prop/for-all [commands (gen/vector dt/gen-command 0 40)]
    (with-store [s]
      (doseq [[i c] (map-indexed vector commands)]
        (commit-command! s "ws" (str "k" i) c))
      (and (empty? (store/verify s))
           (= (store/state s "ws") (d/fold (store/events s "ws")))
           (do (store/rebuild! s) (empty? (store/verify s)))))))

(deftest generated-commits-keep-the-cache-equal-to-the-fold
  (let [r (tc/quick-check 60 stored-state-equals-the-fold)]
    (is (:pass? r) (pr-str (select-keys r [:shrunk])))))

(deftest verify-reports-a-cache-that-drifted
  (with-store [s]
    (commit-command! s "ws1" "k1" {:command :open-unit :unit "u" :project "p" :goal "g"})
    (jdbc/execute! (:conn s) ["UPDATE workstreams SET state = ? WHERE ws = 'ws1'" (pr-str d/empty-state)])
    (is (= #{:state-differs-from-fold :rows-differ-from-state} (set (map :problem (store/verify s)))))
    (store/rebuild! s)
    (is (empty? (store/verify s)) "a rebuild restores the cache from the ledger")))

(def ^:private identity* {:project :nido :external-refs [] :created-at "2026-11-23T00:00:00Z"})

(defn- row [kind at] {:kind kind :at at :ext "edn"})

(deftest an-entry-is-kept-by-seq-in-the-commit-that-appends-it
  (with-store [s]
    (is (nil? (commit-command! s "nido/ws" "c" {:command :create-workstream :identity identity*})))
    (is (nil? (commit-command! s "nido/ws" "a1" {:command :append-entry :after 0
                                                 :row (row :intent "t1") :content "{:format :intent}"})))
    (is (nil? (commit-command! s "nido/ws" "a2" {:command :append-entry :after 1
                                                 :row (row :note "t2") :content "a note"})))
    (is (= [1 2] (map :seq (:ledger (store/state s "nido/ws")))))
    (is (= {1 "{:format :intent}" 2 "a note"} (store/entry-contents s "nido/ws" [1 2 3]))
        "a seq the ledger does not hold is left out")
    (is (= #{"nido/ws"} (set (keys (store/states s "nido/")))))
    (is (empty? (store/states s "brian/")))
    (testing "an append made against a ledger that has moved writes nothing"
      (is (= :stale (:reason (commit-command! s "nido/ws" "a3" {:command :append-entry :after 1
                                                                :row (row :note "t3") :content "late"}))))
      (is (= {2 "a note"} (store/entry-contents s "nido/ws" [2]))))
    (testing "the entries table is a cache the events rebuild"
      (jdbc/execute! (:conn s) ["DELETE FROM entries"])
      (is (= #{:entries-differ-from-events} (set (map :problem (store/verify s)))))
      (store/rebuild! s)
      (is (empty? (store/verify s)))
      (is (= {1 "{:format :intent}" 2 "a note"} (store/entry-contents s "nido/ws" [1 2]))))))

(deftest nothing-rewrites-an-entry
  (with-store [s]
    (commit-command! s "nido/ws" "c" {:command :create-workstream :identity identity*})
    (commit-command! s "nido/ws" "a1" {:command :append-entry :after 0 :row (row :note "t") :content "one"})
    (is (thrown? Exception (jdbc/execute! (:conn s) ["INSERT INTO entries(ws,seq,content) VALUES ('nido/ws',1,'two')"])))
    (is (= {1 "one"} (store/entry-contents s "nido/ws" [1])))))

(deftest a-summary-is-kept-with-the-state-it-reads
  (with-store [s]
    (commit-command! s "nido/a" "c-a" {:command :create-workstream
                                        :identity (assoc identity* :title {:text "Alpha" :basis "b"})})
    (commit-command! s "nido/b" "c-b" {:command :create-workstream :identity identity*})
    (commit-command! s "brian/c" "c-c" {:command :create-workstream :identity (assoc identity* :project :brian)})
    (testing "every committed workstream is summarised under the project its key names"
      (is (= #{"nido/a" "nido/b"} (set (keys (store/summaries s "nido")))))
      (is (= "Alpha" (get-in (store/summaries s "nido") ["nido/a" :title])))
      (is (= #{"brian/c"} (set (keys (store/summaries s "brian"))))))
    (testing "only a workstream with an open ask is asking, and asking answers its state"
      (is (empty? (store/asking s "nido")))
      (is (nil? (commit-command! s "nido/a" "stop" {:command :raise-conductor-stop :ask "ask-1"
                                                    :content {:question "Go on?" :explored "e" :recommendation "r" :options ["yes" "no"]}})))
      (is (= ["nido/a"] (keys (store/asking s "nido"))))
      (is (= ["ask-1"] (get-in (store/summaries s "nido") ["nido/a" :asks])))
      (is (= "ask-1" (:id (first (d/awaiting-person (get (store/asking s "nido") "nido/a"))))))
      (is (empty? (store/asking s "brian"))))
    (testing "a closed workstream owes no move, whatever ask is open on it"
      (commit-command! s "nido/a" "close" {:command :close-workstream})
      (is (empty? (store/asking s "nido"))))
    (is (empty? (store/verify s)))
    (testing "a summary that drifted from its state is reported, and a rebuild restores it"
      (jdbc/execute! (:conn s) ["UPDATE summaries SET data = '{}' WHERE ws = 'nido/b'"])
      (is (= [{:ws "nido/b" :problem :summary-differs-from-state}] (store/verify s)))
      (store/rebuild! s)
      (is (empty? (store/verify s))))))

(deftest a-store-without-summaries-is-summarised-when-opened
  (let [path (str (temp-dir) "/core.db")
        s    (store/open path)]
    (commit-command! s "nido/a" "c-a" {:command :create-workstream :identity identity*})
    (jdbc/execute! (:conn s) ["DELETE FROM summaries"])
    (store/close s)
    (let [s (store/open path)]
      (try
        (is (= #{"nido/a"} (set (keys (store/summaries s "nido")))))
        (is (empty? (store/verify s)))
        (finally (store/close s))))))

(def ^:private every-summary-equals-the-fold
  (prop/for-all [commands (gen/vector dt/gen-command 0 40)]
    (with-store [s]
      (doseq [[i c] (map-indexed vector commands)]
        (commit-command! s "nido/ws" (str "k" i) c))
      (let [stored (store/summaries s "nido")]
        (or (empty? (store/workstreams s))
            (= {"nido/ws" (d/summary (d/fold (store/events s "nido/ws")))} stored))))))

(deftest every-command-keeps-its-summary-equal-to-the-fold
  (let [r (tc/quick-check 60 every-summary-equals-the-fold)]
    (is (:pass? r) (pr-str (select-keys r [:shrunk])))))

(deftest a-project-is-read-whole-in-one-pass
  (with-store [s]
    (commit-command! s "nido/a" "c-a" {:command :create-workstream :identity identity*})
    (commit-command! s "nido/a" "a1" {:command :append-entry :after 0 :row (row :closed "t1") :content "{:format :closed :outcome :done}"})
    (commit-command! s "nido/a" "a2" {:command :append-entry :after 1 :row (row :note "t2") :content "after"})
    (commit-command! s "nido/b" "c-b" {:command :create-workstream :identity identity*})
    (commit-command! s "nido/c" "c-c" {:command :create-workstream :identity identity*})
    (commit-command! s "nido/c" "close" {:command :close-workstream})
    (commit-command! s "brian/d" "c-d" {:command :create-workstream :identity (assoc identity* :project :brian)})
    (testing "every workstream of the project, and no other's"
      (let [r (store/project-states s "nido" {})]
        (is (= #{"nido/a" "nido/b" "nido/c"} (set (keys (:states r)))))
        (is (= (store/state s "nido/a") (get-in r [:states "nido/a"])))
        (is (not (contains? r :summaries)))
        (is (not (contains? r :contents)))))
    (testing "open only, read off the summary"
      (is (= #{"nido/a" "nido/b"} (set (keys (:states (store/project-states s "nido" {:open? true})))))))
    (testing "the summaries beside the states"
      (is (= (store/summaries s "nido") (:summaries (store/project-states s "nido" {:summaries? true})))))
    (testing "the newest entry of the named kinds, for those that hold one"
      (is (= {"nido/a" {1 "{:format :closed :outcome :done}"}}
             (:contents (store/project-states s "nido" {:newest-of [:closed :reopened]})))))))

(deftest a-store-whose-units-refuse-finished-is-widened-when-opened
  (let [path (str (temp-dir) "/core.db")]
    ;; A store created before a unit could finish: its units CHECK names no 'finished'.
    (store/close (store/open path))
    (with-open [c (jdbc/get-connection {:dbtype "sqlite" :dbname path})]
      (jdbc/execute! c ["DROP TRIGGER held_unit_runs_no_job"])
      (jdbc/execute! c ["DROP TABLE units"])
      (jdbc/execute! c [(str "CREATE TABLE units(ws TEXT NOT NULL, id TEXT NOT NULL,"
                             " status TEXT NOT NULL CHECK (status IN ('open','merged','retracted')),"
                             " held INTEGER NOT NULL CHECK (held IN (0,1)), PRIMARY KEY (ws, id))")])
      (jdbc/execute! c ["INSERT INTO units(ws,id,status,held) VALUES ('w','u','open',0)"]))
    (let [s (store/open path)]
      (try
        (testing "the rows it held are kept"
          (is (= [{:status "open"}]
                 (jdbc/execute! (:conn s) ["SELECT status FROM units WHERE ws='w' AND id='u'"]
                                {:builder-fn next.jdbc.result-set/as-unqualified-maps}))))
        (testing "a finished unit is now admitted"
          (jdbc/execute! (:conn s) ["INSERT INTO units(ws,id,status,held) VALUES ('w','f','finished',0)"])
          (is (= 2 (count (jdbc/execute! (:conn s) ["SELECT 1 FROM units WHERE ws='w'"])))))
        (testing "the held-unit trigger stands again"
          (is (thrown? Exception
                       (do (jdbc/execute! (:conn s) ["INSERT INTO units(ws,id,status,held) VALUES ('w','h','open',1)"])
                           (jdbc/execute! (:conn s) ["INSERT INTO jobs(ws,id,unit,status) VALUES ('w','t','h','running')"])))))
        (finally (store/close s))))))

(deftest a-record-is-kept-by-stream-and-seq-in-the-commit-that-appends-it
  (with-store [s]
    (let [j "journal:nido/notes"]
      (is (nil? (commit-command! s j "o" {:command :open-journal :journal {:project "nido" :name "notes"}})))
      (is (nil? (commit-command! s j "r1" {:command :append-record :after 0 :record {:kind :note :text "a"}})))
      (is (nil? (commit-command! s j "r2" {:command :append-record :after 1 :record {:kind :plan :text "b"}})))
      (is (nil? (commit-command! s j "r3" {:command :append-record :after 2 :record {:kind :note :text "c"}})))
      (is (= [1 2 3] (map :seq (store/records s j))))
      (is (= ["b" "c"] (map :text (store/records s j {:from 2}))))
      (is (= ["a" "c"] (map :text (store/records s j {:kinds [:note]}))))
      (testing "state counts its records and names each kind's newest"
        (is (= 3 (:record-count (store/state s j))))
        (is (= {:note 3 :plan 2} (:record-newest (store/state s j)))))
      (is (= {j (store/records s j)} (store/prefix-records s "journal:nido/")))
      (is (empty? (store/prefix-records s "journal:brian/")))
      (testing "nothing rewrites a record"
        (is (thrown? Exception (jdbc/execute! (:conn s) ["INSERT INTO records(stream,seq,kind,content) VALUES (?,1,'note','{}')" j]))))
      (is (empty? (store/verify s)))
      (testing "the records table is a cache the events rebuild"
        (jdbc/execute! (:conn s) ["DELETE FROM records"])
        (is (= #{:records-differ-from-events} (set (map :problem (store/verify s)))))
        (store/rebuild! s)
        (is (empty? (store/verify s)))
        (is (= [1 2 3] (map :seq (store/records s j))))))))

(deftest a-store-without-records-rows-is-filled-from-state-when-opened
  (let [path (str (temp-dir) "/core.db")
        s    (store/open path)
        j    "journal:nido/notes"]
    (commit-command! s j "o" {:command :open-journal :journal {:project "nido" :name "notes"}})
    (commit-command! s j "r1" {:command :append-record :after 0 :record {:kind :note :text "a"}})
    (jdbc/execute! (:conn s) ["DELETE FROM records"])
    (store/close s)
    (let [s (store/open path)]
      (try
        (is (= ["a"] (map :text (store/records s j))))
        (is (empty? (store/verify s)))
        (finally (store/close s))))))

(deftest an-event-appended-before-records-carried-a-seq-is-numbered-in-order
  (with-store [s]
    (let [j "journal:nido/old"
          evs [{:event :journal-opened :journal {:project "nido" :name "old"}}
               {:event :record-appended :record {:kind :note :text "a"}}
               {:event :record-appended :record {:kind :note :text "b"}}]
          st  (d/fold evs)]
      (store/commit! s [{:key "old" :ws j :events evs :state st :outcome {:events 3}}])
      (is (= [[1 "a"] [2 "b"]] (map (juxt :seq :text) (store/records s j))))
      (is (= 2 (d/record-count st)))
      (is (empty? (store/verify s))))))

(deftest a-stream-stored-carrying-its-records-is-bounded-when-opened
  ;; A store written before records were kept by (stream, seq): the stream's state and its summary
  ;; carry every record, and the records table holds none. Opened, neither carries them any more,
  ;; so an append no longer re-serializes the stream's whole history.
  (let [path   (str (temp-dir) "/core.db")
        s      (store/open path)
        j      "journal:nido/old"
        recs   [{:kind :note :text "a"} {:kind :plan :text "b"} {:kind :note :text "c"}]
        evs    (into [{:event :journal-opened :journal {:project "nido" :name "old"}}]
                     (map (fn [r] {:event :record-appended :record r})) recs)
        legacy {:journal {:project "nido" :name "old"} :records recs}]
    (store/commit! s [{:key "old" :ws j :events evs :state (d/fold evs) :outcome {:events 4}}])
    (jdbc/execute! (:conn s) ["UPDATE workstreams SET state = ? WHERE ws = ?"
                              (pr-str (merge (dissoc (d/fold evs) :record-count :record-newest) legacy)) j])
    (jdbc/execute! (:conn s) ["UPDATE summaries SET data = ? WHERE ws = ?"
                              (pr-str {:project "nido" :journal (:journal legacy) :records recs
                                       :closed? false :asking? false}) j])
    (jdbc/execute! (:conn s) ["DELETE FROM records"])
    (store/close s)
    (let [s (store/open path)]
      (try
        (let [st (store/state s j)]
          (is (not (contains? st :records)))
          (is (= 3 (:record-count st)))
          (is (= {:note 3 :plan 2} (:record-newest st))))
        (is (not (contains? (#'store/stored-summary (:conn s) (:home s) j) :records)))
        (is (= ["a" "b" "c"] (map :text (store/records s j))))
        (is (empty? (store/verify s)))
        (commit-command! s j "r4" {:command :append-record :after 3 :record {:kind :note :text "d"}})
        (is (not (contains? (store/state s j) :records)) "an append after the upgrade stays bounded")
        (is (= 4 (:record-count (store/state s j))))
        (finally (store/close s))))))

(deftest a-store-carried-into-another-home-names-that-homes-files
  ;; The person's answer: records save home-relative paths when written. A store split or adopt
  ;; carries into another home names the files under the home it is now in, and prose is kept.
  (let [a (temp-dir) b (temp-dir)
        db-a (str a "/core/core.db") db-b (str b "/core/core.db")
        st   (d/fold [{:event :unit-opened :unit "u" :project "p" :goal (str "see " a "/runs/r")}])
        ev   {:event :unit-opened :unit "u" :project "p" :goal (str "see " a "/runs/r")
              :cwd (str a "/sessions/p/s")}]
    (io/make-parents db-a)
    (let [s (store/open db-a)]
      (try (store/commit! s [{:key "k" :ws "p/w" :events [ev] :outcome {:dir (str a "/runs/r")} :state st}])
           (is (= (str a "/sessions/p/s") (:cwd (first (store/events s "p/w")))) "read back under its own home")
           (let [raw (:data (jdbc/execute-one! (:conn s) ["SELECT data FROM events"]
                                               {:builder-fn next.jdbc.result-set/as-unqualified-lower-maps}))]
             (is (re-find #":home-relative \"sessions/p/s\"" raw) "written relative to the home"))
           (finally (store/close s))))
    (io/make-parents db-b)
    (io/copy (io/file db-a) (io/file db-b))
    (let [s (store/open-reader db-b)]
      (try (is (= (str b "/sessions/p/s") (:cwd (first (store/events s "p/w")))) "resolved under the home it is in")
           (is (= {:dir (str b "/runs/r")} (store/command-outcome s "k")))
           (is (= (str "see " a "/runs/r") (:goal (first (store/events s "p/w")))) "a path inside prose is kept as written")
           (finally (store/close s))))))

(deftest a-store-written-before-the-factory-vocabulary-folds-in-todays-names
  ;; history-folds, legacy-names-upcast: events committed under the old names — a turn, its runs,
  ;; a run stream, a review claim's :run-id — fold into Jobs, Attempts and a UnitOfWork with no
  ;; workstream, and the events table is never rewritten.
  (let [path (str (temp-dir) "/core.db")
        legacy [["p/ws" {:event :workstream-created :identity {:project :p :created-at "t"}}]
                ["p/ws" {:event :unit-opened :unit "u" :project "p" :goal "g" :first-turn {:spec {:instructions "go"}}}]
                ["p/ws" {:event :turn-started :turn "t1" :unit nil :spec {:instructions "c"} :hears []}]
                ["p/ws" {:event :turn-asked :turn "t1" :call {:id "c1" :question "Go?"}}]
                ["p/ws" {:event :call-answered :turn "t1" :answer "yes"}]
                ["p/ws" {:event :turn-resumed :turn "t1"}]
                ["p/ws" {:event :turn-stuck :turn "t1" :run 2 :reason :deadline}]
                ["p/ws" {:event :review-claim-taken :claim {:run-id "r9" :kind :diff-review :target nil :lease-until 10}}]
                ["run:p/r1" {:event :run-started :run {:id "r1" :project "p" :goal "g"} :spec {:instructions "x"}}]
                ["loop:p/l1" {:event :loop-opened :loop {:run-id "l1" :project "p" :ws "p/ws" :kind :diff-review}}]]]
    (store/close (store/open path))
    (with-open [c (jdbc/get-connection {:dbtype "sqlite" :dbname path})]
      ;; the projection tables a store of the old vocabulary held, and its events as committed
      (jdbc/execute! c ["CREATE TABLE turns(ws TEXT, id TEXT)"])
      (jdbc/execute! c ["CREATE TABLE ask_binds(ws TEXT, ask TEXT, turn TEXT)"])
      (doseq [[ws e] legacy]
        (jdbc/execute! c ["INSERT INTO events(ws,cmd_key,data) VALUES (?,?,?)" ws "k" (pr-str e)])))
    (let [raw (fn [s] (jdbc/execute! (:conn s) ["SELECT ws, data FROM events ORDER BY pos"]
                                     {:builder-fn next.jdbc.result-set/as-unqualified-maps}))
          s (store/open path)]
      (try
        (testing "the old projection tables are gone, and every stream reads in today's names"
          (is (nil? (jdbc/execute-one! (:conn s) ["SELECT 1 FROM sqlite_master WHERE name = 'turns'"])))
          (let [st (store/state s "p/ws")]
            (is (= {:attempt 2 :reason :deadline} (get-in st [:jobs "t1" :stuck])))
            (is (= 2 (get-in st [:jobs "t1" :attempt])) "a turn's runs are its Job's Attempts")
            (is (= {:spec {:instructions "go"}} (get-in st [:units "u" :first-job])))
            (is (= "r9" (get-in st [:review-claim :loop])))
            (is (nil? (:turns st))))
          (is (= ["loop:p/l1" "p/ws" "work:p/r1"] (store/workstreams s)) "a run stream is a UnitOfWork's")
          (is (= "r1" (get-in (store/state s "work:p/r1") [:unit-of-work :id])))
          (is (= "l1" (get-in (store/state s "loop:p/l1") [:loop :id])))
          (is (= :unit-of-work-started (:event (first (store/events s "work:p/r1"))))))
        (testing "the history is never rewritten"
          (is (= (mapv (fn [[ws e]] {:ws ws :data (pr-str e)}) legacy) (raw s))))
        (testing "a stream keeps its history whole as it goes on under today's key"
          (store/commit! s [{:key "k2" :ws "work:p/r1"
                             :events [{:event :record-appended :record {:kind :note} :seq 1}]
                             :state (d/fold (conj (vec (store/events s "work:p/r1"))
                                                  {:event :record-appended :record {:kind :note} :seq 1}))
                             :outcome {:events 1}}])
          (is (= 2 (count (store/events s "work:p/r1"))))
          (is (= 1 (count (store/records s "work:p/r1")))))
        (is (empty? (store/verify s)))
        (finally (store/close s))))))


(deftest a-store-whose-jobs-count-client-jobs-as-conductors-is-marked-when-opened
  (let [path (str (temp-dir) "/core.db")]
    ;; A store created before client Jobs were told apart: no `client` column, and the index
    ;; refusing a second running Job with no unit.
    (store/close (store/open path))
    (with-open [c (jdbc/get-connection {:dbtype "sqlite" :dbname path})]
      (jdbc/execute! c ["DROP INDEX one_running_conductor_job_v2"])
      (jdbc/execute! c ["DROP INDEX one_active_job_per_unit"])
      (jdbc/execute! c ["DROP TRIGGER held_unit_runs_no_job"])
      (jdbc/execute! c ["DROP TABLE jobs"])
      (jdbc/execute! c [(str "CREATE TABLE jobs(ws TEXT NOT NULL, id TEXT NOT NULL, unit TEXT,"
                             " status TEXT NOT NULL, call_id TEXT, PRIMARY KEY (ws, id))")])
      (jdbc/execute! c ["CREATE UNIQUE INDEX one_running_conductor_job ON jobs(ws) WHERE unit IS NULL AND status = 'running'"])
      (jdbc/execute! c ["INSERT INTO jobs(ws,id,unit,status) VALUES ('w','k',NULL,'running')"]))
    (let [s (store/open path)]
      (try
        (is (= [{:client 0}] (jdbc/execute! (:conn s) ["SELECT client FROM jobs WHERE id='k'"]
                                            {:builder-fn next.jdbc.result-set/as-unqualified-maps}))
            "the rows it held are kept, unflagged")
        (jdbc/execute! (:conn s) ["INSERT INTO jobs(ws,id,unit,status,client) VALUES ('w','c',NULL,'running',1)"])
        (is (thrown? Exception (jdbc/execute! (:conn s) ["INSERT INTO jobs(ws,id,unit,status) VALUES ('w','k2',NULL,'running')"]))
            "a second conductor Job is still refused")
        (finally (store/close s))))))

(deftest every-enclosure-an-attempt-recorded-is-read-live-or-ended
  (with-store [s]
    (let [ws "nido/ws-1"
          owner {:kind :workstream :id ws}
          step! (fn [k c] (let [before (store/state s ws)
                                [state events] (d/step before (assoc c :stream ws))]
                            (store/commit! s [{:key k :ws ws :events (vec events) :state state :outcome {}}])))
          attempt! (fn [k job enc now] (step! k {:command :record-attempt :job job :attempt 1 :enclosure enc
                                                 :bound {:launcher {:pid 1}} :now now}))]
      (step! "c" {:command :create-workstream :identity {:project :nido :created-at "t"}})
      (step! "o1" {:command :open-job :job "a" :type :review-judge :owner owner :budget-ms 60000 :spec {} :now 1000})
      (step! "a1" {:command :admit-job :job "a" :now 1100})
      (attempt! "r1" "a" "enc-a" 1150)
      (step! "o2" {:command :open-job :job "b" :type :land :owner {:kind :job :id "a"} :budget-ms 60000 :spec {} :now 1200})
      (step! "a2" {:command :admit-job :job "b" :now 1300})
      (attempt! "r2" "b" "enc-b" 1350)
      (is (= [{:enclosure "enc-a" :ws ws :job "a" :type :review-judge :owners [owner]}
              {:enclosure "enc-b" :ws ws :job "b" :type :land :owners [{:kind :job :id "a"} owner]}]
             (store/enclosures s 5000 6000))
          "a live Job's, whatever the span: its owner chain as its row will carry it")
      (step! "e1" {:command :record-outcome :job "a" :attempt 1 :outcome :failed :now 2000})
      (is (= #{["enc-a" 2000] ["enc-b" 2000]} (set (map (juxt :enclosure :ended-at) (store/enclosures s 0 3000))))
          "an ended Job's, read from its AccountingRow: its owner's end cancelled the other")
      (is (empty? (store/enclosures s 2001 3000)) "none live, none ended in the span"))))

(deftest the-live-states-are-the-streams-a-job-is-open-on
  (with-store [s]
    (let [step! (fn [ws k c] (let [before (store/state s ws)
                                   [state events] (d/step before (assoc c :stream ws))]
                               (store/commit! s [{:key k :ws ws :events (vec events) :state state :outcome {}}])))
          job!  (fn [ws n] (step! ws (str "c" n) {:command :create-workstream :identity {:project :nido :created-at "t"}})
                  (step! ws (str "o" n) {:command :open-job :job "a" :type :review-judge
                                         :owner {:kind :workstream :id ws} :budget-ms 60000 :spec {} :now 1000}))]
      (job! "nido/ws-waiting" 1)
      (job! "nido/ws-ended" 2)
      (step! "nido/ws-ended" "a2" {:command :admit-job :job "a" :now 1100})
      (step! "nido/ws-ended" "e2" {:command :record-outcome :job "a" :attempt 1 :outcome :failed :now 2000})
      (step! "nido/ws-idle" "c3" {:command :create-workstream :identity {:project :nido :created-at "t"}})
      (let [live (store/live-states s)]
        (is (= #{"nido/ws-waiting"} (set (keys live)))
            "a Job waiting for admission makes its stream live; an ended Job's, or none, does not")
        (is (= :pending (get-in live ["nido/ws-waiting" :state :jobs "a" :machine :state])))
        (is (pos-int? (get-in live ["nido/ws-waiting" :pos])))))))

(deftest every-accounting-row-is-kept-with-the-event-that-carries-it
  (with-store [s]
    (let [ws "nido/ws-1"
          owner {:kind :workstream :id ws}
          step! (fn [k c] (let [before (store/state s ws)
                                [state events] (d/step before (assoc c :stream ws))]
                            (store/commit! s [{:key k :ws ws :events (vec events) :state state :outcome {}}])))]
      (step! "c" {:command :create-workstream :identity {:project :nido :created-at "t"}})
      (step! "o1" {:command :open-job :job "a" :type :review-judge :owner owner :budget-ms 60000 :spec {} :now 1000})
      (step! "o2" {:command :open-job :job "b" :type :review-judge :owner owner :budget-ms 60000 :spec {} :now 1000})
      (step! "a1" {:command :admit-job :job "a" :now 1100})
      (step! "a2" {:command :admit-job :job "b" :now 1100})
      (is (empty? (store/accounting s 0 Long/MAX_VALUE)) "a running Job has no row")
      (step! "e1" {:command :record-outcome :job "a" :attempt 1 :outcome :failed :now 2000
                   :measured {:tokens {"m" {:output 4}}}})
      (let [[row :as rows] (store/accounting s 0 Long/MAX_VALUE)]
        (is (= 1 (count rows)))
        (is (= {:job "a" :type :review-judge :outcome :failed :ws ws :ended-at 2000 :owners [owner]
                :conversations {"a/1" {"m" {:output 4}}}}
               (select-keys row [:job :type :outcome :ws :ended-at :owners :conversations]))))
      (testing "a meter that arrives after the row amends the one row the store keeps"
        (step! "o3" {:command :open-job :job "c" :type :review-judge :owner {:kind :job :id "b"}
                     :budget-ms 60000 :spec {} :now 1200})
        (step! "a3" {:command :admit-job :job "c" :now 1300})
        (step! "e2" {:command :record-outcome :job "b" :attempt 1 :outcome :failed :now 2500})
        (let [c-row #(first (filter (fn [r] (= "c" (:job r))) (store/accounting s 0 Long/MAX_VALUE)))]
          (is (= {} (:conversations (c-row))) "its owner's end cancelled it, its process still running")
          (step! "x1" {:command :record-outcome :job "c" :attempt 1 :outcome :failed :now 3000
                       :measured {:conversation "conv-c" :tokens {"m" {:input 7}}}})
          (is (= {"conv-c" {"m" {:input 7}}} (:conversations (c-row))))
          (is (= 3 (count (store/accounting s 0 Long/MAX_VALUE))) "still one row per Job")))
      (is (empty? (store/accounting s 2001 2500)) "read by when it ended")
      (is (empty? (store/accounting s 0 Long/MAX_VALUE "fukan/")) "and by its stream's key")
      (testing "two client Jobs ran in one stream beside each other"
        (is (= :failed (get-in (store/state s ws) [:jobs "b" :status])))))))
