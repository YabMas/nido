(ns canvas.coordinator.record.activity
  "Self-spec: `nido.coordinator.record.activity` — what is running against a workstream now."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.state :refer [WorkstreamId]]
            [canvas.platform.project :refer [ProjectName]]
            [fukan.common.typing.malli]))

(Kind Claim
  "What a live activity says about itself: which activity, which run, and what it is judging.
   What it deliberately does NOT say is whether it is alive — that is the lease's answer, held in
   the core, and a field claiming it would be the one thing a crash makes wrong.

   SHAPELESS. The closed malli schema in the code is validated on every take, and a second copy
   here would be the copy nothing checks.")

(Module record-activity
  "The one thing nido could not previously say: that a named process is working on this
   workstream right now.

   What it hides is that a workstream's review claim is a leased fact of its core state: how it
   is taken, joined or refused, renewed on a heartbeat while the work runs, the work stopped once
   the core refuses a renewal or the holder's own reckoning of its lease ends unrenewed with the
   core answering, and released when the work returns or throws. A core that does not answer is
   waited out, never read as a lost claim. A holder that dies stops renewing, and its claim lapses
   with its lease — so a dead holder needs no cleanup, and the claim survives the core's own
   restarts.

   It is also the first exclusion in nido whose LOSER IS GIVEN SOMETHING. `platform-lock` and
   `platform-io/with-file-lock` both block their loser and tell it nothing; a loser here is
   handed the holder's own claim, because the useful thing to do with a review already running
   is to watch it."
  {:child [Claim]}
  (Operation validate
    "The claim, or a throw naming why it is not one. Runs before the claim is taken, so a claim
     nothing could render never excludes anybody."
    {:signature [:=> [:catn [:c :map]] :map]})
  (Operation read-live
    "The claim the core holds unexpired on this workstream right now — its holder's run-id, kind
     and target — or nothing."
    {:signature [:=> [:catn [:project ProjectName] [:ws-id WorkstreamId]] [:maybe :map]]})
  (Operation held?
    "Whether an unexpired claim holds this workstream in the core."
    {:signature [:=> [:catn [:project ProjectName] [:ws-id WorkstreamId]] :boolean]})
  (Operation with-claim
    "Run a body holding the claim, or refuse and hand back the holder's. Refusing rather than
     waiting is the whole point; the claim is renewed while the body runs and released on every
     exit path, and a core that cannot answer runs nothing."
    {:signature [:=> [:catn [:project ProjectName] [:ws-id WorkstreamId] [:base :map]
                            [:f [:=> [:catn] :any]]] :any]
     :delegates [validate read-live]})
  (Operation live-run-ids
    "The run id of every review claim the core holds unexpired now, on any workstream of any
     project — which loops are alive, read off their leases."
    {:signature [:=> [:catn] [:set :string]]})
  (Operation lapsed?
    "Whether the claim the calling work runs under has lapsed: the core refused its renewal, or its
     holder's own deadline passed with no renewal granted while the core answered. Work that asks before each round runs no round after."
    {:signature [:=> [:catn] :boolean]})
  (Operation lapse-cause
    "Why the claim the calling work runs under lapsed — the core refused its renewal, or its lease
     ran out with the core answering — or nothing when it has not."
    {:signature [:=> [:catn] [:maybe :string]]})
  (Operation on-lapse!
    "Have a stop called once if the claim the calling work runs under lapses — how what the work
     launched is ended with it — and answer a fn that withdraws it."
    {:signature [:=> [:catn [:stop [:=> [:catn] :any]]] [:=> [:catn] :any]]})
  (Operation same-work?
    "Whether a refusal was by a holder doing the same work — the same kind and target — which the
     caller joins rather than refuses."
    {:signature [:=> [:catn [:result :any]] :boolean]})
  (Operation refused?
    "Whether a take refused, whatever it learnt about the holder. The two come apart — a take can
     be refused and still read no claim, when the holder releases in between — and a caller that
     asked `refused` instead would read that as the body having run."
    {:signature [:=> [:catn [:result :any]] :boolean]})
  (Operation refused
    "The live claim a take refused to compete with, or nothing when it ran. Keeps the sentinel
     this module's business rather than its callers'."
    {:signature [:=> [:catn [:result :any]] [:maybe :map]]}))
