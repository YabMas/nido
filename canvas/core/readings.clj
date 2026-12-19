(ns canvas.core.readings
  "Self-spec: `nido.core.readings`, the install check of the readings a release declares (L2b F10)."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module core-readings
  "The readings a release declares, in resources/nido/readings.edn, and the check that refuses one
   whose code reaches an I/O namespace or looks up code by a symbol computed at run time, outside a
   resolve the declaration exempts by the function it stands in. A release that declares none is
   never refused.

   HIDES how the declaration is found in a release, how a reading's closure is followed, and how a
   refusal names what it found."
  (Operation declaration
    "The readings declaration of a tree, or nil when it declares none."
    {:signature [:=> [:catn [:root :string]] [:maybe :map]]})
  (Operation refusals
    "What a declaration refuses of a tree's sources: one finding per I/O namespace in a reading's
     closure (with the path to it), per unfollowed resolve outside an exempted function, and per
     root the tree does not hold."
    {:signature [:=> [:catn [:decl :map] [:sources [:map-of :symbol :string]]] [:sequential :map]]})
  (Operation check
    "The install check of a tree: the readings it declares, or the findings that refuse it."
    {:signature [:=> [:catn [:root :string]] :map]}))
