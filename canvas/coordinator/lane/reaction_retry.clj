(ns canvas.coordinator.lane.reaction-retry
  "Self-spec: `nido.coordinator.lane.reaction-retry` — the retry rule beside the once-only intake.

   It holds the rule and its state; the intake host holds the world. It never calls deliver!,
   writes an envelope or reaches an adapter, and nothing in it names a source type, a trigger or a
   skill."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.source.core :as source]
            [fukan.common.typing.malli]))

(Module lane-reaction-retry
  "Re-attempt a reaction that failed while its item did not change: opt-in per trigger by
   :retry, a delay doubling to a ceiling, a cap past which the person is asked on the reaction's
   owner workstream.

   HIDES how a reaction's retry is recorded and kept — one record per (project, trigger, envelope
   identity) under nido's home, its owner among it once it has one, which entries on the owner it
   caused — its attempt ordinal, how often the core refused the attempt of each ordinal, and the
   budget a \"Try again\" renews, how its delay doubles and is capped, when it is exhausted or superseded, and which skills registered a settled?
   predicate."
  (Operation policy "A trigger's :retry declaration as {:attempts :backoff-ms :ceiling-ms}, or nil."
    {:signature [:=> [:catn [:declaration :any]] [:maybe :map]] :delegates [source/duration-ms]})
  (Operation delay-ms "How long attempt n of a budget waits: :backoff doubled per attempt of the budget, capped at :ceiling."
    {:signature [:=> [:catn [:policy :map] [:n :int]] :int]})
  (Operation register-settled! "Register a skill's settled? predicate, which reads only nido's own records."
    {:signature [:=> [:catn [:skill :keyword] [:pred :any]] :any]})
  (Operation settled-fn "The settled? predicate a skill registered, or nil."
    {:signature [:=> [:catn [:skill :any]] :any]})
  (Operation record "The retry record of one reaction, or nil."
    {:signature [:=> [:catn [:project :any] [:trigger :any] [:identity :string]] [:maybe :map]]})
  (Operation records "Every retry record, one a newer record superseded read as :superseded."
    {:signature [:=> [:catn] [:vector :map]]})
  (Operation older "The :pending or :exhausted records of other identities for an item under a trigger."
    {:signature [:=> [:catn [:project :any] [:trigger :any] [:ref [:maybe :string]] [:identity :string]] [:vector :map]]})
  (Operation heal! "Rewrite as :superseded what a newer record superseded and a crash left stale on disk."
    {:signature [:=> [:catn] :any]})
  (Operation arm! "Arm the reaction an opted-in fire opened; a reaction already armed is answered as it stands."
    {:signature [:=> [:catn [:reaction :map]] :map]})
  (Operation ended! "How an awaited reaction ended, answering :settled, :owed or :exhausted — or nil, heard already."
    {:signature [:=> [:catn [:record :map] [:outcome :keyword] [:how [:? :any]]] [:maybe :keyword]]})
  (Operation due "The attempts owed now, each with the ordinal it is admitted under — its record's next."
    {:signature [:=> [:catn [:now-ms [:? :any]]] [:vector :map]]})
  (Operation attempted! "Record an attempt admitted under its ordinal, counted once however often it is recorded."
    {:signature [:=> [:catn [:record :map] [:n :int] [:target :map]] :map]})
  (Operation refused! "Count a refusal of the attempt of an ordinal, so it is next issued under its key extended by that count and decided afresh; the ordinal and the budget are untouched."
    {:signature [:=> [:catn [:record :map] [:n :int]] :map]})
  (Operation plan! "The plan — command and target — an attempt of an ordinal under a refusal count is dispatched with: the one recorded for it, else the one handed, recorded before the command is issued."
    {:signature [:=> [:catn [:record :map] [:n :int] [:refusals :int] [:plan :map]] :map]})
  (Operation refusals "How often the core refused the attempt of an ordinal of a record."
    {:signature [:=> [:catn [:record :map] [:n :int]] :int]})
  (Operation settle! "Settle a reaction whose owner closed or was deactivated."
    {:signature [:=> [:catn [:record :map]] :map]})
  (Operation supersede! "In one write, arm a newer identity's record over its item's older :pending or :exhausted ones, taking over their reaction's target and owner and making them :superseded; nil where there are none."
    {:signature [:=> [:catn [:reaction :map]] [:maybe :map]]})
  (Operation stale-answered! "Record that a superseded record has no kept blocker left standing."
    {:signature [:=> [:catn [:record :map]] :map]})
  (Operation exhausted! "Mark a reaction past its cap :exhausted with its owner, answering the blocker to append."
    {:signature [:=> [:catn [:record :map] [:owner :string]] :map]})
  (Operation unfinished
    "The attempt a stop may have cut off between its admission and its count: the plan recorded for
     the record's next ordinal, or nil."
    {:signature [:=> [:catn [:record :map]] [:maybe :map]]})
  (Operation blocker-kept! "Keep the seq of the blocker appended for an :exhausted record."
    {:signature [:=> [:catn [:record :map] [:seq :int]] :map]})
  (Operation answered! "A kept blocker's answer, answering :pending (budget renewed, ordinal kept), :dropped or a fresh blocker to append."
    {:signature [:=> [:catn [:record :map] [:label [:maybe :string]]] :any]})
  (Operation caused-seqs
    "The owner's entries the rule itself caused: every blocker whose ask key names the record or a
     reaction it took over, kept or not, its kept blockers, and their answers."
    {:signature [:=> [:catn [:record :map] [:blockers [:sequential :map]] [:answers [:sequential :map]]] [:set :int]]}))
