(ns canvas.core.rebase
  "Self-spec: `nido.core.rebase` — the rules of a unit's rebase onto a moved main, pure."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Kind RebaseOutcome
  "How one rebase the core ran ended, one of four, each naming the main it was tried onto. :rebased
   says the working copy holds that main with no conflict left, and the commit the arc stood on
   before. :conflicted names the conflicted paths; the arc is back on the commits it had.
   :occupied says somebody is in the session; nothing was moved. :failed says why the rebase could
   not be made, that it could not be told whether somebody is there included; the arc is on the commits it had, or the reason
   says it is not, and :paths names what the rebase conflicts in where that is why."
  [:multi {:dispatch :outcome}
   [:rebased [:map {:closed true} [:outcome [:= :rebased]] [:onto :string] [:from {:optional true} :string]]]
   [:conflicted [:map {:closed true} [:outcome [:= :conflicted]] [:onto :string] [:paths [:vector :string]]]]
   [:occupied [:map {:closed true} [:outcome [:= :occupied]] [:onto :string] [:words :string]]]
   [:failed [:map {:closed true} [:outcome [:= :failed]] [:onto :string] [:words :string]
             [:paths {:optional true} [:vector :string]]]]])

(Module core-rebase
  "Who owes a unit's rebase onto its project's noted main — the core, or an agent it was handed to —
   when the core may try it next, and what each outcome of a try leaves. Pure: core-domain folds
   what these rules answer, core-buffer opens the Job they say is due.

   HIDES how a try that found somebody in the session differs from one that failed, how many
   failures in a row hand the rebase over, and how a newer main starts the count again."
  {:child [RebaseOutcome]}
  (Operation owed-by
    "Who owes the unit's rebase onto the noted main: :core, :agent once it was handed over for that
     main, or nil when none is owed."
    {:signature [:=> [:catn [:unit :map] [:main [:maybe :map]]] [:maybe [:enum :core :agent]]]})
  (Operation due?
    "Whether the core may try the unit's rebase onto the noted main now: the core owes it and no
     wait after an earlier try is still running."
    {:signature [:=> [:catn [:unit :map] [:main [:maybe :map]] [:now :int]] :boolean]
     :delegates [owed-by]})
  (Operation settled
    "The unit after a try of its rebase ended with an outcome at a time."
    {:signature [:=> [:catn [:unit :map] [:outcome RebaseOutcome] [:at :int]] :map]})
  (Operation held-back
    "Since when the core has tried the unit's rebase in vain, and what the newest try said, once
     that is long enough to tell and while the core owes it; else nil."
    {:signature [:=> [:catn [:unit :map] [:main [:maybe :map]] [:now :int]]
                 [:maybe [:map [:since :int] [:words :string]]]]
     :delegates [owed-by]})
  (Operation next-due
    "The next moment a wait after a try ends, which no commit announces, or nil."
    {:signature [:=> [:catn [:states [:map-of :string :map]] [:now :int]] [:maybe :int]]}))
