(ns canvas.claims.drain-operating-surface
  "The claims the drain operating-surface redesign (ws-20261130-7e4221) commits nido to: an index
   of drains and a page per drain — header, Overview, Coverage, Recipe and Activity — read from
   one value per drain whose positions come from record-drain, whose activity is handed in by the
   work plane, and whose decisions owed the person each carry what deciding them needs.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.lane.drain :refer [claim-landing land! lane-drain reject!]]
            [canvas.coordinator.lane.drive :refer [lane-pipeline]]
            [canvas.coordinator.reading.drain :as reading-drain]
            [canvas.coordinator.record.drain :refer [misfits proposals recipes record-census! reject-proposal!]]
            [canvas.coordinator.record.workstream :refer [slice-unlandable]]
            [canvas.coordinator.report :refer [coordinator-report]]
            [canvas.coordinator.source.drain :refer [source-drain Reading last-poll next-start take-census!]]
            [canvas.coordinator.view.activity :refer [of]]
            [canvas.coordinator.view.drains :refer [view-drains]]
            [canvas.coordinator.work :refer [coordinator-work drain drain-act! drain-census! drains]]
            [canvas.tasks.nido-commit-gate :refer [nido-commit-gate]]
            [canvas.ui.surface :refer [ui-views drain-fragment drain-page drain-phase-steps drains-fragment drains-page structure-page ui-catalog-scenes ui-components-control ui-components-state]]))

(Claim one-reading-of-drain-and-slice-positions
  "drain-position, drain-standing and slice-position are the one reading of where a drain and a slice stand on their recipes, by which lane-pipeline places a drain and a slice and which view-drains shows."
  {:evidence "round" :owner reading-drain/reading-drain :reads [reading-drain/drain-position reading-drain/drain-standing reading-drain/slice-position] :kind "guarantee" :source "judged"})

(Claim slice-column-follows-its-position
  "Each slice in view-drains' value sits in exactly one board column, read from its slice-position, whether the core holds a landing on it, and whether it stands landed: :landed once landed, its last phase included; else :closed once its workstream is closed (a slice closed without landing, given up on), save one closed between phases, which is :building; else :landing while its landing is under way (record-drain's landing-grants: a :merge grant held whose landing has not failed) or at :slice-landing; else :awaiting-land at :slice-cleared or :slice-autonomous; :ready-to-clear at :slice-reviewed; :in-review at :slice-implemented; :building at :slice-started or :implementing. An open plan is a :planned card. A slice is in flight while its column is neither :landed nor :closed. A slice at :slice-implemented never reads as started or building, and a closed slice never sits under a working column."
  {:evidence "round" :owner view-drains :reads [view-drains] :kind "guarantee" :source "judged"})

(Claim view-takes-what-runs-as-a-value
  "What runs on the drain and on each slice reaches view-drains only as the Observed value it is passed, and the page says a slice's live activity from that value alone."
  {:evidence "round" :owner view-drains :reads [canvas.coordinator.view.drains/drain canvas.coordinator.view.drains/Observed] :kind "guarantee" :source "judged"})

(Claim view-takes-what-runs-as-a-value-composed
  "coordinator-work's drain passes view-drains, as its observed value, what runs on the drain and on each slice, composed by view-activity's of exactly as a board row's :doing is."
  {:evidence "round" :owner coordinator-work :reads [drain coordinator-work] :kind "guarantee" :source "judged"})

(Claim next-move-derived-from-the-value
  "Each drain value carries one next move — an owner, and words saying why — derived from the value alone, so that whoever it names can act now; a closed drain's is nobody's. A decision the drain owes the person comes before everything. Then whatever must move before any slice's own progress does: the coordinator's work under way, a question the core holds on the drain, which is the person's to answer wherever the drain stands, a claim still to be written or to reach main, a recipe still to be written, an open misfit, an unbound instance, a slice waiting to be cleared, a census that could not be read, findings that keep a drain whose exit holds from closing, or the drain's close or a cleared slice's landing that nido has yet to start itself. Then the slices in flight, named with what each is doing — a landing under way is its slice's own — but those between phases, which cannot act. With none of these it is nido's while a first census under the recipe is due or a plan would start; then the coordinator's while a due instance is in no started batch; then the person's while a slice is between phases, naming the slice whose next phase waits for them to assert its gate; and otherwise the coordinator's. A closed or landed slice is never the reason."
  {:evidence "round" :owner canvas.coordinator.view.drains/drain :reads [canvas.coordinator.view.drains/drain] :kind "guarantee" :source "judged"})

