(ns canvas.coordinator.lane.github
  "Self-spec: the Lane's consumer of a merged pull request and of a landing PR's merge-queue
   steps — the :github source adapter's pr-merged and merge-queue-step events, every one of its
   project."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.workstream :as workstream]
            [canvas.platform.project :refer [ProjectName]]
            [fukan.common.typing.malli]))

(Module lane-github-merge
  "React to a merged pull request nido raised: close its workstream, record the :merged, nudge
   its ticket.

   It keeps no rule of its own against a repeat of a merge: the same event dispatched again is
   answered by dispatch's guard and its keyed writes ([applied-once-per-identity]), and a pull
   request merges once, so there is nothing older to order against. A merge-queue step is matched
   by GitHub's id for it against the ledger as well, since main's merge poller recorded steps
   before any envelope carried them ([landing-steps-observed])."
  (Operation on-merged! "Consume one pr-merged event of a project."
    {:signature [:=> [:catn [:project ProjectName] [:cfg :map] [:pr :map] [:core [:? [:maybe :map]]]] :any]
     :delegates [workstream/append-entry!]})
  (Operation landing-prs
    "The pull requests on a repository whose merge queue the :github source reads for a project:
     for every open workstream the landing reading reports as holding the person's :merge grant,
     the PR its current landing submitted — the one its newest :submitted names, written after its
     newest :phase-gate and :reopened. None without the reading. Boot composes it with the core's
     grant reading and hands it to the adapter."
    {:signature [:=> [:catn [:project ProjectName] [:repo :string] [:landing? :any]] [:sequential :int]]})
  (Operation on-queue-step!
    "Consume one merge-queue-step event of a project: on the workstream one of whose
     landings submitted that PR — whether or not a later phase opened or it was reopened since — append :landing :queued for an add and :ejected for a removal whose reason
     is not the PR's merge, at most once per GitHub event id; an :ejected recorded on a workstream
     whose core holds the :merge grant also posts a notice keyed by that event id to the
     workstream's core ([refusal-heard-by-the-conductor])."
    {:signature [:=> [:catn [:project ProjectName] [:step :map] [:core [:? [:maybe :map]]]] :any]
     :delegates [workstream/append-entry-once!]}))
