(ns nido.coordinator.view.landings-test
  "What landings cost and which tests were flaky, read from typed :landing entries alone."
  (:require
   [clojure.set :as set]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.record.accounting :as accounting]
   [nido.coordinator.record.entry :as entry]
   [nido.coordinator.record.workstream :as cws]
   [nido.coordinator.view.landings :as sut]
   [nido.core.replica :as replica]))

(def ^:private minute 60000)

(defn- at [m] (str (java.time.Instant/ofEpochMilli (* m minute))))

(defn- entry [m step more] (merge {:kind :landing :format :landing :at (at m) :step step} more))

(def ^:private ledgers
  {"ws-1" [(entry 1 :refused {:during :land :unit "u" :cause :tests-red :words "x" :ms {:lane (* 6 minute) :suite (* 5 minute)}})
           (entry 20 :landed {:during :land :unit "u" :commit "c1" :flaky [{:ns "a-test" :test "t"}]
                              :ms {:lane (* 10 minute) :suite (* 4 minute) :after-suite minute :record minute :rerun minute :since-land (* 30 minute)}})]
   "ws-2" [(entry 5 :refused {:pr "o/r#1" :words "from before the queue, with no times"})
           (entry 30 :interrupted {:during :land :unit "u" :cause :timed-out :words "x" :ms {:lane (* 4 minute)}})
           (entry 40 :landed {:during :land :unit "u" :commit "c2" :flaky [{:ns "a-test" :test "t"} {:ns "b-test" :test "u"}]
                              :ms {:lane (* 20 minute) :suite (* 8 minute) :after-suite (* 3 minute) :since-land (* 50 minute)}})
           {:kind :merged :format :merged :at (at 41) :commit "c2"}
           (entry 99 :refused {:during :prepare :cause :conflict :words "x" :ms {:prepare minute}})]
   "ws-3" [{:kind :merged :format :merged :at (at 200) :commit "c0"}]})

