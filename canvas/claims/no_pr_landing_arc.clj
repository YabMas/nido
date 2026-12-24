(ns canvas.claims.no-pr-landing-arc
  "The claims the no-PR landing arc design commits nido to: whether a change still owes a pull
   request is the landing's question, so on a project whose landing names no PR a recorded
   implementation review makes the working copy landable and the draft-PR step drops out of the
   arc, while PR-landing projects are placed as before.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.reading.pipeline :as position]
            [canvas.coordinator.lane.drive :refer [lane-pipeline of]]
            [canvas.coordinator.lane.landing :refer [names-pr?]]
            [canvas.core.buffer :refer [brief]]
            [canvas.ui.surface :refer [ui-components-state]]))

(Claim landable-is-the-landings-question
  "of reads a project's landing only as lane-landing's names-pr? answer, a refusal read as PR-landing. A change is landable when a :pr-opened stands in the trail, or — where the landing names no PR — when a :review stands in the trail. For a workstream class-position places on the standard arc (no drain or slice), with closure, blockers, findings, retraction, re-entry, QA, an implementation review that owes the agent (:review-owed) a current landing refusal (:landing-refused) and an Establish workstream's decidable proposal (:establish-proposed) not deciding: landable under an unspent :merge grant is :land-granted; landable with the implementation review passed is :release-candidate; landable otherwise is :published, whose next stage is :review-implementation; a :review in the trail that is not landable — only where the landing names a PR — is :reviewed."
  {:evidence "test" :owner of :reads [of] :kind "guarantee" :source "judged"})

(Claim no-pr-step-without-a-pr-landing
  "Where a project's landing names no PR, no answer of of names :publish-draft-pr as the next stage. Everything that already outranks the landing still does — closure, an unanswered blocker, open findings, a drain's or a slice's own recipe, a retraction, QA that holds, an implementation review that owes the agent (:review-owed, whose next stage addresses its findings) a current landing refusal (:landing-refused, whose next stage clears or answers it) and an Establish workstream's decidable proposal (:establish-proposed, the person's :decide-establish) — and only where none of them decides, a :review standing in the trail places the workstream at :release-candidate, or :land-granted under the grant, whose next stage is :land, or, where that review did not pass, at :published, whose next stage is :review-implementation."
  {:evidence "test" :owner of :reads [of] :kind "guarantee" :source "judged"})

(Claim no-pr-step-without-a-pr-landing-brief-and-procedure
  "Where the landing a workstream's recipe is bound to names no PR, no conductor brief core-buffer writes directs /prepare-draft-pr."
  {:evidence "test" :owner lane-pipeline :reads [of lane-pipeline] :kind "guarantee" :source "judged"})

(Claim landing-bound-with-the-recipe
  "A project that changes its landing moves no workstream already bound to the landing it had."
  {:evidence "test" :owner lane-pipeline :reads [of lane-pipeline] :kind "guarantee" :source "judged"})

(Claim published-placed-by-what-lands
  "The record that places :published is the newest :pr-opened standing in the trail, else, where the landing names no PR, the newest :review standing in it."
  {:evidence "round" :owner position/reading-pipeline :reads [position/of position/reading-pipeline] :kind "guarantee" :source "judged"})

(Claim published-worded-without-a-procedure
  "position-chip and status-heading word a position from ui-components-state's one position-label table, keyed by position alone, and that table's words for :published name no pull request: they say its review has not passed. The TUI's board row prints the position keyword and is left as it is: :published names no PR."
  {:evidence "round" :owner ui-components-state :reads [ui-components-state] :kind "guarantee" :source "judged"})
