(ns canvas.review.passes
  "Self-spec: launching a reviewer — the judges the Design stage and the implementation review run
   through."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.agent :as agent]
            [canvas.coordinator.record.state :refer [Path]]
            [fukan.common.typing.malli]))

(Module review-launch
  "Launching a reviewer: which agent judges — the run's own choice, else its project's, else the
   registry's default, which with the stand-in and executes? it takes through coordinator-agent,
   the Review band's one route to the registry — running it read-only over a prompt and an answer schema through
   coordinator-agent's one-shot call, the registry's stand-in in its place when its refusal is one
   the registry names, and, when none could be run, why, in the vendor's words.

   Everything that judges is launched through `run-reviewer!`, and nothing past it knows which
   agent ran except by the `:judged-by` it answers with. It names no provider: an agent is an
   opaque keyword, and every reading of a reviewer's output comes from the call's report.

   Read-only is the call's tools profile, never asked for in the prompt: in nido's runtime the
   container of the call's Job holds every reviewer to it, whichever agent it is, and Claude's own
   CLI refuses beside it; outside the runtime the adapter's CLI alone does; what a reviewer may read beyond its cwd is nido's policy, and is passed as the call's
   readable dirs.

   It keeps no record of a launch itself: each launch it makes — a transient retry, a relaunch and
   a stand-in each their own — is handed to coordinator-agent's launch! with the loop launch its
   caller handed it together with which attempt that launch is, which it alone decides, and
   launch! keeps that launch's :agent-launch record. A caller with no loop, the review probe,
   hands none, and its launches keep none."
  (Operation home-dir
    "The home directory, which no cited repository may be at or above."
    {:signature [:=> [:catn] :string]})
  (Operation cited-repos
    "The repository of every path a prompt names that has one — how a record reaches a second repo
     however it was checked out, a worktree added by hand beside its checkout included."
    {:signature [:=> [:catn [:text [:maybe :string]]] [:vector :string]]
     :delegates [home-dir]})
  (Operation read-roots
    "The directories a reviewer may read beyond its cwd: every registered project's checkout,
     session worktrees directory and git worktrees; the repository of every path the prompt names;
     nido's ledgers and runs, the run's own directory among them — only those that exist."
    {:signature [:=> [:catn [:log-path [:maybe :string]] [:prompt [:? [:maybe :string]]]] [:vector :string]]
     :delegates [cited-repos]})
  (Operation last-line
    "The line of a reviewer's log most likely to say why it stopped, as the adapter of the agent
     that wrote it reads it — what a failure nothing classifies is reported by, since the
     reviewer's own last words are usually its error."
    {:signature [:=> [:catn [:log-path [:maybe :string]] [:reviewer [:? :any]]] [:maybe :string]]})
  (Operation other-reviewer
    "An installed agent that is not the one given — who reads a record the second time, so two
     agreeing readings are two judges agreeing."
    {:signature [:=> [:catn [:reviewer :keyword]] :keyword]})
  (Operation tool-failed?
    "Whether the log a reviewer streamed shows a call of its denied or errored — the only ground a
     judge's tool-failure cause stands on, since a refusal it predicted and never met is none."
    {:signature [:=> [:catn [:reviewer :any] [:log-path [:maybe :string]]] :boolean]})
  (Operation refused-paths
    "The paths the log a reviewer streamed shows it was refused reading."
    {:signature [:=> [:catn [:reviewer :any] [:log-path [:maybe :string]]] [:vector :string]]})
  (Operation log-of
    "Where the reading a judgement names streamed: the round's log, or a stand-in's beside it."
    {:signature [:=> [:catn [:log-path :string] [:judged-by :map]] :string]})
  (Operation executes?
    "Whether an agent runs commands of its own choosing — how a record round knows whether its
     next reader can observe what an earlier judge did. coordinator-agent's answer, passed on."
    {:signature [:=> [:catn [:agent :any]] :boolean]})
  (Operation reviewer-for
    "The agent a run is judged by: its own choice, else its project's, else the registry's
     default. A name that is no installed agent is refused, never read as the default."
    {:signature [:=> [:catn [:override :any] [:configured :any]] :keyword]})
  (Operation run-reviewer!
    "Run the chosen reviewer, again after a short wait while its vendor says it is at capacity,
     and its stand-in in its place on the same prompt when its refusal is one the stand-in covers —
     saying which one judged, and, when the last run could not be run at all, why."
    {:signature [:=> [:catn [:opts :map]] :map]
     :delegates [read-roots]})
  (Operation killed-line
    "How a reviewer run-reviewer! answered killed was killed: on its own launch budget, or on the
     run's wall clock — and whether the hosting core turn's deadline had cut that clock, where a
     longer wall clock buys nothing."
    {:signature [:=> [:catn [:who :string] [:killed-on [:maybe :keyword]]] :string]})
  (Operation budget-left-ms
    "A launch budget cut to what the review's own deadline leaves, zero once it has passed: the
     budget a review names for a Job it opens. Nothing cuts that Job's
     budget once it runs; the review only names it."
    {:signature [:=> [:catn [:budget-ms [:maybe :int]]] [:maybe :int]]})
  (Operation budget-ms!
    "A review's duration in milliseconds, or thrown, naming the refusal coordinator-agent's
     parse-budget-ms answers: a review that cannot say how long it may run launches nothing."
    {:signature [:=> [:catn [:s [:maybe :string]]] :int]
     :delegates [agent/parse-budget-ms]})
  (Operation answer-report
    "The report a review reads of one agent call, from the JobAnswer launch! gave: a succeeded
     Job's typed output; an ended Job's log read again by its agent's adapter, under the Outcome
     its Attempt ended with; and, for a call that ran nothing, why — so a review reads every
     launch's report in one shape whatever became of its Job."
    {:signature [:=> [:catn [:answer :map] [:call :map]] :map]
     :delegates [agent/read-log]})
  (Operation note-refusal!
    "Tell the run listening (`*refused*`) that a launch the core never ran — unreachable, its Job or
     budget refused, its Attempt never started — was refused, and why; any other answer is no
     refusal. A run that heard one has no answer from that launch, whatever it reads after."
    {:signature [:=> [:catn [:who :keyword] [:answer :map]] :nil]}))
