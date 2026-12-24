(ns canvas.claims.auto-rebase
  "The claims the auto-rebase design commits nido to: when a project's main moves, by any landing
   procedure, every open workstream with a unit in that project is told and owes that unit a rebase
   in core state. The core makes the rebase itself (canvas.claims.mechanical-rebase); one it handed
   over, because it conflicts or kept failing, the conductor directs as the unit's next turn, whose
   agent resolves the conflicts and asks the person only when it can name the design claim or
   done-when condition the move breaks.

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
  "source-main runs one instance for every project the clutch holds with a checkout directory, whatever its landing declaration and with or without a github.edn."
  {:evidence "round" :owner smain/source-main :reads [smain/source-main] :kind "guarantee" :source "judged"})

(Claim main-move-delivered
  "Each pass of source-main that reads a commit of origin's main differing from its persisted cursor delivers one event naming that commit."
  {:evidence "round" :owner smain/source-main :reads [smain/source-main] :kind "guarantee" :source "judged"})

(Claim main-move-event-identity
  "source-main identifies a main-moved event by its project, its commit and the time of the pass that read it."
  {:evidence "round" :owner smain/source-main :reads [smain/source-main] :kind "guarantee" :source "judged"})

(Claim main-observed-without-touching-the-checkout
  "source-main reads origin's main without changing the project's checkout."
  {:evidence "round" :owner smain/source-main :reads [smain/source-main] :kind "guarantee" :source "judged"})

(Claim main-cursor-advances-once-delivered
  "source-main advances its cursor to a commit that differs from it only once the event naming that commit is delivered."
  {:evidence "round" :owner smain/source-main :reads [smain/source-main] :kind "guarantee" :source "judged"})

(Claim first-look-at-main-delivers-nothing
  "With no cursor, source-main records the tip it reads and delivers nothing."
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
  "rebases-owed answers exactly the open units whose project has a noted main their base differs from, whose last failed rebase was not tried against that main, and whose change is not in the landing queue at a step before :needs-work."
  {:evidence "round" :owner domain/rebases-owed :reads [domain/rebases-owed] :kind "guarantee" :source "judged"})

(Claim noted-main-is-the-newest-observed
  "A workstream's state holds, per project, the noted main observed latest."
  {:evidence "round" :owner domain/evolve :reads [domain/evolve] :kind "guarantee" :source "judged"})

(Claim unit-base-is-state
  "A unit's base is the commit it was last brought onto, or, until it is brought onto one, the main its project had noted when it was opened."
  {:evidence "round" :owner domain/evolve :reads [domain/evolve] :kind "guarantee" :source "judged"})

(Claim main-move-note-refused-only-when
  "decide refuses :note-main-moved only on a closed workstream, on any stream that is not a workstream's, when its project is no string or its commit no non-blank string, when its :observed-at is missing or no integer, and when its :observed-at is not later than that of the project's noted main."
  {:evidence "round" :owner domain/decide :reads [domain/decide] :kind "guarantee" :source "judged"})

(Claim main-move-note-takes-named-bases
  "An accepted :note-main-moved makes its commit the base of every unit it names as already holding it."
  {:evidence "round" :owner domain/evolve :reads [domain/evolve] :kind "guarantee" :source "judged"})

(Claim main-move-wakes-no-conductor
  "Noting a project's main move puts no item in the conductor's inbox."
  {:evidence "round" :owner domain/evolve :reads [domain/evolve] :kind "guarantee" :source "judged"})

(Claim rebase-recorded-against-the-newest-main
  "decide refuses :record-rebase and :record-rebase-failed unless :onto is the newest commit noted for the unit's project."
  {:evidence "round" :owner domain/decide :reads [domain/decide] :kind "guarantee" :source "judged"})

(Claim rebase-recorded-with-its-entry
  "An accepted :record-rebase sets the unit's base in the same commit that appends its one :rebased entry."
  {:evidence "round" :owner domain/core-domain :reads [domain/decide domain/evolve] :kind "guarantee" :source "judged"})

(Claim failed-rebase-keeps-the-base
  "An accepted :record-rebase-failed leaves the unit's base as it was."
  {:evidence "round" :owner domain/evolve :reads [domain/evolve] :kind "guarantee" :source "judged"})

(Claim failed-rebase-recorded-with-its-entry
  "An accepted :record-rebase-failed appends one :rebase-failed entry naming the unit, :onto and :reason in the same commit."
  {:evidence "round" :owner domain/decide :reads [domain/decide] :kind "guarantee" :source "judged"})

(Claim rebase-commands-touch-no-turn
  "None of :note-main-moved, :record-rebase and :record-rebase-failed cancels, holds or resumes a turn."
  {:evidence "round" :owner domain/decide :reads [domain/decide] :kind "guarantee" :source "judged"})

