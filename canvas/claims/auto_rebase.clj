(ns canvas.claims.auto-rebase
  "The claims the auto-rebase design commits nido to: when a project's main moves, by any landing
   procedure, every open workstream with a unit in that project is told, owes that unit a rebase in
   core state, and its conductor directs the rebase as the unit's next turn once any running turn
   ends — the unit resolving conflicts and re-running the checks itself, and asking the person only
   when it can name the design claim or done-when condition the move breaks.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.boot.intake :as intake]
            [canvas.coordinator.lane.rebase :as lrebase]
            [canvas.coordinator.source.main :as smain]
            [canvas.core.buffer :as buffer]
            [canvas.core.domain :as domain]
            [canvas.session.chat :as chat]
            [canvas.tasks.nido-workstream :as nw]))

(Claim main-move-observed
  "source-main runs one instance per project the clutch holds with a checkout directory, needing no github.edn and no landing declaration. Each pass reads the commit origin's main names without changing the checkout, and, whenever that commit differs from its persisted cursor, delivers one event naming it, identified by project, commit and the time of the pass that read it, advancing the cursor to the commit only once that event is delivered; with no cursor it records the tip and delivers nothing, and a tip that moved while the host was down is delivered on its first pass."
  {:evidence "round" :owner smain/source-main :reads [smain/source-main] :kind "guarantee" :source "judged"})

(Claim every-open-workstream-noted
  "On a main-moved event, lane-rebase sends :note-main-moved, keyed by the event and the workstream, to every core workstream that is open and has an open unit in that project, naming the units whose working copy already holds the commit (asked of session-change's holds?)."
  {:evidence "round" :owner lrebase/on-main-moved! :reads [lrebase/on-main-moved!] :kind "guarantee" :source "judged"})

(Claim every-open-workstream-noted-core-only-through-boot-intake
  "lane-rebase reaches the core only through functions boot-intake hands it."
  {:evidence "round" :owner lrebase/lane-rebase :reads [lrebase/on-main-moved! lrebase/lane-rebase] :kind "guarantee" :source "judged"})

(Claim every-open-workstream-noted-dispatch
  "dispatch! hands each main-moved event to lane-rebase until a run of it returns, under the keyed write of [consumers-get-core-fns-injected]."
  {:evidence "round" :owner intake/boot-intake :reads [intake/dispatch! intake/boot-intake] :kind "guarantee" :source "judged"})

(Claim rebase-owed-is-state
  "A workstream's state holds, per project, the newest main noted — a commit and the time it was observed, newest by that time — and, per unit, its base: the commit it was last brought onto, or, for a unit opened while its project had a noted main, that main until it is brought onto another; and, per unit, the commit its last failed rebase was tried against. rebases-owed answers the open units whose project has a noted main their base differs from and their last failed rebase was not tried against, a unit with no base included: one attempt per main commit, the next owed only once main moves to a newer commit. :note-main-moved {:project :commit :observed-at} is refused on a closed workstream, on a run, journal or loop, when its :observed-at is not later than that of the project's noted main, when its :project is not a string, and when its :commit is not a non-blank string — never for which commit it names. Accepted, it records its commit and :observed-at as the project's noted main and takes that commit as the base of the units it names as already holding it; when the noted commit changed, it also removes any unheard :main-moved item of the same project and puts one :main-moved item naming the project and the commit in the inbox when some open unit of that project then owes a rebase. :record-rebase {:unit :onto} sets the unit's base and is refused unless :onto is the newest commit noted for its project; accepted, it appends to the workstream's ledger, in the same commit, one :rebased entry naming the unit and :onto. :record-rebase-failed {:unit :onto :reason} sets the commit the unit's last failed rebase was tried against to :onto, leaving its base as it was, and is refused unless :onto is the newest commit noted for its project; accepted, it appends to the workstream's ledger, in the same commit, one :rebase-failed entry naming the unit, :onto and :reason. None of these commands cancels, holds or resumes a turn."
  {:evidence "round" :owner domain/core-domain :reads [domain/core-domain domain/rebases-owed] :kind "guarantee" :source "judged"})

(Claim conductor-directs-the-rebase
  "For every unit rebases-owed names, every conductor brief says it owes a rebase onto the noted commit and directs: if the unit has no active turn, start its next turn as the rebase, before any other direction to that unit; while a turn of it is active — running, asked and awaiting the person's answer, or resolved and awaiting resumption — direct nothing to that unit and wait to hear that turn end. It never tells the conductor to ask the person whether to rebase, and says nothing of a rebase for a unit that owes none. This rebase is told only for a main rebases-owed names, and every line of the brief telling the conductor to direct no unit because a landing stands refused or the move is the person's excepts this rebase in its own text, as [conductor-told-the-refusal] states; the rebase a refused landing's direction gives is that direction's own and unchanged here."
  {:evidence "round" :owner buffer/brief :reads [buffer/brief] :kind "guarantee" :source "judged"})

