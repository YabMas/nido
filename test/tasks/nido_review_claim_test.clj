(ns tasks.nido-review-claim-test
  "What a review invocation does when the workstream is already claimed. The
   branch is the whole layer: asking for the round that is already running means
   you want to watch it; asking for a different one means you want work the
   holder is not doing."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [nido.coordinator.lane.pipeline :as pipeline]
   [nido.coordinator.record.activity :as activity]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.view.activity :as act]
   [nido.test.claims :as claims]
   [nido.platform.core :as core]
   [nido.review.frontend :as frontend]
   [nido.review.record :as record]
   [nido.review.stages :as stages]
   [nido.review.tree :as tree]
   [tasks.nido-review :as review]))

(use-fixtures :each
  (fn [f]
    (let [tmp (str (fs/create-temp-dir {:prefix "nido-review-claim"}))]
      (try (with-redefs [core/nido-root (constantly tmp)]
             (doseq [[p w] [[:brian "ws-1"] [:nido "ws-1"] [:nido "ws-9"]]] (claims/held-by-core! p w))
             (f))
           (finally (fs/delete-tree tmp))))))

(defn- ended-loop!
  "A loop stream of `run-id` on `project`'s ws-1, ended `status` — a holder that finished."
  [project run-id status]
  (let [k (records/open-loop! project run-id {:ws (str (name project) "/ws-1") :kind :diff-review})]
    (records/end-loop! k status "2026-09-03T10:30:00Z")))

(def their {:kind :diff-review :run-id "review-7" :pid 4242
            :started-at "2026-09-03T10:00:00Z"})

(deftest a-refusal-says-what-is-running-not-that-something-is
  (let [msg (review/refusal-lines {:kind :design-round} their nil)]
    (testing "names the activity in words rather than printing a keyword"
      (is (str/includes? msg "a branch review"))
      (is (str/includes? msg "a design round"))
      (is (not (str/includes? msg ":diff-review"))))
    (testing "carries what the reader needs next: the report, and the pid they
              would have to end — ending a run is theirs to decide"
      (is (str/includes? msg "bb nido:runs:show review-7 :json true"))
      (is (str/includes? msg "4242"))
      (is (str/includes? msg "kill 4242")))
    (testing "says WHY, so the refusal is not just a locked door"
      (is (str/includes? msg "same tree")))))

(deftest an-unknown-kind-still-produces-a-usable-refusal
  (testing "a claim written by a newer nido must not make an older one print
            nothing useful"
    (let [msg (review/refusal-lines {:kind :diff-review}
                                    (assoc their :kind :some-new-round) nil)]
      (is (str/includes? msg "some-new-round")))))

(deftest a-refusal-does-not-tell-anyone-to-kill-the-coordinator
  (testing "a mechanical round runs INSIDE the daemon, which hosts every other
            workstream it drives — `kill` there ends all of them, so the pid
            stays display and the instruction goes"
    (let [msg (review/refusal-lines {:kind :diff-review}
                                    (assoc their :kind :baseline-round) 4242)]
      (is (not (str/includes? msg "kill")))
      (is (str/includes? msg "coordinator daemon"))
      (is (str/includes? msg "wait for this one to finish"))
      (is (str/includes? msg "4242") "the pid is still shown; it is what it names that changed"))
    (testing "and the same round run by hand is an ordinary process to end"
      (is (str/includes? (review/refusal-lines {:kind :diff-review}
                                               (assoc their :kind :baseline-round) 9999)
                         "kill 4242")))))

(deftest the-same-round-of-a-different-record-is-refused-not-joined
  (testing "a baseline round names WHICH baseline. Joining one that is verifying
            another entry watches it finish and reports a verification of the
            entry nobody verified"
    (let [msg (review/refusal-lines {:kind :baseline-round :target {:seq 7 :code-cwd nil}}
                                    (assoc their :kind :baseline-round
                                           :target {:seq 4 :code-cwd nil})
                                    nil)]
      (is (str/includes? msg "seq 4"))
      (is (str/includes? msg "seq 7"))
      (is (str/includes? msg "one tree cannot answer both")))))

