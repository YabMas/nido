(ns canvas.claims.drain-autonomy
  "The claims the drain-autonomy design (ws-20261204-fe4c8b) commits nido to: a drain's mode is
   the person's, recorded on its ledger and tied to the claim they trusted — what the drain
   establishes, approved as design; while it is
   autonomous nido grants each cleared slice's landing, renews a failed one up to a cap and closes
   the drain on its observed exit, and the brief, the page and Needs you follow the mode.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.reading.drain :as reading-drain]
            [canvas.coordinator.reading.pipeline :as position]
            [canvas.coordinator.lane.drain :refer [advance! coordinator-brief land! lane-drain set-mode! wakes!]]
            [canvas.coordinator.record.drain :refer [approve-claim! grant-landing! landing-grants propose-recipe! record-drain]]
            [canvas.coordinator.record.workstream :refer [slice-unlandable units]]
            [canvas.coordinator.work :refer [drain-act! drain-wakes!]]
            [canvas.core.buffer :refer [brief]]
            [canvas.core.domain :refer [evolve]]
            [canvas.tasks.nido-commit-gate :refer [refusal]]
            [canvas.ui.surface :refer [drain-page]]))

(Claim drain-mode-is-the-persons
  "reading-drain's autonomy reads a drain's mode off its own ledger: autonomous on claim c while the newest of its :autonomy-granted and :autonomy-revoked entries is an :autonomy-granted citing c, c is the drain's current claim approval and the drain has a recipe version, supervised otherwise — so a drain with neither entry is supervised, and every drain starts supervised."
  {:evidence "round" :owner reading-drain/autonomy :reads [reading-drain/autonomy] :kind "guarantee" :source "judged"})

(Claim drain-mode-is-the-persons-set-mode
  "set-mode! appends an :autonomy-granted citing the drain's claim approval and its current version, refused on a drain whose claim is not approved, on one with no recipe version, on a closed drain and on one already autonomous, or an :autonomy-revoked, refused unless the newest of the two is a grant; each entry is written :by :person, both kinds are the person's, and the verb that sets the mode is a person task."
  {:evidence "round" :owner set-mode! :reads [set-mode!] :kind "guarantee" :source "judged"})

(Claim drain-mode-is-the-persons-gate-refuses
  "The commit gate refuses the verb that sets a drain's mode, and a generic append of a mode's own ledger kind, from any turn the core runs — a workstream's or a background run's."
  {:evidence "round" :owner refusal :reads [refusal] :kind "guarantee" :source "judged"})

(Claim trust-is-of-the-claim
  "Autonomy lapses only on a claim change: approving a new claim makes an autonomous drain supervised with no entry written, because its grant cites the older claim, and autonomy then reads as lapsed from it. Approving a new recipe version — every one the person signs off — and a pending proposal leave the mode as it was. A grant from before claims, citing only a recipe version, reads as lapsed from that version."
  {:evidence "round" :owner reading-drain/autonomy :reads [reading-drain/autonomy] :kind "guarantee" :source "judged"})

(Claim the-claim-comes-first
  "A drain's claim comes before its recipe: propose-recipe! refuses a drain whose claim is not approved, and each :recipe-proposed cites the claim approval it is a method for."
  {:evidence "round" :owner propose-recipe! :reads [propose-recipe!] :kind "guarantee" :source "judged"})

(Claim a-held-claim-stands-at-approval
  "approve-claim! of a held claim folds its delta into the held design and stands each holder its generics name, in the same act, so the Pattern stays wanted after the drain exits; a claim cited by canvas commit stands nothing, the canvas on main keeping it wanted."
  {:evidence "round" :owner approve-claim! :reads [approve-claim!] :kind "guarantee" :source "judged"})

(Claim a-landed-claims-commit-is-found
  "In a canvas project, approve-claim! given no commit cites the one commit on main that can have landed the claim: canvas-only, naming the drain, writing or changing a Generic held by an element the claim's :design establishes by its id — one the canvas after the commit holds and the canvas before it does not, or states otherwise, wherever it is written — committed no earlier than the claim was written and cited by no approval or graduation of the drain. With none or several it refuses, saying which, and records nothing."
  {:evidence "test" :owner approve-claim! :reads [approve-claim!] :kind "guarantee" :source "judged"})