(defn- reading-ledgers [rows f]
  (with-redefs [cws/project-records (fn [& _] (for [[id es] ledgers] {:id id :entries es}))
                cws/landings-paid   (constantly {["ws-1" "c1"] (* 58 minute) ["ws-2" "c2"] (* 58 minute)})
                entry/parsed-of     (fn [w kind] (filter #(= kind (:kind %)) (ledgers (:id w))))
                accounting/rows     (fn [from to]
                                      (cond-> rows
                                        (:rows rows) (update :rows (partial filterv #(and (<= from (:ended-at %)) (< (:ended-at %) to))))))]
    (f)))

(deftest figures-come-from-the-typed-entries-of-the-window
  (reading-ledgers
   {:rows [{:ws "nido/ws-1" :ended-at (* 20 minute) :row {:type :landing :running-ms (* 37 minute)}}
           {:ws "fukan/ws-9" :ended-at (* 21 minute) :row {:type :landing :running-ms (* 3 minute)}}
           {:ws "operator:c" :ended-at (* 50 minute) :row {:type :core-upgrade :outcome :failed :running-ms minute}}
           {:ws "operator:c" :ended-at (* 60 minute) :row {:type :core-upgrade :outcome :succeeded :running-ms (* 4 minute)}}
           {:ws "operator:c" :ended-at (* 95 minute) :row {:type :core-upgrade :outcome :succeeded :running-ms (* 9 minute)}}]}
   (fn []
     (let [f (sut/figures "nido" 0 (* 90 minute))]
       (is (= {:pushed 2 :red 1 :interrupted 1 :other 1} (:attempts f)) "one with no times counts, and a merge its landing names does not twice")
       (is (= {:tests-red 1 :timed-out 1} (:causes f)))
       (is (= {:pushed 31.0 :red 6.0 :interrupted 4.0 :conflict-and-interrupted 4.0 :other 0.0 :upgrade 5.0 :settle 0.0} (:lane-minutes f))
           "another project's landing adds to none of them")
       (is (= 0.24 (:lane-lost f)))
       (is (= 0.5 (:lane-share f)))
       (is (= {:median 6.5 :p90 8.0} (get-in f [:pushed :suite]))
           "of an even number, the median is the mean of the middle two")
       (is (= {:median 40.0 :p90 50.0} (get-in f [:pushed :since-land])))
       (is (= {:median 6.5 :p90 7.0} (get-in f [:pushed :after-suite]))
           "the push, the recording and the upgrade that followed, as before the queue")
       (is (= 2 (:flaky f))))
     (is (= {:conflict 1} (:attempts (sut/figures "nido" (* 90 minute) (* 100 minute)))) "any window is read alike")
     (is (= {:pushed 1} (:attempts (sut/figures "nido" (* 190 minute) (* 210 minute))))
         "a landing nothing timed is read off its :merged")
     (is (= {:pushed 1} (:attempts (sut/figures "nido" (* 41 minute) (* 42 minute))))
         "no entry outside the window decides what it holds: the :landed naming c2 is before it"))))

(deftest a-workstream-discarded-since-keeps-its-landings
  ;; [figures-read-any-past-window]
  (let [row     (fn [seq-n e] {:seq seq-n :kind (:kind e) :at (:at e)})
        entries (ledgers "ws-2")
        state   {:identity {:project :nido :created-at (at 0)} :ledger (vec (map-indexed row entries))}
        figures (fn [st]
                  (with-redefs [replica/project (fn [& _] {:states {"nido/ws-2" st} :contents {}})
                                entry/parsed-of (fn [w kind] (for [r (:entries w) :when (= kind (:kind r))] (nth entries (:seq r))))
                                accounting/rows (constantly {:rows []})]
                    [(sut/figures "nido" 0 (* 90 minute)) (cws/project-records "nido")]))
        [kept records]        (figures state)
        [discarded unlisted]  (figures (assoc state :discarded? true))]
    (is (= {:pushed 1 :interrupted 1 :other 1} (:attempts kept)))
    (is (= kept discarded))
    (is (= [1 0] (map count [records unlisted])) "no other reader is shown it")))

(deftest the-core-says-when-an-upgrade-paid-for-a-landing
  ;; [figures-credit-the-upgrade-that-paid]
  (let [paid (fn [st] (with-redefs [replica/project (fn [& _] {:states {"nido/ws-2" (merge {:identity {:project :nido :created-at (at 0)} :ledger []} st)}
                                                               :contents {}})]
                        (cws/landings-paid "nido")))]
    (is (= {["ws-2" "c2"] 7} (paid {:joined-push "c2" :joined-at 5 :joined-paid-at 7})
           (paid {:joined-push "c2" :joined-at 5 :joined-paid-at 7 :discarded? true})))
    (is (= {} (paid {:joined-push "c2" :joined-at 5}) (paid {})) "none has yet")))

(deftest an-upgrade-after-the-window-is-in-none-of-its-figures
  ;; [figures-read-any-past-window]
  (let [upgrade {:ws "operator:c" :ended-at (* 60 minute)
                 :row {:type :core-upgrade :outcome :succeeded :running-ms (* 4 minute)}}
        figures (fn [rows] (reading-ledgers {:rows rows} #(sut/figures "nido" 0 (* 50 minute))))]
    (is (= (figures []) (figures [upgrade])))
    (is (nil? (get-in (figures [upgrade]) [:pushed :after-suite])))))

(deftest a-run-that-only-settles-is-no-landings-upgrade
  ;; [figures-give-the-median]
  (let [figures (fn [rows] (reading-ledgers {:rows rows} #(sut/figures "nido" 0 (* 90 minute))))
        row     (fn [end type ms] {:ws "operator:c" :ended-at (* end minute) :row {:type type :outcome :succeeded :running-ms ms}})
        upgrade (row 60 :core-upgrade (* 4 minute))
        settled (row 45 :landing-settle minute)
        with    (figures [settled upgrade])
        without (figures [upgrade])]
    (is (= {:median 6.5 :p90 7.0} (get-in without [:pushed :after-suite])))
    (is (= (:pushed without) (:pushed with)) "between c2's push at 40 and its upgrade at 60, and credited to neither landing")
    (is (= [4.0 1.0] ((juxt :upgrade :settle) (:lane-minutes with))) "it held the lane, and is said apart")
    (is (= [0.04 0.06] (map :lane-share [without with])) "so the lane's share counts it")))

(deftest a-landing-recorded-late-is-credited-the-upgrade-that-paid-for-it
  ;; [figures-give-the-median]
  (let [upgrade (fn [end ms] {:ended-at (* end minute) :ms (* ms minute)})
        after   (fn [upgrades ms & [paid-at]]
                  (some-> (#'sut/after-suite-ms upgrades (cond-> {:at-ms (* 60 minute) :ms (merge {:record minute} ms)}
                                                           paid-at (assoc :paid-at (* paid-at minute))))
                          (quot minute)))
        paying  (upgrade 30 4)
        later   (upgrade 90 9)]
    (is (= 5 (after [paying later] {:since-taken (* 40 minute) :since-paid (* 31 minute)}))
        "the upgrade that ran before the entry was written, not an unrelated later one")
    (is (nil? (after [later] {:since-taken (* 40 minute) :since-paid (* 31 minute)}))
        "one that went through before the window is no later one's")
    (is (= 10 (after [(upgrade 70 5) later] {} 89)) "one paid for after its entry was written has the upgrade then under way")
    (is (nil? (after [(upgrade 70 5)] {})) "one that went through after it, onto an older landing, left it owed")))

(deftest the-median-of-an-odd-number-is-its-middle-value
  (is (= {:median 5.0 :p90 9.0} (#'sut/spread [(* 9 minute) (* 2 minute) (* 5 minute)])))
  (is (= {:median 3.0 :p90 3.0} (#'sut/spread [(* 3 minute)]))))

(deftest figures-answer-what-the-baseline-states
  (reading-ledgers
   {:rows [{:ws "operator:c" :ended-at (* 60 minute) :row {:type :core-upgrade :outcome :succeeded :running-ms (* 4 minute)}}]}
   (fn []
     (let [f (sut/figures "nido" 0 (* 90 minute)) b (sut/baseline)]
       (is (set/subset? (set (keys b)) (set (keys f))))
       (is (contains? (:lane-minutes f) :conflict-and-interrupted))
       (is (contains? (:pushed f) :suite))
       (is (contains? (:pushed f) :after-suite))))))

(deftest core-rows-nobody-could-read-cost-only-the-share
  (reading-ledgers
   {:unreadable "no core"}
   (fn [] (let [f (sut/figures "nido" 0 (* 90 minute))]
            (is (nil? (:lane-share f)))
            (is (= 2 (get-in f [:attempts :pushed])))))))

(deftest a-flaky-test-is-listed-with-every-landing-it-was-seen-on
  (reading-ledgers
   {:rows []}
   (fn []
     (is (= [["a-test/t" ["c2" "c1"]] ["b-test/u" ["c2"]]]
            (sort (map (juxt :test #(mapv :commit (:landings %))) (sut/flaky "nido" 0)))))
     (testing "since a time"
       (is (= [["c2"]] (map #(mapv :commit (:landings %))
                            (filter #(= "a-test/t" (:test %)) (sut/flaky "nido" (* 25 minute))))))))))

(deftest each-attempt-holds-the-lane-its-own-job-held
  (with-redefs [cws/project-records (fn [& _] [{:id "ws-1" :entries [(entry 10 :landed {})]}])
                entry/parsed-of     (fn [_ kind]
                                      (case kind
                                        :landing [(entry 10 :landed {:during :land :unit "u" :job "j1" :commit "c"
                                                                     :flaky [] :ms {:lane (* 8 minute)}})
                                                  (entry 20 :interrupted {:during :land :unit "u" :job "j2" :cause :died
                                                                          :words "x" :ms {}})]
                                        []))
                accounting/rows     (constantly {:rows [{:ws "nido/ws-1" :ended-at (* 10 minute)
                                                         :row {:type :landing :job "j1" :running-ms (* 10 minute)}}
                                                        {:ws "nido/ws-1" :ended-at (* 20 minute)
                                                         :row {:type :landing :job "j2" :running-ms (* 3 minute)}}]})]
    (let [f (sut/figures "nido" 0 (* 30 minute))]
      (is (= 10.0 (get-in f [:lane-minutes :pushed])) "a landed Job's untimed start and end are its own")
      (is (= 3.0 (get-in f [:lane-minutes :interrupted])) "a silent Job's hold is its own interruption's"))))

(deftest a-job-id-another-stream-shares-holds-nothing-of-this-landing
  (with-redefs [cws/project-records (fn [& _] [{:id "ws-1" :entries [(entry 10 :landed {})]}])
                entry/parsed-of     (fn [_ kind]
                                      (case kind
                                        :landing [(entry 10 :landed {:during :land :unit "u" :job "j1" :commit "c"
                                                                     :flaky [] :ms {:lane minute}})]
                                        []))
                accounting/rows     (constantly {:rows [{:ws "nido/ws-1" :ended-at (* 10 minute)
                                                         :row {:type :landing :job "j1" :running-ms minute}}
                                                        {:ws "nido/ws-2" :ended-at (* 20 minute)
                                                         :row {:type :landing :job "j1" :running-ms (* 9 minute)}}]})]
    (is (= 1.0 (get-in (sut/figures "nido" 0 (* 30 minute)) [:lane-minutes :pushed])))))
