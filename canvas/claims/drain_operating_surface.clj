(ns canvas.claims.drain-operating-surface
  "The claims the drain operating-surface redesign (ws-20261130-7e4221) commits nido to: an index
   of drains and a page per drain — header, Overview, Coverage, Recipe and Activity — read from
   one value per drain whose positions come from record-drain, whose activity is handed in by the
   work plane, and whose decisions owed the person each carry what deciding them needs.

   Each Claim's name is the claim's id, its docstring the statement, and its :about the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.lane.drain :refer [land! lane-drain reject!]]
            [canvas.coordinator.lane.drive :refer [lane-pipeline]]
            [canvas.coordinator.record.drain :refer [drain-position drain-standing misfits proposals recipes record-census! reject-proposal! slice-position]]
            [canvas.coordinator.record.workstream :refer [slice-unlandable]]
            [canvas.coordinator.report :refer [coordinator-report]]
            [canvas.coordinator.source.drain :refer [Reading last-poll next-start read-counter take-census!]]
            [canvas.coordinator.view.activity :refer [of]]
            [canvas.coordinator.view.drains :refer [view-drains]]
            [canvas.coordinator.work :refer [coordinator-work drain drain-act! drain-census! drains]]
            [canvas.tasks.nido-commit-gate :refer [nido-commit-gate]]
            [canvas.ui.surface :refer [drain-fragment drain-page drain-phase-steps drains-fragment drains-page structure-page ui-catalog-scenes ui-components-control ui-components-state]]))

(Claim one-reading-of-drain-and-slice-positions
  "record-drain's drain-position, drain-standing and slice-position are the one reading of where a drain and a slice stand on their recipes: lane-pipeline places a drain and a slice by them, view-drains shows them, and neither holds a condition of its own over drain or slice records that decides a position."
  {:about [drain-position drain-standing slice-position lane-pipeline view-drains] :evidence "round" :reads [drain-position drain-standing slice-position lane-pipeline view-drains] :kind "guarantee" :source "judged"})

(Claim slice-column-follows-its-position
  "Each slice in view-drains' value sits in exactly one board column, read from its slice-position, whether the core holds a landing on it, and whether it stands landed: :landed once landed; else :closed once its workstream is closed (a slice closed without landing, given up on); else :landing while its landing is under way (record-drain's landing-grants: a :merge grant held whose landing has not failed) or at :slice-landing; else :awaiting-land at :slice-cleared or :slice-autonomous; :ready-to-clear at :slice-reviewed; :in-review at :slice-implemented; :building at :slice-started or :implementing. An open plan is a :planned card. A slice is in flight while its column is neither :landed nor :closed. A slice at :slice-implemented never reads as started or building, and a closed slice never sits under a working column."
  {:about [view-drains] :evidence "round" :owner view-drains :reads [view-drains] :kind "guarantee" :source "judged"})

(Claim view-takes-what-runs-as-a-value
  "view-drains reads no core, pipeline or activity namespace. What runs on the drain and on each slice reaches it as the `observed` value coordinator-work's drain passes, composed by view-activity's of exactly as a board row's :doing is; the page says a slice's live activity from that value alone."
  {:about [view-drains drain of coordinator-work] :evidence "round" :reads [view-drains drain of coordinator-work] :kind "guarantee" :source "judged"})

(Claim next-move-derived-from-the-value
  "Each drain value carries one next move, derived from the value alone: the owner of the first of these rows that holds. (1) :person — :needs holds an item. (2) :coordinator — the drain's conductor is working, its position is :drain-chartered, a misfit is open, a slice sits at :ready-to-clear, or :poll says the source's last poll of its census failed. (3) :slice — a slice is in flight ([slice-column-follows-its-position]), naming each such slice and what it is doing. (4) :nido, awaiting the first census — the drain has no reading under its current recipe. (5) :nido, awaiting the start of the plan :next-start names. (6) :coordinator — otherwise: nothing source-drain would start, a plan resting on a withdrawn plan or on a slice closed without landing among those it never starts. The source's poll and its scheduling are read only as :poll and :next-start, which the value carries from source-drain's last-poll and next-start, never re-derived beside them; a closed slice sits in no column but :closed, so no row names it. Each move carries words saying why. The page's header shows it on every tab, and an empty Needs you section is replaced by it."
  {:about [view-drains drain-page next-start] :evidence "round" :reads [view-drains drain-page next-start] :kind "guarantee" :source "judged"})

