(ns nido.core.derivation-test
  "The readings' engine beside a real writer over a store of its own: it holds what the store serves,
   gets in nobody's way, and comes back from whatever ends it."
  (:require [babashka.fs :as fs]
            [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [nido.core.answers :as answers]
            [nido.core.aspects]
            [nido.core.code-key :as code-key]
            [nido.core.derivation :as derivation]
            [nido.core.derived :as derived]
            [nido.core.fold :as fold]
            [nido.core.policy :as policy]
            [nido.core.release :as release]
            [nido.core.store :as store]
            [nido.core.streams :as streams]
            [nido.core.vocab :as vocab]
            [nido.core.writer :as writer]
            [nido.coordinator.reading.entry :as entry]
            [nido.coordinator.report :as report]
            [nido.libraries.murmur.blob :as blob]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.guard :as guard]
            [nido.libraries.murmur.parse :as parse]
            [nido.libraries.murmur.serve :as serve]
            [nido.platform.clutch :as clutch]
            [nido.platform.jj :as jj])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)
           (java.sql DriverManager SQLException)))

(def ^:private code (delay (code-key/of-tree (System/getProperty "user.dir"))))

(def ^:private domain-edited
  "The code keys once the core's domain was edited: its own moves, and that of all that reaches it."
  (delay (let [root (System/getProperty "user.dir")]
           (code-key/code-keys (update (code-key/sources root "libraries" "resources" "src") 'nido.core.domain str "\n(def edited 1)\n")
                               (code-key/pins root)))))

(defn- stores
  "The names of the stores under `home` whose files start with `prefix`."
  [home prefix]
  (into #{} (filter #(re-matches #".*\.db" %)) (filter #(.startsWith ^String % prefix) (.list (io/file home "core" "readings")))))

(defn- temp-home [] (str (Files/createTempDirectory "nido-derivation-" (make-array FileAttribute 0))))

(defn- eventually
  "Whether `f` answers truthy within `ms`: what it answered, or nil."
  ([f] (eventually f 20000))
  ([f ms]
   (let [until (+ (System/currentTimeMillis) ms)]
     (loop [] (or (f) (when (< (System/currentTimeMillis) until) (Thread/sleep 10) (recur)))))))

(defn- bounds
  "The policy table with the derivation's bounds `m` over its own."
  [m]
  (update policy/table :derivation merge {:status-ms 20 :retry {:base-ms 50 :max-ms 200 :max-doublings 2}} m))

(defn- with-core
  "Call `(f {:store :submit! :start! :derivation})` over a new home: `submit!` a command on a stream
   and answer its outcome, `start!` a derivation the writer then tells of every commit, in the place
   of the one before."
  [m f]
  (with-redefs [policy/table (bounds m)]
    (let [home (temp-home)
          s (store/open (str (io/file home "core" "core.db")))
          current (atom nil)
          w (writer/start s {:publish (fn [cs] (some-> @current (derivation/changed! cs)))})
          n (atom 0)
          submit! (fn [ws command]
                    (deref (writer/submit! w {:key (str "k" (swap! n inc)) :ws ws :command command}) 10000 ::no-answer))
          stop! #(when-let [x @current] (reset! current nil) (derivation/stop! x))]
      (try
        (f {:home home :store s :submit! submit! :derivation current :stop! stop!
            :start! (fn start!
                      ([] (start! @code))
                      ([keys]
                       ;; what the one before said is none of this one's
                       (io/delete-file (io/file home "core" "derivation.edn") true)
                       (reset! current (derivation/start {:home home :code (fn [] keys) :commits (:commit-times w)}))))})
        (finally (stop!) (writer/stop! w) (store/close s))))))

(def ^:private spec {:executor :fake :instructions "do the thing"})

(defn- commits!
  "Commit `rounds` rounds of what every kind of stream records, on streams of their own."
  [submit! tag rounds]
  (doseq [i (range rounds)
          :let [ws (str "nido/ws-" tag i)]
          [stream command] [[ws {:command :open-unit :unit "u" :project "nido" :goal "g"}]
                            [ws {:command :post-notice :notice "n" :text "Something happened."}]
                            [(str "journal:nido/" tag i) {:command :open-journal :journal {:project "nido" :name (str tag i)}}]
                            [(str "journal:nido/" tag i) {:command :append-record :record {:kind :landing :commit "c1"} :after 0}]
                            [(str "work:nido/" tag i) {:command :start-unit-of-work :spec spec
                                                       :unit-of-work {:id (str tag i) :project "nido" :trigger "t" :goal "g"
                                                                      :limits {:budget-ms 1000}}}]
                            [ws {:command :retract-unit-goal :unit "u"}]
                            [ws {:command :close-workstream}]]
          :let [o (submit! stream command)]]
    (when-not (:events o) (throw (ex-info "a command was not admitted" {:command command :outcome o})))))

(defn- disagreeing
  "The streams of the store `s` whose state the derivation `x` does not hold as the store serves it,
   those the vocabulary does not admit being streams it must not hold. Paths are none in these logs."
  [s x]
  (binding [fold/*fetch* (fn [dig] (throw (ex-info "nothing is fetched by a read" {:digest dig})))]
    (let [e (:engine @(:life x))
          heads (:ok (derivation/read-rel x :ws-state {:part :head}))]
      (vec (for [ws (store/workstreams s)
                 :let [held (contains? heads [ws :head])]
                 :when (if (streams/read? ws)
                         (not (and held (= (store/state s ws)
                                           (fold/state (engine/fold-accumulator (engine/value e) :ws-state [ws])))))
                         held)]
             ws)))))

(defn- caught-up? [{:keys [home store]}]
  (let [st (derivation/status home)] (and (= :running (:state st)) (= (store/position store) (:position st)))))

(deftest it-holds-what-the-store-serves-and-after-a-restart
  (with-core {:batch 7}
    (fn [{:keys [store submit! start! stop! derivation] :as c}]
      (commits! submit! "a" 6)
      (submit! streams/operator-stream {:command :open-operator :operator {:id streams/operator-stream}})
      (start!)
      (is (eventually #(caught-up? c)) "it folds the log it finds")
      (is (= [] (disagreeing store @derivation)))
      (commits! submit! "b" 4)
      (is (eventually #(caught-up? c)) "and follows what is committed")
      (is (= [] (disagreeing store @derivation)))
      (stop!)
      (commits! submit! "c" 3)
      (start!)
      (is (eventually #(caught-up? c)))
      (is (= [] (disagreeing store @derivation)) "and after a restart, with commits it was not told of"))))

(deftest it-steps-every-commit-and-folds-none-together
  ;; a batch sees no key a commit in the middle of it named: under an admission only steps read it
  (with-core {:batch 3}
    (fn [{:keys [store submit! start! stop! derivation] :as c}]
      (let [together (atom 0) apply-one @#'engine/apply-one]
        (with-redefs-fn {#'engine/apply-one (fn [e v tx] (when (:txs tx) (swap! together inc)) (apply-one e v tx))}
          (fn []
            (commits! submit! "a" 3)
            (start!)
            (is (eventually #(caught-up? c)) "a log it finds, into an empty store")
            (commits! submit! "b" 2)
            (is (eventually #(caught-up? c)) "what is committed while it runs")
            (stop!)
            (commits! submit! "c" 3)
            (start!)
            (is (eventually #(caught-up? c)) "and the log after its store's cut")
            (is (= 0 @together))
            (is (= [] (disagreeing store @derivation)))))))))

(deftest a-commit-and-a-read-wait-for-nothing-it-does
  (with-core {}
    (fn [{:keys [store submit! start! derivation] :as c}]
      (start!)
      (is (eventually #(caught-up? c)))
      (let [e (:engine @(:life @derivation)) held (promise) let-go (promise)
            holder (future (locking (:lock e) (deliver held true) @let-go))]
        @held
        (try
          (let [t (System/nanoTime)]
            (commits! submit! "a" 5)
            (is (= "g" (get-in (store/state store "nido/ws-a4") [:units "u" :goal])) "the store serves them")
            (is (> 10000 (/ (- (System/nanoTime) t) 1e6))))
          (is (> (store/position store) (:position (derivation/status (:home c)))) "while the engine is held")
          (finally (deliver let-go true) @holder))
        (is (eventually #(caught-up? c)))
        (is (= [] (disagreeing store @derivation)))))))

(deftest a-core-serves-though-the-derivation-cannot-start
  (testing "one that never gets anywhere is started at once all the same, and commits go on"
    (with-core {}
      (fn [{:keys [home submit!]}]
        (let [x (derivation/start {:home home :code (fn [] @(promise))})]
          (commits! submit! "a" 1)
          (derivation/changed! x [{:pos 7}])
          (is (nil? @(:life x)))
          (is (= :unavailable (get-in (derivation/read-rel x :ws-state {}) [:failed :rule])) "a read is answered so")
          (reset! (:stopping x) true)
          (binding [*err* (java.io.StringWriter.)] (.interrupt ^Thread @(:thread x)) (.join ^Thread @(:thread x)))))))
  (testing "one that throws is none"
    (with-redefs [derivation/start (fn [_] (throw (Error. "no engine")))]
      (is (nil? (binding [*err* (java.io.StringWriter.)] (@#'release/start-derivation! {:home (temp-home)} {} "m1")))))))

(deftest a-failure-stops-nothing-and-it-starts-again
  (with-core {}
    (fn [{:keys [home store submit! start! derivation] :as c}]
      (let [step! engine/step! failing (atom true)]
        (with-redefs [engine/step! (fn [& args]
                                     (if @failing {:failed {:pos 3 :rel :ws-state :rule :threw :why "on purpose"} :applied []}
                                         (apply step! args)))]
          (binding [*err* (java.io.StringWriter.)]
            (start!)
            (commits! submit! "a" 2)
            (is (eventually #(< 2 (get-in (derivation/status home) [:failure :in-a-row] 0))) "it tries again, and says so")
            (is (re-find #"on purpose" (get-in (derivation/status home) [:failure :why])))
            (commits! submit! "b" 1)
            (reset! failing false)
            (is (eventually #(caught-up? c)))
            (is (= [] (disagreeing store @derivation)))))))))

(deftest a-store-that-cannot-be-read-is-made-again
  (with-core {:flush-ms 50}
    (fn [{:keys [home store submit! start! stop! derivation] :as c}]
      (commits! submit! "a" 3)
      (start!)
      (is (eventually #(caught-up? c)))
      (stop!)
      (doseq [^java.io.File f (.listFiles (io/file home "core" "readings"))]
        (if (.endsWith (.getName f) ".db") (spit f (apply str (repeat 9000 "not a database "))) (.delete f)))
      (spit (io/file home "core" "readings" "groups-0.db") "an older format")
      (binding [*err* (java.io.StringWriter.)]
        (start!)
        (is (eventually #(and (caught-up? c) (some? @(:life @derivation))))))
      (is (= 0 (:from (derivation/status home))) "from the log's start")
      (is (= [] (disagreeing store @derivation)))
      (is (eventually #(not (.exists (io/file home "core" "readings" "groups-0.db")))) "a store of another format is gone"))))

(deftest a-release-put-back-serves-and-makes-its-data-again-where-that-was-deleted
  ;; an upgrade starts the release before it again whether or not that one's data still stands
  (with-core {:flush-ms 50}
    (fn [{:keys [home store submit! start! stop! derivation] :as c}]
      (let [dir    (io/file home "core" "readings")
            stores #(set (filter (fn [n] (.endsWith ^String n ".db")) (.list dir)))]
        (commits! submit! "a" 3)
        (start!)
        (is (eventually #(and (caught-up? c) (= (store/position store) (:flushed (derivation/status home))))))
        (stop!)
        (let [had (stores)]
          (is (seq had))
          (doseq [n had]
            (release/forget-readings! {:core (str (io/file home "core")) :home home} (subs n 0 (- (count n) 3))))
          (is (= #{} (stores)) "its data is gone")
          (start!)
          (commits! submit! "b" 1)
          (is (= "g" (get-in (store/state store "nido/ws-b0") [:units "u" :goal])) "it serves what is asked meanwhile")
          (is (eventually #(caught-up? c)))
          (is (= [0 :running] ((juxt :from :state) (derivation/status home))) "from the log's start")
          (is (= [] (disagreeing store @derivation)))
          (is (eventually #(= had (stores))) "the same data stands again"))))))

(deftest a-store-holding-a-group-that-does-not-read-back-is-made-again
  (with-core {:flush-ms 50}
    (fn [{:keys [home store submit! start! stop! derivation] :as c}]
      (commits! submit! "a" 3)
      (start!)
      (is (eventually #(and (caught-up? c) (= (store/position store) (:flushed (derivation/status home))))))
      (is (contains? (get-in (engine/value (:engine @(:life @derivation))) [:state :evicted]) "nido/ws-a1")
          "a closed workstream is away in the store")
      (stop!)
      (let [db (first (filter #(re-matches #"groups-.*\.db" (.getName ^java.io.File %))
                              (.listFiles (io/file home "core" "readings"))))]
        (with-open [conn (java.sql.DriverManager/getConnection (str "jdbc:sqlite:" db))
                    st (.createStatement conn)]
          (is (pos? (.executeUpdate st "UPDATE murmur_group SET state = '{:cut' WHERE owner = '\"nido/ws-a1\"'")))))
      (binding [*err* (java.io.StringWriter.)]
        (start!)
        (is (eventually #(caught-up? c)))
        (is (pos? (:from (derivation/status home))) "the cut restores, the group unread")
        (is (nil? (:failure (derivation/status home))))
        (is (:events (submit! "nido/ws-a1" {:command :reopen-workstream})))
        (is (eventually #(some? (:failure (derivation/status home)))) "the step that needs it fails")
        (is (eventually #(and (caught-up? c) (= 0 (:from (derivation/status home)))))
            "and the log is folded from its start")
        (is (= [] (disagreeing store @derivation)))))))

(deftest a-failure-is-told-before-the-store-is-looked-through
  (with-core {}
    (fn [{:keys [home submit! start!]}]
      (commits! submit! "a" 1)
      (let [looking (promise) go-on (promise)]
        (with-redefs-fn {#'engine/step! (fn [& _] {:failed {:pos 1 :rel :ws-state :rule :threw :why "on purpose"} :applied []})
                         #'derivation/read-through! (fn [_ _] (deliver looking true) @go-on nil)}
          (fn []
            (binding [*err* (java.io.StringWriter.)]
              (start!)
              (is (deref looking 20000 false))
              (is (= :failed (:state (derivation/status home))))
              (is (re-find #"on purpose" (str (get-in (derivation/status home) [:failure :why]))))
              (deliver go-on true))))))))

(deftest a-store-is-looked-through-once-until-it-is-written-to
  (with-core {:flush-ms 50}
    (fn [{:keys [home store submit! start!] :as c}]
      (let [step! engine/step! read! @#'derivation/read-through! failing (atom false) looks (atom 0)
            flushed? #(and (caught-up? c) (= (store/position store) (:flushed (derivation/status home))))
            fails!   (fn []
                       (reset! failing true)
                       (commits! submit! (str (gensym "f")) 1)
                       (let [from (System/currentTimeMillis)]
                         (is (eventually #(let [{:keys [at in-a-row]} (:failure (derivation/status home))]
                                            (and at (< from at) (< 3 in-a-row)))))))]
        (with-redefs-fn {#'engine/step! (fn [& args]
                                          (if @failing {:failed {:pos 3 :rel :ws-state :rule :threw :why "on purpose"} :applied []}
                                              (apply step! args)))
                         #'derivation/read-through! (fn [d file] (swap! looks inc) (read! d file))}
          (fn []
            (binding [*err* (java.io.StringWriter.)]
              (commits! submit! "a" 2)
              (start!)
              (is (eventually flushed?))
              (fails!)
              (is (= 1 @looks) "however often it fails over it")
              (reset! failing false)
              (is (eventually flushed?))
              (fails!)
              (is (= 2 @looks) "and once more after it was written to"))))))))

(deftest a-kill-costs-what-was-stepped-since-the-last-flush
  (with-core {:batch 5 :flush-positions 10 :flush-ms 3600000}
    (fn [{:keys [home store submit! start! stop! derivation] :as c}]
      (commits! submit! "a" 6)
      (start!)
      (is (eventually #(caught-up? c)))
      (let [{:keys [position flushed]} (derivation/status home)]
        (is (< (- position 10) flushed position) "a long fold is flushed every so many positions")
        ;; as a kill does, a stop writes nothing
        (stop!)
        (start!)
        (is (eventually #(and (caught-up? c) (not= 0 (:from (derivation/status home))))))
        (is (= flushed (:from (derivation/status home))))
        (is (= [] (disagreeing store @derivation)))))))

(deftest a-step-at-the-log-s-end-is-flushed-in-time
  (with-core {:flush-ms 100}
    (fn [{:keys [home submit! start!] :as c}]
      (start!)
      (is (eventually #(caught-up? c)))
      (commits! submit! "a" 1)
      (is (eventually #(= 7 (:flushed (derivation/status home))))))))

(deftest memory-over-budget-halts-it-and-not-the-core
  (with-core {:hard-mb 1 :soft-mb 100000 :guard-ms 20}
    (fn [{:keys [home store submit! start! derivation] :as c}]
     (let [emptied (atom 0) empty! parse/empty!]
      (with-redefs [parse/empty! (fn [svc] (swap! emptied inc) (empty! svc))]
      (binding [*err* (java.io.StringWriter.)]
        (commits! submit! "a" 2)
        (start!)
        (is (eventually #(some? @(:life @derivation))))
        (is (eventually #(do (System/gc) (pos? (:halts (derivation/status home) 0)))) "the old generation holds more than 1 MB")
        (is (pos? @emptied) "the parses it held are dropped with the rest")
        (commits! submit! "b" 2)
        (is (eventually #(and (caught-up? c) (empty? (disagreeing store @derivation))) 60000)
            "once a collection leaves less than the soft budget it goes on")))))))

(defn- kept-rows
  "Every group the derivations' one store under `home` keeps, by relation and key, as written. Left
   out is what the engine notes of a key's leaving memory, which no reading answers from."
  [home]
  (let [[store & more] (stores home "groups-")]
    (assert (and store (empty? more)))
    (with-open [c (java.sql.DriverManager/getConnection (str "jdbc:sqlite:" (io/file home "core" "readings" store)))
                st (.createStatement c)
                rs (.executeQuery st "SELECT rel, gkey, owner, state FROM murmur_group WHERE rel <> ':murmur/moved'")]
      (loop [m {}]
        (if (.next rs)
          (recur (assoc m [(.getString rs 1) (.getString rs 2)] [(.getString rs 3) (.getString rs 4)]))
          m)))))

(deftest a-fold-over-the-soft-budget-goes-on-and-keeps-the-same-rows
  (with-core {:batch 5 :flush-ms 20 :soft-mb 100000}
    (fn [{:keys [home store submit! start! stop! derivation] :as c}]
      (let [kept? #(and (caught-up? c) (= (store/position store) (:flushed (derivation/status home))))
            softened (atom []) soften! guard/soften!]
        (commits! submit! "a" 8)
        (start!)
        (is (eventually kept?))
        (stop!)
        (let [without (kept-rows home)]
          (with-redefs [policy/table (assoc-in policy/table [:derivation :soft-mb] 0)
                        guard/soften! (fn [g]
                                        (let [r (soften! g)]
                                          (swap! softened conj [(:evicted r) (get-in (engine/value (:engine g)) [:state :pos])])
                                          r))]
            ;; the budget is read against what a collection left
            (System/gc)
            ;; definitions that moved: the log is folded again from its start
            (start! @domain-edited)
            (is (eventually kept?))
            (is (= 0 (:from (derivation/status home))))
            (is (some (fn [[evicted pos]] (and (pos? evicted) (< pos (store/position store)))) @softened)
                "streams left memory before the fold was at the log's end")
            (is (= [] (disagreeing store @derivation)))
            (stop!))
          (is (seq without))
          (is (= without (kept-rows home))))))))

(deftest a-commit-is-late-from-when-it-was-made
  (let [at (atom 0) d (#'derivation/derivation-of {:home (temp-home) :code (constantly {})})
        commit! (fn [t pos] (reset! at t) (derivation/changed! d [{:pos pos}]))
        stepped! (fn [t pos] (reset! at t) (#'derivation/await-step! d pos))
        late #(#'derivation/overdue d)]
    (with-redefs [derivation/now-ms (fn ^long [] (long @at)) policy/table (assoc-in policy/table [:follower :behind-ms] 100)]
      (testing "one made while a batch without it runs is late by its own time, not from that batch's end"
        (commit! 0 5) (commit! 20 6) (commit! 90 7)
        (reset! at 110)
        (is (= {:state :behind :since 0 :pos 5} (late)))
        (stepped! 115 5)
        (is (nil? (late)))
        (reset! at 125)
        (is (= {:state :behind :since 20 :pos 6} (late)))
        (reset! at 200)
        (is (= {:state :behind :since 20 :pos 7} (late)) "current again only once every late one is in"))
      (testing "one it was told of by no writer counts from when it was found"
        (stepped! 200 7)
        (is (nil? (late)))
        (.set ^java.util.concurrent.atomic.AtomicLong (:committed d) 9)
        (stepped! 300 7) (reset! at 401)
        (is (= {:state :behind :since 300 :pos 9} (late)))
        (stepped! 401 9))
      (testing "however many wait, what is kept is bounded, and none is said to be younger than it is"
        (doseq [n (range 1 5001)] (commit! (+ 1000 n) (+ 9 n)))
        (is (<= (count @(:waiting d)) @#'derivation/most-noted))
        (doseq [stepped [9 10 700 3000 4990]]
          (stepped! 7000 stepped)
          (is (<= (:since (late)) (+ 1000 (- (inc stepped) 9))) (str stepped)))
        (stepped! 7000 5009)
        (is (nil? (late)))))))

(deftest it-tells-how-far-behind-it-is-while-it-steps-nothing
  (testing "halted for memory"
    (with-core {:guard-ms 600000}
      (fn [{:keys [home submit! start!]}]
        (with-redefs [guard/tick! (constantly :halted)]
          (start!)
          (is (eventually #(= :halted (:state (derivation/status home)))))
          (is (= 0 (:lag (derivation/status home))))
          (commits! submit! "a" 1)
          (is (eventually #(= 7 (:lag (derivation/status home)))))
          (is (= :halted (:state (derivation/status home))))))))
  (testing "waiting to start again after a failure"
    (with-core {:retry {:base-ms 600000 :max-ms 600000 :max-doublings 1}}
      (fn [{:keys [home submit! start!]}]
        (with-redefs [engine/step! (fn [& _] {:failed {:pos 1 :rel :ws-state :rule :threw :why "on purpose"} :applied []})]
          (binding [*err* (java.io.StringWriter.)]
            (start!)
            (is (eventually #(= :failed (:state (derivation/status home)))))
            (commits! submit! "a" 1)
            (is (eventually #(= 7 (:lag (derivation/status home)))))
            (is (= 1 (get-in (derivation/status home) [:failure :in-a-row])))))))))

(deftest a-relation-reading-an-entry-undeclared-is-told
  (with-redefs [derived/entry-readers []]
    (with-core {}
      (fn [{:keys [home submit! start!] :as c}]
        (submit! "nido/ws-a" {:command :create-workstream :identity {:project :nido :created-at "2026-01-01T00:00:00Z"}})
        (submit! "nido/ws-a" {:command :append-entry :after 0 :row {:kind :closed :at "2026-01-01T00:00:00Z" :ext "edn"}
                              :content (pr-str {:format :closed :outcome :done :by :nido})})
        (start!)
        (is (eventually #(caught-up? c)))
        (is (eventually #(pos? (get-in (derivation/status home) [:undeclared :ws-closure] 0)))
            "a relation that read an entry without being declared to is named where the core's status is read")))))

(deftest another-process-on-the-parses-file-ends-nothing
  (with-core {}
    (fn [{:keys [home store submit! start! derivation] :as c}]
      (submit! "nido/ws-a" {:command :create-workstream :identity {:project :nido :created-at "2026-01-01T00:00:00Z"}})
      (start!)
      (is (eventually #(caught-up? c)))
      (let [life @(:life @derivation)]
        (with-open [other (java.sql.DriverManager/getConnection
                           (str "jdbc:sqlite:" (io/file home "core" "readings" (first (stores home "parses-")))))
                    st (.createStatement other)]
          (.execute st "BEGIN IMMEDIATE")
          (submit! "nido/ws-a" {:command :append-entry :after 0 :row {:kind :closed :at "2026-01-01T00:00:00Z" :ext "edn"}
                                :content (pr-str {:format :closed :outcome :done :by :nido})})
          (is (eventually #(caught-up? c) 60000) "it steps past an entry whose parse it cannot keep")
          (is (eventually #(pos? (:parses-not-kept (derivation/status home) 0))) "and says so")
          (.execute st "ROLLBACK"))
        (is (identical? life @(:life @derivation)) "in the same life")
        (is (nil? (:failure (derivation/status home))))
        (is (= [] (disagreeing store @derivation)))))))

(deftest an-idle-derivation-does-nothing
  (with-core {:flush-ms 50 :guard-ms 20}
    (fn [{:keys [home submit! start!] :as c}]
      (commits! submit! "a" 1)
      (start!)
      (is (eventually #(and (caught-up? c) (= 7 (:flushed (derivation/status home))))))
      (Thread/sleep 300)
      (let [said (derivation/status home)]
        (is (= 0 (:lag said)))
        (is (every? #(number? (get-in said %)) [[:pid] [:step-ms :p99-ms] [:cpu-ms] [:store-bytes] [:caught-up-s]]))
        (is (= 7 (get-in said [:commit-ms :n])) "every commit of the writer is counted")
        (is (nil? (:undeclared said)) "no relation read an entry it is not declared to")
        (let [looks (atom 0) tick! guard/tick!]
          (with-redefs [guard/tick! (fn [g] (swap! looks inc) (tick! g))]
            (Thread/sleep 500)
            (is (= 0 @looks) "its thread blocks")
            (is (= said (derivation/status home)))
            (commits! submit! "b" 1)
            (is (eventually #(caught-up? c)) "until there is something to follow")
            (is (pos? @looks))))))))

;; ── a relation that reads entries, and what its rows were made under ─────────

(def ^:private computed-on "The threads `answered` ran on." (atom #{}))

(defn answered
  "What each answer to a blocker on a stream says: its entries, parsed."
  [_ {:keys [entries]}]
  (swap! computed-on conj (.getName (Thread/currentThread)))
  (for [{:keys [ws seq kind content]} (vals entries) :when (= :blocker-answered kind)]
    {:ws ws :seq seq :says (:summary (entry/parsed kind content))}))

(def ^:private with-answers
  (assoc-in vocab/declaration [:derived :answered]
            {:group [:ws] :key [:ws :seq] :fn `answered :reads {:entries {:rel :ledger-entry :bounded 100}}}))

(defn- keyed
  "The code keys with `answered`'s own at `a` and, given one, the parser's at `p`."
  ([a] (assoc @code 'nido.core.derivation-test a))
  ([a p] (assoc (keyed a) 'nido.coordinator.reading.entry p)))

(defn- with-answered-core
  "`with-core` with `answered` declared, one stream holding an answer that names a file of the home,
   and `:parsed`, how many entries the read contract was asked for."
  [f]
  (with-core {:flush-ms 50}
    (fn [{:keys [home submit!] :as c}]
      (let [parsed (atom 0) parse-event report/parse-event says (str home "/runs/r1")]
        (with-redefs [vocab/declaration with-answers
                      derived/entry-readers (conj derived/entry-readers :answered)
                      report/parse-event (fn [kind r] (swap! parsed inc) (parse-event kind r))]
          (doseq [command [{:command :create-workstream :identity {:project :nido :external-refs [] :created-at "2026-12-01T00:00:00Z"}}
                           {:command :append-entry :after 0 :row {:kind :blocker-answered :at "t" :ext "edn"}
                            :content (pr-str {:format :blocker-answered :blocker-seq 1 :session nil :summary says})}]
                  :let [o (submit! "nido/ws-a" command)]]
            (when-not (:events o) (throw (ex-info (str "a command was not admitted: " o) {:command command}))))
          (reset! parsed 0)
          (f (assoc c :parsed parsed :says says)))))))

(defn- says-of [x] (into {} (map (fn [[k r]] [k (:says r)])) (:ok (derivation/read-rel x :answered {:ws "nido/ws-a"}))))

(defn- all-kept?
  "Whether it is at the log's end with everything written."
  [{:keys [home] :as c}]
  (and (caught-up? c) (let [st (derivation/status home)] (= (:position st) (:flushed st (:from st))))))

(deftest a-row-a-read-computes-is-the-row-a-step-would
  (with-answered-core
    (fn [{:keys [home submit! start! stop! derivation says] :as c}]
      (submit! "nido/ws-a" {:command :close-workstream})
      (start! (keyed "one"))
      (is (eventually #(and (all-kept? c) (= 1 (:evicted (derivation/status home))))) "the closed stream left memory")
      (is (= {["nido/ws-a" 1] says} (says-of @derivation)) "its path is the one under this home")
      (stop!)
      ;; its relation defined anew over the store there is, a stream away is computed again by whoever
      ;; first reads it
      (with-redefs-fn {#'derivation/file-names (constantly {:groups (first (stores home "groups-")) :parses (first (stores home "parses-"))})}
        (fn []
          (start! (keyed "two"))
          (is (eventually #(caught-up? c)))
          (reset! computed-on #{})
          (is (= {["nido/ws-a" 1] says} @(future (says-of @derivation))))
          (is (seq @computed-on))
          (is (not (contains? @computed-on "nido-core-derivation")) "the reader's own thread computed it")
          (stop!))))))

;; ── what the readings read of a state ────────────────────────────────────────

(deftest what-is-read-of-a-state-is-what-the-core-answers-of-the-one-the-store-serves
  (with-core {:flush-ms 50}
    (fn [{:keys [home store submit! start! stop! derivation] :as c}]
      (let [cwd  (str home "/wt/u")
            rows (fn [rel] (vals (:ok (derivation/read-rel @derivation rel {:ws "nido/ws-a"}))))
            same (fn []
                   (let [st (store/state store "nido/ws-a")]
                     (is (= [(answers/units st)] (map :units (rows :ws-units))))
                     (is (= [(answers/unit-sessions st)] (map :sessions (rows :ws-sessions))))
                     (is (= [(dissoc (answers/of st) :state)] (map #(dissoc (:core %) :state) (rows :ws-core))))
                     (is (= [(get-in st [:units "u" :session])]
                            (map #(get-in % [:core :state :units "u" :session]) (rows :ws-core))))
                     (is (= [(:identity st)] (map :identity (rows :ws-record))))))]
        (doseq [command [{:command :create-workstream :identity {:project :nido :external-refs [] :created-at "2026-12-01T00:00:00Z"}}
                         {:command :open-unit :unit "u" :project "nido" :goal "g"}
                         {:command :record-provision-outcome :unit "u" :attempt "a" :want :up :outcome :done
                          :cwd cwd :writable [cwd home "/elsewhere"]}]
                :let [o (submit! "nido/ws-a" command)]]
          (when-not (:events o) (throw (ex-info (str "a command was not admitted: " o) {:command command}))))
        (start!)
        (is (eventually #(all-kept? c)))
        (same)
        (is (= [{:name "u" :cwd cwd}] (map #(select-keys % [:name :cwd]) (:sessions (first (rows :ws-sessions)))))
            "a session's directory is the one under this home")
        (stop!)
        (start!)
        (is (eventually #(all-kept? c)))
        (same)))))

(deftest only-a-store-made-under-the-same-homes-is-gone-on-from
  (with-core {:flush-ms 50}
    (fn [{:keys [home store submit! start! stop! derivation] :as c}]
      (let [from! (fn [origins & [keys]]
                    (with-redefs [clutch/rehoming (constantly {:rehome identity :origins origins})]
                      (stop!)
                      (start! (or keys @code))
                      (is (eventually #(all-kept? c)))
                      (is (= [] (disagreeing store @derivation)))
                      (:from (derivation/status home))))]
        (commits! submit! "a" 2)
        (is (= 0 (from! ["/m"])))
        (is (= 14 (from! ["/m"])) "the same homes: gone on from")
        (testing "another release's directory changes nothing"
          (let [release (temp-home)]
            (doseq [d ["src" "resources" "libraries"]
                    ^java.io.File f (file-seq (io/file (System/getProperty "user.dir") d)) :when (.isFile f)
                    :let [to (io/file release (subs (str f) (inc (count (System/getProperty "user.dir")))))]]
              (io/make-parents to) (io/copy f to))
            (doseq [f ["deps.edn" "bb.edn"]] (io/copy (io/file (System/getProperty "user.dir") f) (io/file release f)))
            (is (= 14 (from! ["/m"] (code-key/of-tree release))))))
        (is (= 0 (from! ["/m" "/m/homes/other"])) "another home its records can have come from")
        (is (= 2 (count (stores home ""))) "one store and its parses are all that is kept")
        (testing "a store carried into another home"
          (stop!)
          (let [there (temp-home)]
            (doseq [^java.io.File f (file-seq (io/file home "core")) :when (and (.isFile f) (not= "derivation.edn" (.getName f)))
                    :let [to (io/file there (subs (str f) (inc (count home))))]]
              (io/make-parents to) (io/copy f to))
            (with-redefs [clutch/rehoming (constantly {:rehome identity :origins ["/m" "/m/homes/other"]})]
              (let [x (derivation/start {:home there :code (fn [] @code)})]
                (is (eventually #(= 14 (:position (derivation/status there)))))
                (is (= 0 (:from (derivation/status there))))
                (derivation/stop! x)))))))))

(deftest what-an-import-moved-is-read-where-it-lies-now
  ;; a blob is kept as written, in the blobs' directory by this release and in the log's own database
  ;; by a later one: whoever reads it reads it through the moves (`store/relocation`)
  (with-core {:flush-ms 50}
    (fn [{:keys [home store submit! start! stop! derivation] :as c}]
      (let [old "/Users/p/Code/brian" new "/nido/code/brian"
            blobs (io/file home "core" "blobs")
            db    (str "jdbc:sqlite:" (io/file home "core" "murmur.db"))
            question {:question (str "Keep " old "/asked?") :explored "Looked at it." :recommendation "Yes"
                      :options [{:option "Yes" :consequence "It stays."} {:option "No" :consequence "It goes."}]}
            named (fn [] (into {} (for [rel (keys (:derived vocab/declaration))
                                        :let [t (pr-str (derivation/read-rel @derivation rel {}))
                                              ps (set (re-seq #"/Users/p/Code/brian|/nido/code/brian" t))]
                                        :when (seq ps)]
                                    [rel ps])))
            ;; an ask's content is a blob, which no import writes again: only its reading moves it
            asked (fn [] (set (for [rel (keys (:derived vocab/declaration))
                                    [_ p] (re-seq #"Keep (\S+)/asked" (pr-str (derivation/read-rel @derivation rel {})))]
                                p)))]
        (doseq [command [{:command :create-workstream :identity {:project :nido :external-refs [] :created-at "2026-12-01T00:00:00Z"}}
                         {:command :open-unit :unit "u" :project "nido" :goal "g"}
                         {:command :append-entry :after 0 :row {:kind :blocker :at "2026-12-01T00:00:00Z" :ext "edn"}
                          :content (pr-str {:format :blocker :summary "s" :needs (str "look in " old "/src?")
                                            :after "It resumes once you answer." :owed-by :person})}
                         {:command :record-provision-outcome :unit "u" :attempt "a" :want :up :outcome :done :cwd (str old "/src")}
                         {:command :start-job :job "j1" :unit "u" :spec (assoc spec :cwd (str old "/src"))}
                         {:command :record-outcome :job "j1" :attempt 1 :outcome :asked :call (assoc question :id "call-1")}
                         {:command :raise-operator-ask :ask "a1" :binds #{"j1"} :content question}]
                :let [o (submit! "nido/ws-a" command)]]
          (when-not (:events o) (throw (ex-info (str "a command was not admitted: " o) {:command command}))))
        (start!)
        (is (eventually #(caught-up? c)))
        (let [before (named)
              names  (into (stores home "groups-") (stores home "parses-"))
              ;; an import relocates a store nothing runs over
              again! (fn []
                       (start!)
                       (is (eventually #(caught-up? c)))
                       (is (= (set (keys before)) (set (keys (named)))))
                       (is (= #{#{new}} (set (vals (named)))) "no relation names the old place")
                       (is (= #{new} (asked)) "nor what a blob says"))]
          (is (= #{#{old}} (set (vals before))))
          (is (= #{old} (asked)))
          (stop!)
          (store/relocate! (str (io/file home "core")) {old new})
          (testing "blobs in their directory"
            (again!)
            (is (= 0 (:from (derivation/status home))) "a store and parses made before the move are not gone on from")
            (is (eventually #(not-any? names (into (stores home "groups-") (stores home "parses-"))))))
          (stop!)
          (testing "and blobs in the log's own database"
            (with-open [conn (DriverManager/getConnection db)
                        put (.prepareStatement conn "INSERT INTO murmur_blob (digest, bytes) VALUES (?, ?)")]
              (doseq [^java.io.File b (file-seq blobs) :when (.isFile b)]
                (.setString put 1 (#'blob/digest-of (Files/readAllBytes (.toPath b))))
                (.setBytes put 2 (Files/readAllBytes (.toPath b)))
                (.executeUpdate put)
                (io/delete-file b)))
            (fs/delete-tree (str (io/file home "core" "readings")))
            (again!)
            (is (= 0 (:from (derivation/status home))))))))))

(deftest a-moved-path-is-read-the-same-by-the-store-and-by-the-readings
  ;; the store resolves a reference to its home and then relocates; the readings relocate first. On a
  ;; machine whose own list rebases paths too, neither order may see what the other does not.
  (let [m    (.getCanonicalPath (io/file (temp-home)))
        home (str m "/homes/c")
        src  "/Users/p/.nido"
        ;; as an import makes them (`moves-for`): the home, the machine's directory from before homes
        ;; had names, the other homes kept as written, and a checkout
        moves {(str src "/homes") (str src "/homes"), src home, (str src "/homes/c") home
               "/Users/p/Code/brian" "/nido/code/brian"}
        written {:home    (str src "/homes/c")
                 :beneath (str src "/homes/c/chats/one")
                 :unnamed (str src "/state/i")
                 :other   (str src "/homes/z/state")
                 :checkout "/Users/p/Code/brian/src"
                 :ref     {:home-relative "core/job"}
                 :ref-home {:home-relative ""}
                 :split   (str m "/homes/a/kept")
                 :prose   (str "look in " src "/homes/c/chats/one, then again")
                 :data    (pr-str {:at (str src "/homes/c/x") :ref {:home-relative "y"}})}
        read-as {:home home :beneath (str home "/chats/one") :unnamed (str home "/state/i")
                 :other (str src "/homes/z/state") :checkout "/nido/code/brian/src"
                 :ref (str home "/core/job") :ref-home home :split (str home "/kept")
                 :prose (str "look in " home "/chats/one, then again")
                 :data (pr-str {:at (str home "/x") :ref (str home "/y")})}
        core (io/file home "core")]
    (.mkdirs core)
    (spit (io/file m "clutches.edn") (pr-str {:mothership "a" :clutches [{:name "a" :band [8800 8810]} {:name "c" :band [8811 8820]}]}))
    (with-redefs [clutch/env (constantly {:machine m :home home})]
      (is (= [(str m) (str m "/homes/a")] (:origins (clutch/rehoming))) "the machine's list rebases too")
      (store/close (store/open (str (io/file core "core.db"))))
      (store/relocate! (str core) moves)
      (let [s   (store/open (str (io/file core "core.db")))
            dig (blob/put! (:blobs s) (vocab/blob-bytes written))
            under (#'derivation/made-under home (constantly @code))
            seen (atom nil)
            given @#'derivation/given]
        (try
          (is (= read-as ((#'store/fetcher s) dig)) "a blob, as the store reads it")
          (with-redefs [derivation/given (fn [& args] (let [g (apply given args)] (reset! seen g) g))]
            (let [x (derivation/start {:home home :code (constantly @code)})]
              (try
                (is (eventually #(= :running (:state (derivation/status home)))))
                (let [fetch (get @seen #'fold/*fetch*) resolve-paths (get @seen #'nido.core.aspects/*resolve*)]
                  (is (= read-as (resolve-paths (fetch dig))) "the same blob, as the readings read it")
                  (is (= read-as ((get @seen (requiring-resolve vocab/entry-reader)) :note dig identity)) "and as they read an entry's content")
                  ;; a row of the log is written again by the import, so it is only resolved
                  (let [row ((:relocate under) written)]
                    (is (= read-as (resolve-paths row) (clutch/resolve-home-refs home row (:rehome s))) "and an entry's row, by both")))
                (finally (derivation/stop! x)))))
          (finally (store/close s)))))))

(deftest what-is-prepared-after-an-import-is-what-the-core-then-goes-on-from
  ;; an import moves the stores' names: the first start folds the whole log unless the preparation
  ;; made them under the same moves
  (with-core {:batch 5 :flush-positions 10 :flush-ms 50}
    (fn [{:keys [home submit! start! stop! derivation] :as c}]
      (commits! submit! "a" 6)
      (start!)
      (is (eventually #(caught-up? c)))
      (stop!)
      (let [before (into (stores home "groups-") (stores home "parses-"))
            _      (store/relocate! (str (io/file home "core")) {"/Users/p/Code/brian" "/nido/code/brian"})
            {:keys [prepared groups]} (derivation/prepare! {:home home :code (constantly @code)})
            folded (atom 0) step! engine/step!
            at     #(get-in (engine/value %) [:state :pos])]
        (is (= :made prepared))
        (is (not (before groups)) "the store named before the move is not the one")
        (with-redefs [engine/step! (fn [e & more]
                                     (let [was (at e) r (apply step! e more)]
                                       (swap! folded + (- (at e) was))
                                       r))]
          (start!)
          (is (eventually #(caught-up? c)))
          (is (= groups (:groups @(:names @derivation))) "the core names the store that was prepared")
          (is (= 0 @folded) "and folds nothing of the log again")
          (let [{:keys [from position making?]} (derivation/status home)]
            (is (= [position false] [from making?]) "it went on from the log's end")
            (is (pos? from))))))))

(deftest a-store-of-other-definitions-is-made-again-from-the-log
  (with-core {:batch 5 :flush-positions 10 :flush-ms 3600000}
    (fn [{:keys [home store submit! start! stop! derivation] :as c}]
      (let [readings (io/file home "core" "readings")
            status #(derivation/status home)
            step! engine/step!]
        (commits! submit! "a" 6)
        (start!)
        (is (eventually #(caught-up? c)))
        (stop!)
        (let [old (stores home "groups-")]
          (testing "a start that has no vocabulary to make another by deletes none"
            (binding [*err* (java.io.StringWriter.)]
              (start! (dissoc @code 'nido.core.fold))
              (is (eventually #(= :failed (:state (status)))))
              (stop!))
            (is (= old (stores home "groups-"))))
          (spit (io/file readings "groups-1-0123456789abcdef.db") "a store named as before definitions were in it")
          (spit (io/file readings "groups-mine.db") "no store of the derivation's")
          (testing "after an edit of the domain the log is folded from its start, and a kill part of the way costs what was not flushed"
            (binding [*err* (java.io.StringWriter.)]
              (with-redefs [engine/step! (fn [e & more]
                                           (if (< 20 (get-in (engine/value e) [:state :pos]))
                                             (throw (ex-info "killed here" {}))
                                             (apply step! e more)))]
                (start! @domain-edited)
                (is (eventually #(= :failed (:state (status)))))
                (is (= 0 (:from (status))))
                (stop!)))
            (let [flushed (:flushed (status))]
              (is (< 0 flushed (store/position store)))
              (start! @domain-edited)
              (is (eventually #(caught-up? c)))
              (is (= flushed (:from (status)))))
            (is (= [] (disagreeing store @derivation))))
          (is (empty? (filter (conj old "groups-1-0123456789abcdef.db") (stores home "groups-"))) "the old stores are gone")
          (is (= #{"groups-mine.db"} (stores home "groups-mine")) "and nothing else"))))))

(defn- killed-at
  "Call `f` with every step past position `n` failing, as a kill there would end them: nothing is done
   about the store afterwards."
  [n f]
  (let [step! engine/step!]
    (with-redefs [engine/step! (fn [e & more]
                                 (if (< n (get-in (engine/value e) [:state :pos])) (throw (ex-info "killed here" {::derivation/machine? true})) (apply step! e more)))]
      (f))))

(deftest a-release-s-store-is-made-beside-the-core-that-runs-another
  (with-core {:batch 5 :flush-positions 10 :flush-ms 20}
    (fn [{:keys [home store submit! start! stop! derivation] :as c}]
      (let [prepare! #(derivation/prepare! {:home home :code (constantly %)})
            next-files (fn [] (into #{} (map #(.getName ^java.io.File %)) (.listFiles (io/file home "core" "readings-next"))))
            whole (fn [] (into #{} (keep #(second (re-matches #"(.*)\.whole" %))) (next-files)))
            other #(assoc @domain-edited 'nido.core.fold (str "another fold " %))]
        (commits! submit! "a" 6)
        (start!)
        (is (eventually #(caught-up? c)))
        (is (eventually #(some (partial derivation/stands? home) (stores home "groups-"))) "the running release's own is whole")
        (is (= :stands (:prepared (prepare! @code))) "and stands already")
        (let [old (stores home "groups-")]
          (testing "none is begun where the disk has no room for it"
            (let [before (next-files)
                  refused (with-redefs [derivation/free-bytes (constantly (policy/of [:derivation :spare-bytes]))]
                            (try (prepare! @domain-edited) (catch Exception e e)))]
              (is (re-find #"^not enough free space: \d+ MB free, \d+ MB needed$" (str (ex-message refused))))
              (is (derivation/of-the-machine? refused))
              (is (= before (next-files)))))
          (testing "one stopped halfway leaves nothing that looks whole, and the next goes on from it"
            (is (thrown-with-msg? Exception #"killed here" (killed-at 20 #(prepare! @domain-edited))))
            (is (seq (next-files)))
            (is (empty? (whole)))
            (let [from (atom nil) step! engine/step!]
              (with-redefs [engine/step! (fn [e & more]
                                           (swap! from #(or % (get-in (engine/value e) [:state :pos])))
                                           (apply step! e more))]
                (is (= :made (:prepared (prepare! @domain-edited)))))
              (is (pos? @from) "not from the log's start"))
            (is (= 1 (count (whole)))))
          (testing "the core that runs is left as it was"
            (is (= old (stores home "groups-")))
            (commits! submit! "b" 2)
            (is (eventually #(caught-up? c)))
            (is (= [] (disagreeing store @derivation))))
          (testing "a newer release starts over only where its definitions are others"
            (let [{:keys [prepared groups]} (prepare! @domain-edited)]
              (is (= :stands prepared))
              (is (derivation/stands? home groups))
              (is (thrown? Exception (killed-at 20 #(prepare! (other 1)))))
              (is (= #{groups} (whole)) "the last one made whole stays while the newer one's is made")
              (let [one (:groups (prepare! (other 1)))]
                (is (= #{one} (whole)) "and goes once that one is whole")
                (prepare! @domain-edited)
                (is (= #{groups} (whole))))))
          (testing "while an upgrade is under way none is deleted, and the core deletes all but the last once it is over"
            (stop!)
            (let [upgrading (atom true) when-settled #(when-not @upgrading (%) true)
                  last-made (:groups (derivation/prepare! {:home home :code (constantly (other 3)) :when-settled when-settled}))]
              (is (= 2 (count (whole))))
              (reset! derivation (derivation/start {:home home :code (constantly @code) :when-settled when-settled}))
              (commits! submit! "u" 1)
              (is (eventually #(all-kept? c)))
              (is (= 2 (count (whole))))
              (reset! upgrading false)
              (commits! submit! "v" 1)
              (is (eventually #(= #{last-made} (whole))))
              (prepare! @domain-edited)))
          (stop!)
          (testing "the release goes on from it, and the one before keeps its own while the upgrade runs"
            (io/delete-file (io/file home "core" "derivation.edn") true)
            (let [upgrading (atom true)]
              (reset! derivation (derivation/start {:home home :code (constantly @domain-edited) :when-settled #(when-not @upgrading (%) true)}))
              (is (eventually #(caught-up? c)))
              (is (pos? (:from (derivation/status home))) "the log not folded again")
              (is (= [] (disagreeing store @derivation)))
              (commits! submit! "c" 1)
              (is (eventually #(caught-up? c)))
              (is (every? (stores home "groups-") old))
              (reset! upgrading false)
              (commits! submit! "d" 1)
              (is (eventually #(not-any? old (stores home "groups-"))) "and deleted once it is over"))))))))

(deftest an-upgrade-whose-store-stands-waits-for-no-making-and-loses-it-to-none
  (with-core {:batch 5 :flush-positions 10 :flush-ms 20}
    (fn [{:keys [home submit!]}]
      (let [ps {:home home :core (str home "/core")}
            code #(assoc @domain-edited 'nido.core.fold (str "another fold " %))
            prepare! (fn [n]
                       (derivation/prepare! {:home home :code (constantly (code n)) :when-settled #(#'release/when-settled ps %)}))
            step! engine/step! begun (promise) go-on (promise)]
        (commits! submit! "a" 6)
        (let [one (:groups (prepare! 1))]
          (let [making (future (with-redefs [engine/step! (fn [e & more] (deliver begun true) @go-on (apply step! e more))] (prepare! 2)))]
            (try
              (is (deref begun 60000 nil))
              (is (= {:prepared :stands :groups one} (deref (future (prepare! 1)) 30000 :waited)) "answered while another is made")
              (let [held (release/while-swapping
                          ps (fn []
                               (let [looked (release/readings-stand? ps one)]
                                 ;; the other release's making ends here, and deletes nothing an upgrade may go on from
                                 (deliver go-on true)
                                 [looked (:prepared (deref making 60000 nil)) (derivation/stands? home one)])))]
                (is (= [true :made true] held)))
              (finally (deliver go-on true) (deref making 60000 nil))))
          (testing "a deletion decided on before the upgrade began ends before its look"
            (let [drop! @#'derivation/drop-stores! deleting (promise) finish (promise)
                  making (future (with-redefs [derivation/drop-stores! (fn [& args] (deliver deleting true) @finish (apply drop! args))] (prepare! 3)))]
              (try
                (is (deref deleting 60000 nil))
                (let [looked (future (release/while-swapping ps #(derivation/stands? home one)))]
                  (is (= :waits (deref looked 300 :waits)))
                  (deliver finish true)
                  (is (false? (deref looked 60000 nil))))
                (finally (deliver finish true) (deref making 60000 nil))))))))))

(deftest a-release-goes-on-from-what-was-made-out-of-its-commit-s-tree
  ;; the landings' preparation reads the tree main holds at a commit, written out beside links into the
  ;; checkout; the core that starts reads the keys its release recorded as its image was built
  (let [root (temp-home) repo (str root "/repo") ps (release/paths (str root "/clutch"))
        sh! (fn [& args] (let [{:keys [exit out err]} (apply jj/jj! repo args)]
                           (when-not (zero? exit) (throw (ex-info (str args " failed: " err) {}))) out))]
    (fs/create-dirs repo)
    (doseq [dir ["src" "resources" "libraries"]] (fs/copy-tree dir (fs/path repo dir)))
    (doseq [file ["bb.edn" "deps.edn"]] (fs/copy file (fs/path repo file)))
    (sh! "git" "init")
    (sh! "--config" "user.name=t" "--config" "user.email=t@t" "commit" "-m" "one")
    (let [tree (jj/materialize-files! repo (sh! "log" "--no-graph" "-r" "@-" "-T" "commit_id")
                                      ["src" "resources" "libraries"] ["bb.edn" "deps.edn"])
          installed (fn [rev]
                      (let [dir (str (fs/path (:core ps) "releases" rev))]
                        (doseq [d ["src" "resources" "libraries"]] (fs/create-dirs dir) (fs/copy-tree (fs/path repo d) (fs/path dir d)))
                        (doseq [file ["bb.edn" "deps.edn"]] (fs/copy (fs/path repo file) (fs/path dir file)))
                        (release/record-release-facts! dir)
                        (release/release-code-keys dir)))
          keys (installed "r1")]
      (is (re-find #":local/root" (slurp (str tree "/bb.edn"))) "a library of its own is among what it depends on")
      (with-core {:batch 5 :flush-positions 10 :flush-ms 20}
        (fn [{:keys [home store submit! start! stop! derivation] :as c}]
          (commits! submit! "a" 3)
          (let [{:keys [prepared groups]} (derivation/prepare! {:home home :code #(code-key/of-tree tree)})]
            (is (= :made prepared))
            (is (release/readings-stand? {:core (str home "/core")} groups))
            (start! keys)
            (is (eventually #(caught-up? c)))
            (is (pos? (:from (derivation/status home))) "the log not folded again")
            (is (false? (:making? (derivation/status home))))
            (is (contains? (stores home "groups-") groups))
            (is (= [] (disagreeing store @derivation))))
          (testing "one whose library is another does not"
            (stop!)
            (let [f (first (filter #(re-find #"\.clj$" (str %)) (file-seq (io/file repo "libraries" "dock" "src"))))]
              (spit f "\n(def edited 1)\n" :append true))
            (start! (installed "r2"))
            (is (eventually #(caught-up? c)))
            (is (= 0 (:from (derivation/status home))))))))
    (fs/delete-tree root {:force true})))

(deftest a-store-left-half-made-gives-way-and-is-removed
  (with-core {:batch 5 :flush-positions 10 :flush-ms 20}
    (fn [{:keys [home store submit! start! stop! derivation] :as c}]
      (let [left (fn [] (seq (.listFiles (io/file home "core" "readings-next"))))]
        (commits! submit! "a" 6)
        (testing "a release that was put back before it was through the log left its own half made"
          (binding [*err* (java.io.StringWriter.)]
            (killed-at 20 (fn [] (start!) (is (eventually #(= :failed (:state (derivation/status home))))) (stop!))))
          (is (seq (stores home "groups-")))
          (is (= :made (:prepared (derivation/prepare! {:home home :code (constantly @code)}))) "it does not stand for whole")
          (start!)
          (is (eventually #(caught-up? c)))
          (is (<= 20 (:from (derivation/status home))) "and the whole one takes its place")
          (is (< 24 (:from (derivation/status home))))
          (is (= [] (disagreeing store @derivation))))
        (testing "what a killed preparation left goes with the next start"
          (stop!)
          (is (thrown? Exception (killed-at 20 #(derivation/prepare! {:home home :code (constantly @domain-edited)}))))
          (is (left))
          (start!)
          (commits! submit! "b" 1)
          (is (eventually #(empty? (left)))))))))

(deftest whether-it-goes-on-from-its-store-is-said-once-it-is-opened
  ;; an upgrade waits for it, so it is not held back as what is told later is
  (with-core {:batch 5 :flush-positions 10 :status-ms 600000}
    (fn [{:keys [home submit! start! stop!]}]
      (commits! submit! "a" 3)
      (let [prepare! #(derivation/prepare! {:home home :code (constantly @code)})
            said #(:making? (derivation/status home) ::nothing)
            {:keys [groups]} (prepare!)]
        (start!)
        (is (eventually #(false? (said))))
        (stop!)
        (doseq [f (.listFiles (io/file home "core" "readings"))] (io/delete-file f true))
        (prepare!)
        (doseq [end ["-wal" "-shm"]] (io/delete-file (io/file home "core" "readings-next" (str groups end)) true))
        (spit (io/file home "core" "readings-next" groups) (apply str (repeat 5000 "not a store")))
        (let [logged (atom [])]
          (with-redefs [derivation/log! (fn [& xs] (swap! logged conj (apply print-str xs)))]
            (start!)
            (is (eventually #(true? (said))) "one that cannot be opened is made again")
            (stop!))
          (is (some #(re-find #"its store cannot be read.*not a database" %) @logged) "and the log says why"))))))

(deftest a-start-takes-over-no-store-made-half
  (with-core {:batch 5 :flush-positions 10}
    (fn [{:keys [home store submit! start! derivation] :as c}]
      (commits! submit! "a" 6)
      (is (thrown? Exception (killed-at 20 #(derivation/prepare! {:home home :code (constantly @code)}))))
      (start!)
      (is (eventually #(caught-up? c)))
      (is (= 0 (:from (derivation/status home))))
      (is (= [] (disagreeing store @derivation))))))

(deftest a-start-killed-while-taking-over-a-store-is-gone-on-from
  (with-core {:batch 5 :flush-positions 10}
    (fn [{:keys [home store submit! start! stop! derivation] :as c}]
      (commits! submit! "a" 6)
      (let [{:keys [groups]} (derivation/prepare! {:home home :code (constantly @code)})
            own (io/file home "core" "readings") here (io/file home "core" "readings-next")]
        ;; as a kill between the two moves leaves them
        (.mkdirs own)
        (is (.renameTo (io/file here groups) (io/file own groups)))
        (is (derivation/stands? home groups))
        (is (release/readings-stand? {:core (str home "/core")} groups))
        (start!)
        (is (eventually #(caught-up? c)))
        (is (= (store/position store) (:from (derivation/status home))) "nothing is folded again")
        (is (false? (:making? (derivation/status home))))
        (is (= [] (disagreeing store @derivation)))
        (stop!)
        (testing "a mark whose store is gone says nothing of the next"
          (doseq [^java.io.File f (.listFiles own)] (.delete f))
          (spit (io/file here (str groups ".whole")) "1")
          (is (not (derivation/stands? home groups)))
          (is (not (release/readings-stand? {:core (str home "/core")} groups)))
          (binding [*err* (java.io.StringWriter.)]
            (killed-at 20 (fn [] (start!) (is (eventually #(= :failed (:state (derivation/status home))))) (stop!))))
          (is (true? (:making? (derivation/status home))))
          (is (not (derivation/stands? home groups))))))))

(deftest a-life-that-named-no-store-deletes-none
  (with-core {:flush-ms 50}
    (fn [{:keys [home submit! start! stop!] :as c}]
      (commits! submit! "a" 2)
      (start!)
      (is (eventually #(caught-up? c)))
      (stop!)
      (spit (io/file home "core" "readings" "groups-1-0123456789abcdef.db") (apply str (repeat 5000 "not a store")))
      (let [old (stores home "groups-")]
        (binding [*err* (java.io.StringWriter.)]
          (start! (dissoc @code 'nido.core.fold))
          (is (eventually #(< 1 (get-in (derivation/status home) [:failure :in-a-row] 0))))
          (stop!))
        (is (= old (stores home "groups-")) "though one of them does not read")))))

(deftest a-subscriber-starts-with-a-commit-the-derivation-was-not-told-of
  (with-core {}
    (fn [{:keys [store submit! start! derivation] :as c}]
      (commits! submit! "a" 1)
      (start!)
      (is (eventually #(and (caught-up? c) (some? @(:life @derivation)))))
      (let [x @derivation]
        (try
          ;; answered, and not published yet
          (reset! derivation nil)
          (submit! "nido/ws-new" {:command :open-unit :unit "u" :project "nido" :goal "g"})
          (let [{:keys [ok] :as r} (derivation/subscribe! x :ws-state {:part :head} nil)]
            (is ok (pr-str r))
            (when ok
              (let [m ((:next ok) 5000)]
                (is (<= (store/position store) (:pos m)))
                (is (contains? (:rows m) ["nido/ws-new" :head])))
              ((:close ok))))
          (finally (reset! derivation x)))))))

(deftest many-subscribe-while-the-engine-reads-the-same-log
  (with-core {:batch 5 :flush-ms 50}
    (fn [{:keys [store submit! start! stop! derivation] :as c}]
      (commits! submit! "a" 1)
      (start!)
      (is (eventually #(caught-up? c)))
      (let [x @derivation
            asking (doall (for [_ (range 28)]
                            (future (mapv (fn [_]
                                            (let [end (store/position store)
                                                  {:keys [ok] :as r} (derivation/subscribe! x :ws-state {:part :head} nil)]
                                              (if ok
                                                (let [m ((:next ok) 20000)] ((:close ok)) (<= end (:pos m -1)))
                                                r)))
                                          (range 5)))))]
        (commits! submit! "b" 15)
        (is (= #{true} (set (mapcat deref asking))) "each is sent all that was committed when it asked")
        (is (eventually #(caught-up? c)))
        (is (nil? (:failure (derivation/status (:home c)))) "and the engine goes on")
        (is (= [] (disagreeing store x)))
        (testing "one whose engine ends under it is told so"
          (let [asking (doall (for [_ (range 28)]
                                (future (loop [] (let [{:keys [ok failed]} (derivation/subscribe! x :ws-state {:part :head} nil)]
                                                   (if ok (do ((:close ok)) (recur)) (:rule failed)))))))]
            (stop!)
            (is (= #{:unavailable} (set (map #(deref % 20000 :none) asking))))))))))

(deftest only-what-the-machine-says-is-of-the-machine
  (doseq [[of? t] [[true (OutOfMemoryError.)] [false (StackOverflowError.)]
                   [true (java.io.IOException. "No space left on device")] [false (java.io.FileNotFoundException. "x.edn (No such file or directory)")]
                   [true (SQLException. "database is locked" "" 5)] [true (SQLException. "disk is full" "" 13)] [true (SQLException. "unable to open database file" "" 14)]
                   [true (java.nio.file.AccessDeniedException. "x.db")] [false (SQLException. "no such column" "" 1)]
                   [false (ex-info "a step failed" {})]]]
    (is (= of? (derivation/of-the-machine? (ex-info "wrapped" {} t))) (str t))))

(deftest a-machine-s-failure-under-a-step-is-told-as-one
  (with-answered-core
    (fn [{:keys [home]}]
      (doseq [[of? code] [[true 13] [false 1]]]
        (with-redefs [parse/parsed (fn [& _] (throw (SQLException. "it broke" "" code)))]
          (let [t (try (derivation/prepare! {:home home :code (constantly (keyed "one"))}) (catch Exception e e))]
            (is (instance? Exception t))
            (is (= of? (derivation/of-the-machine? t)))))))))

(defn- half-made
  "The stores of groups a preparation left under `home`."
  [home]
  (filter #(re-matches #"groups-.*[.]db" %) (.list (io/file home "core" "readings-next"))))

(deftest a-blob-the-clutch-lost-is-no-fault-of-the-release
  (with-answered-core
    (fn [{:keys [home]}]
      (with-redefs [blob/fetch (constantly nil)]
        (let [t (try (derivation/prepare! {:home home :code (constantly (keyed "one"))}) (catch Exception e e))]
          (is (re-find #"a blob the log names is not held" (str (ex-message t))))
          (is (derivation/of-the-machine? t))
          (is (seq (half-made home)) "and the store it was making is gone on from"))))))

(deftest what-a-step-met-says-whether-its-store-is-kept
  (with-answered-core
    (fn [{:keys [home]}]
      (doseq [[kept? code] [[true 13] [true 5] [false 11] [false 1]]]
        (with-redefs [parse/parsed (fn [& _] (throw (SQLException. "it broke" "" code)))
                      derivation/unreadable? (constantly false)
                      derivation/parses-unreadable? (constantly false)]
          (is (thrown? Exception (derivation/prepare! {:home home :code (constantly (keyed "one"))})))
          (is (= kept? (boolean (seq (half-made home)))) (str "SQLite's " code)))))))

(deftest a-parse-that-no-longer-reads-is-made-again-once
  (with-answered-core
    (fn [{:keys [home start! stop! derivation parsed says] :as c}]
      (let [settled! (fn []
                       (is (eventually #(all-kept? c)))
                       (is (= {["nido/ws-a" 1] says} (says-of @derivation))))
            said (atom [])
            told #(count (filter (fn [line] (.contains ^String line "is parsed again")) @said))
            cut! (fn []
                   (with-open [conn (DriverManager/getConnection (str "jdbc:sqlite:" (io/file home "core" "readings" (first (stores home "parses-")))))
                               st (.createStatement conn)]
                     (is (pos? (.executeUpdate st "UPDATE murmur_parse SET v = substr(v, 1, length(v) - 1)"))))
                   (reset! parsed 0))
            ;; an edit of the domain folds the log again, so the entry's parse is read
            edited (fn [a] (assoc @domain-edited 'nido.core.derivation-test a))]
        (start! (keyed "one")) (settled!) (stop!)
        (with-redefs [derivation/log! (fn [& what] (swap! said conj (apply str what)))]
          (testing "by the running derivation"
            (cut!)
            (start! (edited "two")) (settled!)
            (is (= [1 1 nil] [@parsed (told) (:failure (derivation/status home))]) "in the life that met it, which says it")
            (stop!) (reset! parsed 0)
            (start! (edited "three")) (settled!)
            (is (= [0 1] [@parsed (told)]) "the next start reads what was written over it")
            (stop!))
          (testing "by a preparation, over the running core's parses"
            (cut!)
            (is (= :made (:prepared (derivation/prepare! {:home home :code (constantly (edited "four"))}))))
            (is (= [1 2] [@parsed (told)]))
            (reset! parsed 0)
            (start! (edited "four")) (settled!)
            (is (= [0 2] [@parsed (told)]))))))))

(defn- damage!
  "Write over the parses `file` from byte `from` on: past the first page it still opens, and a read of it fails."
  [file from]
  (with-open [f (java.io.RandomAccessFile. (io/file file) "rw")]
    (let [n (- (.length f) from)]
      (assert (pos? n))
      (.seek f from)
      (.write f (byte-array n (byte 90))))))

(deftest a-preparation-makes-broken-parses-again
  (with-answered-core
    (fn [{:keys [home start! stop! derivation parsed says] :as c}]
      (let [said (atom [])
            next-dir (io/file home "core" "readings-next")
            edited (fn [a & [parser]] (keyed a (or parser "a parser")))
            prepare! (fn [keys]
                       (reset! parsed 0) (reset! said [])
                       [(:prepared (derivation/prepare! {:home home :code (constantly keys)})) @parsed
                        (count (filter #(.contains ^String % "are made again") @said))])]
        (with-redefs [derivation/log! (fn [& what] (swap! said conj (apply str what)))]
          (start! (edited "one"))
          (is (eventually #(all-kept? c)))
          (stop!)
          (doseq [[from a] [[4096 "two"] [0 "three"]]]
            (testing (str "the running core's, damaged from byte " from)
              (let [file (io/file home "core" "readings" (first (stores home "parses-")))]
                (damage! file from)
                (let [before (vec (Files/readAllBytes (.toPath file)))]
                  (is (= [:made 1 1] (prepare! (edited a))) "into a file that goes with the making")
                  (is (= before (vec (Files/readAllBytes (.toPath file)))) "the core's left to the core")
                  (is (empty? (filter #(.startsWith ^String % "parses-") (.list next-dir))))))))
          (testing "the core that reads the file makes it again"
            (reset! parsed 0)
            (start! (edited "none prepared"))
            (is (eventually #(all-kept? c)))
            (is (= {["nido/ws-a" 1] says} (says-of @derivation)))
            (stop!)
            (is (= [:made 0 0] (prepare! (edited "four"))))))))))

(deftest parses-the-machine-keeps-from-being-read-cost-only-that-entries-are-parsed-again
  (with-answered-core
    (fn [{:keys [home start! stop! derivation parsed says] :as c}]
      (let [said (atom [])
            edits (atom 0)
            ;; an edit folds the log again, so the entry's parse is read
            edited #(keyed (str "edit " (swap! edits inc)) "a parser")
            file #(io/file home "core" "readings" (first (stores home "parses-")))
            told (fn [what] (count (filter #(.contains ^String % what) @said)))
            fresh! #(do (reset! parsed 0) (reset! said []))
            prepare! #(do (fresh!) [(:prepared (derivation/prepare! {:home home :code (constantly (edited))})) @parsed])
            run! (fn []
                   (fresh!)
                   (start! (edited))
                   (is (eventually #(all-kept? c)))
                   (is (= {["nido/ws-a" 1] says} (says-of @derivation)))
                   (stop!))
            ended #(told "stopped, and starts again")
            closed! #(do (.setReadable ^java.io.File (file) false false) (.setWritable ^java.io.File (file) false false))
            ;; the first `n` reads of a parse on disk fail as SQLite's `code`
            failing (fn [n code f]
                      (let [left (atom n) disk-get @#'parse/disk-get]
                        (with-redefs [parse/disk-get (fn [svc & args]
                                                       (if (and (:disk svc) (nat-int? (swap! left dec)))
                                                         (throw (SQLException. "disk I/O error" "" code))
                                                         (apply disk-get svc args)))]
                          (f))))]
        (with-redefs [derivation/log! (fn [& what] (swap! said conj (apply str what)))]
          (run!)
          (testing "a file that may not be opened"
            (closed!)
            (is (= [:made 1] (prepare!)) "a preparation parses into one of its own")
            (is (not (.canRead ^java.io.File (file))) "and leaves the core's to the core")
            (run!)
            (is (= [1 0 1] [@parsed (ended) (told "are made again")]) "the core drops it, and no life ends over it")
            (is (.canRead ^java.io.File (file)))
            (is (= [:made 0] (prepare!)) "what it parsed since is kept"))
          (testing "a file that fails to be read"
            (is (= [:made 1] (failing 1 10 prepare!)))
            (failing 1 10 run!)
            (is (= [1 1 1] [@parsed (ended) (told "are made again")]) "the life that met it ends, and the next has one made again"))
          (testing "a disk that fails every read"
            (failing 1000 10 run!)
            (is (= [1 2 1] [@parsed (ended) (told "in memory alone")]) "the one made again fails too, and the core goes on without")
            (is (= [:made 1] (failing 1000 10 prepare!)) "and so does a preparation")
            (is (= 1 (told "in memory alone")))
            (is (not-any? #(.startsWith ^String % "parses-") (.list (io/file home "core" "readings-next")))))
          (run!)
          (is (= [1 0 0] [@parsed (ended) (told "in memory alone")]) "and is back on the disk once that reads")
          (testing "no room for a file of the preparation's own"
            (let [room! @#'derivation/room!]
              (with-redefs [derivation/room! (fn [home dir parses?]
                                               (if parses? (throw (ex-info "not enough free space" {})) (room! home dir parses?)))]
                (is (= [:made 1] (failing 1 10 prepare!)))
                (is (= 1 (told "in memory alone"))))))
          (testing "the log's own database failing says nothing of the parses"
            (let [fetch blob/fetch left (atom 1) before (stores home "parses-")]
              (with-redefs [blob/fetch (fn [& args] (if (nat-int? (swap! left dec)) (throw (SQLException. "disk I/O error" "" 10)) (apply fetch args)))]
                (io/delete-file (file))
                (run!))
              (is (= [0 before] [(told "are made again") (stores home "parses-")]))))
          (testing "a file that can neither be opened nor deleted"
            (let [f (file)]
              (io/delete-file f)
              (.mkdirs (io/file f "in the way"))
              (run!)
              (is (= [1 0 1] [@parsed (ended) (told "in memory alone")]) "the core goes on without it"))))))))

(deftest what-a-preparation-parsed-is-there-for-its-release
  (with-answered-core
    (fn [{:keys [home submit! start! stop! derivation parsed says] :as c}]
      (let [prepare! (fn [a parser]
                       (reset! parsed 0)
                       [(:prepared (derivation/prepare! {:home home :code (constantly (keyed a parser))})) @parsed])
            looked! (fn [ws] (commits! submit! ws 1) (is (eventually #(caught-up? c))) (is (eventually #(all-kept? c))) (count (stores home "parses-")))]
        (start! (keyed "one" "a parser"))
        (is (eventually #(all-kept? c)))
        (is (= [:made 1] (prepare! "two" "another parser")))
        (is (= 2 (looked! "b")) "the core that runs leaves it, the store it was parsed for not taken over yet")
        (is (= [:made 0] (prepare! "three" "another parser")) "the next preparation reads it")
        (stop!)
        (testing "also while yet another is being prepared"
          (#'derivation/alone-at-next!
           home true
           (fn []
             (reset! parsed 0)
             (start! (keyed "three" "another parser"))
             (is (eventually #(all-kept? c)))
             (is (= {["nido/ws-a" 1] says} (says-of @derivation)))
             (is (= 0 @parsed))
             (is (= 2 (looked! "c")) "whose parses these may be")))
          (is (= 1 (looked! "d")) "and once none is, another parser's go"))))))

(deftest a-damaged-half-made-store-fails-one-preparation-at-most
  (with-core {:batch 5 :flush-positions 10}
    (fn [{:keys [home submit!]}]
      (commits! submit! "a" 6)
      (let [prepare! #(derivation/prepare! {:home home :code (constantly @code)})
            next-dir (io/file home "core" "readings-next")
            half     (fn [] (first (filter #(re-matches #"groups-.*[.]db" (.getName ^java.io.File %)) (.listFiles next-dir))))
            sql!     (fn [file statement]
                       (with-open [conn (DriverManager/getConnection (str "jdbc:sqlite:" file)) st (.createStatement conn)]
                         (.execute st statement) (.getUpdateCount st)))
            whole!   (fn []
                       (is (= :made (:prepared (prepare!))))
                       (is (derivation/stands? home (.getName ^java.io.File (half))))
                       (doseq [^java.io.File f (.listFiles next-dir)] (io/delete-file f true)))
            step!    engine/step!]
        (testing "memory running out leaves it to be gone on from"
          (is (thrown? OutOfMemoryError
                       (with-redefs [engine/step! (fn [e & more]
                                                    (if (< 20 (get-in (engine/value e) [:state :pos])) (throw (OutOfMemoryError. "x")) (apply step! e more)))]
                         (prepare!))))
          (is (half))
          (whole!))
        (testing "one whose groups do not read as state fails the preparation that meets it, and no other"
          (is (thrown? Exception (killed-at 20 prepare!)))
          (is (pos? (sql! (half) "UPDATE murmur_group SET state = '{:cut' WHERE owner LIKE '%nido/ws-a%'")))
          (is (thrown? Exception (prepare!)))
          (is (nil? (half)))
          (whole!))
        (testing "one whose pages are SQLite's no longer fails one at most"
          (is (thrown? Exception (killed-at 20 prepare!)))
          (sql! (half) "PRAGMA wal_checkpoint(TRUNCATE)")
          (damage! (half) 8192)
          (try (prepare!) (catch Exception _ (is (nil? (half))) (whole!))))))))

(deftest parses-that-stay-broken-fail-no-preparation
  (with-answered-core
    (fn [{:keys [home parsed]}]
      (let [parsed! parse/parsed]
        (with-redefs [derivation/log! (fn [& _])
                      parse/parsed (fn [svc & args]
                                     (if (:disk svc) (throw (SQLException. "malformed" "" 11)) (apply parsed! svc args)))]
          (is (= :made (:prepared (derivation/prepare! {:home home :code (constantly (keyed "one"))}))))
          (is (= 1 @parsed)))))))

(deftest a-read-is-told-of-no-rows-while-they-are-made
  (with-core {:batch 1}
    (fn [{:keys [home submit! start! derivation] :as c}]
      (commits! submit! "a" 2)
      (let [go (promise) halfway (promise) publish! serve/publish! n (atom 0)]
        (with-redefs [serve/publish! (fn [& args]
                                       (when (= 4 (swap! n inc)) (deliver halfway true) (deref go 20000 nil))
                                       (apply publish! args))]
          (try
            (start!)
            (is (deref halfway 20000 false))
            (is (= [:unavailable :making]
                   ((juxt :rule (comp :state :standing)) (:failed (derivation/read-rel @derivation :ws-state {})))))
            (finally (deliver go true)))
          (is (eventually #(caught-up? c)))
          (is (seq (:ok (derivation/read-rel @derivation :ws-state {})))))))))

(deftest an-entry-is-parsed-once-across-restarts-and-releases
  (with-answered-core
    (fn [{:keys [home submit! start! stop! derivation parsed says] :as c}]
      (let [entries (atom 1)
            ;; a start goes on from its store over what was appended since, so its relation reads the stream's entries
            append! (fn []
                      (let [n @entries
                            o (submit! "nido/ws-a" {:command :append-entry :after n :row {:kind :blocker-answered :at "t" :ext "edn"}
                                                    :content (pr-str {:format :blocker-answered :blocker-seq 1 :session (str n) :summary says})})]
                        (when-not (:events o) (throw (ex-info (str "a command was not admitted: " o) {})))
                        (swap! entries inc)))
            all (fn [] (into {} (for [n (range 1 (inc @entries))] [["nido/ws-a" n] says])))
            again! (fn [keys]
                     (reset! parsed 0)
                     (start! keys)
                     (is (eventually #(all-kept? c)))
                     (is (= (all) (says-of @derivation)))
                     (let [n @parsed] (stop!) [n (if (= 0 (:from (derivation/status home))) :folded :gone-on)]))
            domain (assoc @domain-edited 'nido.core.derivation-test "two")
            other (keyed "three" "another parser")]
        (is (= [1 :folded] (again! (keyed "one"))))
        (is (= [0 :folded] (again! domain)) "an edit of the domain folds the log again, over the parse kept")
        (append!)
        (is (= [1 :gone-on] (again! domain)) "the same definitions go on from the store, and parse what is new")
        (is (= [2 :folded] (again! other)) "another parser parses them again")
        (append!)
        (doseq [^java.io.File f (.listFiles (io/file home "core" "readings"))
                :when (re-find #"^parses-.*(-wal|-shm)$" (.getName f))] (.delete f))
        (spit (io/file home "core" "readings" (first (stores home "parses-"))) (apply str (repeat 9000 "not a database ")))
        (binding [*err* (java.io.StringWriter.)]
          (is (= [3 :gone-on] (again! other)) "parses that cannot be opened are made again, the log not folded"))
        (testing "parses found broken by a read of them"
          (append!)
          (let [parsed! parse/parsed broken (atom true)]
            (with-redefs [parse/parsed (fn [& args]
                                         (if (compare-and-set! broken true false)
                                           (throw (SQLException. "malformed" "" 11))
                                           (apply parsed! args)))]
              (binding [*err* (java.io.StringWriter.)]
                (reset! parsed 0)
                (start! other)
                (is (eventually #(= (all) (says-of @derivation))) "are made again")
                (is (not @broken))
                (is (eventually #(caught-up? c)))
                (is (= [4 true] [@parsed (pos? (:from (derivation/status home)))]) "by a life after, the log not folded")))))))))
