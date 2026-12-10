(ns canvas.claims.provider-adapters
  "The claims the provider-behind-adapter design (ws-20261130-2f40b3) commits nido to: every agent
   call nido makes reaches its provider through a provider adapter — a Turn through core-turn's
   executor port, any other call through coordinator-agent's one-shot call — and only
   executor-registry names which providers are installed.

   Each Claim's name is the claim's id, its docstring the statement, and its :about the elements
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
            [canvas.review.passes :refer [review-launch review-stages]]
            [canvas.review.core :refer [review-reconcile]]))

(Claim registry-alone-names-providers
  "Of the modules that start or wire an agent call nido makes itself, executor-registry is the one outside an adapter that names a provider: it builds each installed adapter's Turn executor, says which executor a turn whose spec names none runs on, which agent judges a review when nothing names one, which agent stands in for which and on which refusals, which agents run commands of their own choosing, and the health check each answers. core-release, core-buffer, coordinator-work, coordinator-agent and review-launch take each of these from it, and hold an agent keyword only as an opaque value configuration or a record gave them."
  {:about [executor-registry core-release core-buffer coordinator-work coordinator-agent review-launch] :evidence "round" :reads [executor-registry core-release core-buffer coordinator-work coordinator-agent review-launch] :kind "guarantee" :source "judged"})

(Claim spec-names-no-executor
  "A turn spec may name no executor; core-turn runs such a turn on the default executor it was started with. core-buffer and coordinator-work write a turn spec's executor only when a person's configuration (a trigger's :agent, a conductor's executor argument) names one."
  {:about [core-turn core-buffer coordinator-work] :evidence "round" :reads [core-turn core-buffer coordinator-work] :kind "guarantee" :source "judged"})

(Claim one-shot-call-seam
  "coordinator-agent's launch! is the one seam for an agent call that is not a Turn. It takes the call as provider-neutral data — prompt, answer schema, tools profile, readable and writable dirs, model tier, resume handle, log path, budget — and the agent it names, has that agent's adapter map it onto a command line, runs it under the budget, and answers with the report the same adapter reads out of the call's output, never throwing for a call that could not finish. The report is tagged by how the call ended: answered — with its answer, a resume handle, the tool calls it made, the reads it was refused and its token usage; timed-out at its budget; unavailable, the agent unable to run, with why in its vendor's words; or failed, the process ending with no answer the adapter could read, with its exit and why. A call's log read again later is read through read-log, by the adapter of the agent that wrote it."
  {:about [coordinator-agent executor-claude executor-codex] :evidence "round" :reads [coordinator-agent executor-claude executor-codex] :kind "guarantee" :source "judged"})

(Claim callers-read-reports-not-streams
  "review-launch, review-stages, review-reconcile, lane-titles and every other namespace in nido.review — the review probe among them — start agents only through launch! or run-reviewer! and know what an agent did, its token usage included, only from its report or read-log: none of them builds a provider's command line, names a provider's model, or parses a provider's output."
  {:about [review-launch review-stages review-reconcile lane-titles] :evidence "round" :reads [review-launch review-stages review-reconcile lane-titles] :kind "guarantee" :source "judged"})