(deftest claiming-runs-the-body-when-nothing-holds-it
  (let [ran (atom false)]
    (with-redefs [review/claimed-workstream (constantly [:nido "ws-1"])]
      (is (= :ok (review/claiming {:cwd "/in/a/session" :kind :diff-review
                                   :run-id "r"}
                                  (fn [] (reset! ran true) :ok)))))
    (is (true? @ran))))

(deftest a-loop-that-resolves-no-workstream-runs-no-round
  (testing "a loop's claim and its stream are a workstream's: where none resolves — a cwd
            outside any session, or a core that cannot answer — nothing runs, and it says so"
    (let [ran (atom 0)
          err (java.io.StringWriter.)]
      (binding [*err* err]
        (dotimes [_ 2]
          (is (= :refused (review/claiming {:cwd "/definitely/not/a/session" :kind :diff-review
                                            :run-id "r"}
                                           (fn [] (swap! ran inc)))))))
      (is (zero? @ran))
      (is (str/includes? (str err) "no workstream resolves")))))

(deftest a-claimed-loop-writes-its-stream-and-ends-it
  (let [ra   (frontend/report-atom {:run-id "review-s" :status "running" :rounds []})
        emit (frontend/emit-fn ra (constantly nil) false)]
    (with-redefs [review/claimed-workstream (constantly [:nido "ws-1"])]
      (review/claiming {:cwd "/in/a/session" :kind :diff-review :run-id "review-s"
                        :report-atom ra}
                       (fn []
                         (emit {:event :run-started :run-id "review-s" :cwd "/w" :base "main" :at "t0"})
                         (frontend/amend! ra assoc :status "converged")
                         :done)))
    (let [k (records/loop-key :nido "review-s")]
      (is (= [:report-opened :run-started :report-amended :report-final]
             (map :kind (records/loop-records k)))
          "every event, every change outside one, and last the report as it was sealed")
      (is (= "converged" (:status (records/sealed-report :nido "review-s"))))
      (is (= :converged (:status (records/loop-of k))))
      (is (= "converged" (:status (frontend/read-report k)))
          "the stream folds to the report the loop held"))))