(Claim the-claim-places-the-drain
  "drain-standing reads a drain whose envisioned claim waits on the person as :claim-proposed, and one no claim was ever approved for as :claim-owed, before any recipe standing; drain-position answers either whatever recipe proposal is pending."
  {:evidence "round" :owner reading-drain/drain-standing :reads [reading-drain/drain-standing] :kind "guarantee" :source "judged"})

(Claim autonomous-pass-grants-cleared-landings
  "advance!, run by the intake host's drain pass after wakes!, acts only on autonomous drains and withdraws no grant given before one turned supervised. nido may grant a slice of an autonomous drain that the coordinator cleared, that lane-pipeline's slice-held admits [nido-lands-no-slice-unsettled], that has neither landed nor closed and that has fewer than three :landing-granted made in the phase it is in. advance! first gives again, under its key, each :landing-granted of an autonomous drain the core holds no outcome for whose slice is still cleared, admitted, unlanded and unclosed; one the core answered, granted or refused, is done. It then grants each slice nido may grant holding no :merge grant: a :landing-granted naming it, then nido's :merge grant keyed by it, whose directive names nido as giver."
  {:evidence "round" :owner advance! :reads [advance!] :kind "guarantee" :source "judged"})

(Claim a-drain-given-up-lands-no-further-slice
  "Once a drain is dropped or dismissed, by the core or on its ledger, nido grants and renews no landing of its slices, whatever the passes before failed to record. wakes! spends each :merge grant nido gave an open slice of it that has not landed, before it writes on the drain's ledger a close the core alone holds and again on each later pass until the core answered the spend; a grant the person gave stays, one given after the pass read nido's included, since the spend names nido as the giver and the core refuses it for another's. A landing already handed to GitHub is not taken back."
  {:evidence "round" :owner lane-drain :reads [advance! wakes!] :kind "guarantee" :source "judged"})

(Claim failed-landing-renewed-to-a-cap
  "nido requests one slice's landing at most three times in each phase it lands in, one the core refused among them."
  {:evidence "round" :owner advance! :reads [advance!] :kind "guarantee" :source "judged"})

(Claim failed-landing-renewed-by-a-fresh-grant
  "On an autonomous drain, advance! renews the failed landing of a slice nido may grant by spending the held grant and giving it again, once no unit turn of that slice runs."
  {:evidence "round" :owner advance! :reads [advance!] :kind "guarantee" :source "judged"})

(Claim spent-landing-is-the-persons
  "A slice whose three requests are spent and whose landing is neither under way nor landed is the person's to land."
  {:evidence "round" :owner advance! :reads [advance!] :kind "guarantee" :source "judged"})

(Claim failed-landing-renewed-to-a-cap-failure-read
  "For a landing that names a PR, landing-grants answers a slice's landing as failed when, since its :merge grant was last given, a unit turn ended under that grant or its ledger recorded a :landing step refused or ejected that marks it [landing-refusal-marked], and no :landing step was recorded after it that clears it [submitted-clears-the-failures-before-it]."
  {:evidence "round" :owner landing-grants :reads [landing-grants] :kind "guarantee" :source "judged"})

(Claim queued-landing-failed-once-the-person-is-asked
  "For a landing that pushes main, landing-grants answers a slice's landing as failed only once the person is asked about it."
  {:evidence "round" :owner landing-grants :reads [landing-grants] :kind "guarantee" :source "judged"})

(Claim landing-refusal-marked
  "A unit turn [landing-turn-marked] marks as ended under the :merge grant, and a :landing entry whose step is refused or ejected, appended to a workstream's ledger while the workstream holds the :merge grant, are each marked in state, but for an ejection the PR was added again after [late-removal-fails-no-landing], — the entry on every unit of the workstream still open, a merged, retracted or finished unit landing nothing — by the fold that ends the turn or appends the entry, with the occurrence of the grant held then, a mark a later step submitted, or queued by an add no recorded ejection followed, takes off under that grant [submitted-clears-the-failures-before-it]."
  {:evidence "round" :owner evolve :reads [evolve] :kind "guarantee" :source "judged"})

