(ns canvas.claims.drain-autonomy
  "The claims the drain-autonomy design (ws-20261204-fe4c8b) commits nido to: a drain's mode is
   the person's, recorded on its ledger and tied to the recipe version they trusted; while it is
   autonomous nido grants each cleared slice's landing, renews a failed one up to a cap and closes
   the drain on its observed exit, and the brief, the page and Needs you follow the mode.

   Each Claim's name is the claim's id, its docstring the statement, and its :about the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.lane.drain :refer [advance! coordinator-brief land! lane-drain set-mode!]]
            [canvas.coordinator.lane.drive :refer [lane-pipeline]]
            [canvas.coordinator.record.drain :refer [autonomy grant-landing! landing-grants record-drain]]
            [canvas.coordinator.record.workstream :refer [slice-unlandable units]]
            [canvas.coordinator.work :refer [drain-act! drain-wakes!]]
            [canvas.core.buffer :refer [brief]]
            [canvas.core.domain :refer [evolve]]
            [canvas.tasks.nido-commit-gate :refer [refusal]]
            [canvas.ui.surface :refer [drain-page]]))

(Claim drain-mode-is-the-persons
  "A drain's mode is read off its own ledger by record-drain's autonomy: autonomous under recipe version v while the newest of its :autonomy-granted and :autonomy-revoked entries is an :autonomy-granted citing v and v is the drain's current version, supervised otherwise — so a drain with neither entry is supervised, and every drain starts supervised. lane-drain's set-mode! appends an :autonomy-granted citing the current version, refused on a drain with no recipe version, on a closed drain and on one already autonomous, or an :autonomy-revoked, refused unless the newest of the two is a grant; each entry is written :by :person. Both are person's kinds, and the verb that sets the mode is a person task, which the commit gate refuses from any turn the core runs."
  {:about [autonomy set-mode! refusal] :evidence "round" :reads [autonomy set-mode! refusal] :kind "guarantee" :source "judged"})

(Claim trust-is-of-a-recipe-version
  "Approving a new recipe version makes an autonomous drain supervised with no entry written, because its grant cites an older version; autonomy then reads as lapsed from that version. A pending proposal leaves the mode as it was."
  {:about [autonomy] :evidence "round" :owner autonomy :reads [autonomy] :kind "guarantee" :source "judged"})

(Claim autonomous-pass-grants-cleared-landings
  "advance!, run by the intake host's drain pass after wakes!, acts only on autonomous drains and withdraws no grant given before one turned supervised. nido may grant a slice of an autonomous drain that the coordinator cleared, that slice-unlandable admits, that has neither landed nor closed and that has fewer than three :landing-granted on the drain. advance! first gives again, under its key, each :landing-granted of an autonomous drain the core holds no outcome for whose slice is still cleared, admitted, unlanded and unclosed; one the core answered, granted or refused, is done. It then grants each slice nido may grant holding no :merge grant: a :landing-granted naming it, then nido's :merge grant keyed by it, whose directive names nido as giver."
  {:about [advance! drain-wakes! grant-landing! slice-unlandable brief] :evidence "round" :reads [advance! drain-wakes! grant-landing! slice-unlandable brief] :kind "guarantee" :source "judged"})

(Claim failed-landing-renewed-to-a-cap
  "A slice's landing has failed when, since its :merge grant was last given — by nido or by the person — a unit turn of it was marked as ended under that grant or its ledger recorded a :landing step refused, or ejected — its PR pulled from the merge queue without merging; a stalled auto-merge is not a failed landing. On an autonomous drain, advance! renews the failed landing of a slice nido may grant, as [autonomous-pass-grants-cleared-landings] says, once no unit turn of that slice runs: a :landing-granted, then the held grant spent and given again by nido under that entry's key, which queues the slice's conductor the :landing-granted directive naming nido as its giver. nido requests one slice's landing at most three times — three :landing-granted, one the core refused among them; a slice whose three are spent is granted nothing more by nido, and once its landing is neither under way nor landed it is the person's to land."
  {:about [advance! landing-grants] :evidence "round" :reads [advance! landing-grants] :kind "guarantee" :source "judged"})

