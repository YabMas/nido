(ns nido.review.analysis-test
  (:require
   [clojure.string :as str]
   [clojure.test :refer [deftest is]]
   [nido.coordinator.record.records :as records]
   [nido.coordinator.source.queue :as queue]
   [nido.review.analysis :as analysis]))

(def a-run
  {:run-id "review-abc" :status :converged
   :base "main" :rounds 3 :fix-attempts 5 :defects-settled 3 :findings-remaining 1
   :targets-reviewed 3 :targets-skipped 5
   :reviewed-project :brian :reviewed-session "fix/thing" :reviewed-ws-id "ws-1"})

(deftest the-payload-names-the-run-and-no-adapter
  ;; An analysis fire is a run, which mints no workstream and so claims no ref.
  (let [p (analysis/payload a-run)]
    (is (not (contains? p :adapter)))
    (is (= "review-abc" (:id p)))))

(deftest the-payload-carries-the-counts-not-just-a-path-to-them
  ;; The run dir is reclaimable; being reclaimed is its normal end state. What
  ;; the payload states itself is what survives that.
  (let [p (analysis/payload a-run)]
    (is (= "converged" (:status p)))
    (is (= 3 (:rounds p)))
    (is (= 5 (:fix-attempts p)))
    (is (= 3 (:defects-settled p))
        "what the run removed travels beside what it dispatched — the two are
         different sizes, and an analysis grading the loop needs both")
    (is (= 1 (:findings-remaining p)))
    (is (= "bb nido:runs:show review-abc :json true" (:report p))
        "the report is pointed at as the command that reads it from the core, never as a file")))

(deftest the-payload-says-how-much-of-the-stack-was-read
  ;; A status is a status of something. A `clean` over three targets out of
  ;; eight and one over all eight reached the analysis identically, and the
  ;; report that would have said which is in a run dir routinely reclaimed.
  (let [p (analysis/payload a-run)]
    (is (= 3 (:targets-reviewed p)))
    (is (= 5 (:targets-skipped p))))
  (let [p (analysis/payload (assoc a-run :targets-reviewed 8 :targets-skipped 0))]
    (is (= 0 (:targets-skipped p))
        "carried at zero: it is the payload asserting the whole stack was read,
         which is the claim that cannot be made by saying nothing")))

(deftest the-payload-names-what-the-run-stopped-on
  ;; The run dir is reclaimable and being reclaimed is its normal end state, so
  ;; an analysis asked whether the loop stopped for the right reason had a
  ;; status, three counts and no way to name the findings it stopped over.
  (let [p (analysis/payload
           (assoc a-run
                  :status :unfixable :findings-remaining 2 :remaining-parked 1
                  :unfixable ["09a09d87"]
                  :parked [{:handle "09a09d87" :since 3 :title "the source-row seam"
                            :owner-layer "source-row-variants"}]))]
    (is (= ["09a09d87"] (:unfixable p)))
    (is (= "the source-row seam" (:title (first (:parked p)))))
    (is (= 1 (:remaining-parked p))
        "one of the two remaining is a question for a human; the counts alone
         make it look like unfinished work")))

(deftest the-payload-names-what-the-warden-left-standing
  ;; The reader that needs it most and can least get it. An analysis grading
  ;; whether the loop stopped for the right reason is asked exactly about the
  ;; items no count mentions — and it is the reader whose run dir is gone.
  (let [p (analysis/payload
           (assoc a-run :standing [{:what "bb format is red on seven blocks"
                                    :why-no-finding "not a fixer's work"}]))]
    (is (= ["bb format is red on seven blocks"] (mapv :what (:standing p))))))

(deftest the-payload-says-why-no-reviewer-could-be-run
  ;; The headline is the analysis session's whole briefing. With the status
  ;; alone, the session recovered the cause by tailing a reviewer log.
  (let [u {:signal :usage-limit :retry-at "Sep 15th, 2026 8:35 AM"
           :message "You've hit your usage limit. Try again at Sep 15th, 2026 8:35 AM."}
        p (analysis/payload (assoc a-run :status :reviewer-unavailable :unavailable u))]
    (is (= u (:unavailable p)))
    (is (str/includes? (:headline p) (:message u))
        "in the one line the session is briefed with, not only in a key it has to know to read")))

(deftest a-run-that-stopped-on-nothing-says-nothing
  ;; Carried only when there is something to carry, like :remaining-handed —
  ;; a converged run's payload should not assert an empty handover.
  (let [p (analysis/payload a-run)]
    (is (not (contains? p :unfixable)))
    (is (not (contains? p :parked)))
    (is (not (contains? p :standing)))
    (is (not (contains? p :unavailable)))
    (is (not (str/includes? (:headline p) "unavailable")))
    (is (not (contains? p :remaining-parked)))))

(deftest the-reviewed-branch-is-named-never-located
  (let [p (analysis/payload a-run)]
    (is (= "brian" (:reviewed-project p)))
    (is (= "fix/thing" (:reviewed-session p)))
    (is (= "ws-1" (:reviewed-ws-id p)))
    (is (not-any? #(str/includes? (str %) "worktree") (vals p))
        "no path into the reviewed worktree reaches the analysis")))

(deftest the-payload-counts-decisions-apart-from-the-remainder
  ;; A declined defect is not owed to anyone, so it is out of the remainder —
  ;; but a run that declines its way to `converged` and one that fixes its way
  ;; there are the same status, and the analysis is what has to tell them apart.
  (let [p (analysis/payload (assoc a-run :findings-remaining 1 :findings-kept 2))]
    (is (= 1 (:findings-remaining p)))
    (is (= 2 (:findings-kept p))))
  (is (= 0 (:findings-kept (analysis/payload a-run)))
      "carried at zero, unlike the optional counts beside it: a trigger template
       renders a missing value as the empty string, so an omitted key briefs the
       analysis as ` · kept` rather than as `0 kept`"))

(deftest the-title-carries-the-parks-and-nothing-else
  ;; The title is what a human reads off the board without opening anything, and
  ;; a park is the one count that is asking them for something.
  (let [p (analysis/payload (assoc a-run :status :unfixable
                                   :findings-remaining 3 :remaining-parked 1
                                   :remaining-handed 1 :findings-kept 2))]
    (is (str/includes? (:title p) "1 parked"))
    (is (not (str/includes? (:title p) "kept"))))
  (is (not (str/includes? (:title (analysis/payload a-run)) "parked"))
      "a run waiting on nobody says so by saying nothing"))

(deftest the-title-says-which-run-this-was
  (let [p (analysis/payload a-run)]
    (is (str/includes? (:title p) "converged"))
    (is (str/includes? (:title p) "fix/thing"))
    (is (str/includes? (:title p) "3 rounds"))))

(deftest an-owed-verification-is-on-the-open-side-of-the-headline
  ;; One run published `0 still open · 1 kept` over a verdict whose :needs said
  ;; an invariant was never verified on Linux.
  (let [p (analysis/payload (assoc a-run :design-verdict "sound" :verdict-unverified 1))]
    (is (str/includes? (:headline p) "still open · 1 verification owed by the verdict's reading · ")
        "evidence somebody owes is open work, and reads as such before `kept`")
    (is (= 1 (:verdict-unverified p))))
  (let [p (analysis/payload (assoc a-run :design-verdict "sound"))]
    (is (not (str/includes? (:headline p) "owed")))
    (is (not (contains? p :verdict-unverified)))))

(deftest a-defect-the-verdict-found-is-on-the-open-side-of-the-headline
  ;; `2 kept` was published over two :unraised rows nobody ruled on, and over a
  ;; carried verdict the same two were `kept` in two runs' headlines.
  (let [p (analysis/payload (assoc a-run :design-verdict "sound" :verdict-unraised 2))]
    (is (str/includes? (:headline p) "still open · 2 unraised by the verdict · 0 kept")
        "nobody decided to ship them, so they read as open work, before `kept`")
    (is (= 2 (:verdict-unraised p))))
  (let [p (analysis/payload (assoc a-run :design-verdict "sound"))]
    (is (not (str/includes? (:headline p) "unraised")))
    (is (not (contains? p :verdict-unraised)))))

(deftest the-payload-carries-what-the-design-judge-decided
  ;; The pass judges the whole run, so it answers after the status is fixed and
  ;; nothing the loop published knows what it said. One run reached the analysis
  ;; as `converged · 0 still open` over a verdict of `strained` naming two
  ;; implementation defects nobody had been dispatched at.
  (let [p (analysis/payload (assoc a-run :design-verdict "strained"
                                   :verdict-implementation 2))]
    (is (= "strained" (:design-verdict p)))
    (is (= 2 (:verdict-implementation p))))
  (let [p (analysis/payload (assoc a-run :design-verdict "sound"))]
    (is (= 0 (:verdict-implementation p))
        "the count travels with the verdict or not at all: a `sound` verdict over
         no implementation findings is the sentence that says the run is done, and
         it cannot be said by leaving the number out"))
  (let [p (analysis/payload a-run)]
    (is (not (contains? p :design-verdict)))
    (is (not (contains? p :verdict-implementation))
        "a run whose ledger holds no design record got no verdict, and must not
         reach the analysis carrying a zero that reads like one")))

(deftest the-headline-says-whether-a-judge-read-this-runs-code
  ;; `1 kept` over a carried verdict had to be worked out from file lists and
  ;; the cache's hash history: the headline never said the verdict was carried.
  (let [h (:headline (analysis/payload (assoc a-run :design-verdict "strained"
                                              :design-carried-from 18)))]
    (is (str/includes? h "Design: strained, carried from entry 18")))
  (let [h (:headline (analysis/payload (assoc a-run :design-verdict "sound")))]
    (is (str/includes? h "Design: sound"))
    (is (not (str/includes? h "carried from entry")))))

(deftest the-title-says-when-the-judge-disagreed-with-the-status
  (is (str/includes? (:title (analysis/payload (assoc a-run :design-verdict "strained")))
                     "design strained"))
  (is (not (str/includes? (:title (analysis/payload (assoc a-run :design-verdict "sound")))
                          "design"))
      "a `sound` verdict agrees with the status, and the title is read by someone
       scanning for the runs where the two came apart"))

(deftest the-title-says-when-the-workstream-holds-no-record-of-the-run
  ;; An unrecorded run is invisible from the workstream while its successor
  ;; inherits the open list of the run BEFORE it — so every count the analysis
  ;; is given describes a judgement nothing downstream will ever read. Two runs
  ;; were graded on that inheritance before anything published the fact.
  (let [p (analysis/payload
           (assoc a-run :review-entry
                  {:ledger "refused" :ws-id "ws-1"
                   :because "Invalid event review — [:status] :malli.core/invalid-type"}))]
    (is (str/includes? (:title p) "not recorded"))
    (is (str/includes? (:headline p) "invalid-type")
        "the headline is the whole of the analysis session's briefing")
    (is (str/includes? (:headline p) "ws-1"))
    (is (= "refused" (get-in p [:review-entry :ledger]))))
  ;; The same answer as a keyword, which is what it is in the process that
  ;; folded it — `report/verdict-summary`'s reason, applied to this field.
  (is (str/includes? (:title (analysis/payload
                              (assoc a-run :review-entry {:ledger :no-design})))
                     "not recorded")))

(deftest a-run-that-reached-a-ledger-or-had-none-is-not-titled-unrecorded
  (is (not (str/includes? (:title (analysis/payload
                                   (assoc a-run :review-entry
                                          {:ledger "appended" :ws-id "ws-1"})))
                          "not recorded")))
  (is (not (str/includes? (:title (analysis/payload
                                   (assoc a-run :review-entry {:ledger "no-workstream"})))
                          "not recorded"))
      "a review outside a session had no ledger to reach, which is not a run the
       ledger lost — the Reviewed: line already says there is no workstream")
  (is (not (str/includes? (:title (analysis/payload a-run)) "not recorded"))
      "an orphan never got as far as offering an entry, so it carries no answer"))

(deftest the-payload-says-which-phase-an-orphan-died-in
  ;; The one fact separating a harmless orphan from a dangerous one. A run killed
  ;; while its fixers were rewriting the branch left a tree nobody vouched for; a
  ;; run killed while a reviewer was reading left it exactly as it found it.
  (let [p (analysis/payload (assoc a-run :status :orphaned :rounds 1
                                   :in-flight {:round 1 :phase "fix"}))]
    (is (= "fix" (:died-in p)))
    (is (str/includes? (:title p) "died in fix")
        "the title is where the two are told apart, and until it said so both
         were filed under the identical one"))
  (let [p (analysis/payload (assoc a-run :status :orphaned :rounds 1
                                   :in-flight {:round 1 :phase "review"}))]
    (is (str/includes? (:title p) "died in review")))
  (let [p (analysis/payload a-run)]
    (is (not (contains? p :died-in))
        "a run that closed its own rounds on a judgement stopped in no phase —
         `:in-flight` is the reconciler's reading of a report that never ended")))

(deftest a-run-the-loop-closed-on-a-crash-is-titled-as-one
  ;; review-1e4b6342 was not an orphan: its fix stage threw and the loop closed
  ;; the run cleanly on it. The title read like a run that had judged the branch,
  ;; over a fix phase that had crashed under three fixers.
  (let [p (analysis/payload (assoc a-run :status :stack-unmovable :rounds 1
                                   :errored {:round 1 :phase "fix"
                                             :message "could not read what the fixer wrote"}))]
    (is (= "fix" (:died-in p)))
    (is (str/includes? (:title p) "died in fix")
        "the same words an orphan killed mid-rewrite gets, because the branch was
         left the same way")))

(deftest a-run-with-no-session-still-builds-a-payload
  ;; The loop runs anywhere `jj` does, including a checkout nido never
  ;; provisioned. It has a run to analyse either way.
  (let [p (analysis/payload {:run-id "r" :status :clean})]
    (is (= "r" (:id p)))
    (is (nil? (:reviewed-session p)))
    (is (str/includes? (:title p) "0 rounds"))))

(defn- ended
  "A run that reached `status`, having read a target. The gate takes the run map
   the enqueue site holds, and everything but the status is beside the point for
   a run that finished."
  [status]
  {:status status :dry-run? false :targets-reviewed 1})

(deftest a-dry-run-is-not-analysed
  ;; It drove the stages without letting a fixer touch anything, so it says how
  ;; the loop behaves under a flag rather than how it behaves.
  (is (not (analysis/worth-analysing? (assoc (ended :converged) :dry-run? true) true))))

(deftest a-run-that-left-no-report-is-not-analysed
  ;; Queueing is cheap; what it queues is a worktree and an hour of budget for a
  ;; session whose first act is to open the report.
  (is (not (analysis/worth-analysing? (ended :converged) false))))

(deftest a-failed-review-is-analysed
  ;; It is the outcome nobody reads a report for, which is what makes it the one
  ;; most worth reading — and it still writes one.
  (is (analysis/worth-analysing? (ended :review-failed) true))
  (is (analysis/worth-analysing? (ended :no-progress) true))
  (is (analysis/worth-analysing? (ended :escalated) true)))

(deftest an-unavailable-reviewer-is-analysed-only-when-something-answered
  ;; Refused at the door on every target, the run is a vendor quota, not loop
  ;; behaviour — six of them in a week each bought a worktree and an hour of Opus.
  (is (not (analysis/worth-analysing? (assoc (ended :reviewer-unavailable) :targets-reviewed 0) true)))
  (is (not (analysis/worth-analysing? {:status "reviewer-unavailable" :dry-run? false} true))
      "a run that resolved no target carries no count at all")
  ;; But one that read targets before its reviewer ran out holds rulings and a
  ;; P1 at confidence 1.0, and excluding the status would have dropped it.
  (is (analysis/worth-analysing? (ended :reviewer-unavailable) true)))

(deftest a-clean-run-that-only-carried-its-verdict-is-not-analysed
  ;; review-a652021d skipped all four targets on unchanged patch hashes and
  ;; carried the verdict from entry 93: its whole report was the previous run's,
  ;; already analysed, and it still bought a session to say so.
  (let [carried (assoc (ended :clean) :targets-reviewed 0 :design-carried-from 93)]
    (is (not (analysis/worth-analysing? carried true)))
    (is (not (analysis/worth-analysing? (assoc carried :status "clean") true))
        "the status arrives as the string the report was persisted with")
    (is (analysis/worth-analysing? (assoc carried :targets-reviewed 1) true)
        "a target read is reviewer behaviour of its own")
    (is (analysis/worth-analysing? (dissoc carried :design-carried-from) true)
        "a verdict judged afresh is a reading of this run's code")
    (is (analysis/worth-analysing? (assoc carried :status :unresolved) true)
        "a status other than clean says the run ended somewhere the carry did not decide")))

(deftest a-run-with-no-terminal-status-is-not-analysed
  (is (not (analysis/worth-analysing? (ended nil) true))))

(deftest a-run-that-reviewed-nothing-is-not-analysed
  ;; Every target came back with a blank manifest, so no reviewer read a line.
  ;; There is no loop behaviour in the run to say anything about, and left in it
  ;; would provision a worktree and an hour of budget on every empty-diff review.
  (is (not (analysis/worth-analysing? (ended :nothing-to-review) true)))
  ;; The status survives a round-trip through the report as a string, which is
  ;; the shape the enqueue site actually reads it in.
  (is (not (analysis/worth-analysing? (ended "nothing-to-review") true))))

(deftest a-run-that-stopped-on-a-conflicted-stack-is-not-analysed
  ;; The run exists to stop in a second rather than spend six agents on a branch
  ;; it cannot read; queueing a session with an hour of budget to say so would
  ;; give the saving straight back. What it found is a fact about the branch and
  ;; reaches a human through the ledger entry and the lane's escalation.
  (is (not (analysis/worth-analysing? (ended :stack-conflicted) true)))
  (is (not (analysis/worth-analysing? (ended "stack-conflicted") true)))
  ;; The status the FIX stage produces is a different case: the loop ran, judged
  ;; and repaired, and how it got there is exactly what an analysis reads.
  (is (analysis/worth-analysing? (ended :fix-conflicted) true)))

(deftest an-orphan-that-read-nothing-is-not-analysed
  ;; The measured waste this gate exists for: two runs on one tree lived 2.6s
  ;; and 6.7s, neither reaching a reviewer's first token, and each bought a
  ;; worktree and an hour of Opus. `:orphaned` is stamped from outside, so it
  ;; arrives as the string the report was persisted with.
  (is (not (analysis/worth-analysing?
            {:status "orphaned" :targets-reviewed 0
             :in-flight {:round 1 :phase "review"}}
            true)))
  (is (not (analysis/worth-analysing?
            {:status "orphaned" :targets-reviewed 0}
            true))
      "a run that died before its first phase reaches this with no in-flight
       phase at all, and is the same nothing to read"))

(deftest an-orphan-that-read-a-target-is-analysed
  ;; It got far enough to produce loop behaviour, and how a run that was working
  ;; came to stop is what an analysis is for.
  (is (analysis/worth-analysing?
       {:status "orphaned" :targets-reviewed 1
        :in-flight {:round 1 :phase "warden"}}
       true)))

(deftest an-orphan-that-died-repairing-the-branch-is-analysed-at-any-count
  ;; Its fixers outlived it and kept rewriting a branch nobody was supervising.
  ;; Coverage is beside the point on that one: it is the run in the whole record
  ;; most worth reading, and gating it on a count would drop exactly it.
  (is (analysis/worth-analysing?
       {:status "orphaned" :targets-reviewed 0
        :in-flight {:round 1 :phase "fix"}}
       true)))

(defn- with-report
  "`run` with a loop stream in the core behind it — the enqueue gate requires one."
  [run f]
  (with-redefs [records/loop-of-run (fn [id] (when (= id (:run-id run)) ["loop:brian/x" {}]))]
    (f run)))

(deftest enqueue-writes-nothing-for-a-run-whose-report-is-gone
  (let [called (atom false)]
    (with-redefs [queue/enqueue! (fn [_] (reset! called true) "/q/1")
                  records/loop-of-run (constantly nil)]
      (is (nil? (analysis/enqueue! a-run)))
      (is (false? @called)))))

(deftest enqueue-returns-nil-rather-than-throwing-when-the-queue-is-unwritable
  ;; A review that finished is finished. A side record that could not be
  ;; written must never turn it into a failure.
  (with-redefs [queue/enqueue!
                (fn [_] (throw (ex-info "disk full" {})))]
    (with-report a-run #(is (nil? (analysis/enqueue! (assoc % :dry-run? false)))))))

(deftest enqueue-writes-one-envelope-aimed-at-nidos-own-trigger
  (let [seen (atom nil)]
    (with-redefs [queue/enqueue! (fn [e] (reset! seen e) "/q/1.edn")
                  nido.platform.project/list-projects (constantly {"nido" {} "brian" {}})]
      (with-report a-run #(is (= "/q/1.edn" (analysis/enqueue! %))))
      (is (= {:project :nido :trigger :review-analysis} (:target @seen))
          "a clutch holding the nido project analyses every loop nido-side")
      (is (= "review-abc" (get-in @seen [:payload :id]))))))

(deftest outside-the-mothership-the-reviewed-projects-trigger-takes-the-analysis
  (let [seen (atom nil)]
    (with-redefs [queue/enqueue! (fn [e] (reset! seen e) "/q/1.edn")
                  nido.platform.project/list-projects (constantly {"brian" {}})]
      (with-report (assoc a-run :reviewed-project :brian) #(analysis/enqueue! %))
      (is (= {:project :brian :trigger :review-analysis} (:target @seen))))))

(deftest a-run-naming-no-project-is-filed-under-the-workstream-it-reviewed
  ;; A loop that died before it named its project was aimed at :nido in the brian clutch, which
  ;; holds no nido project: its envelope could never be routed, and intake retried it every pass.
  (let [seen (atom nil)
        run  (-> a-run (dissoc :reviewed-project) (assoc :reviewed-ws-id "ws-7"))]
    (with-redefs [queue/enqueue! (fn [e] (reset! seen e) "/q/1.edn")
                  nido.platform.project/list-projects (constantly {"babel" {} "brian" {}})
                  nido.coordinator.record.workstream/read-ws (fn [p w] (when (and (= :brian p) (= "ws-7" w)) {:id w}))]
      (with-report run #(analysis/enqueue! %))
      (is (= {:project :brian :trigger :review-analysis} (:target @seen))
          "the project holding the reviewed workstream takes it")
      (reset! seen nil)
      (with-report (dissoc run :reviewed-ws-id) #(is (nil? (analysis/enqueue! %))))
      (is (nil? @seen) "with nothing to file it under, nothing is queued — never a project the clutch lacks"))))

(deftest a-dry-run-writes-no-envelope-at-all
  (let [called (atom false)]
    (with-redefs [queue/enqueue! (fn [_] (reset! called true) "/q/1")]
      (with-report a-run #(is (nil? (analysis/enqueue! (assoc % :dry-run? true)))))
      (is (false? @called)))))

;; ── record runs ─────────────────────────────────────────────────────────────
;; A baseline or design loop is handed over through the same gate. What decides whether it is worth
;; reading is whether any round launched a judge — never the status it ended on.

(def a-design-run
  {:loop :design :run-id "design-loop-1" :status :cleared
   :rounds 2 :launched 2 :judged 2 :amended 1 :weakened 3 :disputed 0 :record-seq 14
   :still-broken [:stratified]
   :reviewed-project :nido :reviewed-session "record-round-analysis" :reviewed-ws-id "ws-9"})

(deftest a-record-run-is-analysed-once-a-round-judged
  (is (analysis/worth-analysing? a-design-run true))
  (is (analysis/worth-analysing? (assoc a-design-run :status :premise-unverified) true)
      "a status reached after rounds that judged is not a run that judged nothing")
  (is (not (analysis/worth-analysing? (assoc a-design-run :launched 0 :judged 0) true))
      "no round launched a judge, so there is no loop behaviour to read")
  (is (not (analysis/worth-analysing? (assoc a-design-run :launched 0 :judged 0 :status :cleared) true))
      "whatever status it ended in"))

(deftest a-record-run-that-lost-its-reviewer-is-judged-by-what-it-judged
  ;; design-loop-ea82cce0 met a vendor refusal six seconds in and judged nothing;
  ;; `judges-launched` does not count the refused round, so it reaches here at 0.
  (is (not (analysis/worth-analysing? (assoc a-design-run :status :reviewer-unavailable :launched 0 :judged 0) true)))
  (is (analysis/worth-analysing? (assoc a-design-run :status :reviewer-unavailable :launched 1 :judged 1) true)
      "a record run carries no target count, so the diff loop's reading of one
       would drop a run that judged in round one and lost its reviewer in round two"))

(deftest a-record-run-counts-as-judged-only-the-rounds-a-verdict-came-from
  ;; baseline-loop-f0fb8970's headline read "1 rounds, 1 judged" over a round codex failed and no
  ;; verdict was parsed from — a run that judged nothing, worded as one that judged.
  (let [run (assoc a-design-run :status :codex-failed :rounds 1 :launched 1 :judged 0)]
    (is (analysis/worth-analysing? run true)
        "the gate still reads launched judges: a judge that failed is loop behaviour worth reading")
    (is (str/includes? (:headline (analysis/payload run)) "1 rounds, 0 judged (1 launched, no verdict)")
        "the headline says the judge ran and judged nothing")))

(deftest a-record-run-whose-amender-died-says-how-in-its-headline
  ;; design-loop-351cd37a: the amender died after one thinking block, and the headline said the run
  ;; ended "before the amend stage" with nothing to say why the amendment was never made.
  (let [h (:headline (analysis/payload
                      (assoc a-design-run :status :amend-launch-failed :repair :amend :repaired? false
                             :amender "did not complete — exit 143 · no result event")))]
    (is (str/includes? h "Amendment owed — the amend stage ran and the run ended amend-launch-failed")
        "the amend stage ran; saying it was never reached sends the reader to the wrong stage")
    (is (str/includes? h "Amender: did not complete — exit 143 · no result event")
        "the exit code is the one fact about why it died that the run can keep"))
  (is (str/includes? (:headline (analysis/payload (assoc a-design-run :status :codex-failed
                                                         :repair :amend :repaired? false)))
                     "the run ended codex-failed before the amend stage")
      "a run that stopped at the judge still says so"))

(deftest a-record-run-that-ended-on-a-question-says-what-it-asked-about
  ;; `broken at the end: claim domain-covers-shared-callers` was the person's question, worded as
  ;; an unrepaired defect.
  (let [h (:headline (analysis/payload (assoc a-design-run :still-broken []
                                              :still-asked ["goal-served" "claim role"])))]
    (is (str/includes? h "asked at the end: goal-served, claim role"))
    (is (not (str/includes? h "broken at the end")))))

(deftest a-record-run-that-could-not-bank-says-why-in-its-headline
  ;; "3 rounds, 3 judged" reads the same for a run that settled normally and one whose every
  ;; confirmation was lost to a stale working copy; the remedy was a command nobody was told.
  (let [h (:headline (analysis/payload
                      (assoc a-design-run
                             :unreadable [{:round 2 :why "jj debug tree -r @ exited 1: stale"}
                                          {:round 3 :why "jj debug tree -r @ exited 1: stale"}]
                             :stale-at-start {:healed false
                                              :line "the working copy is stale — run `jj workspace update-stale` in /w"})))]
    (is (str/includes? h "Unsettled: tree identity unreadable in rounds 2, 3")
        "which rounds could not settle what they confirmed")
    (is (str/includes? h "jj debug tree -r @ exited 1: stale") "and why")
    (is (str/includes? h "Working copy at start: the working copy is stale — run `jj workspace update-stale` in /w")
        "with the remedy, said once, at the start"))
  (let [h (:headline (analysis/payload a-design-run))]
    (is (not (str/includes? h "Unsettled")) "a run whose rounds all banked says nothing of it")
    (is (not (str/includes? h "Working copy")))))

(deftest a-check-amended-after-the-last-judgement-is-not-broken-at-the-end
  ;; commit-msg-gate: entry 17 repaired relation-honest exactly as the finding asked, and the
  ;; headline still read `broken at the end: goal-served, relation-honest`.
  (let [p (analysis/payload (assoc a-design-run :repaired? true :still-broken nil
                                   :amended-unjudged ["stratified"]))]
    (is (str/includes? (:headline p) "Record: the design at entry 14 · amended, not re-judged: stratified"))
    (is (not (str/includes? (:headline p) "broken at the end")))
    (is (str/includes? (:title p) "stratified amended, not re-judged"))))

(deftest a-claim-the-amendment-left-unchanged-is-broken-at-the-end
  ;; design-loop-1c649648: the claim held for the person, put back verbatim, read 'amended, not
  ;; re-judged' beside the one the amendment did rewrite.
  (let [p (analysis/payload (assoc a-design-run :repaired? true :still-broken ["claim held"]
                                   :amended-unjudged ["stratified"]))]
    (is (str/includes? (:headline p) "broken at the end: claim held · amended, not re-judged: stratified"))
    (is (str/includes? (:title p) "claim held still broken · stratified amended, not re-judged"))))

(deftest a-premise-the-run-re-surveyed-is-not-broken-at-the-end
  ;; design-loop-439379cb: 'broken at the end: claim pr-refusal-reasons' about a premise the run's
  ;; own re-survey repaired and two baseline reviews confirmed.
  (let [h (:headline (analysis/payload (assoc a-design-run :still-broken nil
                                              :resurveyed ["claim pr-refusal-reasons"])))]
    (is (str/includes? h "Record: the design at entry 14 · resurveyed, confirmed: claim pr-refusal-reasons"))
    (is (not (str/includes? h "broken at the end")))))

(deftest an-asked-run-names-the-unjudged-amendment-at-the-ledger-head
  ;; embeding-oom-issue: 'Record: the design at entry 57' while entry 59, superseding it and
  ;; repairing the very break, was on the ledger with no judge's reading.
  (let [h (:headline (analysis/payload (assoc a-design-run :status :asked :repaired? true :amended-seq 16
                                              :still-broken nil :amended-unjudged ["stratified"])))]
    (is (str/includes? h "Record: the design at entry 14 · amended since: entry 16, unjudged · amended, not re-judged: stratified")))
  (is (not (str/includes? (:headline (analysis/payload (assoc a-design-run :amended-seq 16))) "amended since"))
      "an amendment a later round judged is not the unjudged head"))

(deftest an-asked-run-says-its-question-once
  ;; design-loop-58992ad6: the amender's out-of-reach lines, already the run's :asks, were printed
  ;; again under 'Asked of a person, by the amender', so the person read one question twice.
  (let [h (:headline (analysis/payload
                      (assoc a-design-run :status :asked
                             :asks "[goal-served-c] do empty readings serve 'for every case'?"
                             :out-of-reach [{:claim "[goal-served-c] do empty readings serve 'for every case'?"
                                             :because "only a person scopes the done-when"}])))]
    (is (= 1 (count (re-seq #"do empty readings serve" h))))
    (is (not (str/includes? h "by the amender")))))

(deftest a-split-over-a-persons-question-is-shown-beside-the-closing-ask
  ;; rag-raptor-index: the degraded-tree question survived only as a claim id in the Cap line.
  (let [h (:headline (analysis/payload
                      (assoc a-design-run :status :owed-second-reading :asks "Fewer summaries?"
                             :split-ask {:seq 42 :asks "Degraded trees?" :about ["absent-summaries-are-today"]})))]
    (is (str/includes? h "Asked of a person: Fewer summaries?"))
    (is (str/includes? h "Split over a person's question: entry 42 refuted absent-summaries-are-today and asked: Degraded trees?"))
    (is (str/includes? h "a person's decision, not a re-run's"))))

(deftest a-judge-disagreeing-with-itself-is-in-the-headline
  ;; agentic-rag: one split and two flips on an unchanged record, and the headline said
  ;; `0 weakenings · 0 disputed`.
  (is (str/includes? (:headline (analysis/payload (assoc a-design-run :variance {:splits 1 :reading-flips 2})))
                     "0 disputed · 1 split · 2 holds/owed flips"))
  (is (not (str/includes? (:headline (analysis/payload a-design-run)) "split"))))

(deftest every-flip-series-is-named-by-what-it-flips
  ;; a0bb2d: a run whose story was a held->broken check flip read `0 reading flips`, beside figures
  ;; counting claim and clause flips under near-identical names.
  (let [h (:headline (analysis/payload (assoc a-design-run :variance {:splits 0 :reading-flips 0
                                                                      :check-flips 1 :relation-flips 1})))]
    (is (str/includes? h "0 disputed · 1 check flip · 1 relation flip"))
    (is (not (str/includes? h "0 holds/owed")) "a series that did not flip says nothing")
    (is (not (str/includes? h "reading flip")) "no series is named for what every series reads")))

(deftest an-identity-a-later-round-read-retires-the-until-then
  ;; agentic-rag: round 1's `until then no round can settle` was quoted at the end of a run whose
  ;; round 5 settled seventeen subjects.
  (let [h (:headline (analysis/payload
                      (assoc a-design-run
                             :unreadable [{:round 1 :why "the copy is stale; until then no round can settle what it confirms"}]
                             :readable-from 2)))]
    (is (str/includes? h "the copy is stale; readable from round 2"))
    (is (not (str/includes? h "until then")))))

(deftest a-run-whose-tree-moved-under-its-judges-says-it-judged-a-tree-under-construction
  ;; 4fd0d6: both rounds read a worktree the session was building, banked nothing, and the headline
  ;; read like two judges that never agreed.
  (let [h (:headline (analysis/payload (assoc a-design-run :moved-rounds [1 2])))]
    (is (str/includes? h "Judged a tree under construction: it moved under the judge in rounds 1, 2"))
    (is (str/includes? h "settles only where its own grounds held still")))
  (is (not (str/includes? (:headline (analysis/payload a-design-run)) "under construction"))))

(deftest a-record-runs-envelope-says-what-the-run-did
  (let [p (analysis/payload a-design-run)]
    (is (not (contains? p :adapter)))
    (is (= "design-loop-1" (:id p)))
    (is (= "design" (:loop p)))
    (is (= "design-loop cleared · record-round-analysis · 2 rounds · stratified still broken" (:title p)))
    (is (str/includes? (:headline p) "2 rounds, 2 judged · 1 amended · 3 weakenings · 0 disputed"))
    (is (str/includes? (:headline p) "Record: the design at entry 14 · broken at the end: stratified"))
    (is (str/includes? (:headline p) "bb nido:review:figures :project nido :run-id design-loop-1")
        "without :project the command answers that no ledger names the run, for any project but nido")
    (is (not (contains? p :fix-attempts)) "a record run dispatches no repairs to count")))

(deftest a-record-runs-headline-says-how-many-weakenings-nobody-asked-for
  ;; Seen live: '4 weakenings' sent a reader looking for an amender that gave ground, and every one
  ;; answered that round's finding at the same claim.
  (is (str/includes? (:headline (analysis/payload (assoc a-design-run :retreat-classes
                                                         {:unasked 0 :requested 1 :relocated 6 :declared 0})))
                     "1 amended · 0 weakenings (1 requested, 6 relocated) · 0 disputed"))
  (is (str/includes? (:headline (analysis/payload (assoc a-design-run :unasked 0)))
                     "0 weakenings (3 requested) · 0 disputed")
      "a run queued with only the total and the unasked count still says weakenings of the unasked"))

(deftest a-record-run-headline-keeps-edits-between-runs-off-its-weakenings
  ;; Seen live (3262d4, 07097f): the Status line's weakenings were all the person's edits.
  (let [headline #(:headline (analysis/payload
                              (assoc a-design-run :retreat-classes {:unasked 0}
                                     :continued {:by-hand %})))
        h (headline {:record-by :hand :seq 174 :after 152 :run-id "design-loop-1"
                     :retreats [{:what :narrowed :id "a" :confirmed [150]} {:what :narrowed :id "b" :ordered true}]
                     :widened  [{:id "c" :field :statement}]})]
    (is (str/includes? h "0 weakenings · 0 disputed"))
    (is (str/includes? h (str "\nPerson's edits since entry 152 (entry 174; entry 152 judged by design-loop-1): "
                              "2 narrowings (1 requested) · reach-driven, readings had confirmed: a"
                              " · strengthened, for round 1 to test: c\n"))
        "with no run continued, too")
    (is (str/includes? (headline {:record-by "run-2" :seq 9 :after 8 :retreats []})
                       "Run run-2's edits since entry 8 (entry 9; entry 8 judged by no run): 0 narrowings"))))

(deftest a-record-run-whose-decision-reached-no-ledger-says-so
  ;; The figures command in the headline counts from the ledger, so an unrecorded decision makes
  ;; it disagree with the run; the headline is the analysis session's whole briefing.
  (let [h (:headline (analysis/payload (assoc a-design-run :status :unrecorded
                                              :unrecorded {:would-have-ended :asked :ledger "nido/ws-1"})))]
    (is (str/includes? h "Status: unrecorded"))
    (is (str/includes? h "Unrecorded: the run would have ended asked, but its decision reached no ledger (nido/ws-1)"))))

(deftest a-record-run-judged-by-a-stand-in-says-so
  (let [p (analysis/payload (assoc a-design-run
                                   :stood-in [{:reviewer :claude :instead-of :codex :readings 2}]))]
    (is (str/includes? (:headline p) "Stood in: claude for codex on 2 readings")
        "the amender's own model judging its amendments must not read like an independent judge")
    (is (= [{:reviewer :claude :instead-of :codex :readings 2}] (:stood-in p))))
  (is (not (str/includes? (:headline (analysis/payload a-design-run)) "Stood in"))))

(deftest a-record-run-that-ended-on-a-refused-amendment-says-where-it-is
  ;; `0 amended` read the same for an amender that did nothing and one whose
  ;; complete answer the ledger refused — and only the second left work to recover.
  (let [h (:headline (analysis/payload (assoc a-design-run :status :amend-invalid :amended 0
                                              :unappended "/r/design-amend-round-2.edn")))]
    (is (str/includes? h "0 amended · 1 refused by the ledger · "))
    (is (str/includes? h "Refused amendment, not appended: /r/design-amend-round-2.edn")))
  (is (not (str/includes? (:headline (analysis/payload a-design-run)) "refused"))))

(deftest a-record-run-whose-judgement-was-refused-says-so
  ;; `7 rounds, 7 judged` with no refusal, over a run whose round-2 review never reached the ledger.
  (let [h (:headline (analysis/payload (assoc a-design-run
                                              :judge-unappended [{:round 2 :why "stands on a replaced goal"}]
                                              :unappended "/r/design-amend-round-3.edn")))]
    (is (str/includes? h "2 refused by the ledger · ")
        "a refused judgement and a refused amendment are one count of what the ledger did not take")
    (is (str/includes? h "Refused judgement, not appended: round 2 — stands on a replaced goal")))
  (is (str/includes? (:headline (analysis/payload (assoc a-design-run :judge-unappended [{:round 1}])))
                     "round 1 — the ledger's reason was not kept")))

(deftest a-record-run-names-a-claim-spent-across-runs
  ;; A capped run headlined "1 rounds, 0 amended" over a claim refuted for the fifth time running;
  ;; the hand amender between runs saw a new defect and wrote the sixth rewording.
  (let [h (:headline (analysis/payload (assoc a-design-run :status :max-iters
                                              :spent {"course-store" 5 "writers-order" 11})))]
    (is (str/includes? h "Spent: course-store refuted 5 readings running, writers-order refuted 11 readings running"))
    (is (str/includes? h "weaken, withdraw or decide, not reword again")))
  (is (not (str/includes? (:headline (analysis/payload a-design-run)) "Spent:"))))

(deftest a-spent-subject-held-as-a-question-awaits-a-person
  ;; Watched: a run that neither refuted nor reworded a subject, only asked a person about it, was
  ;; headlined "refuted 3 readings running — not reword again" off a count frozen since the question.
  (let [h (:headline (analysis/payload (assoc a-design-run :status :asked
                                              :spent {"seed-and-embed" 3 "writers-order" 4}
                                              :spent-awaiting ["seed-and-embed"])))]
    (is (str/includes? h "Awaiting a person: seed-and-embed refuted 3 readings running before it was asked"))
    (is (str/includes? h "Spent: writers-order refuted 4 readings running — rewording has not settled it"))
    (is (not (str/includes? h "Spent: seed-and-embed"))
        "the weaken-or-withdraw advice is kept for what the last reading actually refuted")))

(deftest a-cleared-design-run-carries-its-ask-into-the-headline
  ;; A cleared run stops nobody, and its headline read as five counters — an all-clear — while its
  ;; decision held a live product question.
  (is (str/includes? (:headline (analysis/payload (assoc a-design-run :asks "is that trade worth taking now?")))
                     "Asked of a person: is that trade worth taking now?\n"))
  (is (not (str/includes? (:headline (analysis/payload a-design-run)) "Asked of a person"))
      "a baseline run, or one that ended before any decision, asks nothing"))

(deftest a-capped-runs-repair-ask-is-labelled-as-waiting-on-the-repair
  ;; design-loop-521dd33c ended :max-iters at its judgement, 0 amended, and led with "Asked of a
  ;; person: After the claim is corrected, do you grant…" — a gate over a correction nobody made.
  (let [h (:headline (analysis/payload (assoc a-design-run :status :max-iters :amended 0
                                              :repair :amend :repaired? false
                                              :asks "after the correction, do you grant the scope?")))]
    (is (str/includes? h (str "Amendment owed — cap reached before the amend stage\n"
                              "Will ask once repaired: after the correction, do you grant the scope?\n"))
        "what is owed first, then the question that waits on it")
    (is (not (str/includes? h "Asked of a person"))
        "a question over the repaired record is not one the person can answer now"))
  (is (str/includes? (:headline (analysis/payload (assoc a-design-run :status :escalated
                                                         :repair :recut :repaired? false :asks "q?")))
                     "Recut owed — the run ended escalated before the amend stage\n")
      "a run ended before its repair by anything but the cap says what ended it")
  (let [h (:headline (analysis/payload (assoc a-design-run :status :max-iters
                                              :repair :amend :repaired? true :asks "q?")))]
    (is (not (str/includes? h "owed —")) "an amendment the run made is not owed")
    ;; design-loop-58992ad6: the resurvey had run, and the ask still read as one nobody could answer.
    (is (str/includes? h "Asked of a person: q?") "and its question is open now")
    (is (not (str/includes? h "Will ask once repaired")))))

(deftest a-diff-runs-envelope-keeps-its-fields-and-gains-a-headline
  (let [p (analysis/payload a-run)]
    (is (= (str "Status: converged · 3 rounds · 3 defects settled (5 repairs dispatched) · 1 still open · 0 kept\n"
                "Coverage: 3 targets read this run, 5 carried from an earlier run\n"
                "Reviewed: brian / fix/thing (base main)")
           (:headline p))
        "the line the template used to assemble, rendered here instead")
    (doseq [k [:fix-attempts :defects-settled :findings-remaining :findings-kept
               :targets-reviewed :targets-skipped :base :reviewed-project :reviewed-session]]
      (is (contains? p k) (str "a template that still names " k " renders a diff run as before")))))

(deftest the-headline-says-how-many-settled-defects-the-loop-made
  ;; Two of six settled defects in one run were leaks the loop's own fixers had
  ;; opened, and the headline counted them with the ones the branch arrived with.
  (let [p (analysis/payload (assoc a-run :defects-introduced 2))]
    (is (str/includes? (:headline p)
                       "3 defects settled (2 made by the loop's own repairs; 5 repairs dispatched)"))
    (is (= 2 (:defects-introduced p))))
  (is (str/includes? (:headline (analysis/payload a-run)) "3 defects settled (5 repairs dispatched)")
      "nothing attributed is said as nothing, not as a zero"))

(deftest a-settled-run-publishes-a-count-it-could-not-make-as-unknown
  ;; A run killed holding a P1 was headlined `0 still open`. Zero and unknown
  ;; are opposite instructions to whoever reads the board.
  (let [p (analysis/payload {:run-id "review-x" :status "orphaned"
                             :rounds 1 :fix-attempts nil :defects-settled 0
                             :findings-remaining 3 :findings-kept 0
                             :in-flight {:round 1 :phase "fix"}})]
    (is (str/includes? (:headline p) "(unknown repairs dispatched)"))
    (is (str/includes? (:headline p) "3 still open")
        "what the settled entry derived is published as the fact it is")
    (is (= "unknown" (:fix-attempts p))))
  (is (= 0 (:fix-attempts (analysis/payload (assoc a-run :fix-attempts nil))))
      "a finished run's absent count is nothing to report, as it always was"))

(deftest a-settled-run-a-later-record-replaced-is-not-called-a-memory-gap
  (let [h (:headline (analysis/payload {:run-id "review-x" :status "orphaned"
                                        :rounds 1 :reviewed-ws-id "ws-1"
                                        :review-entry {:ledger "superseded"}}))]
    (is (str/includes? h "had already written its own record, which stands"))
    (is (not (str/includes? h "inherits the one before it")))))

(deftest the-headline-says-when-the-machinery-was-stale
  ;; Nine analyses in one day re-filed defects main had already fixed, because
  ;; the run's own report said which revision ran and not that it was behind.
  (let [stale {:root "/n/src" :rev "abc" :lacks ["5969d23d Hand a refused amendment back"]}]
    (doseq [run [(assoc a-run :machinery stale)
                 (assoc a-run :loop :design :machinery stale)]]
      (is (str/includes? (:headline (analysis/payload run)) "5969d23d")
          "the headline is the analysis session's whole briefing, so the lag has to be in it"))
    (is (not (str/includes? (:headline (analysis/payload (assoc a-run :machinery {:root "/n/src" :rev "abc" :lacks []})))
                            "warning"))
        "a copy current with main on the loop is not worth a line")))

(deftest a-capped-record-run-says-in-its-headline-what-the-cap-fell-between
  ;; 'max-iters · 3 rounds, 3 judged · 1 amended' was the whole headline of a run whose last round
  ;; had overturned a sufficient verdict and left two findings unamended; the analysis read it as
  ;; an ordinary cap.
  (let [h (:headline (analysis/payload (assoc a-design-run :status :max-iters
                                              :cap "round 3 was the second reading of round 2's sufficient verdict and overturned it, 2 findings open"
                                              :amend-prompt "/runs/r/amend-prompt-round-3.md")))]
    (is (str/includes? h "Cap: round 3 was the second reading"))
    (is (str/includes? h "Amend prompt the run did not reach: /runs/r/amend-prompt-round-3.md")))
  (is (not (str/includes? (:headline (analysis/payload a-design-run)) "Cap:"))))

(deftest a-cap-left-on-owed-readings-lists-them-in-the-headline
  ;; 'capped one clean reading short' and 'capped while open' were one headline.
  (let [p (analysis/payload (assoc a-run :status :owed-second-reading
                                         :owed-reading {:read-once ["domain-guard" "stack"]}))]
    (is (str/includes? (:headline p) "Owed a second reading: domain-guard, stack")))
  (is (not (str/includes? (:headline (analysis/payload a-run)) "Owed a second reading"))))

(deftest an-undispatched-ruling-is-in-the-headline-with-its-sweep
  (let [p (analysis/payload (assoc a-run :ruled-not-dispatched
                                   [{:id "14d31b83" :owner-layer "transport" :sweep true}]))]
    (is (str/includes? (:headline p) "Ruled, never dispatched: 14d31b83 (transport, sweep)"))))

(deftest a-record-run-headline-says-which-readings-and-runs-it-continued
  ;; Watched: 'sufficient · 1 round, 1 judged · 0 amended' was the whole headline of a run whose
  ;; one round paired six single readings from an interrupted run's entry; the analysis had to
  ;; rebuild from the ledger why a 1-round run was allowed to stop.
  (let [h (:headline (analysis/payload (assoc a-design-run :loop :baseline :status :sufficient
                                              :continued {:paired {34 ["a" "b" "c"] 50 ["d"]}
                                                          :contradicted [{:id "shape" :seq 154}]
                                                          :continues [{:run-id "baseline-loop-dead" :status "interrupted"}]})))]
    (is (str/includes? h "Continues: baseline-loop-dead (interrupted)"))
    (is (str/includes? h "Paired: 3 single readings from entry 34, 1 single reading from entry 50"))
    (is (str/includes? h "Contradicts read-once: shape (entry 154)")))
  (let [h (:headline (analysis/payload a-design-run))]
    (is (not-any? #(str/includes? h %) ["Continues:" "Paired:" "Contradicts read-once:"])
        "a run that continued nothing says nothing of it")))

(deftest a-record-run-headline-says-when-it-judged-past-a-newer-entry-or-a-design-premise-moved
  ;; Watched: a baseline run named entry 4 while entry 6 superseded it, and another judged entry
  ;; 29 under a design citing 21; both headlines read as ordinary sufficient runs.
  (let [h (:headline (analysis/payload (assoc a-design-run :loop :baseline :status :sufficient
                                              :subject {:seq 4 :named? true :newest-at-start 6
                                                        :skipped {:seq 6 :supersedes-subject? true}})))]
    (is (str/includes? h "Skipped: entry 6 supersedes entry 4, the one judged (named by the caller), and was the newest baseline when the run started")))
  (let [h (:headline (analysis/payload (assoc a-design-run :loop :baseline :status :sufficient
                                              :subject {:seq 29 :named? false :newest-at-start 29
                                                        :premise {:design-seq 28 :cites 21 :moved? true}})))]
    (is (str/includes? h "Premise moved: the standing design (entry 28) cites baseline entry 21; this run judged entry 29")))
  (let [h (:headline (analysis/payload (assoc a-design-run :loop :baseline :status :sufficient
                                              :subject {:seq 4 :named? true :newest-at-start 6
                                                        :skipped {:seq 6 :supersedes-subject? false}
                                                        :premise {:design-seq 3 :cites 4}})))]
    (is (not-any? #(str/includes? h %) ["Skipped:" "Premise moved:"])
        "a newer neighbour of another area and a design citing the judged entry ask nothing of a person")))

(deftest a-diff-run-headline-says-how-the-stack-stands-against-the-last-entry
  (let [h (:headline (analysis/payload (assoc a-run :previous-stack
                                              {:seq 30 :layers [{:label "domain" :patch-hash "4e746c49"}]
                                               :line "added transport · reverted domain (4e746c49→b435bc54)"})))]
    (is (str/includes? h "Stack since entry 30: added transport · reverted domain (4e746c49→b435bc54)")))
  (let [h (:headline (analysis/payload (assoc a-run :previous-stack {:seq 30})))]
    (is (str/includes? h "Stack since entry 30: that entry kept no layers")
        "an entry from before entries kept layers is said to be one, not read as an empty stack"))
  (is (not (str/includes? (:headline (analysis/payload a-run)) "Stack since"))
      "a first run on a workstream has nothing to stand against"))

(deftest a-diff-run-headline-says-how-the-stack-moved-across-the-run-itself
  ;; ws-20261018-59fd9f: against a dry run's entry, "Stack since" showed only R1's starting
  ;; hashes; where the run ended was nowhere in the headline.
  (let [h (:headline (analysis/payload (assoc a-run
                                              :previous-stack {:seq 30 :line "reverted tab (44d5ee73→ef796d3c)"}
                                              :run-stack {:line "changed tab (ef796d3c→1ebf8a08)"})))]
    (is (str/includes? h "Stack since entry 30: reverted tab (44d5ee73→ef796d3c)\nStack across this run: changed tab (ef796d3c→1ebf8a08)")))
  (is (not (str/includes? (:headline (analysis/payload a-run)) "Stack across"))
      "a run whose rounds named no layer says nothing about the stack"))

(deftest a-review-of-a-closed-workstream-says-so
  ;; explore/identity: the run appended :review and :design-verdict after entry 62 closed the
  ;; workstream :done, and the headline was silent on it.
  (is (str/includes? (:headline (analysis/payload (assoc a-run :ws-closed {:outcome "done" :seq 62})))
                     "Reviewing a closed workstream (done, entry 62)"))
  (is (not (str/includes? (:headline (analysis/payload a-run)) "closed workstream"))))

(deftest coverage-names-layers-paired-with-an-earlier-runs-reading
  ;; document-structure: two layers converged on one reading paired with another run's, and
  ;; `0 carried from an earlier run` implied none had.
  (is (str/includes? (:headline (analysis/payload (assoc a-run :targets-paired 2)))
                     "Coverage: 3 targets read this run (2 paired with an earlier run's reading), 5 carried")))

(deftest a-standing-verdicts-advice-is-on-the-open-side-of-the-headline
  ;; A sound verdict named two live-run-only premises in :needs and the branch
  ;; merged with no entry ever answering them.
  (let [p (analysis/payload (assoc a-run :design-verdict "sound"
                                  :verdict-advice "Is this the Phase 1 or the Phase 2 boundary?"))]
    (is (str/includes? (:headline p) "verdict advice owed a person · ")
        "advice nothing routes is owed until someone answers it")
    (is (str/includes? (:headline p) "Design: sound\nDesign asks: Is this the Phase 1 or the Phase 2 boundary?")
        "the question travels with the verdict it qualifies, or a clean run reads as finished")
    (is (true? (:verdict-advice p)))))
