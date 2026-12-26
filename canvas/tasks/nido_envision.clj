(ns canvas.tasks.nido-envision
  "Self-spec: `tasks.nido-envision` — the bb task entry points of the fabric's design and
   implementation stages.

   A COMPOSITION ROOT for its CLI verbs: resolve the project and workstream from the cwd, call the
   review and design machinery, print, exit."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.review.implementation :as implementation]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.typing.malli]))

(Module nido-envision
  "The verbs a session runs to take its change through the fabric: affirm what the design says
   about an area, converge the design and clear it, accept an assumption, and review the change's
   implementation — each answering in its exit code what the pipeline reads."
  (Operation as-review-job
    "Run review verb `task` with `args` (`run`, which runs it here) as a person runs it by hand: from
     a workstream's worktree in no Job, the verb opens a :review Job owned by that workstream and
     runs itself again as that Job's Attempt, so every judge, lens and fixer it opens is a Job owned
     by the review. Outside nido's runtime its Jobs run under the harness's Enclosure driver, as
     `bb nido:land:check`'s do, so the review a host landing owes runs from a host checkout."
    {:signature [:=> [:catn [:task :string] [:args [:sequential :any]] [:run fn?]] :any]})
  (Operation affirm-cmd
    "Print what the design already says about `:scope`: for each namespace, the elements its code
     realizes, and the claims whose footprint reaches its code."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation converge-cmd
    "Converge the workstream's governing design, and clear it when it converges."
    {:signature [:=> [:catn [:args [:* :any]]] :any]}
    (Claim a-rely-waits-for-the-build-only-through-its-discharge
      "converge-cmd lets a design clear while a rely it rests on is due only where every reason the reading gives for that is an unmet premise of an argument for the rely that itself holds, and each such premise is live or is due only for want of the build: a guarantee the change states whose form stands and of which nothing but its truth is in question, or a claim waiting in this same way."
      {:evidence "test" :kind "guarantee" :source "judged"})
    (Claim an-uncleared-design-names-what-holds-it
      "Where converge-cmd reads a design that does not clear and asks the judge nothing more, it prints at least one reason: an item the workstream's agent owes, an assumption the person is to answer, a claim or argument that holds the design back with the state it is in, or that the reading holds no part of the goal as an obligation."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation accept-cmd
    "Record the person's acceptance of the assumption `:claim`, and of every finding open against
     it, as residual risk, at the digest the design reads now."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation review-cmd
    "Review the change at the cwd on the fabric, record its :review on the workstream when there is
     one, print what is owed, and exit 0 clear, 2 the agent owes, 3 the person does, 1 otherwise."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation review-first!
    "See to it that a review has searched the change the worktree at a directory holds, as it is,
     running the review when none has: nil when one has, else why the change may not go on to land
     and the way out."
    {:signature [:=> [:catn [:cwd :string]] [:maybe :map]]
     :delegates [implementation/change implementation/outcome-of implementation/unsearched]}))
