(ns tasks.nido-envision-review-test
  "The implementation review's verb: the :review it records is the ledger's, and renders."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [malli.core :as m]
            [nido.coordinator.record.activity :as activity]
            [nido.coordinator.record.records :as records]
            [nido.coordinator.record.standing :as standing]
            [nido.coordinator.record.workstream :as ws]
            [nido.coordinator.report :as report]
            [nido.coordinator.agent :as agent]
            [nido.platform.project :as nido-project]
            [nido.review.implementation :as impl]
            [nido.session.lifecycle :as lifecycle]
            [tasks.nido-design :as nido-design]
            [tasks.nido-envision :as envision]))

(def ^:private finished
  {:status :agent :rounds 2 :change {:base "abc123def4567890" :files ["src/a.clj"]}
   :at-stake ["design:board-lists" "design:board-sorts"] :live ["design:board-lists"]
   :agenda {:claims ["design:board-lists"] :unaccounted ["sim.board/stray"]}
   :agent [{:id "gap: The board sorts runs by age." :why :gap :statement "The board sorts runs by age."
            :owner "board" :reads ["board"] :where "src/a.clj:9" :because "sorts by name" :extra 1}
           {:id "sim.board/stray" :why :unaccounted}]
   :fixer [{:id "design:board-sorts" :found ["x"]}] :person [] :judged 3 :dropped 1})

