(ns nido.review.analysis-firing-test
  "From a review loop's termination to its analysis run's :review-analysis record, end to end.

   Each of the three places that offer a terminated run — the diff loop's exit, a record loop's
   exit, and the reconciler settling an orphan — is driven through its own command, with only the
   review engine stubbed. What they queue is claimed and dispatched by the intake host's own
   dispatch pass into the in-process core the suite runs against, each analysis run that opens
   records as its turn would (`run-record*`), and every terminated run must end up held analysed.
   Once with the core answering, and once with it unreachable at the first pass: the fires must
   stay claimed, start nothing, and be dispatched again by a later pass — not be lost."
  (:require
   [babashka.fs :as fs]
   [clojure.test :refer [deftest is testing]]
   [nido.boot.intake :as intake]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.source.queue :as queue]
   [nido.core.client :as client]
   [nido.platform.core :as core]
   [nido.review.frontend :as frontend]
   [nido.review.loop :as rloop]
   [nido.review.reconcile :as reconcile]
   [nido.review.report :as report]
   [nido.review.tree :as tree]
   [nido.session.lifecycle :as lifecycle]
   [nido.test.claims :as claims]
   [tasks.nido-review :as t]
   [tasks.nido-workstream :as tw]))

(def ^:private analysis-trigger
  "nido's :review-analysis trigger as triggers.edn declares it."
  {:name :review-analysis :source {:type :manual} :skill :analyze-review-loop :run? true
   :session-profile :lite :session-name-prefix "review-analysis-"
   :payload "{{event/run-id}}\n\n{{event/headline}}\nRun dir: {{event/run-dir}}\nReport: {{event/report}}"
   :payload-key :id})

(def ^:private tbp {:nido [analysis-trigger]})

(def ^:private orphan-tree "/Users/x/Code/brian-worktrees/fix-thing")

(defn- in-tmp-home [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root          (constantly (str tmp))
                    t/no-yardstick          (constantly nil)
                    t/claimed-workstream    (constantly [:nido "ws-1"])
                    tree/reading            (fn [_ _ cwd _] {:dir cwd})
                    lifecycle/session-from-cwd (constantly {:project :brian :session "fix-thing"})
                    ws/of-session           (constantly "ws-1")]
        (cstate/ensure-dirs!)
        (doseq [[p w] [[:nido "ws-1"] [:brian "ws-1"]]] (claims/held-by-core! p w))
        (f))
      (finally (fs/delete-tree tmp)))))

;; ── the three offering sites, each driven through its command ───────────────

(defn- end-a-diff-loop!
  "A diff loop run through `loop-cmd`, its engine ending :converged. Answers its run id."
  []
  (let [id (atom nil)]
    (with-redefs [rloop/run-loop (fn [cfg] (reset! id (:run-id cfg)) {:status :converged :history []})]
      (with-out-str (t/loop-cmd ":cwd" "/w")))
    @id))

(defn- end-a-record-loop!
  "A baseline loop run through `baseline-cmd`, its engine emitting one round whose judge was
   launched and ending :sufficient. Answers its run id."
  []
  (let [id (atom nil)]
    (with-redefs [rloop/run-loop
                  (fn [{:keys [emit run-id cwd]}]
                    (reset! id run-id)
                    (emit {:event :run-started :run-id run-id :cwd cwd :at "2026-01-01T00:00:00Z"})
                    (emit {:event :phase-started :iter 1 :phase :judge :at "2026-01-01T00:00:01Z"})
                    (emit {:event :phase-finished :iter 1 :phase :judge :at "2026-01-01T00:00:02Z"
                           :ctx {:record {:verdict :sufficient} :findings []}})
                    (emit {:event :run-finalized :status :sufficient :ctx {} :at "2026-01-01T00:00:03Z"})
                    {:status :sufficient})]
      (with-out-str (t/baseline-cmd ":cwd" "/w")))
    @id))

