(ns nido.coordinator.record.activity-test
  "The review claim is a lease in the core: these take it, refuse a second taker, renew and
   release it against a temp core store, and let a dead holder's lapse. The in-process core keeps
   no control, so these stand in for it where a claim lapses (`control-lapses!`)."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.coordinator.record.activity :as activity]
   [nido.core.client :as client]
   [nido.core.local]
   [nido.core.reconcile :as reconcile]
   [nido.platform.core :as core]))

(use-fixtures :each
  (fn [f]
    (let [tmp (str (fs/create-temp-dir {:prefix "nido-activity-test"}))]
      (try
        (with-redefs [core/nido-root (constantly tmp)]
          ;; The claim is the core's; every workstream these take it on is one the core holds.
          (doseq [w ["ws-1" "ws-2" "ws-3" "ws-4" "ws-5" "ws-6" "ws-7" "ws-8" "ws-9"]]
            (client/command! (client/ws-key :nido w) (str "create/" w)
                             {:command :create-workstream :identity {:project :nido :created-at "t"}}))
          (f))
        (finally (fs/delete-tree tmp))))))

(def base {:kind :diff-review :run-id "review-abc"})

(defn- held-elsewhere!
  "Take `ws-id`'s claim for `run-id` as another process would: straight through the core, with a
   lease long enough to outlast the test."
  [ws-id run-id]
  (client/command! (client/ws-key :nido ws-id) (str "take/" run-id)
                   {:command :take-review-claim :loop run-id :kind :diff-review
                    :now (System/currentTimeMillis) :lease-ms 60000}))

(defn- wait-until
  "Poll `pred` every 10ms until it answers truthy, which is answered, or `ms` pass, answering nil."
  [pred ms]
  (let [end (+ (System/currentTimeMillis) ms)]
    (loop [] (or (pred) (when (< (System/currentTimeMillis) end) (Thread/sleep 10) (recur))))))

(defn- core-claim-of [ws-id]
  (:review-claim (:state (client/state (client/ws-key :nido ws-id)))))