(Claim needs-you-carries-each-decision
  "A drain value's :needs is exactly its open escalations (the drain's and those of its slices not closed), its pending proposals, each cleared slice slice-unlandable admits that [positions-owed-by-mode] places as the person's move, and its close while that claim places its exhausted position as the person's; and, on a drain whose autonomy lapsed, the offer to run autonomously under the current version. Each is a Need tagged by its :kind. The Overview shows a Needs you section only while :needs holds an item, one card per item with what deciding it needs beside its buttons: an escalation's question and options, answered on the workstream that raised it; a proposal's reason, a count of lines added and removed per recipe field, its full diff behind a control, Approve and Reject with a reason; a slice's checks, its sites, the PR its ledger records or the words \"no PR recorded\" when it records none, and the residue its clearance leaves, with Land; the census at zero and the uncovered residue, with Close; the lapsed and current versions, with Run autonomously and Stay supervised."
  {:about [view-drains drain-fragment slice-unlandable] :evidence "round" :reads [view-drains drain-fragment slice-unlandable] :kind "guarantee" :source "judged"})

(Claim land-shown-beside-its-checks
  "Wherever the page offers Land on a slice it shows beside it the three checks land! makes — every rested-on plan landed, the newest review under the slice's recipe version passed (with its status and the findings remaining and parked), and the coordinator's clearance — and the recipe's ready gates as one list under that review's one overall verdict, with no pass or fail shown per gate. Land is offered only on a slice that is not closed, and only while slice-unlandable answers nil; it is the primary button only on a cleared slice. An uncleared slice slice-unlandable admits gets Land only as an override inside a menu, behind a confirm naming the coordinator's clearance as the check not passed. A slice slice-unlandable refuses shows its reason and no Land."
  {:about [drain-fragment slice-unlandable land!] :evidence "round" :reads [drain-fragment slice-unlandable land!] :kind "guarantee" :source "judged"})

(Claim census-freshness-and-rise-shown
  "source-drain's last-poll answers when the source last read a drain's census and what it came to. view-drains carries it beside the newest reading, and the page says both when the census was last checked and since when it has read what it reads. A newest reading above the reading before it under the same recipe is flagged as a rise on the Overview and on the index row."
  {:about [last-poll view-drains drain-fragment drains-fragment] :evidence "round" :reads [last-poll view-drains drain-fragment drains-fragment] :kind "guarantee" :source "judged"})

(Claim progress-measured-from-the-version-start
  "A drain's start is its first census reading under its current recipe. Its progress is: remaining (the newest reading), drained = max(0, start − remaining), rise = max(0, remaining − start), in flight = the newest reading's counts for the sites of its slices in flight ([slice-column-follows-its-position]), untouched = max(0, remaining − covered), where covered sums the newest reading's count of every site a slice in flight or an open plan names, each such site once; with the change since the previous reading and since the start; and exempt, the number of sites the newest reading's exempt list names, or :not-reported when that reading carries no list, which the page words \"exemptions not reported\" and never shows as zero. A closed slice adds to none of these figures. The index's meter is drained over start; a drain with no reading under its recipe shows none."
  {:about [view-drains drains-fragment drain-fragment] :evidence "round" :reads [view-drains drains-fragment drain-fragment] :kind "guarantee" :source "judged"})

(Claim burndown-drawn-by-the-chart-control
  "The Overview draws every census reading of the drain over time with ui-components-control's chart: remaining as a line per recipe version, broken where the recipe changed and marked there, with a mark at each slice landing, and beside it each reading's exempt-site count as a second series that runs across recipe changes, a reading with no exempt list drawn as a gap marked not reported, never as a point at zero; an SVG whose geometry is computed from the readings, with no style attribute and the readings and marks in its accessible name."
  {:about [ui-components-control drain-fragment] :evidence "round" :reads [ui-components-control drain-fragment] :kind "guarantee" :source "judged"})

(Claim census-taken-on-demand
  "The Overview's Take census now posts to drain-census!, which runs source-drain's take-census! off the request — at most one at a time per drain in the dashboard process — and answers at once; until it returns the page says it is running, and then what it came to (appended, unchanged, or the failure's cause)."
  {:about [drain-census! take-census! drain-fragment] :evidence "round" :reads [drain-census! take-census! drain-fragment] :kind "guarantee" :source "judged"})

