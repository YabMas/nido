(ns canvas.coordinator.reading.recovery
  "Self-spec: `nido.coordinator.reading.recovery` — which failed session starts are settled, owed and held, as a pure
   reading."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.typing.malli]))

(Module reading-recovery
  "What the clutch's recoveries say of the session starts that failed: which are settled, which are owed
   a recovery still, and which are held until the clutch runs other code. It is handed the recovery
   runs, what people decided about them, what a split kept, the failures kept and the release that
   runs, and fetches none of them."
  (Operation recovery?
    "Whether the payload a run was fired with is a recovery's."
    {:signature [:=> [:catn [:payload :any]] :boolean]})
  (Operation said
    "What one recovery says of the failures: those named on it, those its records settled, and whether
     they end closed."
    {:signature [:=> [:catn [:payload [:maybe :map]] [:records [:sequential :map]]] :map]})
  (Operation recoveries
    "Every recovery among the runs handed in, oldest first, each with the failures it named and settled
     and its records by kind; and what a split kept, as one closed recovery with no runs."
    {:signature [:=> [:catn [:held :map]] [:vector :map]]
     :delegates [recovery? said]})
  (Operation discharged-ids
    "The ids of every failure settled: restored or withdrawn by a recovery, or named by one that closed."
    {:signature [:=> [:catn [:recoveries [:vector :map]]] [:set :string]]})
  (Operation own-start?
    "Whether a kept failure is the start of a recovery Run from before runs."
    {:signature [:=> [:catn [:f :map]] :boolean]})
  (Operation owed
    "Which kept failures are still owed a recovery: not settled, and no recovery's own start."
    {:signature [:=> [:catn [:failures [:sequential :map]] [:recoveries [:vector :map]]] [:vector :map]]
     :delegates [discharged-ids own-start?]})
  (Operation release-source
    "The source a release name was built from: the commit its name ends in, or the whole name when it
     carries none."
    {:signature [:=> [:catn [:release [:maybe :string]]] [:maybe :string]]})
  (Operation phoned
    "The failures the :session-phoned-home records given name, each with the source of the release it is
     named under."
    {:signature [:=> [:catn [:records [:sequential :map]]] [:set [:tuple :string [:maybe :string]]]]
     :delegates [release-source]})
  (Operation held
    "Which failures are held under the release the clutch runs: those a recovery phoned home under a
     release built from the same source; none when no release runs."
    {:signature [:=> [:catn [:recoveries [:sequential :map]] [:ids [:sequential :string]] [:release [:maybe :string]]]
                 [:set :string]]
     :delegates [phoned release-source]})
  (Operation held-start?
    "Whether a session of a project has a failed start that is owed a recovery and held."
    {:signature [:=> [:catn [:kept :map] [:project :string] [:session :string]] :boolean]
     :delegates [owed held]}
    (Claim a-settled-failure-holds-no-start
      "held-start? answers for a session only over its failures still owed a recovery: a failure a recovery settled holds no start, though a :session-phoned-home names it under the source of the release the clutch runs."
      {:evidence "test" :kind "guarantee" :source "judged"})))