(Claim next-move-derived-from-the-value-poll-read-from-source-drain
  "The source's poll and its scheduling are read in a drain value only as :poll and :next-start, which the value carries from source-drain's last-poll and next-start, never re-derived beside them."
  {:evidence "round" :owner view-drains :reads [canvas.coordinator.view.drains/drain view-drains] :kind "guarantee" :source "judged"})

(Claim next-move-derived-from-the-value-shown-replaces-empty-needs-you
  "An empty Needs you section of the drain page is replaced by the drain's next move: whose it is, and why, saying that nothing waits on the person only while the move is not theirs, and of a closed drain only that it is closed."
  {:evidence "round" :owner ui-views :reads [drain-page ui-views] :kind "guarantee" :source "judged"})

(Claim needs-you-carries-each-decision
  "A drain value carries the claim waiting on the person as :claim, whether or not it can be approved yet; a closed drain owes the person no decision, so its :claim is nil and its :needs empty. An open drain's :needs is exactly its waiting claim while the person can decide it — stated in the design nido holds, or on main, by one commit or by several they tell apart — its open escalations (the drain's and those of its slices not closed), its pending proposals, each cleared slice record-workstream's slice-unlandable admits that the pipeline places as the person's move, but none while a question on it is unanswered, and its close while the pipeline places its exhausted position as the person's, but not while findings are open on the drain or a question on it is unanswered; and, on a drain whose autonomy lapsed, the offer to run autonomously under the current version. Each is a Need tagged by its :kind."
  {:evidence "round" :owner view-drains :reads [canvas.coordinator.view.drains/drain canvas.coordinator.view.drains/Need] :kind "guarantee" :source "judged"})

(Claim needs-you-carries-each-decision-cards
  "The Overview shows a Needs you section only while :needs holds an item or a claim waits, one card per item with what deciding it needs beside its buttons: a waiting claim, in its own words, the one card :needs may not hold; an escalation's question and options, answered on the workstream that raised it; a proposal's reason, a count of lines added and removed per recipe field, its full diff behind a control, Approve and Reject with a reason; a slice's checks, its batch, the PR its ledger records or the words \"no PR recorded\" when it records none, and the instances moved off its batch, with Land; the census at zero, with Close, but while findings are open on the drain or a question on it is unanswered; the lapsed and current claims, with Run autonomously and Stay supervised."
  {:evidence "round" :owner drain-fragment :reads [drain-fragment] :kind "guarantee" :source "judged"})

(Claim waiting-claim-shown-in-its-own-words
  "A drain's waiting claim is a card on its Overview whether or not it can be approved yet. While the design nido holds states it, or exactly one commit on main can have landed it, the card gives the claim's own words, who holds it and its design's reason, and offers Approve, which approves those words: that design, or that commit. Otherwise it offers no Approve and says why — the claim is not on main yet, several commits could be it and the person names one on the command line, or main could not be read — over its design's summary, labelled as not the claim's words. It never asks for a commit."
  {:evidence "round" :owner drain-fragment :reads [drain-fragment] :kind "guarantee" :source "judged"})

(Claim claim-landing-is-what-approving-would-take
  "claim-landing answers a drain's waiting claim :held or :landed exactly when approve-claim!, naming no commit, would take it on the same main and registry, with the words it would approve: the held design's, or those the one commit it would cite states."
  {:evidence "round" :owner lane-drain :reads [claim-landing canvas.coordinator.lane.drain/approve-claim!] :kind "guarantee" :source "judged"})

(Claim land-shown-beside-its-checks
  "Wherever the page offers Land on a slice it shows beside it three of the checks lane-drain's land! makes — every rested-on plan landed, the slice's newest review of its batch passed (with its status and the findings remaining and parked), and the coordinator's clearance — and the recipe's ready gates as one list under that review's one overall verdict, with no pass or fail shown per gate. Land is offered only on a slice that is not closed, and only while record-workstream's slice-unlandable answers nil and the pipeline places it as the person's to land, with nothing on it unsettled; it is the primary button only on a cleared slice. An uncleared slice gets Land, on those same terms, only as an override inside a menu, behind a confirm naming the coordinator's clearance as the check not passed. A slice slice-unlandable refuses shows its reason and no Land."
  {:evidence "round" :owner drain-fragment :reads [drain-fragment] :kind "guarantee" :source "judged"})

