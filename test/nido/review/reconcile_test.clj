(ns nido.review.reconcile-test
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.record.activity :as activity]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.record.session :as csession]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.source.queue :as queue]
   [nido.platform.core :as core]
   [nido.review.frontend :as frontend]
   [nido.review.reconcile :as reconcile]
   [nido.review.report :as report]
   [nido.review.stages :as stages]
   [nido.session.lifecycle :as lifecycle]
   [nido.test.claims :as claims])
  (:import
   [java.time Instant]))

(def ^:private tree "/Users/x/Code/brian-worktrees/fix-thing")

(defn- report-in
  "A report folded to `phases` of round 1, never finalized — the shape a run
   leaves behind when its process disappears."
  [run-id cwd phases]
  (-> (report/init {:run-id run-id :cwd cwd :base "main" :started-at "t0"})
      (assoc :rounds [{:round 1 :status "running" :started-at "t0" :ended-at nil
                       :phases phases}])))

(def ^:private reviewing
  [{:phase "review" :status "running" :started-at "t0" :ended-at nil
    :layers [{:label "a1" :status "running"}]}])

(def ^:private read-one-then-died
  "A run that got one layer's answer back and was killed on the next."
  [{:phase "review" :status "running" :started-at "t0" :ended-at nil
    :layers [{:label "a1" :status "reviewed" :findings 0}
             {:label "stack" :stack? true :status "running"}]}])

(def ^:private fixing
  [{:phase "review" :status "ok" :started-at "t0" :ended-at "t1"
    :layers [{:label "a1" :status "reviewed" :findings 2}]}
   {:phase "warden" :status "ok" :started-at "t1" :ended-at "t2" :rulings []}
   {:phase "fix" :status "running" :started-at "t2" :ended-at nil}])

(defn- loop-key [run-id] (records/loop-key :brian run-id))

(def ^:dynamic ^:private *ws-id*
  "The workstream `write-run!` records a run's stream under, as a loop records the one it claimed."
  "ws-1")

(defn- write-run!
  "One run whose loop stream in the core holds `report` — left unended when it is still
   running or was stopped and never settled, as a dead loop leaves it, else ended with its
   status — and a run dir holding an `agent-files` map of `{name age-ms}`: the entries a run's
   own agents write, which are the only ones the quiet window is measured over.

   `age-ms` ages the run dir itself, as a loop's own writes would, and dates a report whose start
   is a placeholder to `age-ms` ago. Stamped last so writing the agent files does not bump it
   back to now."
  ([report age-ms] (write-run! report age-ms {}))
  ([report age-ms agent-files]
   (let [run-id (:run-id report)
         dir    (cstate/run-dir run-id)
         t      (System/currentTimeMillis)
         ;; A run with no agent write is dated by its start, so a report whose start is a
         ;; placeholder started `age-ms` ago.
         report (if (try (Instant/parse (str (:started-at report))) (catch Exception _ nil))
                  report
                  (assoc report :started-at (str (Instant/ofEpochMilli (- t age-ms)))))
         k      (records/open-loop! :brian run-id {:ws (str "brian/" *ws-id*) :kind :diff-review
                                                   :target {:base "main"}})]
     (records/append-loop! k [{:kind :report-opened :report (frontend/sealed report)}])
     (when-not (or (= "running" (:status report))
                   (and (= "interrupted" (:status report)) (nil? (:settled report))))
       (records/end-loop! k (keyword (:status report)) "2026-01-01T00:00:00Z"))
     (fs/create-dirs dir)
     (doseq [[nm age] agent-files]
       (let [f (str (fs/path dir nm))]
         (spit f "")
         (fs/set-last-modified-time f (- t age))))
     (fs/set-last-modified-time dir (- t age-ms))
     k)))

(defn- read-back [run-id]
  (frontend/read-report (loop-key run-id)))

(defn- ended? [run-id]
  (:closed? (records/loop-of (loop-key run-id))))

(defn- ended-ms-ago
  "How long before now `run-id`'s settled report says it ended."
  [run-id]
  (- (System/currentTimeMillis)
     (.toEpochMilli (Instant/parse (:ended-at (read-back run-id))))))

(defn- in-tmp-home
  "Run `f` with ~/.nido pointed at a scratch dir, and with the workstream
   resolution the claim depends on answering yes."
  [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))
                    lifecycle/session-from-cwd (constantly {:project :brian
                                                            :session "fix-thing"})
                    ws/of-session (constantly "ws-1")]
        (claims/held-by-core! :brian "ws-1")
        (f))
      (finally (fs/delete-tree tmp)))))

;; ---- what counts as an orphan -------------------------------------------

