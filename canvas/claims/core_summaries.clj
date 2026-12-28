(ns canvas.claims.core-summaries
  "The claims the core-summaries design (workstream ws-20261124-84c150) commits nido to: the core
   keeps a reading of every workstream beside its state, and Needs you reads its gates from
   read-gates. Each Claim's name is the claim's id, its docstring the statement, and its :reads the
   elements it is about."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.work :refer [coordinator-work all-gates gate gates read-gates]]
            [canvas.core.client :refer [core-client]]
            [canvas.core.domain :refer [awaiting-person summary]]
            [canvas.core.store :refer [asking core-store]]
            [canvas.ui.surface :refer [derive-screen needs-fragment rail-status-fragment ui-server]]))

(Claim summary-is-a-reading-of-state
  "A workstream's summary is always core-domain's summary of its committed state: core-store derives it, when it is read, from the state the log folds to, and keeps it only as a cache keyed by the workstream's stamp, so no summary is written, backfilled or stored apart from the state it is read off, and none can differ from it."
  {:evidence "test" :owner core-store :reads [canvas.core.store/commit! canvas.core.store/summaries canvas.core.store/open] :kind "guarantee" :source "judged"})

(Claim asking-is-open-ask-not-closed
  "asking answers, for a project, exactly the workstreams whose state holds an open operator ask and is neither discarded nor closed — one closed between the phases of its plan counting as open here — with their whole states, reading no other workstream's state."
  {:evidence "round" :owner asking :reads [asking] :kind "guarantee" :source "judged"})

(Claim asking-serves-the-cards-in-time
  "One :asking request answers everything a project's core asks' cards show — each open ask's question, who owes the move, the workstream's title — read from the states it returns."
  {:evidence "round" :owner core-store :reads [asking core-store] :kind "guarantee" :source "judged"})

(Claim gates-from-the-core
  "all-gates reads each project's open asks off this process's copy of the core (current by the copy's one rule, as gate reads it [pane-gate-from-the-core]), never with a request that sends every asking state whole, and builds each such gate from that workstream's record, its sessions and its open asks; beside them it cards, off the same copy, each workstream the core holds whose activity reads it stalled, from the core's state and that workstream's own records [stalls-carded-without-rows], and of the rows this process holds, the card of each whose activity answers :needs-you with no core ask open [needs-you-list-is-the-activity]. It installs and refreshes no held row, and a slice's gate is a card of its own."
  {:evidence "test" :owner coordinator-work :reads [all-gates coordinator-work] :kind "guarantee" :source "judged"})

(Claim pane-gate-from-the-core
  "gate answers a workstream's gate afresh on each call: the core's ask or stall for it, read from its project's states off this process's copy of the core as the copy's one rule keeps it current on that call — the followed feed caught up, a view's own read of the project, or else the project's stamps asked and every state whose stamp moved read again — and otherwise the card the Needs you list's derivation makes (a landing, a failed start, a move the position owes) applied to a row computed from the workstream's own records on that call, never to the row this process holds. It installs nothing into the held rows and takes no project lock [renders-make-no-refresh]. It answers nil when it holds none."
  {:evidence "round" :owner gate :reads [gate] :kind "guarantee" :source "judged"})

(Claim pane-gate-from-the-core-leads-needs-you
  "The pane's question card gate answers is the one Needs you will hold once its held row catches up, and may lead that held card by the lag [held-rows-staleness] states."
  {:evidence "round" :owner coordinator-work :reads [gate coordinator-work] :kind "guarantee" :source "judged"})

(Claim unread-project-said
  "read-gates answers a GateReading, the boundary where each project's core reply becomes its outcome: a project whose :asking read fails — no core answers, or it answers an error — is a key of :unavailable with the reason and contributes no gates."
  {:evidence "test" :owner coordinator-work :reads [read-gates canvas.coordinator.work/GateReading] :kind "guarantee" :source "judged"})

(Claim unread-project-said-screen-carries
  "derive-screen carries read-gates' :unavailable into the screen."
  {:evidence "test" :owner derive-screen :reads [derive-screen] :kind "guarantee" :source "judged"})

(Claim unread-project-said-needs-says-it
  "Needs you shows the focused project, one section per kind: while the focused project's gates could not be read every section, chat included, says that project is not loaded, so no list reads as empty; a section says 'Nothing here.' only when it holds no item and the project's gates were read. Another project's unread gates are said on the project switcher [badge-says-unread], not in this list."
  {:evidence "test" :owner needs-fragment :reads [needs-fragment] :kind "guarantee" :source "judged"})

(Claim badge-says-unread
  "The top bar's needs badges — one per needs kind, wherever the top bar is drawn or patched (rail-status-fragment) — each show the focused project's count of that kind from the one tally the request counted, and a gate kind's badge of a project whose gates could not be read marks its count as not fully read, never with the empty badge's zero style; the project switcher marks each project's count summed over the kinds the same way, so an unread project, focused or not, never shows as nothing needing you."
  {:evidence "test" :owner canvas.ui.surface/ui-views :reads [rail-status-fragment canvas.ui.surface/ui-views] :kind "guarantee" :source "judged"})

(Claim needs-you-without-the-board
  "Needs you, its poll and every page's rail badge take their gates and :unavailable from read-gates alone [unread-project-said], and a pane's question card from gate [pane-gate-from-the-core]; rendering Needs you or its poll makes no list refresh and calls no all-grouped. A response that also draws a board list draws its rows as held; a selected pane's detail is computed on that call, as the board would place it, from that one workstream's own records and sessions and from whatever else its place there rests on, as a drain's rests on whether a slice of it is open, and installs nothing into the held rows; neither waits on a list refresh or a first build [render-never-builds]."
  {:evidence "round" :owner ui-server :reads [derive-screen ui-server] :kind "guarantee" :source "judged"})