(Claim census-freshness-and-rise-shown
  "view-drains carries source-drain's last-poll beside a drain's newest reading, and flags as a rise a newest reading above the reading before it under the same recipe."
  {:evidence "round" :owner view-drains :reads [canvas.coordinator.view.drains/drain canvas.coordinator.view.drains/drains] :kind "guarantee" :source "judged"})

(Claim census-freshness-and-rise-shown-last-poll
  "last-poll answers when the source last read a drain's census and what it came to."
  {:evidence "round" :owner last-poll :reads [last-poll] :kind "guarantee" :source "judged"})

(Claim census-freshness-and-rise-shown-on-page
  "The drain page says both when the census was last checked and since when it has read what it reads, and a flagged rise is shown on the Overview and on the index row."
  {:evidence "round" :owner ui-views :reads [drain-fragment drains-fragment] :kind "guarantee" :source "judged"})

(Claim progress-measured-from-the-version-start
  "A drain's start is its first census reading under its current recipe. Its progress is: remaining (the newest reading), drained = max(0, start − remaining), rise = max(0, remaining − start), in flight = the due instances the batches of its slices in flight hold ([slice-column-follows-its-position]), untouched = max(0, remaining − covered), where covered counts every due instance a slice in flight or an open plan holds, each once; with the change since the previous reading and since the start; and exempt, the number of instances the newest reading reads exempt. A closed slice adds to none of these figures."
  {:evidence "round" :owner canvas.coordinator.view.drains/drain :reads [canvas.coordinator.view.drains/drain] :kind "guarantee" :source "judged"})

(Claim progress-measured-from-the-version-start-shown
  "The index's meter is drained over start, and a drain with no reading under its recipe shows none."
  {:evidence "round" :owner ui-views :reads [drain-fragment drains-fragment] :kind "guarantee" :source "judged"})

(Claim burndown-drawn-by-the-chart-control
  "The Overview draws every census reading of the drain over time with ui-components-control's chart: remaining as a line per recipe version, broken where the recipe changed and marked there, with a mark at each slice landing, and beside it each reading's exempt-site count as a second series that runs across recipe changes, a reading with no exempt list drawn as a gap marked not reported, never as a point at zero."
  {:evidence "round" :owner drain-fragment :reads [drain-fragment] :kind "guarantee" :source "judged"})

(Claim burndown-drawn-by-the-chart-control-svg
  "chart draws an SVG whose geometry is computed from the readings, with no style attribute and the readings and marks in its accessible name."
  {:evidence "round" :owner canvas.ui.surface/chart :reads [canvas.ui.surface/chart] :kind "guarantee" :source "judged"})

(Claim census-taken-on-demand
  "drain-census! runs source-drain's take-census! off the request — at most one at a time per drain in the dashboard process — and answers at once, saying it is running until take-census! returns and then what it came to (appended, unchanged, or the failure's cause)."
  {:evidence "round" :owner drain-census! :reads [drain-census!] :kind "guarantee" :source "judged"})

(Claim census-taken-on-demand-on-page
  "The Overview's Take census posts to coordinator-work's drain-census!, and the page says it is running until it returns, and then what it came to."
  {:evidence "round" :owner drain-fragment :reads [drain-fragment] :kind "guarantee" :source "judged"})

(Claim proposal-rejected-with-a-reason
  "The person may reject a pending recipe proposal with a reason through reject!, a person's act, and the drain's coordinator is woken once with the proposal and the reason."
  {:evidence "round" :owner reject! :reads [reject!] :kind "guarantee" :source "judged"})

(Claim proposal-rejected-with-a-reason-recorded
  "reject-proposal! appends a :recipe-rejected citing the proposal and refuses one that is not pending; proposals marks it :rejected and it is no longer pending."
  {:evidence "round" :owner canvas.coordinator.record.drain/record-drain :reads [reject-proposal! proposals] :kind "guarantee" :source "judged"})