(Claim conductor-directs-the-rebase
  "For every unit whose rebase rebases-owed says an agent owes, brief directs its next turn to be that rebase, before any other direction to the unit."
  {:evidence "round" :owner buffer/brief :reads [buffer/brief] :kind "guarantee" :source "judged"})

(Claim rebase-waits-for-the-units-turn
  "While a turn of a unit owing an agent's rebase is active, brief directs nothing to that unit."
  {:evidence "round" :owner buffer/brief :reads [buffer/brief] :kind "guarantee" :source "judged"})

(Claim core-owed-rebase-directs-nobody
  "brief directs no turn to rebase a unit whose rebase the core owes."
  {:evidence "round" :owner buffer/brief :reads [buffer/brief] :kind "guarantee" :source "judged"})

(Claim rebase-is-never-the-persons-to-approve
  "brief never tells the conductor to ask the person whether to rebase."
  {:evidence "round" :owner buffer/brief :reads [buffer/brief] :kind "guarantee" :source "judged"})

(Claim no-unit-lines-except-the-owed-rebase
  "Every line of brief that tells the conductor to direct no unit, because a landing stands refused or the move is the person's, excepts in its own text an agent's owed rebase."
  {:evidence "round" :owner buffer/brief :reads [buffer/brief] :kind "guarantee" :source "judged"})

(Claim rebase-turn-contract
  "The rebase direction brief gives has the unit's agent make the rebase with nido's rebase verb."
  {:evidence "round" :owner buffer/brief :reads [buffer/brief] :kind "guarantee" :source "judged"})

(Claim rebase-turn-resolves-every-conflict
  "The rebase direction brief gives has the unit's agent resolve every conflict itself."
  {:evidence "round" :owner buffer/brief :reads [buffer/brief] :kind "guarantee" :source "judged"})

(Claim rebase-turn-records-the-rebase
  "The rebase direction brief gives has the unit's agent record the finished rebase with nido's rebase verb."
  {:evidence "round" :owner buffer/brief :reads [buffer/brief] :kind "guarantee" :source "judged"})

(Claim rebase-turn-records-what-it-cannot-finish
  "The rebase direction brief gives has an agent that cannot finish, and does not ask the person, abandon the rebase with the verb and record the failure with its reason."
  {:evidence "round" :owner buffer/brief :reads [buffer/brief] :kind "guarantee" :source "judged"})

(Claim rebase-turn-asks-only-when-the-design-breaks
  "The rebase direction brief gives lets the agent ask the person only when it can name, by id, the done-when condition or design claim that the conflicts or the new main break."
  {:evidence "round" :owner buffer/brief :reads [buffer/brief] :kind "guarantee" :source "judged"})

(Claim rebase-turn-checks-only-that-the-resolved-files-load
  "The only check the rebase direction brief gives asks for is that each file whose conflict the agent resolved still loads or compiles."
  {:evidence "round" :owner buffer/brief :reads [buffer/brief] :kind "guarantee" :source "judged"})

(Claim rebase-verb-asks-for-no-checks
  "Nothing rebase* prints tells its reader to run the project's checks or tests."
  {:evidence "round" :owner nw/rebase* :reads [nw/rebase*] :kind "guarantee" :source "judged"})

(Claim rebase-is-undoable
  "abandon-rebase! answers :restored only once the session's arc holds the commits it had before its last rebase-onto!."
  {:evidence "round" :owner chat/abandon-rebase! :reads [chat/abandon-rebase!] :kind "guarantee" :source "judged"})

(Claim rebase-verbs-answer-their-failures
  "holds?, rebase-onto! and abandon-rebase! answer a failure by naming it and never throw it."
  {:evidence "round" :owner chat/session-change :reads [chat/holds? chat/rebase-onto! chat/abandon-rebase!] :kind "guarantee" :source "judged"})

(Claim holds-fetches-what-it-does-not-know
  "holds? fetches a commit the repository does not know before it answers whether the working copy contains it, unless told to fetch nothing."
  {:evidence "round" :owner chat/holds? :reads [chat/holds?] :kind "guarantee" :source "judged"})

(Claim rebase-works-in-jj-and-git-alike
  "rebase-onto! brings a session's unlanded arc onto the commit it names whether the session is a jj workspace or a plain git worktree."
  {:evidence "round" :owner chat/rebase-onto! :reads [chat/rebase-onto!] :kind "guarantee" :source "judged"})

(Claim rebase-answers-its-own-conflicts
  "The conflicted paths rebase-onto! answers are those of the arc's commits on which no other workspace's working copy stands."
  {:evidence "round" :owner chat/rebase-onto! :reads [chat/rebase-onto!] :kind "guarantee" :source "judged"})

