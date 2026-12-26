(ns canvas.coordinator.view.landings
  "Self-spec: `nido.coordinator.view.landings` — what landings cost and which tests were flaky,
   read from the landing records."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module view-landings
  "How a project's landings went over a window, read from its workstreams' typed landing entries,
   the core's Job records and when it says an upgrade paid for one. Pure read model: it writes nothing.

   HIDES how attempts are grouped into a change's landing and how an entry written before the queue
   is told from one written by it."
  (Operation figures
    "A project's landings over a window: attempts and their outcomes by cause, the time from a
     change's first Land to main, the time each step took, and the share of the window the lane was
     held, split by what it was held for."
    {:signature [:=> [:catn [:project :project/id] [:from :int] [:to :int]] :map]})
  (Operation baseline
    "The figures of the landings before the queue, as recorded on the workstream that built it."
    {:signature [:=> [:catn] :map]})
  (Operation flaky
    "The tests recorded flaky on a project's landings since a time, each with the landings it was
     recorded on, newest first."
    {:signature [:=> [:catn [:project :project/id] [:since :int]] [:vector :map]]}))
