(ns canvas.claims.drain-operating-surface
  "The claims the drain operating-surface redesign (ws-20261130-7e4221) commits nido to: an index
   of drains and a page per drain — header, Overview, Coverage, Recipe and Activity — read from
   one value per drain whose positions come from record-drain, whose activity is handed in by the
   work plane, and whose decisions owed the person each carry what deciding them needs.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.lane.drain :refer [land! lane-drain reject!]]
            [canvas.coordinator.lane.drive :refer [lane-pipeline]]
            [canvas.coordinator.record.drain :refer [drain-position drain-standing misfits proposals recipes record-census! reject-proposal! slice-position]]
            [canvas.coordinator.record.workstream :refer [slice-unlandable]]
            [canvas.coordinator.report :refer [coordinator-report]]
            [canvas.coordinator.source.drain :refer [source-drain Reading last-poll next-start read-counter take-census!]]
            [canvas.coordinator.view.activity :refer [of]]
            [canvas.coordinator.view.drains :refer [view-drains]]
            [canvas.coordinator.work :refer [coordinator-work drain drain-act! drain-census! drains]]
            [canvas.tasks.nido-commit-gate :refer [nido-commit-gate]]
            [canvas.ui.surface :refer [ui-views drain-fragment drain-page drain-phase-steps drains-fragment drains-page structure-page ui-catalog-scenes ui-components-control ui-components-state]]))

(Claim one-reading-of-drain-and-slice-positions
  "drain-position, drain-standing and slice-position are the one reading of where a drain and a slice stand on their recipes, by which lane-pipeline places a drain and a slice and which view-drains shows."
  {:evidence "round" :owner canvas.coordinator.record.drain/record-drain :reads [drain-position drain-standing slice-position] :kind "guarantee" :source "judged"})

(Claim slice-column-follows-its-position
  "Each slice in view-drains' value sits in exactly one board column, read from its slice-position, whether the core holds a landing on it, and whether it stands landed: :landed once landed; else :closed once its workstream is closed (a slice closed without landing, given up on); else :landing while its landing is under way (record-drain's landing-grants: a :merge grant held whose landing has not failed) or at :slice-landing; else :awaiting-land at :slice-cleared or :slice-autonomous; :ready-to-clear at :slice-reviewed; :in-review at :slice-implemented; :building at :slice-started or :implementing. An open plan is a :planned card. A slice is in flight while its column is neither :landed nor :closed. A slice at :slice-implemented never reads as started or building, and a closed slice never sits under a working column."
  {:evidence "round" :owner view-drains :reads [view-drains] :kind "guarantee" :source "judged"})

(Claim view-takes-what-runs-as-a-value
  "What runs on the drain and on each slice reaches view-drains only as the Observed value it is passed, and the page says a slice's live activity from that value alone."
  {:evidence "round" :owner view-drains :reads [canvas.coordinator.view.drains/drain canvas.coordinator.view.drains/Observed] :kind "guarantee" :source "judged"})

(Claim view-takes-what-runs-as-a-value-composed
  "coordinator-work's drain passes view-drains, as its observed value, what runs on the drain and on each slice, composed by view-activity's of exactly as a board row's :doing is."
  {:evidence "round" :owner coordinator-work :reads [drain coordinator-work] :kind "guarantee" :source "judged"})

(Claim next-move-derived-from-the-value
  "Each drain value carries one next move, derived from the value alone: the owner of the first of these rows that holds. (1) :person — :needs holds an item. (2) :coordinator — the drain's conductor is working, its position is :claim-owed or :drain-chartered; :person — its position is :claim-proposed; :coordinator — a misfit is open, a slice sits at :ready-to-clear, or :poll says the source's last poll of its census failed. (3) :slice — a slice is in flight ([slice-column-follows-its-position]), naming each such slice and what it is doing. (4) :nido, awaiting the first census — the drain has no reading under its current recipe. (5) :nido, awaiting the start of the plan :next-start names. (6) :coordinator — otherwise: nothing source-drain would start, a plan resting on a withdrawn plan or on a slice closed without landing among those it never starts. A closed slice sits in no column but :closed, so no row names it. Each move carries words saying why."
  {:evidence "round" :owner canvas.coordinator.view.drains/drain :reads [canvas.coordinator.view.drains/drain] :kind "guarantee" :source "judged"})

