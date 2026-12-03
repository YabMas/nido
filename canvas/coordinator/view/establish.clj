(ns canvas.coordinator.view.establish
  "Self-spec: `nido.coordinator.view.establish` — the Establish tab's reading, read-only."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]
            [canvas.platform.project :refer [ProjectName]]))

(Module view-establish
  "Each Establish workstream of a project as the Establish tab shows it: its candidate pattern,
   its state — :stress-testing, :establish-proposed, :invalidated, :established or
   :closed-unconcluded — the pending
   proposal the person owes a decision on, and the concluded outcome. Pure read model — NO WRITES.

   HIDES how the rows are gathered from the project's workstreams. It reads state through
   record-establish's establish-position and the outcome through its readings, never deriving
   either itself."
  (Operation establishes
    "Every Establish workstream of `project`, open ones first, newest first within each."
    {:signature [:=> [:catn [:project ProjectName]] [:vector :map]]}))