(Claim unresolved-rebase-keeps-its-way-back
  "rebase-onto! changes nothing, and answers that it could not, when the working copy lacks the commit and an earlier rebase not abandoned still holds conflicts in the arc's own commits; conflicts left only in commits another workspace's working copy stands on are that workspace's, and do not stop it."
  {:evidence "round" :owner chat/rebase-onto! :reads [chat/rebase-onto!] :kind "guarantee" :source "judged"})

(Claim undo-returns-carried-workspaces
  "abandon-rebase! puts each other workspace the rebase carried along, and that still stands where the rebase put it, back on the commit it had."
  {:evidence "round" :owner chat/abandon-rebase! :reads [chat/abandon-rebase!] :kind "guarantee" :source "judged"})

(Claim undo-touches-no-other-workspace
  "abandon-rebase! changes no workspace or worktree that the rebase did not carry along."
  {:evidence "round" :owner chat/abandon-rebase! :reads [chat/abandon-rebase!] :kind "guarantee" :source "judged"})

(Claim rebase-recorded-by-the-unit
  "Run in a unit's working copy, rebase* rebases onto the commit its workstream owes it, prints the conflicted paths, abandons the rebase on request, and on request records :record-rebase, the rebase's ledger record [rebase-owed-is-state], for the workstream and unit of the turn it runs in, onto the commit the working copy now holds; it records nothing for a working copy that does not hold the owed commit or whose own commits, as rebase-is-undoable counts them, still hold conflicts — conflicts left only in commits another workspace's working copy stands on are that workspace's to resolve, and do not stop the record; and, on request with a reason, once the rebase is abandoned, records :record-rebase-failed for that workstream and unit, onto the commit owed, with that reason. Each call answers and prints its outcome, naming a failure in it rather than throwing: a fetch, rebase or restoration that failed, as session-change answered it, a record the core refused, and a record it did not issue, with why."
  {:evidence "round" :owner nw/rebase* :reads [nw/rebase*] :kind "guarantee" :source "judged"})

(Claim rebase-recorded-by-the-unit-one-seat-verb
  "rebase* is the unit's one seat verb for the rebase."
  {:evidence "round" :owner nw/nido-workstream :reads [nw/rebase* nw/nido-workstream] :kind "guarantee" :source "judged"})

(Claim code-held-admits-the-rebase
  "A workstream under code-held still owes and is directed its rebase: decide's :start-job starts a held unit's Job without :read-only? only when the command marks it as the rebase and its unit is one rebases-owed names, every other held unit Job starts read-only but a step of the unit's queued landing, a command no agent authors code in, and a Job started outside code-held keeps the :read-only? its command gave; it asks the person only as [rebase-turn-contract] says."
  {:evidence "round" :owner domain/core-domain :reads [domain/decide domain/code-held domain/rebases-owed] :kind "guarantee" :source "judged"})

(Claim code-held-admits-the-rebase-in-brief
  "The read-only preamble a held unit turn carries names nido's rebase verb as allowed and lets the rebase turn resolve the conflicts the rebase leaves, in whichever paths the arc touches, and where the brief, at a refused landing under code-held, tells the conductor to direct no unit to rebase until the design clears, it excepts the owed main rebase."
  {:evidence "round" :owner buffer/core-buffer :reads [buffer/brief buffer/core-buffer] :kind "guarantee" :source "judged"})

(Claim first-turn-waits-for-the-rebase
  "first-jobs-owed names no unit that rebases-owed names."
  {:evidence "round" :owner domain/first-jobs-owed :reads [domain/first-jobs-owed] :kind "guarantee" :source "judged"})

(Claim first-turn-is-not-opened-while-a-rebase-is-owed
  "decide refuses to open a unit's automatic first Job while rebases-owed names the unit."
  {:evidence "round" :owner domain/core-domain :reads [domain/decide domain/rebases-owed] :kind "guarantee" :source "judged"})

(Claim first-turn-is-not-admitted-while-a-rebase-is-owed
  "decide refuses to admit an opened automatic first Job that was never admitted while rebases-owed names its unit."
  {:evidence "round" :owner domain/core-domain :reads [domain/decide domain/rebases-owed] :kind "guarantee" :source "judged"})

(Claim resumed-first-turn-waits-for-no-rebase
  "decide does not refuse to admit a unit's automatic first Job again, once its call is resolved, because the unit owes a rebase."
  {:evidence "round" :owner domain/decide :reads [domain/decide] :kind "guarantee" :source "judged"})

(Claim rebase-is-no-first-turn
  "A Job started as a unit's rebase does not keep first-jobs-owed from naming the unit."
  {:evidence "round" :owner domain/first-jobs-owed :reads [domain/first-jobs-owed] :kind "guarantee" :source "judged"})