(Claim next-move-derived-from-the-value-poll-read-from-source-drain
  "The source's poll and its scheduling are read in a drain value only as :poll and :next-start, which the value carries from source-drain's last-poll and next-start, never re-derived beside them."
  {:evidence "round" :owner view-drains :reads [canvas.coordinator.view.drains/drain view-drains] :kind "guarantee" :source "judged"})

(Claim next-move-derived-from-the-value-shown
  "The drain page's header shows the drain's next move on every tab."
  {:evidence "round" :owner drain-page :reads [drain-page] :kind "guarantee" :source "judged"})

(Claim next-move-derived-from-the-value-shown-replaces-empty-needs-you
  "An empty Needs you section of the drain page is replaced by the drain's next move."
  {:evidence "round" :owner ui-views :reads [drain-page ui-views] :kind "guarantee" :source "judged"})

(Claim needs-you-carries-each-decision
  "A drain value's :needs is exactly its open escalations (the drain's and those of its slices not closed), its pending proposals, each cleared slice record-workstream's slice-unlandable admits that [positions-owed-by-mode] places as the person's move, and its close while that claim places its exhausted position as the person's; and, on a drain whose autonomy lapsed, the offer to run autonomously under the current version. Each is a Need tagged by its :kind."
  {:evidence "round" :owner view-drains :reads [canvas.coordinator.view.drains/drain canvas.coordinator.view.drains/Need] :kind "guarantee" :source "judged"})

(Claim needs-you-carries-each-decision-cards
  "The Overview shows a Needs you section only while :needs holds an item, one card per item with what deciding it needs beside its buttons: an escalation's question and options, answered on the workstream that raised it; a proposal's reason, a count of lines added and removed per recipe field, its full diff behind a control, Approve and Reject with a reason; a slice's checks, its sites, the PR its ledger records or the words \"no PR recorded\" when it records none, and the residue its clearance leaves, with Land; the census at zero and the uncovered residue, with Close; the lapsed and current versions, with Run autonomously and Stay supervised."
  {:evidence "round" :owner drain-fragment :reads [drain-fragment] :kind "guarantee" :source "judged"})

(Claim land-shown-beside-its-checks
  "Wherever the page offers Land on a slice it shows beside it the three checks lane-drain's land! makes — every rested-on plan landed, the newest review under the slice's recipe version passed (with its status and the findings remaining and parked), and the coordinator's clearance — and the recipe's ready gates as one list under that review's one overall verdict, with no pass or fail shown per gate. Land is offered only on a slice that is not closed, and only while record-workstream's slice-unlandable answers nil; it is the primary button only on a cleared slice. An uncleared slice slice-unlandable admits gets Land only as an override inside a menu, behind a confirm naming the coordinator's clearance as the check not passed. A slice slice-unlandable refuses shows its reason and no Land."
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
  "A drain's start is its first census reading under its current recipe. Its progress is: remaining (the newest reading), drained = max(0, start − remaining), rise = max(0, remaining − start), in flight = the newest reading's counts for the sites of its slices in flight ([slice-column-follows-its-position]), untouched = max(0, remaining − covered), where covered sums the newest reading's count of every site a slice in flight or an open plan names, each such site once; with the change since the previous reading and since the start; and exempt, the number of sites the newest reading's exempt list names, or :not-reported when that reading carries no list. A closed slice adds to none of these figures."
  {:evidence "round" :owner canvas.coordinator.view.drains/drain :reads [canvas.coordinator.view.drains/drain] :kind "guarantee" :source "judged"})

(Claim progress-measured-from-the-version-start-shown
  "The page words an exempt figure of :not-reported \"exemptions not reported\" and never shows it as zero; the index's meter is drained over start, and a drain with no reading under its recipe shows none."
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
  "view-drains' :sites holds every site the drain knows — the newest reading's groups, the sites of its exempt list, every plan's sites and every residue item's site — each once, with its count in the newest reading (zero when absent), its area (the first two dot-separated segments of its name, for display only), and one status, the first that holds of: exempt (the newest reading's exempt list names it; it carries that entry's why), residue (an item names it and no landed slice covers it), in a slice (a slice in flight plans it), landed (a landed slice planned it), planned (an open plan names it), untouched — so an exempt site is exempt with its why even where an older plan, slice or residue item names it; a closed slice covers no site. Its :tally counts the sites by status, each once, so total = draining (planned + in a slice) + done (landed) + residue + exempt + untouched; while the newest reading carries no exempt list no site is exempt and the exempt tally is not reported, never zero."
  {:evidence "round" :owner canvas.coordinator.view.drains/drain :reads [canvas.coordinator.view.drains/drain] :kind "guarantee" :source "judged"})

