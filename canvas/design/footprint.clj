(ns canvas.design.footprint
  "Self-spec: `nido.design.footprint` — what an arc touches, read against the declared bands."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module design-footprint
  "Whether an arc changes only the Surface band, read off the declaration in canvas/ and the ns
   forms at the landed tip, never off a label; anything it cannot read answers not Surface-only.

   HIDES how a changed path is attributed to a band — the prefixes read from the declaration, a
   resource or test-tree file attributed by the namespaces, source and test, that name it or the
   directory it is read from — and how the namespace graph is read from ns forms."
  (Operation footprint
    "The footprint of an arc at a tree: whether it is Surface-only, why not when it is not, and the
     Surface namespaces a reload is seeded with — those whose source it changes and those naming a
     resource it changes — with the test namespaces reaching-tests selects."
    {:signature [:=> [:catn [:tree :string] [:paths [:sequential :string]]] :map]
     :delegates [reaching-tests]})
  (Operation reaching-tests
    "The test namespaces at a tree, in the bb and the JVM suite alike, whose transitive requires
     reach a Surface source namespace."
    {:signature [:=> [:catn [:tree :string]] [:vector :symbol]]}))
