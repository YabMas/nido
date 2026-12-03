(ns canvas.coordinator.agent
  "Self-spec: `nido.coordinator.agent` — launching a headless agent for a run."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module coordinator-agent
  "Spawn an agent for a run and wait for it, under a budget — the one seam for an agent call that
   is not a Turn.

   HIDES which provider runs a call. A call is nido's data — prompt, answer schema, tools profile,
   readable and writable dirs, model tier, resume handle — and the agent it names (the registry's
   default when it names none); the adapter executor-registry gives for that agent maps it onto a
   command line, and its report — answer, resume handle, why it could not run, the tool calls it
   made and the reads it was refused — is read back by the same adapter. Nothing past this module
   knows a provider's flags or output format.

   It is also how the Review band reaches the registry's policy over agents, which it may not
   reach in Core itself: `agents`, `default-agent`, `stand-in` and `executes?` pass the registry's
   answers on unchanged, over opaque agent keywords.

   A CAPABILITY, not part of the daemon — two lanes, three Review namespaces and the composition
   root reach it, and nothing in the daemon does. The budget is the reason this is one function
   rather than a shell-out at each call site: parsing REFUSES an unparseable duration rather than
   answering nil, because the sole reader armed its kill timer only when a budget was present,
   and a brake that silently is not there is worse than no brake."
  (Operation parse-budget-ms
    "A duration like `30m`, `45m` or `2h` in milliseconds. Throws rather than degrading: nil for
     an unparseable budget is how agents came to run with no wall clock at all."
    {:signature [:=> [:catn [:s :string]] :int]})
  (Operation capped-budget-ms
    "A budget cut to what the bound run deadline leaves, never below zero; the budget itself when
     no deadline is bound. Zero means the deadline has passed and nothing may be launched."
    {:signature [:=> [:catn [:budget-ms [:maybe :int]]] [:maybe :int]]})
  (Operation launch!
    "Run an agent headlessly to completion, killed at its budget. Blocks.

     Nothing the agent starts may outlive its turn — nobody is left to come back to a headless
     run — so it is offered no background tasks and no self-scheduling, and the provider's own idle
     ceiling on pending work is lifted: the budget is the one clock. It acts for this process's
     clutch, and its pid is kept in a file beside its log while it runs, so a reader of the home
     sees it running.

     A call handed the loop launch it is — its loop, stage, round and review role from the loop
     that makes it, and which attempt it is from the launcher that makes that attempt — appends one :agent-launch record to that loop's stream through record-records, from its own
     report as it ends: the conversation its provider started, when it started and ended, and how
     it ended."
    {:signature [:=> [:catn [:opts :map]] :map]
     :delegates [parse-budget-ms capped-budget-ms]})
  (Operation read-log
    "A call's log read again, by the adapter of the agent that wrote it, as its report — nil for
     the agent a call that names none runs on."
    {:signature [:=> [:catn [:agent [:maybe :keyword]] [:log-path :string]] :map]})
  (Operation agents
    "Every agent a one-shot call may name — the registry's answer."
    {:signature [:=> [:catn] [:set :keyword]]})
  (Operation default-agent
    "The agent a review is judged by when nothing names one — the registry's answer."
    {:signature [:=> [:catn] :keyword]})
  (Operation stand-in
    "The agent that judges in an agent's place and the refusals it stands in on, or nil — the
     registry's answer."
    {:signature [:=> [:catn [:agent :keyword]] [:maybe :map]]})
  (Operation executes?
    "Whether an agent runs commands of its own choosing — the registry's answer."
    {:signature [:=> [:catn [:agent :any]] :boolean]}))