(Claim proposal-rejected-with-a-reason
  "The person may reject a pending recipe proposal with a reason: reject-proposal! appends a :recipe-rejected citing it and refuses one that is not pending; proposals marks it :rejected and it is no longer pending; lane-drain's reject! is a person's act the commit gate refuses from the coordinator's and every slice's turns, as it refuses approve; drain-act! carries it from the page; and the drain's coordinator is woken once with the proposal and the reason."
  {:about [reject-proposal! proposals reject! drain-act! nido-commit-gate lane-drain] :evidence "round" :reads [reject-proposal! proposals reject! drain-act! nido-commit-gate lane-drain] :kind "guarantee" :source "judged"})

(Claim tab-in-the-url-folds-in-signals
  "A drain page's tab is named by its URL (?tab=overview|coverage|recipe|activity, overview when none) and each tab is a link; its poll fetches that tab's fragment, so a refresh never changes the tab. Every fold, filter, selection, open confirm and typed reason inside the polled fragment is held in a page signal declared on chrome outside it and seeded only when missing; the fragment holds no details element and no dialog whose open state lives in the DOM."
  {:about [drain-page drain-fragment] :evidence "round" :reads [drain-page drain-fragment] :kind "guarantee" :source "judged"})

(Claim coverage-sites-by-area
  "view-drains' :sites holds every site the drain knows — the newest reading's groups, the sites of its exempt list, every plan's sites and every residue item's site — each once, with its count in the newest reading (zero when absent), its area (the first two dot-separated segments of its name, for display only), and one status, the first that holds of: exempt (the newest reading's exempt list names it; it carries that entry's why), residue (an item names it and no landed slice covers it), in a slice (a slice in flight plans it), landed (a landed slice planned it), planned (an open plan names it), untouched — so an exempt site is shown exempt with its why even where an older plan, slice or residue item names it, and those still show on their slice and in the misfits-and-residue table, with no marker of them on its Coverage cell; a closed slice covers no site. Its :tally counts the sites by status, each once, so total = draining (planned + in a slice) + done (landed) + residue + exempt + untouched. Coverage groups sites by area, each area folded to its counts by status, opening to its sites coloured by status, residue and exempt in marks of their own; it filters by status and by text, and a selected site shows the plan, slice or residue item that covers it, and an exempt site its why. While the newest reading carries no exempt list no site is exempt, and Coverage says \"exemptions not reported\" where the exempt tally would stand — never an exempt figure of zero."
  {:about [view-drains drain-fragment] :evidence "round" :reads [view-drains drain-fragment] :kind "guarantee" :source "judged"})

(Claim recipe-as-a-document-with-history
  "The Recipe tab shows the current recipe as a document — its steps numbered, its ready gates as a checklist, its standing orders as rules, its counter folded — then every version from recipes, newest first, each with the reason of the proposal it approved and its line diff against the version before; every proposal that is pending (diffed against the current recipe, with Approve and Reject), rejected (with the person's reason) or passed over, from proposals."
  {:about [recipes proposals drain-fragment] :evidence "round" :reads [recipes proposals drain-fragment] :kind "guarantee" :source "judged"})

(Claim activity-is-the-ledger-in-order
  "The Activity tab lists every entry on the drain's ledger in the order it was appended, each with when, who wrote it, its kind in words and what it names (a proposal, a census reading, a plan, a slice, a misfit, a clearance, a residue item, an escalation)."
  {:about [view-drains drain-fragment] :evidence "round" :reads [view-drains drain-fragment] :kind "guarantee" :source "judged"})

(Claim misfits-and-residue-one-table
  "The Overview lists every misfit, open or answered, and every residue item in one table: the site, the slice that raised or left it, its note, its disposition or answer, and whether it is open."
  {:about [misfits drain-fragment] :evidence "round" :reads [misfits drain-fragment] :kind "guarantee" :source "judged"})

(Claim drain-header-says-purpose-and-standing
  "A drain's page opens with the exit criterion as its title, what established the pattern (a link to the workstream, or the commit), when it was chartered, the recipe version linking to the Recipe tab, the phase steps Chartered, Recipe approved, Draining, Exhausted, Closed, drawn by the steps control from ui-components-state's drain-phase-steps, with the current one marked — Closed once the drain is closed; otherwise by drain-standing: :drain-chartered marks Chartered, :awaiting-census (a recipe, and none of its census yet) Recipe approved, :draining Draining, :drain-exhausted Exhausted — and the next move [next-move-derived-from-the-value] — on every tab."
  {:about [drain-page view-drains drain-standing drain-phase-steps] :evidence "round" :reads [drain-page view-drains drain-standing drain-phase-steps] :kind "guarantee" :source "judged"})