(defn- control-lapses!
  "Lapse the claim of each of `ws-ids` whose lease has passed, as the core's control does
   (`nido.core.reconcile/lapse-claims!`), with no grace, over the leases the in-process core keeps
   (`nido.core.local`), which stamps each lapse with its own."
  [& ws-ids]
  (let [ks (set (map #(client/ws-key :nido %) ws-ids))]
    (reconcile/lapse-claims!
     {:leases #(select-keys (get-in @@#'nido.core.local/cores [(str (core/nido-root)) :leases]) ks)
      :submit (fn [{:keys [key ws command]}] (client/command! ws key command))
      :grace 0})))

(deftest absent-when-nothing-holds-it
  (is (nil? (activity/read-live :nido "ws-1")))
  (is (false? (activity/held? :nido "ws-1"))))

(deftest the-holder-reads-its-own-claim
  (activity/with-claim
    :nido "ws-1" base
    (fn []
      (let [live (activity/read-live :nido "ws-1")]
        (is (= :diff-review (:kind live)))
        (is (= "review-abc" (:run-id live)))
        (is (true? (activity/held? :nido "ws-1")))))))

(deftest released-on-every-exit-path
  (testing "a normal return releases"
    (activity/with-claim :nido "ws-1" base (fn [] :done))
    (is (nil? (activity/read-live :nido "ws-1"))))
  (testing "a throw releases too — the claim must not outlive a crashed round"
    (is (thrown? Exception
                 (activity/with-claim :nido "ws-1" base
                   (fn [] (throw (ex-info "boom" {}))))))
    (is (nil? (activity/read-live :nido "ws-1")))
    (is (false? (activity/held? :nido "ws-1")))))

(deftest a-second-taker-is-refused-and-told-who-holds-it
  (held-elsewhere! "ws-2" "held-elsewhere")
  (let [ran   (atom false)
        res   (activity/with-claim :nido "ws-2" base (fn [] (reset! ran true)))
        their (activity/refused res)]
    (is (false? @ran) "the loser's body must not run")
    (is (= "held-elsewhere" (:run-id their)) "the loser is told who holds it")
    (is (= :diff-review (:kind their))))
  (is (= "held-elsewhere" (:run-id (activity/read-live :nido "ws-2"))))
  (is (true? (activity/held? :nido "ws-2"))))

(deftest a-refusal-is-told-apart-from-a-body-that-returned-nothing
  (testing "a refusal is asked of `refused?`, never inferred from a body's result"
    (is (false? (activity/refused? (activity/with-claim :nido "ws-6" base (constantly nil))))
        "a body that ran and returned nil is not a refusal")
    (held-elsewhere! "ws-6" "held-elsewhere")
    (is (true? (activity/refused? (activity/with-claim :nido "ws-6" base (constantly :ran)))))
    (testing "and the holder is the one the core's decision named, even when a read after it
              finds the claim already let go"
      (with-redefs [activity/read-live (constantly nil)]
        (let [res (activity/with-claim :nido "ws-6" base (constantly :ran))]
          (is (= "held-elsewhere" (:run-id (activity/refused res))))
          (is (true? (activity/refused? res))))))))

(deftest rejects-a-payload-outside-the-vocabulary
  (testing "the kind vocabulary is closed at the setter, so a claim nothing can
            render is refused rather than written"
    (is (thrown? clojure.lang.ExceptionInfo
                 (activity/with-claim :nido "ws-1" (assoc base :kind :not-a-kind)
                   (fn [] :never))))
    (is (nil? (activity/read-live :nido "ws-1")))))

;; ── the lease in the core ────────────────────────────────────────────────────

(deftest the-claim-is-a-lease-the-core-holds-while-the-work-runs
  (let [seen (activity/with-claim :nido "ws-7" (assoc base :target {:base "main"})
               (fn [] (core-claim-of "ws-7")))]
    (is (= {:loop "review-abc" :kind :diff-review :target {:base "main"}}
           (dissoc seen :lease-until)))
    (is (> (:lease-until seen) (System/currentTimeMillis)))
    (is (nil? (core-claim-of "ws-7")) "released once the work returns")
    (is (not (activity/held? :nido "ws-7")))))

(deftest a-second-taker-of-the-same-work-is-told-so-and-any-other-refused
  (let [mine (assoc base :target {:base "main"})
        res  (activity/with-claim :nido "ws-8" mine
               (fn []
                 [(activity/with-claim :nido "ws-8" (assoc mine :run-id "second") (constantly :ran))
                  (activity/with-claim :nido "ws-8" (assoc mine :run-id "third" :target {:base "x"})
                    (constantly :ran))]))
        [same other] res]
    (is (activity/refused? same))
    (is (activity/same-work? same))
    (is (= "review-abc" (:run-id (activity/refused same))))
    (is (activity/refused? other))
    (is (not (activity/same-work? other)))))

(defn- renewing
  "A `client/command!` that answers renewals with `(answer)` and passes every other command to
   the core."
  [answer]
  (let [real client/command!]
    (fn [k key c]
      (if (= :renew-review-claim (:command c)) (answer) (real k key c)))))

(deftest a-claim-is-kept-while-the-core-does-not-answer
  ;; Nothing lapses a claim while the core is stopped, and its start resumes the leases that held
  ;; at its stop (`nido.core.domain/claims-resuming`), so a holder renews it once the core serves.
  (let [stopped (promise)
        down?   (atom true)
        real    client/command!]
    (binding [activity/*lease-ms* 400 activity/*renew-ms* 100]
      (with-redefs [client/command! (fn [k key c]
                                      (if (and @down? (= :renew-review-claim (:command c)))
                                        (client/unavailable "/nowhere")
                                        (real k key c)))]
        (activity/with-claim :nido "ws-3" base
          (fn []
            (activity/on-lapse! #(deliver stopped :ended))
            (is (= :still-running (deref stopped 1200 :still-running))
                "three leases without an answer stop nothing")
            (is (false? (activity/lapsed?)))
            (reset! down? false)
            (Thread/sleep 1200)
            (is (false? (activity/lapsed?)) "renewed once the core serves again")
            (is (= "review-abc" (:loop (core-claim-of "ws-3"))))
            (is (= :still-running (deref stopped 0 :still-running)))))))))

(deftest a-renewal-the-core-takes-and-never-answers-keeps-the-claim
  ;; The stuck renewal is held until the test ends, not for a fixed minute: a thread left sleeping
  ;; outlives the test into every namespace after it.
  (let [stopped (promise)
        unstick (promise)]
    (try
      (binding [activity/*lease-ms* 400 activity/*renew-ms* 100]
        (with-redefs [client/command! (renewing #(do (deref unstick 60000 nil)
                                                     (client/unavailable "/stalled")))]
          (activity/with-claim :nido "ws-6" base
            (fn []
              (activity/on-lapse! #(deliver stopped :ended))
              (is (= :still-running (deref stopped 1000 :still-running))
                  "a core that does not answer is waited out, never read as a refusal")
              (is (false? (activity/lapsed?)))))))
      (finally (deliver unstick true)))))

(deftest a-renewal-refused-after-an-outage-lapses-and-says-since-when
  (let [stopped (promise)
        down?   (atom true)
        real    client/command!]
    (binding [activity/*lease-ms* 400 activity/*renew-ms* 100]
      (with-redefs [client/command! (fn [k key c]
                                      (if (and @down? (= :renew-review-claim (:command c)))
                                        (client/unavailable "/nowhere")
                                        (real k key c)))]
        (activity/with-claim :nido "ws-4" base
          (fn []
            (activity/on-lapse! #(deliver stopped :ended))
            (Thread/sleep 600)
            ;; Its lease ran out, no start resumed it, the core lapsed it, and another run took
            ;; the workstream.
            (control-lapses! "ws-4")
            (held-elsewhere! "ws-4" "other")
            (reset! down? false)
            (is (= :ended (deref stopped 5000 :still-running)))
            (is (true? (activity/lapsed?)))
            (is (re-find #"refused its renewal as no longer held \(other holds it\); \d+ renewals sent since the last grant; the core went unanswered from \d{4}-"
                         (activity/lapse-cause)))))))))

(deftest a-renewal-answered-with-an-error-is-asked-again-never-a-lapse
  ;; What the core answers a command its writer could not commit (SQLITE_BUSY).
  (let [stopped (promise)
        busy?   (atom true)
        real    client/command!]
    (binding [activity/*lease-ms* 400 activity/*renew-ms* 100]
      (with-redefs [client/command! (fn [k key c]
                                      (if (and @busy? (= :renew-review-claim (:command c)))
                                        {:error "[SQLITE_BUSY] not committed"}
                                        (real k key c)))]
        (activity/with-claim :nido "ws-2" base
          (fn []
            (activity/on-lapse! #(deliver stopped :ended))
            (is (= :still-running (deref stopped 1200 :still-running))
                "three leases of errors stop nothing")
            (reset! busy? false)
            (Thread/sleep 600)
            (is (false? (activity/lapsed?)) "granted again once the core commits")
            (is (= "review-abc" (:loop (core-claim-of "ws-2"))) "and the core still holds it for the run")))))))

(deftest a-refusal-names-the-error-the-core-last-answered
  (let [stopped (promise)
        n       (atom 0)]
    (binding [activity/*lease-ms* 60000 activity/*renew-ms* 100]
      (with-redefs [client/command! (renewing #(if (= 1 (swap! n inc))
                                                 {:error "[SQLITE_BUSY] not committed"}
                                                 {:refused {:reason :claim-not-held
                                                            :holder {:loop "other"}}}))]
        (activity/with-claim :nido "ws-2" base
          (fn []
            (activity/on-lapse! #(deliver stopped :ended))
            (is (= :ended (deref stopped 5000 :still-running)))
            (is (re-find #"^the core refused its renewal as no longer held \(other holds it\); 2 renewals sent since the last grant; the core last answered \"\[SQLITE_BUSY\] not committed\"; the core went unanswered from \d{4}-"
                         (activity/lapse-cause)))))))))

(deftest a-renewal-refused-as-not-held-lapses-at-once
  (let [stopped (promise)]
    (binding [activity/*lease-ms* 60000 activity/*renew-ms* 100]
      (with-redefs [client/command! (renewing (constantly {:refused {:reason :claim-not-held
                                                                     :holder {:loop "other"}}}))]
        (activity/with-claim :nido "ws-1" base
          (fn []
            (activity/on-lapse! #(deliver stopped :ended))
            (is (= :ended (deref stopped 5000 :still-running)) "long before its own lease ends")
            (is (= "the core refused its renewal as no longer held (other holds it); 1 renewal sent since the last grant"
                   (activity/lapse-cause)))))))))

(defn- suspending
  "Run `f` with a `suspend!` of `ms` that holds the heartbeat between two of its ticks while the
   clock runs on, as a host suspend does: its next look at the clock is the first after the pause.
   Holds whatever reads the clock meanwhile, so the work reads nothing of the claim until it ends."
  [f]
  (let [held (atom nil)
        real-now @#'activity/now-ms]
    (with-redefs-fn {#'activity/now-ms (fn [] (some-> @held deref) (real-now))}
      #(f (fn [ms] (let [p (promise)]
                     (reset! held p)
                     (Thread/sleep (long ms))
                     (reset! held nil)
                     (deliver p true)))))))

(deftest a-holder-that-slept-past-its-lease-renews-on-waking-and-keeps-its-claim
  (let [stopped (promise)]
    (binding [activity/*lease-ms* 400 activity/*renew-ms* 100]
      (suspending
        (fn [suspend!]
          (activity/with-claim :nido "ws-1" base
            (fn []
              (activity/on-lapse! #(deliver stopped :ended))
              (Thread/sleep 300)
              (suspend! 1500)
              (is (= "review-abc" (:run-id (activity/read-live :nido "ws-1")))
                  "the lease ran out while it slept, and the claim holds until the core lapses it")
              (is (= :still-running (deref stopped 1000 :still-running))
                  "a lease run out while the host slept is no lapse")
              (is (false? (activity/lapsed?)))
              (is (= "review-abc" (:run-id (activity/read-live :nido "ws-1")))
                  "the core granted again the holder it still named"))))))))

(deftest a-holder-that-wakes-to-find-its-claim-taken-lapses-and-says-it-slept
  (let [stopped (promise)]
    (binding [activity/*lease-ms* 400 activity/*renew-ms* 100]
      (suspending
        (fn [suspend!]
          (activity/with-claim :nido "ws-3" base
            (fn []
              (activity/on-lapse! #(deliver stopped :ended))
              (Thread/sleep 300)
              (let [taker (future (Thread/sleep 1000) (control-lapses! "ws-3") (held-elsewhere! "ws-3" "other"))]
                (suspend! 1500)
                @taker)
              (is (= :ended (deref stopped 5000 :still-running)))
              ;; The pause it reports is the gap between two heartbeat ticks: the 1.5 s suspend
              ;; plus however late the next tick ran, which a loaded host can push past 2.5 s.
              (is (re-find #"^the core refused its renewal as no longer held \(other holds it\); the holder did not run for \d+s from \d{4}-\S+ \(host suspended or frozen\); 1 renewal sent since the last grant; the core went unanswered from"
                           (activity/lapse-cause))))))))))

(deftest a-pause-that-falls-in-a-renewal-is-still-a-pause
  ;; The host suspends while a renewal is in flight: the core grants it, and the clock read after
  ;; that answer is the first after the pause. The pause is measured from the tick that sent the
  ;; renewal, not lost behind it, so a refusal on waking says the holder slept.
  (let [stopped  (promise)
        armed    (atom false)
        held     (atom nil)
        real-now @#'activity/now-ms
        real     client/command!]
    (binding [activity/*lease-ms* 400 activity/*renew-ms* 100]
      (with-redefs-fn
        {#'activity/now-ms (fn [] (some-> @held deref) (real-now))
         #'client/command!
         (fn [k key command]
           (let [o (real k key command)]
             (when (and (= :renew-review-claim (:command command)) (compare-and-set! armed true false))
               ;; the suspend begins before this answer reaches the heartbeat
               (let [p (promise)]
                 (reset! held p)
                 (future (Thread/sleep 1500) (reset! held nil) (deliver p true))))
             o))}
        (fn []
          (activity/with-claim :nido "ws-9" base
            (fn []
              (activity/on-lapse! #(deliver stopped :ended))
              (Thread/sleep 300)
              (reset! armed true)
              @(future (Thread/sleep 1000) (control-lapses! "ws-9") (held-elsewhere! "ws-9" "other"))
              (is (= :ended (deref stopped 5000 :still-running)))
              (is (re-find #"^the core refused its renewal as no longer held \(other holds it\); the holder did not run for \d+s from \d{4}-\S+ \(host suspended or frozen\); 1 renewal sent since the last grant; the core went unanswered from"
                           (str (activity/lapse-cause)))))))))))

(deftest a-dead-holders-claim-lapses-without-anyone-releasing-it
  (let [k (client/ws-key :nido "ws-5")]
    (client/command! k "dead" {:command :take-review-claim :loop "dead" :kind :diff-review
                               :now (System/currentTimeMillis) :lease-ms 300})
    (is (activity/refused? (activity/with-claim :nido "ws-5" base (constantly :ran))))
    (control-lapses! "ws-5")
    (is (some? (activity/read-live :nido "ws-5")) "not before its lease has passed")
    (is (wait-until #(do (control-lapses! "ws-5") (nil? (activity/read-live :nido "ws-5"))) 5000))
    (is (nil? (activity/read-live :nido "ws-5")))
    (is (= :ran (activity/with-claim :nido "ws-5" base (constantly :ran))))))

(deftest a-core-that-cannot-answer-runs-nothing
  (let [ran (atom false)]
    (with-redefs [client/command! (fn [& _] (client/unavailable "/nowhere"))]
      (is (= :unreachable (:core (ex-data (try (activity/with-claim :nido "ws-1" base #(reset! ran true))
                                                (catch clojure.lang.ExceptionInfo e e)))))))
    (is (false? @ran))))
