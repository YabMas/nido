(ns canvas.claims.unit-of-work
  "The claims the unit-of-work design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the modules
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.record.fork :refer [record-fork]]
            [canvas.coordinator.record.standing :refer [record-standing]]
            [canvas.coordinator.record.workstream :refer [record-workstream]]
            [canvas.coordinator.report :refer [coordinator-report]]
            [canvas.coordinator.report.model :refer [report-model]]
            [canvas.design.check :refer [design-check]]
            [canvas.review.core :refer [review-prompts]]
            [canvas.review.merge :refer [review-merge]]
            [canvas.review.passes :refer [review-stages review-verdict]]
            [canvas.review.record :refer [review-record]]
            [canvas.review.settled :refer [review-settled]]
            [canvas.tasks.nido-land :refer [nido-land]]))

(Claim one-shared-model
  "A baseline and a design written in the current era state their common part in one shared model, in every project whether or not it declares a design, and the append refuses a record written in the survey or invariant shape."
  {:evidence "round" :reads [coordinator-report report-model] :kind "guarantee" :source "judged"})

(Claim subjects-declared-where-a-design-is
  "Every claim has an id unique within its record and an :about naming elements the record lists; in a project that declares a design a round launches no judge while a claim subject is not declared under its recorded sort, and in a project that declares none nothing is resolved against a declaration."
  {:evidence "round" :reads [report-model review-record design-check] :kind "guarantee" :source "judged"})

(Claim one-evidence-kind
  "Every claim in a current-era record states exactly one evidence kind — judged by a round, covered by named tests, or checked by a named law — so how many of a design's claims rest on a round is a count over the ledger alone."
  {:evidence "round" :owner report-model :reads [report-model] :kind "guarantee" :source "judged"})

(Claim declared-claims-land-with-the-design
  "In a project that declares a design, a current-era design's claims are declared in the canvas it lands with, as Claim instances carrying the same ids, statements and subjects. The landing check holds a branch to its cleared design both ways: every claim the design states is declared with that statement and those subjects, wherever the declaration came from, and every Claim new or changed since main is one the design states; a Claim carried unchanged from main is an earlier landing's and is asked of no later design. "
  {:evidence "round" :owner nido-land :reads [nido-land] :kind "guarantee" :source "judged"})

(Claim claims-addressed-by-id
  "Record rounds address claims by id: baseline and design judges confirm and refute claims by id, a design finding against a claim is told from another by that claim's id, and the diff review and the post-loop verdict cite a design claim by its id — each id checked against the ids the record states — never by matching its wording."
  {:evidence "round" :reads [review-record review-stages review-verdict review-prompts] :kind "guarantee" :source "judged"})

(Claim one-claim-per-claim-id
  "In a project that declares a design, a claim id names exactly one declared Claim across the whole declaration: the declaration's own law refuses two Claims of one name, and no reader of fukan's listing guards against it."
  {:evidence "law" :reads [nido-land review-record] :kind "guarantee" :source "computed"})

(Claim one-element-id-rule
  "An amender re-stating a record in the shared model is given one rule for an element's id: in a project that declares a design, its canvas identity; in a project that declares none, the id the record gave it."
  {:evidence "round" :owner review-record :reads [review-record] :kind "guarantee" :source "judged"})

(Claim conclusions-derived-not-stored
  "Nothing new is stored as a conclusion: whether a claim is settled, a fork's lineage and a merge's conflicts are derived from ledger entries on every read, and the only facts added are what an author cites and what a judge observed."
  {:evidence "round" :reads [record-workstream record-standing review-settled] :kind "guarantee" :source "judged"})

(Claim no-provenance-in-judging
  "No judging prompt renders provenance: nothing a judge is shown says a record replaced another, was derived from a parent or was merged, or that a claim was confirmed or settled before; claims outside its checks are set apart with nothing saying why."
  {:evidence "round" :reads [review-record review-prompts] :kind "guarantee" :source "judged"})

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

(Claim roles-state-their-players
  "A Role element in a current-era model states its players under :plays, by ids the same model lists, in every project; in a project that declares a design a round launches no judge while a Role its record's model holds — for a design, its effective model — states players other than those the declared Role lists."
  {:evidence "round" :reads [coordinator-report review-record] :kind "guarantee" :source "judged"})

(Claim settled-at-text-declarations-code
  "A claim is settled only by a confirmation, in a baseline review or a design decision, on its own ledger or a ledger its unit's fork or merge cites, at its identical text, the identical declaration of every one of its subjects, and the identical content of those subjects' code correspondents, when no judgement at that key has found against it since that confirmation; in a project that declares no design, at its text and the whole tree's identity."
  {:evidence "round" :reads [review-settled design-check] :kind "guarantee" :source "judged"})
