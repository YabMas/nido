(ns canvas.ui.reload
  "Self-spec: `nido.ui.reload` — Surface namespaces reloaded inside the running dashboard."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module ui-reload
  "Reload Surface namespaces inside the running dashboard, from the checkout it loaded them from.

   HIDES the order Surface namespaces are re-evaluated in — each after the ones it requires, read
   from the ns forms on disk, one reload at a time — which dependents are swept in — every loaded
   Surface namespace that transitively requires a named one — and which forms are unmapped before
   re-evaluation: a var whose plain top-level defonce or defmulti form changed since it was loaded;
   every other defonce keeps its value, and a namespace holding one any other way refuses the
   reload. Only names reach it, and it re-evaluates nothing outside nido.ui."
  (Operation reload!
    "Reload a set of namespace names: the namespaces re-evaluated, or the one that failed and why."
    {:signature [:=> [:catn [:names [:sequential :symbol]]] :map]})
  (Operation remember-loaded!
    "Remember the defonce and defmulti forms of every loaded Surface namespace, once the dashboard
     has loaded its code, so a reload can tell a changed form from one left alone."
    {:signature [:=> [:catn] :any]}))
