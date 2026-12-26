(ns tasks.nido-envision-review-test
  "The implementation review's verb: the :review it records is the ledger's, and renders."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [malli.core :as m]
            [nido.coordinator.record.activity :as activity]
            [nido.coordinator.record.drain :as drain]
            [nido.coordinator.record.records :as records]
            [nido.coordinator.record.standing :as standing]
            [nido.coordinator.record.workstream :as ws]
            [nido.coordinator.report :as report]
            [nido.coordinator.agent :as agent]
            [nido.platform.core :as core]
            [nido.platform.project :as nido-project]
            [nido.review.implementation :as impl]
            [nido.session.lifecycle :as lifecycle]
            [nido.test.drain-claim :as drain-claim]
            [nido.test.phases :as phases]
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

(deftest a-design-that-did-not-clear-always-says-what-holds-it
  (let [lines (fn [r] (vec (#'envision/held-lines {"c" {:doc "A claim."}} r)))]
    (is (= ["the design is held back by what no one above is asked for:"
            "  c  — A claim.\n      → due, because of rebutted, premise-not-met"
            "  d  — \n      → the reading holds nothing by this name"]
           (lines {:held-by [{:id "c" :status :due :because [:rebutted :premise-not-met]}
                             {:id "d" :status :absent :because []}]
                   :designer [{:id "x" :why :unserved}]})))
    (is (= [] (lines {:held-by [] :designer [{:id "x" :why :unserved}]})) "what is asked of the agent says it")
    (is (= [] (lines {:held-by [] :person ["a"]})) "or what is asked of the person")
    (is (= 1 (count (lines {:held-by [] :designer [] :person []}))) "never nothing at all")))

(deftest a-finished-review-is-recorded-in-the-ledgers-shape
  (let [e (#'envision/review-entry finished "fabric-review-1" {:seq 7} nil)]
    (is (m/validate report/FabricReview e) (pr-str (m/explain report/FabricReview e)))
    (is (m/validate report/ReviewReportAny e) "and read as a :review")
    (is (= {:seq 7} (:design e)) "it cites the design it was judged under")
    (is (= ["design:board-sorts"] (:fixer e)))
    (testing "a drain slice's cites the batch it held the slice to beside its design, where it holds one"
      (let [e (#'envision/review-entry finished "fabric-review-1" {:seq 7} {:plan 3 :instances ["g@a"] :rulings {"g@a" "home.edn says so"}})]
        (is (m/validate report/FabricReview e) (pr-str (m/explain report/FabricReview e)))
        (is (= {:plan 3 :instances ["g@a"]} (:batch e)))
        (is (= {:seq 7} (:design e)) "the ledger refuses a review naming no design where there is one")
        (is (nil? (:design (#'envision/review-entry finished "fabric-review-1" nil {:plan 3 :instances []}))))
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
  [{:keys [opts configured status append ws-id batch] :or {ws-id "ws-1"}}]
  (let [seen (atom {})
        held (atom false)]
    (with-redefs [lifecycle/worktree-from-cwd     (constantly "/wt")
                  nido-design/coords              (constantly ["p" "/wt"])
                  envision/ws-of                  (constantly ws-id)
                  standing/governing-design       (constantly nil)
                  envision/slice-batch            (constantly batch)
                  impl/change                     (constantly {:base "b" :files []})
                  nido-project/get-project        (constantly (cond-> {} configured (assoc :reviewer configured)))
                  agent/agents                    (constantly #{:claude :codex})
                  agent/default-agent             (constantly :claude)
                  envision/under-claim            (fn [_ _ _ _ f]
                                                    (reset! held true)
                                                    (try (f (fn [& _])) (finally (reset! held false))))
                  impl/review!                    (fn [ctx] (swap! seen assoc :reviewer (:reviewer ctx) :ctx ctx)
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

(deftest a-slice-s-review-is-given-its-batch-with-the-coordinator-s-rulings
  ;; [a-ruling-is-weighed-never-obeyed]
  (let [batch {:plan 3 :instances ["g@a" "g@b"] :rulings {"g@a" "home.edn says so"}}
        ctx   (:ctx (run-review {:status :clean :append (constantly {}) :batch batch}))]
    (is (= {:must-hold ["g@a" "g@b"] :rulings {"g@a" "home.edn says so"}} (select-keys ctx [:must-hold :rulings]))
        "the ruled instance is still held to: a ruling excuses nothing")))

(deftest a-slice-with-a-design-of-its-own-has-its-review-recorded-by-the-verb
  ;; the verb's own claim, stream and append, over real records: only the judging is stood in for
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (let [d (drain-claim/claimed! :nido (drain/start-drain! :nido {:established-by {:commit "abcdef1"} :exit "x"}))
              _ (drain/approve-recipe! :nido d (drain/propose-recipe! :nido d {:reason "r" :recipe {:steps ["s"] :ready-gates ["g"] :standing-orders []
                                                                                                    :counter {:command "c"}}}))
              c (drain/record-census! :nido d {:recipe (:seq (drain/recipe (ws/read-ws :nido d))) :remaining 1 :due ["g@a"]})
              s (drain/start-slice! :nido d (drain/plan-slice! :nido d {:instances ["g@a"] :rests-on [] :census c}) :nido)
              n (phases/two-phased! :nido s)]
          (with-redefs [lifecycle/worktree-from-cwd (constantly "/wt")
                        nido-design/coords          (constantly [:nido "/wt"])
                        envision/ws-of              (constantly s)
                        impl/change                 (constantly {:base "b" :files []})
                        impl/review!                (fn [_] {:status :clean :rounds 1 :change {:base "b" :files []}})]
            (let [code (atom nil)
                  out  (with-out-str (reset! code (#'envision/review-cmd* {:cwd "/wt" :reviewer "claude"})))]
              (is (= 0 @code) out)))
          (let [w (ws/read-ws :nido s)
                r (last (ws/entries-of :nido s :review))]
            (is (= {:seq n} (:design r)))
            (is (= ["g@a"] (get-in r [:batch :instances])))
            (is (true? (boolean (ws/slice-review-passed? w))) "and the slice stands reviewed by it"))))
      (finally (fs/delete-tree tmp)))))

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

(deftest a-change-no-review-searched-is-reviewed-before-it-lands
  (let [ran  (atom 0)
        ask  (fn [outcomes exit]
               (reset! ran 0)
               (let [left (atom outcomes)]
                 (with-redefs [lifecycle/worktree-from-cwd (constantly nil)
                               nido-design/coords          (constantly ["p" "/tmp/wt"])
                               impl/change                 (constantly {:base "b" :tip "t" :files []})
                               impl/outcome-of             (fn [& _] (let [o (first @left)] (swap! left rest) o))
                               envision/run-review!        (fn [_] (swap! ran inc) exit)]
                   (let [r (atom nil)] (with-out-str (reset! r (envision/review-first! "/tmp/wt"))) @r))))
        seen {:status :clean :lens :answered}]
    (is (nil? (ask [seen] 0)))
    (is (zero? @ran) "a change a review searched as it is asks for none")
    (is (nil? (ask [(assoc seen :status :agent :gaps [{:statement "x"}])] 0)))
    (is (zero? @ran) "nor does one whose review found something: that is the gate's to say")
    (doseq [o [nil {:status :unreadable :unreadable ["/o"]} {:status :clean :lens :none}]]
      (is (nil? (ask [o seen] 0)))
      (is (= 1 @ran) (str "reviewed once: " (pr-str o))))
    (testing "a review that did not end clear lands nothing, and is not run again"
      (doseq [exit [1 2 3 124]]
        (is (str/includes? (:refused (ask [nil seen] exit)) (str "exit " exit)))
        (is (= 1 @ran))))
    (testing "what it says of the change: nothing, where it neither searched it nor named what is owed"
      (doseq [[after exit unanswered] [[seen 1 nil] [seen 2 nil] [nil 2 true] [nil 3 true] [nil 1 true] [nil 124 true] [nil 0 true]
                                       [{:status :unreadable :unreadable ["/o"]} 0 true]
                                       [{:status :unreadable :unreadable ["/o"]} 1 true]
                                       [{:status :unreadable :unreadable ["/o"]} 2 true]
                                       [{:status :agent :lens :silent} 2 nil] [{:status :person :lens :silent} 3 nil]
                                       [{:status :agent :lens :silent} 1 nil] [{:status :stalled :lens :silent} 2 true]
                                       [{:status :clean :lens :none} 0 true]]]
        (let [r (ask [nil after] exit)]
          (is (= unanswered (:unanswered? r)) (pr-str after exit))
          (is (not (and unanswered (str/includes? (:way-out r) "settle what the review names"))) (pr-str after exit)))))
    (testing "an outcome that stood before a review whose Job never ran is no finding of that review"
      (let [old {:status :agent :lens :silent :run "r1"}]
        (is (true? (:unanswered? (ask [old old] 2))))
        (is (nil? (:unanswered? (ask [old (assoc old :run "r2")] 2))))))
    (testing "nor does a change edited while it was reviewed"
      (is (str/includes? (:refused (ask [nil nil] 0)) "still no review has seen"))
      (is (= 1 @ran)))
    (testing "a change jj cannot read, a plain git worktree's, is reviewed once and refused with a way out"
      (doseq [exit [0 1]]
        (reset! ran 0)
        (with-redefs [lifecycle/worktree-from-cwd (constantly nil)
                      nido-design/coords          (constantly ["p" "/tmp/wt"])
                      impl/change                 (fn [_] (throw (ex-info "jj log: There is no jj repo in \".\"" {})))
                      envision/run-review!        (fn [_] (swap! ran inc) exit)]
          (let [r (atom nil)]
            (with-out-str (reset! r (envision/review-first! "/tmp/wt")))
            (is (= 1 @ran))
            (is (str/includes? (:refused @r) "There is no jj repo"))
            (is (:unanswered? @r))
            (is (str/includes? (:way-out @r) "jj workspace"))))))
    (with-redefs [lifecycle/worktree-from-cwd (constantly nil) nido-design/coords (constantly nil)]
      (is (nil? (envision/review-first! "/nowhere")) "a directory of no project has no review to ask for"))))

(deftest outside-the-runtime-a-review-encloses-with-the-harness-before-it-runs
  ;; r5-cutover B1: the review land:check names as its way out runs from a host checkout — the
  ;; harness's driver is registered before the verb runs here or opens its :review Job.
  (let [order (atom [])]
    (with-redefs [nido.boot.jobs/harness-outside-runtime! (fn [] (swap! order conj :registered) true)
                  nido.review.cwd/project+ws-from-cwd (constantly nil)]
      (envision/as-review-job "nido:review:loop" [] (fn [] (swap! order conj :ran) :ran-here)))
    (is (= [:registered :ran] @order) "registered first, then the verb runs here (no workstream)")))

(deftest a-review-job-that-was-not-told-its-job-opens-no-second-one
  (let [why @#'envision/unidentified-job]
    (is (nil? (why {})) "a person's run")
    (is (nil? (why {"NIDO_REVIEW_JOB" "1" "NIDO_CORE_JOB" "review-1"})) "the Attempt, told its Job")
    (is (nil? (why {"NIDO_CORE_JOB" "job-1"})) "a turn's")
    (is (str/includes? (str (why {"NIDO_REVIEW_JOB" "1"})) "opens no second one"))))
