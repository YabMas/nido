(ns nido.coordinator.source.schedule-test
  "The :schedule source turns a cadence into one event per instant, settled past its cursor only
   once delivered, under its missed-fire policy."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.coordinator.record.clock :as clock]
            [nido.coordinator.source.registry :as sources]
            [nido.coordinator.source.schedule :as s]
            [nido.coordinator.source.state :as sst]))

(def daily {:type :schedule :project :p :at "00:00" :zone "UTC"})

(deftest a-daily-cadence-names-its-local-time-each-day
  (is (= ["2026-12-16T00:00:00Z" "2026-12-17T00:00:00Z"]
         (s/instants-between daily "2026-12-15T00:00:00Z" "2026-12-17T00:00:00Z"))
      "after the first bound, at or before the second")
  (is (= ["2026-12-16T23:00:00Z"]
         (s/instants-between (assoc daily :zone "Europe/Amsterdam") "2026-12-16T12:00:00Z" "2026-12-17T12:00:00Z"))
      "the local time is read in its zone")
  (is (= [] (s/instants-between daily nil "2026-12-17T00:00:00Z")) "no lower bound names none"))

(deftest a-weekly-cadence-names-only-its-days
  (is (= ["2026-12-14T09:30:00Z" "2026-12-18T09:30:00Z"]
         (s/instants-between {:at "09:30" :on [:mon :fri] :zone "UTC"}
                             "2026-12-13T00:00:00Z" "2026-12-20T00:00:00Z"))))

(deftest an-interval-names-multiples-of-itself-after-the-epoch
  (is (= ["2026-12-16T06:00:00Z" "2026-12-16T12:00:00Z"]
         (s/instants-between {:every "6h"} "2026-12-16T01:00:00Z" "2026-12-16T12:00:00Z")))
  (is (= "2026-12-16T18:00:00Z" (s/next-instant {:every "6h"} "2026-12-16T12:00:00Z"))
      "the next instant is strictly after")
  (doseq [after ["2026-12-16T12:00:00Z" "2026-12-30T00:00:00Z" "2027-01-01T00:00:00Z"]]
    (let [at #(quot (.toEpochMilli (java.time.Instant/parse %)) (* 720 3600 1000))
          n  (s/next-instant {:every "720h"} after)]
      (is (= (inc (at after)) (at n)) "an interval longer than a week still has a next instant")
      (is (zero? (mod (.toEpochMilli (java.time.Instant/parse n)) (* 720 3600 1000)))))))

(deftest catch-up-fires-the-latest-passed-instant-once
  (testing "by default, the latest fires and every earlier one is missed"
    (is (= {:fire "2026-12-16T00:00:00Z" :missed ["2026-12-14T00:00:00Z" "2026-12-15T00:00:00Z"]}
           (s/settle daily "2026-12-13T12:00:00Z" "2026-12-16T09:00:00Z"))))
  (testing "past :max-late, the latest is missed too"
    (is (= {:fire nil :missed ["2026-12-16T00:00:00Z"]}
           (s/settle (assoc daily :max-late "2h") "2026-12-15T12:00:00Z" "2026-12-16T09:00:00Z"))))
  (testing "nothing passed, nothing settled"
    (is (= {:fire nil :missed []} (s/settle daily "2026-12-16T00:00:00Z" "2026-12-16T09:00:00Z")))))

(deftest skip-fires-only-an-instant-observed-on-time
  (let [cfg (assoc daily :missed :skip :poll "1m")]
    (is (= {:fire "2026-12-16T00:00:00Z" :missed []}
           (s/settle cfg "2026-12-15T12:00:00Z" "2026-12-16T00:00:40Z")))
    (is (= {:fire nil :missed ["2026-12-16T00:00:00Z"]}
           (s/settle cfg "2026-12-15T12:00:00Z" "2026-12-16T00:05:00Z"))
        "observed later than one poll after it, it is missed")))

