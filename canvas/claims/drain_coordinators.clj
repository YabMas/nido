(ns canvas.claims.drain-coordinators
  "The claims the drain-coordinators design (ws-20261127-8af672) commits nido to: an open drain's
   coordinator is woken by notices nido posts to the drain's core workstream — its charter, each
   census, landing and failed landing — and is briefed as the drain's coordinator; closing a drain
   closes its core workstream, which retires its conductor.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.boot.intake :refer [boot-intake]]
            [canvas.coordinator.lane.drain :refer [lane-drain close! coordinator-brief propose! wakes!]]
            [canvas.coordinator.record.drain :refer [record-drain]]
            [canvas.coordinator.work :refer [drain-act! drain-wakes!]]
            [canvas.core.buffer :refer [brief conductor-spec-fn core-buffer person-input? wake-owed?]]
            [canvas.core.domain :refer [core-domain decide evolve]]
            [canvas.core.release :refer [core-release]]))

(Claim charter-wakes-coordinator
  "wakes! gives a drain with no approved recipe version and no pending proposal a wake event keyed by its :drain charter entry, so the intake pass posts it once and the drain's conductor is woken with no person's act."
  {:evidence "round" :owner wakes! :reads [wakes!] :kind "guarantee" :source "judged"})

(Claim charter-turn-proposes-recipe
  "The coordinator brief of a drain with no approved recipe version says none is approved: once the drain's claim is approved it asks the turn to propose one, as the method for that claim, and before then it says none can be proposed until the claim is approved. propose!, run from the drain's conductor turn on a drain whose claim is approved, appends a :recipe-proposed entry to the drain's ledger."
  {:evidence "round" :owner lane-drain :reads [coordinator-brief propose!] :kind "guarantee" :source "judged"})

(Claim drain-wakes-are-census-and-landings
  "wakes! wakes a drain's coordinator once, and only once, for each event that gives it something to do: its charter while no recipe is approved or proposed, a proposal the person rejected, a census reading, a slice that landed, its last phase included, or was closed without landing, each again when it was reopened and then closed anew — save one a turn of the coordinator began after, having heard a wake for that slice under the name a wake carries where nothing was reopened, since that turn's brief says where the slice stands —, neither of them one closed between phases, a misfit no answer names, a slice handed back — reviewed and uncleared, or returned by the coordinator and told so, whatever its review says, with every job the core holds for it ended, nothing in its conductor's inbox and no ask of it open, and anew when it is sent on to more work and hands back again — a slice's granted landing that failed — its turn's end, or its landing step refused or ejected from the queue — an exit that holds while a graduation is owed, and one that holds while findings are open on the drain. Each wake is keyed by its event, whichever pass first sees it."
  {:evidence "round" :owner wakes! :reads [wakes!] :kind "guarantee" :source "judged"})

(Claim landing-turn-marked
  "A unit turn that ends other than completed while its workstream holds the :merge grant and its unit has not merged is marked in state as having ended under the grant, by whichever fold ends it — :turn-ended, :operator-ask-raised cancelling a concerned unit's running turns, or :unit-held cancelling a held unit's active turn."
  {:evidence "round" :owner evolve :reads [evolve] :kind "guarantee" :source "judged"})

(Claim landing-turn-marked-read-off-the-mark
  "No unit turn other than one that ends other than completed while its workstream holds the :merge grant and its unit has not merged is marked as having ended under the grant; whether a turn was a failed landing is read off that mark, never inferred later from the grants state holds then."
  {:evidence "round" :owner core-domain :reads [evolve core-domain] :kind "guarantee" :source "judged"})

(Claim wakes-posted-as-keyed-chat
  "The core keeps every notice id posted to a workstream in its state's :notices for the workstream's life: decide refuses a :post-notice whose id :notices already holds, and evolve folds a notice into :notices and into an inbox item of kind :notice, which is not a person's input, and never into :chat."
  {:evidence "round" :owner core-domain :reads [decide evolve] :kind "guarantee" :source "judged"})

(Claim wakes-posted-as-keyed-chat-drain-side
  "A drain wake reaches the core as a :post-notice command whose notice id is the event's key, sent through the drain-core map, carrying the event and not the coordinator brief; lane-drain reads :notices through the drain-core map's state read, and counts an event posted when its key is in :notices or is the id of a chat message posted as a wake before notices existed."
  {:evidence "round" :owner lane-drain :reads [wakes! lane-drain] :kind "guarantee" :source "judged"})

(Claim conductor-brief-is-generic
  "A conductor turn on a workstream whose ledger index holds a :drain birth entry is told the drain's coordinator brief, as nido's own verb answers it when the turn's spec is made, in place of the generic role and the generic Rules for conducting units; it keeps the generic Rules on asking the person — mcp__nido__ask as the only tool call of its turn, written to the ask briefing — and on the person's chat messages, and what it has not yet heard and the workstream now as the generic brief gives them. When the verb gives no brief, the drain's wake is withheld: core-buffer submits no command under the wake's key, so nothing is committed there, and decides the drain's wake again no later than a retry interval after withholding it, until a brief is given; meanwhile what it would hear stays in its inbox. A conductor turn on any other workstream is told the generic brief exactly as before, and the brief reader is not asked for it."
  {:evidence "round" :owner core-buffer :reads [brief conductor-spec-fn canvas.core.buffer/drain-brief-reader] :kind "guarantee" :source "judged"})

(Claim brief-states-runnable-levers
  "The coordinator brief prints each lever as `nido drain:…` — the `nido` command of the release the clutch runs — which resolves from the core's workstream directory; it says that what is the person's to decide is asked of the person, leaving how an ask is made to the Rules its turn is told beside it, but for the exact words of the one answer the lever that approves the claim takes, and that a misfit escalated through drain:answer is put as one question; it says nothing about which tools the turn may act through; it states a failed landing among its wakes."
  {:evidence "round" :owner coordinator-brief :reads [coordinator-brief] :kind "guarantee" :source "judged"})

(Claim escalations-read-through-record-drain
  "The coordinator brief reads a drain's open escalations through a record-drain reading."
  {:evidence "round" :owner coordinator-brief :reads [coordinator-brief] :kind "guarantee" :source "judged"})

(Claim drain-close-is-ledger-only
  "close! commits :exit-observed, then a keyed :close-workstream through the drain-core map its caller hands it, then :closed, so no conductor turn starts on a drain after close! commits its :closed entry; a drain whose ledger closure stands by any other path is closed in the core by the next wakes! pass, which sends the same keyed close for any drain whose ledger closure stands while the core holds it open."
  {:evidence "round" :owner lane-drain :reads [close! wakes!] :kind "guarantee" :source "judged"})

(Claim slice-landing-heard-by-slice
  "A slice lands by a :merge grant on the slice's own workstream, the person's or, on an autonomous drain, nido's."
  {:evidence "round" :owner lane-drain :reads [wakes! lane-drain] :kind "guarantee" :source "judged"})

(Claim slice-landing-heard-by-slice-drain-hears
  "The drain's conductor hears of a slice landing's outcome as a notice — once for the slice when it lands, once for each of its unit turns [landing-turn-marked] marks, and once for each refused :landing step of it [landing-refusal-marked] marks."
  {:evidence "round" :owner wakes! :reads [wakes!] :kind "guarantee" :source "judged"})

(Claim only-observed-events-wake
  "A notice wakes a conductor as any inbox item does, under the cap on turns hearing no person's input; a drain conductor turn is never owed to anything but an item in its inbox."
  {:evidence "round" :owner core-buffer :reads [wake-owed? person-input?] :kind "guarantee" :source "judged"})