(Claim coverage-sites-by-area-on-page
  "Coverage groups sites by area, each area folded to its counts by status, opening to its sites coloured by status, residue and exempt in marks of their own; it filters by status and by text, and a selected site shows the plan, slice or residue item that covers it, and an exempt site its why; an exempt site's older plan, slice or residue item still shows on its slice and in the misfits-and-residue table, with no marker of them on its Coverage cell, and while the newest reading carries no exempt list Coverage says \"exemptions not reported\" where the exempt tally would stand — never an exempt figure of zero."
  {:evidence "round" :owner drain-fragment :reads [drain-fragment] :kind "guarantee" :source "judged"})

(Claim recipe-as-a-document-with-history
  "The Recipe tab shows the current recipe as a document — its steps numbered, its ready gates as a checklist, its standing orders as rules, its counter folded — then every version from record-drain's recipes, newest first, each with the reason of the proposal it approved and its line diff against the version before; every proposal that is pending (diffed against the current recipe, with Approve and Reject), rejected (with the person's reason) or passed over, from record-drain's proposals."
  {:evidence "round" :owner drain-fragment :reads [drain-fragment] :kind "guarantee" :source "judged"})

(Claim activity-is-the-ledger-in-order
  "The drain page's Activity tab lists every entry on the drain's ledger in the order it was appended, each with when, who wrote it, its kind in words and what it names (a proposal, a census reading, a plan, a slice, a misfit, a clearance, a residue item, an escalation)."
  {:evidence "round" :owner drain-fragment :reads [drain-fragment] :kind "guarantee" :source "judged"})

(Claim misfits-and-residue-one-table
  "The Overview lists every misfit record-drain's misfits gives, open or answered, and every residue item in one table: the site, the slice that raised or left it, its note, its disposition or answer, and whether it is open."
  {:evidence "round" :owner drain-fragment :reads [drain-fragment] :kind "guarantee" :source "judged"})

(Claim drain-header-says-purpose-and-standing
  "A drain's page opens, on every tab, with the exit criterion as its title, what established the pattern (a link to the workstream, or the commit), when it was chartered, the recipe version linking to the Recipe tab, the phase steps Claim, Chartered, Recipe approved, Draining, Exhausted, Closed, drawn by the steps control from ui-components-state's drain-phase-steps, with the current one marked — Closed once the drain is closed; otherwise by record-drain's drain-standing: :claim-owed and :claim-proposed mark Claim, :drain-chartered Chartered, :awaiting-census (a recipe, and none of its census yet) Recipe approved, :draining Draining, :drain-exhausted Exhausted — and the next move [next-move-derived-from-the-value]."
  {:evidence "round" :owner drain-page :reads [drain-page] :kind "guarantee" :source "judged"})

(Claim index-row-per-drain
  "/structure/drains lists one row per open drain, and no closed one: its exit criterion, a meter of drained over start, its readings under the current recipe as a sparkline, its count of slices in flight ([slice-column-follows-its-position], so no closed slice), its exempt figure from [progress-measured-from-the-version-start] — the count, or \"exemptions not reported\" — a needs-you badge with the count of :needs when any, and a flagged rise; each row links to /structure/drains/<project>/<ws-id>. A project whose drains coordinator-work's drains could not read is listed with why, never shown as having none."
  {:evidence "round" :owner ui-views :reads [drains-page drains-fragment] :kind "guarantee" :source "judged"})

(Claim new-controls-and-marks-are-house-components
  "The tabs, the key figures, the phase steps and the chart are each one public function of ui-components-control with its one rule and a catalog scene."
  {:evidence "round" :owner ui-components-control :reads [canvas.ui.surface/tabs canvas.ui.surface/stat canvas.ui.surface/steps canvas.ui.surface/chart] :kind "guarantee" :source "judged"})

