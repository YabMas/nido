(ns nido.boot.intake-test
  "An arrival becomes core commands: a spawning fire opens its trigger's unit, with the skill as
   its first turn; a re-emit while that unit works opens nothing; a queue-mode fire pens the
   workstream and opens nothing in the core."
  (:require
   [babashka.fs :as fs]
   [babashka.process :as p]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.boot.intake :as intake]
   [nido.core.domain :as d]
   [nido.coordinator.daemon.halt :as halt]
   [nido.coordinator.work.core :as wcore]
   [malli.core :as m]
   [nido.coordinator.daemon.halt :as halt]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.triggers :as triggers]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.source.events :as events]
   [nido.coordinator.source.queue :as queue]
   [nido.coordinator.source.registry :as sources]
   [nido.coordinator.work :as work]
   [nido.platform.core :as core]
   [nido.platform.project :as project]
   [nido.test.fake-core :as fake-core]))

(def ^:private due-all
  "Every instance these tests plan, read due by their census."
  ["g@a" "g@b" "g@quiz"])

(defn- with-home [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))
                    project/list-projects (fn [] {"brian" {:directory (str tmp)}})]
        (cstate/ensure-dirs!)
        (fake-core/with-fake-core f))
      ;; A source's cursor write can still be renaming its .tmp into place as the home is deleted;
      ;; a file vanishing mid-walk, or appearing in a directory the walk already emptied, is that
      ;; race, not a failure — walk again.
      (finally (loop [n 5]
                 (when (try (fs/delete-tree tmp) false
                            (catch java.nio.file.NoSuchFileException e
                              (if (pos? n) true (throw e)))
                            (catch java.nio.file.DirectoryNotEmptyException e
                              (if (pos? n) true (throw e))))
                   (Thread/sleep 50)
                   (recur (dec n))))))))

(def ^:private triage
  {:name :triage :skill :triage-bug :payload "{{event/id}} {{event/title}}"
   :source {:type :manual}})

(defn- fire [trigger payload] {:project :brian :trigger trigger :payload payload})

(defn- the-ws [] (ws/find-by-ref :brian :notion "BR-9"))

(deftest a-fire-opens-its-triggers-unit-with-the-skill-as-first-turn
  (with-home
    (fn [c]
      (is (= :opened (work/open-fire! (fire (assoc triage :skill :fix) {:id "BR-9" :title "Crash"}))))
      (let [w (the-ws)
            st (get @(:states c) (str "brian/" (:id w)))
            [u & more] (vals (:units st))]
        (is (nil? more))
        (is (= "triage" (:trigger u)))
        (is (= {:spec {:instructions "/fix BR-9 Crash"}} (:first-job u)))
        (is (= {:status :none} (:session u)) "the core provisions its session before the first turn")
        (testing "a re-emit while the unit is open opens nothing"
          (is (= :running (work/open-fire! (fire (assoc triage :skill :fix) {:id "BR-9" :title "Crash"}))))
          (is (= 1 (count (:units (get @(:states c) (str "brian/" (:id w)))))))))
      (testing "a source that works a ref once opens nothing on a ref it has a workstream for"
        (is (= :settled (work/open-fire! (fire (assoc triage :name :other)
                                                 {:id "BR-9" :once-per-ref? true}))))))))

