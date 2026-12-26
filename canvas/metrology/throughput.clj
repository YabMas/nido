(ns canvas.metrology.throughput
  "Self-spec: `nido.metrology.throughput` — the host's throughput reading, a day at a time."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module metrology-throughput
  "For a day: per kind and class, the allocations admitted, ended, killed by the kernel at their
   own cap or outside it, and of unknown outcome; wait and run time quantiles; mean allocations
   live (L), throughput (λ) and run time (W); what ran unadmitted — Job containers outside an
   allocation, and processes nido's services started outside one, service by service; OOM kills in nido's own
   service units; and the host's memory and CPU pressure. Best-effort: what it cannot tell it
   reports :unknown, and nothing that admits, orders or ends work reads it.

   HIDES how a day's allocations are reconstructed from metrology's unit appearances and
   vanishings and admission's append-only log; how kernel kills are told apart from each unit's
   memory.events counters (an oom kill with its own limit's oom event is at its cap, one without
   is outside it); how what ran unadmitted is counted — each Job container and each process once
   over the day — from the census each of nido's services takes every minute of its own container
   (platform-admission's watch-census! and the collector), leaving out the services' own processes,
   their tool calls and the light verbs they run; when a service was looked at too little to say, and
   so reads :unknown; and which outcomes it can and cannot
   tell."
  (Operation day
    "The reading for one day, as a map; :unknown wherever a record is missing."
    {:signature [:=> [:catn [:day :string]] :map]}))