(deftest a-finished-review-is-recorded-in-the-ledgers-shape
  (let [e (#'envision/review-entry finished "fabric-review-1" {:seq 7} nil)]
    (is (m/validate report/FabricReview e) (pr-str (m/explain report/FabricReview e)))
    (is (m/validate report/ReviewReportAny e) "and read as a :review")
    (is (= {:seq 7} (:design e)) "it cites the design it was judged under")
    (is (= ["design:board-sorts"] (:fixer e)))
    (testing "a drain slice's cites the batch it held the slice to instead"
      (let [e (#'envision/review-entry finished "fabric-review-1" {:seq 7} {:plan 3 :instances ["g@a"]})]
        (is (m/validate report/FabricReview e) (pr-str (m/explain report/FabricReview e)))
        (is (= {:plan 3 :instances ["g@a"]} (:batch e)))
        (is (nil? (:design e)))
        (is (nil? (:recipe e)))))
    (testing "it renders"
      (let [md (report/report->markdown e)]
        (is (str/includes? md "# Implementation review: agent"))
        (is (str/includes? md "The board sorts runs by age."))
        (is (str/includes? md "sim.board/stray"))))))

(defn- run-review
  "Run the review verb's body over a stubbed project `p`, its configured reviewer `configured`, a
   review that ends `status` and an append answering `append`: `{:code :reviewer :appended
   :appended-held?}` — the last whether the review claim was held when the entry was appended."
  [{:keys [opts configured status append ws-id] :or {ws-id "ws-1"}}]
  (let [seen (atom {})
        held (atom false)]
    (with-redefs [lifecycle/worktree-from-cwd     (constantly "/wt")
                  nido-design/coords              (constantly ["p" "/wt"])
                  envision/ws-of                  (constantly ws-id)
                  standing/governing-design       (constantly nil)
                  envision/slice-batch            (constantly nil)
                  impl/change                     (constantly {:base "b" :files []})
                  nido-project/get-project        (constantly (cond-> {} configured (assoc :reviewer configured)))
                  agent/agents                    (constantly #{:claude :codex})
                  agent/default-agent             (constantly :claude)
                  envision/under-claim            (fn [_ _ _ _ f]
                                                    (reset! held true)
                                                    (try (f (fn [& _])) (finally (reset! held false))))
                  impl/review!                    (fn [ctx] (swap! seen assoc :reviewer (:reviewer ctx))
                                                    {:status status :rounds 1 :change {:base "b" :files []}})
                  envision/print-review!          (fn [_])
                  ws/append-entry-holding-claim!  (fn [& _] (swap! seen assoc :appended true :appended-held? @held) (append))]
      (let [code (with-out-str (swap! seen assoc :code (#'envision/review-cmd* (merge {:cwd "/wt"} opts))))]
        (assoc @seen :out code)))))

(deftest the-review-is-judged-by-the-chosen-reviewer-else-the-projects-else-the-default
  (is (= :codex (:reviewer (run-review {:opts {:reviewer "codex"} :configured :claude :status :clean :append (constantly {})})))
      "the command line's choice first")
  (is (= :codex (:reviewer (run-review {:configured "codex" :status :clean :append (constantly {})})))
      "else the project's configured :reviewer")
  (is (= :claude (:reviewer (run-review {:status :clean :append (constantly {})})))
      "else the registry's default"))

(deftest a-passing-review-the-workstream-did-not-record-does-not-exit-clean
  (is (= 0 (:code (run-review {:status :clean :append (constantly {})}))) "recorded, it passes")
  (is (= 1 (:code (run-review {:status :converged :append (constantly {:refused :stale})})))
      "a refused :review entry fails the verb")
  (is (= 1 (:code (run-review {:status :clean :append #(throw (ex-info "disk full" {}))})))
      "and so does one that throws")
  (is (= 2 (:code (run-review {:status :agent :append (constantly {})}))) "what is owed keeps its code")
  (is (= 0 (:code (run-review {:ws-id nil :status :clean :append #(throw (ex-info "never" {}))})))
      "with no workstream there is nothing to record"))

(deftest the-review-claim-is-held-until-its-entry-is-recorded
  (is (true? (:appended-held? (run-review {:status :clean :append (constantly {})})))
      "released first, a later review's finding could be overwritten by this older pass")
  (is (= 1 (:code (run-review {:status :clean :append (constantly {:refused :claim-not-held :holder "newer"})})))
      "a review whose claim the core no longer holds at the append records nothing and passes nothing"))

(deftest a-review-that-throws-still-ends-its-stream
  (let [ended (atom nil)]
    (with-redefs [activity/with-claim   (fn [_ _ _ f] (f))
                  activity/refused?     (constantly false)
                  records/open-loop!    (fn [& _] "loop:p/r")
                  records/loop-appender (fn [_] {:append! (fn [_]) :flush! (fn [_] true) :close! (fn [])})
                  records/end-loop!     (fn [k status & _] (reset! ended [k status]))
                  nido.core.client/ws-key (fn [& _] "ws:p/w")]
      (is (thrown-with-msg? clojure.lang.ExceptionInfo #"boom"
            (#'envision/under-claim "p" "w" "r" {:base "b"} (fn [_] (throw (ex-info "boom" {}))))))
      (is (= ["loop:p/r" :failed] @ended) "terminal, so nothing reads it as a review still running"))))

(deftest a-review-ends-its-stream-before-it-passes
  (let [calls (atom [])
        fails (atom 1)
        claim (fn [_ _ _ f] (let [r (f)] (swap! calls conj :released) r))]
    (with-redefs [activity/with-claim   claim
                  activity/refused?     (constantly false)
                  records/open-loop!    (fn [& _] "loop:p/r")
                  records/loop-appender (fn [_] {:append! (fn [_]) :flush! (fn [_] (throw (ex-info "flush" {})))
                                                 :close! (fn [])})
                  records/end-loop!     (fn [k status & _]
                                          (if (pos? @fails)
                                            (do (swap! fails dec) (throw (ex-info "core restarting" {})))
                                            (swap! calls conj [k status])))
                  nido.core.client/ws-key (fn [& _] "ws:p/w")]
      (binding [envision/*end-retry-sleep-ms* 0]
        (is (= {:status :clean} (#'envision/under-claim "p" "w" "r" {:base "b"} (fn [_] {:status :clean}))))
        (is (= [["loop:p/r" :clean] :released] @calls)
            "a flush that throws skips nothing, and an end the core refused once is tried again, before the claim goes")
        (reset! calls [])
        (reset! fails 50)
        (is (= {:status :clean} (#'envision/under-claim "p" "w" "r" {:base "b"} (fn [_] {:status :clean}))))
        (is (= [["loop:p/r" :clean] :released] @calls)
            "an end refused many times within the bound is taken before the claim goes")
        (reset! calls [])
        (reset! fails 1000000)
        (binding [envision/*end-retry-ms* 0]
          (with-out-str
            (binding [*err* *out*]
              (is (= {:status :clean} (#'envision/under-claim "p" "w" "r" {:base "b"} (fn [_] {:status :clean})))))))
        (is (= [:released] @calls)
            "past the bound it gives up rather than hang: the claim goes, and intake's sweep ends the stream")))))

(deftest a-review-never-hangs-on-a-core-that-does-not-answer
  (let [calls (atom [])
        claim (fn [_ _ _ f] (let [r (f)] (swap! calls conj :released) r))]
    (with-redefs [activity/with-claim   claim
                  activity/refused?     (constantly false)
                  records/open-loop!    (fn [& _] "loop:p/r")
                  records/loop-appender (fn [_] {:append! (fn [_]) :flush! (fn [_] true) :close! (fn [])})
                  records/end-loop!     (fn [& _] (Thread/sleep 600000))
                  nido.core.client/ws-key (fn [& _] "ws:p/w")]
      (binding [envision/*end-retry-sleep-ms* 0
                envision/*end-retry-ms*       0]
        (let [t0 (System/currentTimeMillis)]
          (with-out-str
            (binding [*err* *out*]
              (is (= {:status :clean} (#'envision/under-claim "p" "w" "r" {:base "b"} (fn [_] {:status :clean}))))))
          (is (< (- (System/currentTimeMillis) t0) 10000)
              "an end the core takes and never answers is waited on no longer than the bound")
          (is (= [:released] @calls) "the claim goes, and intake's sweep ends the stream"))))))

(deftest a-review-never-hangs-on-a-release-the-core-does-not-answer
  (let [ended (atom nil)
        claim (fn [_ _ _ f] (let [r (f)] (Thread/sleep 600000) r))]
    (with-redefs [activity/with-claim   claim
                  activity/refused?     (constantly false)
                  records/open-loop!    (fn [& _] "loop:p/r")
                  records/loop-appender (fn [_] {:append! (fn [_]) :flush! (fn [_] true) :close! (fn [])})
                  records/end-loop!     (fn [k status & _] (reset! ended [k status]))
                  nido.core.client/ws-key (fn [& _] "ws:p/w")]
      (binding [envision/*release-wait-ms* 0]
        (let [t0 (System/currentTimeMillis)]
          (with-out-str
            (binding [*err* *out*]
              (is (= {:status :clean} (#'envision/under-claim "p" "w" "r" {:base "b"} (fn [_] {:status :clean}))))
              (is (thrown-with-msg? clojure.lang.ExceptionInfo #"boom"
                    (#'envision/under-claim "p" "w" "r" {:base "b"} (fn [_] (throw (ex-info "boom" {}))))))))
          (is (< (- (System/currentTimeMillis) t0) 10000)
              "a release the core takes and never answers holds the review no longer than the bound")
          (is (= ["loop:p/r" :failed] @ended) "the stream was ended before the claim was let go"))))))

(deftest a-review-prints-the-fabric-laws-the-change-breaks-and-mains-in-one-line
  (let [law {:structure :fukan.fabric.claim/Claim :law "every claim has an owner" :offenders [["c"]]}
        out (with-out-str (#'envision/print-review!
                           {:status :clean :rounds 1 :at-stake [] :live []
                            :laws {:own [law] :main [(assoc law :law "owned below" :offenders [["x"] ["y"]])]
                                   :undecided [] :attributed? true}}))]
    (is (str/includes? out "fabric laws (a reading — nothing here routes or refuses):"))
    (is (str/includes? out "this change breaks fukan.fabric.claim/Claim — every claim has an owner: 1 offending (c)"))
    (is (str/includes? out "main already breaks 1 law(s), 2 offending — owned below")))
  (is (not (str/includes? (with-out-str (#'envision/print-review! {:status :clean :rounds 1 :at-stake [] :live []}))
                          "fabric laws"))
      "no laws, no section"))
