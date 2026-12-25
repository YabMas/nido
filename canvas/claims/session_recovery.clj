(ns canvas.claims.session-recovery
  "The claims the session-recovery design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the modules
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.lane.restore :refer [lane-restore]]
            [canvas.coordinator.reading.recovery :refer [reading-recovery]]
            [canvas.coordinator.source.start-failures :refer [source-start-failures]]
            [canvas.session.failure :refer [session-failure]]
            [canvas.session.lifecycle :refer [session-lifecycle]]))

(Claim failed-start-kept
  "Every session-lifecycle verb that starts a session keeps exactly one failure record through session-failure when the start throws — the error chain, the tails of the instance's service logs, the verb and options attempted, and the origin its caller passed — and rethrows with the original message and ex-data plus the record's id. A stop whose departure restarts the runtime for the sessions still on it starts one too, so a down or a destroy keeps that failure the same way; a destroy, whose session is going whatever happens, reports it and carries on instead of rethrowing. A record that cannot be kept never replaces the start's exception."
  {:evidence "round" :owner session-lifecycle :reads [session-lifecycle canvas.session.lifecycle/up!] :kind "guarantee" :source "judged"})

(Claim a-departures-restart-failure-is-the-remaining-members
  "A down whose departure restarts the runtime for the sessions still on it keeps a failed restart under the member it restarted for, with none of the departing session's own options — its worktree, branch or profile — so a restore brings that member up as itself."
  {:evidence "test" :owner session-lifecycle :reads [session-lifecycle] :kind "guarantee" :source "judged"})

(Claim failure-outlives-its-session
  "A kept failure lives apart from the session it describes: destroying, tearing down or reclaiming that session removes no failure record."
  {:evidence "round" :owner session-failure :reads [session-failure] :kind "guarantee" :source "judged"})

(Claim owed-is-derived
  "Whether a kept failure is owed a recovery is derived on every read and stored on nothing: it is owed until a recovery run settles it — a :session-restored record on the run naming it restored or withdrawn, or the run ending closed or dismissed by a person in the recovery journal having named it — and a failure kept for a start the recovery source itself fired is never owed."
  {:evidence "round" :owner reading-recovery :reads [reading-recovery] :kind "guarantee" :source "judged"})

(Claim diagnosis-before-action
  "Restoring does not proceed for a recovery run that has recorded no :session-diagnosis."
  {:evidence "round" :owner lane-restore :reads [lane-restore] :kind "guarantee" :source "judged"})

(Claim restore-starts-the-session-itself
  "A restore brings a failed start back up in the process running the restore, never the daemon, and only a person's start in a session someone typed into shortly before it failed; a start kept for a run or a reply's turn it withdraws, since the core already ended that turn. A person's start is brought up again under the options it was kept with, so nothing is left for the daemon to continue."
  {:evidence "round" :owner lane-restore :reads [lane-restore] :kind "guarantee" :source "judged"})

(Claim restore-says-what-happened
  "A restore covers every failure of its run's cause still owed when it runs, save those held as a nido defect until another release runs, which it gives no outcome and leaves owed. It records on that run one :session-restored giving each it covers exactly one outcome — restored once its start returned, withdrawn, or not-restored saying why. It records nothing when nothing was owed, and refuses when all that is owed is held."
  {:evidence "round" :owner lane-restore :reads [lane-restore] :kind "guarantee" :source "judged"})

(Claim recovery-waits-on-what-it-cannot-tell
  "The recovery source emits no recovery while a clutch split's hand-off of settled and held failures waits to be recorded in the core, or while the core has recorded no running release: a failure the hand-off settles or holds, or one held under the release, is never read as owed because what would settle or hold it is not yet known."
  {:evidence "test" :owner source-start-failures :reads [source-start-failures] :kind "guarantee" :source "judged"})
