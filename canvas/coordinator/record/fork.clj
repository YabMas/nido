(ns canvas.coordinator.record.fork
  "Self-spec: `nido.coordinator.record.fork` — a unit forked into a child workstream."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.state :refer [WorkstreamId]]
            [canvas.coordinator.record.workstream :as workstream :refer [Workstream]]
            [canvas.platform.project :refer [ProjectName]]
            [fukan.common.typing.malli]))

(Kind Lineage
  "Where a child unit came from: the parent workstream, and the design on its ledger the child was
   forked from — with the baseline a fork written before the Design stage also cited. Read off the
   child's `:fork` entry, which is the only place it is written."
  [:map [:parent WorkstreamId] [:design-seq :int] [:baseline-seq {:optional true} :int]])

(Module record-fork
  "A fork is a CHILD WORKSTREAM, never a second unit on the parent's.

   That is the whole of what keeps the parent standing as it stood. Every reader of a workstream
   takes its governing design, as record-standing's governing-design gives it, so a child unit's
   design on the parent's ledger would become the parent's governing design; on its own ledger it
   is nobody else's. Forking therefore writes only to the child: its goal, and a `:fork` entry
   citing the parent's design by workstream and seq. The parent's ledger and record are untouched.

   The child envisions its own design, as every unit does, laid over the delta of the design it
   was forked from (record-workstream's inherited-delta).

   The citation crosses workstreams, which no other citation does. It resolves against the
   parent's entries, which are immutable, so what it names cannot change under the child."
  {:child [Lineage]}
  (Operation lineage
    "The child's lineage, from its `:fork` entry, or nil for a workstream that was not forked."
    {:signature [:=> [:catn [:w Workstream]] [:maybe Lineage]]})
  (Operation fork!
    "Mint a child workstream from a parent whose governing design stands: append the child's goal
     and its `:fork` entry citing that design. Refuses a parent with no design, a design that does
     not stand and a goal the ledger would not accept; every refusal is decided before the child
     exists. Writes nothing on the parent."
    {:signature [:=> [:catn [:project ProjectName] [:parent WorkstreamId] [:opts :map]] Workstream]
     :delegates [workstream/create! workstream/append-entry!]}))
