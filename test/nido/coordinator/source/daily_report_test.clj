(ns nido.coordinator.source.daily-report-test
  (:require
   [clojure.edn :as edn]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.source.daily-report :as src]
   [nido.coordinator.source.state :as sst]
   [nido.platform.phonehome :as phonehome]
   [nido.platform.project :as project]))

(defn- analysis
  ([at] (analysis 1 at))
  ([seq at] {:kind :review-analysis :seq seq :at at :verdict :healthy :summary at}))

(defn- pass-key? [k] (str/starts-with? (str k) "daily-report-pass-"))

(deftest once-a-day-the-analyses-since-the-mark-go-home-as-one-report
  (let [state (atom nil) sent (atom [])
        recs  (atom [(analysis 1 "2026-11-29T10:00:00Z") (analysis 2 "2026-11-29T12:00:00Z")])]
    (with-redefs [project/list-projects (constantly {"brian" {}})
                  records/holders       (fn [_] [{:id "run-1" :records @recs}])
                  ;; the poller's own breaker state is kept under a key of its own, apart from this one
                  sst/read-state        (fn [k] (when-not (pass-key? k) @state))
                  sst/write-state!      (fn [k s] (when-not (pass-key? k) (reset! state s)))
                  phonehome/send!       (fn [m] (swap! sent conj m) {:id (str "m" (count @sent)) :kind (:kind m)})]
      (let [cfg {:type :daily-report}
            {poll! :poll-now!} (src/start-instance! cfg (fn [_] (throw (ex-info "it fires nothing" {})))
                                                    {:manual? true})]
        (poll!)
        (testing "the first poll of a day sends what was finished, oldest first"
          (is (= 1 (count @sent)))
          (is (= :daily-report (:kind (first @sent))))
          (is (= ["2026-11-29T10:00:00Z" "2026-11-29T12:00:00Z"]
                 (map :at (edn/read-string (:body (first @sent))))))
          (is (= {"brian/run-1" 2} (:marks @state)) "the holder's cursor moves past them"))
        (swap! recs conj (analysis 3 "2026-11-29T13:00:00Z"))
        (poll!)
        (is (= 1 (count @sent)) "a second poll the same day sends nothing")
        (swap! state assoc :reported-on "2000-01-01")
        (poll!)
        (testing "the next day carries only what came after the cursor"
          (is (= 2 (count @sent)))
          (is (= ["2026-11-29T13:00:00Z"] (map :at (edn/read-string (:body (second @sent)))))))))))

(deftest a-report-sent-again-after-a-crash-is-the-same-message
  (let [sent (atom [])
        recs [(analysis 1 "2026-11-29T10:00:00Z") (analysis 2 "2026-11-29T12:00:00Z")]]
    (with-redefs [project/list-projects (constantly {"brian" {}})
                  records/holders       (fn [_] [{:id "run-1" :records recs}])
                  sst/read-state        (constantly nil)
                  sst/write-state!      (fn [_ _] nil)
                  phonehome/send!       (fn [m] (swap! sent conj m) {:id (:id m) :kind (:kind m)})]
      (testing "a poll whose state write was lost sends the same window under the same id"
        (src/poll-once! {:type :daily-report} nil)
        (src/poll-once! {:type :daily-report} nil)
        (is (= 2 (count @sent)))
        (is (string? (:id (first @sent))))
        (is (= (:id (first @sent)) (:id (second @sent))))))))

(deftest an-analysis-appended-while-the-projects-are-read-is-not-skipped
  ;; brian is read, then gains an analysis; nido gains a later one before it is read. The report
  ;; carries nido's, and the next one must still carry brian's, though its :at is the older.
  (let [state (atom nil) sent (atom [])
        recs  (atom {:brian [] :nido []})]
    (with-redefs [project/list-projects (constantly {"brian" {} "nido" {}})
                  records/holders       (fn [p]
                                          (let [rs (get @recs p)]
                                            (when (= :brian p)
                                              (swap! recs update :brian conj (analysis 1 "2026-11-29T10:00:00Z"))
                                              (swap! recs update :nido conj (analysis 1 "2026-11-29T11:00:00Z")))
                                            [{:id (str (name p) "-run") :records rs}]))
                  sst/read-state        (fn [_] @state)
                  sst/write-state!      (fn [_ s] (reset! state s))
                  phonehome/send!       (fn [m] (swap! sent conj m) {:id (:id m) :kind (:kind m)})]
      (reset! state (src/poll-once! {:type :daily-report} nil))
      (is (= ["2026-11-29T11:00:00Z"] (map :at (edn/read-string (:body (first @sent))))))
      (swap! state assoc :reported-on "2000-01-01")
      (with-redefs [records/holders (fn [p] [{:id (str (name p) "-run") :records (get @recs p)}])]
        (reset! state (src/poll-once! {:type :daily-report} nil)))
      (is (= ["2026-11-29T10:00:00Z"] (map :at (edn/read-string (:body (second @sent)))))
          "brian's analysis goes home in the next report"))))

