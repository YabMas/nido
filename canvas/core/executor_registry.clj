(ns canvas.core.executor-registry
  "Self-spec: `nido.executor.registry`, the one place the installed providers are named. Its
   claims are in canvas.claims.provider-adapters."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module executor-registry
  "The providers this build carries, behind one provider-neutral interface.

   HIDES which providers are installed and every policy that names one: the adapter each agent
   keyword maps to, the executor a turn runs on when its spec names none, the agent a review is
   judged by when nothing names one, which agent stands in for which and on which of its
   refusals, which agents run commands of their own choosing, and the health check each answers.
   Callers hold agent keywords only as opaque values a person's configuration or a record gave
   them."
  (Operation executors
    "Every installed Turn executor by its keyword, built from the core's options."
    {:signature [:=> [:catn [:opts :map]] :map]})
  (Operation default-executor
    "The keyword of the executor a turn whose spec names none runs on."
    {:signature [:=> [:catn] :keyword]})
  (Operation probes
    "The health check each installed provider answers, as {what argv}."
    {:signature [:=> [:catn] :map]})
  (Operation agents
    "Every agent a one-shot call may name."
    {:signature [:=> [:catn] [:set :keyword]]})
  (Operation default-agent
    "The agent a review is judged by when neither the run nor its project names one."
    {:signature [:=> [:catn] :keyword]})
  (Operation stand-in
    "The agent that judges in an agent's place, and the refusals it stands in on; nil for none."
    {:signature [:=> [:catn [:agent :keyword]] [:maybe :map]]})
  (Operation executes?
    "Whether an agent runs commands of its own choosing."
    {:signature [:=> [:catn [:agent :any]] :boolean]})
  (Operation caller
    "The one-shot side of an agent's adapter — its call-argv, read-call, degenerate watch and
     concluded? reading."
    {:signature [:=> [:catn [:agent :keyword]] [:maybe :map]]}))
