(ns canvas.tasks.nido-throughput
  "Self-spec: `tasks.nido-throughput` — a bb task entry point."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module nido-throughput
  "Bb task entry point that prints the host's throughput reading of a past day, for a person."
  (Operation run-cmd
    "bb nido:throughput [:day yyyy-MM-dd | :days n] [:edn true] — the reading of a day (yesterday
     by default), or of each of the n days ending with it."
    {:signature [:=> [:catn [:args [:* :any]]] :any]}))