(defmacro with-instance
  "Run `body` with `poll!` one pass of an instance of `cfg`, the clock reading @`now`, `delivered`
   an atom of what it delivered and `answer` an atom of what deliver! answers."
  [[poll! cfg now delivered answer states] & body]
  `(let [~now (atom "2026-12-15T12:00:00Z") ~delivered (atom []) ~answer (atom :delivered)
         ~states (atom {})]
     (with-redefs [sst/read-state   (fn [k#] (get @~states k#))
                   sst/write-state! (fn [k# st#] (swap! ~states assoc k# st#))
                   clock/now-iso    (fn [] @~now)]
       (let [{~poll! :poll-now!} (s/start-instance! ~cfg
                                                   (fn [e#] (let [a# @~answer]
                                                              (when (not= :failed a#) (swap! ~delivered conj e#))
                                                              a#))
                                                   {:manual? true})]
         ~@body))))

(deftest the-first-poll-starts-the-cursor-and-fires-nothing
  (with-instance [poll! daily now delivered _ states]
    (poll!)
    (is (empty? @delivered))
    (is (= "2026-12-15T12:00:00Z" (:cursor (get @states (sources/state-key daily)))))
    (is (= "2026-12-16T00:00:00Z" (:next (get @states (sources/state-key daily)))))))

(deftest each-instant-fires-once-identified-by-itself
  (with-instance [poll! daily now delivered _ states]
    (poll!)
    (reset! now "2026-12-16T00:00:30Z")
    (poll!)
    (poll!)
    (is (= 1 (count @delivered)) "the cursor moved past it")
    (let [{:keys [type event-id payload source-config]} (first @delivered)]
      (is (= :schedule type))
      (is (= daily source-config))
      (is (= "2026-12-16T00:00:00Z" event-id (:id payload) (:instant payload)))
      (is (= {:kind "scheduled" :project "p"} (select-keys payload [:kind :project]))))
    (let [st (get @states (sources/state-key daily))]
      (is (= "2026-12-16T00:00:00Z" (:cursor st) (:last-fired st)))
      (is (= "2026-12-17T00:00:00Z" (:next st))))))

(deftest a-failed-delivery-moves-no-cursor-and-is-settled-again
  (with-instance [poll! daily now delivered answer states]
    (poll!)
    (reset! now "2026-12-16T00:00:30Z")
    (reset! answer :failed)
    (poll!)
    (is (empty? @delivered))
    (is (= "2026-12-15T12:00:00Z" (:cursor (get @states (sources/state-key daily)))))
    (reset! answer :delivered)
    (poll!)
    (is (= ["2026-12-16T00:00:00Z"] (map :event-id @delivered)))))

;; A halt stops the instance without waiting for a pass in flight: that pass delivers nothing, and
;; the instant is settled by the instance started once intake resumes.
(deftest a-stopped-instance-delivers-nothing-from-a-pass-in-flight
  (let [now (atom "2026-12-15T12:00:00Z") delivered (atom []) states (atom {}) handle (atom nil)]
    (with-redefs [sst/read-state   (fn [k] (get @states k))
                  sst/write-state! (fn [k st] (swap! states assoc k st))
                  clock/now-iso    (fn [] @now)]
      (let [deliver (fn [e] (swap! delivered conj e) :delivered)
            h       (s/start-instance! daily deliver {:manual? true})]
        (reset! handle h)
        ((:poll-now! h))
        (reset! now "2026-12-16T00:00:30Z")
        ;; stopped while the pass reads its clock — after it began, before it delivers
        (with-redefs [clock/now-iso (fn [] ((:stop! @handle)) @now)]
          ((:poll-now! h)))
        (is (empty? @delivered) "nothing is delivered once the instance is stopped")
        (let [st (get @states (sources/state-key daily))]
          (is (= "2026-12-15T12:00:00Z" (:cursor st)) "its cursor stays where it was")
          (is (not= :open (:breaker st)))
          (is (zero? (or (:consecutive-failures st) 0)) "and the cut-short pass counts toward no breaker"))
        (let [h2 (s/start-instance! daily deliver {:manual? true})]
          ((:poll-now! h2))
          (is (= ["2026-12-16T00:00:00Z"] (map :event-id @delivered))
              "the instance started after it settles the instant"))))))

;; A stop that comes while a delivery is under way returns only once it has finished: nothing the
;; stopped instance delivers lands after the halt that stopped it.
(deftest a-stop-waits-for-a-delivery-under-way
  (let [now (atom "2026-12-15T12:00:00Z") log (atom []) states (atom {})
        entered (promise) release (promise)]
    (with-redefs [sst/read-state   (fn [k] (get @states k))
                  sst/write-state! (fn [k st] (swap! states assoc k st))
                  clock/now-iso    (fn [] @now)]
      (let [deliver! (fn [e] (deliver entered true) @release (swap! log conj [:delivered (:event-id e)]) :delivered)
            h        (s/start-instance! daily deliver! {:manual? true})]
        ((:poll-now! h))
        (reset! now "2026-12-16T00:00:30Z")
        (let [pass    (future ((:poll-now! h)))
              _       (deref entered 5000 nil)
              stopper (future ((:stop! h)) (swap! log conj [:stopped]))]
          (Thread/sleep 100)
          (is (not (realized? stopper)) "the stop waits for the delivery under way")
          (deliver release true)
          (deref stopper 5000 nil)
          (deref pass 5000 nil)
          (is (= [[:delivered "2026-12-16T00:00:00Z"] [:stopped]] @log)
              "the delivery finishes before the stop returns, and nothing follows it"))))))

(deftest downtime-is-settled-by-the-policy-at-the-next-poll
  (testing "catch-up: three nights asleep fire the latest once, the others recorded missed"
    (with-instance [poll! daily now delivered _ states]
      (poll!)
      (reset! now "2026-12-18T08:00:00Z")
      (poll!)
      (is (= ["2026-12-18T00:00:00Z"] (map :event-id @delivered)))))
  (testing "skip: the same downtime fires nothing and moves the cursor past it"
    (let [cfg (assoc daily :missed :skip)]
      (with-instance [poll! cfg now delivered _ states]
        (poll!)
        (reset! now "2026-12-18T08:00:00Z")
        (poll!)
        (is (empty? @delivered))
        (let [st (get @states (sources/state-key cfg))]
          (is (= "2026-12-18T00:00:00Z" (:cursor st)))
          (is (= ["2026-12-16T00:00:00Z" "2026-12-17T00:00:00Z" "2026-12-18T00:00:00Z"] (:missed st))))))))

(deftest the-source-reads-nothing-of-tests
  (let [src (slurp (str (fs/path "src" "nido" "coordinator" "source" "schedule.clj")))]
    (is (not (re-find #"(?i)nido:test|test-suite|nightly|\btests?\b" src)))))

(deftest the-source-registers-under-schedule
  (s/register!)
  (is (some? (sources/lookup :schedule)))
  (is (str/blank? (str (#'s/cadence-problem daily))))
  (is (some? (#'s/cadence-problem {:every "6h" :at "00:00"}))))

;; The instance's own thread polls at once and at every interval after its start, and its stop
;; returns only once no pass of it runs: nothing of it runs while intake is halted.
(deftest a-running-instance-polls-every-interval-and-stops-whole
  (let [states (atom {}) passes (atom 0)]
    (with-redefs [sst/read-state   (fn [k] (get @states k))
                  sst/write-state! (fn [k st] (swap! states assoc k st))
                  clock/now-iso    (fn [] "2026-12-15T12:00:00Z")
                  s/poll-once!     (fn [_ _] (swap! passes inc) (Thread/sleep 5) {:policy :catch-up})]
      (let [h (s/start-instance! daily (fn [_] :delivered) {:poll-ms 40})]
        (Thread/sleep 230)
        ((:stop! h))
        (let [n @passes]
          (is (<= 3 n 7) "once at its start and at each interval after it")
          (Thread/sleep 150)
          (is (= n @passes) "no pass runs once :stop! has returned"))))))

;; The clock is all the source reads, so nothing the poller brakes a platform's source on holds a
;; poll back: not failures enough to open the breaker, nor a pending delivery that fails again.
(deftest no-interval-goes-without-its-poll
  (testing "an open breaker skips no pass"
    (with-instance [poll! daily now delivered answer states]
      (poll!)
      (reset! now "2026-12-16T00:00:30Z")
      (reset! answer :failed)
      (dotimes [_ 4] (poll!))
      (is (= :open (:breaker (get @states (sources/state-key daily)))))
      (reset! answer :delivered)
      (poll!)
      (is (= ["2026-12-16T00:00:00Z"] (map :event-id @delivered)) "delivered by the very next poll")))
  (testing "a pending delivery that fails again leaves its instant to the poll"
    (with-instance [poll! daily now delivered answer states]
      (poll!)
      (swap! states assoc-in [(sources/state-key daily) :pending]
             {:event {:event-id "2026-12-16T00:00:00Z"} :advance [[[:cursor] "2026-12-16T00:00:00Z"]]})
      (reset! now "2026-12-16T00:00:30Z")
      (reset! answer :failed)
      (let [polls (atom 0) poll-once s/poll-once!]
        (with-redefs [s/poll-once! (fn [sc d] (swap! polls inc) (poll-once sc d))]
          (poll!)
          (is (= 1 @polls))))
      (is (= "2026-12-15T12:00:00Z" (:cursor (get @states (sources/state-key daily)))))
      (reset! answer :delivered)
      (poll!)
      (is (= ["2026-12-16T00:00:00Z"] (map :event-id @delivered)))))
  (testing "a poll due while another still ran follows it at once"
    (let [states (atom {}) at (atom [])]
      (with-redefs [sst/read-state   (fn [k] (get @states k))
                    sst/write-state! (fn [k st] (swap! states assoc k st))
                    clock/now-iso    (fn [] "2026-12-15T12:00:00Z")
                    s/poll-once!     (fn [_ _]
                                       (swap! at conj (System/nanoTime))
                                       (when (= 1 (count @at)) (Thread/sleep 400))
                                       {:policy :catch-up})]
        (let [h (s/start-instance! daily (fn [_] :delivered) {:poll-ms 100})]
          (Thread/sleep 480)
          ((:stop! h))
          (is (<= 4 (count @at)) "the polls due during the first are run after it"))))))
