(ns canvas.claims.design-stop-ask
  "The claims the design-stop-ask design (workstream ws-20261206-fea9aa) commits nido to: a design
   review run that stops for the person asks one clearly stated question with its answers as
   branches to pick, in the judges' own words, and nothing about the run that asked it. Each
   Claim's name is the claim's id, its docstring the statement, and its :about the elements it is
   about."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.report :refer [coordinator-report]]
            [canvas.review.record :refer [review-record reconcile-asks settle-run-asks!]]))

(Claim judge-poses-branches
  "A design judge poses each question it asks or keeps as one sentence stating the decision, with
   its context and its branches (the one its derivation supports marked) apart from it, and the
   decision parse refuses a posed question the blocker contract would refuse as a blocker's
   question, or one naming a ledger entry, question id, run or round."
  {:about [review-record coordinator-report] :evidence "round" :reads [review-record coordinator-report] :kind "guarantee" :source "judged"})

(Claim stop-poses-the-rest
  "Before a stop writes its blocker, every question it asks whose words no judge posed under
   [judge-poses-branches]'s parse, and a reviewed design :summary breaking that parse's rule, is
   posed by a design judge under the same parse; a stop whose posing fails twice writes no blocker
   and ends the run failed, naming them."
  {:about [review-record settle-run-asks!] :evidence "round" :reads [review-record settle-run-asks!] :kind "guarantee" :source "judged"})

(Claim reconcile-keeps-judge-words
  "The reconciling read writes no words: each entry it keeps — merged ids included — is asked as
   the question, context and branches of the one of its ids the read names, in that judge's words."
  {:about [reconcile-asks] :evidence "round" :owner reconcile-asks :reads [reconcile-asks] :kind "guarantee" :source "judged"})

(Claim stop-asks-the-question
  "A design run's stop blocker — reconciled or not — asks each question it puts by that question's
   own one sentence, with its branches as options (the recommended one marked) beside free text and
   its context as what the person reads under it; one question's branches sit top-level beside
   :needs, several questions' on each :questions entry, as [gate-reads-blocker-questions] needs to
   offer them as picks; nothing it shows the person names the run, its round, a ledger entry or a
   question id, or says why the run stopped for them — those stay on :design-ask."
  {:about [review-record settle-run-asks!] :evidence "round" :reads [review-record settle-run-asks!] :kind "guarantee" :source "judged"})

(Claim stop-summary-is-the-design
  "A design run's stop blocker's :summary — the context its questions share — opens with the
   reviewed design's own :summary, or its restatement by [stop-poses-the-rest], with an
   unreconciled stop's note that its questions were not checked against the person's earlier
   answers, and a one-question stop's context after it."
  {:about [review-record settle-run-asks!] :evidence "round" :reads [review-record settle-run-asks!] :kind "guarantee" :source "judged"})

(Claim stop-ask-shown
  "The change is shown by tests in test/nido/review/record_test.clj over reconcile-asks and
   stop-blocker — a reconciled and an unreconciled stop over judge questions carrying branches each
   yield a blocker that validates on write, whose questions are those sentences, whose options are
   those branches with the recommended one marked, and whose shown text names no run, round, entry
   or question id — and by one real design-run stop on the dashboard gate before landing, its
   question the heading and its branches clickable picks beside free text, drawn as the gate drew a
   blocker's options before f6ffa33e7, with the gate's Ask card unchanged."
  {:about [review-record settle-run-asks! reconcile-asks] :evidence "round" :reads [review-record settle-run-asks! reconcile-asks] :kind "guarantee" :source "judged"})
