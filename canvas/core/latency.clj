(ns canvas.core.latency
  "Self-spec: `nido.core.latency`, how long the core's commits and its readings' steps take."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module core-latency
  "A histogram of how long one repeated act took lately, added to by any thread without a lock.

   HIDES how a duration is counted, and how what is old is forgotten."
  (Operation window
    "An empty histogram."
    {:signature [:=> [:catn] :map]})
  (Operation add!
    "Count one act by how many nanoseconds it took. Takes no lock and does no I/O."
    {:signature [:=> [:catn [:window :map] [:ns :int]] :nil]})
  (Operation turn!
    "Forget what was counted before the turn before this one."
    {:signature [:=> [:catn [:window :map]] :nil]})
  (Operation summary
    "How many acts are held, and what half of them, 99 in 100 and the longest took in milliseconds;
     nil when none is."
    {:signature [:=> [:catn [:window :map]]
                 [:maybe [:map [:n :int] [:p50-ms :double] [:p99-ms :double] [:max-ms :double]]]]}))
