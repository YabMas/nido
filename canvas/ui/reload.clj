(ns canvas.ui.reload
  "Self-spec: `nido.ui.reload` — Surface namespaces reloaded inside the running dashboard."
  (:require [canvas.design.footprint :as footprint]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module ui-reload
  "Reload Surface namespaces inside the running dashboard, from the checkout it loaded them from.

   HIDES the order Surface namespaces are re-evaluated in — each after the ones it requires, read
   from the ns forms on disk, one reload at a time — which dependents are swept in — every loaded
   Surface namespace that transitively requires a named one — which vars are unmapped before
   re-evaluation — a top-level defonce the landing added, changed or removed; every other keeps its
   value — and the shape rule a Surface source keeps so that what loading it defines can be read
   off its text: one leading ns form, then plain definitions only. Only names reach it, and it
   re-evaluates nothing outside Surface."
  (Operation reload!
    "Reload a set of namespace names, answering one of three shapes — reloaded, naming the
     namespaces re-evaluated; refused before anything was re-evaluated, with why; or failed while
     re-evaluating, naming the namespace that threw and why — of which only reloaded confirms it."
    {:signature [:=> [:catn [:names [:sequential :symbol]]] :map]
     :delegates [footprint/surface-prefixes shape-doubt]})
  (Operation remember-loaded!
    "Remember the defonce forms of every loaded Surface namespace, once the dashboard has loaded its
     code, so a reload can tell a changed form from one left alone."
    {:signature [:=> [:catn] :any]})
  (Operation shape-doubt
    "Why a Surface source's text breaks the shape rule, or nil: the one predicate the suite runs over
     every Surface source and the reload over every namespace it evaluates."
    {:signature [:=> [:catn [:ns :symbol] [:text :string]] [:maybe :string]]
     :delegates [footprint/declared-ns]}))