(deftest a-run-that-never-ended-on-this-tree-is-an-orphan
  (in-tmp-home
   (fn []
     (write-run! (report-in "review-dead" tree reviewing) 0)
     (let [[o :as os] (reconcile/orphans tree "review-mine")]
       (is (= 1 (count os)))
       (is (= "review-dead" (:run-id o)))
       (is (= {:round 1 :phase "review"} (:in-flight o))
           "where it stopped is what a claimant decides on — every phase but
            fix only reads the tree")))))

(deftest a-finished-run-is-not-an-orphan
  (in-tmp-home
   (fn []
     (write-run! (assoc (report-in "review-done" tree reviewing) :status "converged") 0)
     (is (empty? (reconcile/orphans tree "review-mine"))
         "a terminal report is a verdict somebody reached; re-closing it would
          overwrite that verdict with `orphaned`"))))

(deftest a-run-on-another-tree-is-not-this-claimants-business
  (in-tmp-home
   (fn []
     (write-run! (report-in "review-elsewhere" "/Users/x/Code/other" reviewing) 0)
     (is (empty? (reconcile/orphans tree "review-mine"))
         "holding this workstream's claim says nothing about another worktree,
          where a run with the same shape may be alive"))))

(deftest the-callers-own-run-is-not-an-orphan
  (in-tmp-home
   (fn []
     (write-run! (report-in "review-mine" tree reviewing) 0)
     (is (empty? (reconcile/orphans tree "review-mine"))))))

(deftest a-run-that-recorded-being-stopped-is-settled-for-its-inheritance-alone
  (in-tmp-home
   (fn []
     ;; The run said how it ended, so there is no restamp, no refusal and no
     ;; analysis session to read a run that already accounts for itself. What
     ;; the hook cannot do is write the ledger, so what the run was holding is
     ;; still only in its run dir — settling adds that and nothing else.
     (let [queued (atom [])]
       (with-redefs [queue/enqueue! (fn [e] (swap! queued conj e) "/q/1.edn")]
         (write-run! (report/interrupted (report-in "review-stopped" tree read-one-then-died) "t3") 0)
         (let [out (reconcile/settle! {:cwd tree :run-id "review-mine"})
               r   (read-back "review-stopped")]
           (is (:proceed? out) "it stopped reading, so the tree is as its reviewers found it")
           (is (= "interrupted" (:status r)) "the status it recorded for itself stands")
           (is (some? (:settled r)) "and it is settled once, not on every scan")
           (is (empty? @queued))
           (is (empty? (reconcile/orphans tree "review-mine")))))))))

(deftest a-run-stopped-mid-repair-is-still-an-orphan
  (in-tmp-home
   (fn []
     ;; `report/interrupted` refuses to close this one, and the refusal is for
     ;; this: its fixers had rewritten the tree and nothing else tells the next
     ;; claimant so. A person pressing Ctrl-C is still a branch left mid-repair.
     (let [r (report-in "review-stopped-fixing" tree fixing)]
       (is (nil? (report/interrupted r "t3")))
       (write-run! r 0)
       (is (= ["review-stopped-fixing"] (mapv :run-id (reconcile/orphans tree "review-mine"))))))))

(deftest a-record-round-is-not-a-review-run
  (in-tmp-home
   (fn []
     ;; A baseline round names no base: it judges a ledger entry, not the tree,
     ;; and `analysis/enqueue!` has never been fired for one.
     (write-run! (assoc-in (report-in "baseline-loop-1" tree reviewing)
                           [:target :base] nil)
                 0)
     (is (empty? (reconcile/orphans tree "review-mine"))))))

;; ---- settling ------------------------------------------------------------

(deftest a-dead-run-is-forced-terminal-all-the-way-down
  (in-tmp-home
   (fn []
     (with-redefs [queue/enqueue! (constantly "/q/1.edn")]
       (write-run! (report-in "review-dead" tree reviewing) 0)
       (let [out (reconcile/settle! {:cwd tree :run-id "review-mine"})
             r   (read-back "review-dead")]
         (is (= "orphaned" (:status r))
             "the report is the only record the run leaves, and `running` in it
              is a claim about a process that no longer exists")
         (is (some? (:ended-at r)))
         (is (= {:round 1 :phase "review"} (:orphaned (:reason r)))
             "what it stopped ON, where a finished run carries its judgement")
         (is (= "orphaned" (get-in r [:rounds 0 :status])))
         (is (= "orphaned" (get-in r [:rounds 0 :phases 0 :status]))
             "a phase left saying `running` makes the final frame animate a
              stage that stopped hours ago")
         (is (= "orphaned" (get-in r [:rounds 0 :phases 0 :layers 0 :status]))
             "and the target rows with it: the same spinner argument reaches
              them, and `coverage` reads them to say what the run covered")
         (is (:proceed? out)
             "it died reading the tree, so the branch is exactly what its
              reviewers found and there is nothing to warn about"))))))

(deftest an-orphan-whose-reviewers-never-answered-buys-no-analysis-session
  ;; The measured waste: two runs on this very tree lived 2.6s and 6.7s, each
  ;; killed inside its first review phase, and each provisioned a lite worktree
  ;; and an hour of Opus to report that nothing happened. Settling it is still
  ;; required — the refusal has to clear — but there is no loop behaviour in it.
  (in-tmp-home
   (fn []
     (let [queued (atom [])]
       (with-redefs [queue/enqueue! (fn [e] (swap! queued conj e) "/q/1.edn")]
         (write-run! (report-in "review-dead" tree reviewing) 0)
         (let [out (reconcile/settle! {:cwd tree :run-id "review-mine"})]
           (is (= 1 (count (:settled out))))
           (is (empty? @queued))
           (is (nil? (:analysis (first (:settled out))))
               "the gate is `analysis/worth-analysing?`, so refusing shows up
                here as no envelope rather than as a key nobody set")))))))

(deftest an-orphan-that-got-an-answer-out-of-a-reviewer-is-analysed
  ;; It produced loop behaviour, and how a run that was working came to stop is
  ;; exactly what an analysis reads.
  (in-tmp-home
   (fn []
     (let [queued (atom [])]
       (with-redefs [queue/enqueue! (fn [e] (swap! queued conj e) "/q/1.edn")]
         (write-run! (report-in "review-dead" tree read-one-then-died) 0)
         (reconcile/settle! {:cwd tree :run-id "review-mine"})
         (is (= 1 (count @queued)))
         (is (= {:project :nido :trigger :review-analysis}
                (:target (first @queued))))
         (is (= 1 (get-in (first @queued) [:payload :targets-reviewed]))
             "one target answered for, and the row the run died on is not a
              second — the count the analysis is briefed on is the true one"))))))

(deftest a-run-that-died-repairing-the-branch-refuses-the-next-one
  (in-tmp-home
   (fn []
     (with-redefs [queue/enqueue! (constantly "/q/1.edn")]
       (write-run! (report-in "review-dead" tree fixing) (* 5 60 1000))
       (let [out (reconcile/settle! {:cwd tree :run-id "review-mine"})]
         (is (not (:proceed? out))
             "its fixers outlived it and landed commits no round reviewed, so
              the branch is not what anybody signed off — that is the caller's
              to be told rather than to discover in a report reading 3 layers
              where the branch has 7")
         (is (= 1 (count (:settled out))))
         (is (reconcile/fixing? (first (:settled out)))))
       (testing "and the refusal clears itself"
         (let [again (reconcile/settle! {:cwd tree :run-id "review-mine"})]
           (is (:proceed? again)
               "settling is what makes the refusal fire once: the next
                invocation finds a terminal report and reviews the branch as it
                now stands")))))))

(deftest an-orphan-whose-agent-is-still-writing-is-left-alone
  (in-tmp-home
   (fn []
     (let [queued (atom [])]
       (with-redefs [queue/enqueue! (fn [e] (swap! queued conj e) "/q/1.edn")]
         (write-run! (report-in "review-dead" tree fixing) 0 {"agent.log" 0})
         (let [out (reconcile/settle! {:cwd tree :run-id "review-mine"})]
           (is (not (:proceed? out)))
           (is (= 1 (count (:writing out))))
           (is (empty? (:settled out)))
           (is (empty? @queued)
               "the run is not over — its agents are still writing, and an
                analysis queued now would read a report they have not finished
                producing the evidence for")
           (is (= "running" (:status (read-back "review-dead")))
               "left non-terminal ON PURPOSE, so the refusal repeats for as long
                as something is still rewriting the branch")))))))

(deftest an-orphan-is-dated-by-its-agents-last-write
  (in-tmp-home
   (fn []
     (with-redefs [queue/enqueue! (constantly "/q/1.edn")]
       (write-run! (report-in "review-dead" tree fixing) (* 10 60 1000)
                   {"agent.log" (* 5 60 1000)})
       (reconcile/settle! {:cwd tree :run-id "review-mine"})
       (is (< (* 4 60 1000) (ended-ms-ago "review-dead") (* 6 60 1000))
           "`:ended-at` is a fact about the run, so it has to be when the run
            stopped PRODUCING — dating it to the engine's dying write hands the
            analysis a run that went on working after everything was reaped")))))

(deftest an-orphan-is-never-dated-before-a-phase-its-report-started
  (in-tmp-home
   (fn []
     (with-redefs [queue/enqueue! (constantly "/q/1.edn")]
       ;; The agents went quiet ten minutes ago; the loop then ran a stage of
       ;; its own and opened the warden two minutes ago, writing nothing to
       ;; the run dir, and died there.
       (let [t      (System/currentTimeMillis)
             at     #(str (Instant/ofEpochMilli (- t %)))
             phases [{:phase "review" :status "ok" :started-at (at (* 20 60 1000))
                      :ended-at (at (* 2 60 1000)) :layers [{:label "a1" :status "reviewed"
                                                             :findings 1}]}
                     {:phase "warden" :status "running" :started-at (at (* 2 60 1000))
                      :ended-at nil}]]
         (write-run! (-> (report-in "review-dead" tree phases)
                         (assoc :started-at (at (* 20 60 1000))))
                     (* 20 60 1000)
                     {"agent.log" (* 10 60 1000)})
         (reconcile/settle! {:cwd tree :run-id "review-mine"})
         (let [r      (read-back "review-dead")
               warden (get-in r [:rounds 0 :phases 1])]
           (is (< (ended-ms-ago "review-dead") (* 3 60 1000))
               "the run was alive when it opened the warden, whatever its agents last wrote")
           (is (not (neg? (compare (:ended-at warden) (:started-at warden))))
               "a settled phase ends no earlier than it began")))))))

(deftest an-orphan-whose-agents-never-wrote-is-dated-by-its-start
  (in-tmp-home
   (fn []
     (with-redefs [queue/enqueue! (constantly "/q/1.edn")]
       ;; A run killed before it launched anybody. There is no agent moment to
       ;; name and its start is the one thing its report can say about when it
       ;; was alive; left to a missing one, `:ended-at` would read 1970.
       (write-run! (report-in "review-dead" tree reviewing) (* 5 60 1000))
       (reconcile/settle! {:cwd tree :run-id "review-mine"})
       (let [lag (ended-ms-ago "review-dead")]
         (is (< (* 4 60 1000) lag (* 6 60 1000))))))))

(deftest a-run-that-stopped-reading-is-settled-however-recently-it-wrote
  ;; The quiet window is only ever consulted about the fix phase. A dead
  ;; reviewer mutates nothing, so there is nothing to hold the next run back.
  (in-tmp-home
   (fn []
     (with-redefs [queue/enqueue! (constantly "/q/1.edn")]
       (let [out (do (write-run! (report-in "review-dead" tree reviewing) 0)
                     (reconcile/settle! {:cwd tree :run-id "review-mine"}))]
         (is (:proceed? out))
         (is (= 1 (count (:settled out)))))))))

(deftest a-run-that-folded-no-round-is-closed-without-an-analysis
  (in-tmp-home
   (fn []
     (let [queued (atom [])]
       (with-redefs [queue/enqueue! (fn [e] (swap! queued conj e) "/q/1.edn")]
         ;; No round at all: the fold opens one only when a phase starts, so
         ;; this is a process that vanished before its first reviewer. It is
         ;; refused by the same gate an orphan with an empty round is — nothing
         ;; here treats a folded round as evidence a reviewer ran.
         (write-run! (assoc (report-in "review-stillborn" tree []) :rounds []) 0)
         (let [out (reconcile/settle! {:cwd tree :run-id "review-mine"})]
           (is (= "orphaned" (:status (read-back "review-stillborn"))))
           (is (:proceed? out))
           (is (empty? @queued)
               "no reviewer read a line, so there is no loop behaviour to
                analyse — and an envelope here provisions a worktree and an hour
                of budget to say nothing happened")))))))

(deftest a-claimant-settles-only-the-orphans-of-the-workstream-whose-claim-it-holds
  ;; A loop resolves its workstream once, at its claim. Settling on its way in, it must not
  ;; resolve the tree again: a run another workstream recorded on this tree is not its to settle.
  (in-tmp-home
   (fn []
     (binding [*ws-id* "ws-2"]
       (write-run! (report-in "review-theirs" tree reviewing) (* 5 60 1000)))
     (let [out (binding [stages/*claimed-ws* [:brian "ws-1"]]
                 (reconcile/settle! {:cwd tree :run-id "review-mine"}))]
       (is (empty? (:settled out)))
       (is (= "running" (:status (read-back "review-theirs")))
           "left for the holder of ws-2's claim, or the sweep under it")))))

(deftest a-tree-with-no-workstream-settles-nothing
  ;; `claiming` takes no claim there, so this run has excluded nobody: another
  ;; process may be alive and holding exactly the report this would close.
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))
                    lifecycle/session-from-cwd (constantly nil)]
        (write-run! (report-in "review-dead" tree fixing) (* 5 60 1000))
        (let [out (reconcile/settle! {:cwd tree :run-id "review-mine"})]
          (is (:proceed? out))
          (is (empty? (:settled out)))
          (is (= "running" (:status (read-back "review-dead"))))))
      (finally (fs/delete-tree tmp)))))

;; ---- what a settled run leaves the workstream ----------------------------

(defn- in-tmp-ws
  "`in-tmp-home`, with a real workstream behind the tree, whose id `f` is given."
  [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))
                    queue/enqueue! (constantly "/q/1.edn")]
        (let [ws-id (:id (ws/create! :brian {:external-refs []}))]
          (with-redefs [lifecycle/session-from-cwd (constantly {:project :brian
                                                                :session "fix-thing"})
                        ws/of-session (constantly ws-id)]
            (binding [*ws-id* ws-id]
              (f ws-id)))))
      (finally (fs/delete-tree tmp)))))

(def ^:private killed-mid-fix
  "Round 1 ruled two fixes and a park; the a1 fixer landed its repair, and the
   a2 fixer was launched and never came back."
  [{:phase "review" :status "ok" :started-at "t0" :ended-at "t1" :design-seq nil
    :findings [{:id "f1" :title "Leaks a handle" :file "a.clj" :line-start 3 :from-layer "a1"}
               {:id "f2" :title "Wrong order" :file "b.clj" :line-start 9 :from-layer "a2"}
               {:id "f3" :title "Contradicts the lease" :file "c.clj" :line-start 1 :from-layer "a2"}]
    :layers [{:label "a1" :status "reviewed" :findings 1}
             {:label "a2" :status "reviewed" :findings 2}]}
   {:phase "warden" :status "ok" :started-at "t1" :ended-at "t2"
    :rulings [{:id "f1" :handle "h1" :disposition "fix" :owner-layer "a1"}
              {:id "f2" :handle "h2" :disposition "fix" :owner-layer "a2"}
              {:id "f3" :handle "h3" :disposition "park" :owner-layer "a2"
               :because "a person decides the lease"}]
    :standing [{:what "the retry path" :why-no-finding "outside the change"}]}
   {:phase "fix" :status "running" :started-at "t2" :ended-at nil
    :fixes [{:layer "a1" :commit "c1" :handed ["h1"] :fixed-count 1}]
    :unattempted [{:layer "a2" :handed ["h2"]}]
    :fixing {:layer "a2" :handed ["h2"] :op "op-7"}}])

(deftest a-run-killed-mid-fix-leaves-what-it-was-holding-on-the-ledger
  ;; The measured loss: a run stopped three fixers into its fix stage wrote no
  ;; entry, so its landed repairs read as none, its fix rulings still owed
  ;; reached no later run, and its successor re-derived five of seven findings.
  (in-tmp-ws
   (fn [ws-id]
     (write-run! (report-in "review-dead" tree killed-mid-fix) (* 5 60 1000))
     (let [out   (reconcile/settle! {:cwd tree :run-id "review-mine"})
           entry (ws/latest-entry :brian ws-id :review-settled)
           open  (into {} (map (juxt :id identity)) (:open entry))]
       (is (not (:proceed? out)) "a tree left mid-repair still refuses its next claimant")
       (is (= :orphaned (:status entry)))
       (is (= 1 (:fix-attempts entry)) "the repair that landed is counted, not zero")
       (is (= 3 (:findings-remaining entry)))
       (is (true? (:handed (open "h1")))
           "a repair for it is in the branch and no reviewer read it — it needs
            checking, not doing")
       (is (nil? (:handed (open "h2"))) "its fixer never finished")
       (is (= :park (:disposition (open "h3"))) "a question put to a person outlives the run")
       (is (= 1 (:remaining-parked entry)))
       (is (= [{:what "the retry path" :why-no-finding "outside the change"}] (:standing entry)))
       (is (= {:round 1 :phase "fix"
               :fixing {:layer "a2" :handed ["h2"] :op "op-7"}
               :landed [{:layer "a1" :commit "c1" :handed ["h1"]}]}
              (:stopped entry))
           "where it stopped, which fixer it stopped under, and how to undo it")
       (is (= #{"h1" "h2" "h3"} (set (map :id (stages/prior-open tree))))
           "and the next run inherits it under the warden's handles, the identity
            a park keeps from run to run")
       (is (= "appended" (get-in (read-back "review-dead") [:review-entry :ledger])))))))

(deftest a-dead-run-leaves-the-process-that-hosted-it-on-the-ledger
  ;; Whoever reads the entry was not there: the pid and what started it are the
  ;; only way to ask which process went, and the ledger's closed schema has to
  ;; admit them or the entry is lost.
  (in-tmp-ws
   (fn [ws-id]
     (write-run! (assoc (report-in "review-dead" tree killed-mid-fix)
                        :host {:pid 412 :parent-pid 400 :parent-command "claude"
                               :core {:run "ws-1" :turn "t-2"}
                               :session {:project "nido" :session "s"}})
                 (* 5 60 1000))
     (reconcile/settle! {:cwd tree :run-id "review-mine"})
     (let [entry (ws/latest-entry :brian ws-id :review-settled)]
       (is (= {:pid 412 :parent-pid 400 :parent-command "claude"
               :core {:run "ws-1" :turn "t-2"} :session {:project "nido" :session "s"}}
              (get-in entry [:stopped :host])))))))

(deftest a-stopped-run-names-no-host-on-the-ledger
  (in-tmp-ws
   (fn [ws-id]
     (write-run! (assoc (report-in "review-stopped" tree killed-mid-fix)
                        :host {:pid 412} :interrupted-at "2026-09-01T10:00:00Z")
                 (* 5 60 1000))
     (reconcile/settle! {:cwd tree :run-id "review-mine"})
     (is (nil? (get-in (ws/latest-entry :brian ws-id :review-settled) [:stopped :host]))))))

(deftest a-person-stopping-a-fix-is-not-labelled-an-accident
  (in-tmp-ws
   (fn [ws-id]
     (write-run! (assoc (report-in "review-stopped" tree killed-mid-fix)
                        :interrupted-at "2026-09-01T10:00:00Z")
                 (* 5 60 1000))
     (reconcile/settle! {:cwd tree :run-id "review-mine"})
     (is (= "interrupted" (:status (read-back "review-stopped"))))
     (let [entry (ws/latest-entry :brian ws-id :review-settled)]
       (is (= :interrupted (:status entry)))
       (is (= "2026-09-01T10:00:00Z" (get-in entry [:stopped :at])))))))

(deftest a-fix-phase-with-no-account-publishes-its-count-as-unknown
  (in-tmp-ws
   (fn [ws-id]
     (write-run! (report-in "review-old" tree fixing) (* 5 60 1000))
     (reconcile/settle! {:cwd tree :run-id "review-mine"})
     (let [entry (ws/latest-entry :brian ws-id :review-settled)]
       (is (contains? entry :fix-attempts))
       (is (nil? (:fix-attempts entry))
           "a report from before the stage said what it dispatched holds no count;
            zero would be one nobody made")))))

(deftest a-settled-run-never-replaces-a-newer-record
  (in-tmp-ws
   (fn [ws-id]
     (ws/append-entry! :brian ws-id {:kind :review}
                       (pr-str {:format :review-report :status :converged :base "main"
                                :base-rev nil :rounds 1 :fix-attempts 0 :defects-settled 0
                                :findings-remaining 0 :report-path nil}))
     (write-run! (assoc (report-in "review-dead" tree killed-mid-fix)
                        :started-at "2020-01-01T00:00:00Z")
                 (* 5 60 1000))
     (reconcile/settle! {:cwd tree :run-id "review-mine"})
     (is (nil? (ws/latest-entry :brian ws-id :review-settled))
         "prior-open reads the newest record, so appending a run that died before
          its successor finished would hand the next run the dead one's rows")
     (is (= "superseded" (get-in (read-back "review-dead") [:review-entry :ledger]))))))

(deftest a-run-that-recorded-its-own-ending-is-closed-with-it
  ;; review-a316b283 wrote :review :escalated over 4 rounds, then died before its stream ended; the
  ;; settle read its own record as a newer one and published it superseded, orphaned in 2 rounds.
  (in-tmp-ws
   (fn [ws-id]
     (write-run! (assoc (report-in "review-dead" tree killed-mid-fix)
                        :started-at "2020-01-01T00:00:00Z")
                 (* 5 60 1000))
     (ws/append-entry! :brian ws-id {:kind :review}
                       (pr-str {:format :review-report :status :escalated :base "main"
                                :base-rev nil :rounds 4 :fix-attempts 3 :defects-settled 7
                                :findings-remaining 0 :report-path nil :run-id "review-dead"}))
     (reconcile/settle! {:cwd tree :run-id "review-mine"})
     (let [r (read-back "review-dead")]
       (is (= "escalated" (:status r)))
       (is (= 4 (get-in r [:summary :rounds])) "the rounds the run counted, not the ones its stream kept")
       (is (= "appended" (get-in r [:review-entry :ledger])))
       (is (not= "running" (get-in r [:rounds 0 :status])) "no phase is left drawn as running"))
     (is (nil? (ws/latest-entry :brian ws-id :review-settled))
         "its own record already stands; a reconstruction beside it would replace it"))))

(deftest a-runs-own-record-is-not-a-newer-one
  (with-redefs [stages/last-review (fn [_ _] {:at "2026-12-01T23:53:46Z" :run-id "review-a"})]
    (is (false? (#'reconcile/newer-review? :brian "ws-1" "2026-12-01T20:00:00Z" "review-a")))
    (is (true? (#'reconcile/newer-review? :brian "ws-1" "2026-12-01T20:00:00Z" "review-b")))))

(deftest what-the-last-run-left-is-carried-unaged-through-a-run-that-stopped
  (in-tmp-ws
   (fn [ws-id]
     (ws/append-entry! :brian ws-id {:kind :review}
                       (pr-str {:format :review-report :status :unresolved :base "main"
                                :base-rev nil :rounds 1 :fix-attempts 1 :defects-settled 0
                                :findings-remaining 1 :report-path nil
                                :open [{:id "old-1" :title "Still owed" :disposition :fix
                                        :layer "a1"}]}))
     (write-run! (assoc (report-in "review-dead" tree reviewing)
                        :started-at (str (Instant/now)))
                 0)
     (reconcile/settle! {:cwd tree :run-id "review-mine"})
     (let [row (first (:open (ws/latest-entry :brian ws-id :review-settled)))]
       (is (= "old-1" (:id row)))
       (is (nil? (:inherited row))
           "a run that died reading never put it in front of a warden; marking it
            inherited would spend its one hop of attention on nobody")))))

(deftest the-coordinator-settles-a-run-nobody-holds-the-claim-of
  (in-tmp-ws
   (fn [ws-id]
     (write-run! (report-in "review-dead" tree killed-mid-fix) (* 13 60 60 1000))
     (let [[res :as out] (reconcile/settle-abandoned! {})]
       (is (= 1 (count out)))
       (is (= tree (:cwd res)))
       (is (= "orphaned" (:status (read-back "review-dead")))
           "no claimant needed: a branch nobody reviews again still gets its
            orphan's rulings onto the ledger")
       (is (some? (ws/latest-entry :brian ws-id :review-settled)))))))

(deftest the-coordinator-settles-a-run-whose-session-is-gone-on-the-workstream-it-recorded
  ;; A dead diff loop's session removed, or its workstream closed, resolves to no open workstream
  ;; from its tree; it is settled on the workstream its stream recorded, or it stays unended for
  ;; good — its joiners never answered, its reading tree never reaped.
  (in-tmp-ws
   (fn [ws-id]
     (write-run! (report-in "review-dead" tree killed-mid-fix) (* 13 60 60 1000))
     (with-redefs [lifecycle/session-from-cwd (constantly nil)
                   ws/of-session              (constantly nil)]
       (let [[res :as out] (reconcile/settle-abandoned! {})]
         (is (= 1 (count out)))
         (is (= tree (:cwd res)))))
     (is (= "orphaned" (:status (read-back "review-dead"))))
     (is (ended? "review-dead") "its stream is ended")
     (is (some? (ws/latest-entry :brian ws-id :review-settled))
         "and its rulings reach the workstream it recorded"))))

(deftest the-coordinator-leaves-a-held-claim-to-its-holder
  (in-tmp-ws
   (fn [ws-id]
     (write-run! (report-in "review-live" tree killed-mid-fix) (* 5 60 1000))
     (activity/with-claim :brian ws-id {:kind :diff-review :run-id "review-live"}
       (fn []
         (is (empty? (reconcile/settle-abandoned! {})))
         (is (= "running" (:status (read-back "review-live")))
             "a held claim is a live process; its report is its own to finish"))))))

(deftest the-coordinator-leaves-a-fresh-stop-mid-repair-for-its-claimant
  ;; The claimant's refusal is where the person who stopped it learns which
  ;; repairs landed unread and how to undo the fixer that was cut off.
  (in-tmp-ws
   (fn [_]
     (write-run! (report-in "review-fresh" tree killed-mid-fix) (* 5 60 1000))
     (is (empty? (reconcile/settle-abandoned! {})))
     (is (= "running" (:status (read-back "review-fresh")))))))

(deftest a-fixer-that-only-ran-shell-commands-may-have-written
  ;; A fixer that rewrote storage.clj through a python3 heredoc made nine Bash
  ;; calls and no Edit, and was reported as having only read — which withholds
  ;; the `jj op restore` that puts the stack back.
  (let [dir (str (fs/create-temp-dir))
        log (str (fs/path dir "fix.log"))
        wrote? (fn [text]
                 (spit log text)
                 (with-redefs [stages/fixer-log (fn [& _] log)]
                   (#'reconcile/fixer-wrote? "r" {:layer "a"} 1)))
        call (fn [& tools] (clojure.string/join "\n" (for [[name input] tools]
                                             (json/generate-string
                                              {:type "assistant"
                                               :message {:content [{:type "tool_use" :id (str (random-uuid))
                                                                    :name name :input input}]}}))))]
    (is (= :unknown (wrote? (call ["Bash" {:command "python3 - <<PY"}]))))
    (is (true? (wrote? (call ["Bash" {:command "ls"}] ["Edit" {:file_path "/w/a.clj" :old_string "a" :new_string "b"}]))))
    (is (false? (wrote? (call ["Read" {:file_path "/w/a.clj"}]))))))

(deftest a-settled-run-from-before-the-design-stamp-cites-the-design-it-started-under
  ;; parse-cache: an orphan from 2026-09-24 was refused as :no-design though it judged against
  ;; design 12; its machinery predated the per-round :design-seq it was held to.
  (let [appended (atom [])
        settle   (fn [started-at]
                   (with-redefs [stages/last-review (fn [_ _] nil)
                                 ws/read-ws (fn [_ _] {:id "ws-1" :entries [{:kind :design :seq 12}]})
                                 ws/entries-of (fn [_ _ kind]
                                                 (when (= :design kind)
                                                   [{:seq 12 :at "2026-09-24T13:21:00Z"}
                                                    {:seq 15 :at "2026-09-25T09:00:00Z"}]))
                                 ws/append-entry! (fn [_ _ _ content] (swap! appended conj content) "/p")]
                     (#'reconcile/append-settled! {:format :review-report :status :orphaned}
                                                  {:reviewed-project "brian" :reviewed-ws-id "ws-1"}
                                                  started-at)))]
    (is (= :appended (:ledger (settle "2026-09-24T14:13:00Z"))))
    (is (re-find #":design \{:seq 12\}" (first @appended))
        "the newest design written before the run started is the one its first round read")
    (is (= :no-design (:ledger (settle "2026-10-02T10:00:00Z")))
        "a run after the stamp that names none captured none")))

(deftest a-settled-run-from-before-a-re-cut-is-no-record-of-the-new-generation
  ;; The new generation's reviews are all `newer-review?` reads, so a run that started under the
  ;; generation before would otherwise settle into the new one.
  (let [appended (atom [])
        rows     [{:kind :design :seq 2 :at "2026-10-01T09:00:00Z"}
                  {:kind :recut :seq 3 :at "2026-10-02T09:00:00Z"}
                  {:kind :generation :seq 4 :at "2026-10-02T10:00:00Z"}]
        settle   (fn [started-at]
                   (with-redefs [stages/last-review (fn [_ _] nil)
                                 ws/read-ws (fn [_ _] {:id "ws-1" :entries rows})
                                 ws/append-entry! (fn [_ _ _ content] (swap! appended conj content) "/p")]
                     (#'reconcile/append-settled! {:format :review-report :status :orphaned :design {:seq 2}}
                                                  {:reviewed-project "brian" :reviewed-ws-id "ws-1"}
                                                  started-at)))]
    (is (= :superseded (:ledger (settle "2026-10-02T09:30:00Z"))))
    (is (empty? @appended))
    (is (= :appended (:ledger (settle "2026-10-02T11:00:00Z")))
        "a run started in the current generation settles as before")))

(deftest a-dead-loop-is-ended-only-once-no-claim-names-it
  (in-tmp-home
   (fn []
     (let [k (records/open-loop! :brian "design-loop-dead" {:ws "brian/ws-1" :kind :design-round})]
       (records/append-loop! k [{:kind :report-opened :report {:run-id "design-loop-dead" :status "running"}}])
       (activity/with-claim :brian "ws-1" {:kind :design-round :run-id "design-loop-dead"}
         (fn []
           (is (empty? (reconcile/end-dead-loops!))
               "an unexpired claim naming the run is a live loop, however quiet")
           (is (not (ended? "design-loop-dead")))))
       (is (= ["design-loop-dead"] (reconcile/end-dead-loops!))
           "once the claim is let go nothing will end the stream but this")
       (is (= :abandoned (:status (records/loop-of k))))
       (is (= "running" (:status (records/sealed-report :brian "design-loop-dead")))
           "sealed with the report as the stream left it")
       (is (empty? (reconcile/end-dead-loops!)) "an ended stream is never ended again")))))

(deftest a-dead-loop-that-cannot-be-ended-is-printed-and-the-rest-are-ended
  ;; Watched: 36 design-round streams stayed unended for a day while every hourly sweep's seal was
  ;; refused, and the sweep's per-loop catch said nothing anywhere.
  (in-tmp-home
   (fn []
     (doseq [id ["design-loop-refused" "design-loop-fine"]]
       (records/append-loop! (records/open-loop! :brian id {:ws "brian/ws-1" :kind :design-round})
                             [{:kind :report-opened :report {:run-id id :status "running"}}]))
     (let [end! @#'reconcile/end-dead!
           out  (with-out-str
                  (with-redefs [reconcile/end-dead! (fn [k r]
                                                      (if (clojure.string/includes? k "refused")
                                                        (throw (ex-info "the core refused the seal" {:error :malformed}))
                                                        (end! k r)))]
                    (is (= ["design-loop-fine"] (reconcile/end-dead-loops!))
                        "one loop the sweep could not end does not keep it from the others")))]
       (is (re-find #"could not end dead loop loop:brian/design-loop-refused .*the core refused the seal.*:malformed" out)
           "the loop it could not end is named in the intake log with its exception")
       (is (not (ended? "design-loop-refused")) "and stays unended for the next sweep")
       (is (ended? "design-loop-fine"))))))

(deftest a-loop-that-opens-between-the-reads-is-seen-under-its-claim
  ;; The loop takes its claim and opens its stream while the sweep is reading: the streams are
  ;; read first, so its claim — taken before its stream opened — is in the claims read after.
  (let [listed (atom false)]
    (with-redefs [records/all-loops      (fn [] (reset! listed true)
                                           {"loop:brian/design-loop-new"
                                            {:loop {:run-id "design-loop-new"} :closed? false}})
                  activity/live-run-ids  (fn [] (if @listed #{"design-loop-new"} #{}))]
      (is (empty? (#'reconcile/dead-loops nil))
          "a loop running under its claim is never read as dead"))))