(deftest a-phoned-home-fire-is-answered-after-its-unit-has-ended
  ;; The phonehome source keys each event by its message's id, so a replay is the same event.
  (with-home
    (fn [c]
      (let [defect (assoc triage :name :phonehome-defect :skill :fix-nido-defect)
            msg    {:id "BR-9" :kind "defect" :title "Crash"}
            fire   (fn [t p] (assoc (fire t p) :event-id (:id p)))]
        (is (= :opened (work/open-fire! (fire defect msg))))
        (let [k (str "brian/" (:id (the-ws)))]
          ;; The first fix ends before intake, restarted after a crash, emits the message again.
          (swap! (:states c) update-in [k :units]
                 update-vals #(assoc % :status :finished))
          (is (= :opened (work/open-fire! (fire defect msg))) "answered with the first fire's outcome")
          (is (= 1 (count (get-in @(:states c) [k :units])))
              "the message's replay opens no second fix"))))))

(deftest a-display-payload-key-does-not-merge-two-events
  ;; :payload-key may name a display field; two events sharing its value are still two events.
  (with-home
    (fn [c]
      (let [t (assoc triage :payload-key :title)]
        (is (= :opened (work/open-fire! (fire t {:id "BR-9" :title "Crash"}))))
        (is (= :opened (work/open-fire! (fire t {:id "BR-10" :title "Crash"}))))
        (let [w10 (ws/find-by-ref :brian :notion "BR-10")]
          (is (some? w10))
          (is (= 1 (count (:units (get @(:states c) (str "brian/" (:id w10))))))
              "the second event's workstream has its own unit"))))))

(deftest a-queue-mode-fire-pens-and-opens-nothing
  (with-home
    (fn [c]
      (#'intake/route-fire! (fire (assoc triage :intake :queue :skill :fix) {:id "BR-9" :title "Crash"}))
      (is (some? (the-ws)) "penned for the person")
      (is (empty? @(:states c)) "the core is told nothing until the person promotes it"))))

(deftest a-once-per-ref-fire-cut-off-after-its-workstream-is-completed-on-replay
  ;; [fire-key-from-event]: the workstream this fire made is its own birth, not an earlier
  ;; reaction the once-per-ref guard reads as settled — dispatched again, it opens its unit.
  (with-home
    (fn [c]
      (let [routed (assoc (fire (assoc triage :skill :fix) {:id "BR-9" :title "Crash" :once-per-ref? true})
                          :event-id "C1|1.0")
            act!   nido.coordinator.work.core/act!]
        (with-redefs [nido.coordinator.work.core/act! (fn [& _] (throw (ex-info "cut off" {})))]
          (is (thrown? Exception (work/open-fire! routed))))
        (is (some? (the-ws)) "its workstream was made before the cut")
        (with-redefs [nido.coordinator.work.core/act! act!]
          (is (= :opened (work/open-fire! routed)) "the interrupted fire is completed, not :settled"))
        (is (= 1 (count (:units (get @(:states c) (str "brian/" (:id (the-ws))))))))
        (testing "another fire on the ref is still settled by it"
          (is (= :settled (work/open-fire! (assoc routed :event-id "C1|2.0")))))))))

(deftest a-fire-cut-off-before-its-birth-is-activated-is-completed-on-replay
  (with-home
    (fn [c]
      (let [routed (assoc (fire (assoc triage :skill :fix) {:id "BR-9" :title "Crash"}) :event-id "e1")
            append ws/append-entry!]
        (with-redefs [ws/append-entry! (fn [p id e body]
                                         (if (= :activated (:kind e)) (throw (ex-info "cut off" {})) (append p id e body)))]
          (is (thrown? Exception (work/open-fire! routed))))
        (is (empty? (:entries (the-ws))) "made, and cut off before its :activated")
        (is (= :opened (work/open-fire! routed)))
        (is (= 1 (count (ws/entries-of :brian (:id (the-ws)) :activated))) "born activated, as it chose")
        (is (= 1 (count (:units (get @(:states c) (str "brian/" (:id (the-ws))))))))))))

(deftest a-pen-cut-off-after-its-workstream-is-completed-on-replay
  (with-home
    (fn [_]
      (let [routed (assoc (fire (assoc triage :intake :queue :skill :fix) {:id "BR-9" :title "Crash"})
                          :event-id "e1")
            append ws/append-entry!]
        (with-redefs [ws/append-entry! (fn [p id e body]
                                         (if (= :stage-set (:kind e)) (throw (ex-info "cut off" {})) (append p id e body)))]
          (is (thrown? Exception (work/enqueue-inbox! routed))))
        (work/enqueue-inbox! routed)
        (is (= [:incoming] (map :stage (ws/entries-of :brian (:id (the-ws)) :stage-set)))
            "the replay pens it")
        (work/enqueue-inbox! routed)
        (is (= 1 (count (ws/entries-of :brian (:id (the-ws)) :stage-set))) "and pens it once")))))

(deftest a-fire-of-a-run-trigger-starts-a-run-and-no-workstream
  (with-home
    (fn [c]
      (let [groom {:name :review-queue :skill :review-queue :payload "Groom ({{event/id}})."
                   :source {:type :manual} :run? true :session-profile :lite
                   :session-name-prefix "review-queue-"}]
        (#'intake/route-fire! (fire groom {:id "nightly-2026-11-25" :nightly "true"}))
        (let [[[k st] & more] (seq @(:states c))
              id (get-in st [:unit-of-work :id])
              u  (get-in st [:units id])]
          (is (nil? more) "one stream, and it is the run's")
          (is (= (str "work:brian/" id) k))
          (is (re-matches #"review-queue-[0-9a-f]{8}" id))
          (is (= {:trigger "review-queue" :profile :lite :payload {:id "nightly-2026-11-25" :nightly "true"}}
                 (select-keys (:unit-of-work st) [:trigger :profile :payload])))
          (is (= :lite (:profile u)) "its session is made with the trigger's profile")
          (is (false? (get-in u [:first-job :spec :ask?])) "it has nobody to ask")
          (is (.startsWith ^String (get-in u [:first-job :spec :instructions]) "/review-queue Groom (nightly-2026-11-25)."))
          (is (.contains ^String (get-in u [:first-job :spec :instructions]) "{{path/artifacts}}")
              "its turn is told where its artifacts go…")
          (is (= (str (cstate/run-artifacts-dir id)) (get-in u [:first-job :spec :paths "artifacts"]))
              "…by a path kept whole beside the text")
          (is (fs/directory? (cstate/run-artifacts-dir id)))
          (is (nil? (ws/find-by-ref :brian :notion "nightly-2026-11-25")) "no workstream is made for it"))
        (testing "the same fire again starts no second run"
          (#'intake/route-fire! (fire groom {:id "nightly-2026-11-25" :nightly "true"}))
          (is (= 1 (count @(:states c)))))))))

(deftest a-run-records-the-envelope-that-fired-it-whatever-its-payload-claims
  (let [groom {:name :review-queue :skill :review-queue :payload "Groom ({{event/id}})."
               :source {:type :manual} :run? true :session-profile :lite}
        recorded (fn [routed]
                   (with-home
                     (fn [c]
                       (#'intake/route-fire! routed)
                       (:payload (:unit-of-work (first (vals @(:states c))))))))]
    (is (= {:id "n" :fired-by "envelope-1"}
           (recorded (assoc (fire groom {:id "n" :fired-by "someone-else"}) :event-id "envelope-1"))))
    (is (= {:id "n"} (recorded (fire groom {:id "n" :fired-by "someone-else"})))
        "a fire with no envelope identity records none, whatever it says")))

;; ── one event, one fire ──────────────────────────────────────────────────────

(def ^:private watched
  {:name :watch :skill :fix :payload "{{event/id}}" :source {:type :test-src :view :bugs}
   :limits {:budget "1h"}})

(defn- deliver-bug! []
  (sources/emit-broadcast! {:type :test-src :source-config {:type :test-src :view :bugs :project :brian}
                            :event-id "page-1@2026-11-26T10:00:00Z"
                            :payload {:id "BR-9" :title "Crash"}}))

(deftest one-external-event-delivered-twice-fires-once
  (with-home
    (fn [c]
      (sources/register-source! {:type :test-src :schema [:map] :events [:map]
                                 :start! (fn [_ _] {:stop! (fn [])})})
      (let [tbp {:brian [watched]}
            units #(count (:units (get @(:states c) (str "brian/" (:id (the-ws))))))]
        (is (= :delivered (deliver-bug!)))
        (is (= :duplicate (deliver-bug!)) "a retry of the delivery, a reconnect, push beside poll")
        (intake/dispatch-claims! tbp)
        (is (= 1 (units)) "one fire")
        (is (= :duplicate (deliver-bug!)) "and its identity stays taken once dispatched")
        (intake/dispatch-claims! tbp)
        (is (= 1 (units)))
        (testing "an envelope dispatched again whole — a host stopped part-way — repeats as a no-op"
          (let [env {:id "page-1@2026-11-26T10:00:00Z"
                     :broadcast {:type :test-src :source-config {:type :test-src :view :bugs :project :brian}
                                 :payload {:id "BR-9" :title "Crash"}}}]
            ;; the unit is closed meanwhile, so no :running guard stands in front of the key
            (swap! (:states c) update (str "brian/" (:id (the-ws)))
                   (fn [st] (update st :units update-vals #(assoc % :status :closed))))
            (intake/dispatch! env tbp)
            (is (= 1 (units)) "keyed by its target and the envelope's identity")))))))

(deftest a-failed-dispatch-stops-no-other-and-is-taken-back-on-the-next-pass
  (with-home
    (fn [_]
      (sources/register-source! {:type :test-src :schema [:map] :events [:map]
                                 :start! (fn [_ _] {:stop! (fn [])})})
      (let [sc       {:type :test-src :view :bugs :project :brian}
            deliver! (fn [sc id] (sources/emit-broadcast! {:type :test-src :source-config sc
                                                           :event-id id :payload {:id id}}))
            seen     (atom [])
            fail?    (atom true)]
        (deliver! sc "a") (deliver! sc "b")
        (with-redefs [intake/dispatch! (fn [env _]
                                         (when (and (= "a" (:id env)) @fail?)
                                           (reset! fail? false)
                                           (throw (ex-info "transient" {})))
                                         (swap! seen conj (:id env)))]
          (intake/dispatch-claims! {})
          (is (= ["b"] @seen) "a later envelope of the same source-config is dispatched in the same pass")
          (is (= #{"a"} (set (map :id (queue/claimed)))) "the failed one stays claimed")
          (intake/dispatch-claims! {})
          (is (= ["b" "a"] @seen) "and is dispatched on the next pass")
          (is (empty? (queue/claimed))))))))

;; [a-halt-stops-the-dispatch-under-way]: the halt is recorded as the first thing starts, so the
;; pass under way has more to start in the same envelope and another envelope behind it.
(deftest a-halt-recorded-between-two-starts-stops-the-dispatch-pass-there
  (with-home
    (fn [c]
      (sources/register-source! {:type :test-src :schema [:map] :events [:map]
                                 :start! (fn [_ _] {:stop! (fn [])})})
      (let [tbp     {:brian [watched (assoc watched :name :second)]}
            open    work/open-reaction!
            started (atom [])
            units   #(reduce + (map (comp count :units) (vals @(:states c))))]
        (doseq [n [1 2]]
          (sources/emit-broadcast! {:type :test-src :source-config {:type :test-src :view :bugs :project :brian}
                                    :event-id (str "e" n) :payload {:id (str "BR-" n) :title "Crash"}}))
        (with-redefs [work/open-reaction! (fn [routed]
                                            (let [r (open routed)]
                                              (when (= :opened (:result r))
                                                (swap! started conj [(:event-id routed) (-> routed :trigger :name)]))
                                              (when (= 1 (count @started)) (halt/halt! {:source :user}))
                                              r))]
          (let [out (with-out-str (binding [*err* *out*] (intake/dispatch-claims! tbp)))]
            (is (= [1 1] [(count @started) (units)]) "nothing starts after the halt is recorded")
            (is (= #{"e1" "e2"} (set (map :id (queue/claimed)))) "both events stay due")
            (is (empty? (queue/refused)) "and neither is a dispatch that threw")
            (is (not (str/includes? out "dispatch failed"))))
          (intake/dispatch-claims! tbp)
          (is (= 1 (count @started)) "nor does a pass made while it stands")
          (halt/resume!)
          (intake/dispatch-claims! tbp)
          (is (empty? (queue/claimed)))
          (is (= #{["e1" :watch] ["e1" :second] ["e2" :watch] ["e2" :second]} (set @started)))
          (is (= 4 (units)) "one unit for each trigger and event, the one opened before the halt opened once"))))))

(deftest a-thrown-dispatch-is-kept-with-the-refusal-under-its-wrapper
  ;; [refused-dispatch-shown]: a consumer that aggregates or wraps the core's refusal on its way
  ;; out still has that refusal listed, not only its own words.
  (with-home
    (fn [_]
      (sources/register-source! {:type :test-src :schema [:map] :events [:map]
                                 :start! (fn [_ _] {:stop! (fn [])})})
      (sources/emit-broadcast! {:type :test-src :source-config {:type :test-src :project :brian}
                                :event-id "a" :payload {:id "a"}})
      (with-redefs [intake/dispatch! (fn [_ _]
                                       (let [agg (ex-info "notion-sync: p1 not settled on [\"ws-1\"]" {})]
                                         (.addSuppressed agg (ex-info "wrapped"
                                                                      {} (ex-info "unit u1 already retracted" {})))
                                         (throw agg)))]
        (intake/dispatch-claims! {})
        (let [{:keys [refusal]} (first (queue/refused))]
          (is (re-find #"not settled on" refusal))
          (is (re-find #"unit u1 already retracted" refusal) "the core's refusal is kept"))))))

(deftest the-host-starts-and-stops-instances-and-never-calls-into-one
  (with-home
    (fn [_]
      (let [started (atom []) stopped (atom 0)]
        (sources/register-source! {:type :test-push :schema [:map] :events [:map]
                                   :start! (fn [sc deliver]
                                             (swap! started conj [sc deliver])
                                             {:stop! #(swap! stopped inc)})})
        (let [t   {:name :push :skill :fix :payload "{{event/id}}" :source {:type :test-push :x 1}
                   :limits {:budget "1h"}}
              tbp {:brian [t]}]
          (#'intake/reconcile-sources! tbp)
          (#'intake/reconcile-sources! tbp)
          (is (= 1 (count @started)) "one instance per source-config, started once")
          (let [[[sc deliver]] @started]
            (is (= {:type :test-push :x 1 :project :brian} sc))
            (is (= :delivered (deliver {:type :test-push :source-config sc :event-id "e1"
                                        :payload {:id "BR-9"}}))
                "the instance delivers when it decides to, through deliver!"))
          (#'intake/reconcile-sources! {:brian []})
          (is (= 1 @stopped) "a source no trigger wants any more is stopped")
          (let [[[sc deliver]] @started]
            (is (= :failed (deliver {:type :test-push :source-config sc :event-id "e2"
                                     :payload {:id "BR-10"}}))
                "a pass its adapter still had in flight delivers nothing once it is stopped"))
          (#'intake/stop-sources! (keys @@#'intake/!sources) (fn [])))))))

;; [halt-is-downtime]: the tick that sees a halt returns with nothing of a source running: a pass
;; under way in a polling adapter is waited for, and what it hands over meanwhile is delivered nowhere.
(deftest a-halt-ends-the-pass-under-way-before-the-tick-returns
  (with-home
    (fn [_]
      (let [entered (promise) release (promise) ended (atom 0) beats (atom []) answers (atom [])
            slow? (atom true) taken (atom nil)]
        (sources/register-source!
         {:type :test-poll :schema [:map] :events [:map]
          :start! (fn [sc deliver]
                    (reset! taken deliver)
                    (sources/poller sc (fn [_]
                                         (when (compare-and-set! slow? true false)
                                           (clojure.core/deliver entered true)
                                           ;; a platform's answer an interrupt does not cut short
                                           (while (not (realized? release))
                                             (try (Thread/sleep 20) (catch InterruptedException _ nil)))
                                           (swap! answers conj (deliver {:type :test-poll :source-config sc
                                                                         :event-id "e1" :payload {:id "e1"}}))
                                           (swap! ended inc))
                                         {:result :ok :state {}})
                                    {}))})
        (let [tbp {:brian [{:name :poll :skill :fix :payload "p" :source {:type :test-poll :poll "1h"}
                            :limits {:budget "1h"}}]}]
          (with-redefs [intake/load-all-triggers        (constantly tbp)
                        intake/off-the-loop             (fn [& _])
                        intake/record-running-sources!  (fn [])
                        intake/heartbeat!               (fn [h?] (swap! beats conj h?))]
            (intake/tick!)
            (is (deref entered 5000 nil) "the instance's first pass is under way")
            (halt/halt! {:source :user})
            (let [{:keys [source-config]} (first (filter #(= :test-poll (:type (:source-config %)))
                                                         (vals @@#'intake/!sources)))]
              (is (= :failed (@taken {:type :test-poll :source-config source-config
                                      :event-id "e0" :payload {:id "e0"}}))
                  "nothing is taken from the moment of the halt, before a tick has seen it"))
            (let [tick (future (intake/tick!))]
              (is (= ::running (deref tick 1500 ::running)) "the tick waits for the pass")
              (is (< 1 (count (filter true? @beats))) "and the host's heart beats meanwhile")
              (deliver release true)
              (is (not= ::running (deref tick 10000 ::running)))
              (is (= 1 @ended) "the pass has ended when the tick returns")
              (is (= [:failed] @answers) "what it handed over after the halt was not taken")
              (is (empty? @@#'intake/!sources)))
            (halt/resume!)
            (intake/tick!)
            ;; beside the host's own drain census and main watcher, where those are registered
            (is (= 1 (:test-poll (frequencies (map (comp :type :source-config) (vals @@#'intake/!sources)))))
                "resumed, its instance is started again, once"))
          (#'intake/stop-sources! (keys @@#'intake/!sources) (fn [])))))))

(deftest a-stop-that-never-answers-holds-the-host-for-its-limit-only
  (with-home
    (fn [_]
      (let [never (promise) stopped (atom 0)]
        (sources/register-source! {:type :test-stuck :schema [:map] :events [:map]
                                   :start! (fn [sc _] {:stop! #(if (:stuck sc) @never (swap! stopped inc))})})
        (let [t (fn [n stuck] {:name n :skill :fix :payload "p" :limits {:budget "1h"}
                               :source {:type :test-stuck :stuck stuck}})]
          (#'intake/reconcile-sources! {:brian [(t :a true) (t :b false)]})
          (let [err (java.io.StringWriter.) t0 (System/currentTimeMillis)]
            (binding [*out* err *err* err]
              (#'intake/stop-sources! (keys @@#'intake/!sources) (fn []) 200))
            (is (< (- (System/currentTimeMillis) t0) 30000))
            (is (re-find #"still running after its stop" (str err)) "the one that did not answer is said")
            (is (= 1 @stopped) "and holds no other instance's stop back")
            (is (empty? @@#'intake/!sources))))
        (deliver never true)))))

;; [stopping-sources-is-bounded]: an adapter that gives up waiting for its pass before the host does
;; answers its stop, but its instance still runs: the host's log names which one.
(deftest a-poller-outliving-its-own-stop-is-named-in-the-log
  (with-home
    (fn [_]
      (let [entered (promise) release (promise)]
        (sources/register-source!
         {:type :test-outlive :schema [:map] :events [:map]
          :start! (fn [sc _]
                    (sources/poller sc (fn [_]
                                         (when (:stuck sc)
                                           (deliver entered true)
                                           (while (not (realized? release))
                                             (try (Thread/sleep 20) (catch InterruptedException _ nil))))
                                         {:result :ok :state {}})
                                    {:stop-ms (if (:stuck sc) 200 20000)}))})
        (try
          (let [t (fn [n stuck] {:name n :skill :fix :payload "p" :limits {:budget "1h"}
                                 :source {:type :test-outlive :stuck stuck}})]
            (#'intake/reconcile-sources! {:brian [(t :a true) (t :b false)]})
            (is (deref entered 5000 nil))
            (let [key-of (fn [stuck] (some (fn [[k {sc :source-config}]]
                                             (when (and (= :test-outlive (:type sc)) (= stuck (:stuck sc))) k))
                                           @@#'intake/!sources))
                  stuck  (key-of true)
                  quick  (key-of false)
                  err    (java.io.StringWriter.)]
              (binding [*err* err]
                (#'intake/stop-sources! [stuck quick] (fn []) 30000))
              (is (str/includes? (str err) (str "source " stuck " is still running after its stop")))
              (is (not (str/includes? (str err) quick)) "one whose pass ended is not named")))
          (finally
            (deliver release true)
            (#'intake/stop-sources! (keys @@#'intake/!sources) (fn []))))))))

;; [stopping-sources-is-bounded]: a delivery that blocks — on the queue's file lock, say — holds up
;; neither the halt, nor another source's stop, nor the host's heartbeat, and is named in the log.
(deftest a-delivery-that-blocks-does-not-hold-up-a-halt
  (with-home
    (fn [_]
      (let [entered (promise) release (promise) delivers (atom {}) stopped (atom []) beats (atom [])
            event   (fn [sc id] {:type :test-block :source-config sc :event-id id :payload {:id id}})]
        (sources/register-source! {:type :test-block :schema [:map] :events [:map]
                                   :start! (fn [sc deliver!]
                                             (swap! delivers assoc (:n sc) [sc deliver!])
                                             {:stop! #(swap! stopped conj (:n sc))})})
        (let [t   (fn [n] {:name n :skill :fix :payload "p" :limits {:budget "1h"}
                           :source {:type :test-block :n n}})
              tbp {:brian [(t :a) (t :b)]}
              err (java.io.StringWriter.)]
          (with-redefs [intake/load-all-triggers       (constantly tbp)
                        intake/source-configs          (fn [_] [{:type :test-block :n :a :project :brian}
                                                                {:type :test-block :n :b :project :brian}])
                        intake/off-the-loop            (fn [& _])
                        intake/record-running-sources! (fn [])
                        intake/heartbeat!              (fn [h?] (swap! beats conj h?))
                        intake/stops-limit-ms          2500
                        sources/emit-broadcast!        (fn [_] (deliver entered true) @release :delivered)]
            (intake/tick!)
            (let [[sc deliver!] (:a @delivers)
                  blocked       (future (deliver! (event sc "e1")))]
              (is (deref entered 5000 nil) "a delivery is under way, and blocks")
              (let [tick (future (binding [*out* err *err* err] (halt/halt! {:source :user}) (intake/tick!)) :returned)]
                (try
                  (is (= :returned (deref tick 20000 ::held)) "the halted tick returns at its limit")
                  (is (= #{:a :b} (set @stopped)) "every source was asked to stop")
                  (is (< 1 (count (filter true? @beats))) "the host's heart beat meanwhile")
                  (is (re-find #"test-block.* is still running after its stop" (str err)) "and the one that ran on is named")
                  (is (= 1 (count (re-seq #"still running" (str err)))) "it alone")
                  (halt/resume!)
                  (is (= :failed (deref (future (deliver! (event sc "e2"))) 5000 ::held))
                      "a delivery after the close is refused at once, though another is blocked and the halt lifted")
                  (finally (deliver release true))))
              (is (= :delivered (deref blocked 5000 ::held)) "the one under way finishes"))))))))

(deftest a-lane-consumer-receives-its-projects-events-whether-or-not-a-trigger-matches
  (with-home
    (fn [_]
      (let [merged (atom []) assigned (atom []) changed (atom []) status (atom [])]
        (with-redefs [nido.github.config/load-config               (fn [_] {:repo "o/r"})
                      nido.coordinator.lane.github-merge/on-merged!  (fn [p _ pr & _] (swap! merged conj [p (:pr pr)]))
                      nido.coordinator.lane.github-issue-intake/on-assignment! (fn [p i _] (swap! assigned conj [p (:kind i)]))
                      nido.coordinator.lane.notion-sync/load-config   (fn [_] nil)
                      nido.coordinator.lane.notion-sync/on-page-changed! (fn [p e _ & _] (swap! changed conj [p (:page-id e)]))
                      nido.coordinator.lane.notion-sync/on-page-status!  (fn [p e & _] (swap! status conj [p (:br e)]))]
          (doseq [[type payload] [[:github {:kind "pr-merged" :pr "o/r#1"}]
                                  [:github {:kind "issue-assigned" :issue "o/r#2"}]
                                  [:github {:kind "issue-unassigned" :issue "o/r#2"}]
                                  [:notion-pages {:kind "page-changed" :page-id "p1"}]
                                  [:notion-view {:kind "page-status" :lane-only? true :br "BR-1"}]
                                  [:notion-view {:id "BR-1" :title "a view arrival"}]]]
            (intake/dispatch! {:id (str type (:kind payload))
                               :broadcast {:type type :source-config {:type type :project :brian}
                                           :payload payload}}
                              {}))
          (is (= [[:brian "o/r#1"]] @merged) "no trigger is configured, and the merge still reaches the Lane")
          (is (= [[:brian "issue-assigned"] [:brian "issue-unassigned"]] @assigned))
          (is (= [[:brian "p1"]] @changed))
          (is (= [[:brian "BR-1"]] @status) "a view's page-status reaches the Lane; its arrival does not"))))))

(deftest a-github-instance-is-one-repository-s
  ;; The cursor and the snapshot of issue numbers belong to the repository observed: github.edn
  ;; naming another repository is another instance, with a state of its own.
  (nido.coordinator.source.github/register!)
  (let [configs (fn [repo]
                  (with-redefs [nido.github.config/load-config (fn [_] {:repo repo})
                                nido.coordinator.lane.notion-sync/load-config (fn [_] nil)]
                    (filter #(= :github (:type %)) (#'intake/source-configs {:brian []}))))
        [a] (configs "o/a")
        [b] (configs "o/b")]
    (is (= "o/a" (:repo a)))
    (is (not= (sources/state-key a) (sources/state-key b)))))


;; ── a drain fire ─────────────────────────────────────────────────────────────

(deftest a-drain-fire-cut-off-before-its-slice-is-recorded-makes-no-second-slice
  (with-home
    (fn [_]
      ;; Registered here: the registry is process-wide and another namespace's test may reset it.
      ((requiring-resolve 'nido.coordinator.source.drain/register!) {:read (fn [_ _] {:failed :reading-failed})})
      (let [drain       (requiring-resolve 'nido.coordinator.record.drain/start-drain!)
            approve!    (requiring-resolve 'nido.coordinator.record.drain/approve-recipe!)
            propose!    (requiring-resolve 'nido.coordinator.record.drain/propose-recipe!)
            census!     (requiring-resolve 'nido.coordinator.record.drain/record-census!)
            plan!       (requiring-resolve 'nido.coordinator.record.drain/plan-slice!)
            slice-birth (requiring-resolve 'nido.coordinator.record.drain/slice-birth)
            d    ((requiring-resolve 'nido.test.drain-claim/claimed!) :brian (drain :brian {:established-by {:commit "abcdef1"} :exit "x"}))
            v    (approve! :brian d (propose! :brian d {:reason "r" :recipe {:steps ["s"] :ready-gates ["g"]
                                                                            :standing-orders []
                                                                            :counter {:command "c"}}}))
            c    (census! :brian d {:recipe v :remaining 3 :due due-all})
            p    (plan! :brian d {:instances ["g@a"] :rests-on [] :census c})
            id   (str d "/start/" p)
            fire {:adapter :drain :id id :project "brian" :drain d :kind "start-slice" :plan p}
            slices #(count (filter (fn [w] (some? (slice-birth (ws/read-ws :brian (:id w)))))
                                   (ws/project-records :brian)))
            orig ws/appending-drain!]
        (with-redefs [nido.coordinator.lane.drain/wake-pending? (constantly false)]
          (is (= :delivered (sources/emit-broadcast! {:type :drain :source-config {:type :drain :project :brian}
                                                      :event-id id :payload fire})))
          ;; Cut off after the slice is made and born, before the drain records it started.
          (with-redefs [ws/appending-drain! (fn [proj ws-id f]
                                              (if (= ws-id d)
                                                (orig proj ws-id #(f (assoc % :append! (fn [_] (throw (ex-info "cut off" {}))))))
                                                (orig proj ws-id f)))]
            (intake/dispatch-claims! {}))
          (is (= 1 (slices)) "the slice was made before the stop")
          (intake/dispatch-claims! {})
          (is (= 1 (slices)) "dispatched again, it completes that slice rather than making another")
          (is (= 1 (count (filter #(= p (:plan %)) (nido.coordinator.record.drain/slices (ws/read-ws :brian d)))))))))))

(deftest two-drain-fires-make-two-slices
  (with-home
    (fn [_]
      ;; Registered here: the registry is process-wide and another namespace's test may reset it.
      ((requiring-resolve 'nido.coordinator.source.drain/register!) {:read (fn [_ _] {:failed :reading-failed})})
      (let [rd   #(requiring-resolve (symbol "nido.coordinator.record.drain" %))
            d    ((requiring-resolve 'nido.test.drain-claim/claimed!) :brian ((rd "start-drain!") :brian {:established-by {:commit "abcdef1"} :exit "x"}))
            v    ((rd "approve-recipe!") :brian d ((rd "propose-recipe!") :brian d
                                                   {:reason "r" :recipe {:steps ["s"] :ready-gates ["g"]
                                                                         :standing-orders []
                                                                         :counter {:command "c"}}}))
            c    ((rd "record-census!") :brian d {:recipe v :remaining 3 :due due-all})
            plans (vec (for [site ["a" "b"]] ((rd "plan-slice!") :brian d {:instances [(str "g@" site)] :rests-on [] :census c})))]
        (with-redefs [nido.coordinator.lane.drain/wake-pending? (constantly false)]
          (doseq [p plans
                  :let [id (str d "/start/" p)]]
            (is (= :delivered (sources/emit-broadcast!
                               {:type :drain :source-config {:type :drain :project :brian} :event-id id
                                :payload {:adapter :drain :id id :project "brian" :drain d
                                          :kind "start-slice" :plan p}}))))
          (intake/dispatch-claims! {})
          (let [started ((rd "slices") (ws/read-ws :brian d))]
            (is (= (set plans) (set (map :plan started))) "each plan's fire started its own slice")
            (is (= 2 (count (set (map :ws-id started)))) "two slices, not one reused")))))))

;; ── the built-in triggers ───────────────────────────────────────────────────

(def ^:private with-builtins #'intake/with-builtins)

(defn- names [ts] (set (map :name ts)))

(deftest every-clutch-builds-in-recovery-filtered-to-its-project
  (let [ts (with-builtins :brian [] {:nido? true})
        r  (first (filter #(= :session-recovery (:name %)) ts))]
    (is (= {:project "brian"} (:filter r)))
    (is (= :recover-session (:skill r)))))

(deftest a-declared-trigger-on-a-reserved-source-is-dropped
  (let [declared [{:name :my-recovery :source {:type :session-failure}}
                  {:name :my-phone :source {:type :phonehome}}
                  {:name :triage :source {:type :manual}}]]
    (is (= #{:triage :session-recovery} (names (with-builtins :brian declared {:nido? true}))))))

(deftest outside-the-home-holding-nido-only-recovery-is-built-in
  (let [declared [{:name :improvement-sweep :source {:type :improvement-sweep}}]]
    (is (= #{:session-recovery :improvement-sweep}
           (names (with-builtins :brian declared {:nido? false})))
        "a trigger declared on the retired sweep's source is kept as declared")
    (#'intake/register-sources!)
    (is (not-any? #(= :improvement-sweep (:type %))
                  (#'intake/source-configs {:brian (with-builtins :brian declared {:nido? false})}))
        "and starts no source: no plugin is registered for it")))

(deftest the-nido-project-in-the-mothership-takes-up-a-phoned-home-defect
  (let [ts (with-builtins :nido [] {:nido? true})
        by (into {} (map (juxt :name identity)) (filter #(= :phonehome (-> % :source :type)) ts))]
    (is (= [{:kind "defect"}] (map :filter (vals by))) "a daily report matches no trigger")
    (is (= #{:session-recovery :phonehome-defect :nightly-suite} (names ts))
        "and nothing of the retired sweep is built in")
    (let [body "It broke.\n\nCause c1, held under release r1: f1, f2 — {{event/origin}} as typed\n"]
      (is (= (str "Defect report d1 from clutch brian.\n\n" body)
             (triggers/render-payload (:payload (:phonehome-defect by))
                                      {:id "d1" :kind "defect" :origin "brian" :body body}))
          "its payload names the message and its origin and carries the body whole, as it was sent"))))

(deftest the-nido-project-in-the-mothership-runs-its-suite-nightly
  (let [n (first (filter #(= :nightly-suite (:name %)) (with-builtins :nido [] {:nido? true})))]
    (is (m/validate triggers/Trigger n) "a valid :command trigger")
    (is (= {:type :schedule :at "00:00"} (:source n)) "due daily at 00:00, under the default :catch-up")
    (is (string? (get-in n [:limits :budget])))
    (is (not (false? (:enabled? n))))
    (is (nil? (:skill n)))
    (is (not-any? #(= :nightly-suite (:name %)) (with-builtins :nido [] {:nido? false}))
        "only in the home holding the nido project")
    (is (not-any? #(= :nightly-suite (:name %)) (with-builtins :brian [] {:nido? true})))))

(defn- sh! [dir & argv]
  (let [r (apply p/shell {:dir (str dir) :out :string :err :string :continue true
                          :extra-env {"JJ_USER" "t" "JJ_EMAIL" "t@t"}} argv)]
    (when-not (zero? (:exit r)) (throw (ex-info (str "failed: " (str/join " " argv) "\n" (:err r)) r)))
    (str/trim (:out r))))

(deftest the-nightly-reports-its-commit-tests-it-and-forgets-its-workspace
  ;; Against a scratch origin and a jj clone of it, with `bb` a stub that says where it ran: the
  ;; command's report lines, the commit the workspace sits at, the suite's exit and the workspace's
  ;; fate are the nightly's, whatever the suite does.
  (if-not (and (fs/which "jj") (fs/which "git"))
    (println "nido.boot.intake-test: jj or git is not installed; the nightly's run in a scratch clone is skipped")
    (let [tmp    (fs/create-temp-dir)
          origin (fs/path tmp "origin")
          clone  (fs/path tmp "clone")
          bin    (fs/path tmp "bin")
          script (:command (first (filter #(= :nightly-suite (:name %)) (with-builtins :nido [] {:nido? true}))))]
      (try
        (fs/create-dirs origin)
        (sh! origin "git" "init" "-q" "-b" "main")
        (spit (str (fs/path origin "f")) "1")
        (sh! origin "git" "-c" "user.name=t" "-c" "user.email=t@t" "commit" "-qam" "one" "--allow-empty")
        (sh! origin "git" "add" "f")
        (sh! origin "git" "-c" "user.name=t" "-c" "user.email=t@t" "commit" "-qm" "two")
        (sh! tmp "jj" "git" "clone" (str origin) (str clone))
        ;; a repo whose default fetch names another remote: the nightly fetches origin regardless
        (sh! clone "jj" "git" "remote" "add" "other" (str origin))
        (sh! clone "jj" "config" "set" "--repo" "git.fetch" "other")
        (let [old (sh! origin "git" "rev-parse" "HEAD")]
          ;; origin moves on after the clone: the fetch must see it
          (spit (str (fs/path origin "f")) "2")
          (sh! origin "git" "-c" "user.name=t" "-c" "user.email=t@t" "commit" "-qam" "three")
          (let [new (sh! origin "git" "rev-parse" "HEAD")]
            (fs/create-dirs bin)
            (spit (str (fs/path bin "bb"))
                  (str "#!/bin/sh\necho \"NIDO-REPORT {:subject \\\"bogus\\\"}\"\n"
                       "echo \"ran-at $(jj --ignore-working-copy log -r @- --no-graph -T commit_id) $(cat f)\"\n"
                       "exit 3\n"))
            (fs/set-posix-file-permissions (fs/path bin "bb") "rwxr-xr-x")
            (let [r     (apply p/shell {:dir (str clone) :out :string :err :string :continue true
                                        :extra-env {"PATH" (str bin ":" (System/getenv "PATH"))
                                                    "TMPDIR" (str tmp)}}
                               script)
                  lines (str/split-lines (:out r))
                  reps  (filter #(str/starts-with? % "NIDO-REPORT") lines)]
              (is (= (str "NIDO-REPORT {:subject \"" old "\"}") (first lines))
                  "its first act reports main@origin as the repository holds it")
              (is (= [(str "NIDO-REPORT {:subject \"" old "\"}") (str "NIDO-REPORT {:subject \"" new "\"}")] reps)
                  "then the fetched tip, and no report line after it")
              (is (some #(= (str "ran-at " new " 2") %) lines) "the suite ran at exactly the reported commit")
              (is (some #(str/includes? % "(suite) NIDO-REPORT") lines) "the suite's own report-like line is not a report")
              (is (= 3 (:exit r)) "the suite's exit is the command's")
              (is (not (str/includes? (sh! clone "jj" "workspace" "list") "nido-nightly-"))
                  "its workspace is forgotten")
              (is (empty? (fs/glob tmp "nido-nightly.*")) "and its directory removed"))))
        (finally (fs/delete-tree tmp))))))

(deftest every-source-the-clutch-reserves-is-registered-clutch-wide
  ;; intake starts a reserved source once for the clutch, with no :project on its config;
  ;; deliver! admits such an event only from a plugin registered clutch-wide, so the two must agree
  ;; or every event of the source is quarantined as :no-source-config.
  (#'intake/register-sources!)
  (doseq [t @#'intake/reserved-sources]
    (is (:clutch-wide? (sources/lookup t)) (str t " is reserved for the clutch but not registered clutch-wide"))))

(deftest an-envelope-aimed-at-a-project-the-clutch-lacks-is-quarantined-not-retried
  ;; The brian clutch held review-analysis envelopes aimed at :nido, which it does not register:
  ;; each pass threw a NullPointerException on the routing error and left them claimed, 18k times.
  (with-home
    (fn [_]
      (queue/enqueue! {:target {:project :nido :trigger :review-analysis} :payload {:id "review-1"}})
      (let [out (with-out-str (binding [*err* *out*] (intake/dispatch-claims! {:brian []})))]
        (is (empty? (queue/claimed)) "retired, not left claimed for the next pass")
        (is (empty? (queue/refused)) "not counted as a thrown dispatch")
        (is (str/includes? out "unknown-project"))
        (let [kept (map #(clojure.edn/read-string (slurp (str %))) (fs/list-dir (queue/quarantine-dir)))]
          (is (= [{:error :unknown-project :project :nido}] (map :why kept)) "kept, saying why")
          (is (= {:id "review-1"} (:payload (:value (first kept))))))))))

(deftest an-event-watch-in-any-held-project-is-fired-by-the-source-it-names
  (with-home
    (fn [c]
      (with-redefs [project/list-projects (fn [] {"brian" {} "nido" {}})]
        (let [started (atom [])]
          (reset! @#'intake/!recorded-sources nil)
          (sources/register-source! {:type :test-push :schema [:map] :events [:map]
                                     :start! (fn [sc _] (swap! started conj sc) {:stop! (fn [])})})
          (let [tbp {:brian [{:name :push :skill :fix :payload "{{event/id}}" :source {:type :test-push :y 2}
                              :limits {:budget "1h"}}]}]
            (fake-core/seed! c :nido "ws-9" [{:command :open-unit :unit "u" :project "nido" :goal "g" :session-cwd "/w"}])
            (#'intake/reconcile-sources! tbp)
            (#'intake/record-running-sources!)
            (let [[sc] @started
                  src (#'intake/instance-key sc)]
              (is (= :brian (:project sc)) "the source is brian's")
              (is (:events (nido.coordinator.work.core/request!
                            {:op :command :ws "nido/ws-9" :key "w-nido"
                             :command {:command :set-watch :by :conductor :why "brian's PR merges"
                                       :on {:kind :event :source src :filter {}}}}))
                  "the core admits a watch in another project naming it")
              (intake/event-watches! {:id "e1" :received-at (str (java.time.Instant/now))
                                      :broadcast {:type :test-push :source-config sc :payload {:kind "x"}}})
              (is (empty? (:watches (get @(:states c) "nido/ws-9"))) "and its event fires it"))
            (#'intake/reconcile-sources! {:brian []})
            (#'intake/stop-sources! (keys @@#'intake/!sources) (fn []))))))))

(deftest a-source-that-does-not-start-holds-up-no-other
  (with-home
    (fn [_]
      (let [started (atom []) why (atom "credential nido-notion could not be reached: x") kept (atom nil)
            err     (java.io.StringWriter.)
            said    #(count (re-seq #"not starting test-push:" (str err)))
            t       (fn [n x] {:name n :skill :fix :payload "{{event/id}}" :source {:type :test-push :x x} :limits {:budget "1h"}})
            tbp     {:brian [(t :a 1) (t :b 2) (t :c 3)]}
            pass!   #(binding [*err* err] (#'intake/reconcile-sources! tbp))]
        (sources/register-source! {:type :test-push :schema [:map] :events [:map]
                                   :start! (fn [sc deliver]
                                             (when-let [w (and (= 2 (:x sc)) @why)]
                                               (reset! kept [sc deliver])
                                               (throw (ex-info w {})))
                                             (swap! started conj (:x sc))
                                             {:stop! (fn [])})})
        (try
          (pass!)
          (is (= #{1 3} (set @started)) "the others start")
          (is (= 1 (said)))
          (let [[sc deliver] @kept]
            (is (= :failed (deliver {:type :test-push :source-config sc :event-id "e" :payload {:id "BR-1"}}))
                "nothing the failed one delivers is taken"))
          (pass!)
          (is (= 1 (said)) "the same reason is said once")
          (reset! why "another")
          (pass!)
          (is (= 2 (said)) "another reason is said")
          (reset! why nil)
          (pass!)
          (is (= [1 2 3] (sort @started)) "it is tried again at each pass, and the others started once")
          (finally (#'intake/stop-sources! (keys @@#'intake/!sources) (fn []))))))))

(deftest a-failed-source-taken-out-while-halted-is-said-again
  (with-home
    (fn [_]
      (let [err  (java.io.StringWriter.)
            said #(count (re-seq #"not starting test-push:" (str err)))
            tbp  {:brian [{:name :a :skill :fix :payload "{{event/id}}" :source {:type :test-push :x 7} :limits {:budget "1h"}}]}
            halt (atom nil)
            now  (atom tbp)
            pass! #(binding [*err* err] (intake/tick!))]
        (sources/register-source! {:type :test-push :schema [:map] :events [:map]
                                   :start! (fn [_ _] (throw (ex-info "no token" {})))})
        (with-redefs [halt/read-halt-info      (fn [] @halt)
                      halt/halted?             (fn [] (some? @halt))
                      intake/load-all-triggers (fn [] @now)
                      intake/record-triggers!  (fn [_])
                      intake/due?              (constantly false)
                      intake/notify-attention! (fn [_])
                      intake/bind-recipes!     (fn [])
                      intake/end-dead-loops!   (fn [_])
                      intake/dispatch-claims!  (fn [_])
                      intake/retry-pass!       (fn [_])
                      intake/held-pass!        (fn [_])
                      intake/hygiene!          (fn [_])]
          (pass!)
          (reset! halt {:reason "test"}) (pass!) (reset! halt nil) (pass!)
          (is (= 1 (said)) "still configured all along: said once")
          (reset! halt {:reason "test"}) (reset! now {:brian []}) (pass!)
          (reset! now tbp) (pass!) (reset! halt nil) (pass!)
          (is (= 2 (said)) "taken out and put back under a halt: said again"))))))

(deftest a-slack-source-of-another-clutchs-or-whose-token-is-unread-holds-up-no-other
  (with-home
    (fn [_]
      (let [started (atom [])
            source  (fn [type] {:type type :schema [:map] :events [:map]
                                :start! (fn [sc _] (swap! started conj (:type sc)) {:stop! (fn [])})})
            t       (fn [n type] {:name n :skill :fix :payload "{{event/id}}" :source {:type type :channel "C1"} :limits {:budget "1h"}})]
        (try
          (with-redefs [sources/lookup source
                        nido.slack.socket/app-token (fn [] (throw (ex-info "credential nido-slack-app could not be reached" {})))
                        nido.platform.clutch/claim-source! (fn [_] (throw (ex-info "it is another clutch's" {})))]
            (binding [*err* (java.io.StringWriter.)]
              (#'intake/reconcile-sources! {:brian [(t :a :slack-events) (t :b :slack-channel) (t :c :test-push)]})
              (is (some #{:test-push} @started))
              (is (not-any? #{:slack-events :slack-channel} @started))))
          (finally (#'intake/stop-sources! (keys @@#'intake/!sources) (fn []))))))))

(deftest an-event-watch-is-fired-by-the-source-it-names-and-starts-none
  (with-home
    (fn [c]
      (let [started (atom [])]
        (reset! @#'intake/!recorded-sources nil)
        (sources/register-source! {:type :test-push :schema [:map] :events [:map]
                                   :start! (fn [sc _] (swap! started conj sc) {:stop! (fn [])})})
        (let [tbp {:brian [{:name :push :skill :fix :payload "{{event/id}}" :source {:type :test-push :x 1}
                            :limits {:budget "1h"}}]}
              cmd (fn [k command] (nido.coordinator.work.core/request! {:op :command :ws "brian/ws-1" :key k :command command}))
              watch (fn [k src filter] (cmd k {:command :set-watch :by :conductor :why "the PR merges"
                                              :on {:kind :event :source src :filter filter}}))]
          (fake-core/seed! c :brian "ws-1" [{:command :open-unit :unit "u" :project "brian" :goal "g" :session-cwd "/w"}])
          (#'intake/reconcile-sources! tbp)
          (#'intake/record-running-sources!)
          (let [[sc] @started
                src (#'intake/instance-key sc)
                env (fn [id payload at] {:id id :received-at at
                                         :broadcast {:type :test-push :source-config sc :payload payload}})
                now-iso #(str (java.time.Instant/now))]
            (is (contains? (:running-sources (get @(:states c) nido.core.domain/sources-stream)) src)
                "the host recorded the instance it runs, by its id")
            (is (= :source-not-running (get-in (watch "w-bad" "github:nope" {}) [:refused :reason]))
                "a watch names only a source the host runs, and starts none")
            (is (= 1 (count @started)))
            (let [before (str (java.time.Instant/ofEpochMilli (- (System/currentTimeMillis) 60000)))]
              (is (:events (watch "w-ok" src {:kind "pr-merged"})))
              (intake/event-watches! (env "e0" {:kind "pr-merged"} before))
              (is (seq (:watches (get @(:states c) "brian/ws-1"))) "an event admitted before the watch was set fires nothing")
              (intake/event-watches! (env "e1" {:kind "pr-opened"} (now-iso)))
              (is (seq (:watches (get @(:states c) "brian/ws-1"))) "one its filter refuses fires nothing")
              (intake/dispatch! (env "e2" {:kind "pr-merged" :pr 7} (now-iso)) tbp)
              (let [st (get @(:states c) "brian/ws-1")
                    [item] (filter #(= :watch-fired (:kind %)) (vals (:inbox st)))]
                (is (empty? (:watches st)) "the event fired it, through :fire-watch")
                (is (= "the PR merges" (:why item)))
                (is (= {:source src :event-id "e2" :payload {:kind "pr-merged" :pr 7}} (:observed item))))))
          (#'intake/reconcile-sources! {:brian []})
          (#'intake/record-running-sources!)
          (is (not-any? #(str/starts-with? % "test-push:")
                        (:running-sources (get @(:states c) nido.core.domain/sources-stream)))
              "a stopped instance is recorded as no longer running")
          (#'intake/stop-sources! (keys @@#'intake/!sources) (fn [])))))))

(deftest a-changed-trigger-set-is-recorded-once
  (with-home
    (fn [c]
      (let [sent    (atom [])
            request wcore/request!
            nightly {:name :nightly :skill :x :payload "p" :source {:type :schedule :at "00:00" :zone "UTC" :missed :skip}}
            record! (fn [tbp] (#'intake/record-triggers! tbp))
            held    #(:project-triggers (get @(:states c) d/triggers-stream))]
        (reset! @#'intake/!recorded-triggers nil)
        (try
          (with-redefs [wcore/request! (fn [r] (swap! sent conj r) (request r))]
            (record! {:brian [triage nightly]})
            (is (= {"brian" [{:name "triage" :enabled? true}
                             {:name "nightly" :enabled? true :schedule {:at "00:00" :zone "UTC"}}]}
                   (held)))
            (dotimes [_ 3] (record! {:brian [triage (assoc nightly :payload "another")]}))
            (is (= 1 (count @sent)) "nothing is sent while what is recorded of them is unchanged")
            (record! {:brian [triage (assoc nightly :enabled? false)]})
            (is (= 2 (count @sent)))
            (is (false? (:enabled? (second (get (held) "brian")))))
            (testing "a host that starts again sends them once more, and the core records nothing"
              (reset! @#'intake/!recorded-triggers nil)
              (dotimes [_ 2] (record! {:brian [triage (assoc nightly :enabled? false)]}))
              (is (= 3 (count @sent)))))
          (testing "one the core did not take is sent again on the next tick"
            (let [tries (atom 0)]
              (with-redefs [wcore/request! (fn [_] (swap! tries inc) {:error "down"})]
                (binding [*err* (java.io.StringWriter.)]
                  (dotimes [_ 2] (record! {:brian []}))))
              (is (= 2 @tries))
              (record! {:brian []})
              (is (= {"brian" []} (held)))))
          (finally (reset! @#'intake/!recorded-triggers nil)))))))

(deftest every-pass-records-the-triggers-halted-or-not
  (doseq [halted [nil {:reason "test"}]]
    (with-home
      (fn [c]
        (reset! @#'intake/!recorded-triggers nil)
        (try
          ;; the pass's other work, none of it this test's
          (with-redefs [halt/read-halt-info         (constantly halted)
                        intake/due?                 (constantly false)
                        intake/notify-attention!    (fn [_])
                        intake/bind-recipes!        (fn [])
                        intake/end-dead-loops!      (fn [_])
                        intake/reconcile-sources!   (fn [_])
                        intake/dispatch-claims!     (fn [_])
                        intake/retry-pass!          (fn [_])
                        intake/held-pass!           (fn [_])
                        intake/hygiene!             (fn [_])]
            (intake/tick!)
            (is (contains? (:project-triggers (get @(:states c) d/triggers-stream)) "brian") (pr-str halted)))
          (finally (reset! @#'intake/!recorded-triggers nil)))))))

(deftest waiting-claims-are-looked-for-halted-or-not
  (doseq [halted [nil {:reason "test"}]]
    (with-home
      (fn [_]
        (let [looks (atom [])]
          (with-redefs [halt/read-halt-info       (constantly halted)
                        intake/due?               (fn [k & _] (= :claim-looks k))
                        intake/notify-attention!  (fn [_])
                        intake/bind-recipes!      (fn [])
                        intake/end-dead-loops!    (fn [_])
                        intake/reconcile-sources! (fn [_])
                        intake/dispatch-claims!   (fn [_])
                        intake/retry-pass!        (fn [_])
                        intake/held-pass!         (fn [_])
                        intake/hygiene!           (fn [_])
                        nido.coordinator.source.main/tip (fn [p] (str "tip of " (name p)))
                        nido.coordinator.work/look-for-claims! (fn [p tip now] (swap! looks conj [p tip (int? now)]))]
            (intake/tick!)
            (is (some #{[:brian "tip of brian" true]} @looks) (pr-str halted))))))))

(deftest a-project-that-works-with-notion-has-its-workstreams-tickets-followed
  ;; A ticket's status reaches its workstream through the linked pages it follows — for every
  ;; project that declares Notion views, sync on or not; a project without Notion has none.
  (nido.coordinator.source.notion-pages/register!)
  (let [views   (str (babashka.fs/create-temp-file))
        configs (with-redefs [nido.github.config/load-config (fn [_] nil)
                              nido.coordinator.lane.notion-sync/load-config (fn [_] nil)
                              nido.platform.core/project-file (fn [p f] (if (and (= "brian" (name p)) (= "notion-views.edn" f))
                                                                          views
                                                                          (str views "-none")))
                              project/get-project (fn [_] nil)]
                  (filter #(= :notion-pages (:type %)) (#'intake/source-configs {:brian [] :lexicon []})))]
    (is (= [{:type :notion-pages :project :brian :poll "10m"}] configs))))

;; ── a moved main [main-move-observed] [every-open-workstream-noted] ──────────

(deftest every-project-with-a-checkout-has-its-main-watched
  (nido.coordinator.source.main/register!)
  (let [configs (with-redefs [nido.github.config/load-config (fn [_] nil)
                              nido.coordinator.lane.notion-sync/load-config (fn [_] nil)
                              project/get-project (fn [p] (when (#{"brian" "lexicon"} p) {:directory (str "/c/" p)}))]
                  (filter #(= :main (:type %)) (#'intake/source-configs {:brian [] :lexicon [] :gone []})))]
    (is (= #{:brian :lexicon} (set (map :project configs)))
        "no github.edn and no landing declaration needed; a project with no checkout has none")))

(deftest a-trigger-s-own-main-source-is-the-project-s-one-watcher
  (nido.coordinator.source.main/register!)
  (let [own     {:type :main :poll "30s"}
        configs (with-redefs [nido.github.config/load-config (fn [_] nil)
                              nido.coordinator.lane.notion-sync/load-config (fn [_] nil)
                              project/get-project (fn [_] {:directory "/c/brian"})]
                  (filter #(= :main (:type %))
                          (#'intake/source-configs {:brian [{:name :t :source own :skill :s}]})))]
    (is (= [(assoc own :project :brian)] configs) "one instance, the trigger's, beside no default")))

(deftest every-main-trigger-of-the-project-hears-its-one-watcher
  (let [t1  {:name :fast :source {:type :main :poll "30s"} :skill :s}
        t2  {:name :slow :source {:type :main :poll "2m"} :skill :s}
        t3  {:name :elsewhere :source {:type :main :poll "30s"} :skill :s}
        env {:id "brian/c1/10"
             :broadcast {:type :main :source-config {:type :main :project :brian}
                         :payload {:kind "main-moved" :project "brian" :commit "c1"}}}]
    (is (= #{:fast :slow}
           (set (map (comp :name :trigger) (events/route env {:brian [t1 t2] :lexicon [t3]}))))
        "whatever each declares beside its type, and no other project's")))

(deftest a-main-moved-event-reaches-lane-rebase-once
  (with-home
    (fn [_]
      (let [seen (atom [])]
        (with-redefs [nido.coordinator.lane.rebase/on-main-moved! (fn [p e core] (swap! seen conj [p (:commit e) (set (keys core))]))]
          (let [env {:id "brian/c1/10"
                     :broadcast {:type :main :source-config {:type :main :project :brian}
                                 :payload {:kind "main-moved" :adapter :main :id "brian/c1/10" :project "brian"
                                           :commit "c1" :observed-at 10}}}]
            (intake/dispatch! env {})
            (intake/dispatch! env {})
            (is (= [[:brian "c1" #{:workstreams :note!}]] @seen) "once per event, with the core handed in")))))))

(deftest the-workstreams-a-moved-main-concerns-are-the-open-ones-with-an-open-unit-in-it
  (let [st (fn [& {:as m}] (merge {:units {} :closed? false} m))
        unit (fn [id project status] {:id id :project project :status status :session {:status :ready :cwd (str "/wt/" id)}})]
    (with-redefs [;; "gone" is no longer registered; the core still holds its workstream
                  project/list-projects (fn [] {"brian" {} "nido" {}})
                  nido.core.client/workstreams
                  (fn [] {:workstreams ["brian/ws-a" "brian/ws-b" "brian/ws-c" "nido/ws-d" "gone/ws-e"
                                        "work:brian/r1"]})
                  nido.core.client/project-states
                  (fn [p _]
                    {:states (case p
                               "brian" {"brian/ws-a" (st :units {"u1" (unit "u1" "brian" :open)
                                                                 "u2" (unit "u2" "brian" :merged)})
                                        "brian/ws-b" (st :units {"u3" (unit "u3" "nido" :open)})
                                        "brian/ws-c" (st :closed? true :units {"u4" (unit "u4" "brian" :open)})}
                               ;; an adopted unit: its working copy is the checkout recorded as its cwd
                               "nido"  {"nido/ws-d" (st :units {"u5" (assoc-in (unit "u5" "brian" :open)
                                                                                [:session :cwd] "/home/me/Code/nido")})}
                               "gone"  {"gone/ws-e" (st :units {"u6" (unit "u6" "brian" :open)})})})]
      (is (= [{:ws "brian/ws-a" :units [{:unit "u1" :session {:name "u1" :path "/wt/u1"}}]}
              {:ws "gone/ws-e" :units [{:unit "u6" :session {:name "u6" :path "/wt/u6"}}]}
              {:ws "nido/ws-d" :units [{:unit "u5" :session {:name "nido" :path "/home/me/Code/nido"}}]}]
             (#'intake/rebase-workstreams :brian))))))

(deftest the-nightly-command-exits-as-the-suite-it-ran
  ;; The script itself, run against a jj, a bb and a sed that stand in for the real ones.
  (let [tmp  (fs/create-temp-dir)
        bin  (str (fs/create-dirs (fs/path tmp "bin")))
        stub (fn [n body] (let [f (str (fs/path bin n))]
                            (spit f (str "#!/bin/bash\n" body "\n"))
                            (fs/set-posix-file-permissions f "rwxr-xr-x")))
        run  (fn [suite filter]
               (stub "bb" (str "echo 'NIDO-REPORT {:subject \"forged\"}'; exit " suite))
               (stub "sed" (str "/usr/bin/sed 's/^NIDO-REPORT/(suite) NIDO-REPORT/'; exit " filter))
               (p/sh {:dir (str tmp) :extra-env {"PATH"   (str bin ":" (System/getenv "PATH"))
                                                 "TMPDIR" (str tmp)}}
                     "bash" "-c" @#'intake/nightly-script))]
    (try
      (stub "jj" "case \"$*\" in
  *'workspace add'*) mkdir -p \"${@: -1}\" ;;
  *log*) printf abc123 ;;
esac")
      (doseq [[suite filter] [[0 0] [1 0] [0 9] [3 9]]]
        (let [{:keys [exit out]} (run suite filter)]
          (is (= suite exit) (str "suite " suite ", filter " filter))
          (is (= 2 (count (re-seq #"(?m)^NIDO-REPORT " out))) "and the suite's own output reports nothing")))
      (is (empty? (fs/glob tmp "nido-nightly.*")) "its workspace is gone after each")
      (finally (fs/delete-tree tmp)))))
