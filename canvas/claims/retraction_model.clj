(ns canvas.claims.retraction-model
  "The claims the retraction-model design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.reading.pipeline :as position]
            [fukan.canvas.core.structure :refer [defrelation]]
            [fukan.common.vocab.role :refer [Role]]
            [fukan.fabric.generic :refer [Generic]]
            [canvas.coordinator.record.drain]
            [canvas.coordinator.record.establish]
            [canvas.coordinator.lane.drive :refer [of]]
            [canvas.coordinator.reading.standing :refer [reading-standing of-baseline of-design of-intent]]
            [canvas.coordinator.record.standing :refer [record-standing]]
            [canvas.strata :refer [record-status]]))

(Claim retraction-unseats-what-rests-on-it
  "A design does not stand while its own seq, its cited baseline's seq, or its cited intent's seq is named by any retraction of the current generation's span — which holds every retraction of an intent or a baseline whenever it was written, and of a design only one written in the current generation; a baseline is not verified while its own seq or its cited intent's seq is. Which retraction is newest, and whether others follow, does not matter."
  {:evidence "test" :owner reading-standing :reads [of-design of-baseline] :kind "guarantee" :source "judged"})

(Claim retracted-goal-without-replacement-is-its-own-reason
  "A retracted intent blocks what cites it with the reason :goal-retracted until the goal is restated AFTER the retraction — the newest intent of its supersession chain appended later than the retraction; from then the goal-superseded reasons answer instead and name that intent. A restatement written before the retraction answers nothing."
  {:evidence "test" :owner reading-standing :reads [of-design of-baseline of-intent] :kind "guarantee" :source "judged"})

(Claim land-refuses-a-retracted-goal
  "The land gate, which reads a design's standing, refuses a branch whose governing design serves a retracted intent, unless the person deactivated nido's recipe on that workstream: then its records decide no landing."
  {:evidence "test" :owner record-standing :reads [canvas.coordinator.record.standing/of-design record-standing] :kind "guarantee" :source "judged"})

(Claim position-reads-retraction-through-standing
  "The pipeline's retracted positions come from standing's blocked reason for the workstream's governing design, as reading-standing's governing-design gives it, else its newest baseline, else its newest intent — :design-retracted, :premise-retracted, or :intent-retracted for :goal-retracted — and a retraction that unseats none of those holds no position. The pipeline reads no :retraction entry."
  {:evidence "test" :owner position/reading-pipeline :reads [position/reading-pipeline position/of] :kind "guarantee" :source "judged"})

(Claim retracted-position-advises-its-own-repair
  "Each retracted position's next stage writes the record that replaces what was retracted: :design-retracted a design, :intent-retracted an intent, and :premise-retracted — whose premise lived in no record of its own once the design stage stopped writing a baseline before it — a design envisioned again over the design as it stands now, which is the record that premise is restated in."
  {:evidence "test" :owner of :reads [of] :kind "guarantee" :source "judged"})

(Role record-status-readers
  "The modules that provide the record-status stratum: what a record still holds, a drain's and an
   Establish workstream's readings."
  {:plays [record-standing canvas.coordinator.record.drain/record-drain
           canvas.coordinator.record.establish/record-establish]})

(Generic readers-stratified-over-standing
  "The module depends on a module of another stratum only along a :rests-on edge its own stratum declares."
  {:owner record-status :kind "guarantee" :source "computed"
   :select '[(plays ?r ?n) [?r :entity/name "record-status-readers"]]})

;; ── the rule answering each instance: the strata law, read per module ────────
(defrelation :nido-reader-reaches-past-its-stratum
  "Module `?o`'s namespace depends on a module of another stratum than its own along no
   :rests-on edge its stratum declares — the strata law's offence, from `?o`."
  [?o]
  [(corresponds ?o ?from) (ns-depends ?from ?to)
   (corresponds ?to-module ?to) (provided-by ?to-stratum ?to-module)
   (provided-by ?from-stratum ?o) [(not= ?from-stratum ?to-stratum)]
   (not (rests-on ?from-stratum ?to-stratum))])

(defrelation :nido-readers-stratified-holds
  "An instance of readers-stratified-over-standing holds when its module reaches past its stratum
   nowhere."
  (:sub :fabric-computed-holds)
  [?c ?c]
  [(fabric-instance-of ?c ?g) (identity ?g "canvas.claims.retraction-model/readers-stratified-over-standing")
   (fabric-claim-owner ?c ?o) (not-join [?o] (nido-reader-reaches-past-its-stratum ?o))])

(defrelation :nido-readers-stratified-fails
  "An instance of readers-stratified-over-standing fails when its module reaches past its stratum."
  (:sub :fabric-computed-fails)
  [?c ?c]
  [(fabric-instance-of ?c ?g) (identity ?g "canvas.claims.retraction-model/readers-stratified-over-standing")
   (fabric-claim-owner ?c ?o) (nido-reader-reaches-past-its-stratum ?o)])

(Claim no-live-workstream-reseated
  "Every workstream on disk when this lands keeps the position it had under the parent change — brian ws-20260921-82071b included: its retracted intent 57 is cited by no baseline or design, so it unseats nothing, and its retracted baseline 73 is not what its current design stands on."
  {:evidence "round" :owner position/reading-pipeline :reads [position/reading-pipeline] :kind "guarantee" :source "judged"})
