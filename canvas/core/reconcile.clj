(ns canvas.core.reconcile
  "Self-spec: `nido.core.reconcile`, a module of the target coordination core (the
   nido-archetecture-review design). Its claims are in canvas.claims.core-target."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.vocab.claim :refer [Claim]]
            [canvas.platform.launch :as launch]
            [canvas.platform.enclosure :as enclosure]
            [canvas.platform.process :as process]
            [canvas.core.domain :as domain]
            [canvas.core.landing :as core-landing]
            [canvas.core.turn :as turn]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.typing.malli]))

(Module core-reconcile
  "Reconcilers for what nido does not own — runtimes (one per workstream and project),
   databases, each UnitOfWork's worktree, executor processes: desired state against observed
   state, converged. The external effects other than Attempts that a commit records — a push, a
   PR, a message — are desired state too: it attempts each from the committed change, under its
   command key, and records what it learns as a command.

   And the reaper: each pass terminates every Job whose live Attempt is bound to a Launcher that
   no longer runs on its host, ends each session service Job as service-launch-unawaited states —
   reading its process from the members of its own Enclosure and how it ended from the exit its
   wrapper kept — ends Enclosures whose Owner is terminal or gone and the chat Enclosure of a
   Session whose down is committed, and, through a removal port the composition root supplies,
   removes the sessions an ended workstream or UnitOfWork held — their worktrees, session homes
   and database clones — once every Job of it has ended and every Enclosure its Attempts ran in
   is confirmed not live, recording each removal as a provisioning attempt and its outcome so one
   done is owed nothing again. A pass completes only as reap-converges states: a live or members reading
   the Enclosure port answers Unavailable, or an end! it does not confirm, is made again within the
   pass, never read as an empty or an ended Enclosure, and the next pass starts only once it
   completes. It reaches processes only through the Enclosure port and platform-launch:
   every command it makes, the drivers' included, is platform-launch's bounded call.

   HIDES the reconciler threads, how each kind of thing is observed, the owner-existence
   reaper, and how a pass makes again a reading or an end its Enclosure port did not answer or
   confirm until it completes. An observation is acted on only within the pass that
   made it, and one that failed is unavailable, never read as absent or empty."
  (Operation launcher-alive?
    "Whether the Launcher an Attempt's record binds it to still runs: on this host, its pid alive
     and started when the record says; nil where it cannot tell — another host's, but in nido's
     runtime false where the runtime says that host's container is gone, stopped or started again
     since the Launcher started, and where that container runs on, false where its own /proc holds no
     such process started then."
    {:signature [:=> [:catn [:launcher :map]] [:maybe :boolean]]})
  (Operation proc-start-ms
    "When a process started, epoch ms, from the btime, starttime and clock ticks a container
     printed of it; nil where it printed none. Pure."
    {:signature [:=> [:catn [:out :string]] [:maybe :int]]})
  (Operation gone-when-retired
    "A port call over one Enclosure id answering a given gone value for an id a retired driver made,
     so a store kept from before the runtime never stops a pass."
    {:signature [:=> [:catn [:f ifn?] [:gone :any]] ifn?]})
  (Operation reap!
    "One reaper pass over committed state: cancel the client Jobs whose opener is gone before any
     Attempt of theirs is recorded, terminate the Jobs whose Launcher is gone — classified as
     resource-exhausted on the refusal evidence their run directory kept, as a watched end is, and
     metered from the usage kept there where no pass sampled them — end the session service Jobs a down of whose Session is committed since they were opened (:succeeded,
     once end! confirms their Enclosure ended) or, while none is, whose Enclosure a members reading
     answers empty (:failed), cancel one whose Attempt was never recorded once such a down is
     committed, end the Enclosures whose Owner is terminal or gone and a downed
     Session's chat Enclosure, and, through the removal port it is handed, remove the sessions of
     an ended workstream or UnitOfWork once every Job of it has ended and its Enclosures are
     confirmed not live; each end and each removal submitted as a command. A Job whose Launcher is
     gone but whose Attempt the adopt port it is handed takes back is not failed; a Job's container
     the runtime still keeps past its end is removed once its Job's outcome is recorded, through the
     ports it is handed. It returns only once the pass has completed as reap-converges states."
    {:signature [:=> [:catn [:opts :map]] :nil]
     :delegates [enclosure/live enclosure/members enclosure/end! enclosure/sample launch/exit-of
                 launch/kept-record launch/call! turn/classify-exhaustion turn/launcher-gone-outcome
                 process/release-ports!]})
  (Operation pay-upgrade!
    "Start the upgrade the landings owe, when core-landing says one is due and none runs: the
     upgrade verb, through the kept-run port the composition root supplies, so it outlives the
     core it restarts. What its release goes on from it has made first, by the same verb."
    {:signature [:=> [:catn [:opts :map]] :nil]
     :delegates [core-landing/upgrade-due core-landing/preparation-due]}
    (Claim an-upgrade-s-data-is-made-while-the-core-runs
      "Within a minute of a full upgrade being owed whose release has nothing to go on from yet, whatever the landing queue holds, the reconciler starts a run that makes it, unless an upgrade is due or under way, whoever began it, such a run is under way, the release that serves holds what is owed by then, or the upgrade owed waits for its next try. A run under way is let finish whatever lands meanwhile, and it takes no merge lane, so changes are prepared and landed beside it."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation lapse-claims!
    "Post the lapse of every review claim whose lease has passed, from control's leases."
    {:signature [:=> [:catn [:opts :map]] :nil]})
  (Operation presence-look
    "A look at the heartbeats of every session a Session carries, to be made again and again: it
     submits what takes the committed state to what was heard, and answers how much that was."
    {:signature [:=> [:catn [:opts :map]] fn?]
     :delegates [domain/presence-owed]}
    (Claim unread-is-not-silent
      "A look that could not read the heartbeats at all — the reading threw, did not answer within its time limit, or an earlier one has still not answered — submits nothing, and no session goes down for silence before a whole span has passed since the last such look. The same span is waited after the process starts, and after a time longer than its bounds allow passed between two looks or within one, as where the host slept. A session whose own file is missing while the reading answers is silent."
      {:evidence "test" :kind "guarantee" :source "judged"})
    (Claim one-unread-is-undecided-alone
      "Of a session whose own heartbeat the reading leaves out, a look submits nothing, and it goes down for silence no earlier than a whole span after the last look that found it so; every other session is decided as if it were read."
      {:evidence "test" :kind "guarantee" :source "judged"})
    (Claim a-look-that-finds-no-change-commits-nothing
      "A look submits a command only for a session held up that has been silent for longer than the span, or one not held up that is heard within it and that nothing keeps down [canvas.core.domain/one-taken-down-stays-down] — one that runs no service counts as heard at every look — and none for a heartbeat that goes on or is merely late, nor one the writer has not answered yet a second time."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation start
    "Start a reconciler converging on events, resyncing at most once a minute."
    {:signature [:=> [:catn [:opts :map]] :map]})
  (Operation event!
    "Deliver an event to a reconciler."
    {:signature [:=> [:catn [:reconciler :map] [:event :any]] :nil]})
  (Operation stop!
    "Stop a reconciler once it has converged on what it holds."
    {:signature [:=> [:catn [:reconciler :map]] :nil]}))
