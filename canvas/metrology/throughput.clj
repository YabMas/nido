(ns canvas.metrology.throughput
  "Self-spec: `nido.metrology.throughput` — the host's throughput reading, a day at a time."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module metrology-throughput
  "For a day: per kind and class, the allocations admitted, ended, killed by the kernel at their
   own cap or outside it, and of unknown outcome; wait and run time quantiles; mean allocations
   live (L), throughput (λ) and run time (W); unadmitted processes — in the jobs slice outside an
   allocation, and started by nido's long-running services outside one; OOM kills in nido's own
   service units; and the host's memory and CPU pressure. Best-effort: what it cannot tell it
   reports :unknown, and nothing that admits, orders or ends work reads it.

   HIDES how a day's allocations are reconstructed from metrology's unit appearances and
   vanishings and admission's append-only log; how kernel kills are told apart from each unit's
   memory.events counters (an oom kill with its own limit's oom event is at its cap, one without
   is outside it); how unadmitted processes are counted — each process once over the day — from
   the census platform-admission takes every minute of the jobs slice's processes no allocation
   holds and of the processes nido's long-running services start outside an allocation whose
   command is a form a declared launcher starts, leaving out the services' own processes, their
   tool calls and the light verbs they run, and :unknown for a day no census was taken; and which
   outcomes it can and cannot tell."
  (Operation day
    "The reading for one day, as a map; :unknown wherever a record is missing."
    {:signature [:=> [:catn [:day :string]] :map]}))