(Claim index-row-per-drain
  "/structure/drains lists one row per open drain, and no closed one: its exit criterion, a meter of drained over start, its readings under the current recipe as a sparkline, its count of slices in flight ([slice-column-follows-its-position], so no closed slice), its exempt figure from [progress-measured-from-the-version-start] — the count, or \"exemptions not reported\" — a needs-you badge with the count of :needs when any, and a flagged rise; each row links to /structure/drains/<project>/<ws-id>. A project whose drains drains could not read is listed with why, never shown as having none."
  {:about [drains-fragment drains-page drains] :evidence "round" :reads [drains-fragment drains-page drains] :kind "guarantee" :source "judged"})

(Claim new-controls-and-marks-are-house-components
  "The tabs, the key figures, the phase steps and the chart are each one public function of ui-components-control with its one rule and a catalog scene, and the Structure slice's tab strip is drawn with that tabs control; a drain's phase steps — the words of Chartered, Recipe approved, Draining, Exhausted and Closed, each done, current or ahead, as ui-components-state's drain-phase-steps hands them to the steps control — a site's status — exempt and residue each in a mark and word of its own — a slice's board column — :closed among them, worded “closed” in a muted mark — and the next move's owner are said only through ui-components-state; the drain pages write no control element, inline style or word table of their own."
  {:about [ui-components-control ui-components-state ui-catalog-scenes drain-fragment drain-page structure-page drain-phase-steps] :evidence "round" :reads [ui-components-control ui-components-state ui-catalog-scenes drain-fragment drain-page structure-page drain-phase-steps] :kind "guarantee" :source "judged"})

(Claim screenshots-show-the-live-surface
  "Before the change lands, screenshots taken against the live dashboard show /structure/drains and each of the Overview, Coverage, Recipe and Activity tabs of brian's drain ws-20261126-815f7b, and one tab again after a 5-second refresh still on that tab; the index row, the progress figures and Coverage each show the drain's exemptions as its newest reading has them — exempt sites with their why, or \"exemptions not reported\"."
  {:about [drains-page drain-page] :evidence "round" :reads [drains-page drain-page] :kind "guarantee" :source "judged"})

(Claim counter-reports-its-exemptions
  "read-counter reads a counter's output as a Reading: :remaining and :groups as before, and an optional :exempt, a vector of {:site s :why w} with both non-empty strings, each site named once and none of them counted in :groups — a site is either in the counter's scope or exempt from it. Output whose :exempt is not that is :invalid, like any other malformed reading. A reading whose output has no :exempt carries none, and an empty :exempt is kept as reporting no exempt site. take-census! compares a fresh reading with the newest on :remaining, :groups and :exempt, whether present included."
  {:about [read-counter Reading take-census!] :evidence "round" :reads [read-counter Reading take-census!] :kind "guarantee" :source "judged"})

(Claim census-keeps-the-exempt-list
  "A :census entry may carry :exempt in the Reading's shape, and record-census! writes it exactly when the reading carries one; an entry without it — every reading taken before this change among them — reads back without it and is never given one. view-drains' :readings carry each reading's exempt count, or nil for one with no list, which every perspective words as not reported."
  {:about [record-census! coordinator-report view-drains] :evidence "round" :reads [record-census! coordinator-report view-drains] :kind "guarantee" :source "judged"})

(Claim exemption-apart-from-residue
  "An exemption is the counter's scope rule — the site is not in scope — and is read only off the newest reading's exempt list; a residue item is the coordinator's call on a site that was in scope, read only off the drain's residue records. Neither is derived from the other: an exempt site is no residue item, a residue item never makes a site exempt, and the page labels the two apart wherever it shows them."
  {:about [view-drains drain-fragment] :evidence "round" :reads [view-drains drain-fragment] :kind "guarantee" :source "judged"})

(Claim brians-counter-proposed-with-exemptions
  "brian's drain ws-20261126-815f7b is offered a recipe proposal whose counter prints a reading read-counter keeps with an :exempt list: each namespace its exemption takes wholly out of scope, with why; a namespace its current exempt set names that another of its rules still counts stays counted and is not listed. Approving it remains the person's act."
  {:about [read-counter] :evidence "round" :owner read-counter :reads [read-counter] :kind "guarantee" :source "judged"})
