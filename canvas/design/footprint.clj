(ns canvas.design.footprint
  "Self-spec: `nido.design.footprint` — what an arc touches, read against the declared bands."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module design-footprint
  "Whether an arc changes only the Surface band, read off the declaration in canvas/ and the ns
   forms at the landed tip, never off a label; anything it cannot read answers not Surface-only.

   HIDES how a changed path is attributed to a band — the prefixes read from the declaration, a
   test-tree file attributed by the test namespace it is the source of, and a canvas/ file by the
   Modules its forms declare and the namespaces their names pair with — and how the namespace graph
   is read from ns forms, and the test namespaces a Surface-only footprint carries are selected."
  (Operation footprint
    "The footprint of an arc at a tree: whether it is Surface-only, why not when it is not, and the
     test namespaces reaching-tests selects."
    {:signature [:=> [:catn [:tree :string] [:paths [:sequential :string]]] :map]
     :delegates [reaching-tests]})
  (Operation declared-ns
    "The one ns form a source declares, as each runtime reads it, refusing a source that declares
     or enters a namespace any other way — the single reading of a namespace and its requires, for
     the classification's graph."
    {:signature [:=> [:catn [:text :string]] [:maybe [:vector :any]]]})
  (Operation surface-prefixes
    "The namespace prefixes the declaration in canvas/ gives the Surface band — the one reading of
     them, for the classification."
    {:signature [:=> [:catn [:tree :string]] [:vector :string]]})
  (Operation reaching-tests
    "The test namespaces at a tree, in the bb and the JVM suite alike, whose transitive requires
     reach a Surface source namespace."
    {:signature [:=> [:catn [:tree :string]] [:vector :symbol]]})
  (Operation landing-tests
    "Which tests a landing with this footprint runs: :all, all but those that start a real fukan, or
     the test namespaces named — the one place that decides it, for every landing."
    {:signature [:=> [:catn [:footprint :map]] [:or [:enum :all :skip-fukan] [:vector :symbol]]]}))
