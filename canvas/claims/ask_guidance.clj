(ns canvas.claims.ask-guidance
  "The claims the ask-guidance design (workstream ws-20261126-e8839b) commits nido to, declared
   where they live on: every question the core puts to the person is briefed from
   resources/asking/ and its question form is checked where it enters the core. Each Claim's name
   is the claim's id, its docstring the statement, and its :reads the elements it is about."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.report :refer [validate-event]]
            [canvas.coordinator.report.ask :refer [guidance]]
            [canvas.core.ask-tool :refer [core-ask-tool]]
            [canvas.core.buffer :refer [core-buffer brief]]
            [canvas.core.domain :refer [core-domain decide ask-problems]]
            [canvas.core.executor-claude :refer [hook-decision]]))

(Claim one-asking-source
  "The ask tool's description carries the asking rules as read from resources/asking/ — ask.md, then the core addendum — with no second hand-written copy of that briefing in src/nido/core; a field's description and a refusal's instruction state only that field's own form."
  {:evidence "round" :owner core-ask-tool :reads [canvas.core.ask-tool/briefing canvas.core.ask-tool/content] :kind "guarantee" :source "judged"})

(Claim one-asking-source-in-buffer
  "raise_operator_ask's description and the conductor brief's asking lines carry the asking rules as read from resources/asking/ — ask.md, then the core addendum — and no hand-written copy of them."
  {:evidence "round" :owner core-buffer :reads [brief canvas.core.buffer/mcp-server] :kind "guarantee" :source "judged"})

(Claim one-asking-source-ledger
  "guidance reads the same resources/asking/ask.md for the ledger path."
  {:evidence "round" :owner canvas.coordinator.report.ask/report-ask :reads [guidance canvas.coordinator.report.ask/report-ask] :kind "guarantee" :source "judged"})

(Claim ask-md-serves-both-paths
  "The ask.md guidance names, for each part of a question (the question, its context, a recommendation, what follows, the options, several questions), the field it is written in on a ledger record and on a core ask, so the same text is correct for both authors; an addendum adds only what its path alone has."
  {:evidence "round" :owner canvas.coordinator.report.ask/report-ask :reads [guidance canvas.coordinator.report.ask/report-ask] :kind "guarantee" :source "judged"})

(Claim recommendation-optional
  "decide admits an operator ask or a conductor stop without a recommendation, and requires explored."
  {:evidence "round" :owner decide :reads [decide] :kind "guarantee" :source "judged"})

(Claim recommendation-optional-ask-tool
  "The ask tool's schema does not require recommendation, and requires explored."
  {:evidence "round" :owner core-ask-tool :reads [core-ask-tool] :kind "guarantee" :source "judged"})

(Claim recommendation-optional-raise
  "raise_operator_ask's schema does not require recommendation, and requires explored."
  {:evidence "round" :owner canvas.core.buffer/mcp-server :reads [canvas.core.buffer/mcp-server] :kind "guarantee" :source "judged"})

(Claim explored-is-context-only
  "The schemas describe explored as only the context the answer depends on, and say it never tells
   how the question reached the person — no review-loop history, round counts, or who escalated or
   stopped."
  {:evidence "round" :owner core-ask-tool :reads [core-ask-tool] :kind "guarantee" :source "judged"})

(Claim core-ask-form-checked
  "ask-problems yields, for an ask's content, one instruction per violation of its form, each
   naming its field: the headline question or an entry of questions that is not one line of at most
   240 characters ending in '?', and an option, the ask's own or an entry's, that says no
   consequence. decide ends a turn reporting an ask with any such problem :failed, with them in its
   detail; and it refuses :raise-operator-ask and :raise-conductor-stop whose content has any such
   problem, or is missing explored, or has neither options nor questions, naming each under
   :problems — but a conductor's own call, judged when its turn reported it, is raised as recorded
   whatever its options say, and on a workstream closed :between-phases, where no conductor writes a
   unit's call into a decision, an ask is refused only over the form of its questions."
  {:evidence "round" :owner core-domain :reads [ask-problems decide] :kind "guarantee" :source "judged"})

(Claim hook-denies-malformed
  "hook-decision answers an unanswered ask call whose content has problems under core-domain's ask-problems with a deny whose reason is those instructions, and defers one with none; the resolved call is allowed."
  {:evidence "round" :owner hook-decision :reads [hook-decision] :kind "guarantee" :source "judged"})

(Claim conductor-tightens-raised-asks
  "The brief, through the core addendum, tells the conductor that raising a unit's ask means
   rewriting it to ask.md's rules — which is what drops its provenance and filler — rather than
   carrying its text over, while keeping each decision as its own question with its options; it
   points at ask.md for those rules rather than restating them, and no longer says to carry the ask
   over as the unit wrote it."
  {:evidence "round" :owner brief :reads [brief] :kind "guarantee" :source "judged"})

(Claim one-question-cap
  "The question cap ask-problems enforces is the cap ask.md states."
  {:evidence "round" :owner core-domain :reads [ask-problems core-domain] :kind "guarantee" :source "judged"})

(Claim one-question-cap-ledger
  "The question cap the ledger's write contract enforces in validate-event is the cap ask.md states."
  {:evidence "round" :owner canvas.coordinator.report/coordinator-report :reads [validate-event canvas.coordinator.report/coordinator-report] :kind "guarantee" :source "judged"})