(Claim landing-refusal-marked
  "A unit turn [landing-turn-marked] marks as ended under the :merge grant, and a :landing entry whose step is refused or ejected, appended to a workstream's ledger while the workstream holds the :merge grant and its unit has not merged, are each marked in state, by the fold that ends the turn or appends the entry, with the occurrence of the grant held then. record-workstream's units answers a unit's granted landing as failed only off a turn or landing-step mark citing the occurrence of the :merge grant the core holds now, and never reads the ledger's steps itself, so record-drain's landing-grants reads every kind of failed landing from units."
  {:about [evolve units landing-grants] :evidence "round" :reads [evolve units landing-grants] :kind "guarantee" :source "judged"})

(Claim person-land-renews-a-failed-grant
  "lane-drain's land!, on a slice whose :merge grant the core already holds, spends it and gives it again by the person when the slice's landing has failed since the grant was given, and otherwise refuses it as a landing under way; it never answers a landing as granted when the core refused the grant."
  {:about [land!] :evidence "round" :owner land! :reads [land!] :kind "guarantee" :source "judged"})

(Claim positions-owed-by-mode
  "A slice's landing is under way while a unit of it holds a :merge grant — the person's or nido's, on a cleared slice or one the person lands uncleared as an override — whose landing has neither failed since it was given, as [failed-landing-renewed-to-a-cap] says, nor landed. record-drain's landing-grants answers that, with nido's :landing-granted requests, joining the drain's ledger with the slice's units as record-workstream gives them from the core. Under either mode the pipeline places a slice whose landing is under way, cleared or not, as no person's move, so it raises no gate, is on neither Needs you nor the gate inbox, and shows only on the drain's page, in its landing column, until it lands or its landing fails. Otherwise, on an autonomous drain, a cleared slice that slice-unlandable admits with fewer than three :landing-granted, and an exhausted drain whose exit holds — every residue item covered by a landed slice, which record-drain's drain-position places at :drain-closing — are nido's moves; every other cleared slice and exhausted drain is the person's — on a supervised drain every one; on an autonomous drain a slice whose three requests are spent or that slice-unlandable refuses — nido may not land it, so it is owed as on a supervised drain — and an exhausted drain whose residue a landed slice does not yet cover, which nido cannot close and drain-position leaves at :drain-exhausted, offered to the person to close as a supervised drain's is. The pipeline reads the mode and these readings through record-drain."
  {:about [lane-pipeline record-drain landing-grants units] :evidence "round" :reads [lane-pipeline record-drain landing-grants units] :kind "guarantee" :source "judged"})

(Claim mode-shown-and-switched-on-the-page
  "The drain page's header shows the drain's mode on every tab — supervised, autonomous under its version, or supervised with the version its autonomy lapsed from — and offers the switch: Run autonomously on a supervised drain that has a recipe version, Return to supervised on an autonomous one. Each posts to coordinator-work's drain-act!, which runs lane-drain's set-mode!."
  {:about [drain-page drain-act!] :evidence "round" :reads [drain-page drain-act!] :kind "guarantee" :source "judged"})

(Claim brief-states-the-mode
  "The coordinator brief states the drain's mode. Supervised, it says landing a slice and closing the drain are the person's; autonomous under a version, it says a slice it clears that passes its checks is landed by nido and that the drain closes itself once its exit holds. In either it says approving or rejecting a recipe is the person's, and that what it escalates reaches the person. The slice brief says landing is never the slice's to start."
  {:about [coordinator-brief] :evidence "round" :owner coordinator-brief :reads [coordinator-brief] :kind "guarantee" :source "judged"})

(Claim drain-autonomy-suite-passes
  "bb nido:test passes on the change, with tests of the mode's reading and switch, the autonomous pass's grants, renewals and cap, its close, and the Needs you and pipeline ownership under each mode among them."
  {:about [lane-drain record-drain] :evidence "round" :reads [lane-drain record-drain] :kind "guarantee" :source "judged"})