(Claim rebase-turn-contract
  "The rebase direction the brief gives tells the unit to: run nido's rebase verb onto the owed commit; resolve every conflict itself; run the checks the rebase calls for — after a rebase that left no conflicts and the arc's own patch unchanged, only the tests of the code the arc touches that the new main commits can affect, none when there are none, every check and review the arc had passed still standing; after a resolved conflict or a changed patch, the project's checks for the parts that changed; and any check the arc had not passed, as it was owed before — record the rebase with the verb; and, when it cannot finish, abandon the rebase with the verb and, unless it asks the person as below, record the failure with the verb, giving its reason, before ending — a failure that leaves the design intact, such as a broken main whose checks fail, is recorded and not retried onto the same commit. It asks the person through the core instead only when it can name, by id, the intent's done-when condition or the design claim that the conflicts or the new main break, naming it in the ask."
  {:evidence "round" :owner buffer/brief :reads [buffer/brief] :kind "guarantee" :source "judged"})

(Claim rebase-is-undoable
  "holds?, rebase-onto! and abandon-rebase! each name a failure in what they answer, never throwing it. A rebase's own commits are the commits of the session's arc — those its working copy sits on and its own layers above it — save any commit another workspace's working copy stands on, which is that workspace's. holds? answers whether a session's working copy already contains a commit, fetching it first when the repository does not know it, or that the fetch or the read failed. rebase-onto! brings the session's unlanded arc onto a named commit — in a jj workspace or a plain git worktree — and answers the paths left conflicted in its own commits, or that it could not; while an earlier rebase-onto! of the session is not abandoned and its own commits still hold conflicts it left, a rebase onto a commit the working copy does not hold answers that it could not, changing nothing and keeping the record of that earlier rebase, so the undo always reaches the commits the arc had before the rebase still unresolved. abandon-rebase! returns the arc to the commits it had before that rebase and puts each other workspace whose working copy that rebase carried along, and that still stands where the rebase put it, back on the commit it had; it changes no other workspace or worktree of the repository, and answers that the arc is restored only once it holds those commits again, and that restoration failed otherwise."
  {:evidence "round" :owner chat/session-change :reads [chat/session-change chat/holds? chat/rebase-onto! chat/abandon-rebase!] :kind "guarantee" :source "judged"})

(Claim rebase-recorded-by-the-unit
  "Run in a unit's working copy, rebase* rebases onto the commit its workstream owes it, prints the conflicted paths, abandons the rebase on request, and on request records :record-rebase, the rebase's ledger record [rebase-owed-is-state], for the workstream and unit of the turn it runs in, onto the commit the working copy now holds; it records nothing for a working copy that does not hold the owed commit or whose own commits, as rebase-is-undoable counts them, still hold conflicts — conflicts left only in commits another workspace's working copy stands on are that workspace's to resolve, and do not stop the record; and, on request with a reason, once the rebase is abandoned, records :record-rebase-failed for that workstream and unit, onto the commit owed, with that reason. Each call answers and prints its outcome, naming a failure in it rather than throwing: a fetch, rebase or restoration that failed, as session-change answered it, a record the core refused, and a record it did not issue, with why."
  {:evidence "round" :owner nw/rebase* :reads [nw/rebase*] :kind "guarantee" :source "judged"})

(Claim rebase-recorded-by-the-unit-one-seat-verb
  "rebase* is the unit's one seat verb for the rebase."
  {:evidence "round" :owner nw/nido-workstream :reads [nw/rebase* nw/nido-workstream] :kind "guarantee" :source "judged"})

(Claim code-held-admits-the-rebase
  "A workstream under code-held still owes and is directed its rebase: decide's :start-job starts a held unit's Job without :read-only? only when the command marks it as the rebase and its unit is one rebases-owed names, every other held unit Job starts read-only, and a Job started outside code-held keeps the :read-only? its command gave; it asks the person only as [rebase-turn-contract] says."
  {:evidence "round" :owner domain/core-domain :reads [domain/decide domain/code-held domain/rebases-owed] :kind "guarantee" :source "judged"})

(Claim code-held-admits-the-rebase-in-brief
  "The read-only preamble a held unit turn carries names nido's rebase verb as allowed and lets the rebase turn resolve the conflicts the rebase leaves, in whichever paths the arc touches, and where the brief, at a refused landing under code-held, tells the conductor to direct no unit to rebase until the design clears, it excepts the owed main rebase."
  {:evidence "round" :owner buffer/core-buffer :reads [buffer/brief buffer/core-buffer] :kind "guarantee" :source "judged"})

(Claim first-turn-waits-for-the-rebase
  "first-jobs-owed names no unit that rebases-owed names, so a unit's automatic first Job — the instructions a trigger opened it with — is not started while the unit owes a rebase. A Job started as that rebase is not the unit's first Job: once the unit owes no rebase, first-jobs-owed names it again, and its first Job starts on the main it was brought onto — or, where its rebase onto that main was recorded failed, which ends what it owes, on the base it had."
  {:evidence "round" :owner domain/core-domain :reads [domain/first-jobs-owed domain/core-domain] :kind "guarantee" :source "judged"})
