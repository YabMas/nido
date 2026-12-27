(ns canvas.coordinator.record.drain
  "Self-spec: `nido.coordinator.record.drain` — a drain's records, and its slices' tie to it."
  (:require [canvas.vocab.claim :refer [Claim]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.reading.drain :as reading]
            [canvas.coordinator.reading.standing :as standing-reading]
            [canvas.coordinator.record.workstream :as workstream]
            [fukan.common.typing.malli]))

(Module record-drain
  "A drain's records: its charter, recipe versions, census readings, slice plans, slice roster, misfits and
   their answers, clearances and returns, residue items and their dispositions, open escalations, its mode and
   nido's landing grants under it, and exit observation, all on the drain's ledger, and each
   slice's birth and rebase entries naming its drain and recipe version. Where a drain and
   a slice stand is reading-drain's to say, handed the ledgers here: a slice's joins its own records
   with what its drain says of it and its units as record-workstream gives them, the core's grant and
   whether its landing failed. They are joined here, not composed by a caller, because each position is the one reading lane-pipeline places by, view-drains shows and
   coordinator-work's waits key on; a caller composing it would be a second derivation of it.

   READ, NEVER STORED. A workstream is a drain because its ledger holds a :drain birth entry, a
   slice because its ledger holds a :slice one; the recipe version is the seq of the :recipe entry. The
   roster is on the DRAIN's ledger, so a drain lists its slices from its own records."
  (Operation answer-misfit!
    "The coordinator's answer to an open misfit, by D7: {:as :design-change :design n} citing the drain's newer :design entry, {:as :disputed :rebuttal id}, {:as :moved :move n} citing the :moved entry that took the misfit's instance off its batch, or {:as :escalated :asks s} — which first appends, under the same lock, a :blocker on the drain asking s about the misfit, cited by the answer as :blocker. Refuses a :design that is no :design entry of the drain and a :move that is no :moved naming the misfit's instance. Answers the :misfit-answered seq."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:misfit-seq :any] [:answer :any]] :any]})
  (Operation approve-recipe!
    "The person's approval of a pending proposal: a :recipe carrying its recipe, whose seq is the new version. Refuses a proposal already approved or older than the current recipe. Answers the seq."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:proposal-seq :any]] :any]})
  (Operation approve-claim!
    "The person's approval of the drain's claim — the :design entry at seq `:design` — as design: a held claim's delta folded into the project's held design now and each holder its generics name stood in the project's standing design, in the same act, or the canvas commit that landed it cited. Refuses a seq that is not the claim pending on the drain, a held claim stating no generic, neither or both forms, and a closed drain. Answers the :claim-approved seq."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:approval :any]] :any]})
  (Operation pending-claim
    "The drain's claim waiting on the person: its newest :design entry stating :establishes written after its newest claim approval (or with none), stamped with :seq, or nil."
    {:signature [:=> [:catn [:w :any]] :any]
     :delegates [reading/pending-claim]})
  (Operation stated-generics
    "The generics a :design entry's own delta states, or nil when it states none: what approving a claim a held design takes needs."
    {:signature [:=> [:catn [:d [:maybe :map]]] [:maybe [:sequential :any]]]})
  (Operation approves-claim?
    "Whether the person's `answer` to an ask of `questions` approves the claim at :design seq `n`: the whole of it is `Approve claim #n`, or it answers those questions one by one and that is the choice of one."
    {:signature [:=> [:catn [:questions [:sequential :string]] [:answer [:maybe :string]] [:n :int]] :boolean]})
  (Operation claim-design
    "The :design entry the drain's newest claim approval cites — what the drain establishes — or nil while no claim is approved."
    {:signature [:=> [:catn [:w :any]] :any]})
  (Operation claim-holders
    "The holders the drain's approved claim establishes — the elements its :design names in `:establishes` — sorted; none while no claim is approved."
    {:signature [:=> [:catn [:w :any]] [:vector :string]]})
  (Operation census-of
    "A drain reading — the fabric's liveness reading of main — as a census over `holders`: the drain's generics are those the reading lists whose holder is one of them, its instances their claim rows. :bound counts them; one due or unread is :due, whatever was raised against it, and :remaining counts those; one the reading reads moot — the design does not ask the claim of it — is exempt, with why. :unbound names the instances of those generics the reading flags as having left their role while holding — of the current claim only: one whose held verdict is older than the drain's newest claim approval was retired with the changed claim. One whose element the reading, taken over the project's whole code, says is gone from the model is named under :absent instead. :generics carries each generic's statement, and :computed — present only when some are — the generics a rule answers rather than a judge, as the reading's generic or instance rows say."
    {:signature [:function [:=> [:catn [:reading :map] [:holders [:sequential :string]]] :map]
                 [:=> [:catn [:reading :map] [:holders [:sequential :string]] [:approved-at [:maybe :int]]] :map]]})
  (Operation claim-approval
    "The drain's newest :claim-approved, stamped with :seq, or nil while none is."
    {:signature [:=> [:catn [:w :any]] :any]
     :delegates [reading/claim-approval]})
  (Operation censuses
    "Every census reading, oldest first."
    {:signature [:=> [:catn [:w :any]] :any]})
  (Operation charter
    "The drain's :drain birth entry, or nil for a workstream that is no drain."
    {:signature [:=> [:catn [:w :any]] :any]})
  (Operation clear-slice!
    "The coordinator clearing a slice of this drain for landing. An instance it leaves behind is moved off its batch, never named here. Answers the :slice-cleared seq."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:slice-ws-id :any]] :any]})
  (Operation cleared?
    "Whether the slice `slice-ws-id` stands cleared."
    {:signature [:=> [:catn [:w :any] [:slice-ws-id :any]] :any]
     :delegates [reading/cleared?]}
    (Claim a-return-withdraws-the-clearance
      "cleared? answers a slice cleared exactly when its drain's ledger holds a :slice-cleared of it, written since the phase the slice is in was opened, and no :slice-returned of it newer than the newest of those: a return withdraws every clearance given before it, a clearance given after it stands, and one given for an earlier phase clears nothing of the next."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation standing-returns
    "The :slice-returned entries of a slice newer than its newest clearance, oldest first."
    {:signature [:=> [:catn [:w :any] [:slice-ws-id :any]] :any]
     :delegates [reading/standing-returns]})
  (Operation unreturnable
    "Why a slice of drain `w` may not be returned to its conductor now, or nil when it may."
    {:signature [:=> [:catn [:project :project/id] [:w :any] [:slice-ws-id :any]] [:maybe :string]]}
    (Claim only-an-open-slice-not-landing-is-returnable
      "unreturnable answers a reason for each of these, and nil otherwise: the drain is closed; the workstream is no slice of the drain; the slice stands landed, or a unit of it is merged and none is open; the slice is closed; its landing is under way as landing-grants reads it — a held :merge grant, the person's or nido's, whose landing has not failed."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation return-slice!
    "The coordinator returning a slice of this drain to its own conductor with a note on what it still owes. Answers the :slice-returned seq."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:slice-ws-id :any] [:note :any]] :any]}
    (Claim a-return-is-the-coordinators-word-and-no-grant
      "return-slice! appends one :slice-returned holding the slice, the note and :by :coordinator — an entry with no place for a grant or for the person's name — and refuses, appending nothing, a blank note and any slice unreturnable, read under the drain's append lock, gives a reason for."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation drain-of
    "The ws-id of the drain a slice belongs to, or nil for a workstream that is no slice."
    {:signature [:=> [:catn [:w :any]] :any]})
  (Operation drain?
    "Whether `w` is a drain: its ledger holds a :drain birth entry."
    {:signature [:=> [:catn [:w :any]] :any]
     :delegates [standing-reading/drain?]})
  (Operation exit-observed
    "The :exit-observed entry, or nil."
    {:signature [:=> [:catn [:w :any]] :any]})
  (Operation newest-census
    "The newest census reading citing the current recipe, or nil."
    {:signature [:=> [:catn [:w :any]] :any]
     :delegates [reading/newest-census]})
  (Operation observe-exit!
    "The exit observed against the newest census under the current recipe, which must read zero — every instance of the claim live on main, or exempt (exit-holds?) — `by` the person, or by nido closing a drain that is autonomous, refused on a supervised one. A drain owing a graduation (graduation-owed) is refused unless `graduated` names the commit that made it, and one owing none is refused a `graduated`; the observation names the graduation commit, given or recorded. A given commit settles only the generics `checked` says the lane checked it replaces. Answers the :exit-observed seq."
    {:signature [:function
                 [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:by [:enum :person :nido]]] :any]
                 [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:by [:enum :person :nido]] [:graduated [:maybe :string]]] :any]
                 [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:by [:enum :person :nido]] [:graduated [:maybe :string]] [:checked [:maybe [:sequential :string]]]] :any]]})
  (Operation graduation-claim
    "The id of the claim a graduation commit states beside the law replacing computed generic `g`: <g>-graduated, in the generic's namespace — that the law enforces of every element in the generic's role what the generic's instances did."
    {:signature [:=> [:catn [:g :string]] :string]})
  (Operation graduation
    "The :graduated entry recording the drain's graduation under its current claim — the newest written after its newest claim approval — stamped with :seq, or nil."
    {:signature [:=> [:catn [:w :any]] :any]})
  (Operation graduation-owed
    "The computed generics the drain's exit owes a graduation to a law for (D9), sorted: every generic a census since its newest claim approval read computed. Only a canvas drain — its claim approved by the canvas commit that landed it — owes one; none once a :graduated since that approval records it."
    {:signature [:=> [:catn [:w :any]] [:vector :string]]
     :delegates [reading/graduation-owed]})
  (Operation record-graduation!
    "The coordinator's :graduated: the canvas-only commit on main naming the drain that replaced each computed generic it owes a graduation for with a law, which the lane has checked, and those generics — only those `checked` names, when given, since the ledger may move between the lane's reading and this one. Refuses a closed drain and one owing none. Answers its seq."
    {:signature [:function
                 [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:commit :string]] :any]
                 [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:commit :string] [:checked [:maybe [:sequential :string]]]] :any]]})
  (Operation open-misfits
    "The misfits no :misfit-answered names."
    {:signature [:=> [:catn [:w :any]] :any]})
  (Operation rulings
    "What the coordinator ruled on the instances a slice met misfits at, by instance: the :rebuttal of the newest answer to a misfit of that slice there, where that answer disputes it. A later answer of another kind ends it; an open misfit answers nothing."
    {:signature [:=> [:catn [:w :any] [:slice-ws-id :any]] [:map-of :string :string]]})
  (Operation open-plans
    "The plans no start has consumed and none has withdrawn or replaced."
    {:signature [:=> [:catn [:w :any]] :any]})
  (Operation open-escalations
    "The drain's open escalations: its :blocker entries, oldest first, that no :blocker-answered names."
    {:signature [:=> [:catn [:w :any]] :any]})
  (Operation pending-proposals
    "The proposals no approval has taken — newer than the current recipe, none approved since."
    {:signature [:=> [:catn [:w :any]] :any]
     :delegates [reading/pending-proposals]})
  (Operation plan-slice!
    "The coordinator's :slice-planned: a batch of the drain's due instances — or the drain's graduation, whose batch is the graduation claim of each generic it owes one for, refused when it owes none. Refuses one planned from any census but the newest citing the current recipe, naming an instance that census does not read due, resting on anything but a plan of this drain, or replacing a plan that is not open. Answers its seq."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:arg2 :any]] :any]})
  (Operation plans
    "Every slice plan on the drain, oldest first, each marked with how it stands: `:started` (a start cites it, `:slice` naming the workstream), `:withdrawn`, `:replaced` (a newer plan replaces it), or `:open`."
    {:signature [:=> [:catn [:w :any]] :any]})
  (Operation propose-recipe!
    "The coordinator's :recipe-proposed, citing as :claim the drain's newest claim approval — the claim it is a method for. Refuses a drain whose claim is not approved. Answers its seq."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:arg2 :any]] :any]})
  (Operation rebase-slice!
    "Move a slice to its drain's current recipe: a :slice-rebased citing it, when the slice runs an older one. Answers the version the slice now runs under."
    {:signature [:=> [:catn [:project :project/id] [:slice-ws-id :any]] :any]})
  (Operation recipe
    "The drain's current recipe — its newest :recipe entry, stamped with :seq — or nil."
    {:signature [:=> [:catn [:w :any]] :any]
     :delegates [reading/recipe]})
  (Operation record-census!
    "nido's census reading (census-of) under the recipe it cites, which must be the current one. Answers its seq."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:arg2 :any]] :any]})
  (Operation refuse-start!
    "lane-drain's :start-refused of a plan whose rested-on work cannot be read or merged, once per plan. Answers its seq, or nil when it was refused already."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:arg2 :any] [:arg3 :any] [:arg4 :any]] :any]})
  (Operation refused-plans
    "The seqs of the plans whose start lane-drain refused; a replacing plan is a new seq."
    {:signature [:=> [:catn [:w :any]] :any]})
  (Operation record-misfit!
    "A slice's :misfit on its drain: an instance of its batch the recipe does not establish as it stands. Refuses a slice of another drain and an instance its batch does not hold. Answers its seq."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:arg2 :any]] :any]})
  (Operation moves
    "Every move of an instance the coordinator recorded, oldest first: {:instance :from :to}, :from the plan it took the instance off, :to a plan, :closing or :out. A move never unbinds."
    {:signature [:=> [:catn [:w :any]] :any]})
  (Operation batch-held
    "The instances plan `plan`'s batch still holds: its instances, in its order, less exactly those a move took off it, wherever the move sent them. The one reading of a slice's scope: its brief, its review's must-hold and its readiness read it."
    {:signature [:=> [:catn [:w :any] [:plan :any]] [:vector :string]]
     :delegates [reading/batch-held]})
  (Operation moved-to
    "Each moved instance's newest destination — a plan, :closing or :out."
    {:signature [:=> [:catn [:w :any]] [:map-of :string :any]]})
  (Operation move-instance!
    "The coordinator moving an instance between batches — off a plan whose batch holds it, or from no batch when the newest census reads it due — to another plan naming it, the closing batch or out of every batch. A move never unbinds: the instance stays due in the drain's reading. Answers its seq."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:move :any]] :any]})
  (Operation unbatched
    "The due instances of the drain's newest census no started batch holds — its residue, derived — a batch whose slice closed without landing holding none."
    {:signature [:function
                 [:=> [:catn [:project :project/id] [:w :any]] [:vector :string]]
                 [:=> [:catn [:project :project/id] [:w :any] [:census [:maybe :map]]] [:vector :string]]]})
  (Operation moved-out-due
    "The instances moved out of every batch that the newest census still reads due: why a drain whose batches all landed has not exited."
    {:signature [:=> [:catn [:w :any]] [:vector :string]]})
  (Operation newly-unbound
    "The instances the drain's newest census reads unbound that an earlier one did not — the census before it, or the one at :since, the last its coordinator was told of — what its coordinator is woken for, once."
    {:signature [:function [:=> [:catn [:w :any]] [:vector :string]] [:=> [:catn [:w :any] [:since :int]] [:vector :string]]]})
  (Operation exit-holds?
    "Whether the drain's exit holds: its newest census under the current recipe reads zero — every instance of its claim live on main, or exempt — and names no instance unbound. The one reading of a drain's exit."
    {:signature [:=> [:catn [:w :any]] :boolean]
     :delegates [reading/exit-holds?]})
  (Operation slice-birth
    "The slice's :slice birth entry — its drain, starting recipe version and plan — or nil."
    {:signature [:=> [:catn [:w :any]] :any]
     :delegates [reading/slice-birth]})
  (Operation slice-version
    "The recipe version a slice runs under: the newest of its birth's and its :slice-rebased entries' recipe seqs. nil for a workstream that is no slice."
    {:signature [:=> [:catn [:w :any]] :any]})
  (Operation slice?
    "Whether `w` is a slice: its ledger holds a :slice birth entry."
    {:signature [:=> [:catn [:w :any]] :any]
     :delegates [standing-reading/slice?]})
  (Operation slices
    "The drain's slices, from its own :slice-started entries: `{:ws-id :plan :started-at}`."
    {:signature [:=> [:catn [:w :any]] :any]})
  (Operation start-drain!
    "Mint a drain workstream: its :drain birth, naming what established the pattern (`{:ws-id …}` or `{:commit …}`) and the exit criterion. Whether the named workstream or commit exists is the caller's to check. Answers the new workstream's id."
    {:signature [:=> [:catn [:project :project/id] [:arg1 :any]] :any]})
  (Operation start-slice!
    "Start a slice from an open plan: refuse, naming what is missing, before anything is made when the drain has no recipe, no census under it, or the plan is not open; otherwise mint the slice workstream with its :slice birth and append the drain's :slice-started citing the plan. Answers the slice's ws-id."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:plan-seq :any] [:by :any]] :any]})
  (Operation startable
    "Why a slice may not start from `plan-seq` on drain `w` now — a string — or nil when it may: the drain must hold a recipe and a census citing it, and the plan must be open."
    {:signature [:=> [:catn [:w :any] [:plan-seq :any]] :any]})
  (Operation version
    "The drain's recipe version: the seq of its newest :recipe entry, or nil while it has none."
    {:signature [:=> [:catn [:w :any]] :any]
     :delegates [reading/version]})
  (Operation landing-outcome
    "How a slice landing Run ended, read from its slice's own records — never the merge lane's ticket ledger: :done once the slice stands landed or between phases, or once /drive-home reported its phase :complete; :awaiting-review, a failed landing, otherwise and for a turn that could not start or ran past its budget. The one reading of a landing Run's outcome."
    {:signature [:=> [:catn [:run :any] [:result :any]] :keyword]})
  (Operation withdraw-plan!
    "The coordinator withdrawing an open plan. Answers the entry's seq."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:plan-seq :any] [:why :any]] :any]})
  (Operation drain-placement
    "What places drain `w` on its recipe: its position, with the seqs of the records a person may owe a move over."
    {:signature [:=> [:catn [:w :any]] :map]
     :delegates [reading/drain-placement]})
  (Operation drain-position
    "Where drain `w` stands on the drain recipe — its drain-standing while that is :claim-proposed or :claim-owed, whatever proposal is pending; else :recipe-proposed while a proposal is pending; else :drain-closing when its drain-standing is :drain-exhausted, it is autonomous, its exit holds (exit-holds?) and it owes no graduation (graduation-owed); otherwise its drain-standing. The one reading of it: lane-pipeline places a drain by it, view-drains shows it and coordinator-work's :drain-pass wait keys on it."
    {:signature [:=> [:catn [:project :project/id] [:w :any]] :keyword]
     :delegates [reading/drain-position]})
  (Operation drain-standing
    "Where drain `w` stands beneath its pending proposals — :claim-proposed while pending-claim answers a claim, else :claim-owed while no claim-approval is, else :drain-chartered with no recipe version, else :awaiting-census with no census under it, :drain-exhausted at zero, :draining above — read off its records alone. The one reading of it: drain-position answers it whenever no proposal is pending, and view-drains marks the drain's phase step by it."
    {:signature [:=> [:catn [:w :any]] :keyword]
     :delegates [reading/drain-standing]})
  (Operation slice-position
    "Where slice `w` stands on the slice recipe, the first case that holds deciding: :slice-closed once its own ledger closed it for good, whatever its drain does; else :slice-landing while its landing is under way, as landing-grants reads it from the slice's units; else :slice-autonomous when its drain cleared it, is autonomous, holds fewer than three :landing-granted for it and record-workstream's slice-unlandable admits it; else :slice-cleared, :slice-reviewed, :slice-implemented, :implementing or :slice-started, off its records and its drain's. It joins those records and the drain's mode with the slice's units. The one reading of it: lane-pipeline places a slice by it, view-drains shows it and coordinator-work's :landing-under-way and :drain-pass waits key on it."
    {:signature [:=> [:catn [:project :project/id] [:w :any]] :keyword]
     :delegates [reading/slice-position workstream/said-by-drain workstream/units]})
  (Operation slice-placement
    "What places slice `w` on its recipe: its position, with whether its review passed against its batch as it is held now."
    {:signature [:=> [:catn [:project :project/id] [:w :any]] :map]
     :delegates [reading/slice-placement workstream/said-by-drain workstream/units]})
  (Operation recipes
    "Every :recipe entry, oldest first — each version of the drain's recipe, with the proposal it approved."
    {:signature [:=> [:catn [:w :any]] :any]})
  (Operation proposals
    "Every recipe proposal, oldest first, each marked with how it stands: :approved (a :recipe cites it), :rejected (a :recipe-rejected cites it, with its reason), :pending, or :passed-over (older than the current recipe and neither)."
    {:signature [:=> [:catn [:w :any]] :any]
     :delegates [reading/proposals]})
  (Operation misfits
    "Every misfit, oldest first, each with the answer that answered it, or none."
    {:signature [:=> [:catn [:w :any]] :any]})
  (Operation reject-proposal!
    "The person's rejection of a pending proposal, with their reason: a :recipe-rejected citing it. Refuses a proposal that is not pending. Answers the seq."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:proposal-seq :any] [:reason :any]] :any]})
  (Operation autonomy
    "Drain `w`'s mode, read off its ledger alone: autonomous — on claim c, running its current recipe version — while the newest of its :autonomy-granted and :autonomy-revoked entries is a grant citing claim c, c is its claim-approval and it has a recipe version; otherwise supervised — lapsed from the claim a grant cites when a newer claim was approved since, or from the recipe version a grant from before claims cites. A drain with neither entry is supervised."
    {:signature [:=> [:catn [:w :any]] :map]
     :delegates [reading/autonomy]})
  (Operation grant-autonomy!
    "The person's grant of autonomy: an :autonomy-granted citing the drain's claim approval as :claim and the recipe version it runs as :recipe. Refuses a drain whose claim is not approved, one with no version, a closed drain, and one already autonomous. Answers the seq."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] :any]})
  (Operation revoke-autonomy!
    "The person's return of the drain to supervised: an :autonomy-revoked. Refuses unless the newest of the drain's :autonomy-granted and :autonomy-revoked entries is a grant. Answers the seq."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] :any]})
  (Operation grant-landing!
    "nido's :landing-granted of a slice of an autonomous drain, naming the slice and nido. Refuses a slice that is no slice of the drain, a drain that is not autonomous, a slice that does not stand cleared, and a slice whose :landing-granted entries, counted under the drain's append lock, already number three. A renewal names the occurrence of the failed grant it spends. Answers the seq."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id] [:grant :any]] :any]}
    (Claim no-landing-requested-without-a-standing-clearance
      "grant-landing! refuses, appending nothing, a slice cleared? does not answer cleared under the drain's append lock."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation landing-grants
    "Slice `slice-ws-id`'s landing as drain `w` and the slice say it: every :landing-granted on the drain for it, oldest first, and whether its landing is under way — a unit of the slice holds a landing granted on it, and record-workstream's units answers no unit of the slice that holds it as failed: the grant is the slice's, so a failed turn of any of its units fails it."
    {:signature [:=> [:catn [:project :project/id] [:w :any] [:slice-ws-id :any]] :any]}))