(deftest a-report-sent-again-after-a-crash-carries-the-first-batch
  ;; The state write after the send is lost, and an analysis finishes before the retry.
  (let [state (atom nil) sent (atom [])
        recs  (atom [(analysis 1 "2026-11-29T10:00:00Z")])]
    (with-redefs [project/list-projects (constantly {"brian" {}})
                  records/holders       (fn [_] [{:id "run-1" :records @recs}])
                  sst/read-state        (fn [_] @state)
                  sst/write-state!      (fn [_ s] (reset! state s))
                  phonehome/send!       (fn [m] (swap! sent conj m) {:id (:id m) :kind (:kind m)})]
      (src/poll-once! {:type :daily-report} nil)
      (swap! recs conj (analysis 2 "2026-11-29T12:00:00Z"))
      (src/poll-once! {:type :daily-report} nil)
      (is (= 2 (count @sent)))
      (is (= (:id (first @sent)) (:id (second @sent))) "the same message id")
      (is (= (:body (first @sent)) (:body (second @sent))) "the same analyses"))))

(deftest a-day-with-nothing-finished-sends-nothing
  (with-redefs [project/list-projects (constantly {"brian" {}})
                records/holders       (constantly [])
                sst/read-state        (constantly nil)
                phonehome/send!       (fn [_] (throw (ex-info "sent" {})))]
    (is (nil? (:sent (src/poll-once! {:type :daily-report} identity))))))

(deftest reports-of-different-analyses-are-different-messages
  ;; Two analyses of one holder sharing an :at, reported apart: the second is no resend of the first.
  (is (not= (#'src/report-id [{:project "brian" :holder "run-1" :seq 1 :at "2026-11-29T10:00:00Z"}])
            (#'src/report-id [{:project "brian" :holder "run-1" :seq 2 :at "2026-11-29T10:00:00Z"}]))))

(deftest a-pending-report-is-sent-again-under-the-id-it-recorded
  ;; The id is recorded with the batch: re-sent, it is that id, not one derived again.
  (let [sent (atom [])
        pend [{:project "brian" :holder "run-1" :seq 1 :at "2026-11-29T10:00:00Z" :analysis {}}]]
    (with-redefs [project/list-projects (constantly {"brian" {}})
                  records/holders       (constantly [])
                  sst/read-state        (constantly {:pending pend :pending-id "daily-report-recorded"})
                  sst/write-state!      (fn [_ _] nil)
                  phonehome/send!       (fn [m] (swap! sent conj m) {:id (:id m) :kind (:kind m)})]
      (src/poll-once! {:type :daily-report} nil)
      (is (= ["daily-report-recorded"] (map :id @sent))))))

(deftest a-split-moves-the-moved-holders-cursors-to-the-new-clutch
  ;; Reported together, then one project split away: the new clutch must not report its
  ;; analyses again, under another id the mothership would take as new — and a batch still
  ;; pending goes home now, since a split taking every project leaves no source to send it.
  (let [states (atom {"h" {:type :daily-report :source-config {:type :daily-report :poll "1h"}
                           :marks {"a/run-1" 2 "b/run-2" 4}
                           :pending [{:project "a" :holder "run-3" :seq 7}
                                     {:project "b" :holder "run-2" :seq 5}]
                           :pending-id "daily-report-x"}
                      "o" {:type :slack-channel :source-config {:type :slack-channel}}})
        sent   (atom [])]
    (with-redefs [sst/list-state-hashes (fn [] (vec (keys @states)))
                  sst/read-state        (fn [h] (get @states h))
                  sst/write-state!      (fn [h s] (swap! states assoc h s))
                  phonehome/send!       (fn [m] (swap! sent conj m) {:id (:id m) :kind (:kind m)})]
      (let [taken (src/take-projects! ["a"])]
        (testing "the pending batch is delivered from here, whole and under its id, before any cursor moves"
          (is (= [["daily-report-x" [["a" "run-3" 7] ["b" "run-2" 5]]]]
                 (map (juxt :id #(mapv (juxt :project :holder :seq) (edn/read-string (:body %)))) @sent)))
          (is (nil? (:pending (get @states "h"))) "nothing is left pending where no source may run again"))
        (testing "taken out here, past only what a report carried"
          (is (= [{:source-config {:type :daily-report :poll "1h"} :marks {"a/run-1" 2 "a/run-3" 7}}] taken))
          (is (= {"b/run-2" 5} (:marks (get @states "h")))))
        (testing "added in the new clutch under the same config"
          (reset! states {})
          (src/put-marks! taken)
          (let [h (nido.coordinator.source.registry/config-hash {:type :daily-report :poll "1h"})]
            (is (= {"a/run-1" 2 "a/run-3" 7} (:marks (get @states h))))))))))
