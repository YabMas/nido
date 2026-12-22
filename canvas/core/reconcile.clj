(ns canvas.core.reconcile
  "Self-spec: `nido.core.reconcile`, a module of the target coordination core (the
   nido-archetecture-review design). Its claims are in canvas.claims.core-target."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.platform.launch :as launch]
            [canvas.platform.enclosure :as enclosure]
            [canvas.core.turn :as turn]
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
  (Operation observed
    "An observation of a value, made at a time and holding for a while."
    {:signature [:=> [:catn [:value :any] [:at :int] [:holds-ms :int]] :map]})
  (Operation failed
    "An observation whose observing failed; it reads as unknown."
    {:signature [:=> [:catn [:at :int] [:why :any]] :map]})
  (Operation fact
    "What an observation says now: its value while it holds, else unknown."
    {:signature [:=> [:catn [:observation [:maybe :map]] [:now :int]] :any]})
  (Operation unknown?
    "Whether a fact is unknown."
    {:signature [:=> [:catn [:fact :any]] :boolean]})
  (Operation launcher-alive?
    "Whether the Launcher an Attempt's record binds it to still runs: on this host, its pid alive
     and started when the record says; nil where it cannot tell — another host's."
    {:signature [:=> [:catn [:launcher :map]] [:maybe :boolean]]})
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
     confirmed not live; each end and each removal submitted as a command. It returns only once the pass has completed as
     reap-converges states."
    {:signature [:=> [:catn [:opts :map]] :nil]
     :delegates [enclosure/live enclosure/members enclosure/end! enclosure/sample launch/exit-of
                 launch/kept-record launch/call! turn/classify-exhaustion]})
  (Operation lapse-claims!
    "Post the lapse of every review claim whose lease has passed, from control's leases."
    {:signature [:=> [:catn [:opts :map]] :nil]})
  (Operation start
    "Start a reconciler converging on events, resyncing at most once a minute."
    {:signature [:=> [:catn [:opts :map]] :map]})
  (Operation event!
    "Deliver an event to a reconciler."
    {:signature [:=> [:catn [:reconciler :map] [:event :any]] :nil]})
  (Operation stop!
    "Stop a reconciler once it has converged on what it holds."
    {:signature [:=> [:catn [:reconciler :map]] :nil]}))
