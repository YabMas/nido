(ns tasks.nido-review-backfill-test
  "The analysis backfill: which terminated loops it offers again, under which key, and the account
   it prints of every loop it considered — against the in-process core the suite runs against,
   its loops held there as loop streams, with its fires dispatched by the intake's own dispatch
   pass as they would be."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.boot.intake :as intake]
   [nido.coordinator.daemon.breakers :as breakers]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.source.queue :as queue]
   [nido.core.client :as client]
   [nido.platform.core :as core]
   [nido.review.analysis :as analysis]
   [nido.review.frontend :as frontend]
   [nido.test.claims :as claims]
   [nido.test.runs :as test-runs]
   [tasks.nido-review :as t]))

(def ^:private since "2026-11-23T00:00:00Z")

(defn- in-tmp-home [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (cstate/ensure-dirs!)
        (claims/held-by-core! :nido "ws-1")
        (f))
      (finally (fs/delete-tree tmp)))))

(def ^:private plan #'t/backfill-plan)

;; ── the decision, pure ───────────────────────────────────────────────────────

(def ^:private converged
  "A diff run's report the gate admits."
  {:status "converged" :ended-at "2026-11-24T00:00:00Z" :summary {:rounds 2 :fix-attempts 1}
   :target {:base "main"} :rounds []})

(defn- loops [& ids] (into {} (map (fn [id] [id {:report converged :ended-ms 1}])) ids))

(def ^:private run-a "review-aaaaaaaa-0000-0000-0000-000000000000")

(deftest a-loop-is-fired-only-when-nothing-holds-or-runs-an-analysis-of-it
  (testing "held by a holder or a ledger: analysed, and not fired"
    (is (= {:state :analysed :by "run review-analysis-1"}
           (select-keys (first (plan {:loops (loops run-a) :held {run-a "run review-analysis-1"}}))
                        [:state :by]))))
  (testing "an analysis run of it still open: in flight"
    (is (= {:state :in-flight :run "ra-1"}
           (select-keys (first (plan {:loops (loops run-a) :runs-of {run-a [{:id "ra-1" :open? true}]}}))
                        [:state :run]))))
  (testing "no report of it in the core: skipped, never fired"
    (is (= {:state :skipped :reason :report-gone}
           (select-keys (first (plan {:loops {run-a {:ended-ms 1}}})) [:state :reason]))))
  (testing "the gate refusing it: skipped with the clause that refused"
    (is (= {:state :skipped :reason [:gate :dry-run]}
           (select-keys (first (plan {:loops {run-a {:ended-ms 1 :report (assoc converged :launch {:dry-run? true})}}}))
                        [:state :reason])))
    (is (= {:state :skipped :reason [:gate :dry-run]}
           (select-keys (first (plan {:loops {run-a {:ended-ms 1 :report (assoc converged :status "dry-run")}}}))
                        [:state :reason]))
        "a diff loop's report from before it recorded :launch says it was dry only by its status")
    (is (= [:gate :no-judge-launched]
           (:reason (first (plan {:loops {"baseline-loop-1" {:ended-ms 1
                                                              :report {:status "sufficient" :ended-at "x"
                                                                       :rounds [{:phases [{:phase "judge" :carried-from 3}]}]}}}}))))
        "a record run that only carried an earlier verdict launched no judge")))

(deftest a-live-analysis-that-ended-unrecorded-is-backfilled-afresh
  (let [[d] (plan {:loops (loops run-a)
                   :runs-of {run-a [{:id "ra-live" :open? false :recorded? false :status :failed}]}})]
    (is (= :fire (:state d)))
    (is (= 1 (:attempt d)) "a live run is not one of the backfill's attempts")
    (is (= (str "review-analysis-backfill-" run-a "-1") (:key d))
        "its queue key — the envelope identity its start is keyed by — names the run and the attempt")
    (is (= 1 (:attempt (analysis/payload (:offer d) 1))))
    (is (= run-a (:run-id (analysis/payload (:offer d) 1))) "while the payload still names the run analysed")))

(deftest two-backfill-runs-ended-unrecorded-are-the-most-spent-on-a-loop
  (let [spent [{:id "ra-1" :attempt 1 :open? false :recorded? false :status :failed :detail "weekly limit"}]]
    (is (= {:state :fire :attempt 2}
           (select-keys (first (plan {:loops (loops run-a) :runs-of {run-a spent}})) [:state :attempt])))
    (let [[d] (plan {:loops (loops run-a)
                     :runs-of {run-a (conj spent {:id "ra-2" :attempt 2 :open? false :recorded? false
                                                  :status :done})}})]
      (is (= :skipped (:state d)))
      (is (= :attempts-spent (:reason d)))
      (is (= ["ra-1" "ra-2"] (mapv :id (:attempts d))))
      (is (= (str "skipped    " run-a "  two backfill runs ended without a record: ra-1 (failed: weekly limit), ra-2 (done)")
             (#'t/account-line d))
          "naming each run and how it ended"))))

(deftest where-an-attempts-fire-stands-in-the-queue-decides-it
  (let [k1 (str "review-analysis-backfill-" run-a "-1")]
    (testing "retired with no run of that attempt: skipped, naming the key, not fired"
      (let [[d] (plan {:loops (loops run-a) :keys {k1 :retired}})]
        (is (= {:state :skipped :reason :retired-no-run :key k1} (select-keys d [:state :reason :key])))
        (is (= (str "skipped    " run-a "  its backfill fire under key " k1
                    " was dispatched and never became an analysis run")
               (#'t/account-line d)))))
    (testing "pending or claimed: in flight under its key, neither fired nor spent"
      (doseq [st [:pending :claimed]]
        (is (= {:state :in-flight :queued st :key k1}
               (select-keys (first (plan {:loops (loops run-a) :keys {k1 st}})) [:state :queued :key])))))
    (testing "only the next attempt's key counts: a retired first attempt that became a run is not it"
      (is (= {:state :fire :attempt 2}
             (select-keys (first (plan {:loops (loops run-a) :keys {k1 :retired}
                                        :runs-of {run-a [{:id "ra-1" :attempt 1 :open? false :recorded? false
                                                          :status :failed}]}}))
                          [:state :attempt]))))))

;; ── against the core, through the intake ─────────────────────────────────────

(defn- loop-kind [id]
  (cond (str/starts-with? id "design-loop-") :design-round
        (str/starts-with? id "baseline-loop-") :baseline-round
        :else :diff-review))

(defn- write-loop!
  "A loop stream of nido holding `report` as the report it was sealed with, ended at the report's
   :ended-at — as a loop that ran under streams leaves it."
  [id report]
  (let [k (records/open-loop! :nido id {:ws "nido/ws-1" :kind (loop-kind id) :target {:base "main"}})]
    (records/append-loop! k [{:kind :report-final :report (frontend/sealed report)}])
    (records/end-loop! k (keyword (:status report)) (:ended-at report) 1)
    k))

(def ^:private tbp
  {:nido [{:name :review-analysis :source {:type :manual} :skill :analyze-review-loop :run? true
           :session-name-prefix "review-analysis-" :payload "{{event/headline}}" :payload-key :id}]})

(defn- backfill! [] (with-out-str (t/analysis-backfill* {:since since})))

(defn- dispatch! [] (with-out-str (binding [*err* (java.io.StringWriter.)] (intake/dispatch-claims! tbp))))

(defn- backfill-runs [loop-id]
  (filterv #(and (= loop-id (str (get-in % [:run :payload :run-id])))
                 (get-in % [:run :payload :attempt]))
           (records/runs :nido)))

(defn- fail-run!
  "Take analysis run `id` through its turn to a failure that recorded nothing."
  [id]
  (let [k    (client/unit-of-work-key :nido id)
        spec {:executor :claude :instructions "/x" :ask? false}]
    (doseq [[n c] [["attempt" {:command :record-provision-attempt :unit id :want :up :attempt "a"}]
                   ["up" {:command :record-provision-outcome :unit id :attempt "a" :outcome :done :cwd "/w"}]
                   ["turn" {:command :start-job :job (str id " t") :unit id :spec spec}]
                   ["end" {:command :record-outcome :job (str id " t") :outcome :failed}]]]
      (client/command! k (str n "/" id) c))))

(defn- line-of [out id] (some #(when (str/includes? % id) %) (str/split-lines out)))

(defn- pending-files []
  (filter #(re-find #"^[^.].*\.edn$" (str (fs/file-name %))) (fs/list-dir (cstate/queue-dir))))

(deftest the-backfill-offers-each-unanalysed-loop-at-most-twice-and-accounts-for-every-one
  (in-tmp-home
   (fn []
     (let [fresh   "review-11111111-0000-0000-0000-000000000000"
           dry     "review-22222222-0000-0000-0000-000000000000"
           held    "review-33333333-0000-0000-0000-000000000000"
           gone    "review-44444444-0000-0000-0000-000000000000"
           before  "review-55555555-0000-0000-0000-000000000000"]
       (write-loop! fresh converged)
       (write-loop! dry (assoc converged :launch {:dry-run? true}))
       (write-loop! held converged)
       (write-loop! before (assoc converged :ended-at "2026-11-01T00:00:00Z"))
       (test-runs/analysis! :nido held [])
       ;; A live analysis of `gone` failed, and the core holds no stream of the loop it analysed.
       (test-runs/run! :nido :review-analysis {:id gone :run-id gone} :failed)
       (is (str/includes? (line-of (with-out-str (t/analysis-backfill* {:since since :dry-run? true})) gone)
                          "terminated under ten minutes ago")
           "dated by its analysis run, just fired: in flight, before any skip")
       (let [out (with-redefs-fn {#'t/backfill-now-ms #(+ (System/currentTimeMillis) (* 11 60 1000))}
                   backfill!)]
         (is (str/includes? (line-of out held) "analysed") "held by its analysis run")
         (is (re-find #"held by run review-analysis-" (line-of out held)))
         (is (str/includes? (line-of out dry) "the gate refuses it: dry-run"))
         (is (str/includes? (line-of out gone) "the core holds no report of it")
             "a loop named only by its analysis run is considered, and skipped")
         (is (nil? (line-of out before)) "a loop that ended before the instant is not considered")
         (is (str/includes? (line-of out fresh) (str "fired under key review-analysis-backfill-" fresh "-1"))))
       (testing "invoked again before the intake claims it: in flight, nothing new fired"
         (is (str/includes? (line-of (backfill!) fresh) "its fire waits in the queue under key"))
         (is (= 1 (count (pending-files)))))
       (testing "claimed, its dispatch not returned: in flight, nothing new fired"
         (queue/drain!)
         (is (str/includes? (line-of (backfill!) fresh) "is claimed, its dispatch not yet returned"))
         (is (empty? (pending-files))))
       (testing "the intake starts it; while it runs the loop is in flight on it"
         (dispatch!)
         (let [[r] (backfill-runs fresh)]
           (is (= 1 (get-in r [:run :payload :attempt])))
           (is (re-find #"analysis run review-analysis-\S+ is open" (line-of (backfill!) fresh)))
           (fail-run! (:id r))))
       (testing "its first backfill run ended unrecorded: a second attempt, under its own key"
         (is (str/includes? (line-of (backfill!) fresh) (str "review-analysis-backfill-" fresh "-2")))
         (dispatch!)
         (is (= 2 (count (backfill-runs fresh))) "a start of its own, its envelope identity being its key")
         (fail-run! (:id (first (filter #(= 2 (get-in % [:run :payload :attempt])) (backfill-runs fresh))))))
       (testing "two ended unrecorded: skipped, naming both, and never fired again"
         (let [line (line-of (backfill!) fresh)]
           (is (str/includes? line "two backfill runs ended without a record"))
           (is (= 2 (count (re-seq #"review-analysis-[0-9a-f]{8} \(failed\)" line)))))
         (is (empty? (pending-files))))))))

(deftest a-backfill-fire-dispatched-without-a-run-is-not-fired-again
  (in-tmp-home
   (fn []
     (let [id "review-99999999-0000-0000-0000-000000000000"
           k  (str "review-analysis-backfill-" id "-1")]
       (write-loop! id converged)
       (backfill!)
       (is (= {k :pending} (queue/key-states "review-analysis-backfill-")))
       ;; Claimed, and its dispatch returned with no run (as with the trigger's breaker open).
       (run! queue/retire! (queue/drain!))
       (is (= {k :retired} (queue/key-states "review-analysis-backfill-")))
       (is (str/includes? (line-of (backfill!) id)
                          (str "its backfill fire under key " k " was dispatched and never became an analysis run")))
       (is (empty? (pending-files)) "and nothing fired")))))

(deftest an-earlier-attempts-claimed-fire-keeps-the-loop-in-flight
  ;; Attempt 1's dispatch started its run and its answer was lost: the envelope stays claimed while
  ;; the run fails unrecorded. Attempt 2's key is free, but the claimed envelope names the loop.
  (in-tmp-home
   (fn []
     (let [id "review-13131313-0000-0000-0000-000000000000"
           k1 (str "review-analysis-backfill-" id "-1")]
       (write-loop! id converged)
       (backfill!)
       (queue/drain!)
       (test-runs/run! :nido :review-analysis {:id id :run-id id :attempt 1} :failed)
       (is (= {k1 :claimed} (queue/key-states "review-analysis-backfill-")))
       (is (str/includes? (line-of (backfill!) id) "waits in the queue to be dispatched"))
       (is (= {k1 :claimed} (queue/key-states "review-analysis-backfill-")) "attempt 2 is not fired")))))

(deftest a-dispatch-between-the-backfills-reads-is-seen
  ;; The intake dispatches the live envelope into a run and retires it just after the backfill read
  ;; the runs: the queue, read before them, still names it.
  (in-tmp-home
   (fn []
     (let [id   "review-14141414-0000-0000-0000-000000000000"
           real @#'t/analysis-runs]
       (write-loop! id converged)
       (analysis/enqueue! (#'t/report-run id converged))
       (let [out (with-redefs-fn {#'t/analysis-runs (fn [] (let [r (real)] (dispatch!) r))}
                   backfill!)]
         (is (str/includes? (line-of out id) "waits in the queue to be dispatched"))
         (is (empty? (queue/key-states "review-analysis-backfill-")) "no backfill fire of its own"))))))

(deftest a-recorded-backfill-run-holds-the-loop-analysed
  (in-tmp-home
   (fn []
     (let [id "review-66666666-0000-0000-0000-000000000000"]
       (write-loop! id converged)
       (backfill!)
       (dispatch!)
       (let [[r] (backfill-runs id)]
         (records/append-to-run! (:key r) {:kind :review-analysis :verdict :degraded :run-id id
                                           :status "converged" :rounds 1 :summary "s" :observations []})
         (is (str/includes? (line-of (backfill!) id) (str "held by run " (:id r))))
         (is (empty? (pending-files))))))))

(deftest a-loop-a-ledger-names-is-considered-and-a-ledger-held-analysis-counts
  ;; The ledger is a project's the registry no longer lists: the core still holds it, so it counts.
  (in-tmp-home
   (fn []
     (let [named   "design-loop-77777777-0000-0000-0000-000000000000"
           old     "review-88888888-0000-0000-0000-000000000000"
           settled "review-aaaaaaaa-1111-0000-0000-000000000000"
           texts {1 (pr-str {:format :design-decision :run-id named})
                  2 (pr-str {:format :review-analysis :run-id old})
                  3 (pr-str {:format :review-report :status :orphaned
                             :report-path (str "/gone/runs/" settled "/report.json")})}]
       (write-loop! old converged)
       (let [real-ws client/workstreams]
         (with-redefs [client/workstreams (fn [& a]
                                            (update (apply real-ws a) :workstreams
                                                    #(into (vec %) ["gone/ws-1"])))
                       client/project-states
                       (fn [p _] {:states (if (= "gone" (name p))
                                            {"gone/ws-1" {:ledger [{:seq 1 :kind :design-decision :at "2026-11-24T00:00:00Z"}
                                                                   {:seq 2 :kind :review-analysis :at "2026-11-20T00:00:00Z"}
                                                                   {:seq 3 :kind :review-settled :at "2026-11-24T00:00:00Z"}]}}
                                            {})})
                       client/entry-contents (fn [_ seqs] {:entries (select-keys texts seqs)})]
           (let [out (backfill!)]
             (is (str/includes? (line-of out named) "the core holds no report of it")
                 "named by a :design-decision entry alone, no stream of it: considered, and skipped")
             (is (str/includes? (line-of out settled) "the core holds no report of it")
                 "an orphan the reconciler settled is named by its :review-settled entry")
             (is (str/includes? (line-of out old) "held by ledger gone/ws-1 entry 2")
                 "a ledger-era analysis counts as analysed"))))))))

(deftest a-loop-whose-live-analysis-envelope-still-waits-is-not-fired
  (testing "pure: the live envelope's identity makes it in flight, never fired"
    (let [[d] (plan {:loops (loops run-a) :waiting {run-a "env-1"}})]
      (is (= {:state :in-flight :envelope "env-1"} (select-keys d [:state :envelope])))
      (is (= (str "in flight  " run-a "  an analysis envelope of it, env-1, waits in the queue to be dispatched")
             (#'t/account-line d)))))
  (in-tmp-home
   (fn []
     (let [id "review-12121212-0000-0000-0000-000000000000"]
       (write-loop! id converged)
       ;; The loop's own exit queued its analysis; the intake has not dispatched it yet.
       (analysis/enqueue! (#'t/report-run id converged))
       (testing "pending: in flight, and the backfill fires nothing"
         (is (str/includes? (line-of (backfill!) id) "waits in the queue to be dispatched"))
         (is (empty? (queue/key-states "review-analysis-backfill-"))))
       (testing "claimed, its dispatch not returned: still in flight"
         (queue/drain!)
         (is (str/includes? (line-of (backfill!) id) "waits in the queue to be dispatched"))
         (is (empty? (queue/key-states "review-analysis-backfill-"))))
       (testing "once dispatched, the live run holds it"
         (dispatch!)
         (is (re-find #"analysis run \S+ is open" (line-of (backfill!) id))))))))

(deftest the-account-line-is-the-first-that-is-true-of-a-loop
  (let [k1 (str "review-analysis-backfill-" run-a "-1")
        state (fn [facts] (select-keys (first (plan (merge {:loops (loops run-a)} facts))) [:state :reason :run :key :envelope]))]
    (testing "analysed wins over anything still waiting"
      (is (= {:state :analysed} (select-keys (state {:held {run-a "run r"} :keys {k1 :claimed} :waiting {run-a "e"}}) [:state]))))
    (testing "an open run wins over a claimed key"
      (is (= {:state :in-flight :run "ra"} (state {:runs-of {run-a [{:id "ra" :open? true}]} :keys {k1 :claimed}}))))
    (testing "a waiting envelope is in flight, never skipped — even where the gate or a missing report would skip"
      (is (= {:state :in-flight :envelope "e"} (state {:loops {run-a {:ended-ms 1}} :waiting {run-a "e"}})))
      (is (= {:state :in-flight :key k1} (select-keys (state {:loops {run-a {:ended-ms 1}} :keys {k1 :pending}}) [:state :key]))))))

(deftest a-loop-just-terminated-or-held-for-a-person-is-in-flight
  (let [state (fn [facts] (select-keys (first (plan (merge {:loops (loops run-a)} facts)))
                                       [:state :held-fire :settling :attempt]))
        ten   (* 10 60 1000)]
    (testing "terminated under ten minutes ago: in flight — its live offer may not be queued yet"
      (is (= {:state :in-flight :settling true} (state {:now-ms (+ 1 (dec ten))}))))
    (testing "terminated ten minutes ago or more: fired"
      (is (= {:state :fire :attempt 1} (state {:now-ms (+ 1 ten)}))))
    (testing "a fire of it a breaker holds for a person: in flight, never fired again"
      (is (= {:state :in-flight :held-fire "h"} (state {:now-ms (* 2 ten) :held-fires {run-a "h"}}))))))

(deftest a-backfill-fire-a-breaker-holds-stays-in-flight
  (in-tmp-home
   (fn []
     (let [id "review-34343434-0000-0000-0000-000000000000"]
       (write-loop! id converged)
       (is (str/includes? (line-of (backfill!) id) "in flight"))
       ;; The breaker opens before the intake dispatches the fire: it is held, and its key retires.
       (breakers/disable-by-user! :nido :review-analysis "test")
       (dispatch!)
       (is (= :retired (get (queue/key-states "review-analysis-backfill-")
                            (str "review-analysis-backfill-" id "-1"))))
       (is (empty? (backfill-runs id)))
       (testing "held, not skipped as retired without a run, and not fired again"
         (let [line (line-of (backfill!) id)]
           (is (str/includes? line "a breaker holds a fire of it"))
           (is (= 1 (count (queue/key-states "review-analysis-backfill-"))))))))))
