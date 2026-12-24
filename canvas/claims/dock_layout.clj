(ns canvas.claims.dock-layout
  "The claims the dock-layout design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares. Each
   is owned by the module whose code makes it true, or by the one operation it reads, and says one
   checkable thing: a property spanning the library and its host is stated once on each side."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.libraries.dock :refer [libraries-dock-frame]]
            [canvas.libraries.ui]
            [canvas.ui.surface :refer [ui-server ui-views ui-stylesheet]]))

;; ── the library: its boundary ───────────────────────────────────────────────────────────────────

(Claim frame-requires-no-nido
  "The dock library's frame namespace requires no nido namespace outside nido.libraries.dock."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim dock-tests-load-from-own-root
  "The dock library's tests run on the classpath libraries/dock/deps.edn declares."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim dock-deps-hold-no-nido
  "libraries/dock/deps.edn puts no nido source root on the classpath."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim dockview-vendored-with-licence
  "The dock library carries dockview's bundle under its resources together with dockview's MIT licence."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim library-has-one-namespace
  "nido.libraries.dock.frame is the only namespace under the dock library's source root."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim handle-drags-out
  "The frame docks an embedded panel in dockview where a person drops the handle of its slot."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim tab-drop-embeds
  "The frame embeds a panel in a slot when a person drops the panel's tab on a slot that accepts its kind."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

;; ── the library: the arrangement is the browser's ───────────────────────────────────────────────

(Claim arrangement-stored-in-browser
  "The frame stores a page's arrangement in the browser's localStorage under a key named by the page."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim arrangement-never-sent
  "The frame sends nothing of a page's arrangement to the server."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim arrangement-restored-on-load
  "The frame starts from a page's stored arrangement, or from the page's default groups and embeds when none is stored or the stored grid fails to restore."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim arrangement-follows-other-tabs
  "The frame takes up a page's arrangement when another tab of the same browser stores a new one."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim unplaced-kind-gets-a-tab
  "The frame adds a panel kind the arrangement does not place as a tab of the first group."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim panels-are-dockview-panels
  "The frame makes every present panel element of its page a dockview panel, unless a slot embeds it."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim dockview-splits-by-drag
  "dockview splits a group when a person drops a tab on one of the group's edges."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim dockview-resizes-by-sash
  "dockview resizes two neighbouring groups when a person drags the sash between them."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim dockview-tabs-by-drag
  "dockview adds a panel as a tab of a group when a person drops its tab on the group's centre or tab strip."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim maximise-control-on-every-group
  "The frame gives each group a header control for maximising."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim maximise-control-maximises
  "The header control maximises its group when no group is maximised."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim maximise-control-restores
  "The header control restores the layout when a group is maximised."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim double-click-maximises
  "Double-clicking a tab maximises its group when no group is maximised."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim double-click-restores
  "Double-clicking a tab restores the layout when a group is maximised."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim floating-groups-off
  "The frame turns dockview's floating groups off."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim frame-element-carries-no-id
  "frame draws the dock-frame element without an id."
  {:evidence "round" :owner canvas.libraries.dock/frame :reads [canvas.libraries.dock/frame] :kind "guarantee" :source "judged"})

(Claim patch-by-id-reaches-moved-panels
  "A Datastar patch by id reaches a panel element wherever the frame has moved it in the document."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim docked-arrangement-in-dockview
  "The frame holds where each docked panel sits in dockview's state."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim embeds-in-the-frame-map
  "The frame holds which panels each slot embeds in a map of its own."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

;; ── the library: contents stay the server's ─────────────────────────────────────────────────────

(Claim content-moved-not-copied
  "The frame moves a panel's element into a dockview panel or a slot and never copies it."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim panels-rendered-always
  "The frame keeps every panel's element in the document while its tab is inactive."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim slot-embeds-only-what-it-accepts
  "The frame embeds a panel in a host's slot only when the slot accepts the panel's kind."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim absent-group-hidden
  "After every change to the arrangement or to a panel's presence, the frame hides each group in which no panel is present."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim absent-tab-hidden
  "The frame hides an absent panel's tab in a group that holds a present panel."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim absence-keeps-arrangement
  "The frame stores no group of a page's arrangement as hidden."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim presence-followed-live
  "The frame follows a change to a panel's data-dock-present attribute without a reload."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim slot-carries-no-id
  "slot draws an element without an id."
  {:evidence "round" :owner canvas.libraries.dock/slot :reads [canvas.libraries.dock/slot] :kind "guarantee" :source "judged"})

(Claim frame-names-its-page
  "frame puts the page's name into the page's Datastar signals."
  {:evidence "round" :owner canvas.libraries.dock/frame :reads [canvas.libraries.dock/frame] :kind "guarantee" :source "judged"})

(Claim page-of-reads-the-page-alone
  "page-of reads nothing of a request's signals but the page name a frame put there."
  {:evidence "round" :owner canvas.libraries.dock/page-of :reads [canvas.libraries.dock/page-of] :kind "guarantee" :source "judged"})

;; ── the library: its stylesheets ────────────────────────────────────────────────────────────────

(Claim asset-answers-own-names
  "asset answers only the names of the frame's own assets."
  {:evidence "round" :owner canvas.libraries.dock/asset :reads [canvas.libraries.dock/asset] :kind "guarantee" :source "judged"})

(Claim asset-layers-stylesheets
  "asset serves the frame's stylesheet wrapped in the frame's cascade layer."
  {:evidence "round" :owner canvas.libraries.dock/asset :reads [canvas.libraries.dock/asset] :kind "guarantee" :source "judged"})

(Claim injected-styles-layered
  "The frame moves the stylesheet dockview's bundle injects into the frame's cascade layer."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

;; ── the library: the demo ───────────────────────────────────────────────────────────────────────

(Claim demo-runs-on-own-classpath
  "The library's demo is served on the classpath libraries/dock/deps.edn declares."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim demo-loads-datastar
  "The library's demo page loads Datastar."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim demo-patches-a-moved-panel
  "The library's demo patches by id the element of a panel the frame has arranged."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

;; ── the research ────────────────────────────────────────────────────────────────────────────────

(Claim research-in-reference
  "docs/reference/dock-layout-research.md compares dockview, Datastar, their synthesis and the alternatives."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim research-recommends
  "docs/reference/dock-layout-research.md recommends one of the approaches it compares."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim research-reassesses-dockview
  "docs/reference/dock-layout-research.md reassesses dockview for a layout the browser owns."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim research-cited-by-reference
  "The dock library's reference document cites docs/reference/dock-layout-research.md."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "guarantee" :source "judged"})

(Claim research-delivered-before-design
  "The research comparison was delivered to the person before the workstream's first design record was written."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "assumption" :source "judged"})

(Claim research-answered-before-design
  "The person answered the research comparison before the workstream's first design record was written."
  {:evidence "round" :owner libraries-dock-frame :reads [libraries-dock-frame] :kind "assumption" :source "judged"})

;; ── the host: the workstream page ───────────────────────────────────────────────────────────────

(Claim page-drawn-through-the-frame
  "workstream-page draws the workstream page's panels with the dock library's frame."
  {:evidence "round" :owner canvas.ui.surface/workstream-page :reads [canvas.ui.surface/workstream-page] :kind "guarantee" :source "judged"})

(Claim page-default-embeds-the-ask
  "workstream-page's default arrangement embeds the Ask in the pane's slot."
  {:evidence "round" :owner canvas.ui.surface/workstream-page :reads [canvas.ui.surface/workstream-page] :kind "guarantee" :source "judged"})

(Claim slot-between-pane-regions
  "workstream-page draws the Ask's slot between #ws-pane and #ws-pane-tail, inside neither."
  {:evidence "round" :owner canvas.ui.surface/workstream-page :reads [canvas.ui.surface/workstream-page] :kind "guarantee" :source "judged"})

(Claim ask-drawn-always
  "On the workstream page #ws-ask is drawn whether or not the workstream asks something."
  {:evidence "round" :owner ui-views :reads [ui-views] :kind "guarantee" :source "judged"})

(Claim ask-marked-absent
  "On the workstream page #ws-ask is marked absent exactly while the workstream asks nothing."
  {:evidence "round" :owner ui-views :reads [ui-views] :kind "guarantee" :source "judged"})

(Claim ask-drawn-by-one-render
  "Every place the dashboard draws a workstream's Ask — the board's pane inline, the workstream page's #ws-ask — draws it with the one Ask card render."
  {:evidence "round" :owner ui-views :reads [ui-views] :kind "guarantee" :source "judged"})

(Claim ask-in-one-home
  "On the workstream page the Ask's card is drawn once, in #ws-ask."
  {:evidence "round" :owner ui-views :reads [ui-views] :kind "guarantee" :source "judged"})

(Claim ask-keeps-an-answer
  "The Ask card seeds its signals only where they are missing, so re-drawing it keeps an answer being written."
  {:evidence "round" :owner ui-views :reads [ui-views] :kind "guarantee" :source "judged"})

(Claim page-fragment-is-the-regions
  "workstream-page-fragment answers #ws-pane, #ws-pane-tail and #ws-ask and nothing of the frame."
  {:evidence "round" :owner canvas.ui.surface/workstream-page-fragment :reads [canvas.ui.surface/workstream-page-fragment] :kind "guarantee" :source "judged"})

(Claim page-pane-names-page-fragment
  "The pane drawn on the workstream page is kept current from /_fragment/workstream-page/:project/:ws-id."
  {:evidence "round" :owner ui-views :reads [ui-views] :kind "guarantee" :source "judged"})

(Claim other-panes-name-own-fragment
  "The pane drawn anywhere but the workstream page is kept current from /_fragment/workstream/:project/:ws-id."
  {:evidence "round" :owner canvas.ui.surface/workstream-pane :reads [canvas.ui.surface/workstream-pane] :kind "guarantee" :source "judged"})

(Claim pane-is-one-region
  "workstream-pane draws the pane under one root element, #ws-pane."
  {:evidence "round" :owner canvas.ui.surface/workstream-pane :reads [canvas.ui.surface/workstream-pane] :kind "guarantee" :source "judged"})

(Claim pages-load-datastar
  "Every dashboard page ui-views draws loads Datastar."
  {:evidence "round" :owner ui-views :reads [ui-views] :kind "guarantee" :source "judged"})

;; ── the host: the server ────────────────────────────────────────────────────────────────────────

(Claim server-stores-no-arrangement
  "The dashboard server stores no dock arrangement."
  {:evidence "round" :owner ui-server :reads [ui-server] :kind "guarantee" :source "judged"})

(Claim server-reads-no-arrangement
  "The dashboard server reads nothing of a dock arrangement from a request."
  {:evidence "round" :owner ui-server :reads [ui-server] :kind "guarantee" :source "judged"})

(Claim page-actions-answer-the-regions
  "The dashboard answers a pane action whose posted signals name the workstream page with #ws-pane, #ws-pane-tail and #ws-ask."
  {:evidence "round" :owner ui-server :reads [ui-server] :kind "guarantee" :source "judged"})

(Claim board-actions-answer-the-pane
  "The dashboard answers a pane action posted from anywhere but the workstream page with #ws-pane alone."
  {:evidence "round" :owner ui-server :reads [ui-server] :kind "guarantee" :source "judged"})

(Claim page-gate-toast-polls-page-fragment
  "A gate action whose posted signals name the workstream page answers with a toast kept current from the page's fragment."
  {:evidence "round" :owner ui-server :reads [ui-server] :kind "guarantee" :source "judged"})

(Claim dashboard-serves-frame-assets
  "The dashboard serves the dock frame's assets at /_dock/:name and nothing else there."
  {:evidence "round" :owner ui-server :reads [ui-server] :kind "guarantee" :source "judged"})

;; ── the host: the stylesheet ────────────────────────────────────────────────────────────────────

(Claim dock-skin-in-the-one-stylesheet
  "nido's skin for the dock frame reaches a page only through nido's one assembled stylesheet."
  {:evidence "round" :owner ui-stylesheet :reads [ui-stylesheet] :kind "guarantee" :source "judged"})

(Claim dock-layer-beneath-nido
  "nido's stylesheet orders the dock frame's cascade layer beneath every layer of its own."
  {:evidence "round" :owner ui-stylesheet :reads [ui-stylesheet] :kind "guarantee" :source "judged"})

(Claim beneath-layers-come-first
  "stylesheet declares the layers an app names beneath before every layer of its own."
  {:evidence "round" :owner canvas.libraries.ui/stylesheet :reads [canvas.libraries.ui/stylesheet] :kind "guarantee" :source "judged"})

(Claim fixed-geometry-outside-the-frame
  "Outside a dock frame the stylesheet sizes page regions only by fixed class rules."
  {:evidence "round" :owner ui-stylesheet :reads [ui-stylesheet] :kind "guarantee" :source "judged"})
