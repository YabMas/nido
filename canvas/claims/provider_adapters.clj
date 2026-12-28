(ns canvas.claims.provider-adapters
  "The claims the provider-behind-adapter design (ws-20261130-2f40b3) commits nido to: every agent
   call nido makes reaches its provider through a provider adapter — a Turn through core-turn's
   executor port, any other call through coordinator-agent's one-shot call — and only
   executor-registry names which providers are installed.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.core.turn :refer [core-turn]]
            [canvas.core.release :refer [core-release]]
            [canvas.core.buffer :refer [core-buffer]]
            [canvas.core.executor-claude :refer [executor-claude]]
            [canvas.core.executor-codex :refer [executor-codex]]
            [canvas.core.executor-registry :refer [executor-registry]]
            [canvas.coordinator.agent :refer [coordinator-agent]]
            [canvas.coordinator.work :refer [coordinator-work]]
            [canvas.coordinator.lane.titles :refer [lane-titles]]
            [canvas.review.passes :refer [review-launch]]))

(Claim registry-alone-names-providers
  "Of the modules that start or wire an agent call nido makes itself, executor-registry is the one outside an adapter that names a provider: it builds each installed adapter's Turn executor, and says which executor a turn whose spec names none runs on, which agent judges a review when nothing names one, which agent stands in for which and on which refusals, which agents run commands of their own choosing, and the health check each answers, for every other such module to take from it. nido's cost bench is not such a module: its :agent-run sample runs a fixed claude -p command as the workload it measures, reading none of its answer, and the Session band it sits in may not reach the registry."
  {:evidence "round" :owner executor-registry :reads [canvas.core.executor-registry/executors canvas.core.executor-registry/default-executor canvas.core.executor-registry/default-agent canvas.core.executor-registry/stand-in canvas.core.executor-registry/executes? canvas.core.executor-registry/probes] :kind "guarantee" :source "judged"})

(Claim spec-names-no-executor
  "A turn spec may name no executor; core-turn runs such a turn on the default executor it was started with."
  {:evidence "round" :owner canvas.core.turn/start :reads [canvas.core.turn/start] :kind "guarantee" :source "judged"})

(Claim spec-names-no-executor-buffer
  "core-buffer names an executor in an agent turn's spec only when it was given one: the person's configured conductor's executor for a conductor's turn, the executor the conductor named in its start_unit_job call for a unit's, or the one already in the spec of the first turn a unit was opened with, which core-buffer starts as it stands; otherwise that spec names none and the runner's default runs it. This says nothing of a Job that runs no agent turn."
  {:evidence "round" :owner core-buffer :reads [canvas.core.buffer/conductor-spec-fn core-buffer] :kind "guarantee" :source "judged"})

(Claim spec-names-no-executor-work
  "coordinator-work writes an agent turn spec's executor only when a person's configuration (a trigger's :agent) names one; a :command trigger's Job runs no agent turn, and its spec names the command executor [command-fire-is-a-run]."
  {:evidence "round" :owner coordinator-work :reads [coordinator-work] :kind "guarantee" :source "judged"})

(Claim one-shot-call-seam
  "launch! is the one seam for an agent call that is not a Turn. It takes the call as provider-neutral data — prompt, answer schema, tools profile, readable and writable dirs, model tier, resume handle, log path, budget — and the agent it names, has that agent's adapter map it onto a command line, runs it as a client Job under the budget, and answers a JobAnswer, a value and never thrown: :succeeded carrying the report the same adapter read out of the call's output once the call answered — its answer, a resume handle, the tool calls it made, the reads it was refused and its token usage; :ended with the Job's other terminal state (failed, aborted at its budget, or cancelled) and the Outcome its Attempt ended with, from which a caller that wants the adapter's reading of an unanswered call reads it again; or why nothing ran — the budget, the core or platform-launch refusing it, or the core unreachable. A call's log read again later is read through read-log, by the adapter of the agent that wrote it."
  {:evidence "round" :owner coordinator-agent :reads [canvas.coordinator.agent/launch! canvas.coordinator.agent/read-log] :kind "guarantee" :source "judged"})

(Claim a-read-only-call-is-held-by-its-container
  "In nido's runtime the Job of a :read-only agent call, whichever agent the call names, is started as one that only reads [a-job-that-only-reads-writes-only-what-it-names], able to write, beside what every such Job may — its Attempt's directory, what its container holds for itself and the home of the agent it runs — only the files the agent's adapter says the call writes. The adapter is told that the container holds the call only where the Job it runs in is made so."
  {:evidence "round" :owner canvas.coordinator.agent/launch! :reads [canvas.coordinator.agent/launch!] :kind "guarantee" :source "judged"})

(Claim codex-has-no-sandbox-of-its-own-only-in-a-container
  "codex's command line for a one-shot call names its own read-only sandbox, unless the call says its container holds it to reading: then it names none, since codex's sandbox can start no command in a container of nido's runtime, and the answer names the one file the call writes beside codex's own home, the call's answer."
  {:evidence "test" :owner canvas.core.executor-codex/call-argv :reads [canvas.core.executor-codex/call-argv] :kind "guarantee" :source "judged"})

(Claim callers-read-reports-not-streams
  "review-launch, review-stages, review-reconcile, lane-titles and every other namespace in nido.review — the review probe among them — start agents only through launch! or run-reviewer! and know what an agent did, its token usage included, only from its report or read-log: none of them builds a provider's command line, names a provider's model, or parses a provider's output."
  {:evidence "round" :reads [review-launch lane-titles] :kind "guarantee" :source "judged"})
