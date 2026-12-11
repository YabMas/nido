(ns canvas.review.slice
  "Self-spec: `nido.review.slice` — INTERIM: a drain slice reviewed against its recipe, until drains
   move to fukan's generic claim over design elements (Claim<T>), when this module is to be removed."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module review-slice
  "INTERIM — a stand-in until drains are claims (Claim<T>), to be removed then. A drain slice's
   yardstick: its drain's recipe at the version it runs under, verbatim, over the sites of its plan
   it still holds; the implementation review runs it as standing checks beside the fabric's agenda,
   and no other module reads a recipe."
  (Operation yardstick
    "A slice's recipe items — steps, ready gates and standing orders, verbatim — and the shape
     naming the sites it holds and the sites taken off it, with the recipe version; nil for no
     slice, or one whose recipe or plan cannot be read."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] [:maybe :map]]})
  (Operation prompt
    "What the judge is asked of a yardstick: each item, verbatim, over the held sites."
    {:signature [:=> [:catn [:yardstick :map]] :string]})
  (Operation judge!
    "Whether each item of a yardstick holds in the slice's working copy, an unanswered item read as
     failing."
    {:signature [:=> [:catn [:ctx :map]] [:vector :map]]
     :delegates [prompt]})
  (Operation checks
    "The standing checks a review of a slice runs — its yardstick and the function judging it — or
     nil for no slice."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] [:maybe :map]]
     :delegates [yardstick judge!]}))
