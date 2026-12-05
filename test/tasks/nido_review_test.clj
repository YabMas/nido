(ns tasks.nido-review-test
  (:require
   [babashka.fs :as fs]
   [cheshire.core :as json]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing use-fixtures]]
   [malli.core :as m]
   [nido.platform.config :as config]
   [nido.platform.core :as core]
   [nido.coordinator.agent :as agent]
   [nido.coordinator.report :as report]
   [nido.coordinator.record.session :as csession]
   [nido.coordinator.record.records :as records]
   [nido.review.analysis :as analysis]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]
   [nido.test.claims :as claims]
   [nido.coordinator.lane.pipeline :as pipeline]
   [nido.review.frontend :as frontend]
   [nido.review.layers :as layers]
   [nido.review.loop :as rloop]
   [nido.review.pass :as pass]
   [nido.review.record :as record]
   [nido.review.report :as rreport]
   [nido.review.retreat :as retreat]
   [nido.review.stages :as stages]
   [nido.review.verdict :as verdict]
   [nido.session.lifecycle :as lifecycle]
   [nido.platform.jj :as jj]
   [nido.review.tree :as tree]
   [tasks.nido-review :as t]))

(defn- with-tmp-nido-root
  "Every `loop-cmd` test drives the REAL command, so every side effect it has
   lands on the real filesystem unless the root is moved. That is not a
   hypothetical: `loop-cmd*` ends by enqueuing the run for analysis, and without
   this the suite wrote live envelopes into ~/.nido/coordinator/queue/ that the
   running daemon drained and spawned agent sessions for — one per test, every
   time anyone ran `bb nido:test`.

   Redirecting the root is the fix rather than stubbing the one function that
   bit, because the hazard is structural: a command test that writes wherever
   the command writes will bite again the next time `loop-cmd*` grows a side
   effect."
  [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))]
        (cstate/ensure-dirs!)
        ;; A loop takes its workstream's claim in the core, so the ones these tests resolve to
        ;; are workstreams the core holds.
        (doseq [[p w] [[:nido "ws-1"] [:brian "ws-1"] [:p "ws-1"]]] (claims/held-by-core! p w))
        (f))
      (finally (fs/delete-tree tmp)))))

(def ^:private gate
  "The real `no-yardstick`, captured at load — before `with-a-design-record`
   stubs the var for every other test in this namespace. The gate's own tests
   are the ones that have to reach the implementation."
  t/no-yardstick)

(defn- with-a-design-record
  "Clear `no-yardstick` for every test that is not about it.

   The diff loop refuses a cwd with no design record to judge against, and every
   test below drives the REAL command from a path that belongs to no workstream
   — so without this each one asserts against the refusal instead of against
   what it was written to check. Redefining the gate itself rather than the two
   ledger reads underneath it keeps the stub off `project+ws-from-cwd`, which
   several of these tests are genuinely about."
  [f]
  (with-redefs [t/no-yardstick (constantly nil)] (f)))

(defn- with-a-readable-tree
  "Read each record round's worktree as it stands. These tests drive the real record loop from paths
   that are no jj repository, where `nido.review.tree/reading` refuses — rightly: which tree a round
   reads is `nido.review.tree-test`'s business, not these."
  [f]
  (with-redefs [tree/reading (fn [_ _ cwd _] {:dir cwd})] (f)))

(defn- with-a-claimed-workstream
  "Give every loop these tests drive a workstream to claim. A loop resolving none runs no round,
   and nearly every test here drives the real command from a path that belongs to no session; a
   test about that resolution redefines `claimed-workstream` itself."
  [f]
  (with-redefs [t/claimed-workstream (constantly [:nido "ws-1"])] (f)))

(use-fixtures :each with-tmp-nido-root with-a-design-record with-a-readable-tree with-a-claimed-workstream)

