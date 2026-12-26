(ns canvas.coordinator.lane.titles
  "Self-spec: `nido.coordinator.lane.titles` — the board's generated workstream titles."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module lane-titles
  "One short sentence-case title per open workstream, generated from the row's basis and stored
   with it, so a sweep regenerates only the titles whose basis moved.

   HIDES the prompt a title is asked for with and what counts as a title in the reply. A title is
   asked of the light model tier with no tools, through coordinator-agent's one-shot call; it
   names no provider."
  (Operation generate
    "A title summarising a basis, or nil when the call fails, times out or answers no title."
    {:signature [:=> [:catn [:basis :string]] [:maybe :string]]})
  (Operation refresh-project!
    "Generate every stale title of a project's open workstreams and clear those with no basis;
     how many were written or cleared."
    {:signature [:=> [:catn [:project :project/id] [:gen [:? [:=> [:cat :string] [:maybe :string]]]]] :int]}))
