(ns canvas.core.derived
  "Self-spec: `nido.core.derived`, the relations nido keeps of its workstreams, as declarations."
  (:require [canvas.vocab.claim :refer [Claim]]
            [fukan.common.vocab.code.module :refer [Module]]))

(Module core-derived
  "The relations nido keeps of its workstreams, as declarations: what each is grouped and keyed by, what
   it reads, and the function that makes its rows, by name. A reading's functions live above the core,
   which names them here and requires them nowhere.

   HIDES how each reading is cut into relations, so that what a fact cannot move is not computed again."
  (Claim readers-of-entries-are-declared
    "Every relation of core-derived whose functions read what a ledger entry or a loop's record says is among its entry-readers, so a run in which another reads one counts it as undeclared."
    {:evidence "test" :kind "guarantee" :source "judged"})
  (Claim derived-rows-hold-resolved-paths
    "A path in a row of a relation core-derived declares is the one it is under the core's home, never the form the log keeps: what holds one is made of a workstream's aspect or of an entry its reader handed over, both resolved, and no relation resolves one itself."
    {:evidence "test" :kind "guarantee" :source "judged"})
  (Claim the-core-requires-no-reading
    "No namespace of the core requires one of the readings core-derived names: each is a symbol Murmur resolves, keyed by its own code, so an edit of one reading's functions moves the definitions of the relations made by them and of those read from these, and of no other."
    {:evidence "test" :kind "guarantee" :source "judged"}))
