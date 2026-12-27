(ns canvas.claims.qa-stage
  "The claims the qa-stage design (workstream ws-20261126-89b0fe, design at ledger entry 39) commits
   nido to, declared where they live on: a workstream's QA plan and QA walks as checked records, one
   QA reading over them, that reading gating the release candidate in a project that declares :qa,
   and a QA stage on the spine. The landing brief it rendered from the plan alone is now rendered
   with what the plan's walks recorded — canvas.claims.qa-walk-report — and the one QA reading's
   state rule is canvas.claims.qa-walk-supersede's, the newest walk deciding. Each Claim's name is the
   claim's id, its docstring the statement, and its :reads the elements it is about."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.reading.pipeline :as position]
            [canvas.coordinator.lane.drive :refer [arc lane-pipeline]]
            [canvas.coordinator.record.standing :refer [record-standing]]
            [canvas.coordinator.record.workstream :refer [record-workstream]]
            [canvas.coordinator.report :refer [coordinator-report]]
            [canvas.core.buffer :refer [core-buffer]]
            [canvas.platform.project :refer [platform-project]]
            [canvas.tasks.nido-workstream :refer [entry-add* screenshot-add* show*]]
            [canvas.ui.surface :refer [arc-mark ui-components-state]]))

(Claim qa-records-are-checked
  "A QA plan and a QA walk are registered record kinds, parsed at the append: a :product plan carries at least one step, a :none plan carries its reason, step ids are unique in a plan, and a walk is refused unless the plan it cites is a :product plan and the walk gives exactly one result for every step id of it, each result naming at least one screenshot digest; a result is :pass or a failing one — :fail, or :blocked for a step the walk could not carry out, which everything reading the walk counts as not passed."
  {:evidence "round" :owner coordinator-report :reads [coordinator-report canvas.coordinator.report/parse-event canvas.coordinator.report/EntryKind] :kind "guarantee" :source "judged"})

(Claim qa-records-are-checked-screenshots
  "`bb nido:workstream:screenshot:add` keeps a file's bytes through core-images' put! under the nido home's QA screenshot root, `qa/screenshots/`, and prints their digest."
  {:evidence "round" :owner canvas.tasks.nido-workstream/nido-workstream :reads [canvas.tasks.nido-workstream/nido-workstream screenshot-add*] :kind "guarantee" :source "judged"})

(Claim qa-records-are-checked-digest
  "Whether a walk's screenshots are kept is checked by the task layer, not by the ledger: `bb nido:workstream:entry:add` refuses, before it appends, a walk naming a digest core-images' fetch finds nothing kept for under the QA screenshot root."
  {:evidence "round" :owner canvas.tasks.nido-workstream/nido-workstream :reads [canvas.tasks.nido-workstream/nido-workstream entry-add*] :kind "guarantee" :source "judged"})

(Claim qa-is-readable
  "QA plans and walks are appended through `bb nido:workstream:entry:add`, and `bb nido:workstream:show` prints, for any workstream and whichever entry is newest, its QA reading, whether its change is product-facing — :product or :none from the plan that reading stands on, or `unclassified` where no plan cites its QA yardstick (qa-yardstick: the governing design, or for a drain slice the batch plan it was started from) — and that plan's sections and steps."
  {:evidence "round" :owner canvas.tasks.nido-workstream/nido-workstream :reads [canvas.tasks.nido-workstream/nido-workstream show* entry-add*] :kind "guarantee" :source "judged"})

(Claim qa-declared-per-project
  "A project takes on the QA stage only by a :qa declaration on its registry entry, read through one platform-project accessor that refuses an unrecognised value by name; every workstream opened or activated in a project without one reads :off, and one that records no such binding reads the stage as owed."
  {:evidence "round" :owner platform-project :reads [platform-project] :kind "guarantee" :source "judged"})

(Claim qa-gates-the-candidate
  "A QA reading of :owed or :failed keeps a workstream off :reviewed and off every standard-arc position a change is landed from — :land-granted, :release-candidate and :published — whether or not its implementation review passed or a merge grant is unspent. With the implementation review passed, :owed places :qa-owed, next :walk-qa, where the newest plan citing the governing design, or on a drain's slice its batch, is a :product plan, and :qa-unplanned, next :plan-qa, where it is not — both in :authoring mode, and both next actions in spine stage :qa. On the standard recipe, where a :review stands in the trail but the implementation review has not passed — as after a build recorded since it — :owed places :implemented, next :review-implementation; save where that review, recorded after the newest build, ended :agent, which places :review-owed (implementation-review's a-review-owing-the-agent-holds-the-landing). A drain's slice whose review does not stand as passed is placed as [canvas.claims.qa-walk-supersede/no-slice-lands-under-a-review-that-has-not-passed] says. :failed places :qa-failed, next :address-qa in :working-copy mode, in spine stage :implementation. Under :off, :not-applicable or :passed the fold places what it places today."
  {:evidence "round" :owner position/reading-pipeline :reads [position/reading-pipeline position/of] :kind "guarantee" :source "judged"})

(Claim qa-stage-drawn-or-greyed
  "The spine is intent, design, implementation, qa; a baseline record, which an older ledger's survey wrote, is grouped under :design. Which stage a record is grouped in is its kind's, apart from the spine stage of the next action that writes it: :qa-walk entries belong to :qa and :qa-plan entries to :design, whichever action wrote the plan. A workstream whose QA reads :off or :not-applicable has :qa in a sixth state, :off — never :skipped or :ahead; every other workstream has :qa by the arc's existing rule from its position's stage, as every spine stage is."
  {:evidence "round" :owner lane-pipeline :reads [lane-pipeline arc canvas.coordinator.lane.drive/stage-of] :kind "guarantee" :source "judged"})

(Claim qa-stage-drawn-or-greyed-mark
  "arc-mark gives the :off stage state its greyed mark and words, and an arc row takes every stage state's glyph from arc-mark; the colours of the other states are the stylesheet's, by the row's class, and no row writes one of its own."
  {:evidence "round" :owner ui-components-state :reads [ui-components-state arc-mark] :kind "guarantee" :source "judged"})

(Claim conductor-told-qa
  "The conductor learns what is owed from the pipeline's next-action stage, worded per stage, including :walk-qa and :address-qa; both its standing rule and its :review-implementation direction say a workstream is a release candidate once the implementation review converges and its QA passes or does not apply, and neither calls a converged review a release candidate by itself."
  {:evidence "round" :owner core-buffer :reads [core-buffer] :kind "guarantee" :source "judged"})