(Claim landing-refusal-marked-units-read-marks
  "units answers a unit's granted landing as failed only off a turn or landing-step mark citing the occurrence of the :merge grant the core holds now, and never reads the ledger's steps itself."
  {:evidence "round" :owner units :reads [units] :kind "guarantee" :source "judged"})

(Claim landing-refusal-marked-grants-read-units
  "landing-grants reads every kind of failed landing from record-workstream's units."
  {:evidence "round" :owner landing-grants :reads [landing-grants] :kind "guarantee" :source "judged"})

(Claim person-land-renews-a-failed-grant
  "lane-drain's land!, on a slice whose :merge grant the core already holds, spends it and gives it again by the person when the slice's landing has failed since the grant was given, and otherwise refuses it as a landing under way; it never answers a landing as granted when the core refused the grant."
  {:evidence "round" :owner land! :reads [land!] :kind "guarantee" :source "judged"})

(Claim positions-owed-by-mode
  "An open drain or slice bound to a recipe, its ledger's current generation holding an unanswered :blocker, is placed :blocked, the person's to answer, and one with open findings and no such blocker :findings-open, the agent's, whatever its landing, its QA or the drain's mode. Of the rest, under either mode the pipeline places a slice whose landing is under way, cleared or not, as no person's move, so it raises no gate, is on neither Needs you nor the gate inbox, and shows only on the drain's page, in its landing column, until it lands or its landing fails. Otherwise a cleared slice whose QA is owed or failed is placed by its QA, as [newest-walk-decides-placement] says, under either mode: the agent's to move, save where QA is owed and its trail holds a review and the newest there does not stand as passed (a build came after it, however it ended, or it timed out, stalled, was undecidable or ended owing the person), which has the review owed again and is nido's to run; one that ended owing the agent, with no build after it, is the agent's. So is a slice whose QA holds nothing but whose review had passed before a build, a findings round or a send-back that came since: its review is owed again and is nido's to run, under either mode. An exhausted drain with a recipe proposal pending is placed :recipe-proposed, the person's to decide, under either mode. Of what then remains, on an autonomous drain, a cleared slice that slice-unlandable admits with fewer than three :landing-granted made in the phase it is in, and an exhausted drain whose exit holds (record-drain's exit-holds?: its newest census under the current recipe reads zero and names no instance unbound) and which owes no graduation (record-drain's graduation-owed), which drain-position places at :drain-closing, are nido's moves; every other cleared slice and exhausted drain is the person's — on a supervised drain every one, placed :drain-exhausted and offered to the person to close; on an autonomous drain a slice whose three requests are spent or that slice-unlandable refuses — nido may not land it, so it is owed as on a supervised drain — and an exhausted drain that still owes a graduation, whose close is refused until the graduation is recorded, placed :drain-exhausted."
  {:evidence "round" :owner position/reading-pipeline :reads [position/owed-by position/of] :kind "guarantee" :source "judged"})

(Claim positions-owed-by-mode-under-way
  "landing-grants answers a slice's landing as under way while a unit of it holds a :merge grant — the person's or nido's, on a cleared slice or one the person lands uncleared as an override — whose landing has neither failed since it was given, as [failed-landing-renewed-to-a-cap] says, nor landed, with nido's :landing-granted requests, joining the drain's ledger with the slice's units as record-workstream gives them from the core."
  {:evidence "round" :owner landing-grants :reads [landing-grants] :kind "guarantee" :source "judged"})

(Claim brief-states-the-mode
  "The coordinator brief states the drain's mode. Supervised, it says landing a slice and closing the drain are the person's, and that a drain owing a graduation closes on it, recorded or given with the close; autonomous on its claim, it says a recipe change the person signs off keeps it so, and a slice it clears that passes its checks is landed by nido and that the drain closes itself once its exit holds and the graduation of any computed generic is recorded, stating the exit as record-drain's exit-holds? reads it — its newest census under the current recipe reading zero and naming no instance unbound — and the graduation as what else the close waits for. In either it says approving or rejecting a recipe is the person's, and that what it escalates reaches the person. The slice brief says landing is never the slice's to start."
  {:evidence "round" :owner lane-drain :reads [coordinator-brief lane-drain] :kind "guarantee" :source "judged"})