(Claim proposal-rejected-with-a-reason-gate-refuses
  "The commit gate refuses lane-drain's reject! from the coordinator's and every slice's turns, as it refuses approve."
  {:evidence "round" :owner canvas.tasks.nido-commit-gate/refusal :reads [canvas.tasks.nido-commit-gate/refusal] :kind "guarantee" :source "judged"})

(Claim proposal-rejected-with-a-reason-from-page
  "drain-act! carries a recipe proposal's rejection, with its reason, from the drain page to lane-drain's reject!."
  {:evidence "round" :owner drain-act! :reads [drain-act!] :kind "guarantee" :source "judged"})

(Claim tab-in-the-url-folds-in-signals
  "A drain page's tab is named by its URL (?tab=overview|coverage|recipe|activity, overview when none) and each tab is a link; its poll fetches that tab's fragment, so a refresh never changes the tab. Every fold, filter, selection, open confirm and typed reason inside the polled fragment is held in a page signal declared on chrome outside it and seeded only when missing; the fragment holds no details element and no dialog whose open state lives in the DOM."
  {:evidence "round" :owner ui-views :reads [drain-page drain-fragment] :kind "guarantee" :source "judged"})

(Claim coverage-sites-by-area
  "view-drains' :instances holds every instance the drain knows — the newest reading's due and exempt instances and every plan's — each once, with its generic and element, and one status, the first that holds of: exempt (the design does not ask the claim of it; it carries why), live (the newest reading no longer reads it due), in a slice (a slice in flight holds it), planned (an open plan's batch names it), unbatched — residue, wherever a move sent it; a closed slice holds no instance. Its :tally counts the instances by status, each once, with the total."
  {:evidence "round" :owner canvas.coordinator.view.drains/drain :reads [canvas.coordinator.view.drains/drain] :kind "guarantee" :source "judged"})

(Claim coverage-sites-by-area-on-page
  "Coverage groups instances by generic, each folded to its counts by status, opening to its instances coloured by status, residue and exempt in marks of their own; it filters by status and by text, and a selected instance shows its element, the batches and slices that hold it, where a move sent it, and an exempt instance its why."
  {:evidence "round" :owner drain-fragment :reads [drain-fragment] :kind "guarantee" :source "judged"})

(Claim recipe-as-a-document-with-history
  "The Recipe tab shows the current recipe as a document — its steps numbered, its ready gates as a checklist, its standing orders as rules, its counter folded — then every version from record-drain's recipes, newest first, each with the reason of the proposal it approved and its line diff against the version before; every proposal that is pending (diffed against the current recipe, with Approve and Reject), rejected (with the person's reason) or passed over, from record-drain's proposals."
  {:evidence "round" :owner drain-fragment :reads [drain-fragment] :kind "guarantee" :source "judged"})

(Claim activity-is-the-ledger-in-order
  "The drain page's Activity tab lists every entry on the drain's ledger in the order it was appended, each with when, who wrote it, its kind in words and what it names (a proposal, a census reading, a plan, a slice, a misfit, a clearance, a residue item, an escalation)."
  {:evidence "round" :owner drain-fragment :reads [drain-fragment] :kind "guarantee" :source "judged"})

(Claim misfits-and-residue-one-table
  "The Overview lists every misfit record-drain's misfits gives, open or answered, and every unbatched instance in one table: the instance, the slice that raised the misfit, its note, its answer or where a move sent the instance, and whether it is open."
  {:evidence "round" :owner drain-fragment :reads [drain-fragment] :kind "guarantee" :source "judged"})

(Claim drain-header-says-purpose-and-standing
  "A drain's page opens, on every tab, with the exit criterion as its title — its workstream id where none is recorded — what established the pattern (a link to the workstream, or the commit), when it was chartered, the recipe version linking to the Recipe tab, and the page's tabs. Where the drain stands and who owes its next move are the Overview's to say, not the header's."
  {:evidence "round" :owner drain-page :reads [drain-page] :kind "guarantee" :source "judged"})