(Claim new-controls-and-marks-are-house-components-state-words
  "ui-components-state says a drain's phase steps — the words of Chartered, Recipe approved, Draining, Exhausted and Closed, each done, current or ahead, as drain-phase-steps hands them to the steps control — a site's status — exempt and residue each in a mark and word of its own — a slice's board column — :closed among them, worded “closed” in a muted mark — and the next move's owner."
  {:evidence "round" :owner ui-components-state :reads [drain-phase-steps canvas.ui.surface/site-state-tag canvas.ui.surface/slice-state-tag canvas.ui.surface/owner-tag] :kind "guarantee" :source "judged"})

(Claim new-controls-and-marks-are-house-components-pages
  "The Structure slice's tab strip is drawn with ui-components-control's tabs, and the drain pages say phase steps, site status, slice column and the next move's owner only through ui-components-state."
  {:evidence "round" :owner ui-views :reads [structure-page drain-page drain-fragment] :kind "guarantee" :source "judged"})

(Claim screenshots-show-the-live-surface
  "Before the change lands, screenshots taken against the live dashboard show /structure/drains and each of the Overview, Coverage, Recipe and Activity tabs of brian's drain ws-20261126-815f7b, and one tab again after a 5-second refresh still on that tab; the index row, the progress figures and Coverage each show the drain's exemptions as its newest reading has them — exempt sites with their why, or \"exemptions not reported\"."
  {:evidence "round" :owner ui-views :reads [drains-page drain-page] :kind "guarantee" :source "judged"})

(Claim counter-reports-its-exemptions
  "read-counter reads a counter's output as a Reading: :remaining and :groups as before, and an optional :exempt, a vector of {:site s :why w} with both non-empty strings, each site named once and none of them counted in :groups — a site is either in the counter's scope or exempt from it. Output whose :exempt is not that is :invalid, like any other malformed reading. A reading whose output has no :exempt carries none, and an empty :exempt is kept as reporting no exempt site. take-census! compares a fresh reading with the newest on :remaining, :groups and :exempt, whether present included."
  {:evidence "round" :owner source-drain :reads [read-counter Reading take-census!] :kind "guarantee" :source "judged"})

(Claim census-keeps-the-exempt-list
  "A :census entry may carry :exempt in the Reading's shape, and record-census! writes it exactly when the reading carries one; an entry without it — every reading taken before this change among them — reads back without it and is never given one."
  {:evidence "round" :owner canvas.coordinator.record.drain/record-drain :reads [record-census! canvas.coordinator.record.drain/censuses] :kind "guarantee" :source "judged"})

(Claim census-keeps-the-exempt-list-in-readings
  "view-drains' :readings carry each reading's exempt count, or nil for one with no list."
  {:evidence "round" :owner canvas.coordinator.view.drains/drain :reads [canvas.coordinator.view.drains/drain] :kind "guarantee" :source "judged"})

(Claim census-keeps-the-exempt-list-in-readings-perspectives-word-not-reported
  "A reading's nil exempt count in view-drains' :readings, for one with no list, every perspective words as not reported."
  {:evidence "round" :owner view-drains :reads [canvas.coordinator.view.drains/drain view-drains] :kind "guarantee" :source "judged"})

(Claim exemption-apart-from-residue
  "view-drains reads an exemption — the counter's scope rule, the site is not in scope — only off the newest reading's exempt list, and a residue item — the coordinator's call on a site that was in scope — only off the drain's residue records; neither is derived from the other, so an exempt site is no residue item and a residue item never makes a site exempt."
  {:evidence "round" :owner canvas.coordinator.view.drains/drain :reads [canvas.coordinator.view.drains/drain] :kind "guarantee" :source "judged"})

(Claim exemption-apart-from-residue-labelled
  "The drain page labels exemptions and residue items apart wherever it shows them."
  {:evidence "round" :owner ui-views :reads [drain-fragment ui-views] :kind "guarantee" :source "judged"})

(Claim brians-counter-proposed-with-exemptions
  "brian's drain ws-20261126-815f7b is offered a recipe proposal whose counter prints a reading read-counter keeps with an :exempt list: each namespace its exemption takes wholly out of scope, with why; a namespace its current exempt set names that another of its rules still counts stays counted and is not listed. Approving it remains the person's act."
  {:evidence "round" :owner source-drain :reads [read-counter source-drain] :kind "guarantee" :source "judged"})
