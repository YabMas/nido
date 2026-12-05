(ns canvas.core.recipe
  "Self-spec: `nido.core.recipe` — Recipes as data the core advances (the factory design,
   ws-20261205-0d3cbd). The recipe arc's positions and transitions live here, in the Core, so the
   core takes a stage transition itself from a Job's typed output instead of asking a CLI verb and
   rendering the answer to an agent."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.core.job :refer [Job TerminalState]]
            [fukan.common.typing.malli]))

(Kind Stage
  "One step of a Recipe: the JobType it runs, its mode — how the stage is served, and so who owes
   it: a :human or :release stage's JobType is a :person one, so the person's move is that Job's
   typed output — its exits — each a predicate over the Job's typed output naming the next stage
   — and its exception transitions (on :failed, :aborted). A Dispose stage's exception
   transitions are never taken: advance answers it only from a succeeded output."
  [:map {:closed true}
   [:id :keyword] [:job-type :keyword]
   [:mode [:enum :mechanical :authoring :working-copy :human :release]]
   [:exits [:vector [:map [:when :any] [:to :keyword]]]]
   [:on [:map-of [:enum :failed :aborted] :keyword]]])

(Kind Recipe
  "A reproducible, versioned blueprint for one type of work: name, version, entry stage, stages.
   A UnitOfWork follows one Recipe instance, pinned to the version it opened with."
  [:map {:closed true} [:name :keyword] [:version :int] [:entry :keyword] [:stages [:vector Stage]]])

(Kind Advance
  "What a Recipe's advance answers, one of three and nothing else: the next stage and the Jobs it
   opens, Held with the question for the person when no declared exit matches, or done."
  [:or
   [:map {:closed true} [:advance [:= :next]] [:stage :keyword] [:open [:vector :map]]]
   [:map {:closed true} [:advance [:= :held]] [:question :string]]
   [:map {:closed true} [:advance [:= :done]]]])

(Kind DisposeInput
  "A Dispose Job's input: the closed set of transitions its output must name one of, and what it
   is asked to judge."
  [:map {:closed true} [:transitions [:vector {:min 1} :keyword]] [:context {:optional true} :map]])

(Kind DisposeOutput
  "A Dispose Job's output: the transition it names. advance takes it only when the Job succeeded
   and it is one of its input's :transitions; a Dispose Job that ended any other way — failed,
   aborted or cancelled included — is answered :held."
  [:map {:closed true} [:transition :keyword] [:because {:optional true} :string]])

(Module core-recipe
  "The Recipes and their advance, pure.

   HIDES the recipes' stage tables, each stage's mode, and how a terminal Job's output selects the
   next stage — a Dispose Job's only by a succeeded output naming one of its declared
   transitions, every other end of it Holding the UnitOfWork. Its
   interface: the next Jobs a UnitOfWork owes given its Recipe instance and the Job that just
   ended, or that the UnitOfWork is Held for the person — never a sequence an agent chooses."
  {:child [Stage Recipe Advance DisposeInput DisposeOutput]}
  (Operation advance
    "Given a Recipe instance at a stage and the terminal Job that served it: the next stage and the
     Jobs it opens, :held with the question when no declared exit matches, or :done."
    {:signature [:=> [:catn [:recipe Recipe] [:stage :keyword]
                      [:job [:and Job [:map [:state TerminalState]]]]]
                 Advance]})
  (Operation recipe
    "The Recipe of a name at a version."
    {:signature [:=> [:catn [:name :keyword] [:version :int]] Recipe]}))