(Claim index-row-per-drain
  "/structure/drains lists one row per open drain, and no closed one: its exit criterion, a meter of drained over start, its readings under the current recipe as a sparkline, its count of slices in flight ([slice-column-follows-its-position], so no closed slice), its exempt figure from [progress-measured-from-the-version-start] — the count, or \"not reported\" — a needs-you badge with the count of :needs when any, and a flagged rise; each row links to /structure/drains/<project>/<ws-id>. A project whose drains coordinator-work's drains could not read is listed with why, never shown as having none."
  {:evidence "round" :owner ui-views :reads [drains-page drains-fragment] :kind "guarantee" :source "judged"})

(Claim new-controls-and-marks-are-house-components
  "The tabs, the key figures, the phase steps and the chart are each one public function of ui-components-control with its one rule and a catalog scene."
  {:evidence "round" :owner ui-components-control :reads [canvas.ui.surface/tabs canvas.ui.surface/stat canvas.ui.surface/steps canvas.ui.surface/chart] :kind "guarantee" :source "judged"})

(Claim new-controls-and-marks-are-house-components-state-words
  "ui-components-state says a drain's phase steps — the words of Claim, Chartered, Recipe approved, Draining, Exhausted and Closed, each done, current or ahead, as drain-phase-steps hands them to the steps control — an instance's status — exempt and residue each in a mark and word of its own — a slice's board column — :closed among them, worded “closed” in a muted mark, and a cleared slice that something still holds from landing worded by the pipeline's own words for where it stands, never as the person's to land — and the next move's owner."
  {:evidence "round" :owner ui-components-state :reads [drain-phase-steps canvas.ui.surface/site-state-tag canvas.ui.surface/slice-state-tag canvas.ui.surface/owner-tag] :kind "guarantee" :source "judged"})

(Claim new-controls-and-marks-are-house-components-pages
  "The Structure slice's tab strip is drawn with ui-components-control's tabs, and wherever the drain pages say an instance's status, a slice's column or the next move's owner, they say it through ui-components-state."
  {:evidence "round" :owner ui-views :reads [structure-page drain-page drain-fragment] :kind "guarantee" :source "judged"})


(Claim census-exempts-only-what-the-design-does-not-ask
  "census-of reads an instance as exempt exactly when the reading reads it moot — the design does not ask the claim of it — each with why, and never counts it among :due or :remaining. Every instance the reading reads due, or unread, is :due, also while an open rebuttal says the claim does not hold there. take-census! compares a fresh reading with the newest on :bound, :remaining, :due and :exempt."
  {:evidence "round" :owner canvas.coordinator.record.drain/census-of :reads [canvas.coordinator.record.drain/census-of] :kind "guarantee" :source "judged"})

(Claim census-keeps-the-exempt-list
  "A :census entry carries the reading's :exempt — the instances the design does not ask the claim of, each with why — and record-census! writes it with every reading; an entry from before claims carries a counter's site exemptions, or none, and is read as it was written."
  {:evidence "round" :owner canvas.coordinator.record.drain/record-drain :reads [record-census! canvas.coordinator.record.drain/censuses] :kind "guarantee" :source "judged"})

(Claim census-keeps-the-exempt-list-in-readings
  "view-drains' :readings carry each reading's exempt count, or nil for a counter's reading from before claims that carried no list."
  {:evidence "round" :owner canvas.coordinator.view.drains/drain :reads [canvas.coordinator.view.drains/drain] :kind "guarantee" :source "judged"})

(Claim census-keeps-the-exempt-list-in-readings-perspectives-word-not-reported
  "A reading's nil exempt count in view-drains' :readings, for one with no list, every perspective words as not reported."
  {:evidence "round" :owner view-drains :reads [canvas.coordinator.view.drains/drain view-drains] :kind "guarantee" :source "judged"})

(Claim exemption-apart-from-residue
  "view-drains reads an exemption — an instance the design does not ask the claim of — only off the newest reading's exempt list, and residue — a due instance no started batch holds — only off the drain's batches and the reading's due instances; neither is derived from the other, so an exempt instance is never residue."
  {:evidence "round" :owner canvas.coordinator.view.drains/drain :reads [canvas.coordinator.view.drains/drain] :kind "guarantee" :source "judged"})

(Claim exemption-apart-from-residue-labelled
  "The drain page labels exemptions and residue items apart wherever it shows them."
  {:evidence "round" :owner ui-views :reads [drain-fragment ui-views] :kind "guarantee" :source "judged"})

