(ns canvas.core.policy
  "Self-spec: `nido.core.policy`, the one table of the core's bounds."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module core-policy
  "Every retry, backoff, cap, grace, lease and concurrency bound the core's rules and loops use, in
   one table. A rule or loop reads its bound from here and states none of its own; a loop's start
   option of the same name overrides it.

   HIDES nothing: the table is data, read by path."
  (Operation of
    "The bound at a path in the table; a path the table does not hold throws."
    {:signature [:=> [:catn [:path [:vector :keyword]]] :any]})
  (Operation backoff-ms
    "How long to wait before the next try after the nth consecutive failure under a backoff
     {:base-ms :max-ms :max-doublings}: the base, doubling per further failure up to the doublings'
     cap, never past the ceiling."
    {:signature [:=> [:catn [:backoff [:map [:base-ms :int] [:max-ms :int] [:max-doublings :int]]] [:n :int]] :int]}))
