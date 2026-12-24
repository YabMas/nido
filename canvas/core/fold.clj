(ns canvas.core.fold
  "Self-spec: `nido.core.fold` — a stream's state, folded from the facts the log holds of it."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module core-fold
  "A stream's state folded from its facts, in the order the log holds them.

   HIDES how a fact becomes the change it makes to a state, and what a transaction's facts imply
   that the log does not hold."
  (Operation apply-row
    "The accumulator with one fact folded in."
    {:signature [:=> [:catn [:acc :any] [:row :map]] :map]})
  (Operation state
    "The state an accumulator holds, its last transaction's implications included."
    {:signature [:=> [:catn [:acc :any]] [:maybe :map]]})
  (Operation row-events
    "The events a fact records."
    {:signature [:=> [:catn [:r :map]] [:sequential :map]]})
  (Operation item-id
    "The id an inbox item heard from a fact is named by."
    {:signature [:=> [:catn [:tx :int] [:i :int] [:k :int] [:job [:maybe :string]] [:kind :string]] :string]})
  (Operation finish
    "A stream's last transaction completed, and what it amounts to."
    {:signature [:=> [:catn [:acc :map] [:ws :string] [:now [:maybe :int]]] :map]})
  (Operation add
    "The engine's add: one fact folded in."
    {:signature [:=> [:catn [:acc :any] [:r :map]] :map]})
  (Operation order
    "The engine's order: a fact's place in its stream."
    {:signature [:=> [:catn [:r :map]] :any]})
  (Operation head
    "The engine's extract: the small head a subscriber reads of a stream."
    {:signature [:=> [:catn [:acc :any] [:key :any]] [:maybe :map]]}))