(defn- queued-envelopes
  "Envelopes sitting in the (temp) queue dir."
  []
  (->> (fs/list-dir (cstate/queue-dir))
       (filter #(str/ends-with? (str %) ".edn"))
       (mapv #(clojure.edn/read-string (slurp (str %))))))

(deftest loop-cmd-passes-config-and-defaults
  (let [seen (atom nil)]
    (with-redefs [rloop/run-loop (fn [cfg] (reset! seen cfg) {:status :converged :history []})]
      (t/loop-cmd ":base" "develop" ":max-iters" "3" ":cwd" "/w")
      (is (= "develop" (:base @seen)))
      (is (= 3 (:max-iters @seen)))
      (is (= "/w" (:cwd @seen)))
      (is (string? (:run-id @seen)))
      (is (fn? (:emit @seen)) "engine is given an emit fn")
      (is (fn? (:clock @seen)) "engine is given a clock")
      (is (= stages/diff-pipeline (:pipeline @seen))
          "the diff loop passes its own program; the engine names none")
      (is (= stages/default-finding-key (:finding-key @seen))
          "and how its findings are told apart, which the engine has no default for")
      (is (= #{:stack-unmovable} (:terminal-reasons @seen))
          "and the refusal of its stack, which unnamed would crash the run rather than end it")
      ;; The engine never looks inside a finding, so this half of the give-up
      ;; counter only works if the diff loop hands it over. Dropped from the
      ;; config, a parked round silently counts as a failed repair again.
      (is (false? ((:attempted? @seen) {:disposition :park}))
          "the diff loop tells the engine a parked round attempted nothing")
      (is (true? ((:attempted? @seen) {:disposition :fix})))
      (is (false? ((:attempted? @seen) {:disposition :fix :fixer-ran? false}))
          "and that a round whose fixer never started attempted nothing either —
           the reading two runs ended `unfixable` without"))))

(defn- run-loop-writing-a-report
  "A stubbed engine ending on `status`. The enqueue gate refuses a run whose report nothing can
   read, and the claimed loop's stream is what it reads."
  [status]
  (fn [_cfg] {:status status :history []}))

(deftest loop-cmd-queues-exactly-one-analysis-for-the-finished-run
  ;; Fires once per RUN, never per round, and only after the loop returns.
  (with-redefs [rloop/run-loop (run-loop-writing-a-report :converged)]
    (t/loop-cmd ":cwd" "/w")
    (let [envs (queued-envelopes)]
      (is (= 1 (count envs)))
      (is (= {:project :nido :trigger :review-analysis} (:target (first envs)))
          "aimed nido-side, never at the reviewed project")
      (is (= "converged" (get-in (first envs) [:payload :status]))))))

(deftest a-run-is-handed-to-analysis-only-once-its-stream-holds-all-of-it
  ;; The analysis reads the run back off its stream; handed off while records were
  ;; still queued, it folds a run missing its rounds or the report it was sealed with.
  (let [sealed (atom ::not-handed)
        orig   analysis/enqueue!]
    (with-redefs [rloop/run-loop    (fn [{:keys [emit run-id]}]
                                      (emit {:event :run-started :run-id run-id :cwd "/w" :base "main"
                                             :at "2026-01-01T00:00:00Z"})
                                      (emit {:event :run-finalized :status :converged :ctx {}
                                             :at "2026-01-01T00:00:05Z"})
                                      {:status :converged :history []})
                  analysis/enqueue! (fn [run]
                                      (reset! sealed (records/sealed-report :nido (str (:run-id run))))
                                      (orig run))]
      (t/loop-cmd ":cwd" "/w")
      (is (= "converged" (:status @sealed))
          "the sealed report was on the stream when the analysis was queued"))))

(defn- analysis-payload-for
  "Queue one analysis for a hand-built run and give back the payload it carried.
   `queue-analysis!` is where the loop's remainder and the judge's are summed, so
   it is the only place the whole count can be read."
  [final report]
  (let [run-id (str "review-" (random-uuid))]
    (records/open-loop! :nido run-id {:ws "nido/ws-x" :kind :diff-review})
    (t/queue-analysis! "/w" final report {:run-id run-id :dry-run? false} "ws-x")
    (:payload (first (queued-envelopes)))))

(deftest a-defect-the-judge-found-is-open-not-kept
  ;; One run's headline read `2 kept` over two :unraised rows when both of its
  ;; warden rulings were `fix`; another, over a carried verdict, published the
  ;; same two rows as kept for the second run in a row. Nobody had decided to
  ;; live with either.
  (let [final  {:status :clean :history [] :findings []}
        report {:summary {:rounds 3 :fix-attempts 0}
                :target {:base "main"}
                :design-verdict {:outcome "answered"
                                 :verdict {:verdict :sound :round 3
                                           :unraised [{:where "nido_attach.clj:139"
                                                       :what "an unreachable :claimed branch"}]
                                           :needs "re-baseline the attach record"}}}
        p      (analysis-payload-for final report)]
    (is (= 0 (:findings-kept p))
        "kept is a ruling to ship a defect, and no round ruled on this one")
    (is (= 1 (:verdict-unraised p))
        "it is open work the next run's reviewers are handed, and the headline
         has to say so — the advice beside it is not a second one")
    (is (= 0 (:findings-remaining p))
        "and it is not the loop's own remainder, which its ledger entry states")))

(deftest a-carried-verdicts-rows-are-not-kept-again
  ;; One target read: a run that read none and carried its verdict has nothing
  ;; of its own and is never queued — see the next test.
  (let [report {:summary {:rounds 1 :fix-attempts 0}
                :target {:base "main"}
                :rounds [{:phases [{:phase "review" :layers [{:label "a" :status "reviewed"}]}]}]
                :design-verdict {:outcome "answered"
                                 :verdict {:verdict :sound :round 1 :carried-from 93
                                           :unraised [{:where "a.clj:128" :what "no case default"}
                                                      {:where "V2026.sql:1" :what "stale comment"}]}}}
        p      (analysis-payload-for {:status :clean :history [] :findings []} report)]
    (is (= 0 (:findings-kept p))
        "an earlier run's judge found these; re-offering them decides nothing")
    (is (= 2 (:verdict-unraised p)))
    (is (= 93 (:design-carried-from p)))))

(deftest a-clean-run-that-read-nothing-and-carried-its-verdict-is-not-queued
  (let [report {:summary {:rounds 1 :fix-attempts 0}
                :target {:base "main"}
                :rounds [{:phases [{:phase "review" :layers [{:label "a" :status "skipped"}]}]}]
                :design-verdict {:outcome "answered"
                                 :verdict {:verdict :sound :round 1 :carried-from 93}}}]
    (is (nil? (analysis-payload-for {:status :clean :history [] :findings []} report))
        "every target skipped and the verdict an earlier run's: its analysis would
         re-read what the earlier run's analysis already read")))

(deftest the-analysis-is-told-whether-the-run-reached-a-ledger
  ;; Read off the report for the verdict's reason: it is the copy that survives
  ;; a ledger which would not take the entry. Without it the analysis grades the
  ;; next run's inherited open list as this loop's judgement.
  (let [p (analysis-payload-for {:status :converged :history [] :findings []}
                                {:summary {:rounds 1 :fix-attempts 0}
                                 :target {:base "main"}
                                 :review-entry {:ledger "refused" :ws-id "ws-1"
                                                :because "the enum does not admit :unfixable"}})]
    (is (= "refused" (get-in p [:review-entry :ledger])))
    (is (str/includes? (:title p) "not recorded"))))

(deftest the-kept-count-is-the-rounds-rulings-alone
  (let [final  {:status :converged
                :history [{:iter 1 :findings [{:handle "h1" :title "the shipped defect"
                                               :disposition :declined
                                               :because "the shape is wrong, not this line"}]}]
                :findings []}
        report {:summary {:rounds 2 :fix-attempts 1}
                :target {:base "main"}
                :design-verdict {:outcome "answered"
                                 :verdict {:verdict :strained :round 2
                                           :unraised [{:where "cut.clj:3"
                                                       :what "the third call site is where the cut is failing"}]}}}
        p      (analysis-payload-for final report)]
    (is (= 1 (:findings-kept p))
        "a decline is a decision to ship a defect and stays counted as one")
    (is (= 1 (:verdict-unraised p))
        "the judge's row sits beside it on the open side, not added into it")))

(deftest advice-is-not-counted-as-kept
  ;; `Nothing is needed to ship`, a list of landing chores, a record edit: each
  ;; was published as `1 kept` on a run that kept nothing.
  (let [report {:summary {:rounds 2 :fix-attempts 0}
                :target {:base "main"}
                :design-verdict {:outcome "answered"
                                 :verdict {:verdict :sound :round 2
                                           :needs "Nothing is needed to ship. Re-baseline first-event."}}}]
    (let [p (analysis-payload-for {:status :clean :history [] :findings []} report)]
      (is (= 0 (:findings-kept p)))
      (is (not (contains? p :verdict-unraised))
          "nor is it open: advice names no defect"))))

(deftest a-standing-item-the-verdict-answered-is-not-published-open
  ;; The warden asked a person to confirm the live tests pass; the verdict ran
  ;; them. Published beside that answer, the question told a person to do what
  ;; had already been done.
  (let [final  {:status :clean :history [] :findings []
                :warden {:standing ["confirm the live tests do not stall"
                                    "is the Monday bucket UTC or Berlin?"]}}
        report {:summary {:rounds 3 :fix-attempts 0}
                :target {:base "main"}
                :design-verdict {:outcome "answered"
                                 :verdict {:verdict :sound :round 3
                                           :standing-answered
                                           [{:item "confirm the live tests do not stall"
                                             :answer "179 tests, 0 failures, no stall"}]}}}]
    (is (= ["is the Monday bucket UTC or Berlin?"]
           (:standing (analysis-payload-for final report)))
        "only what the verdict left unanswered is still standing")))

(deftest a-decision-the-gate-is-holding-is-not-counted-as-kept
  ;; It reaches a human through the blocker instead. Counted here it would read
  ;; as settled on the one verdict where nothing is settled.
  (let [final  {:status :clean :history [] :findings []}
        report {:summary {:rounds 1 :fix-attempts 0}
                :target {:base "main"}
                :design-verdict {:outcome "answered"
                                 :verdict {:verdict :invalidated :round 1
                                           :needs "supersede the record or undo the boundary move"}}}]
    (is (= 0 (:findings-kept (analysis-payload-for final report))))))

(deftest loop-cmd-queues-no-analysis-for-a-dry-run
  (with-redefs [rloop/run-loop (run-loop-writing-a-report :converged)]
    (t/loop-cmd ":cwd" "/w" ":dry-run?" "true")
    (is (empty? (queued-envelopes)))))

(deftest loop-cmd-queues-no-analysis-when-the-run-left-no-report
  ;; The shape that spawned phantom sessions: a run whose report nothing can read
  ;; — here, a core that holds no stream of it — so there is nothing to analyse.
  (with-redefs [rloop/run-loop (fn [_] {:status :converged :history []})
                records/loop-of-run (constantly nil)]
    (t/loop-cmd ":cwd" "/w")
    (is (empty? (queued-envelopes))
        "no report on disk means no session is provisioned to go and read one")))

(deftest loop-cmd-defaults-base-to-main
  (let [seen (atom nil)]
    (with-redefs [rloop/run-loop (fn [cfg] (reset! seen cfg) {:status :clean :history []})]
      (t/loop-cmd ":cwd" "/w")
      (is (= "main" (:base @seen)))
      (is (nil? (:max-iters @seen)) "uncapped by default — runs as long as it takes"))))

(deftest loop-cmd-resolves-worktree-when-cwd-absent
  (let [seen (atom nil)]
    (with-redefs [lifecycle/worktree-from-cwd (fn [_] "/resolved/wt")
                  rloop/run-loop (fn [cfg] (reset! seen cfg) {:status :clean :history []})]
      (t/loop-cmd)
      (is (= "/resolved/wt" (:cwd @seen))))))

(deftest loop-cmd-resolves-an-explicit-cwd-too
  (testing "an explicitly named cwd goes through the same home-aware resolution.
            A session home is a place an agent legitimately stands, and skipping
            the resolution for it meant the run found no workstream, took the
            claimless path, and two invocations given the same home both
            reviewed the same worktree without seeing each other."
    (let [seen (atom nil)]
      (with-redefs [lifecycle/worktree-from-cwd (fn [given]
                                                  (when (= "/session/home" given) "/resolved/wt"))
                    rloop/run-loop (fn [cfg] (reset! seen cfg) {:status :clean :history []})]
        (t/loop-cmd ":cwd" "/session/home")
        (is (= "/resolved/wt" (:cwd @seen))
            "the home resolves to the worktree it belongs to")))))

(deftest loop-cmd-keeps-an-explicit-cwd-that-resolves-to-nothing
  (testing "a directory belonging to no session is still reviewed where it was
            named — resolution refines the cwd, it does not overrule it"
    (let [seen (atom nil)]
      (with-redefs [lifecycle/worktree-from-cwd (fn [_] nil)
                    rloop/run-loop (fn [cfg] (reset! seen cfg) {:status :clean :history []})]
        (t/loop-cmd ":cwd" "/explicit")
        (is (= "/explicit" (:cwd @seen)))))))

(deftest loop-cmd-exit-maps-status
  (with-redefs [rloop/run-loop (fn [_] {:status :clean :history []})]
    (is (zero? (t/exit-code :clean))))
  (is (zero? (t/exit-code :converged)))
  (is (zero? (t/exit-code :escalated)))
  (is (= 1 (t/exit-code :review-failed)))
  ;; A run with no reviewer produced no review, which is the same failure to a
  ;; caller gating on the exit code — /drive-home must not treat it as a branch
  ;; that was looked at and passed.
  (is (= 1 (t/exit-code :reviewer-unavailable)))
  ;; jj refusing a step AFTER the review is not that failure: the branch was
  ;; looked at, and the entry holds what was found, as it does for any other
  ;; run that stopped short of converging.
  (is (zero? (t/exit-code :stack-unmovable))))

(deftest the-ledger-entry-carries-why-no-reviewer-ran
  ;; The only durable copy. report.json lives in a run dir that is routinely
  ;; gone by the time anybody reads the workstream, and the reviewer's own log
  ;; goes with it — so a quota exhaustion recorded as a bare status leaves the
  ;; remedy and the reset hour nowhere at all.
  (let [u  {:signal :usage-limit
            :message "You've hit your usage limit. … try again at Sep 7th, 2026 9:42 AM."
            :retry-at "Sep 7th, 2026 9:42 AM"}
        ev (t/review-event {:status :reviewer-unavailable :unavailable u}
                           {:target {:base "main" :base-rev nil}})]
    (is (= :reviewer-unavailable (:status ev)))
    (is (= u (:unavailable ev)))
    (is (nil? (m/explain report/ReviewReport ev))
        "the enum is closed and a refused append is swallowed to stderr, so an
         entry this schema will not take is an entry that silently never exists")))

(deftest the-ledger-entry-carries-the-usage-limit-and-when-it-resets
  ;; Two runs ended on a weekly limit and recorded `warden-indeterminate` — a
  ;; status whose remedy is to re-run, which is the one thing that fails until
  ;; the reset nothing on the entry named.
  (let [limit {:agent "warden" :type "seven_day" :resets-at "2026-10-11T06:00:00Z"
               :message "You've hit your weekly limit · resets Oct 11 at 8am"}
        ev (t/review-event {:status :usage-limited :usage-limit limit}
                           {:target {:base "main" :base-rev nil}})]
    (is (= limit (:usage-limit ev)))
    (is (= ev (report/validate-event :review ev))
        "a closed enum and a closed map: an entry they refuse silently never exists")))

(deftest the-ledger-entry-keeps-an-inherited-rows-date
  ;; The date has to survive the entry: the next run reads it back off :open, and a
  ;; park carried for several runs is dated by the first.
  (let [row {:id "a" :title "t" :disposition :park :layer "core" :inherited true
             :raised {:seq 71 :patch-hash "h1"} :moved true}
        ev  (t/review-event {:status :unresolved
                             :carry {:inherited-open [(assoc row :answered nil :question :unruled)]}}
                            {:target {:base "main" :base-rev nil}})]
    (is (= [row] (:open ev)))
    (is (= ev (report/validate-event :review ev)))))

(deftest the-ledger-entry-names-the-operation-that-staled-the-copy
  (let [drift {:now nil :stale? true :since-op "77aa00"
               :moved-by [{:op "198003fe241d" :at "2026-10-05T19:04:00+00:00"
                           :description "rebase commit abc" :args "jj rebase -b explore/x -d main"}]
               :recover "Run `jj workspace update-stale` before anything else."}
        ev (t/review-event {:status :workspace-drifted :drift drift}
                           {:target {:base "main" :base-rev nil}})]
    (is (= drift (:drift ev)))
    (is (= ev (report/validate-event :review ev)))))

(deftest the-ledger-entry-says-which-readings-a-stand-in-made
  (let [by-claude {:reviewer :claude :instead-of :codex :because "usage limit"}
        ev (t/review-event {:status :clean :history [] :findings []}
                           {:target {:base "main" :base-rev nil}
                            :rounds [{:phases [{:phase "review"
                                                :layers [{:label "a" :status "reviewed" :judged-by by-claude}
                                                         {:label "b" :status "reviewed" :judged-by by-claude}]}]}]})]
    (is (= [{:reviewer :claude :instead-of :codex :readings 2}] (:stood-in ev))
        ":unavailable fires only when no reviewer ran, so a run the stand-in read whole recorded nothing")
    (is (nil? (m/explain report/ReviewReport ev)))))

(deftest review-event-carries-the-open-findings-not-only-a-count
  ;; The handover. A run that ends holding a park is the loop asking a human for
  ;; a decision, and until now it recorded that request as the integer 1 — with
  ;; the request itself reachable only by opening a run dir that may be gone.
  (let [final  {:status :escalated
                :history [{:iter 1 :findings [{:handle "h1" :id "f1"
                                               :title "the doc-ordering seam"
                                               :file "src/a.clj" :line-start 42
                                               :disposition :park
                                               :because "no fixer has standing here"}]}]
                :findings []}
        report {:summary {:rounds 2 :fix-attempts 3}
                :target  {:base "main" :base-rev "deadbee"}}
        ev     (t/review-event final report)
        [o]    (:open ev)]
    (is (= 1 (:findings-remaining ev)))
    (is (= "the doc-ordering seam" (:title o)))
    (is (= "src/a.clj:42" (:where o)) "file and line are one fact to a reader")
    (is (= :park (:disposition o)))
    (is (= "no fixer has standing here" (:because o)))
    ;; It has to survive the ledger, not merely be assembled — the schema is
    ;; closed and a rejected append is swallowed to stderr, so an event that
    ;; fails here fails invisibly in production.
    (is (= ev (report/validate-event :review ev)))))

(deftest the-ledger-entry-carries-what-the-warden-left-standing
  ;; The remainder no count reaches. Nothing raised these, so they are in no
  ;; finding list and in no number — and the warden was told its `reason` was
  ;; the only place they reach a human, which is true and is a run dir. One run
  ;; grew that reason to ten numbered items and filed an entry ending
  ;; `:findings-remaining 0`.
  (let [ev (t/review-event
            {:status :converged :history [] :findings []}
            {:summary {:rounds 2 :fix-attempts 0}
             :target  {:base "main" :base-rev "x"}
             :reason  {:standing [{:what "babel is pinned to an unmerged branch tip"
                                   :why-no-finding "outside this change"}
                                  {:what "no deftest or JS test anywhere on the work"}]}})]
    (is (= 0 (:findings-remaining ev))
        "and it stays 0 — nothing was raised, ruled or dispatched, so counting
         these would claim the loop had an answer it declined to give")
    (is (= ["babel is pinned to an unmerged branch tip"
            "no deftest or JS test anywhere on the work"]
           (mapv :what (:standing ev))))
    (is (= ev (report/validate-event :review ev))
        "the ledger schema is closed; a rejected append is swallowed to stderr")
    (let [md (report/report->markdown (assoc ev :format :review-report))]
      (is (str/includes? md "Left standing"))
      (is (str/includes? md "unmerged branch tip"))
      (is (str/includes? md "outside this change")
          "with the ground, which is what a reader decides on")
      (is (str/includes? md "no deftest or JS test anywhere on the work")
          "and an item stated without a ground still reaches them"))))

(deftest a-run-whose-warden-left-nothing-standing-carries-no-such-list
  ;; Omitted rather than empty, like every other optional key on the entry: a
  ;; heading over nothing reads as the loop asserting it left nothing behind.
  (let [ev (t/review-event {:status :clean :history [] :findings []}
                           {:summary {:rounds 1 :fix-attempts 0}
                            :target {:base "main" :base-rev "x"}})]
    (is (not (contains? ev :standing)))
    (is (not (str/includes? (report/report->markdown (assoc ev :format :review-report))
                            "Left standing")))))

(deftest a-conflicted-run-names-the-changes-in-the-ledger-entry
  ;; The status alone says the stack is broken and leaves finding it as an
  ;; exercise — on a branch whose conflict is mid-stack, where `jj resolve
  ;; --list` reports clean.
  (let [ev (t/review-event {:status :fix-conflicted :history [] :findings []
                            :conflicted ["xuspsuww" "b4927669"]}
                           {:summary {:rounds 2 :fix-attempts 3}
                            :target {:base "main" :base-rev "x"}})]
    (is (= ["xuspsuww" "b4927669"] (:conflicted ev)))
    (is (= ev (report/validate-event :review ev))
        "the ledger's status enum admits it — a closed schema swallows a
         rejected append to stderr, so an unadmitted status fails invisibly")
    (let [md (report/report->markdown (assoc ev :format :review-report))]
      (is (str/includes? md "xuspsuww") "and a reader is told where to go")
      (is (str/includes? md "conflicted")))))

(deftest a-stack-conflicted-run-reaches-the-ledger-with-its-change-ids
  ;; The status is new and the ReviewReport enum is closed, so an unadmitted one
  ;; is refused and the refusal is swallowed to stderr — the entry naming where
  ;; the conflict is would simply never appear.
  (let [ev (t/review-event {:status :stack-conflicted :history [] :findings []
                            :conflicted ["xlortuwzrtlu" "spxkmpurtnms"]}
                           {:summary {:rounds 1 :fix-attempts 0}
                            :target {:base "main" :base-rev "x"}})]
    (is (= ["xlortuwzrtlu" "spxkmpurtnms"] (:conflicted ev)))
    (is (= ev (report/validate-event :review ev)))
    (is (str/includes? (report/report->markdown (assoc ev :format :review-report))
                       "xlortuwzrtlu")
        "and a reader of the workstream is told where to go")))

(deftest a-stratum-undeclared-run-reaches-the-ledger-naming-the-layers
  (let [rows [{:layer "lane-scratch" :strata ["view"]}]
        ev   (t/review-event {:status :stratum-undeclared :history [] :findings []
                              :stratum-undeclared rows}
                             {:summary {:rounds 1 :fix-attempts 0}
                              :target {:base "main" :base-rev "x"}})]
    (is (= rows (:stratum-undeclared ev)))
    (is (= ev (report/validate-event :review ev)) "the closed status enum admits it")
    (is (str/includes? (report/report->markdown (assoc ev :format :review-report)) "lane-scratch")
        "and a reader is told which layer to correct")))

(deftest a-refused-repair-reaches-the-ledger-entry-that-outlives-the-run-dir
  ;; The status that most needs a human carried the least: the branch is
  ;; unchanged, so the counts read exactly like a round no fixer was launched
  ;; for, and the entry named neither the layer nor what it collided with.
  ;; Recovering what the fixer had edited meant opening an agent transcript.
  (let [final {:status :fix-rolled-back
               :history []
               :findings [{:handle "d74147c1" :id "d74147c1"
                           :title "the digest is not in the contracts"
                           :disposition :fix}]
               :carry {:rolled-back
                       {"a1" {:layer "a1" :since 3 :commit "27b8d03a"
                              :conflicted ["uoorwwyp" "nzmrrztu"]
                              :account "added the digest to all five contracts"
                              :findings [{:id "d74147c1"
                                          :title "the digest is not in the contracts"}]}}}}
        ev    (t/review-event final
                              {:summary {:rounds 3 :fix-attempts 0}
                               :target {:base "main" :base-rev "x"}})]
    (is (= [{:layer "a1" :round 3 :commit "27b8d03a"
             :conflicted ["uoorwwyp" "nzmrrztu"] :handed ["d74147c1"]}]
           (:rolled-back ev))
        "the layer, the repair's own commit and what it collided with — the
         account stays on the report, because `jj show` on the commit is the
         edit itself rather than a claim about it")
    (is (= ev (report/validate-event :review ev))
        "the ledger's schema is closed, so an unadmitted key is not a failure —
         it silently erases the whole entry")
    (let [md (report/report->markdown (assoc ev :format :review-report))]
      (is (str/includes? md "Repairs the stack refused"))
      (is (str/includes? md "27b8d03a") "the id that recovers the edit")
      (is (str/includes? md "uoorwwyp") "and where the layer order is wrong"))))

(deftest a-refusal-answered-by-a-later-round-is-not-carried-to-the-ledger
  ;; The carry is pruned as findings settle, so what reaches the entry is the
  ;; refusals still standing over findings still open. A run that refused a
  ;; repair in round 1 and closed the finding in round 2 has nothing to hand a
  ;; reader.
  (let [ev (t/review-event {:status :converged :history [] :findings []
                            :carry {:rolled-back {}}}
                           {:summary {:rounds 2 :fix-attempts 1}
                            :target {:base "main" :base-rev "x"}})]
    (is (not (contains? ev :rolled-back)))))

(deftest a-launch-that-never-started-reaches-the-ledger-and-the-terminal
  ;; The status says the machinery failed; only the layer says where, and the
  ;; err.log that says why lives in a run dir routinely gone before anyone reads
  ;; the workstream.
  (let [final {:status :fix-launch-failed
               :history []
               :findings [{:handle "91241c2a" :id "91241c2a" :title "t"
                           :disposition :fix :owner-layer "speech-contract"}]
               :carry {:fixer-launches
                       {"speech-contract" [{:round 1 :handed ["91241c2a"] :ran? true}
                                           {:round 2 :handed ["91241c2a"] :ran? false :exit-code 1}
                                           {:round 3 :handed ["91241c2a"] :ran? false :exit-code 1}]
                        "continuation-value" [{:round 3 :handed ["a56316bb"] :ran? true}]}}}
        ev    (t/review-event final
                              {:summary {:rounds 3 :fix-attempts 1}
                               :target {:base "main" :base-rev "x"}})]
    (is (= [{:layer "speech-contract" :round 3 :exit-code 1 :handed ["91241c2a"]}]
           (:launch-failed ev))
        "the layer whose last launch never started, and only that one")
    (is (= ev (report/validate-event :review ev))
        "the ledger's schema is closed, so an unadmitted key erases the entry")
    (is (str/includes? (report/report->markdown (assoc ev :format :review-report))
                       "Fixers that never started")
        "and the entry a person reads says so, not only the data")
    (let [out (str/join "\n" (t/outcome-lines final {:rounds []} "/runs/r/report.json"))]
      (is (str/includes? out "never started: speech-contract (round 3, exit 1)"))
      (is (str/includes? out "what is broken is the machinery")
          "the remedy sentence and the layer it is about, on the same screen"))))

(deftest a-rolled-back-run-names-the-collision-on-the-terminal
  ;; The remedy line says the branch is unchanged and a re-run earns the same
  ;; refusal — which leaves the operator holding a verdict and no target. Which
  ;; layer collided with which is what a reorder would have to be aimed at.
  (let [out (str/join "\n"
                      (t/outcome-lines
                       {:status :fix-rolled-back
                        :carry {:rolled-back
                                {"a1" {:layer "a1" :since 1
                                       :conflicted ["lktsqrrn" "llqpmolo"]
                                       :findings [{:id "d74147c1"}]}}}}
                       {:rounds []}
                       "/runs/r/report.json"))]
    (is (str/includes? out "refused: a1"))
    (is (str/includes? out "lktsqrrn"))
    (is (str/includes? out "what is in question is the layer order")
        "the remedy sentence and the ids it is about, on the same screen")))

(defn- ledger-review-statuses
  "The statuses the ledger's :review entry will accept, read off the schema
   rather than restated here — a hand-kept copy is the thing that drifts."
  []
  (set (->> (m/children report/ReviewReport)
            (some (fn [[k _ s]] (when (= :status k) (m/children s)))))))

(deftest the-ledger-admits-every-status-the-loop-can-end-on
  ;; The enum is CLOSED and `append-review-entry!` is best-effort, so a status
  ;; the ledger has not been told about does not fail the run — it erases the
  ;; entry. :unfixable was produced by two namespaces, printed by a third and
  ;; classified by a fourth for as long as it existed, while this enum did not
  ;; admit it: every run that ended on it lost its :review entry, and the loss
  ;; is indistinguishable from a run that never had a workstream.
  ;;
  ;; This is the only place the two lists can be held together. The Report band
  ;; may depend on nothing above it, so the enum cannot read the loop's own
  ;; declaration, and the loop cannot narrow the enum.
  (let [admitted (ledger-review-statuses)]
    (doseq [s (into rloop/engine-statuses stages/stage-statuses)]
      (is (contains? admitted s)
          (str s " ends a review run, so the ledger has to admit it — an append"
               " it refuses is swallowed, and the entry is simply not there")))))

(deftest every-terminal-status-arrives-as-a-sentence-not-a-word
  ;; The remedy map is written here and the vocabulary is declared two bands
  ;; down in two namespaces, neither of which can read it — so nothing but this
  ;; holds them together, and an unremedied status is silent rather than broken.
  (let [statuses (into rloop/engine-statuses stages/stage-statuses)]
    (doseq [s statuses]
      (is (string? (t/diff-remedies s))
          (str s " ends a review run, and the operator standing at the terminal"
               " is told what it asks of them nowhere else")))
    (is (empty? (remove statuses (keys t/diff-remedies)))
        "a line for a status the loop can no longer reach is prose nobody will
         ever read being maintained as if somebody might")))

(deftest a-fix-conflicted-run-names-the-changes-on-the-terminal
  ;; The one status that hands the branch back holding markers, and the ids
  ;; reached report.json and the ledger alone — leaving the operator who ran it
  ;; the one reader not told. `jj resolve --list` answers `No conflicts` on a
  ;; conflict this shape, so there is no second way to find them.
  (let [lines (t/outcome-lines {:status :fix-conflicted
                                :conflicted ["nnpkqnmnkznn" "xlortuwzrtlu"]}
                               {:rounds []}
                               "/runs/r/report.json")
        out   (str/join "\n" lines)]
    (is (str/includes? out "nnpkqnmnkznn"))
    (is (str/includes? out "xlortuwzrtlu"))
    (is (str/includes? out "resolve them and re-run"))
    (is (str/includes? out "the repairs that did land are kept")
        "and whether the round's work survived, which decides whether resolving
         is worth more than abandoning the fixes")))

(deftest a-run-with-no-particulars-says-the-status-and-what-it-asks
  ;; Two lines, and the second is the whole of what most runs ask of a reader.
  (is (= ["review-loop: clean · report bb nido:runs:show r :json true"
          "  → two readings of the same diff each reported nothing"]
         (t/outcome-lines {:status :clean} {:rounds []} "r"))
      "the report is pointed at as the command that reads it from the core, never as a file"))

(deftest an-unavailable-reviewer-says-what-it-wants-before-what-it-asks
  ;; The reviewer's own sentence carries the reset hour, which is the one fact
  ;; that decides whether to wait or to go and buy credits.
  (let [lines (t/outcome-lines {:status :reviewer-unavailable
                                :unavailable {:signal :usage-limit
                                              :message "You've hit your usage limit. … try again at Sep 7th, 2026 9:42 AM."}}
                               {:rounds []}
                               "/runs/r/report.json")]
    (is (str/includes? (second lines) "Sep 7th, 2026 9:42 AM"))
    (is (str/includes? (last lines) "is unjudged"))
    (is (= 3 (count lines))
        "no reviewer answered, so there is no count of targets read to report")))

(deftest an-unavailable-reviewer-says-what-it-read-before-the-wall
  ;; The remedy line says what was not read; without this a run that lost its
  ;; reviewer in round two, holding a P1 from round one, reads as a run that
  ;; judged nothing.
  (let [lines (t/outcome-lines {:status :reviewer-unavailable
                                :unavailable {:signal :usage-limit :message "You've hit your usage limit."}}
                               {:rounds [{:round 1 :phases [{:phase "review"
                                                             :layers [{:label "a" :status "reviewed"}
                                                                      {:label "b" :status "error"}]}]}]}
                               "/runs/r/report.json")]
    (is (some #(str/includes? % "1 target(s) read before the reviewer became unavailable") lines))))

(deftest a-loop-launched-minutes-after-an-unavailable-reviewer-is-refused
  ;; Observed replays came 56s and 70s after the run before them met the quota,
  ;; and each spent a round of refused launches plus an analysis session.
  (let [met   (java.time.Instant/parse "2026-09-18T11:25:44Z")
        u     {:signal :usage-limit :message "You've hit your usage limit. try again at Sep 22nd, 2026 1:14 PM."
                 :retry-at "Sep 22nd, 2026 1:14 PM"}]
    (#'t/remember-unavailable! :codex u met)
    (let [refusal (#'t/recently-unavailable :codex (.plusSeconds met 70))]
      (is (= :reviewer-recently-unavailable (:reason refusal)))
      (is (some #(str/includes? % "try again at Sep 22nd") (:lines refusal))
          "the vendor's sentence is printed whole: it names the remedy")
      (is (= 1 (t/exit-code (:reason refusal)))
          "a launch that never ran produced no review, and a driver reads the exit"))
    (is (nil? (#'t/recently-unavailable :claude (.plusSeconds met 70)))
        "a quota is the reviewer's, so another reviewer launches")
    (is (nil? (#'t/recently-unavailable :codex (.plusSeconds met 301)))
        "a fixed window, never :retry-at — a four-day `try again at` cleared in
         twenty-four minutes, and waiting for it reports a working reviewer absent")))

(deftest an-unfixable-run-reaches-the-ledger-with-what-it-gave-up-on
  ;; The run that most needs a durable record is the one holding a question
  ;; only a human can answer. Every one of them was refused.
  (let [final {:status :unfixable
               :history []
               :unfixable ["09a09d87"]
               :findings [{:handle "09a09d87" :id "09a09d87" :title "the source-row seam"
                           :disposition :park :because "no fixer has standing here"}
                          {:handle "2e7041ab" :id "2e7041ab" :title "nobody reached it"
                           :disposition :fix}]}
        ev    (t/review-event final
                              {:summary {:rounds 6 :fix-attempts 4}
                               :target {:base "main" :base-rev "x"}})]
    (is (= ev (report/validate-event :review ev))
        "the ledger's status enum admits it — a closed schema swallows a
         rejected append to stderr, so an unadmitted status loses the entry")
    (is (= 2 (:findings-remaining ev)))
    (is (= 1 (:remaining-parked ev))
        "one of the two is a question for a human and the other is a repair
         nobody reached; a single count reads them as the same kind of work")
    (is (str/includes? (report/report->markdown (assoc ev :format :review-report))
                       "1 waiting on you")
        "and the split survives into what a reader of the workstream sees")))

(deftest a-converged-run-claims-nobody-is-waiting-on-anything
  ;; The counts are omitted at zero rather than carried as 0, so `waiting on
  ;; you` never appears on a run that is waiting on no one.
  (let [ev (t/review-event {:status :converged :history [] :findings []}
                           {:summary {:rounds 2 :fix-attempts 3}
                            :target {:base "main" :base-rev "x"}})]
    (is (nil? (:remaining-parked ev)))
    (is (not (str/includes? (report/report->markdown (assoc ev :format :review-report))
                            "waiting on you")))))

(deftest the-remaining-count-says-how-much-of-it-is-already-repaired
  ;; `:fix-attempts` counts work dispatched and `:findings-remaining` counts
  ;; what is owed, and a repair landed in the final round is in BOTH — nothing
  ;; re-read the layer, so it stays open. Given only the pair a reader takes them
  ;; for a partition: `1 dispatched · 11 remaining` out of eleven findings, with
  ;; the nine no fixer touched reading exactly like the one that was.
  (let [final {:status  :fix-conflicted
               :history [{:iter 1 :fixed-count 1 :findings []
                          :fixes [{:layer "diary-paging" :commit "d92edf80"
                                   :handed ["dd463b20"]}]}]
               ;; The round's own fix rows: a fix-conflicted ctx carries them
               ;; here as well as into the history entry above.
               :fixes [{:layer "diary-paging" :commit "d92edf80"
                        :handed ["dd463b20"]}]
               :findings [{:handle "dd463b20" :id "dd463b20" :title "the repaired one"
                           :disposition :fix}
                          {:handle "4a9816d2" :id "4a9816d2" :title "nobody reached it"
                           :disposition :fix}]}
        ev    (t/review-event final
                              {:summary {:rounds 1 :fix-attempts 1}
                               :target {:base "main" :base-rev "x"}})]
    (is (= 2 (:findings-remaining ev)))
    (is (= 1 (:remaining-handed ev)) "one of the two already has a repair in the branch")
    (is (= {"the repaired one" true "nobody reached it" nil}
           (into {} (map (juxt :title :handed)) (:open ev)))
        "and per finding, because the two ask opposite things of whoever picks
         them up — one needs checking, the other needs doing")
    (is (= ev (report/validate-event :review ev))
        "the ledger schema is closed; a rejected append is swallowed to stderr")
    (let [md (report/report->markdown (assoc ev :format :review-report))]
      (is (str/includes? md "1 already repaired, unverified")))))

(deftest a-converged-run-carries-no-repaired-count-at-all
  ;; Zero overlap is the normal case, and a `0 already repaired` on every clean
  ;; run is noise that trains a reader to skip the line where it matters.
  (let [ev (t/review-event {:status :converged :history [] :findings []}
                           {:summary {:rounds 2 :fix-attempts 3}
                            :target {:base "main" :base-rev "x"}})]
    (is (not (contains? ev :remaining-handed)))
    (is (not (str/includes? (report/report->markdown (assoc ev :format :review-report))
                            "unverified")))))

(deftest a-decided-finding-leaves-the-remainder-and-lands-in-its-own-list
  ;; One run wrote two counts of what it was holding into adjacent ledger
  ;; entries — `:findings-remaining 2` in one and "holding 1 finding it has no
  ;; move for" in the next — because convergence read `stages/settled?` and the
  ;; remainder removed only :closed. The count is what propagates: to the board,
  ;; to the analysis payload and to the banner of the session that reads it.
  (let [final {:status  :converged
               :history [{:iter 1 :findings [{:handle "h1" :id "h1"
                                              :title "the shipped defect"
                                              :file "src/a.clj" :line-start 12
                                              :disposition :declined
                                              :because "the shape is wrong, not this line"}
                                             {:handle "h2" :id "h2"
                                              :title "needs a human"
                                              :disposition :park}]}]
               :findings []}
        ev    (t/review-event final
                              {:summary {:rounds 2 :fix-attempts 2}
                               :target {:base "main" :base-rev "x"}})]
    (is (= 1 (:findings-remaining ev))
        "the park alone is owed; counting the decline beside it is the run
         contradicting its own convergence check")
    (is (= 1 (:findings-kept ev)))
    (is (= ["the shipped defect"] (mapv :title (:kept ev)))
        "and the decision stays on the record, with the reason the warden gave")
    (is (= "the shape is wrong, not this line" (:because (first (:kept ev)))))
    (is (= ev (report/validate-event :review ev))
        "the ledger schema is closed; a rejected append is swallowed to stderr")
    (let [md (report/report->markdown (assoc ev :format :review-report))]
      (is (str/includes? md "1 remaining"))
      (is (str/includes? md "1 kept"))
      (is (str/includes? md "Decided and kept")
          "under its own heading — read under `Still open` it tells whoever
           picks the entry up that a settled decision is outstanding work"))))

(deftest a-run-that-decided-nothing-carries-no-kept-list
  ;; Omitted rather than empty, like every other optional count on the entry: a
  ;; `0 kept` on every clean run trains a reader to skip the line where it says
  ;; something.
  (let [ev (t/review-event {:status :clean :history [] :findings []}
                           {:summary {:rounds 1 :fix-attempts 0}
                            :target {:base "main" :base-rev "x"}})]
    (is (not (contains? ev :kept)))
    (is (not (contains? ev :findings-kept)))
    (is (not (str/includes? (report/report->markdown (assoc ev :format :review-report))
                            "kept")))))

(deftest an-open-finding-records-the-layer-that-owes-it
  ;; The label is what a later run joins this list back onto its own targets
  ;; by. A patch hash cannot: a `fix` row is asking for the repair that moves it.
  (let [final {:status :escalated
               :history [{:iter 1 :findings [{:id "f1" :title "the extent reader"
                                              :from-layer "stack"
                                              :owner-layer "method-extraction"
                                              :disposition :fix}]}]
               :findings []}
        [o]   (:open (t/review-event final
                                     {:summary {:rounds 1 :fix-attempts 0}
                                      :target {:base "main" :base-rev "x"}}))]
    (is (= "method-extraction" (:layer o))
        "the warden's owner is where the repair goes, whoever reported it")))

(deftest a-quiet-run-still-records-what-the-run-before-it-left-owed
  ;; Otherwise the obligation disappears at the first quiet run rather than at
  ;; the run that settles it: this entry is the whole of what the next run gets.
  (let [final {:status :unresolved :history [] :findings []
               :carry {:inherited-open
                       [{:id "cc56069f" :layer "method-extraction"
                         :title "Preserve tagged-literal identity"
                         :where "core.clj:122" :disposition :fix :handed true}]}}
        ev    (t/review-event final
                              {:summary {:rounds 1 :fix-attempts 0}
                               :target {:base "main" :base-rev "x"}})
        [o]   (:open ev)]
    (is (= 1 (:findings-remaining ev)))
    (is (= "cc56069f" (:id o)))
    (is (true? (:inherited o))
        "a reader has to be able to tell an obligation this run raised from one
         it merely failed to answer")
    (is (nil? (:handed o))
        "the claim that a repair sits unread was the last run's; this run put
         the row in front of the reviewer of its own layer")
    (is (= ev (report/validate-event :review ev)))
    (is (str/includes? (report/report->markdown (assoc ev :format :review-report))
                       "carried from the previous run")
        "two people having seen the defect and one having seen it twice are
         different evidence, and the entry is where a human reads which"))

  (testing "a finding this run raised again is not carried beside itself"
    (let [final {:status :escalated
                 :history [{:iter 1 :findings [{:id "cc56069f" :title "the extent reader"
                                                :owner-layer "method-extraction"
                                                :disposition :fix}]}]
                 :findings []
                 :carry {:inherited-open [{:id "cc56069f" :layer "method-extraction"
                                           :title "Preserve tagged-literal identity"
                                           :disposition :fix}]}}
          ev    (t/review-event final
                                {:summary {:rounds 1 :fix-attempts 0}
                                 :target {:base "main" :base-rev "x"}})]
      (is (= 1 (:findings-remaining ev)) "one defect, counted once")
      (is (= "the extent reader" (:title (first (:open ev))))
          "the run that raised it owns it, and its own ruling is the current one"))))

(deftest review-event-omits-open-when-nothing-is-owed
  (let [ev (t/review-event {:status :clean :history [] :findings []}
                           {:summary {:rounds 1 :fix-attempts 0}
                            :target {:base "main" :base-rev "x"}})]
    (is (= 0 (:findings-remaining ev)))
    (is (not (contains? ev :open)) "absent rather than an empty vector")))

(deftest review-event-derives-verdict-and-counts
  (let [final  {:status :escalated :findings [{:file "a" :line-start 1 :title "x"}
                                              {:file "b" :line-start 2 :title "y"}]}
        report {:run-id "r" :summary {:rounds 3 :fix-attempts 4}
                :target  {:base "main" :base-rev "deadbee"}}
        ev     (t/review-event final report)]
    (is (= :review-report (:format ev)))
    (is (= :escalated (:status ev)))
    (is (= "main" (:base ev)))
    (is (= "deadbee" (:base-rev ev)))
    (is (= 3 (:rounds ev)))
    (is (= 4 (:fix-attempts ev)))
    (is (= 2 (:findings-remaining ev)))
    (is (= "r" (:run-id ev)) "the entry names its loop by run id")
    (is (not (contains? ev :report-path)) "and never by a run-directory path")))

(deftest review-event-defaults-missing-counts-to-zero
  (let [ev (t/review-event {:status :review-failed}
                           {:target {:base "main" :base-rev nil}})]
    (is (= 0 (:rounds ev)))
    (is (= 0 (:fix-attempts ev)))
    (is (= 0 (:defects-settled ev)))
    (is (= 0 (:findings-remaining ev)))
    (is (nil? (:base-rev ev)))))

(defn- a-round-whose-fix-plan-jj-refuses
  "Drive the real engine and the real fix stage over one ruled round on a
   three-layer stack — the fix plan landing `lower`, jj refusing to read what
   `middle`'s fixer wrote, `upper` never reached — folding every event into a
   report as the frontend does. Answers `[final report]`.

   The review and the warden are stubs because what is under test is what a
   round that throws leaves behind, and the round they leave is the one the fix
   stage walks into: three findings ruled `fix`, and a standing note."
  []
  (let [run-id (str "review-" (random-uuid))
        rpt    (atom (rreport/init {:run-id run-id :cwd "/w" :base "main" :started-at "t0"}))
        diffs  (atom 0)
        stale  (str "Error: The working copy is stale (not updated since operation 87994e892b2b).\n"
                    "Hint: Run `jj workspace update-stale` to update it.")
        review {:name :review
                :run  (fn [c] (assoc c :findings
                                     (mapv (fn [l] {:handle (str "h-" l) :id (str "h-" l)
                                                    :title (str l " defect") :file (str l ".clj")
                                                    :line-start 1 :from-layer l})
                                           ["lower" "middle" "upper"])))}
        warden {:name :warden
                :run  (fn [c] (-> c
                                  (update :findings
                                          (partial mapv #(assoc % :disposition :fix
                                                                  :owner-layer (:from-layer %))))
                                  (assoc :control :continue
                                         :warden {:decision :continue
                                                  :standing [{:what "a continuation's transcript basis grows without bound"}]})))}]
    (with-redefs [agent/launch!        (fn [_] {:num-turns 4 :tool-calls [{:op :read}] :result-text "done\nUNREPAIRED none"})
                  stages/session-stack (fn [_ _] [{:bookmark "s--lower" :slug "lower"}
                                                  {:bookmark "s--middle" :slug "middle"}
                                                  {:bookmark "s--upper" :slug "upper"}])
                  jj/jj!               (fn [_dir & args]
                                         (if (= ["diff" "--git"] (vec args))
                                           (if (= 1 (swap! diffs inc))
                                             {:exit 0 :out "diff --git a/lower.clj b/lower.clj" :err ""}
                                             {:exit 1 :out "" :err stale})
                                           {:exit 0 :out "" :err ""}))]
      (let [final (rloop/run-loop {:run-id run-id :cwd "/w" :base "main"
                                   :pipeline [review warden stages/fix-stage]
                                   :finding-key stages/default-finding-key
                                   :terminal-reasons stages/terminal-reasons
                                   :owed verdict/still-owed
                                   :emit (fn [ev] (swap! rpt rreport/apply-event ev nil))})]
        [final @rpt]))))

(deftest a-round-that-throws-still-publishes-itself
  ;; review-1e4b6342's fix stage threw on its third layer, after three fixers
  ;; had each reported success, and the run was finalized on the round as it
  ;; stood before its review. Its two :review entries read `0 defects settled
  ;; (0 repairs dispatched) · 0 remaining` over a branch five fixers rewrote,
  ;; under `review-failed`, which says no review happened — and neither held
  ;; the error, the recovery hint or the warden's standing note.
  (let [[final rpt] (a-round-whose-fix-plan-jj-refuses)
        ev          (t/review-event final rpt)
        md          (report/report->markdown ev)]
    (is (= :stack-unmovable (:status ev))
        "a status that says what failed, and not that the review did not happen")
    (is (= ev (report/validate-event :review ev))
        "the ledger's enum is closed, and an entry it refuses is swallowed")
    (is (= 2 (:fix-attempts ev))
        "the repair that landed and the fixer jj would not read were both
         dispatched")
    (is (= 3 (:findings-remaining ev)) "none of the three rulings was checked by a later round")
    (is (= 1 (:remaining-handed ev)) "and one of them has a repair on the branch nobody read")
    (is (= [{:what "a continuation's transcript basis grows without bound"}] (:standing ev))
        "the warden's note reaches the entry, where before it reached report.json alone")
    (is (= {:round 1 :phase "fix"} (select-keys (:errored ev) [:round :phase])))
    (is (str/includes? (:message (:errored ev)) "jj workspace update-stale")
        "the error names what to run first, in the copy a person opens")
    (is (str/includes? md "jj workspace update-stale")
        "and the ledger renders it rather than holding it")
    (is (str/includes? (:title (analysis-payload-for final rpt)) "died in fix")
        "the analysis is titled as a run that crashed mid-rewrite, which it is")))

(defn- a-second-round-whose-reviewer-runs-out
  "Drive the real engine and the real review stage over two rounds of a two-layer
   stack. Round 1 reads everything; `a` reports a defect, the warden rules it
   `fix` and a fixer lands a repair on it. In round 2 `a`'s reviewer returns a
   new P1 and `b`'s is refused by the vendor. Answers `[final report]`.

   The warden and the fix stage are stubs: what is under test is what the
   aborted round leaves behind, and the round before it only has to have landed
   a repair nobody has read."
  [u]
  (let [rpt    (atom (rreport/init {:run-id "review-q" :cwd "/w" :base "main" :started-at "t0"}))
        warden {:name :warden
                :run  (fn [c] (-> c
                                  (update :findings
                                          (partial mapv #(assoc % :handle (:id %) :disposition :fix
                                                                  :owner-layer (:from-layer %))))
                                  (assoc :control :continue :warden {:decision :continue})))}
        fix    {:name :fix
                :run  (fn [c] (update c :history (fnil conj [])
                                      {:iter (:iter c) :fixed-count 1 :findings (:findings c)
                                       :fixes [{:layer "a" :commit "c1"
                                                :handed (mapv :handle (:findings c))}]}))}]
    (with-redefs [layers/patch-hash    (fn [_ from to] (str "h-" from "-" to))
                  pass/merge-base      (fn [& _] "FORK")
                  layers/resolve-rev   (fn [& _] "AT")
                  layers/brief         (fn [& _] nil)
                  pass/changed-files   (fn [& _] [])
                  stages/session-stack (fn [& _] [{:bookmark "s--a" :slug "a" :tip "cA"}
                                                  {:bookmark "s--b" :slug "b" :tip "cB"}])
                  stages/project+ws-from-cwd (fn [_] nil)
                  stages/discover-design-record (fn [_] {:seq 7 :claims []})
                  stages/prior-open    (fn [_] nil)
                  stages/standing-needs (fn [& _] nil)
                  pass/review!         (fn [{:keys [label iter]}]
                                         (cond
                                           (and (= 2 iter) (= "b" label))
                                           (throw (ex-info (:message u)
                                                           {:reason :reviewer-unavailable
                                                            :unavailable u}))
                                           (= "a" label)
                                           {:status nil :manifest "x"
                                            :findings [(if (= 1 iter)
                                                         {:id "f1" :title "the lease is leaked"
                                                          :file "a.clj" :line-start 9}
                                                         {:id "p1" :title "pin the speech impl"
                                                          :file "a.clj" :line-start 3})]}
                                           :else {:status nil :findings [] :manifest "x"}))]
      (let [final (rloop/run-loop {:run-id "review-q" :cwd "/w" :base "main"
                                   :pipeline [stages/review-stage warden fix]
                                   :finding-key stages/default-finding-key
                                   :terminal-reasons stages/terminal-reasons
                                   :owed verdict/still-owed
                                   :emit (fn [ev] (swap! rpt rreport/apply-event ev nil))})]
        [final @rpt]))))

(deftest a-round-whose-reviewer-runs-out-still-publishes-itself
  ;; Four runs on design-holding workstreams ended reviewer-unavailable and left
  ;; no :review entry — the round ended on the ctx its review stage was handed,
  ;; which held no design, and the attribution guard refused it. One published
  ;; `1 defect settled · 0 still open` over a repair no reviewer had read; one
  ;; lost a P1 a surviving reviewer had returned; all had `reason: null`.
  (let [u           {:signal :usage-limit :retry-at "Sep 22nd, 2026 1:14 PM"
                     :message "You've hit your usage limit. Try again at Sep 22nd, 2026 1:14 PM."}
        [final rpt] (a-second-round-whose-reviewer-runs-out u)
        ev          (t/review-event final rpt)
        appended    (atom nil)]
    (is (= :reviewer-unavailable (:status final)))
    (is (= 7 (get-in final [:design :seq]))
        "the run ends holding the design its reviewers were given")
    (with-redefs [lifecycle/session-from-cwd (fn [_] {:project "brian" :session "s1"})
                  ws/of-session (fn [_ _] "ws-1")
                  ws/read-ws (fn [_ _] {:id "ws-1" :entries [{:kind :design :seq 7}]})
                  ws/append-entry! (fn [_ _ _ content] (reset! appended content) "/path")]
      (is (= {:ledger :appended :ws-id "ws-1"}
             (t/append-review-entry! "/w" final rpt))
          "so the guard's premise holds and the entry is written, not refused")
      (is (str/includes? @appended ":design {:seq 7}")))
    (is (= ev (report/validate-event :review ev)))
    (is (= u (:unavailable ev)))
    (is (= 0 (:defects-settled ev))
        "round 1's repair was read by no one, so it settled nothing")
    (is (= #{"the lease is leaked" "pin the speech impl"} (set (map :title (:open ev))))
        "both are owed: the unread repair, and the P1 a surviving reviewer found")
    (is (= 1 (:remaining-handed ev))
        "and the repair is owed as one to check, not as work nobody started")
    (is (= u (get-in rpt [:reason :unavailable])) "report.json's reason is no longer null")
    (let [p (analysis-payload-for final rpt)]
      (is (= u (:unavailable p)))
      (is (= 2 (:findings-remaining p)))
      (is (= 1 (:remaining-handed p))))))

(deftest the-entry-counts-defects-removed-apart-from-repairs-dispatched
  ;; The two are different sizes and the entry published only the larger, under
  ;; the name that means the smaller: `:findings-fixed` was the sum of every
  ;; round's dispatch count, so a handle handed out twice was two "fixed" and
  ;; its defect could still be on the branch. Here the same handle is dispatched
  ;; in rounds 1 and 2, repaired in 2, and one other is dispatched once and
  ;; still reported in the final round.
  (let [final {:status  :escalated
               :history [{:iter 1 :fixed-count 1
                          :findings [{:handle "h1" :id "h1" :title "the stubborn one"
                                      :disposition :fix}]
                          :fixes [{:layer "l" :commit "c1" :handed ["h1"]}]}
                         {:iter 2 :fixed-count 2
                          :findings [{:handle "h1" :id "h1" :title "the stubborn one"
                                      :disposition :fix}
                                     {:handle "h2" :id "h2" :title "raised late"
                                      :disposition :fix}]
                          :fixes [{:layer "l" :commit "c2" :handed ["h1" "h2"]}]}]
               ;; Round 3 re-reports h2 and says nothing about h1: the repair
               ;; aimed at h1 in round 2 held.
               :findings [{:handle "h2" :id "h2" :title "raised late"
                           :disposition :fix}]}
        ev    (t/review-event final
                              {:summary {:rounds 3 :fix-attempts 3}
                               :target {:base "main" :base-rev "x"}})]
    (is (= 3 (:fix-attempts ev)) "three dispatches over three rounds")
    (is (= 1 (:defects-settled ev))
        "one defect actually came off the branch — h1, whose repair the next
         round read and had nothing to say about")
    (is (= 1 (:findings-remaining ev))
        "h2's repair is in the final round, so no reviewer has read it")
    (is (= ev (report/validate-event :review ev))
        "the ledger schema is closed; a rejected append is swallowed to stderr")))

(deftest the-entry-says-how-much-of-the-stack-was-read
  ;; A `clean` over three targets out of eight and one over all eight were the
  ;; same entry. The difference is whether the verdict was reached this run or
  ;; remembered from an earlier one, and report.json — which could say — lives
  ;; in a run dir that is routinely gone before anyone opens the workstream.
  (let [rpt {:summary {:rounds 1 :fix-attempts 0}
             :target  {:base "main" :base-rev "x"}
             :rounds  [{:round 1
                        :phases [{:phase "review" :status "ok"
                                  :layers [{:label "one" :status "reviewed"}
                                           {:label "two" :status "skipped"}
                                           {:label "three" :status "skipped"}
                                           {:label "stack" :stack? true
                                            :status "reviewed"}]}]}]}
        ev  (t/review-event {:status :clean :history [] :findings []} rpt)]
    (is (= 2 (:targets-reviewed ev)))
    (is (= 2 (:targets-skipped ev)))
    (is (= ev (report/validate-event :review ev)))
    (is (str/includes? (report/report->markdown (assoc ev :format :review-report))
                       "2 of 4 targets read this run")))
  ;; A run that never resolved a target claims nothing rather than claiming zero
  ;; coverage — the second reads as a review that skipped everything.
  (let [ev (t/review-event {:status :review-failed :history [] :findings []}
                           {:summary {:rounds 1 :fix-attempts 0}
                            :target {:base "main" :base-rev "x"}})]
    (is (not (contains? ev :targets-reviewed)))
    (is (not (contains? ev :targets-skipped)))))

(deftest a-layer-read-once-is-read-even-if-later-rounds-skip-it
  ;; Skipped in the round it converged in is how convergence LOOKS; a layer the
  ;; loop opened at any point this run carries this run's verdict.
  (let [rpt {:summary {:rounds 2 :fix-attempts 1}
             :target  {:base "main" :base-rev "x"}
             :rounds  [{:round 1
                        :phases [{:phase "review" :status "ok"
                                  :layers [{:label "one" :status "reviewed"}
                                           {:label "two" :status "skipped"}]}]}
                       {:round 2
                        :phases [{:phase "review" :status "ok"
                                  :layers [{:label "one" :status "skipped"}
                                           {:label "two" :status "skipped"}]}]}]}
        ev  (t/review-event {:status :clean :history [] :findings []} rpt)]
    (is (= 1 (:targets-reviewed ev)))
    (is (= 1 (:targets-skipped ev))
        "only the layer no round ever opened is carried from an earlier run")))

(deftest append-review-entry-writes-when-workstream-resolves
  (let [appended (atom nil)]
    (with-redefs [lifecycle/session-from-cwd (fn [_] {:project "brian" :session "s1"})
                  ws/of-session (fn [_ _] "ws-1")
                  ws/append-entry! (fn [p id entry content]
                                     (reset! appended {:p p :id id :entry entry :content content})
                                     "/path")]
      (let [ret (t/append-review-entry! "/w"
                                        {:status :converged :findings []}
                                        {:summary {:rounds 1 :fix-attempts 0}
                                         :target {:base "main" :base-rev "abc"}})]
        (is (= {:ledger :appended :ws-id "ws-1"} ret))
        (is (= :brian (:p @appended)))
        (is (= :review (:kind (:entry @appended))))
        (is (str/includes? (:content @appended) ":review-report"))))))

(deftest append-review-entry-refuses-to-infer-the-design-it-was-made-under
  ;; Attribution is read, never inferred. A run that captured no design on a
  ;; workstream holding one has a judgement nobody can attribute, and filing it
  ;; under the newest design would record a review of a design no round read.
  (let [appended (atom [])]
    (with-redefs [lifecycle/session-from-cwd (fn [_] {:project "brian" :session "s1"})
                  ws/of-session (fn [_ _] "ws-1")
                  ws/read-ws (fn [_ _] {:id "ws-1" :entries [{:kind :design :seq 3}]})
                  ws/append-entry! (fn [_ _ _ content] (swap! appended conj content) "/path")]
      (let [out (t/append-review-entry! "/w" {:status :converged :findings []}
                                        {:summary {:rounds 1 :fix-attempts 0}
                                         :target {:base "main" :base-rev "abc"}})]
        (is (= :no-design (:ledger out))
            "a distinct answer, so the report says why no entry reached the ledger")
        (is (= "ws-1" (:ws-id out)) "and names the workstream that holds none")
        (is (str/includes? (:because out) "no design this judgement was made under")))
      (is (empty? @appended) "nothing filed under the newest design")
      (is (= {:ledger :appended :ws-id "ws-1"}
             (t/append-review-entry! "/w" {:status :converged :findings []
                                           :design {:seq 3}}
                                     {:summary {:rounds 1 :fix-attempts 0}
                                      :target {:base "main" :base-rev "abc"}})))
      (is (str/includes? (first @appended) ":design {:seq 3}")
          "the design the run captured is the citation"))))

(deftest a-last-round-that-read-no-design-leaves-the-run-under-the-one-before
  ;; explore/content, explore/identity: round 1 judged under design 53, round 2 errored before
  ;; reading one, and the whole judgement — a closed false positive, two standing items — was
  ;; refused as :no-design.
  (let [appended (atom [])]
    (with-redefs [lifecycle/session-from-cwd (fn [_] {:project "brian" :session "s1"})
                  ws/of-session (fn [_ _] "ws-1")
                  ws/read-ws (fn [_ _] {:id "ws-1" :entries [{:kind :design :seq 53}]})
                  ws/append-entry! (fn [_ _ _ content] (swap! appended conj content) "/path")]
      (is (= {:ledger :appended :ws-id "ws-1"}
             (t/append-review-entry! "/w" {:status :review-failed :findings []}
                                     {:summary {:rounds 2 :fix-attempts 0}
                                      :target {:base "main" :base-rev "abc"}
                                      :rounds [{:phases [{:phase "review" :design-seq 53}]}
                                               {:phases [{:phase "error"}]}]})))
      (is (str/includes? (first @appended) ":design {:seq 53}")))))

(deftest a-review-entry-says-which-inherited-rows-a-reviewer-answered
  ;; explore/dialogue: none of the six inherited ids was in report.json or on the :review entry.
  (let [e (t/review-event {:status :clean :findings []
                           :carry {:inherited-answers {"ada3f4e6" {:by "file-domain" :round 1
                                                                   :evidence "file.clj:12 — closed"}}}}
                          {:summary {:rounds 1 :fix-attempts 0} :target {:base "main"}})]
    (is (= [{:id "ada3f4e6" :evidence "file.clj:12 — closed" :by "file-domain" :round 1}]
           (:inherited-answered e)))
    (is (= e (report/validate-event :review e)) "the ledger's closed schema takes it")))

(deftest append-review-entry-noops-without-workstream
  (let [called (atom false)]
    (with-redefs [lifecycle/session-from-cwd (fn [_] nil)
                  ws/append-entry! (fn [& _] (reset! called true) "/path")]
      (is (= {:ledger :no-workstream}
             (t/append-review-entry! "/w" {:status :clean :findings []}
                                     {:target {:base "main"}}))
          "no ledger was reachable, which is not the same as one that refused")
      (is (false? @called) "no append when cwd resolves to no session"))))

(def ^:private two-deviations
  {:status  :converged
   :history [{:iter 1 :findings [{:handle "h1" :id "h1" :disposition :deviation
                                  :owner-layer "voice-core" :title "the claim is too strong"}
                                 {:handle "h2" :id "h2" :disposition :deviation
                                  :owner-layer "voice-api" :title "so is this one"}]}]
   :findings []})

(deftest record-deviations-says-which-layers-took-the-stamp
  ;; The stamp rewrites a commit on the REVIEWED branch — the one place an
  ;; analysis of the run may not go and look — and it decides what the next
  ;; run's reviewer is shown about a claim this run agreed was too strong. A
  ;; `jj describe` that fails drops its layer and changes nothing else, so the
  ;; two lists are what make a partial stamp legible at all.
  (with-redefs [stages/session-stack (fn [_ _] [{:slug "voice-core"} {:slug "voice-api"}])
                layers/layer-claims (fn [_ _ _] [])
                pass/merge-base (fn [_ _] "FORK")
                layers/record-deviations! (fn [_ _ _] ["voice-core"])]
    (let [out (#'t/record-deviations! "/w" {:base "main"} two-deviations)]
      (is (= ["voice-core" "voice-api"] (:owed out)))
      (is (= ["voice-core"] (:stamped out))
          "voice-api ships a claim the run agreed is too strong, and the difference
           is the only place that shows")
      (is (not (contains? out :because)) "nothing failed outright"))))

(deftest record-deviations-keeps-what-was-owed-when-the-stamp-throws
  ;; The warning was the whole record. Which layers were owed a line is what a
  ;; reader has to know to write them by hand.
  (with-redefs [stages/session-stack (fn [_ _] (throw (ex-info "jj is unwell" {})))]
    (let [out (binding [*out* (java.io.StringWriter.)]
                (#'t/record-deviations! "/w" {:base "main"} two-deviations))]
      (is (= ["voice-core" "voice-api"] (:owed out)))
      (is (= [] (:stamped out)))
      (is (= "jj is unwell" (:because out))))))

(deftest a-dry-run-owes-no-deviation
  ;; It stamps nothing by design, so `0 of 2 stamped` would read as a failure.
  (let [out (#'t/record-deviations! "/w" {:base "main" :dry-run? true} two-deviations)]
    (is (= {:owed [] :stamped []} out))))

(deftest append-review-entry-reports-the-refusal-it-used-to-swallow
  ;; The loop's memory is this entry: the next run reads its open list, its
  ;; standing needs and the design verdict beside it. A refusal that goes only
  ;; to stderr leaves every durable artifact of a run whose entry was refused
  ;; identical to one whose entry landed — and the run dir does not keep stderr.
  (with-redefs [lifecycle/session-from-cwd (fn [_] {:project "brian" :session "s1"})
                ws/of-session (fn [_ _] "ws-1")
                ws/append-entry! (fn [& _]
                                   (throw (ex-info "Invalid event review"
                                                   {:explain {:errors [{:in [:status]
                                                                        :type :malli.core/invalid-type}]}})))]
    (let [out (t/append-review-entry! "/w" {:status :converged :findings []}
                                      {:summary {:rounds 1 :fix-attempts 0}
                                       :target {:base "main" :base-rev "abc"}})]
      (is (= :refused (:ledger out)) "swallowed as an exit code, not as a fact")
      (is (= "ws-1" (:ws-id out))
          "and names the workstream, which is where an analysis has to go and look")
      (is (str/includes? (:because out) "[:status] :malli.core/invalid-type")
          "the path and the error type together identify the bug as nido's"))))

;; ── The baseline loop ───────────────────────────────────────────────────────

(deftest baseline-cmd-drives-the-record-pipeline-not-the-review-one
  ;; The two things the engine cannot default for a record loop: which stages to
  ;; run, and what makes two findings the same finding. Getting the second wrong
  ;; is silent — every record finding collides under the review's key, so the
  ;; loop would stop after one amendment and call it progress.
  (let [seen (atom nil)]
    (with-redefs [rloop/run-loop (fn [cfg] (reset! seen cfg) {:status :sufficient})]
      (with-out-str (t/baseline-cmd ":cwd" "/w"))
      (is (= record/baseline-pipeline (:pipeline @seen)))
      (is (= record/baseline-finding-key (:finding-key @seen)))
      (is (= record/baseline-round-changed? (:changed? @seen))
          "without it one repeat of a claim id ends the run, however the claim was rewritten")
      (is (= "/w" (:cwd @seen)))
      (is (str/starts-with? (:run-id @seen) "baseline-loop-"))
      (is (fn? (:emit @seen))))))

(deftest baseline-cmd-is-uncapped-unless-asked
  (let [seen (atom nil)]
    (with-redefs [rloop/run-loop (fn [cfg] (reset! seen cfg) {:status :sufficient})]
      (with-out-str (t/baseline-cmd ":cwd" "/w"))
      (is (nil? (:max-iters @seen)) "no default cap, same as the diff loop")
      (with-out-str (t/baseline-cmd ":cwd" "/w" ":max-iters" "2"))
      (is (= 2 (:max-iters @seen)))
      (with-out-str (t/baseline-cmd ":cwd" "/w" ":dry-run?" "true"))
      (is (true? (:dry-run? @seen))))))

;; A mistyped option used to be dropped by the destructuring that reads the map, so
;; `:dry-run true` — the option is `:dry-run?` — ran a round that amended.
(deftest a-record-loop-refuses-an-option-it-does-not-read-before-any-round
  (let [ran (atom false)]
    (with-redefs [rloop/run-loop (fn [_] (reset! ran true) {:status :sufficient})
                  t/refuse!      (fn [why] (throw (ex-info why {:refused true})))]
      (doseq [cmd [t/design-cmd t/baseline-cmd]]
        (let [e (try (cmd ":cwd" "/w" ":dry-run" "true") nil
                     (catch clojure.lang.ExceptionInfo e e))]
          (is (:refused (ex-data e)))
          (is (str/includes? (ex-message e) ":dry-run (closest: :dry-run?)"))))
      (is (false? @ran) "no round runs on a refused command line")
      (is (some? (try (t/design-cmd ":cwd" "/w" ":seq" "3") nil
                      (catch clojure.lang.ExceptionInfo e e)))
          ":seq names a baseline, and the design loop reads none"))))

(deftest a-record-loop-takes-every-option-it-documents
  (let [seen (atom nil)]
    (with-redefs [rloop/run-loop (fn [cfg] (reset! seen cfg) {:status :sufficient})]
      (with-out-str (t/baseline-cmd ":cwd" "/w" ":max-iters" "1" ":budget" "5m"
                                    ":dry-run?" "true" ":reviewer" "claude"))
      (is (some? @seen)))))

(deftest baseline-cmd-resolves-the-worktree-when-cwd-is-absent
  (let [seen (atom nil)]
    (with-redefs [rloop/run-loop (fn [cfg] (reset! seen cfg) {:status :sufficient})
                  lifecycle/worktree-from-cwd (constantly "/resolved")]
      (with-out-str (t/baseline-cmd))
      (is (= "/resolved" (:cwd @seen))))))

(deftest baseline-cmd-takes-a-session-home-as-readily-as-a-worktree
  ;; A session home is a place an agent legitimately stands. Naming one used to
  ;; skip the home-aware union that the no-argument form goes through, so the
  ;; run died as :no-workstream telling the caller to go where they already were.
  (let [seen (atom nil)]
    (with-redefs [rloop/run-loop (fn [cfg] (reset! seen cfg) {:status :sufficient})
                  lifecycle/worktree-from-cwd
                  (fn [given] (when (= "/home/p/s" given) "/wt/s"))]
      (with-out-str (t/baseline-cmd ":cwd" "/home/p/s"))
      (is (= "/wt/s" (:cwd @seen))))))

(deftest a-cwd-that-belongs-to-no-session-is-passed-through-as-given
  ;; So the failure names what the caller actually typed.
  (let [seen (atom nil)]
    (with-redefs [rloop/run-loop (fn [cfg] (reset! seen cfg) {:status :sufficient})
                  lifecycle/worktree-from-cwd (fn [_] nil)]
      (with-out-str (t/baseline-cmd ":cwd" "/somewhere/else"))
      (is (= "/somewhere/else" (:cwd @seen))))))

(defn- run-loop-emitting-a-clean-round
  "A stubbed engine that emits the events a real round would, so the report the
   command renders from is the shape the fold actually produces."
  [status]
  (fn [{:keys [emit run-id cwd]}]
    (emit {:event :run-started :run-id run-id :cwd cwd :at "2026-01-01T00:00:00Z"})
    (emit {:event :phase-started :iter 1 :phase :judge :at "2026-01-01T00:00:01Z"})
    (emit {:event :phase-finished :iter 1 :phase :judge :at "2026-01-01T00:00:02Z"
           :ctx {:record {:verdict :falsified} :findings [{:cites ["a"] :claim "x"}]}})
    (emit {:event :phase-started :iter 1 :phase :amend :at "2026-01-01T00:00:03Z"})
    (emit {:event :phase-finished :iter 1 :phase :amend :at "2026-01-01T00:00:04Z"
           :ctx {:retreats []}})
    (emit {:event :run-finalized :status status :ctx {} :at "2026-01-01T00:00:05Z"})
    {:status status}))

(deftest a-loop-that-amended-and-gave-nothing-up-says-so-in-words
  ;; That a loop converged WITHOUT claiming less is the single most important
  ;; fact about it, so it is stated rather than left to an absent section.
  (with-redefs [rloop/run-loop (run-loop-emitting-a-clean-round :sufficient)]
    (let [out (with-out-str (t/baseline-cmd ":cwd" "/w"))]
      (is (str/includes? out "Weakened:"))
      (is (str/includes? out "(nothing — the record claims everything it claimed at the start)"))
      (is (str/includes? out "the baseline holds against the code")))))

(deftest a-loop-that-never-amended-says-that-instead
  ;; The same distinction one level up: a run that never reached an amendment
  ;; did not decline to weaken the record.
  (with-redefs [rloop/run-loop (fn [_] {:status :no-workstream})]
    (let [out (with-out-str (t/baseline-cmd ":cwd" "/w"))]
      (is (str/includes? out "(no amendment ran — nothing here was even attempted)"))
      (is (not (str/includes? out "claims everything it claimed at the start"))))))

(deftest a-weakening-reaches-the-terminal-even-when-the-loop-continued-past-it
  (with-redefs [rloop/run-loop
                (fn [{:keys [emit run-id cwd]}]
                  (emit {:event :run-started :run-id run-id :cwd cwd :at "2026-01-01T00:00:00Z"})
                  (emit {:event :phase-started :iter 1 :phase :amend :at "2026-01-01T00:00:01Z"})
                  (emit {:event :phase-finished :iter 1 :phase :amend :at "2026-01-01T00:00:02Z"
                         :ctx {:retreats [{:what :veto-lifted :detail "h2 unmarked"}]}})
                  (emit {:event :run-finalized :status :sufficient :ctx {} :at "2026-01-01T00:00:03Z"})
                  {:status :sufficient})]
    (let [out (with-out-str (t/baseline-cmd ":cwd" "/w"))]
      (is (str/includes? out "! veto-lifted — h2 unmarked")))))

(deftest every-terminal-status-names-its-own-remedy
  ;; The rule the one-shot round already held: a round that could not run must
  ;; not read like a round that ran and found nothing. A loop adds four more ways
  ;; to stop, and two of them (:retreated, :amend-touched-code) need a human to
  ;; do something specific.
  (doseq [[status marker]
          {:sufficient           "holds against the code"
           :retreated          "below what its own round would check"
           :no-progress        "what it left"
           :amend-noop         "completed and produced no record"
           :amend-launch-failed "never completed"
           :amend-unreadable   "would not parse as EDN"
           :amend-invalid      "the ledger refused"
           :amend-touched-code "still there"
           :canvas-unverified  "gave no answer twice"
           :no-workstream      "nido session"
           :no-record          "author the baseline first"
           :nothing-to-check   "refutable"
           :codex-failed       "NOT a clean result"
           :reviewer-unavailable "vendor would not run it"
           ;; The rest of the ways a record loop can stop. This list is
           ;; hand-kept, which is how :max-iters — a documented flag — came to
           ;; print "unrecognised terminal status" instead of a remedy.
           :unfixable          "raised three rounds running"
           :disputed           "neither can settle it"
           :dry-run            "nothing was amended"
           :max-iters          "not convergence"
           :no-output          "wrote nothing"
           :unusable-answer    "not in a form a record accepts"
           :round-crashed      "threw before it could degrade"
           :subjects-undeclared    "does not hold"
           :declaration-unreadable "could not list"}]
    (with-redefs [rloop/run-loop (fn [_] {:status status})]
      (let [out (with-out-str (t/baseline-cmd ":cwd" "/w"))]
        (is (str/includes? out marker) (str status " must say what to do about it"))
        (is (str/includes? out (name status)))))))

(deftest a-loop-that-throws-still-shows-what-it-had
  (with-redefs [rloop/run-loop (fn [_] (throw (ex-info "judge exploded" {})))]
    (let [out (with-out-str
                (is (thrown? Exception (t/baseline-cmd ":cwd" "/w"))))]
      (is (str/includes? out "Weakened:")
          "the final block prints from a finally, so a crash still reports"))))

(deftest baseline-cmd-passes-a-budget-through-to-the-amender
  ;; The iteration count is uncapped by design, so the per-launch wall clock is
  ;; the only bound on a single hung round — which is why it now DEFAULTS rather
  ;; than being absent. This test previously asserted "none by default, same as
  ;; the diff loop" directly beneath that same comment, which is the hole stated
  ;; in two sentences that contradict each other: the only bound there is, and
  ;; there is none unless you ask.
  (let [seen (atom nil)]
    (with-redefs [rloop/run-loop (fn [cfg] (reset! seen cfg) {:status :sufficient})]
      (with-out-str (t/baseline-cmd ":cwd" "/w" ":budget" "30m"))
      (is (= "30m" (:budget @seen)) "an explicit budget wins")
      (with-out-str (t/baseline-cmd ":cwd" "/w"))
      (is (= t/default-launch-budget (:budget @seen))
          "and one is declared when the caller names none")
      (is (some? t/default-launch-budget)))))

;; ── The design loop ─────────────────────────────────────────────────────────

(deftest design-cmd-drives-the-design-pipeline
  (let [seen (atom nil)]
    (with-redefs [rloop/run-loop (fn [cfg] (reset! seen cfg) {:status :cleared})]
      (with-out-str (t/design-cmd ":cwd" "/w"))
      (is (= record/design-pipeline (:pipeline @seen)))
      (is (= record/design-finding-key (:finding-key @seen)))
      (is (= record/design-round-changed? (:changed? @seen))
          "without it one repeat of a claim id ends the run, however the claim was rewritten")
      (is (nil? (:max-iters @seen)))
      (is (str/starts-with? (:run-id @seen) "design-loop-")))))

(deftest design-cmd-hands-over-the-question-it-could-not-answer
  ;; The whole point of the round: everything derivable is derived so that what
  ;; reaches a human is only the judgement that cannot be.
  (with-redefs [rloop/run-loop (fn [_] {:status :asked
                                        :record {:recommend :ask
                                                 :asks "is this worth doing now, at this cost?"}})]
    (let [out (with-out-str (t/design-cmd ":cwd" "/w"))]
      (is (str/includes? out "FOR YOU TO DECIDE"))
      (is (str/includes? out "is this worth doing now, at this cost?"))
      (is (str/includes? out "something only you can repair")))))

(deftest design-cmd-holds-back-a-question-that-waits-on-a-repair
  ;; A capped run that ended at its :amend judgement printed its "after the corrections, do you
  ;; grant…" as FOR YOU TO DECIDE, a gate over corrections nobody had made.
  (with-redefs [rloop/run-loop (fn [_] {:status :max-iters
                                        :record {:format :design-decision :recommend :amend
                                                 :checks [{:check :goal-served :status :broken}]
                                                 :asks "do you grant the scope?"}})]
    (let [out (with-out-str (t/design-cmd ":cwd" "/w"))]
      (is (str/includes? out "WILL ASK YOU ONCE REPAIRED — the amend recommended above comes first:")
          "the question is labelled as conditional on the repair the decision named")
      (is (str/includes? out "do you grant the scope?") "and still shown, so the person sees what is coming")
      (is (not (str/includes? out "FOR YOU TO DECIDE"))))))

(deftest an-ask-names-the-blocker-its-answer-is-recorded-as
  ;; An answer written into the design's prose is read by no round, so the next round asks the
  ;; same question again. The hand-over has to name the record that is read.
  (with-redefs [rloop/run-loop (fn [_] {:status :asked
                                        :record {:recommend :ask :design-seq 50
                                                 :asks "is this worth doing now, at this cost?"}})]
    (let [out (with-out-str (t/design-cmd ":cwd" "/w"))]
      (is (str/includes? out "bb nido:workstream:blocker:answer :answer \"<what the person said>\""))
      (is (not (str/includes? out "nido:design:approve")) "nothing a person writes approves a design")
      (is (not (str/includes? out "amend the design or its intent to say so"))
          "that advice is what sent a go into :summary prose")))
  (with-redefs [rloop/run-loop (fn [_] {:status :nothing-to-amend
                                        :record {:recommend :amend :design-seq 50
                                                 :asks "?"}})]
    (let [out (with-out-str (t/design-cmd ":cwd" "/w"))]
      (is (not (str/includes? out "blocker:answer"))
          "a record sent back is no question parked for a person")
      (is (not (str/includes? out "nido:design:approve"))
          "and no grant builds it as it stands"))))

(deftest design-cmd-names-a-check-it-had-no-yardstick-for
  (with-redefs [rloop/run-loop (fn [_] {:status :underivable
                                        :underivable [{:check :relation-honest
                                                       :note "no stance document exists"}]})]
    (let [out (with-out-str (t/design-cmd ":cwd" "/w"))]
      (is (str/includes? out "relation-honest could not be derived: no stance document exists"))
      (is (str/includes? out "not a defect an amender can repair")))))

(deftest a-failed-resurvey-reports-which-loop-stopped-and-why
  ;; The nested statuses are open by construction, so this is a lookup fn rather
  ;; than a table. Collapsing them to "the re-survey failed" would throw away the
  ;; only useful part.
  (doseq [[status marker] {:resurvey-retreated "ended retreated"
                           :resurvey-no-progress "ended no-progress"}]
    (with-redefs [rloop/run-loop (fn [_] {:status status})]
      (let [out (with-out-str (t/design-cmd ":cwd" "/w"))]
        (is (str/includes? out marker))
        (is (str/includes? out "the premise is still wrong"))))))

(deftest every-design-terminal-status-names-its-own-remedy
  (doseq [[status marker]
          {:asked              "only you can repair"
           :underivable        "no yardstick"
           :nothing-to-amend   "named nothing an amender could repair"
           :disputed           "neither can settle it"
           :retreated          "below what its own round would check"
           :no-record          "author the design first"
           :clearance-contended "no round re-runs"
           :unrecorded         "could not be written to the ledger"
           :codex-failed       "NOT a clean result"}]
    (with-redefs [rloop/run-loop (fn [_] {:status status})]
      (let [out (with-out-str (t/design-cmd ":cwd" "/w"))]
        (is (str/includes? out marker) (str status " must say what to do about it"))))))

(deftest both-loops-share-the-terminal-statuses-they-actually-share
  (doseq [cmd [t/baseline-cmd t/design-cmd]]
    (with-redefs [rloop/run-loop (fn [_] {:status :amend-touched-code})]
      (is (str/includes? (with-out-str (cmd ":cwd" "/w")) "still there")))))

(deftest a-stuck-finding-is-named-by-its-subject-not-its-tag
  ;; Every identity key names its subject somewhere inside, but the two
  ;; closed-vocabulary keys — a design check and a baseline gap — carry it as the
  ;; keyword after a tag. Printing the tag names the mechanism instead of the
  ;; thing the run could not resolve.
  (let [f #'tasks.nido-review/finding-name]
    (is (= "judge-never-writes" (f [[:claim-id "judge-never-writes"] 0])))
    (is (= "decomposable"       (f [[:blocks :decomposable] 1])))
    (is (= "routing-coherent"   (f [[:check :routing-coherent] 0])))
    (is (= "src/a.clj:1"        (f [[:evidence ["src/a.clj:1"]] 0])))))

(deftest baseline-cmd-can-name-which-baseline-to-verify
  ;; A workstream can hold baselines of different areas and a design cites one
  ;; specifically. Without this the only reachable baseline is the newest, so the
  ;; advice a blocked design gives — verify the baseline it cites — names a
  ;; command that verifies the other one and leaves the design blocked.
  (let [seen (atom nil)
        cited {:format :baseline :area "the one the design cites" :seq 7}]
    (with-redefs [rloop/run-loop (fn [cfg] (reset! seen cfg) {:status :sufficient})
                  lifecycle/worktree-from-cwd (fn [g] g)
                  stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/entry-at-seq (fn [_ _ n] (when (= 7 n) cited))]
      (with-out-str (t/baseline-cmd ":cwd" "/wt" ":seq" "7"))
      (is (= cited (:baseline @seen))))))

(deftest a-seq-naming-no-entry-is-refused-rather-than-falling-back
  ;; Falling back to the newest would verify the same wrong baseline with no way
  ;; to tell it had happened.
  (with-redefs [lifecycle/worktree-from-cwd (fn [g] g)
                stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                ws/entry-at-seq (fn [_ _ _] nil)]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"entry 99"
                          (t/baseline-cmd ":cwd" "/wt" ":seq" "99")))))

(deftest a-seq-naming-the-wrong-kind-of-entry-is-refused-and-says-which
  ;; The likelier typo: a workstream's baselines and their reviews interleave
  ;; and sit one apart, so an off-by-one lands on a review. Verifying a review
  ;; is not a smaller mistake than verifying nothing.
  (with-redefs [lifecycle/worktree-from-cwd (fn [g] g)
                stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                ws/entry-at-seq (fn [_ _ _] {:format :baseline-review :seq 55})]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"it is a :baseline-review"
                          (t/baseline-cmd ":cwd" "/wt" ":seq" "55")))))

(deftest a-no-verdict-outcome-says-which-record-it-was-about
  ;; The status names the failure; only the detail names the entry, and a reader
  ;; cannot act on the first without the second.
  (with-redefs [rloop/run-loop
                (fn [_] {:status :premise-unverified
                         :record {:outcome :premise-unverified
                                  :detail "the design cites the baseline at entry 4, and no round has found that baseline sufficient"}})]
    (let [out (with-out-str (t/design-cmd ":cwd" "/w"))]
      (is (str/includes? out "the baseline at entry 4")))))

(deftest a-capped-run-says-the-cap-was-the-reader-s-own
  ;; The loop has no default cap — it ends on its own merits — so :max-iters is
  ;; only ever the caller's bound coming back, and it printed "unrecognised
  ;; terminal status" instead of saying so.
  (with-redefs [rloop/run-loop (fn [_] {:status :max-iters})]
    (let [out (with-out-str (t/baseline-cmd ":cwd" "/w" ":max-iters" "2"))]
      (is (not (str/includes? out "unrecognised terminal status")))
      (is (str/includes? out "not convergence")))))

(deftest a-cap-that-fell-on-an-owed-reading-says-so-rather-than-findings-open
  ;; Eighteen analyses found 'the findings below were still open' printed over runs that held no
  ;; finding: what they owed was one more reading of named ids, which a re-run with no amender
  ;; settles — and a reader told findings were open amends instead.
  (with-redefs [rloop/run-loop (fn [_] {:status :owed-second-reading
                                        :record {:format :baseline-review :verdict :sufficient}
                                        :owed-reading {:seq 7 :read-once ["registry"]}})]
    (let [out (with-out-str (t/baseline-cmd ":cwd" "/w" ":max-iters" "2"))]
      (is (str/includes? out "entry 7 is sufficient on one reading — second reading owed of registry"))
      (is (not (str/includes? out "still open"))))))

(deftest a-record-loop-runs-its-amendment-and-second-reading-under-the-cap
  ;; Both are what keep a cap from falling between a reading and what it owes; a record loop that
  ;; stopped passing them would quietly go back to ending there.
  (let [seen (atom nil)]
    (with-redefs [rloop/run-loop (fn [cfg] (reset! seen cfg) {:status :sufficient})]
      (with-out-str (t/baseline-cmd ":cwd" "/w" ":max-iters" "2"))
      (is (true? (:repair-at-cap? @seen)))
      (is (= record/unspent-at-cap (:unspent @seen))
          "a cap over a spent subject still amends the rest of its judgement")
      (is (= record/owed-reading (:owes-reading @seen))))))

(deftest a-record-loop-report-names-who-launched-it-and-with-what
  ;; Two design runs over one record 26 s apart read alike in everything else the report holds, so
  ;; whether the second was a person, a driver tick or a retry — and that the first was capped at
  ;; one round — was not recoverable from either report.
  (let [seen (atom [])
        init rreport/init]
    (with-redefs [rloop/run-loop (fn [_] {:status :sufficient})
                  rreport/init   (fn [m] (swap! seen conj (:launch m)) (init m))]
      (with-out-str (t/baseline-cmd ":cwd" "/w" ":max-iters" "1"))
      (with-out-str (t/design-cmd* {:cwd "/w" :caller "drive"})))
    (is (= {:caller "cli" :max-iters 1} (select-keys (first @seen) [:caller :max-iters]))
        "a command line launch says so, with the cap it was given")
    (is (= "drive" (:caller (second @seen))) "a driver launch is told apart from a person's")
    (is (nil? (:max-iters (second @seen))) "and an uncapped run reads as uncapped")))

(deftest a-cap-of-one-is-warned-about-at-launch
  ;; The hand-correct-then-verify pattern runs :max-iters 1 after a manual amendment. Refuted, its
  ;; round amends, and nothing in the run is left to read the amendment.
  (with-redefs [rloop/run-loop (fn [_] {:status :sufficient})]
    (is (str/includes? (with-out-str (t/baseline-cmd ":cwd" "/w" ":max-iters" "1"))
                       ":max-iters 1 leaves no round to read an amendment"))
    (is (not (str/includes? (with-out-str (t/baseline-cmd ":cwd" "/w" ":max-iters" "2"))
                            "leaves no round")))))

(deftest a-record-talked-out-of-checkability-is-reported
  ;; The Weakened section answers "did the record claim LESS", and a record that
  ;; grew claims more — so a run whose composition went from four sentences to a
  ;; page reported that it had given nothing up, which was true and told the
  ;; reader the opposite of what had happened.
  (let [authored {:format :baseline :composition (apply str (repeat 400 "x"))
                  :shape "one boundary"}
        final-rec (assoc authored :composition (apply str (repeat 4000 "x")))]
    (with-redefs [rloop/run-loop
                  (fn [_] {:status :unfixable
                           :carry {:growth (retreat/growth authored final-rec)}})]
      (let [out (with-out-str (t/baseline-cmd ":cwd" "/w"))]
        (is (str/includes? out "Grown past checking"))
        (is (str/includes? out "composition"))
        (is (str/includes? out "×10.0"))))))

(deftest a-record-that-stayed-its-size-says-nothing-about-growth
  (let [r {:format :baseline :composition "short and true" :shape "one boundary"}]
    (with-redefs [rloop/run-loop
                  (fn [_] {:status :sufficient
                           :carry {:growth (retreat/growth r r)}})]
      (let [out (with-out-str (t/baseline-cmd ":cwd" "/w"))]
        (is (not (str/includes? out "Grown past checking")))))))

(deftest a-repeated-finding-set-says-which-of-its-two-causes-it-was
  ;; With a record loop's identity, "the same findings again" has two causes.
  ;; Measured: two rounds on one baseline, shape and composition refuted twice,
  ;; each time by a DIFFERENT counterexample, the record amended both times.
  ;; Telling that reader the amender stopped working is false.
  ;; From the history, not the terminal ctx: a run that ends on a judgement
  ;; never reaches an amend stage, so the ctx cannot say whether earlier rounds
  ;; repaired anything.
  (testing "amended, and refuted again anyway"
    (with-redefs [rloop/run-loop
                  (fn [_] {:status :no-progress
                           :history [{:iter 1 :amended? true} {:iter 2 :amended? true}]})]
      (let [out (with-out-str (t/baseline-cmd ":cwd" "/w"))]
        (is (str/includes? out "refuted again after being corrected"))
        (is (not (str/includes? out "amender stopped changing"))))))
  (testing "nothing was amended"
    (with-redefs [rloop/run-loop
                  (fn [_] {:status :no-progress :history [{:iter 1 :amended? false}]})]
      (let [out (with-out-str (t/baseline-cmd ":cwd" "/w"))]
        (is (str/includes? out "amender stopped changing"))))))

;; ---- the halt a parked finding owes a human ------------------------------

(deftest a-run-holding-nothing-parked-owes-no-halt
  (is (nil? (t/parked-blocker
             [{:disposition :closed :title "t"}
              {:disposition :declined :title "u"}
              {:disposition :recut :title "v"}]
             nil))))

(deftest a-parked-finding-becomes-an-answerable-halt
  ;; The ledger refuses a choice written as prose, and rightly — an essay can
  ;; only be answered by typing one back. The branches have to be options.
  (let [b (t/parked-blocker
           [{:disposition :park :title "the aggregate rounds twice"}
            {:disposition :fix :title "not this one"}]
           nil)]
    (is (= :blocker (:format b)))
    (is (str/includes? (:summary b) "the aggregate rounds twice"))
    (is (str/includes? (:summary b) "1 finding") "counts only what is parked")
    (is (= 2 (count (:options b))))
    (is (every? :consequence (:options b))
        "a gate answered on a name alone is how the wrong branch gets clicked")))

(deftest an-inherited-park-is-dated-at-the-gate
  ;; ws-20261017-2af6e4/1.0: a park's :because, frozen from the run that raised it,
  ;; reached the gate after the current verdict refuted its premise, read as current.
  (let [b (t/parked-blocker
           [{:disposition :park :title "parse rejects new rows" :inherited true
             :because "parse already accepts row keys"
             :raised {:seq 71 :patch-hash "h1"} :moved true}
            {:disposition :park :title "this run's own" :because "the seam is open"}]
           nil)]
    (is (str/includes? (:summary b)
                       "**parse rejects new rows** _(raised by the run at entry 71; its layer has changed since)_ — parse already accepts row keys"))
    (is (str/includes? (:summary b) "**this run's own** — the seam is open")
        "a park this run raised is current, and carries no date")))

(deftest the-halt-validates-against-the-ledger
  ;; Written by an agent, so it goes through the same write boundary every other
  ;; typed event does — including the rule that rejects branches written as
  ;; prose, which is enforced after the schema and only on write.
  (let [b (t/parked-blocker [{:disposition :park :title "t"}] nil)]
    (is (= b (report/validate-event :blocker b)))))

(deftest with-no-verdict-the-gate-asks-and-recommends-nothing
  ;; A run with no design record to judge against has derived no answer, and a
  ;; flagged branch would be a recommendation nobody made.
  (let [b (t/parked-blocker [{:disposition :park :title "t"}] nil)]
    (is (not-any? :recommended? (:options b)))
    (is (str/includes? (:needs b) "Does the design stand?"))))

(deftest a-standing-verdict-that-names-a-repair-becomes-a-third-branch
  ;; The two original branches both discard the remedy: one declines findings the
  ;; verdict had already worked out how to fix, the other throws away a record it
  ;; had just found sound. Neither is what the run concluded.
  (let [b (t/parked-blocker [{:disposition :park :title "socket ownership"
                             :because "fork the scope before opening the socket"}]
                            {:verdict :strained
                             :needs "re-run the replay before landing"})
        third (last (:options b))]
    (is (= 3 (count (:options b))))
    (is (= "fork the scope before opening the socket" (:summary third))
        "the remedy travels verbatim — option-input replays a chosen branch's summary
         to the agent, so this is how the repair survives the click")
    (is (true? (:recommended? third)))
    (is (not-any? :recommended? (butlast (:options b)))
        "one branch carries the verdict's answer, not several")
    (is (str/includes? (:summary b) "strained")
        "the gate states the answer it holds instead of asking the question again")
    (is (= b (report/validate-event :blocker b))
        "a three-branch halt is still a halt the ledger will take")))

(deftest a-verdict-that-invalidates-recommends-superseding-and-adds-no-branch
  ;; :invalidated and :standing-challenged put the record itself in question, so
  ;; a repair inside the existing design is not on offer however specific the
  ;; verdict's :needs is — offering it would be the gate contradicting the
  ;; judgment it is carrying.
  (let [b (t/parked-blocker [{:disposition :park :title "t"}]
                            {:verdict :invalidated :needs "the boundary has to move"})]
    (is (= 2 (count (:options b))))
    (is (true? (:recommended? (second (:options b)))))
    (is (nil? (:recommended? (first (:options b)))))))

(deftest a-standing-verdict-naming-no-repair-recommends-declining
  (let [b (t/parked-blocker [{:disposition :park :title "t"}] {:verdict :sound})]
    (is (= 2 (count (:options b)))
        "there is no remedy to carry, so there is no third answer")
    (is (true? (:recommended? (first (:options b)))))))

(deftest the-gate-carries-the-wardens-reason-for-stopping
  ;; The title says which defect; only `because` says what is being decided. It
  ;; already reaches report.json and the :review entry, and both of those are
  ;; read by someone who went looking — this is the artifact that arrives.
  (let [b (t/parked-blocker
           [{:disposition :park
             :title "socket ownership"
             :because (str "a client-side gate cannot cover the interval between the "
                           "browser's decision and the handler's execution")}]
           nil)]
    (is (str/includes? (:summary b) "cannot cover the interval")
        "a human deciding whether the remedy is a patch or a boundary needs the
         reason, and the gate is the only place they are shown")
    (is (= b (report/validate-event :blocker b)))))

(deftest a-park-with-no-reason-still-names-the-finding
  ;; `park` requires no `because` in the vocabulary, so a warden may omit it. The
  ;; gate degrades to what it had before rather than rendering a dangling dash.
  (let [b (t/parked-blocker [{:disposition :park :title "socket ownership"}] nil)]
    (is (str/includes? (:summary b) "socket ownership"))
    (is (not (str/includes? (:summary b) "—")))))

(deftest a-recurrence-park-is-not-asked-as-a-design-question
  ;; Ground (b): the warden set same_as, which the vocabulary says needs no design
  ;; record at all. Asking whether the design stands is how the gate offered to
  ;; supersede a record the run's own report listed as missing.
  (let [b (t/parked-blocker
           [{:disposition :park :title "start races the socket" :same-as "aeee857f" :attempts 2
             :because "two repairs each narrowed the window and left a smaller one"}]
           nil)]
    (is (not (str/includes? (:summary b) "design")))
    (is (str/includes? (:summary b) "came back after two repairs")
        "the question a recurrence park asks is whether the remedy is a decision,
         and the human has to be able to tell which question they answered")
    (is (not-any? #(str/includes? (:summary %) "Supersede") (:options b))
        "no branch may offer to supersede a record this run never had")
    (is (= 2 (count (:options b))))
    (is (= b (report/validate-event :blocker b)))))

(deftest a-recurrence-gate-counts-the-repairs-the-rows-carry
  ;; The gate said "two repairs have already come back" over a park whose one
  ;; repair had come back once. The count is the rows' own `:attempts`, so the
  ;; person is told what the run did rather than what the policy once assumed.
  (let [once (t/parked-blocker [{:disposition :park :title "t" :same-as "a1" :attempts 1}] nil)
        mixed (t/parked-blocker [{:disposition :park :title "t" :same-as "a1" :attempts 1}
                                 {:disposition :park :title "u" :same-as "b2" :attempts 3}]
                                nil)
        unread (t/parked-blocker [{:disposition :park :title "t" :same-as "a1" :handed true}] nil)]
    (is (str/includes? (:summary once) "came back after one repair,"))
    (is (str/includes? (:consequence (first (:options once))) "One repair already came back"))
    (is (not (re-find #"(?i)two repairs|third" (pr-str once))))
    (is (str/includes? (:summary mixed) "came back after up to three repairs"))
    (is (str/includes? (:summary unread) "came back after a repair,"))))

(deftest one-park-raised-against-an-invariant-keeps-the-design-question
  ;; The grounds are per finding and the gate is one artifact, so the ground has
  ;; to be decided over the whole set. A design question present anywhere in it
  ;; is the one no other branch can express, so it is the one that gets asked.
  (let [b (t/parked-blocker
           [{:disposition :park :title "start races the socket" :same-as "aeee857f" :attempts 2}
            {:disposition :park :title "the aggregate rounds twice"}]
           nil)]
    (is (str/includes? (:needs b) "Does the design stand?"))))

(deftest a-recurrence-gate-carries-a-verdicts-repair-as-the-third-branch
  ;; A repair the verdict names is the one move no attempt made, which is a
  ;; direct answer to "is the remedy another patch?" — and the two ground
  ;; branches can only say "try again" and "stop trying".
  (let [b (t/parked-blocker
           [{:disposition :park :title "start races the socket" :same-as "aeee857f" :attempts 2
             :because "let the server's start claim own transport liveness"}]
           {:verdict :strained :needs "run the full suite before landing"})
        third (last (:options b))]
    (is (= 3 (count (:options b))))
    (is (= "let the server's start claim own transport liveness" (:summary third))
        "option-input replays the branch verbatim, so this is how the remedy
         survives the click")
    (is (true? (:recommended? third)))))

(deftest a-recurrence-gate-flags-the-decision-branch-when-the-record-does-not-stand
  ;; The only reading of a design verdict that bears on a recurrence park: a
  ;; record that does not stand says the remedy is a decision. One that stands
  ;; says nothing about whether a third patch would hold, so nothing is flagged.
  (let [invalidated (t/parked-blocker
                     [{:disposition :park :title "t" :same-as "aeee857f" :attempts 2}]
                     {:verdict :invalidated :needs "the boundary has to move"})
        sound       (t/parked-blocker
                     [{:disposition :park :title "t" :same-as "aeee857f" :attempts 2}]
                     {:verdict :sound})]
    (is (true? (:recommended? (second (:options invalidated)))))
    (is (nil? (:recommended? (first (:options invalidated)))))
    (is (not-any? :recommended? (:options sound))
        "a verdict that answers a different question must not appear to have
         answered this one")))

(deftest a-run-outside-a-session-says-what-it-cannot-reach
  ;; It runs — and should — but without the cache, the ledger, the design record
  ;; and the stance. It skips nothing, judges against no invariants, writes no
  ;; entry, and reports exactly as a complete run does.
  (with-redefs [stages/project+ws-from-cwd (fn [_] nil)
                stages/session-repl (fn [_] {:none "this worktree is no live nido session's"})]
    (let [c (t/run-context "/tmp/somewhere")]
      (is (empty? (:has c)))
      (is (= #{"workstream ledger" "convergence cache" "design record" "project stance"
               "session nREPL"}
             (set (:missing c))))
      (is (= {:none "this worktree is no live nido session's"} (:repl c))
          "the one answer fixers and the verdict judge are given, recorded on the target")))
  (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                stages/discover-design-record (fn [_] {:shape "s"})
                stages/read-stance (fn [_] "a stance")
                stages/session-repl (fn [_] {:port 4242})]
    (let [c (t/run-context "/w")]
      (is (empty? (:missing c)))
      (is (= {:port 4242} (:repl c))))))

(deftest a-missing-session-nrepl-is-its-own-line
  ;; It costs only the tests, not the ledger or the design, so it is not read as a design-less run.
  (let [l (@#'t/missing-line {:missing ["session nREPL"] :repl {:none "the session is down"}})]
    (is (str/includes? l "no session nREPL — the session is down"))
    (is (not (str/includes? l "design-less")))))

(deftest the-report-records-what-the-run-could-reach
  ;; A thin run and a full one produced indistinguishable reports, and only the
  ;; second was worth trusting.
  (let [r (rreport/init {:run-id "r" :cwd "/w" :base "main" :started-at "t0"
                         :context {:has [] :missing ["design record"]}})]
    (is (= {:has [] :missing ["design record"]} (get-in r [:target :context]))))
  (is (not (contains? (:target (rreport/init {:run-id "r" :cwd "/w" :base "main"
                                              :started-at "t0"}))
                      :context))
      "absent rather than empty when nothing was asked"))

;; ── The design verdict, and where it is recorded ────────────────────────────

(def ^:private a-design {:seq 3 :invariants ["a total is rounded exactly once"]})

(def ^:private a-verdict
  {:format :design-verdict :verdict :strained :round 1 :design-seq 3
   :reason "one seam is under pressure"
   :needs "amend the invariant's wording"})

(deftest a-verdict-the-ledger-refuses-is-still-returned-for-the-report
  ;; The failure this exists to prevent: the pass ran for four minutes, produced
  ;; the run's most informative artifact, and the ledger's write contract refused
  ;; it — leaving one stderr line and no record on any channel.
  (with-redefs [stages/discover-design-record (fn [_] a-design)
                verdict/run! (fn [_] a-verdict)
                lifecycle/session-from-cwd (fn [_] {:project "nido" :session "s1"})
                ws/of-session (fn [_ _] "ws-1")
                ws/append-entry! (fn [& _]
                                   (throw (ex-info "Invalid event report"
                                                   {:explain {:errors [{:in [:needs]
                                                                        :type :malli.core/extra-key}]}})))]
    (let [outcome (t/append-design-verdict! "/w" {:status :converged :findings [{:title "x"}]}
                                            {} {:run-id "r"})]
      (is (= :answered (:outcome outcome)))
      (is (= :refused (:ledger outcome)))
      (is (= a-verdict (:verdict outcome)) "the verdict itself survives the refusal")
      (is (str/includes? (:because outcome) "[:needs]")
          "the refusal names the key the write contract would not take")
      (is (str/includes? (:because outcome) "extra-key")))))

(deftest a-verdict-outside-a-workstream-is-still-returned-for-the-report
  (with-redefs [stages/discover-design-record (fn [_] a-design)
                verdict/run! (fn [_] a-verdict)
                lifecycle/session-from-cwd (fn [_] nil)]
    (let [outcome (t/append-design-verdict! "/w" {:status :converged :findings [{:title "x"}]}
                                            {} {:run-id "r"})]
      (is (= :no-workstream (:ledger outcome)))
      (is (= a-verdict (:verdict outcome))
          "a review with no ledger to write to still has a run dir to write to"))))

(deftest a-pass-that-produced-no-verdict-says-so-rather-than-nothing
  (with-redefs [stages/discover-design-record (fn [_] a-design)
                verdict/run! (fn [_] nil)]
    (let [outcome (t/append-design-verdict! "/w" {:status :converged :findings [{:title "x"}]}
                                            {} {:run-id "r"})]
      (is (= :no-answer (:outcome outcome))
          "the budget was spent; a run has to be able to tell that from a pass that never started")
      (is (nil? (:verdict outcome))))))

(deftest a-verdict-pass-the-agent-could-not-run-says-why
  ;; review-353302b7 recorded a rate-limited launch as `:no-answer — the pass ran and its answer
  ;; carried no verdict`; the 429 was in agent.log and nowhere a reader looks.
  (with-redefs [stages/discover-design-record (fn [_] a-design)
                verdict/run! (fn [_] {:outcome :launch-failed :because "API Error: 529 overloaded"})]
    (let [outcome (t/append-design-verdict! "/w" {:status :converged :findings [{:title "x"}]}
                                            {} {:run-id "r"})]
      (is (= {:outcome :launch-failed :because "API Error: 529 overloaded"} outcome)
          "the launch's own words, and no ledger offered a verdict nobody reached"))))

(deftest a-run-ended-on-the-usage-limit-spends-no-design-verdict
  ;; Both usage-limited runs went on to launch the verdict pass into the same exhausted account.
  (let [ran (atom false)]
    (with-redefs [stages/discover-design-record (fn [_] a-design)
                  verdict/run! (fn [_] (reset! ran true) a-verdict)]
      (let [outcome (t/append-design-verdict!
                     "/w" {:status :usage-limited :findings [{:title "x"}]
                           :usage-limit {:agent "warden" :resets-at "2026-10-11T06:00:00Z"}}
                     {} {:run-id "r"})]
        (is (false? @ran))
        (is (= :skipped (:outcome outcome)))
        (is (str/includes? (:because outcome) "resets 2026-10-11T06:00:00Z"))))))

(deftest a-design-naming-none-of-the-stack-spends-no-design-verdict
  ;; Judged against another story's record, every invariant holds over files it
  ;; never mentions: the pass came back :sound four runs running on such a
  ;; stack. The run has already named the mismatch as standing; a vacuous
  ;; verdict beside it would contradict it.
  (let [ran (atom false)]
    (with-redefs [stages/discover-design-record (fn [_] a-design)
                  verdict/run! (fn [_] (reset! ran true) a-verdict)]
      (let [outcome (t/append-design-verdict!
                     "/w" {:status :converged :findings [{:title "x"}]
                           :off-yardstick {:what "names none of it"}}
                     {} {:run-id "r"})]
        (is (false? @ran) "no agent is spent judging a record against work it does not describe")
        (is (= :skipped (:outcome outcome)))
        (is (str/includes? (:because outcome) "yardstick"))))))

(deftest a-tree-holding-conflict-markers-spends-no-design-verdict
  ;; The pass gives an agent tools and points it at the working copy, so
  ;; committed markers arrive as source and the design is judged against text jj
  ;; wrote. It ran on such a branch once and came out clean only because of
  ;; which files had happened to conflict.
  (let [ran (atom false)]
    (with-redefs [stages/discover-design-record (fn [_] a-design)
                  layers/conflicted (fn [_ _] ["xlortuwzrtlu" "spxkmpurtnms"])
                  verdict/run! (fn [_] (reset! ran true) a-verdict)]
      (doseq [status [:fix-conflicted :stack-conflicted :converged]]
        (let [outcome (t/append-design-verdict! "/w" {:status status :findings []}
                                                {} {:run-id "r" :base "main"})]
          (is (= :skipped (:outcome outcome))
              (str "the tree decides and not the status: " status
                   " reads the same markers as any other status does"))
          (is (str/includes? (:because outcome) "xlortuwzrtlu")
              "the change ids are the only pointer at what to resolve, and a
               skipped pass is recorded nowhere but here")))
      (is (false? @ran) "no agent is launched against a tree nothing can parse"))))

(deftest a-readable-tree-still-gets-its-verdict
  ;; The gate is a probe and not a blanket refusal on a status that sounds
  ;; risky. This pass is the run's most valuable artifact and a legible tree
  ;; must not lose it.
  (with-redefs [stages/discover-design-record (fn [_] a-design)
                layers/conflicted (fn [_ _] [])
                verdict/run! (fn [_] a-verdict)
                lifecycle/session-from-cwd (fn [_] nil)]
    (is (= :answered (:outcome (t/append-design-verdict!
                                "/w" {:status :clean :findings [] :history []}
                                {} {:run-id "r" :base "main"})))
        "a clean review still has the design's invariants left to confirm")))

(deftest a-workspace-that-cannot-be-asked-reads-as-legible
  ;; `layers/conflicted` already takes a non-zero exit for [], so the only thing
  ;; left to throw is jj not running at all — and a branch with no jj holds none
  ;; of jj's markers. Refusing there would cost every plain-git project its
  ;; verdict to guard against a state it cannot be in.
  (with-redefs [stages/discover-design-record (fn [_] a-design)
                layers/conflicted (fn [_ _] (throw (java.io.IOException. "no such program: jj")))
                verdict/run! (fn [_] a-verdict)
                lifecycle/session-from-cwd (fn [_] nil)]
    (is (= :answered (:outcome (t/append-design-verdict!
                                "/w" {:status :clean :findings [] :history []}
                                {} {:run-id "r" :base "main"}))))))

(deftest with-no-design-record-the-pass-never-runs-and-records-nothing
  (let [ran (atom false)]
    (with-redefs [stages/discover-design-record (fn [_] nil)
                  verdict/run! (fn [_] (reset! ran true) a-verdict)]
      (is (nil? (t/append-design-verdict! "/w" {:status :converged :findings [{:title "x"}]}
                                          {} {:run-id "r"})))
      (is (false? @ran) "nothing to judge against, so nothing is spent"))))

(deftest the-loop-stream-carries-the-verdict-when-the-loop-ends
  ;; End to end: the claim is about the report the loop's stream is sealed with, not about a
  ;; return value.
  (with-redefs [rloop/run-loop (run-loop-writing-a-report :converged)
                stages/discover-design-record (fn [_] a-design)
                stages/project+ws-from-cwd (constantly [:nido "ws-1"])
                verdict/run! (fn [_] a-verdict)]
    (t/loop-cmd ":cwd" "/w")
    (let [[run-id] (first (records/loops :nido))
          report   (records/sealed-report :nido run-id)]
      (is (= "strained" (get-in report [:design-verdict :verdict :verdict]))
          "the sealed report is where the rest of the run's evidence lives, and now the verdict too")
      (is (some? (get-in report [:design-verdict :ledger]))
          "and it says where the verdict went"))))

(deftest the-design-verdict-is-recorded-before-the-halt-it-answers
  ;; Two failures ride on this order, and the ledger positions are the evidence
  ;; for both. The gate asks whether the design stands; written first, it asks a
  ;; question the run answers minutes later. And a :design-verdict places on the
  ;; :design stage — appended AFTER a halt it reads to pipeline/unanswered-blocker
  ;; as the work having moved on regardless, so the halt reached no gate at all.
  (let [kinds (atom [])]
    (with-redefs [rloop/run-loop (fn [cfg]
                                   (assoc ((run-loop-writing-a-report :escalated) cfg)
                                          :findings [{:disposition :park
                                                      :title "socket ownership"}]))
                  stages/discover-design-record (fn [_] a-design)
                  layers/conflicted (fn [_ _] [])
                  verdict/run! (fn [_] a-verdict)
                  lifecycle/session-from-cwd (fn [_] {:project "nido" :session "s1"})
                  ws/of-session (fn [_ _] "ws-1")
                  ws/append-entry! (fn [_ _ {:keys [kind]} _] (swap! kinds conj kind))]
      (t/loop-cmd ":cwd" "/w")
      (is (= [:review :design-verdict :blocker] @kinds)))))

(deftest a-row-the-verdict-answers-is-settled-before-the-entry-publishes-it
  ;; Two quiet rounds over a row whose layer had left the stack: no reviewer was
  ;; shown it, no warden ran, and the verdict found it repaired. The entry said
  ;; :unresolved and the gate asked a person to decide it, run after run.
  (let [row      {:id "12a4597f" :title "roster reads race the cut"
                  :where "students.clj:93" :layer "students-domain" :disposition :fix}
        answered (assoc a-verdict :verdict :sound
                        :inherited-answered [{:id "12a4597f" :evidence "students.clj:93-105"}])
        appended (atom [])]
    (with-redefs [rloop/run-loop (fn [cfg]
                                   (let [f (assoc ((run-loop-writing-a-report :unresolved) cfg)
                                                  :findings [] :history [{:findings []}]
                                                  :carry {:inherited-open [row]}
                                                  :unplaced [(stages/unplaced-standing row)])]
                                     (assoc f :owed (verdict/still-owed f))))
                  stages/discover-design-record (fn [_] a-design)
                  layers/conflicted (fn [_ _] [])
                  verdict/run! (fn [_] answered)
                  lifecycle/session-from-cwd (fn [_] {:project "nido" :session "s1"})
                  ws/of-session (fn [_ _] "ws-1")
                  ws/append-entry! (fn [_ _ {:keys [kind]} payload]
                                     (swap! appended conj [kind (clojure.edn/read-string payload)]))]
      (is (= :clean (t/loop-cmd ":cwd" "/w")) "the run's own answer is the settled one")
      (let [[[kind entry] & more] @appended]
        (is (= :review kind))
        (is (= :clean (:status entry))
            "the entry is what publishes the status, so it is written after the verdict")
        (is (empty? (:open entry)) "and what the next run inherits no longer holds the row")
        (is (nil? (:standing entry)) "nor names it as handed to nobody")
        (is (= [:design-verdict] (map first more))
            "no halt: there is nothing left for a person to decide")))))

;; ── An abort's own account ──────────────────────────────────────────────────
;;
;; The stop that most needs a human to act is the one that computed the facts
;; making it actionable and then dropped every one of them. Three destinations,
;; because a run dir is routinely reclaimed before anyone reads the workstream
;; and the terminal is the only reader for a round somebody ran themselves.

(defn- drifted-report
  "A folded report for a run that reshaped in an early round and drifted later —
   the shape the terminal line and the ledger entry both read."
  []
  {:target  {:base "main" :base-rev "deadbee"}
   :summary {:rounds 4 :fix-attempts 2}
   :rounds  [{:round 2
              :phases [{:phase "reshape"
                        :reshapes [{:handle "a65960a8" :title "the doc-ordering seam"
                                    :outcome "fold" :applied? true
                                    :lower "plan-stability-bench"
                                    :upper "plan-stability-doc"}
                                   {:handle "71b62ca9" :title "unreachable span"
                                    :outcome "span-has-holes"
                                    :because "the span skips two layers"}]}]}
             {:round 4 :phases [{:phase "reshape" :reshapes []}]}]})

(deftest a-drifted-run-names-both-revisions-on-the-terminal
  ;; The refusal is ABOUT a difference between two revisions, and the operator
  ;; was told only that there was one. Which revision moved is what separates a
  ;; rebase they did themselves from another session moving the tree, and it
  ;; decides whether re-running is the whole answer.
  (let [out (str/join "\n"
                      (t/outcome-lines {:status :workspace-drifted
                                        :drift {:reviewed-at "8f1c0a3d"
                                                :now "2b7e49c1"}}
                                       {:rounds []}
                                       "/runs/r/report.json"))]
    (is (str/includes? out "8f1c0a3d"))
    (is (str/includes? out "2b7e49c1"))))

(deftest an-unaskable-workspace-still-says-which-revision-was-reviewed
  ;; `resolve-rev` answers nil when jj cannot be run, and half the pair is worth
  ;; more than a line that omits both — the pinned revision is the one a reader
  ;; can go and look at.
  (let [out (str/join "\n"
                      (t/outcome-lines {:status :workspace-drifted
                                        :drift {:reviewed-at "8f1c0a3d" :now nil}}
                                       {:rounds []}
                                       "/runs/r/report.json"))]
    (is (str/includes? out "8f1c0a3d"))
    (is (str/includes? out "a revision jj would not name"))))

(deftest the-terminal-says-the-loop-reshaped-the-branch
  ;; A fold is the loop rewriting the code the operator is standing in, and it
  ;; reached report.json alone — a JSON file in a run dir nobody was told to
  ;; open. It is read off the REPORT because a context is rebuilt each round:
  ;; this fold happened in round 2 and the run ended in round 4.
  (let [out (str/join "\n"
                      (t/outcome-lines {:status :workspace-drifted}
                                       (drifted-report)
                                       "/runs/r/report.json"))]
    (is (str/includes? out "fold"))
    (is (str/includes? out "plan-stability-bench…plan-stability-doc"))
    (is (str/includes? out "round 2"))
    (is (not (str/includes? out "span-has-holes"))
        "a refused recut is a park and travels with the open findings; what is
         reported here is the branch having moved")))

(deftest a-drifted-run-names-the-layers-no-fixer-was-launched-for
  ;; Without them an abort's fix phase is indistinguishable from a round with no
  ;; work in it — same empty fix list, same silence — and this one was holding a
  ;; full plan when it stopped.
  (let [out (str/join "\n"
                      (t/outcome-lines {:status :workspace-drifted
                                        :drift {:reviewed-at "8f1c0a3d" :now "2b7e49c1"}
                                        :unattempted [{:layer "audio-start" :handed ["07f8a5ee"]}
                                                      {:layer "speech-contract" :handed ["1a476c0b"]}]}
                                       {:rounds []}
                                       "/runs/r/report.json"))]
    (is (str/includes? out "audio-start"))
    (is (str/includes? out "speech-contract"))))

(deftest a-drifted-run-reaches-the-ledger-with-both-revisions
  ;; The durable copy. report.json lives in a run dir that is routinely gone by
  ;; the time anyone opens the workstream, so an entry that carries only the
  ;; status leaves the two numbers nowhere at all.
  (let [ev (t/review-event {:status :workspace-drifted :history [] :findings []
                            :drift {:reviewed-at "8f1c0a3d" :now "2b7e49c1"}}
                           {:summary {:rounds 4 :fix-attempts 2}
                            :target {:base "main" :base-rev "deadbee"}})]
    (is (= {:reviewed-at "8f1c0a3d" :now "2b7e49c1"} (:drift ev)))
    (is (= ev (report/validate-event :review ev))
        "the ledger schema is closed and a refused append is swallowed to
         stderr, so an entry it will not take is an entry that never exists")
    (let [md (report/report->markdown (assoc ev :format :review-report))]
      (is (str/includes? md "8f1c0a3d"))
      (is (str/includes? md "2b7e49c1")))))

(def ^:private stale-drift
  "A drift stop on a working copy jj refused as stale, in a round that could
   not pin the revision its reviewers read — the shape with the least in it."
  {:now nil :stale? true
   :recover (str "jj refuses this working copy as stale: another operation rewrote"
                 " its commit without updating its files. Run `jj workspace"
                 " update-stale` before anything else. The fixer on middle had not"
                 " committed its edits; they are in /runs/r/fix-middle-round-1.patch.")})

(deftest a-stale-stop-tells-the-terminal-what-to-run-before-the-re-run
  ;; The remedy line says re-run, and on a stale copy the re-run cannot start:
  ;; every jj command fails until the update has run. The patch is the only copy
  ;; of a fixer's uncommitted edits, and the run dir holding it is reclaimed.
  (let [out (t/outcome-lines {:status :workspace-drifted :drift stale-drift}
                             {:rounds []} "/runs/r/report.json")
        at  #(first (keep-indexed (fn [i l] (when (str/includes? l %) i)) out))]
    (is (at "jj workspace update-stale"))
    (is (at "/runs/r/fix-middle-round-1.patch"))
    (is (< (at "update-stale") (at "→ "))
        "said before the remedy line, since it has to be done before it")
    (is (not (some #(str/includes? % "reviewed at") out))
        "no pinned revision, and no line pretending there was one")))

(deftest a-stale-stop-reaches-the-ledger-with-its-recovery
  (let [ev (t/review-event {:status :workspace-drifted :history [] :findings []
                            :drift stale-drift}
                           {:summary {:rounds 1 :fix-attempts 3}
                            :target {:base "main" :base-rev "deadbee"}})]
    (is (= stale-drift (:drift ev)))
    (is (= ev (report/validate-event :review ev))
        "a closed schema that refused the new keys would swallow the entry whole,
         and with it the one sentence saying what to run")
    (let [md (report/report->markdown (assoc ev :format :review-report))]
      (is (str/includes? md "jj workspace update-stale"))
      (is (str/includes? md "/runs/r/fix-middle-round-1.patch"))
      (is (not (str/includes? md "reviewed at "))))))

(deftest the-ledger-entry-says-the-loop-reshaped-the-stack
  ;; A run that squashed two layers together reported `0 fixed` and said nothing
  ;; about the rewrite. Whoever picks the branch up next is reading a stack the
  ;; loop reshaped, which no count on the entry can tell them.
  (let [ev (t/review-event {:status :workspace-drifted :history [] :findings []}
                           (drifted-report))
        [r] (:reshaped ev)]
    (is (= 1 (count (:reshaped ev))) "the refused recut is a park, not a rewrite")
    (is (= "fold" (:outcome r)))
    (is (= 2 (:round r)) "which round rewrote the stack, since the ids below moved with it")
    (is (= "plan-stability-bench" (:lower r)))
    (is (= ev (report/validate-event :review ev)))
    (is (str/includes? (report/report->markdown (assoc ev :format :review-report))
                       "plan-stability-doc"))))

;; ---- what a claimant is told about the runs that died on the tree ---------

(def ^:private a-dead-fixer
  {:run-id "review-3876f59b" :report-path "/runs/review-3876f59b/report.json"
   :in-flight {:round 1 :phase "fix"}})

(deftest a-run-that-died-reading-the-tree-is-reported-and-not-refused
  ;; Its reviewers mutated nothing, so the branch is exactly what they found.
  ;; It is still said out loud: the analysis it just queued appears on nido's
  ;; board, and a reader who was not told reads it as invented work.
  (let [o {:settled [{:run-id "review-f00636e7" :report-path "/runs/r/report.json"
                      :in-flight {:round 1 :phase "review"}
                      :report {:status "orphaned"}
                      :recorded {:ledger :appended :ws-id "ws-9"}}]
           :writing [] :proceed? true}
        out (str/join "\n" (t/orphans-settled-lines o))]
    (is (str/includes? out "review-f00636e7"))
    (is (str/includes? out "died — no nido code saw it end")
        "an accident is labelled one, and only one")
    (is (str/includes? out "round 1's review phase"))
    (is (str/includes? out "on ws-9") "what it was holding is somewhere a reader can go")
    (is (empty? (t/orphans-refusal-lines o)))))

(deftest a-run-that-died-is-told-with-the-process-that-hosted-it
  (let [out (str/join "\n" (t/orphans-settled-lines
                            {:settled [{:run-id "review-1" :report-path "/r"
                                        :in-flight {:round 3 :phase "fix"}
                                        :report {:status "orphaned"
                                                 :host {:pid 412 :parent-pid 400
                                                        :parent-command "claude"
                                                        :core {:run "ws-1" :turn "t-2"}}}}]}))]
    (is (str/includes? out "its process was pid 412 (under claude, pid 400), core run ws-1 turn t-2"))))

(deftest a-run-a-person-stopped-is-not-told-as-a-crash
  (let [out (str/join "\n" (t/orphans-settled-lines
                            {:settled [{:run-id "review-1" :report-path "/r"
                                        :report {:status "interrupted"
                                                 :reason {:interrupted {:round 2 :phase "review"}}}}]}))]
    (is (str/includes? out "was stopped by a person"))
    (is (str/includes? out "round 2's review phase"))))

(deftest nothing-is-said-when-nothing-died
  (is (empty? (t/orphans-settled-lines {:settled [] :writing [] :proceed? true})))
  (is (empty? (t/orphans-refusal-lines {:settled [] :writing []}))))

(deftest a-run-that-died-repairing-the-branch-says-what-the-branch-now-is
  ;; Described from its run dir, never from what such a stop usually does: the
  ;; old refusal said the fixers outlived the loop and landed their work, of a
  ;; run whose only fixer died with it having written nothing.
  (let [o   (assoc a-dead-fixer
                   :report {:run-id "review-3876f59b" :status "interrupted"}
                   :entry {:fix-attempts 2
                           :stopped {:round 1 :phase "fix"
                                     :fixing {:layer "gate-is-read" :handed ["h4"] :op "op-77"}
                                     :landed [{:layer "units" :commit "c1" :handed ["h2"]}]}}
                   :wrote? true)
        out (str/join "\n" (t/orphans-refusal-lines {:settled [o] :writing []}))]
    (is (str/includes? out "refused:"))
    (is (str/includes? out "a person stopped it"))
    (is (str/includes? out "units (c1)") "the repair already in the branch, by layer")
    (is (str/includes? out "gate-is-read fixer, handed h4"))
    (is (str/includes? out "jj op restore op-77")
        "the one remedy the tree cannot suggest for itself")
    (is (not (str/includes? out "outlived")))
    (is (str/includes? out "Run this again")
        "the refusal fires once — its report has just been closed, so the next
         invocation reviews the branch as it now stands"))
  (testing "a fixer that only read is said to have written nothing"
    (let [o   (assoc a-dead-fixer :report {:status "orphaned"}
                     :entry {:fix-attempts 1 :stopped {:round 1 :phase "fix"
                                                       :fixing {:layer "a" :handed ["h"] :op "op"}}}
                     :wrote? false)
          out (str/join "\n" (t/orphans-refusal-lines {:settled [o] :writing []}))]
      (is (str/includes? out "it had only read"))
      (is (not (str/includes? out "jj op restore")))))
  (testing "a fixer that ran shell commands may have written, so the restore is offered"
    (let [o   (assoc a-dead-fixer :report {:status "orphaned"}
                     :entry {:fix-attempts 1 :stopped {:round 1 :phase "fix"
                                                       :fixing {:layer "a" :handed ["h"] :op "op-9"}}}
                     :wrote? :unknown)
          out (str/join "\n" (t/orphans-refusal-lines {:settled [o] :writing []}))]
      (is (str/includes? out "it ran shell commands, which may have written"))
      (is (str/includes? out "jj op restore op-9"))))
  (testing "a report with no account says what it cannot say"
    (let [o   (assoc a-dead-fixer :report {:status "orphaned"}
                     :entry {:fix-attempts nil :stopped {:round 1 :phase "fix"}})
          out (str/join "\n" (t/orphans-refusal-lines {:settled [o] :writing []}))]
      (is (str/includes? out "is unknown")))))

(deftest an-orphan-still-being-written-to-asks-for-something-different
  ;; Not history: the fixers outlived the loop and nothing is supervising them.
  ;; Telling this reader to run it again would hand them the tree mid-edit,
  ;; which is the failure the whole check exists for.
  (let [out (str/join "\n" (t/orphans-refusal-lines
                            {:settled [] :writing [a-dead-fixer]}))]
    (is (str/includes? out "still running"))
    (is (str/includes? out "review-3876f59b"))
    (is (str/includes? out "wait for them to finish, or end them"))
    (is (not (str/includes? out "as it now stands"))
        "the branch is not going to stand still")))

;; ── the yardstick gate ──────────────────────────────────────────────────────

(deftest a-workstream-with-no-design-record-is-refused-before-anything-is-spent
  ;; The loop judges an implementation against the design it committed to. With
  ;; no record the warden is told the opposite of what the loop is for — "do NOT
  ;; park anything for contradicting an invariant" — so the one clause that keeps
  ;; a design question away from a fixer cannot fire. Measured before this
  ;; refused: 36 of 108 reviewed workstreams held a record, and of the findings a
  ;; reviewer marked `structural` with no composition kind to route them, 10 of
  ;; 13 went to a fixer and none was ever parked.
  (let [ran (atom false)]
    (with-redefs [t/no-yardstick (constantly {:reason :no-design-record :lines ["nope"]})
                  rloop/run-loop (fn [_] (reset! ran true) {:status :converged :history []})]
      (let [out (with-out-str
                  (binding [*err* *out*]
                    (is (= :no-design-record (t/loop-cmd ":cwd" "/w")))))]
        (is (false? @ran) "no reviewer is launched")
        (is (str/includes? out "nope") "the refusal says why, on stderr")))
    (is (empty? (queued-envelopes))
        "and nothing is queued for analysis — there is no run to analyse")))

(deftest a-refused-run-leaves-no-run-directory
  ;; The refusal is taken before the run id, the report and the activity claim.
  ;; One taken after them leaves a run dir and a claim for a review nobody
  ;; performed, and `reconcile/orphans` then has to tell that from a run that
  ;; died mid-flight.
  (with-redefs [t/no-yardstick (constantly {:reason :no-workstream :lines []})]
    (t/loop-cmd ":cwd" "/w")
    (is (empty? (filter #(str/starts-with? (str (fs/file-name %)) "review-")
                        (fs/list-dir (cstate/runs-dir))))
        "nothing on disk names a run that never started")))

(deftest a-refusal-exits-non-zero
  ;; A driver reads the exit code to decide whether the stage it asked for
  ;; happened. For these two it did not, and no report was written for it to
  ;; find that out from.
  (is (= 1 (t/exit-code :no-design-record)))
  (is (= 1 (t/exit-code :no-workstream)))
  (is (= 0 (t/exit-code :converged)) "an ordinary outcome is still a success"))

(def ^:private activated-ws
  "A workstream whose ledger holds the :activated grant — one that runs nido's recipe."
  (constantly {:id "ws-1" :entries [{:kind :activated :seq 1}]}))

(deftest the-gate-names-the-stage-the-ledger-says-is-due
  ;; Guessing the remedy would tell a workstream that never got a baseline to go
  ;; and write a design. The ledger already knows which stage it is owed.
  (with-redefs [stages/project+ws-from-cwd (constantly [:p "ws-1"])
                stages/discover-design-record (constantly nil)
                stages/delivered-design (constantly nil)
                ws/read-ws activated-ws
                pipeline/of (constantly {:next {:stage :write-baseline}})]
    (let [{:keys [reason lines]} (gate "/w")]
      (is (= :no-design-record reason))
      (is (some #(str/includes? % "owed write-baseline") lines))))
  (with-redefs [stages/project+ws-from-cwd (constantly [:p "ws-1"])
                stages/discover-design-record (constantly nil)
                stages/delivered-design (constantly nil)
                ws/read-ws activated-ws
                pipeline/of (constantly {:next nil})]
    (is (some #(str/includes? % "Write the design record first")
              (:lines (gate "/w")))
        "a workstream owed nothing still gets an actionable line")))

(deftest a-plain-workstream-with-no-design-record-is-reviewed-design-less
  ;; A plain workstream owes no design, so there is nothing to refuse it for: the review
  ;; runs, parks what the design would have settled, and says on its entry that it held none.
  (with-redefs [stages/project+ws-from-cwd (constantly [:p "ws-1"])
                stages/discover-design-record (constantly nil)
                stages/delivered-design (constantly nil)
                ws/read-ws (constantly {:id "ws-1" :entries [{:kind :scratch :seq 1}]})
                pipeline/of (fn [& _] (throw (ex-info "not asked" {})))]
    (is (nil? (gate "/w")) "not refused, and no stage is asked after"))
  (with-redefs [stages/project+ws-from-cwd (constantly [:p "ws-1"])
                stages/discover-design-record (constantly nil)
                stages/delivered-design (constantly {:seq 45 :shape "x"})
                ws/read-ws (constantly {:id "ws-1" :entries []})]
    (is (= :design-delivered (:reason (gate "/w")))
        "a landed design is still refused: its entry would have a design to cite and none judged")))

(deftest a-design-less-run-says-so-on-its-review-entry
  ;; The absence of `:design` is also what every entry written before the citation shows, so
  ;; a design-less run says `:yardstick :none` rather than leaving it to be inferred.
  (let [appended (atom [])]
    (with-redefs [lifecycle/session-from-cwd (fn [_] {:project "nido" :session "s1"})
                  ws/of-session (fn [_ _] "ws-1")
                  ws/read-ws (fn [_ _] {:id "ws-1" :entries []})
                  ws/append-entry! (fn [_ _ _ content] (swap! appended conj content) "/path")]
      (is (= {:ledger :appended :ws-id "ws-1"}
             (t/append-review-entry! "/w" {:status :converged :findings []}
                                     {:summary {:rounds 1 :fix-attempts 0}
                                      :target {:base "main" :base-rev "abc"}})))
      (let [ev (clojure.edn/read-string (first @appended))]
        (is (= :none (:yardstick ev)))
        (is (nil? (m/explain report/ReviewReport ev)) "the ledger's closed schema admits it"))
      (t/append-review-entry! "/w" {:status :converged :findings [] :design {:seq 3}}
                              {:summary {:rounds 1 :fix-attempts 0}
                               :target {:base "main" :base-rev "abc"}})
      (is (not (contains? (clojure.edn/read-string (second @appended)) :yardstick))
          "a run that judged under a design cites it and claims no other yardstick"))))

(deftest the-start-line-says-what-a-design-less-run-gives-up
  (is (nil? (@#'t/missing-line {:missing []})))
  (is (str/includes? (@#'t/missing-line {:missing ["design record"]}) "structural finding is parked")
      "inside a workstream only the design is lost — the cache and the entry are not")
  (is (str/includes? (@#'t/missing-line {:missing ["workstream ledger" "convergence cache"
                                                "design record" "project stance"]})
                     "cannot skip converged layers")))

(deftest a-workstream-whose-design-has-landed-is-refused-as-holding-none
  ;; Four runs of unrelated explore work were judged against a DataPrivacy
  ;; design that had merged entries earlier, and each verdict came back :sound
  ;; with six data-privacy invariants "held" over files they never mention.
  (with-redefs [stages/project+ws-from-cwd (constantly [:p "ws-1"])
                stages/discover-design-record (constantly nil)
                stages/delivered-design (constantly {:seq 45 :shape "x"})
                pipeline/of (fn [& _] (throw (ex-info "not asked" {})))]
    (let [{:keys [reason lines]} (gate "/w")]
      (is (= :design-delivered reason)
          "a landed design is its own ground: the remedy is new work's design, not the stage the ledger owes")
      (is (some #(str/includes? % "entry 45") lines) "the refusal names the record it declined")))
  (is (= 1 (t/exit-code :design-delivered)) "a refused run produced no review"))

(deftest a-workstream-holding-a-design-record-is-not-refused
  (with-redefs [stages/project+ws-from-cwd (constantly [:p "ws-1"])
                stages/discover-design-record (constantly {:seq 3 :shape "x"})]
    (is (nil? (gate "/w")))))

(deftest a-cwd-belonging-to-no-workstream-is-refused-with-its-own-remedy
  ;; A different ground from a missing record, because there is nowhere for one
  ;; to live — so the answer is to review from a session worktree, not to go and
  ;; write a design somewhere.
  (with-redefs [stages/project+ws-from-cwd (constantly nil)]
    (let [{:keys [reason lines]} (gate "/w")]
      (is (= :no-workstream reason))
      (is (some #(str/includes? % "session worktree") lines)))))

(deftest a-run-is-judged-by-its-projects-reviewer-unless-it-names-one
  (let [reviewer-of #'t/reviewer-of]
    (with-redefs [lifecycle/session-from-cwd (fn [_] {:project "brian" :session "s1"})
                  config/read-projects (fn [] {"brian" {:reviewer :claude}
                                               "nido"  {}})]
      (is (= :claude (reviewer-of "/w" nil)) "the :reviewer of the project the cwd is a session of")
      (is (= :codex (reviewer-of "/w" "codex")) "a run's own :reviewer overrides it"))
    (with-redefs [lifecycle/session-from-cwd (fn [_] nil)
                  config/read-projects (fn [] {"brian" {:reviewer :claude}})]
      (is (= :codex (reviewer-of "/tmp/elsewhere" nil))
          "outside a session there is no project to ask"))))

;; ── What record runs did, read back off the ledger ───────────────────────────

(deftest a-design-runs-figures-take-in-its-resurvey-by-the-run-it-names
  (let [entries {:design-decision [{:format :design-decision :run-id "d1" :seq 3
                                    :checks [{:check :stratified :status :broken :note "n"}]}
                                   {:format :design-decision :run-id "d2" :seq 9
                                    :checks [{:check :goal-served :status :broken :note "n"}]}]
                 :baseline-review [{:format :baseline-review :run-id "d1-resurvey-1" :within-run "d1"
                                    :verdict :insufficient :seq 4
                                    :findings [{:blocks :stratified :cites ["a"] :claim "c" :needs "n"}]}
                                   {:format :baseline-review :verdict :sufficient :seq 1}]}]
    (with-redefs [ws/list-ids    (constantly ["ws-1"])
                  ws/entries-of  (fn [_ _ kind] (get entries kind))]
      (let [one (read-string (with-out-str (t/figures-cmd* {:project "nido" :run-id "d1"})))]
        (is (= 1 (:decisions one)))
        (is (= 1 (:reviews one)) "the re-survey's review is read as the design run's, by the run it names")
        (is (= {:broken 1 :alone 1 :at-end true} (get-in one [:derivations :stratified]))))
      (let [all (read-string (with-out-str (t/figures-cmd* {:project "nido"})))]
        (is (= 2 (:runs all)) "a review naming no run is attributed to none")
        (is (= {:runs 1 :rounds 1 :alone 1 :at-end 1 :derived 1 :held 0 :underivable 0}
               (get-in all [:checks :goal-served])))))))

(deftest a-check-that-only-held-sums-to-no-broken-run
  (let [entries {:design-decision [{:format :design-decision :run-id "d1" :seq 3
                                    :checks [{:check :stratified :status :held :note "n"}]
                                    :findings [{:claim-id "c1"}]
                                    :judged-by {:reviewer :claude :instead-of :codex}}
                                   {:format :design-decision :run-id "d2" :seq 9
                                    :checks [{:check :stratified :status :held :note "n"}]
                                    :findings [{:claim-id "c1"}]}]
                 :baseline-review [{:format :baseline-review :run-id "b1" :verdict :falsified :seq 4
                                    :findings [{:cites ["a"] :claim "c" :claim-id "one-gate"}]}]}]
    (with-redefs [ws/list-ids    (constantly ["ws-1"])
                  ws/entries-of  (fn [_ _ kind] (get entries kind))]
      (let [all (read-string (with-out-str (t/figures-cmd* {:project "nido"})))]
        (is (= {:runs 0 :rounds 0 :alone 0 :at-end 0 :derived 2 :held 2 :underivable 0}
               (get-in all [:checks :stratified]))
            ":runs counts runs a check was broken in; a held check says so under :held")
        (is (= {:runs 2 :rounds 2 :alone 2 :at-end 2} (get-in all [:claims "c1"]))
            "a claim refuted with no check broken is visible in the project-wide view")
        (is (= {"one-gate" 1} (:falsified all)) "a refuted baseline claim was dropped from the roll-up")
        (is (= {"claude for codex" 1} (:judged-by all)))))))

(deftest the-subjects-still-unchecked-sum-to-the-runs-that-ended-without-a-ruling-on-them
  (let [u (fn [run n & ids] {:format :baseline-review :run-id run :verdict :sufficient :seq n
                             :unchecked (mapv #(hash-map :id % :reason "r") ids)})
        entries {:design-decision []
                 :baseline-review [(u "b1" 1 "rows-span") (u "b1" 2 "rows-span")
                                   (u "b2" 3 "rows-span" "tools-unused")
                                   (assoc (u "b2" 4) :confirmed ["tools-unused"])]}]
    (with-redefs [ws/list-ids   (constantly ["ws-1"])
                  ws/entries-of (fn [_ _ kind] (get entries kind))]
      (let [all (read-string (with-out-str (t/figures-cmd* {:project "nido"})))]
        (is (= {"rows-span" 3 "tools-unused" 1} (:unchecked all)))
        (is (= {"rows-span" 2} (:still-unchecked all))
            "a subject that comes back unruled run after run is visible as such across runs")))))

(deftest a-runs-still-unchecked-is-held-to-the-record-it-ended-on
  ;; impl-br-6770: two observations an amendment dropped in R1 were listed as still unchecked at the
  ;; end of an eight-round run.
  (let [entries {:design-decision [{:format :design-decision :run-id "d1" :seq 5 :design-seq 3 :checks []
                                    :unchecked [{:id "dropped" :reason "r"} {:id "kept" :reason "r"}]}]
                 :baseline-review []}
        read-at (atom [])]
    (with-redefs [ws/list-ids     (constantly ["ws-1"])
                  ws/entries-of   (fn [_ _ kind] (get entries kind))
                  ws/entry-at-seq (fn [_ w n] (swap! read-at conj [w n])
                                    {:format :design :model {:claims [{:id "kept"}]}})]
      (let [all (read-string (with-out-str (t/figures-cmd* {:project "nido"})))]
        (is (= #{["ws-1" 3]} (set @read-at)) "the record read is the one the run's last decision judged")
        (is (= {"kept" 1} (:still-unchecked all))
            "a subject the final record no longer has is nobody's to rule on")))))

(deftest the-level-judges-readings-sum-across-runs
  (let [entries {:design-decision [{:format :design-decision :run-id "d1" :seq 3 :checks []
                                    :strata-read [{:stratum "s" :verdict :widens :reason "r"}]}
                                   {:format :design-decision :run-id "d2" :seq 9 :checks []
                                    :strata-read [{:stratum "s" :verdict :fits :reason "r"}]}]
                 :baseline-review []}]
    (with-redefs [ws/list-ids   (constantly ["ws-1"])
                  ws/entries-of (fn [_ _ kind] (get entries kind))]
      (is (= {"s" {:read 2 :fits 1 :widens 1 :misplaced 0 :not-a-level 0 :failed 0}}
             (:strata (read-string (with-out-str (t/figures-cmd* {:project "nido"})))))))))

(deftest a-claim-spent-at-runs-ends-sums-to-how-often-and-how-long
  (let [d (fn [run n spent] {:format :design-decision :run-id run :seq n :checks []
                             :spent spent})
        entries {:design-decision [(d "d1" 3 {"writers-order" 4}) (d "d2" 9 {"writers-order" 7})]
                 :baseline-review []}]
    (with-redefs [ws/list-ids   (constantly ["ws-1"])
                  ws/entries-of (fn [_ _ kind] (get entries kind))]
      (is (= {"writers-order" {:runs 2 :max 7}}
             (:spent (read-string (with-out-str (t/figures-cmd* {:project "nido"})))))
          "each run's count already spans the runs before it, so the longest is the figure, never a sum"))))

(deftest a-confirmations-trustworthiness-sums-across-runs-and-reaches-the-headline
  ;; Watched: confirmations of unchanged claims overturned by a later reading two times in three,
  ;; and the proceed that ended the run rested on the same kind of agreement — with nothing on the
  ;; terminal line to say so to the person weighing it.
  (let [r (fn [run n & {:as more}] (merge {:format :baseline-review :run-id run :seq n :baseline-seq 1
                                           :code-identity "t" :verdict :sufficient} more))
        no {:claim-id "a" :cites ["x"] :claim "no"}
        entries {:design-decision []
                 :baseline-review [(r "b1" 1 :confirmed ["a"] :judged-by {:reviewer "codex"}
                                      :checked-at {"a" ["a.clj:1"]})
                                   (r "b1" 2 :confirmed ["a"] :judged-by {:reviewer "claude"}
                                      :checked-at {"a" ["a.clj:1"]})
                                   (r "b1" 3 :findings [no] :verdict :falsified)
                                   (r "b2" 4 :confirmed ["a"]) (r "b2" 5 :confirmed ["a"])]}]
    (with-redefs [ws/list-ids     (constantly ["ws-1"])
                  ws/entries-of   (fn [_ _ kind] (get entries kind))
                  ws/entry-at-seq (fn [_ _ _] {:format :baseline :load-bearing [{:id "a" :property "p"}]})]
      (let [all (read-string (with-out-str (t/figures-cmd* {:project "nido"})))]
        (is (= #{"C,C,F" "C,C"} (set (str/split (get-in all [:readings "a"]) #" \| ")))
            "each run's reading sequence, side by side")
        (is (= {"a" [2]} (:refuted-after all)))
        (is (= {"a" 1} (:overturned all)))
        (is (= {"a" 1} (:overturned-unchanged all)) "the words it overturned were the ones first read")
        (is (= {"a" 1} (:would-settle-refuted all))
            "two independent confirmations had paired it before the refutation, summed across runs")
        (is (= {:flips 1 :pairs 3} (:flip-rate all))
            "the rate over every comparable reading of every run, not a mean of rates"))
      (is (= "flip rate 1/2" (#'t/flip-rate [:nido "ws-1"] "b1")) "one run's rate, as its terminal line says it")
      (is (nil? (#'t/flip-rate nil "b1")) "a run with no ledger has nothing to say"))))

(deftest clause-flips-and-repairs-sum-across-runs-and-reach-the-headline
  ;; Watched: a run's terminal line read flip rate 0/23 over a held clause its next round ruled
  ;; false, because both rounds refuted the subject — on different clauses.
  (let [r (fn [run n & {:as more}] (merge {:format :baseline-review :run-id run :seq n :baseline-seq 1
                                           :code-identity "t" :verdict :sufficient} more))
        cl (fn [ruling] {"a#2" {:ruling ruling :text "one profile."}})
        entries {:design-decision []
                 :baseline-review [(r "b1" 1 :clause-readings (cl :held)
                                      :overturns [{:id "a" :seq 0 :ws-id "w" :restated? true}])
                                   (r "b1" 2 :clause-readings (cl :false)
                                      :contradicts-held-clause [{:clause "a#2" :seq 1}])
                                   (r "b2" 3 :clause-readings (cl :held)
                                      :overturns [{:id "a" :seq 0 :ws-id "w" :restated? false}])
                                   (r "b2" 4 :clause-readings (cl :held))]}]
    (with-redefs [ws/list-ids     (constantly ["ws-1"])
                  ws/entries-of   (fn [_ _ kind] (get entries kind))
                  ws/entry-at-seq (fn [_ _ _] {:format :baseline :load-bearing [{:id "a" :property "p"}]})
                  ws/read-ws      (constantly {:entries [{:seq 9 :amended-by "b1"}]})
                  record/amendment-changed (constantly #{"a"})]
      (let [all (read-string (with-out-str (t/figures-cmd* {:project "nido"})))]
        (is (= {:flips 1 :pairs 2} (:clause-flip-rate all)) "summed over every run's comparable clause rulings")
        (is (= {"a#2" 1} (:contradicted-clauses all)))
        (is (= {{:held-by "unrecorded" :refuted-by "unrecorded"} {:contradicted-clauses 1 :clause-splits 1}}
               (:overturned-by all))
            "summed per pair of judges, an entry that kept no judge counted as such rather than dropped")
        (is (= [{"a" 1} {"a" 1}] [(:reversals all) (:repairs all)])
            "a repair confirmed and a reversal stay apart when the runs are summed"))
      (is (= "clause flips 1/1" (#'t/flip-rate [:nido "ws-1"] "b1"))
          "a run whose only repeated readings were of clauses still says how they went"))))

;; ---- one remainder, published once ---------------------------------------

(def ^:private owing-run
  "A run whose last round was quiet, holding a park from round 1 and an
   inherited park and :fix row nobody answered — the shape in which the entry,
   the headline and the gate used to disagree."
  {:status :unresolved
   :history [{:iter 1 :fixes [{:layer "core" :handed ["f1"]}]
              :findings [{:id "p1" :handle "p1" :title "who owns the socket"
                          :file "/w/a.clj" :line-start 3 :disposition :park}
                         {:id "f1" :handle "f1" :title "fixed" :file "/w/a.clj"
                          :line-start 9 :disposition :fix}]}]
   :findings []
   :carry {:inherited-open [{:id "ip" :title "Identity in Phase 1" :layer "core"
                             :disposition :park :inherited true}
                            {:id "if" :title "bound the body" :layer "core"
                             :where "/w/b.clj:4" :disposition :fix :handed true
                             :attempts 1}]}})

(deftest the-headline-the-entry-and-the-gate-count-one-remainder
  ;; Four analyses filed the same thing: the entry said 3 remaining · 2 parked,
  ;; the payload said 0 still open, and the gate listed only the final round's
  ;; parks — three writers, three derivations of one number.
  (let [report  {:summary {:rounds 2 :fix-attempts 1} :target {:base "main" :base-rev "x"}}
        entry   (t/review-event owing-run report)
        payload (analysis-payload-for owing-run report)
        blocker (t/parked-blocker (verdict/owed-rows owing-run) nil)]
    (is (= ["p1" "ip" "if"] (mapv :id (:open entry)))
        "the park from round 1 and both inherited rows; the repaired finding is not owed")
    (is (= [3 2] [(:findings-remaining entry) (:remaining-parked entry)]))
    (is (= [3 2] [(:findings-remaining payload) (:remaining-parked payload)])
        "the headline a person scans reads the same remainder as the entry they open")
    (is (str/includes? (:summary blocker) "2 findings")
        "the gate is raised over both parks, though the run's last round held neither")
    (is (str/includes? (:summary blocker) "Identity in Phase 1"))
    (is (nil? (:handed (last (:open entry))))
        "the last run's unread repair is not this run's claim to make")
    (is (= entry (report/validate-event :review entry)))))

(deftest a-recurrence-park-keeps-its-ground-through-the-ledger-rows
  ;; The gate is raised over `owed-rows`, not over the warden's rulings. Trimmed
  ;; without `:same-as`, every park reached it as a design question: a defect
  ;; the warden called back after a repair was put to a person as "does the
  ;; design stand?", with the design verdict's repair recommended.
  (let [run     {:status :unresolved
                 :history [{:iter 2
                            :findings [{:id "r2" :handle "f94e0553" :same-as "f94e0553"
                                        :prior-attempts 1
                                        :title "census omits the draft door"
                                        :disposition :park
                                        :because "recurrence (park ground b)"}]}]
                 :findings []}
        rows    (verdict/owed-rows run)
        blocker (t/parked-blocker rows {:verdict :sound})]
    (is (= ["f94e0553"] (mapv :same-as rows))
        "the ledger row is the only thing the gate and the next run read the mark from")
    (is (str/includes? (:summary blocker) "came back after one repair")
        "a park on recurrence asks whether the remedy is a decision")
    (is (not (str/includes? (:needs blocker) "Does the design stand?")))
    (is (= blocker (report/validate-event :blocker blocker))))
  (let [inherited {:status :unresolved :history [] :findings []
                   :carry {:inherited-open [{:id "ip" :title "t" :same-as "aeee857f" :attempts 1
                                             :disposition :park :inherited true}]}}
        blocker   (t/parked-blocker (verdict/owed-rows inherited) nil)]
    (is (str/includes? (:summary blocker) "came back after one repair")
        "a park carried to the next run is still the same recurrence")))

(deftest a-stop-over-a-remainder-the-round-does-not-hold-is-unresolved
  ;; A warden stop was judged from the stopping round's findings, so a run
  ;; holding a park from round 1 — or a row the last run left owed — ended
  ;; `converged` beside an entry listing it.
  (is (seq (verdict/still-owed owing-run)))
  (let [final (rloop/run-loop {:run-id "r" :finding-key :id
                               :pipeline [{:name :warden
                                           :run (fn [c] (assoc c
                                                               :findings []
                                                               :carry (:carry owing-run)
                                                               :control :stop))}]
                               :owed verdict/still-owed})]
    (is (= :unresolved (:status final)))
    (is (= ["ip" "if"] (mapv :id (:owed final)))
        "and the remainder the status was decided on rides on the terminal ctx,
         which is where the report reads why")))

;; ── A stopped run's answer, appended as written ─────────────────────────────

(defn- stopped-run!
  "A baseline run whose loop stream ended `status` in round 2 with its judge having read entry 4
   and its answer set aside at the returned path."
  [status]
  (let [run-id (str "baseline-loop-" (random-uuid))
        dir    (cstate/run-dir run-id)
        answer (str (fs/path dir "amend-round-2.edn"))
        k      (records/open-loop! :nido run-id {:ws "nido/ws-1" :kind :baseline-round})]
    (fs/create-dirs dir)
    (records/append-loop!
     k [{:kind :report-final
         :report {:status status :target {:cwd "/wt"}
                  :rounds [{:round 2
                            :phases [{:phase "judge" :judged-seq 4}
                                     {:phase "amend" :tree {:amendment {:path answer :state "record"}}}]}]}}])
    (records/end-loop! k (keyword status) "2026-01-01T00:00:00Z")
    [run-id answer]))

(defn- append-stopped
  "Run amend:append over `run-id` with the ledger's newest baseline at `latest`; what it appended
   and which loop it re-entered, with its exit code."
  [run-id latest]
  (let [appended (atom nil) entered (atom nil)]
    (with-redefs [stages/project+ws-from-cwd (fn [_] [:nido "ws-1"])
                  ws/entry-at-seq (fn [_ _ n] {:format :baseline :seq n})
                  ws/latest-entry (fn [_ _ _] {:format :baseline :seq latest})
                  record/append-stopped-answer! (fn [m] (reset! appended m)
                                                  {:record {:seq (inc latest)} :retreats []})
                  t/baseline-cmd* (fn [opts] (reset! entered opts) :sufficient)]
      (let [exit (with-out-str (t/amend-append-cmd* {:run run-id}))]
        {:appended @appended :entered @entered :out exit}))))

(deftest a-stopped-answer-is-appended-verbatim-and-the-round-runs-again
  ;; A correct amendment lost to the amend guard was re-typed by hand, reworded, and landed as a
  ;; baseline no round judged. The verb is the cheaper path, and it ends in a judge.
  (let [[run-id answer] (stopped-run! "amend-touched-code")
        {:keys [appended entered]} (append-stopped run-id 4)]
    (is (= answer (:answer appended)) "the answer file itself is what is appended")
    (is (= 4 (get-in appended [:prev :seq])) "as an amendment of the record the stopped round judged")
    (is (= 2 (:iter appended)))
    (is (= {:cwd "/wt" :seq 5 :caller "amend:append"} entered)
        "and the round re-enters on the entry it became, saying who started it")))

(deftest a-stopped-answer-is-not-appended-over-a-newer-record
  ;; The hand re-type is exactly the newer record: appending the answer after it would fork the
  ;; lineage with two records both correcting entry 4.
  (let [[run-id _] (stopped-run! "amend-touched-code")
        {:keys [appended entered out]} (append-stopped run-id 6)]
    (is (nil? appended) "nothing is appended")
    (is (nil? entered) "and no round runs")
    (is (str/includes? out "entry 6 is a newer baseline"))))

(deftest a-stopped-re-survey-is-read-off-the-design-review-it-ran-inside
  ;; A baseline re-survey inside a design review opens no stream: its report is its own records on
  ;; the review's stream, and it is a baseline run whatever its id's prefix says.
  (let [nested "design-loop-x-resurvey-1"
        read   (atom nil)
        report {:status "amend-touched-code" :target {:cwd "/wt"}
                :rounds [{:round 2
                          :phases [{:phase "judge" :judged-seq 4}
                                   {:phase "amend" :tree {:amendment {:path "/a.edn" :state "record"}}}]}]}]
    (with-redefs [config/read-projects (constantly {"nido" {}})
                  ws/list-ids          (fn [_] ["ws-1"])
                  ws/entries-of        (fn [_ _ fmt]
                                         (if (= fmt :baseline-review)
                                           [{:format :baseline-review :run-id nested :within-run "design-loop-x"}]
                                           []))
                  frontend/run-report  (fn [project ref] (reset! read [project ref]) report)]
      (let [{:keys [appended entered]} (append-stopped nested 4)]
        (is (= [:nido {:run-id nested :within-run "design-loop-x"}] @read)
            "read through the design review it ran inside")
        (is (= "/a.edn" (:answer appended)))
        (is (= :baseline (:kind appended)) "a baseline run, not the design its id is prefixed with")
        (is (= {:cwd "/wt" :seq 5 :caller "amend:append"} entered))))))

(deftest only-an-amend-touched-code-stop-sets-an-answer-aside
  (let [[run-id _] (stopped-run! "amend-invalid")
        {:keys [appended out]} (append-stopped run-id 4)]
    (is (nil? appended) "an answer the ledger refused would be refused again")
    (is (str/includes? out "not amend-touched-code"))))

(deftest the-diff-loop-dispatches-what-its-last-warden-ruled
  ;; Six analyses found a capped or escalated diff run ending with the last warden's `fix` ruling
  ;; never handed to a fixer, and a re-read round counted against the cap. Each seam is what
  ;; closes one of those; a config that stopped passing it would quietly go back.
  (let [seen (atom nil)]
    (with-redefs [rloop/run-loop (fn [cfg] (reset! seen cfg) {:status :converged :history []})]
      (with-out-str (t/loop-cmd ":cwd" "/w" ":max-iters" "3"))
      (is (true? (:repair-at-cap? @seen)) "a capped judgement is repaired before the run ends")
      (is (= stages/owed-reading (:owes-reading @seen)) "a second reading is not counted")
      (is (= stages/repair-before-escalate? (:repair-before-escalate? @seen))
          "an escalation's independent fixes are run beside it"))))

(deftest a-diff-cap-under-three-is-warned-about-at-launch
  ;; Two analyses watched a cap of 2 end :max-iters over a branch whose round-2 reading found a
  ;; defect round 1 had passed: the repair landed and nothing read it.
  (with-redefs [rloop/run-loop (fn [_] {:status :converged :history []})]
    (is (str/includes? (with-out-str (t/loop-cmd ":cwd" "/w" ":max-iters" "2")) "⚠ :max-iters 2"))
    (is (not (str/includes? (with-out-str (t/loop-cmd ":cwd" "/w" ":max-iters" "3")) "⚠ :max-iters")))
    (is (not (str/includes? (with-out-str (t/loop-cmd ":cwd" "/w")) "⚠ :max-iters"))
        "an uncapped run ends on its own merits and has nothing to be warned about")))

(deftest a-diff-cap-that-fell-on-owed-readings-names-them
  ;; A run ended :max-iters on a round with zero findings and every layer read quiet; the status
  ;; read as running out of time on open work.
  (let [out (str/join "\n" (t/outcome-lines {:status :owed-second-reading
                                             :owed-reading {:read-once ["domain-guard" nil]}}
                                            {:rounds []} "/runs/r/report.json"))]
    (is (str/includes? out "review-loop: owed-second-reading"))
    (is (str/includes? out "owed a second reading: domain-guard, the branch"))
    (is (str/includes? out "nothing to repair"))
    (is (not (str/includes? out "findings open")))))

(deftest a-ruling-no-fixer-received-is-named-on-the-terminal
  (let [out (str/join "\n" (t/outcome-lines {:status :escalated :iter 3
                                             :findings [{:id "x" :handle "14d31b83" :disposition :fix
                                                         :owner-layer "transport" :sweep true}]}
                                            {:rounds []} "/runs/r/report.json"))]
    (is (str/includes? out "ruled, never dispatched: 14d31b83 (transport, sweep)"))))

(deftest a-record-analysis-names-the-ledger-the-run-pinned
  ;; Seen live: a design run ended while its session restarted, and its analysis headline read
  ;; `Reviewed:  / ` — re-resolving the session from cwd at the end found nothing, so a run that had
  ;; appended to a workstream was reported as having reviewed none.
  (let [sent (atom nil)]
    (with-redefs [lifecycle/session-from-cwd (fn [_] nil)
                  stages/project+ws-from-cwd (fn [_] nil)
                  nido.review.analysis/enqueue! (fn [run] (reset! sent run))]
      (#'t/queue-record-analysis! "/code/brian/.worktrees/agentic-rag" [:brian "ws-1"] "design"
                                  {:status :ledger-lost :history []} {} {:run-id "r1"})
      (is (= [:brian "agentic-rag" "ws-1"]
             ((juxt :reviewed-project :reviewed-session :reviewed-ws-id) @sent))
          "the analysis names the workstream the run judged, not a fresh reading of a restarting session"))))

(deftest a-record-analysis-carries-what-an-asked-stop-owes-the-person
  ;; The headline named the superseded entry: the amendment's entry was in the terminal ctx and
  ;; never handed on. The amender's out-of-reach line is not handed on beside the run's :asks, which
  ;; carries it as the next judge's or the run's end's question (design-loop-58992ad6 printed it twice).
  (let [sent (atom nil)]
    (with-redefs [lifecycle/session-from-cwd (fn [_] nil)
                  stages/project+ws-from-cwd (fn [_] nil)
                  nido.review.analysis/enqueue! (fn [run] (reset! sent run))]
      (#'t/queue-record-analysis! "/w" [:brian "ws-1"] "design"
                                  {:status :asked :iter 3
                                   :history [{:iter 2 :amended? true :appended-seq 57}
                                             {:iter 3 :amended? true :appended-seq 59}]
                                   :out-of-reach [{:finding {:check :goal-served} :key [:check :goal-served]
                                                   :claim "goal-served" :because "a scope decision"}]}
                                  {} {:run-id "r1"})
      (is (= 59 (:amended-seq @sent)) "the last round's amendment, not an earlier one a judge has read")
      (is (not (contains? @sent :out-of-reach))))))

(deftest the-review-entry-keeps-which-content-each-layer-ended-at
  ;; The next run reads its stack against this. Without it a recut or a layer put back between
  ;; runs was visible only by joining two reports with review-cache.edn, and the earlier run dir
  ;; is routinely gone by then.
  (let [final {:status :converged :history [] :findings []
               :reviews [{:target {:label "the branch" :stack? true :patch-hash "s"}}
                         {:target {:label "domain" :index 2 :patch-hash "b435bc54"}}]
               :skipped [{:label "persistence" :index 1 :patch-hash "41e9434d"}]}
        ev    (t/review-event final {:summary {:rounds 1} :target {:base "main" :base-rev "B"}})]
    (is (= [{:label "persistence" :patch-hash "41e9434d"} {:label "domain" :patch-hash "b435bc54"}]
           (:layers ev)))
    (is (= ev (report/validate-event :review ev)) "the closed schema admits it, so it survives the ledger"))
  (let [ev (t/review-event {:status :review-failed :history [] :findings []}
                           {:summary {:rounds 0} :target {:base "main"}})]
    (is (not (contains? ev :layers)) "a run that resolved no targets claims no layers")))

;; ---- one question, asked once ---------------------------------------------

(deftest a-halt-already-standing-unanswered-is-not-asked-again
  ;; Two runs over one park filed two identical blockers; the person answered
  ;; the second and the first dangled as a decision still owed.
  (let [rows  [{:id "593ee1d3" :disposition :park :title "who owns the cut"}]
        prior (assoc (t/parked-blocker rows nil) :seq 61)]
    (is (= ["593ee1d3"] (:parks prior)) "a halt names the parks it asks about")
    (is (= prior (#'t/already-asked (t/parked-blocker rows nil) [prior]))
        "the same parks with the same branches are the question already standing")
    (is (nil? (t/already-asked
               (t/parked-blocker (conj rows {:id "0b1deca4" :disposition :park :title "t"}) nil)
               [prior]))
        "a park the standing blocker does not hold is a new question")
    (is (nil? (t/already-asked
               (t/parked-blocker (mapv #(assoc % :because "fork the scope") rows)
                                 {:verdict :strained :needs "fork the scope"})
               [prior]))
        "a verdict that adds a branch changes what the person can answer")
    (is (= (dissoc prior :parks)
           (#'t/already-asked (t/parked-blocker rows nil) [(dissoc prior :parks)]))
        "a blocker from before halts named their parks is matched on its text")))

(deftest a-halt-naming-its-parks-validates-against-the-ledger
  (let [b (t/parked-blocker [{:id "593ee1d3" :disposition :park :title "t"}] nil)]
    (is (= b (report/validate-event :blocker b)))))


(deftest a-park-re-found-without-a-repair-is-not-called-a-recurrence
  ;; Every park carried same-as because each run re-found it under its earlier
  ;; id, and with no repair ever aimed at one the gate would have said they
  ;; were "fixed in an earlier round and came back".
  (let [b (t/parked-blocker [{:id "593ee1d3" :disposition :park :title "t" :same-as "303ca07e"}]
                            nil)]
    (is (not (str/includes? (:summary b) "fixed in an earlier round")))))

(deftest a-gate-defers-to-a-verdict-that-classifies-its-parks-as-implementation
  ;; The blocker said the design was in question while the same run's verdict
  ;; classified both parks as implementation and the design as not contradicted.
  (let [v {:verdict :sound :findings-classified [{:finding "593ee1d3" :as :implementation}
                                                 {:finding "3d7af6b0" :as :implementation}]}
        b (t/parked-blocker [{:id "593ee1d3" :disposition :park :title "t"}
                             {:id "3d7af6b0" :disposition :park :title "u"}]
                            v)]
    (is (not (str/includes? (:summary b) "the design is in question")))
    (is (str/includes? (:summary b) "classifies each as implementation"))
    (is (= b (report/validate-event :blocker b)))))

(deftest a-halt-says-when-the-run-stopped-on-something-else
  ;; The blocker gave a park-stale stop as the reason the run ended; it had
  ;; stopped on a usage limit, with seven findings unruled.
  (let [rows [{:id "0b1deca4" :disposition :park :title "rebuild the index"}]]
    (is (str/includes? (:summary (t/parked-blocker rows nil :usage-limited))
                       "The run itself ended `usage-limited`, not on these"))
    (is (not (str/includes? (:summary (t/parked-blocker rows nil :unresolved))
                            "The run itself ended"))
        "a run that stopped over its parks needs no second reason")))

(deftest a-verdict-classifying-a-park-as-design-offers-no-repair
  ;; The verdict's :needs opened with the parked decision itself, was offered as
  ;; "Take the repair the verdict names" with "the design record is untouched",
  ;; and a workstream merged with the question still open.
  (let [needs "Decide finding 5f57f4ec on the design record: amend depth-is-level"
        b     (t/parked-blocker [{:disposition :park :id "5f57f4ec" :title "depth is not level"}]
                                {:verdict :sound :needs needs
                                 :findings-classified [{:finding "5f57f4ec" :as :design}]})]
    (is (= 2 (count (:options b)))
        "what a fixer cannot do is no repair, so there is no third branch")
    (is (not-any? #(str/includes? (str (:consequence %)) "untouched") (:options b))
        "a record amendment must never be offered as leaving the record alone")
    (is (true? (:recommended? (second (:options b))))
        "the verdict's own answer is that the record moves")
    (is (str/includes? (:summary (second (:options b))) needs)
        "option-input replays the branch verbatim, so the verdict's words ride on it")
    (is (str/includes? (:needs b) "amended"))
    (is (= b (report/validate-event :blocker b))))
  (testing "a park the verdict calls implementation still gets the repair"
    (let [b (t/parked-blocker [{:disposition :park :id "a1" :title "t"}]
                              {:verdict :sound :needs "run the suite first"
                               :pressure "guard the nil where the row is read"
                               :findings-classified [{:finding "a1" :as :implementation}]})]
      (is (= 3 (count (:options b))))
      (is (= "guard the nil where the row is read" (:summary (last (:options b))))))))

(deftest the-repair-branch-never-carries-the-verdicts-advice
  ;; ws-20261203-6b819e, blockers 64, 68 and 73: the branch labelled as the verdict's repair
  ;; carried its :needs — re-run the replay, run the full suite — while the repair it named
  ;; sat in :pressure. The person took the branch three times and the class came back each time.
  (let [needs    "Before landing: re-run the live replay and the full suite (see pressure)."
        pressure "Decide the stop's outcome once and write it once."
        rows     [{:id "56510786" :disposition :park :title "stop writes its outcome twice"
                   :because (str "The class has come back. " stages/escalated-park)}]
        implemented {:verdict :strained :needs needs :pressure pressure
                     :findings-classified [{:finding "56510786" :as :implementation}]}]
    (testing "parks the verdict classes as implementation take the repair from :pressure"
      (let [b (t/parked-blocker rows implemented)]
        (is (= pressure (:summary (last (:options b)))))
        (is (not-any? #(str/includes? (str (:summary %)) "Before landing") (:options b)))
        (is (not (str/includes? (:summary b) stages/escalated-park))
            "the verdict read the code and called it implementation; the card says one thing")
        (is (= b (report/validate-event :blocker b)))))
    (testing "otherwise from the parks' own reason"
      (let [b (t/parked-blocker rows (dissoc implemented :findings-classified))]
        (is (= (str "The class has come back. " stages/escalated-park)
               (:summary (last (:options b)))))
        (is (str/includes? (:summary b) stages/escalated-park)
            "a verdict that classified nothing has overridden nothing")))
    (testing "with neither, there is no repair branch"
      (let [b (t/parked-blocker [{:id "56510786" :disposition :park :title "t"}]
                                {:verdict :strained :needs needs})]
        (is (= 2 (count (:options b))))
        (is (not-any? #(= "Take the repair the verdict names" (:label %)) (:options b)))
        (is (= b (report/validate-event :blocker b)))))))

(deftest a-halt-the-generation-before-left-asks-nothing-of-this-one
  ;; The position reads blockers over the current span, so a new generation's halt is appended even
  ;; when an unanswered one of the generation before asks the same.
  (let [rows [{:seq 1 :kind :intent} {:seq 2 :kind :blocker} {:seq 3 :kind :recut}
              {:seq 4 :kind :generation} {:seq 5 :kind :blocker}]]
    (with-redefs [ws/read-ws    (fn [_ _] {:entries rows})
                  ws/entries-of (fn [_ _ kind] (case kind :blocker [{:seq 2} {:seq 5}] []))]
      (is (= [5] (mapv :seq (#'t/unanswered-blockers :brian "ws-1")))))))

(deftest the-amend-dry-run-answers-whether-the-canvas-loads
  ;; The incident's amender ran the dry-run over a canvas that did not load and was told `ok`.
  (let [f (str (fs/create-temp-file {:suffix ".edn"}))]
    (spit f (pr-str {:record {:format :design}}))
    (try
      (with-redefs [record/amendment-refusal (constantly nil)
                    nido.design.check/design-of (fn [_ _] {:spec-dirs ["canvas"]})]
        (doseq [[reading says] {{:status :undecidable :cause :load-failure
                                 :error "canvas namespace canvas.review.core does not load: authors 2 instances"}
                                "canvas.review.core does not load"
                                {:status :undecidable :cause :timeout :limit-ms 180000
                                 :error "did not finish"}
                                "did not finish within 180s"}]
          (with-redefs [record/canvas-reading (fn [& _] reading)]
            (let [out (with-out-str
                        (is (= 1 (t/amend-check* {:project "nido" :ws-id "ws-1" :kind "design"
                                                  :file f :worktree "/w"}))))]
              (is (str/includes? out says)))))
        (with-redefs [record/canvas-reading (fn [& _] {:status :listed :elements []})]
          (is (= 0 (t/amend-check* {:project "nido" :ws-id "ws-1" :kind "design" :file f :worktree "/w"}))))
        (testing "a baseline amender writes no canvas, and its dry-run reads none"
          (with-redefs [record/canvas-reading (fn [& _] (throw (ex-info "read" {})))]
            (is (= 0 (t/amend-check* {:project "nido" :ws-id "ws-1" :kind "baseline" :file f :worktree "/w"}))))))
      (finally (fs/delete-if-exists f)))))

(deftest the-amend-dry-run-holds-the-answer-to-the-gates-that-decide
  ;; Watched (ws-20261016-3b762c, ws-20261017-c46036, ws-20261018-16ba3c): the dry-run said ok and
  ;; the round's append then held the record for the person — a second amender paid for a refusal
  ;; the first could have read.
  (let [f (str (fs/create-temp-file {:suffix ".edn"}))
        g (str (fs/create-temp-file {:suffix ".edn"}))
        check #(with-out-str (is (= %1 (t/amend-check* {:project "nido" :ws-id "ws-1" :kind "design"
                                                        :file f :worktree "/w" :guard g}))))]
    (spit f (pr-str {:record {:format :design}}))
    (spit g (pr-str {:scope {:held ["keyed"]} :findings [] :declared-before {"keyed" "as it was"}}))
    (try
      (with-redefs [record/amendment-refusal (constantly nil)
                    record/canvas-reading (fn [& _] {:status :listed :elements []})
                    nido.design.check/design-of (fn [_ _] {:spec-dirs ["canvas"]})
                    record/declared-claim-statements (fn [_ _] {"keyed" "as it was"})]
        (with-redefs [record/design-guard-refusal (fn [_ _ _ guard]
                                                    (when (= {:held ["keyed"]} (:scope guard)) "it changes [keyed]"))
                      record/design-drift-refusal (constantly nil)]
          (is (str/includes? (check 1) "it changes [keyed]")
              "the round's question scope reaches the guard, which refuses as the append would"))
        (with-redefs [record/design-guard-refusal (constantly nil)
                      record/design-drift-refusal (fn [_ _ _ _ before now]
                                                    (when (= before now) "a claim here and its Claim disagree"))]
          (is (str/includes? (check 1) "disagree")
              "a claim apart from its declaration is refused before the round pays for it"))
        (with-redefs [record/design-guard-refusal (constantly nil)
                      record/design-drift-refusal (constantly nil)]
          (is (str/includes? (check 0) "ok"))))
      (finally (fs/delete-if-exists f) (fs/delete-if-exists g)))))

(deftest the-amend-dry-run-checks-a-canvas-only-answer
  ;; review-analysis-a6ad56a7/1.1: an amender that repaired canvas/ alone was told "nothing to
  ;; check", and had no reading of the answer shape the round then keeps.
  (let [f (str (fs/create-temp-file {:suffix ".edn"}))
        g (str (fs/create-temp-file {:suffix ".edn"}))
        check #(with-out-str (is (= %1 (t/amend-check* {:project "nido" :ws-id "ws-1" :kind "design"
                                                        :file f :worktree "/w" :guard g}))))]
    (spit f (pr-str {:disputes []}))
    (spit g (pr-str {:scope {} :findings [] :declared-before {} :canvas-before {"canvas/a.clj" 1}}))
    (try
      (with-redefs [nido.design.check/design-of (fn [_ _] {:spec-dirs ["canvas"]})
                    record/canvas-reading (fn [& _] {:status :listed :elements []})
                    record/declared-claim-statements (fn [_ _] {})]
        (with-redefs [record/canvas-digest (fn [_ _] {"canvas/a.clj" 1})]
          (is (str/includes? (check 2) "nothing to check") "no record and an unmoved declaration"))
        (with-redefs [record/canvas-digest (fn [_ _] {"canvas/a.clj" 2})]
          (with-redefs [record/design-drift-refusal (fn [_ _ r & _] (when (nil? r) "a claim here and its Claim disagree"))]
            (is (str/includes? (check 1) "disagree")
                "held, against the record as it stands, to its claims agreeing with the declaration"))
          (with-redefs [record/design-drift-refusal (constantly nil)]
            (is (str/includes? (check 0) "keeps the canvas edit")))
          (with-redefs [record/canvas-reading (fn [& _] {:status :undecidable :cause :load-failure :error "boom"})]
            (is (str/includes? (check 1) "no longer loads")))))
      (finally (fs/delete-if-exists f) (fs/delete-if-exists g)))))

(deftest a-resurvey-that-named-nothing-says-none-was-named
  ;; unrefuted-resurvey-narrows-to-named-subjects: the remedy says no claim OR element was named,
  ;; and never blames findings for quoting no claim when they named an element.
  (let [r (get @#'t/design-remedies :resurvey-carried)]
    (is (str/includes? r "claim or element"))
    (is (not (re-find #"quot\w* no (baseline )?claim" r)))))

(deftest every-round-resolves-the-workstream-whose-claim-the-loop-holds
  (with-redefs [nido.coordinator.record.activity/with-claim (fn [_ _ _ f] (f))]
    (is (= [:nido "ws-1"] (t/claiming {:cwd "/nowhere" :kind :diff-review :run-id "r"}
                                      #(stages/project+ws-from-cwd "/nowhere")))
        "a lookup inside the loop answers the claimed workstream, not the session's association now")
    (is (= [:nido "ws-2"] (t/claiming {:cwd "/nowhere" :ws [:nido "ws-2"] :kind :design-round :run-id "r"}
                                      #(stages/project+ws-from-cwd "/nowhere")))
        "one the caller resolved already is the one claimed and the one its rounds resolve")))

(deftest a-loop-inside-a-core-turn-ends-before-the-turn-is-killed
  (let [now  1000000000000
        h    (* 60 60 1000)
        need (* 10 60 1000)]
    (testing "outside a turn the loop's own wall clock stands"
      (is (= {:wall-clock-ms (* 2 h) :wall-clock-source :own} (#'t/run-clock nil need {} now))))
    (testing "a turn ending sooner cuts it, leaving the turn ten minutes to record the review, and says so"
      (is (= {:wall-clock-ms (- h (* 10 60 1000)) :wall-clock-source :turn-deadline}
             (#'t/run-clock nil need {"NIDO_CORE_DEADLINE" (str (+ now h))} now))))
    (testing "a turn ending later than the loop's own clock does not lengthen it"
      (is (= {:wall-clock-ms (* 30 60 1000) :wall-clock-source :own}
             (#'t/run-clock "30m" need {"NIDO_CORE_DEADLINE" (str (+ now (* 5 h)))} now))))))

(deftest a-loop-whose-turn-leaves-less-than-a-round-needs-is-refused-before-it-opens
  (let [now  1000000000000
        m    (* 60 1000)
        need (* 10 m)]
    (testing "eighteen minutes in the turn leave the loop eight, short of a ten-minute round"
      (let [out (#'t/run-clock nil need {"NIDO_CORE_DEADLINE" (str (+ now (* 18 m)))} now)]
        (is (= :turn-deadline (:refused out)))
        (is (nil? (:wall-clock-ms out)) "no clock is handed out to open a run on")
        (is (str/includes? (first (:lines out)) "core turn has 18 minutes left")
            "the caller is told what the turn has, which is what decides handing back")
        (is (= 1 (t/exit-code (:refused out))) "a driver reads the refusal as no review run")))
    (testing "a turn already past its margin is refused, never a zero clock"
      (is (= :turn-deadline
             (:refused (#'t/run-clock nil need {"NIDO_CORE_DEADLINE" (str (+ now 1000))} now)))))
    (testing "a turn that leaves exactly what a round needs runs"
      (is (= {:wall-clock-ms need :wall-clock-source :turn-deadline}
             (#'t/run-clock nil need {"NIDO_CORE_DEADLINE" (str (+ now (* 20 m)))} now))))))

(deftest a-run-holding-an-undecided-design-check-has-not-converged
  (testing "the gap is owed for the status the run stops as, and is no row of the ledger's — the
            next run checks the design again"
    (let [gap   {:what "design undecided: EAGAIN" :why-no-finding "…"}
          final {:status :clean :iter 1 :findings [] :design-undecided gap}]
      (is (= [gap] (#'t/owed final)))
      (is (empty? (verdict/owed-rows final))))))
