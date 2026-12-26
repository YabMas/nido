(ns nido.core.derivation-test
  "The readings' engine beside a real writer over a store of its own: it holds what the store serves,
   gets in nobody's way, and comes back from whatever ends it."
  (:require [clojure.java.io :as io]
            [clojure.test :refer [deftest is testing]]
            [nido.core.code-key :as code-key]
            [nido.core.derivation :as derivation]
            [nido.core.fold :as fold]
            [nido.core.policy :as policy]
            [nido.core.release :as release]
            [nido.core.store :as store]
            [nido.core.streams :as streams]
            [nido.core.writer :as writer]
            [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.guard :as guard])
  (:import (java.nio.file Files)
           (java.nio.file.attribute FileAttribute)))

(def ^:private code (delay (code-key/of-tree (System/getProperty "user.dir"))))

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
            :start! (fn []
                      ;; what the one before said is none of this one's
                      (io/delete-file (io/file home "core" "derivation.edn") true)
                      (reset! current (derivation/start {:home home :code (fn [] @code) :commits (:commit-times w)})))})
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
    (let [e @(:engine x)
          heads (:ok (engine/read-rel e :ws-state {}))]
      (vec (for [ws (store/workstreams s)
                 :let [held (contains? heads [ws])]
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
      (let [e @(:engine @derivation) held (promise) let-go (promise)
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
          (is (nil? @(:engine x)))
          (reset! (:stopping x) true)
          (binding [*err* (java.io.StringWriter.)] (.interrupt ^Thread @(:thread x)) (.join ^Thread @(:thread x)))))))
  (testing "one that throws is none"
    (with-redefs [derivation/start (fn [_] (throw (Error. "no engine")))]
      (is (nil? (binding [*err* (java.io.StringWriter.)] (@#'release/start-derivation! (temp-home) {})))))))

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
  (with-core {}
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
        (is (eventually #(and (caught-up? c) (some? @(:engine @derivation))))))
      (is (= 0 (:from (derivation/status home))) "from the log's start")
      (is (= [] (disagreeing store @derivation)))
      (is (not (.exists (io/file home "core" "readings" "groups-0.db"))) "a store of another format is gone"))))

(deftest a-store-holding-a-group-that-does-not-read-back-is-made-again
  (with-core {:flush-ms 50}
    (fn [{:keys [home store submit! start! stop! derivation] :as c}]
      (commits! submit! "a" 3)
      (start!)
      (is (eventually #(and (caught-up? c) (= (store/position store) (:flushed (derivation/status home))))))
      (is (contains? (get-in (engine/value @(:engine @derivation)) [:state :evicted]) "nido/ws-a1")
          "a closed workstream is away in the store")
      (stop!)
      (let [db (first (filter #(re-matches #"groups-\d+\.db" (.getName ^java.io.File %))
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
                         #'derivation/read-through! (fn [_] (deliver looking true) @go-on nil)}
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
                         #'derivation/read-through! (fn [d] (swap! looks inc) (read! d))}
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
      (binding [*err* (java.io.StringWriter.)]
        (commits! submit! "a" 2)
        (start!)
        (is (eventually #(some? @(:engine @derivation))))
        (is (eventually #(do (System/gc) (pos? (:halts (derivation/status home) 0)))) "the old generation holds more than 1 MB")
        (commits! submit! "b" 2)
        (is (eventually #(and (caught-up? c) (empty? (disagreeing store @derivation))) 60000)
            "once a collection leaves less than the soft budget it goes on")))))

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
        (let [looks (atom 0) tick! guard/tick!]
          (with-redefs [guard/tick! (fn [g] (swap! looks inc) (tick! g))]
            (Thread/sleep 500)
            (is (= 0 @looks) "its thread blocks")
            (is (= said (derivation/status home)))
            (commits! submit! "b" 1)
            (is (eventually #(caught-up? c)) "until there is something to follow")
            (is (pos? @looks))))))))