(defn- settle-an-orphan!
  "A diff run on `orphan-tree` whose process died after one target was read — its loop stream
   left unended under no claim — settled through `settle!` by the next claimant. Answers its run
   id."
  []
  (let [id  "review-dead"
        rep (-> (report/init {:run-id id :cwd orphan-tree :base "main"
                              :started-at (str (java.time.Instant/ofEpochMilli
                                                (- (System/currentTimeMillis) (* 60 60 1000))))})
                (assoc :rounds [{:round 1 :status "running" :started-at "t0" :ended-at nil
                                 :phases [{:phase "review" :status "running" :started-at "t0" :ended-at nil
                                           :layers [{:label "a1" :status "reviewed" :findings 0}
                                                    {:label "stack" :stack? true :status "running"}]}]}]))
        k   (records/open-loop! :brian id {:ws "brian/ws-1" :kind :diff-review :target {:base "main"}})]
    (records/append-loop! k [{:kind :report-opened :report (frontend/sealed rep)}])
    (with-out-str (reconcile/settle! {:cwd orphan-tree :run-id "review-mine"}))
    id))

;; ── the intake and the analysis turn ─────────────────────────────────────────

(defn- dispatch-pass!
  "One dispatch pass of the intake host, as its loop runs it."
  []
  (with-out-str (binding [*err* (java.io.StringWriter.)] (intake/dispatch-claims! tbp))))

(defn- analysis-runs [] (filterv #(= "review-analysis" (get-in % [:run :trigger])) (records/runs :nido)))

(defn- record-each-analysis!
  "Record a :review-analysis on every analysis run, as its turn would: `bb nido:run:record` with
   the analysis in a file, naming the run it analysed."
  []
  (doseq [r (analysis-runs)
          :let [analysed (get-in r [:run :payload :run-id])
                f        (str (fs/create-temp-file {:suffix ".edn"}))]]
    (spit f (pr-str {:verdict :degraded :run-id analysed :status "clean" :rounds 1 :summary "s"
                     :observations []}))
    (with-out-str (tw/run-record* {:project "nido" :run (:id r) :kind "review-analysis" :file f}))))

(defn- held-analysed
  "The run ids a :review-analysis record held by any of nido's holders names."
  []
  (set (for [h (records/holders :nido), rec (:records h)
             :when (= :review-analysis (:kind rec))]
         (:run-id rec))))

(defn- pending-envelopes []
  (filter #(re-find #"^[^.].*\.edn$" (str (fs/file-name %))) (fs/list-dir (cstate/queue-dir))))

(defn- terminate-all! []
  [(end-a-diff-loop!) (end-a-record-loop!) (settle-an-orphan!)])

(deftest every-terminated-loop-ends-held-analysed
  (in-tmp-home
   (fn []
     (let [ids (terminate-all!)]
       (is (every? some? ids))
       (is (= 3 (count (pending-envelopes))) "each terminated run offered once")
       (dispatch-pass!)
       (is (empty? (pending-envelopes)))
       (is (empty? (queue/claimed)) "every envelope retired once its dispatch returned")
       (is (= (set ids) (set (map #(get-in % [:run :payload :run-id]) (analysis-runs))))
           "one analysis run per terminated loop")
       (record-each-analysis!)
       (is (= (set ids) (held-analysed)) "and each holds its loop's analysis")))))

(deftest a-fire-that-meets-an-unreachable-core-is-analysed-once-it-answers
  (in-tmp-home
   (fn []
     (let [ids (terminate-all!)]
       (testing "the first pass meets no core"
         (with-redefs [client/request! (fn [_] (client/unavailable "/nowhere/core.sock"))]
           (dispatch-pass!))
         (is (empty? (analysis-runs)))
         (is (empty? (pending-envelopes)))
         (is (= 3 (count (queue/claimed))) "every fire stays claimed, none retired or dropped"))
       (testing "a later pass reaches it, and dispatches each claimed fire once more"
         (dispatch-pass!)
         (is (empty? (queue/claimed)))
         (is (= 3 (count (analysis-runs))) "one analysis run per fire, none started twice")
         (dispatch-pass!)
         (is (= 3 (count (analysis-runs))))
         (record-each-analysis!)
         (is (= (set ids) (held-analysed))))))))
