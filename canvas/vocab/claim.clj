(ns canvas.vocab.claim
  "nido's own grammar: a CLAIM made about the declared design.

   A claim is what a baseline says the area relies on and what a design commits the area to —
   the part the two records have in common. It is declared here, in the model, whatever checks
   it: a claim only a round can judge is still a node on the graph, with its subjects as edges,
   and a claim that can be written as a law moves into a law without leaving the model. What
   checks it is its evidence, and that is recorded rather than inferred.

   A claim speaks about several elements at once through a ROLE — fukan's shipped
   `fukan.common.vocab.role/Role`, whose players are authored and never computed from the code,
   so a claim about a role says exactly which elements it binds. nido kept a Role of its own until
   fukan shipped one; a role is a quality an element has, not a kind it is, so fukan's names its
   players of any sort, and a generic's selection reads the same role a claim does.

   The Claim is nido's rather than fukan.common's, and on purpose: fukan grows its shipped
   vocabulary when a second project needs it, and nido is the first consumer.

   A Claim is a species of the fabric's (`fukan.fabric.claim/Claim`, W5 of the fabric rollout): it
   inherits `:owner`, `:reads`, `:kind` and `:source`, and with them the fabric's laws and its
   liveness reading. nido still decides everything by its own records; the fabric reads alongside,
   in shadow. What a claim is about is its `:reads` — the elements, roles or strata it names, the
   set a landing compares with its design record's `:about` — and, where one element answers for
   it, its `:owner`.

   A claim may be written inside the form of the element that owns it (fukan's clauses on
   elements): the form fills its `:owner`, and its `:reads` is that element unless it says
   otherwise. Its id then names the element's namespace."
  (:require [fukan.canvas.core.structure :refer [defstructure]]
            [fukan.common.vocab.code.module]
            [fukan.common.vocab.code.operation]
            [fukan.common.vocab.code.kind]
            [fukan.common.vocab.code.stratum :refer [Stratum]]
            [fukan.common.vocab.role]
            ;; the tier loads as a whole, through its index: its relations reach across its sorts
            [fukan.fabric]
            [fukan.fabric.claim :as fabric]))

(defstructure Claim
  "One statement about the declared design, about the elements, roles or strata it reads — a
   claim about a level is as much a claim about the design as one about a module. Its instance
   name is its id — the id a baseline or design record carries for it — and its docstring is its
   statement. `:evidence` says what checks it: a round's judgement, named tests, or a named law;
   `:source` (the fabric's) is \"computed\" exactly for a law.

   A name is unique across the whole declaration, not only within its namespace as the grammar
   holds for every other sort, because a record carries a claim by that name alone. This law is
   the one place that holds it; a reader of the declared elements keys claims by name and
   guards nothing."
  {:evidence [:enum "round" "test" "law"]}
  (sub fabric/Claim)
  (law "a Claim reads only declared modules, operations, kinds, roles or strata"
    {:key :nido-claim/reads-undeclared
     :offenders [?claim ?x]
     :where [(is ?claim :canvas.vocab.claim/Claim)
             (reads ?claim ?x)
             (not (is ?x :fukan.common.vocab.code.module/Module))
             (not (is ?x :fukan.common.vocab.code.operation/Operation))
             (not (is ?x :fukan.common.vocab.code.kind/Kind))
             (not (is ?x :fukan.common.vocab.role/Role))
             (not (is ?x :fukan.common.vocab.code.stratum/Stratum))]})
  (law "one Claim per name — a claim id names exactly one Claim anywhere in the declaration"
    {:key :nido-claim/name-twice
     :offenders [?claim]
     :where [(named ?claim ?id)
             (is ?other :canvas.vocab.claim/Claim)
             (named ?other ?id)
             [(not= ?claim ?other)]]}))
