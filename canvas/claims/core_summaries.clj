(ns canvas.claims.core-summaries
  "The claims the core-summaries design (workstream ws-20261124-84c150) commits nido to: the core
   keeps a reading of every workstream beside its state, and Needs you reads its gates from
   read-gates. Each Claim's name is the claim's id, its docstring the statement, and its :about the
   elements it is about."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.work :refer [all-gates gate gates read-gates]]
            [canvas.core.client :refer [core-client]]
            [canvas.core.domain :refer [awaiting-person summary]]
            [canvas.core.store :refer [asking core-store]]
            [canvas.ui.surface :refer [derive-screen needs-fragment rail-status-fragment ui-server]]))

(Claim summary-is-a-reading-of-state
  "A workstream's stored summary is always domain/summary of its stored state: core-store writes it in the same transaction that writes the state, and rebuild! and the open-time backfill write it from the stored state; verify reports any workstream whose stored summary differs. A test commits every command the domain admits and finds each summary written equal to domain/summary of the fold of that workstream's events."
  {:about [summary core-store] :evidence "test" :reads [summary core-store] :kind "guarantee" :source "judged"})

(Claim asking-is-open-ask-not-closed
  "store/asking answers, for a project, exactly the workstreams whose state holds an open operator ask and is not closed, with their whole states, reading no other workstream's state."
  {:about [asking awaiting-person] :evidence "round" :reads [asking awaiting-person] :kind "guarantee" :source "judged"})

(Claim asking-serves-the-cards-in-time
  "One :asking request answers everything a project's core asks' cards show — each open ask's question, who owes the move, the workstream's title — read from the states it returns."
  {:about [asking] :evidence "round" :owner asking :reads [asking] :kind "guarantee" :source "judged"})

(Claim gates-from-the-core
  "all-gates reads each project's core asks with one :asking request and builds each such gate from that workstream's record, its sessions and its open asks; beside them it takes, of the rows this process holds, the card of each whose activity answers :needs-you with no core ask open [needs-you-list-is-the-activity]. It builds and refreshes no row and folds no other workstream's ledger, and a slice's gate is a card of its own."
  {:about [all-gates] :evidence "test" :owner all-gates :reads [all-gates] :kind "guarantee" :source "judged"})

(Claim pane-gate-from-the-core
  "gate answers a workstream's gate afresh on each call: the core's ask or stall for it, read from its project's states as the core holds them on that call (the stamp-checked copy, which re-reads every state whose stamp moved), and otherwise the card the Needs you list's derivation makes (a landing, a failed start, a move the position owes) applied to a row computed from the workstream's own records on that call, never to the row this process holds. It installs nothing into the held rows and takes no project lock [renders-make-no-refresh]. So the pane's question card is the one Needs you will hold once its held row catches up, and may lead that held card by the lag [held-rows-staleness] states; nil when it holds none."
  {:about [gate] :evidence "round" :owner gate :reads [gate] :kind "guarantee" :source "judged"})

(Claim unread-project-said
  "read-gates answers a GateReading, the boundary where each project's core reply becomes its outcome: a project whose :asking read fails — no core answers, or it answers an error — is a key of :unavailable with the reason and contributes no gates. derive-screen carries :unavailable into the screen, Needs you renders a not-loaded line for each such project, and 'Nothing needs you right now.' renders only when no gate and no unavailable project is left."
  {:about [read-gates derive-screen needs-fragment] :evidence "test" :reads [read-gates derive-screen needs-fragment] :kind "guarantee" :source "judged"})

(Claim badge-says-unread
  "The rail badge — in a page's chrome, in the needs and workstreams fragments and in the ops panel's patch — shows the count of read-gates' :gates when its :unavailable is empty, and otherwise marks the count as not fully read, never with the empty badge's zero style, so an unread project never shows as nothing needing you."
  {:about [rail-status-fragment read-gates ui-server] :evidence "test" :reads [rail-status-fragment read-gates ui-server] :kind "guarantee" :source "judged"})

(Claim needs-you-without-the-board
  "Needs you, its poll and every page's rail badge take their gates and :unavailable from read-gates alone [unread-project-said], and a pane's question card from gate [pane-gate-from-the-core]; rendering Needs you or its poll makes no list refresh and calls no all-grouped. A response that also draws a board list or a selected pane's rows draws them as held, and waits on no refresh and no first build [render-never-builds]."
  {:about [derive-screen ui-server] :evidence "round" :reads [derive-screen ui-server] :kind "guarantee" :source "judged"})
