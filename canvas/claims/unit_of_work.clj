(ns canvas.claims.unit-of-work
  "The claims the unit-of-work design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the modules
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.record.fork :refer [record-fork]]
            [canvas.coordinator.record.workstream :refer [record-workstream]]
            [canvas.coordinator.report :refer [coordinator-report]]
            [canvas.coordinator.report.model :refer [report-model]]
            [canvas.review.merge :refer [review-merge]]
            [canvas.tasks.nido-land :refer [nido-land]]))

(Claim one-shared-model
  "A baseline and a design written in the current era state their common part in one shared model, in every project whether or not it declares a design, and the append refuses a record written in the survey or invariant shape."
  {:evidence "round" :reads [coordinator-report report-model] :kind "guarantee" :source "judged"})

(Claim one-evidence-kind
  "Every claim in a current-era record states exactly one evidence kind — judged by a round, covered by named tests, or checked by a named law — so how many of a design's claims rest on a round is a count over the ledger alone."
  {:evidence "round" :owner report-model :reads [report-model] :kind "guarantee" :source "judged"})

(Claim declared-claims-land-with-the-design
  "In a project that declares a design, a current-era design's claims are declared in the canvas it lands with, as Claim instances carrying the same ids, statements and subjects. The landing check holds a branch to its cleared design both ways: every claim the design states is declared with that statement and those subjects, wherever the declaration came from, and every Claim new or changed since main is one the design states; a Claim carried unchanged from main is an earlier landing's and is asked of no later design. "
  {:evidence "round" :owner nido-land :reads [nido-land] :kind "guarantee" :source "judged"})

(Claim older-eras-stay-readable
  "Records written before the current era stay readable and are judged as they are today; nothing rewrites them, and a merge refuses a design written before the Design stage envisioned designs, naming it."
  {:evidence "round" :owner coordinator-report :reads [coordinator-report] :kind "guarantee" :source "judged"})

(Claim fork-writes-nothing-on-parent
  "Forking a unit writes nothing on its parent: the parent's ledger and workstream record are identical before and after, and a fork is always a separate workstream."
  {:evidence "round" :reads [record-fork record-workstream] :kind "guarantee" :source "judged"})

(Claim child-envisions-over-its-fork
  "A child unit is born with its goal and a :fork entry citing the parent's governing design, and nothing else: it envisions its own design, and that design's delta is laid over the delta of the design it was forked from, so its reading of the design nido holds includes what its parent established."
  {:evidence "round" :reads [record-fork record-workstream] :kind "guarantee" :source "judged"})

(Claim merge-combines-by-id
  "A merge appends to the parent only an envisioned design that is the parent's current design with both scopes and, as its design delta, the three-way combination by name of the delta the child was forked from, the parent's current delta and the child's, only when no conflict stands; it names every conflict, and the ledger refuses a merged design that is not that combination."
  {:evidence "round" :reads [review-merge record-workstream] :kind "guarantee" :source "judged"})