(deftest a-rows-progress-is-read-from-the-loop-stream
  (let [ra   (frontend/report-atom {:run-id "review-p" :status "running" :rounds []})
        emit (frontend/emit-fn ra (constantly nil) false)
        seen (atom [])]
    (with-redefs [review/claimed-workstream (constantly [:nido "ws-1"])]
      (review/claiming {:cwd "/in/a/session" :kind :diff-review :run-id "review-p"
                        :report-atom ra}
                       (fn []
                         (emit {:event :run-started :run-id "review-p" :cwd "/w" :base "main" :at "t0"})
                         (emit {:event :phase-started :iter 1 :phase :review :at "t1"})
                         (emit {:event :phase-started :iter 1 :phase :review :at "t1"})
                         ;; The writer is asynchronous; a row reads what the core holds.
                         (loop [n 0]
                           (let [o (act/observe :nido "ws-1")]
                             (if (or (:progress o) (> n 200))
                               (swap! seen conj o)
                               (do (Thread/sleep 25) (recur (inc n))))))
                         :done)))
    (let [k (records/loop-key :nido "review-p")]
      (is (= {:round 1 :phase :review :findings 0} (:progress (first @seen)))
          "the row's progress is the loop stream's newest :progress record")
      (is (= 1 (count (filter #(= :progress (:kind %)) (records/loop-records k))))
          "written when the progress moves, not on every event"))
    (is (nil? (act/observe :nido "ws-1")) "and once the claim is let go no row says it runs")))

(deftest the-claim-vocabulary-covers-every-record-loop
  (testing "a loop whose claim nobody enumerated must fail loudly rather than
            write a kind no surface can render"
    (is (every? activity/kinds (vals @#'review/record-loop-kinds)))
    (is (= #{"baseline" "design"} (set (keys @#'review/record-loop-kinds))))))

(deftest every-claim-kind-has-a-label
  (testing "a kind with no label would print as a raw keyword at the one moment
            a person is being told why their command did not run"
    (is (= activity/kinds (set (keys @#'review/kind-labels))))))

(deftest a-join-paints-the-frame-the-holder-is-painting
  (testing "a record round is painted by the record frame, and a join happens
            only when the two kinds agree — so the frame the caller would have
            drawn for itself is the holder's own. Through the diff review's
            frame a baseline round is headed `base nil` and says nothing about
            its verdict."
    (let [captured (atom nil)
          joined   (atom nil)
          mine     (fn [_report _now] "the record frame")]
      (with-redefs [frontend/follow! (fn [opts] (reset! captured opts) :detached)]
        (with-out-str
          (reset! joined (review/join-or-refuse! {:kind :baseline-round :render-fn mine}
                                                 (assoc their :kind :baseline-round)
                                                 :nido "ws-1")))
        (is (= :detached @joined))
        (is (= "the record frame" ((:render-fn @captured) {} nil))))
      (testing "and a caller with no frame of its own leaves follow! its default"
        (with-redefs [frontend/follow! (fn [opts] (reset! captured opts) :detached)]
          (with-out-str (review/join-or-refuse! {:kind :diff-review} their :nido "ws-1")))
        (is (not (contains? @captured :render-fn)))))))

(deftest a-joiner-follows-the-holders-stream-until-it-ends
  (testing "a holder that dies leaves its stream unended and its claim to lapse; the joiner
            keeps following until reconcile ends the stream, and answers the status it ends
            with — never :detached for a claim that went first"
    (let [states (atom (conj (vec (repeat 4 {:loop {:run-id "review-7"} :status :running}))
                             {:loop {:run-id "review-7"} :status :abandoned :closed? true}))
          joined (atom nil)]
      (with-redefs [records/loop-of      (fn [_] (let [[x & more] @states]
                                                   (when more (reset! states (vec more)))
                                                   x))
                    records/loop-records (constantly [])
                    activity/read-live   (constantly nil)]
        (with-out-str
          (reset! joined (review/join-or-refuse! {:kind :diff-review} their :nido "ws-1"))))
      (is (= :abandoned @joined))))
  (testing "while the core holds no stream for the holder, the joiner stops once THAT holder
            no longer holds the claim — a replacement's claim says nothing about this run"
    (let [captured (atom nil)]
      (with-redefs [frontend/follow! (fn [opts] (reset! captured opts) :detached)]
        (with-out-str (review/join-or-refuse! {:kind :diff-review} their :nido "ws-1")))
      (let [stop? (:stop? @captured)]
        (with-redefs [activity/read-live (constantly their)]
          (is (false? (stop?)) "the run it attached to still holds the claim"))
        (with-redefs [activity/read-live (constantly (assoc their :run-id "review-8"))]
          (is (true? (stop?)) "a replacement holds it"))
        (with-redefs [activity/read-live (fn [& _] (throw (ex-info "core down" {})))]
          (is (false? (stop?)) "a core that cannot answer is not a holder gone"))))))

(deftest a-refusal-whose-holder-let-go-still-joins-the-holder-the-core-named
  (testing "the take can be refused and a read after it come back empty, when the holder
            releases in between. The caller acts on the holder the core's refusal named — it
            joins that run rather than taking the claim again and running a second review."
    (let [holding (promise)
          release (promise)
          holder  (future (activity/with-claim
                            :nido "ws-9"
                            {:kind :diff-review :run-id "held-here"}
                            (fn [] (deliver holding true) @release)))]
      (try
        @holding
        (let [ran (atom false)
              err (java.io.StringWriter.)
              out (java.io.StringWriter.)
              res (binding [*err* err *out* out]
                    (with-redefs [stages/project+ws-from-cwd (constantly [:nido "ws-9"])
                                  frontend/follow!   (constantly :detached)
                                  activity/read-live (constantly nil)]
                      (review/claiming {:cwd "/in/a/session" :kind :diff-review
                                        :run-id "r"}
                                       (fn [] (reset! ran true) :ok))))]
          (is (false? @ran) "nothing ran — the claim was never taken")
          (is (= :detached res) "the named holder was joined; its stream holds no terminal status")
          (is (str/includes? (str out) "attached to held-here")))
        (finally (deliver release :done) @holder)))))

(deftest a-join-returns-the-holders-own-outcome
  (testing "the record loops have an in-process caller — lane.drive/run-stage! —
            that reads what they return as a work outcome, and classifies
            anything it does not recognise as :escalate. A follower reporting
            that it followed turns a holder's :sufficient into a parked blocker."
    (do
      (ended-loop! :nido "review-7" :sufficient)
      (with-redefs [frontend/follow! (constantly :sufficient)]
        (let [holder their
              joined (atom nil)]
          (with-out-str (reset! joined (review/join-or-refuse! {:kind :diff-review}
                                                               holder :nido "ws-1")))
          (is (= :sufficient @joined)))))
    (testing "and the status following saw the stream end with is the answer, never a
              re-read after it — a core restarting meanwhile does not turn it into :detached"
      (with-redefs [frontend/follow!   (constantly :sufficient)
                    records/loop-of    (fn [_] (throw (ex-info "core restarting" {})))
                    activity/read-live (fn [_ _] (throw (ex-info "core restarting" {})))]
        (let [joined (atom nil)]
          (with-out-str (reset! joined (review/join-or-refuse! {:kind :diff-review}
                                                               their :nido "ws-1")))
          (is (= :sufficient @joined)))))
    (testing "and :detached only when the report cannot say — a fact about the
              machinery, which is how the driver reads it"
      (with-redefs [frontend/follow! (constantly :detached)]
        (let [joined (atom nil)]
          (with-out-str (reset! joined (review/join-or-refuse!
                                        {:kind :diff-review}
                                        (assoc their :run-id "review-unstreamed")
                                        :nido "ws-1")))
          (is (= :detached @joined)))))))

(deftest a-round-of-a-different-record-is-refused-rather-than-followed
  (testing "kind alone is not the same work: a baseline round verifying entry 4
            is not the round somebody asked for on entry 7"
    (let [followed (atom false)
          err      (java.io.StringWriter.)
          res      (with-redefs [frontend/follow! (fn [_] (reset! followed true) :detached)]
                     (binding [*err* err]
                       (review/join-or-refuse!
                        {:kind :baseline-round :target {:seq 7 :code-cwd nil}}
                        (assoc their :kind :baseline-round :target {:seq 4 :code-cwd nil})
                        :nido "ws-1")))]
      (is (= :refused res))
      (is (false? @followed) "nothing was joined")
      (is (str/includes? (str err) "seq 4")))
    (testing "and the same target IS joined"
      (with-redefs [frontend/follow! (constantly :detached)]
        (let [joined (atom nil)]
          (with-out-str
            (reset! joined (review/join-or-refuse!
                            {:kind :baseline-round :target {:seq 7 :code-cwd nil}}
                            (assoc their :kind :baseline-round :target {:seq 7 :code-cwd nil})
                            :nido "ws-1")))
          (is (= :detached @joined) "followed; its report says nothing else"))))))

(deftest a-finished-runs-status-never-becomes-this-invocations-answer
  (testing "the holder is the one the core named when it refused this take, so its verdict is
            this invocation's answer even when another run holds the claim once following stops"
    (let [_   (ended-loop! :nido "review-old" :converged)
          was {:kind :diff-review :target {:base "main"} :run-id "review-old"
               :pid 4242 :started-at "2026-09-03T09:00:00Z"}
          res (with-redefs [frontend/follow! (constantly :converged)
                            activity/read-live (constantly (assoc was :run-id "review-new"))]
                (binding [*out* (java.io.StringWriter.)]
                  (review/join-or-refuse! {:kind :diff-review :target {:base "main"}}
                                           was :nido "ws-8")))]
      (is (= :converged res))))

  (testing "and a holder that finished and LET GO is the one this asked about,
            so its verdict is the answer — the in-process driver reads this
            return as a work outcome, and :detached there parks a blocker"
    (let [_    (ended-loop! :nido "review-old" :converged)
          mine {:kind :diff-review :target {:base "main"} :run-id "review-old"
                :pid 4242 :started-at "t"}
          res  (atom nil)]
      (with-redefs [frontend/follow! (constantly :converged)
                    activity/read-live (constantly nil)]   ; claim free again
        (with-out-str
          (reset! res (review/join-or-refuse! {:kind :diff-review :target {:base "main"}}
                                              mine :nido "ws-8"))))
      (is (= :converged @res)))))

(deftest a-record-round-publishes-the-tree-it-actually-judges
  (testing "a round given its own worktree and one reading the worktree in place do
            identical work, so they publish one target and the second joins"
    (let [captured (atom [])]
      (with-redefs [review/claiming (fn [opts _f] (swap! captured conj (:target opts)) :stopped)
                    tree/reading    (fn [_ _ wt _] {:dir wt})]
        (#'review/record-loop-cmd*
         {:kind "baseline" :pipeline [] :finding-key identity}
         {:cwd "/wt" :code-cwd nil})
        (#'review/record-loop-cmd*
         {:kind "baseline" :pipeline [] :finding-key identity}
         {:cwd "/wt" :code-cwd "/wt"}))
      (is (= 2 (count @captured)))
      (is (apply = @captured) "identical work must publish an identical target")))
  (testing "a produced tree is published as its reading, never as the fresh directory
            each run produces it in"
    (let [captured (atom nil)]
      (with-redefs [review/claiming (fn [opts _f] (reset! captured (:target opts)) :stopped)
                    tree/reading    (fn [_ _ _ _] {:rev "abc" :overlay [] :ahead 3})]
        (with-out-str
          (#'review/record-loop-cmd*
           {:kind "baseline" :pipeline [] :finding-key identity}
           {:cwd "/wt" :seq 4})))
      (is (= {:seq 4 :tree {:rev "abc" :overlay []}} @captured)))))

(deftest a-round-given-no-tree-reads-the-one-its-kind-asks-for
  ;; The whole point of the default: what the pipeline is handed is the reading's
  ;; directory, the kind decides the reading, and a tree the caller names goes
  ;; through untouched — re-survey included, which is why it travels separately.
  (let [asked (atom []) handed (atom [])]
    (with-redefs [review/claiming    (fn [_ f] (f))
                  tree/reading       (fn [kind _ _ _] (swap! asked conj kind) {:rev "abc" :overlay []})
                  tree/with-reading! (fn [_ reading _ _ f] (f (or (:dir reading) "/produced")))
                  review/record-loop-body (fn [opts] (swap! handed conj (select-keys opts [:code-cwd :survey-cwd])) :ok)]
      (with-out-str
        (#'review/record-loop-cmd* {:kind "design" :pipeline [] :finding-key identity} {:cwd "/wt"})
        (#'review/record-loop-cmd* {:kind "baseline" :pipeline [] :finding-key identity} {:cwd "/wt"})
        (#'review/record-loop-cmd* {:kind "design" :pipeline [] :finding-key identity}
                                   {:cwd "/wt" :code-cwd "/named"})))
    (is (= [:design :baseline] @asked) "a named tree asks for no reading")
    (is (= [{:code-cwd "/produced" :survey-cwd nil}
            {:code-cwd "/produced" :survey-cwd nil}
            {:code-cwd "/named" :survey-cwd "/named"}]
           @handed))))

(deftest a-record-judge-reads-a-tree-whose-parent-holds-no-earlier-round
  ;; The judge's cwd is the produced tree, and its parent is the first directory it lists: were the
  ;; tree inside the run directory, every earlier round's prompt and answer would sit beside it,
  ;; and a second judge reading its peer's verdict is no independent reading.
  (let [dir (atom nil) run-id (atom nil)]
    (with-redefs [review/claiming    (fn [_ f] (f))
                  tree/reading       (fn [_ _ _ _] {:rev "abc" :overlay []})
                  tree/with-reading! (fn [_ _ id d _] (reset! run-id id) (reset! dir d) :ok)]
      (with-out-str
        (#'review/record-loop-cmd* {:kind "design" :pipeline [] :finding-key identity} {:cwd "/wt"})))
    (let [run    (str (cstate/run-dir @run-id))
          parent (str (fs/parent @dir))]
      (is (some? @dir))
      (is (not (str/starts-with? (str @dir) (str run "/"))) "the tree is not inside the run directory")
      (is (not (str/starts-with? (str run "/") (str parent "/")))
          "nor is its parent the run directory or any directory holding it"))))

(deftest a-round-whose-record-names-a-revision-jj-cannot-produce-launches-nothing
  ;; The record's revision is what the round reads, so one jj cannot produce is a refusal: no
  ;; claim, no tree, no judge — and never the fork point in its place.
  (let [read-at (atom nil) claimed (atom false) body (atom false)]
    (with-redefs [record/surveyed-revision (fn [_ kind _] (when (= :baseline kind) "0123456789abcdef"))
                  tree/reading (fn [kind p wt rev]
                                 (reset! read-at rev)
                                 {:refused (str "the record's surveyed revision " rev " cannot be read"
                                                " — pass :code-cwd to judge a named directory")})
                  review/claiming (fn [_ f] (reset! claimed true) (f))
                  review/record-loop-body (fn [_] (reset! body true) :ok)]
      (let [out (with-out-str
                  (is (thrown-with-msg? clojure.lang.ExceptionInfo #"refused: the record's surveyed revision"
                                        (#'review/record-loop-cmd* {:kind "baseline" :pipeline [] :finding-key identity}
                                                                   {:cwd "/wt"}))))]
        (is (str/includes? out ":code-cwd") "the round says how to judge a named directory instead"))
      (is (= "0123456789abcdef" @read-at) "the reading was asked for the record's own revision")
      (is (false? @claimed) "no claim is taken")
      (is (false? @body) "and no round runs"))))

;; ── A verb that runs a stage the ledger did not choose ──────────────────────

(deftest a-verb-that-agrees-with-the-position-says-nothing
  (with-redefs [stages/project+ws-from-cwd (constantly [:brian "ws-1"])
                pipeline/of (constantly {:at :designed
                                         :next {:stage :decide-design
                                                :mode :mechanical}})]
    (is (nil? (review/off-position-line "/w" :design-round)))))

(deftest a-baseline-round-is-no-stage-so-it-disagrees-with-nothing
  (with-redefs [stages/project+ws-from-cwd (constantly [:brian "ws-1"])
                pipeline/of (constantly {:at :design-decided
                                         :next {:stage :approve-design :mode :human}})]
    (is (nil? (review/off-position-line "/w" :baseline-round))
        "a survey is checked on demand; no position ever owes one")))

(deftest a-verb-that-disagrees-names-both-stages-and-runs-anyway
  ;; A line, never a refusal: every legitimate use of these verbs is a person
  ;; who knows the position and means something else — an older :seq, another
  ;; :code-cwd. Refusing would take the override away where it is most wanted.
  (with-redefs [stages/project+ws-from-cwd (constantly [:brian "ws-1"])
                pipeline/of (constantly {:at :design-decided
                                         :next {:stage :approve-design
                                                :mode :human}})]
    (let [line (review/off-position-line "/w" :design-round)]
      (is (some? line))
      (is (str/includes? line "approve-design") "what is owed")
      (is (str/includes? line "decide-design") "and what was asked for")
      (is (str/includes? line "bb nido:attach") "and the door that would not have guessed"))))

(deftest a-run-outside-a-workstream-has-nothing-to-disagree-with
  (with-redefs [stages/project+ws-from-cwd (constantly nil)]
    (is (nil? (review/off-position-line "/w" :diff-review)))))

(deftest a-terminal-position-owes-nothing-so-nothing-is-said
  (with-redefs [stages/project+ws-from-cwd (constantly [:brian "ws-1"])
                pipeline/of (constantly {:at :shipped :next nil})]
    (is (nil? (review/off-position-line "/w" :diff-review)))))

(deftest a-joiner-answers-the-holders-status-from-its-stream
  (let [k (records/open-loop! :nido "holder-run" {:ws "nido/ws-1" :kind :design-round :target {:seq 3}})]
    (records/end-loop! k :sufficient "t1")
    (let [out (with-out-str
                (is (= :sufficient
                       (review/join-or-refuse! {:kind :design-round :target {:seq 3}}
                                               {:run-id "holder-run" :kind :design-round :target {:seq 3}}
                                               :nido "ws-1"))))]
      (is (str/includes? out "ended sufficient")))))

(deftest a-loop-that-threw-before-finishing-leaves-its-stream-for-settlement
  (let [ra (frontend/report-atom {:run-id "review-threw" :status "running" :rounds []})]
    (is (thrown? clojure.lang.ExceptionInfo
                 (#'review/with-loop-stream {:project :nido :ws-id "ws-1" :kind :diff-review
                                             :target {:base "main"} :run-id "review-threw"
                                             :report-atom ra :sink (frontend/sink-of ra)}
                                            #(throw (ex-info "a fixer launch refused" {})))))
    (let [sm (records/loop-of (records/loop-key :nido "review-threw"))]
      (is (some? sm))
      (is (not (:closed? sm))
          "unended, so `reconcile/dead-loops` finds it once the claim is let go and settles it"))))

(deftest a-loop-whose-records-did-not-all-commit-is-not-ended-over-them
  (let [ra    (frontend/report-atom {:run-id "review-slow" :status "converged" :rounds []})
        ended (atom [])]
    (with-redefs [records/loop-appender (fn [_] {:append! (fn [_]) :flush! (constantly false) :close! (fn [])})
                  records/end-loop!     (fn [& args] (swap! ended conj args))]
      (binding [*err* (java.io.StringWriter.)]
        (#'review/with-loop-stream {:project :nido :ws-id "ws-1" :kind :diff-review
                                    :target {:base "main"} :run-id "review-slow"
                                    :report-atom ra :sink (frontend/sink-of ra)}
                                   (constantly :done))))
    (is (empty? @ended)
        "an end sent now could commit ahead of the queued records and get the sealed report refused")))

(deftest a-loop-makes-the-run-directory-its-artifacts-are-kept-in
  (let [ra (frontend/report-atom {:run-id "review-dir" :status "converged" :rounds []})
        cstate-run-dir (requiring-resolve 'nido.coordinator.record.state/run-dir)]
    (binding [*err* (java.io.StringWriter.)]
      (#'review/with-loop-stream {:project :nido :ws-id "ws-1" :kind :diff-review
                                  :target {:base "main"} :run-id "review-dir"
                                  :report-atom ra :sink (frontend/sink-of ra)}
                                 (fn [] (is (fs/directory? (cstate-run-dir "review-dir"))
                                            "before the first round, with no lock or report writer to make it"))))))
