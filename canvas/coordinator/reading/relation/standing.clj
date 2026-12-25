(ns canvas.coordinator.reading.relation.standing
  "Self-spec: `nido.coordinator.reading.relation.standing` — how each design stands, kept by relations."
  (:require [canvas.coordinator.reading.entry :as entry]
            [canvas.coordinator.reading.relation.workstream :as workstream]
            [canvas.coordinator.reading.standing :as standing]
            [canvas.coordinator.report.model :as model]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module reading-relation-standing
  "How each design of a workstream stands, kept by relations: an entry reaches the designs its citations
   concern and no other.

   HIDES what of a ledger places a design, and so which of its designs an entry can move."
  (Operation standing-entry?
    "`:standing-entries`: whether an entry is of a kind a design's standing is read from."
    {:signature [:=> [:catn [:row :map]] :boolean]})
  (Operation mark
    "`:standing-marks`: a standing entry as what it cites (`standing/mark`), with the digest its content is
     kept under."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [standing/mark entry/parsed]})
  (Operation baseline?
    "`:baseline-marks`: whether a mark is a baseline's."
    {:signature [:=> [:catn [:mark :map]] :boolean]})
  (Operation intent?
    "`:intent-marks`: whether a mark is an intent's."
    {:signature [:=> [:catn [:mark :map]] :boolean]})
  (Operation premised?
    "`:premised-designs`: whether a mark is a design's that names the survey it is written over."
    {:signature [:=> [:catn [:mark :map]] :boolean]})
  (Operation chains
    "`:baseline-chains` and `:goal-chains`: each chain of records of one kind that replace one another
     (`standing/chains`)."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [standing/chains]})
  (Operation footings
    "`:design-footing`: of each design in the workstream's current generation, what its standing rests on
     (`standing/footings`). The one of these that reads the whole workstream: a row of it moves only when
     what places that design does."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [standing/footings]})
  (Operation never
    "`:premises-cold` and `:standing-cold`: the tier of a relation whose groups all stay warm."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] :nil]})
  (Operation premises
    "`:design-premises`: the claims a design rests on (`model/premises`), of its content and its survey's,
     so nothing appended later derives them again."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [entry/parsed model/premises]})
  (Operation standing
    "`:standing`: how one design stands (`standing/of-design-on`), over what its footing row holds, the
     chains that row names and the marks about it. No row for a design that does not read."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [workstream/split-key standing/of-design-on workstream/only workstream/entry-of]})
  (Claim standing-rows-say-what-the-reading-says
    "After any commit, the relations of reading-relation-standing hold one standing for each design of a workstream's current generation that reads, and none other, and it is what reading-standing's of-design answers of that design over the workstream's whole ledger."
    {:evidence "test" :kind "guarantee" :source "judged"}))
