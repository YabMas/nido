(ns canvas.metrology.series
  "Self-spec: `nido.metrology.series` — the math over a series. Pure."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module metrology-series
  "Window statistics, rates and spikes over a series. Pure functions of values.

   HIDES the percentile interpolation, counter-reset handling and the robust spike threshold."
  (Operation window-stats
    "p50, p95, max, mean and last over a window's values, and how many there were."
    {:signature [:=> [:catn [:values [:sequential :any]]] :map]})
  (Operation rates
    "Per-second rates of a counter series, a decrease read as a reset."
    {:signature [:=> [:catn [:series [:sequential :any]]] [:vector :any]]})
  (Operation increase
    "How much a counter grew over a series: the sum of each step's rise, a fall read as a reset
     from 0, partial where any point is."
    {:signature [:=> [:catn [:series [:sequential :any]]] :map]})
  (Operation spikes
    "The points of a series that are spikes against its trailing window's median and MAD."
    {:signature [:=> [:catn [:series [:sequential :any]] [:window :int]] [:vector :any]]}))
