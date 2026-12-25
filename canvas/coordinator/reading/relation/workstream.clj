(ns canvas.coordinator.reading.relation.workstream
  "Self-spec: `nido.coordinator.reading.relation.workstream` — one workstream as the relations hold it."
  (:require [canvas.coordinator.reading.entry :as entry]
            [canvas.coordinator.reading.ledger :as ledger :refer [Ledger]]
            [canvas.coordinator.reading.standing :as standing]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Module reading-relation-workstream
  "One workstream as the relations over the core's log hold it, and what they say of it alone: its
   ledger's index, how that ledger closed it, what it was bound to, and the progress of the review its
   claim names.

   HIDES how a workstream's ledger is put together from its rows."
  (Operation only
    "The one row of a read that holds at most one, or nil."
    {:signature [:=> [:catn [:rows [:maybe :map]]] :any]})
  (Operation split-key
    "Stream key `<project>/<ws-id>` as [project ws-id]."
    {:signature [:=> [:catn [:k :string]] [:tuple :keyword :string]]})
  (Operation sibling
    "The stream key of workstream `ws-id` of the project of stream `k`."
    {:signature [:=> [:catn [:k :string] [:ws-id :string]] :string]
     :delegates [split-key]})
  (Operation entry-of
    "The entry index row `row` names, parsed and stamped with its :seq and :at, or nil when it does not
     read."
    {:signature [:=> [:catn [:row :map]] [:maybe :map]]
     :delegates [entry/parsed]})
  (Operation entries-of
    "The entries the index rows of a read name, those that read, oldest first."
    {:signature [:=> [:catn [:rows [:maybe :map]]] [:sequential :map]]
     :delegates [entry-of]})
  (Operation ledger-of
    "The ledger of stream `k` over the index rows a read holds of it, as a pure reading is handed it."
    {:signature [:=> [:catn [:k :string] [:rows [:maybe :map]]] Ledger]
     :delegates [split-key ledger/read-by entry-of ledger/with-text entry/text]}
    (Claim a-ledger-of-rows-is-the-ledger
      "The ledger ledger-of makes of the index rows of a stream is, to every reading, the ledger the work plane hands it: the same index rows in the same order, the same entry of each, stamped alike, the same text, and no entry where one does not read."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation answered
    "What `f` answers, as {:ok it}; {:unreadable why} where it throws that the ledger claims an entry
     that cannot be read, which is what such a ledger says and no failure of the relation. Anything else
     it throws is thrown."
    {:signature [:=> [:catn [:f :any]] :map]}
    (Claim an-unreadable-ledger-is-a-row
      "answered answers as a value, and only so, that a ledger claims an entry that cannot be read: a relation over such a ledger holds a row saying why and stops no other workstream's; any other failure is thrown as it came."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation index-add
    "`:ledger-index`'s add: each entry's index row by its seq, as the ledger holds it — :seq, :kind, :at
     and :ext stamped — with its stream and the digest its content is kept under."
    {:signature [:=> [:catn [:acc :map] [:r :map]] :map]})
  (Operation index-touches
    "`:ledger-index`'s touches: the one row an entry makes."
    {:signature [:=> [:catn [:r :map]] [:sequential :any]]})
  (Operation index-extract
    "`:ledger-index`'s extract."
    {:signature [:=> [:catn [:acc :map] [:reads :any]] [:maybe :map]]})
  (Operation closure-entry?
    "`:closure-entries`: whether an entry says whether the workstream stands settled."
    {:signature [:=> [:catn [:row :map]] :boolean]})
  (Operation closure
    "`:ws-closure`: how the workstream's ledger says it stands settled (`standing/closure`), one row while
     it does."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [standing/closure ledger-of]})
  (Operation fact-order
    "The order the facts of one stream were recorded in."
    {:signature [:=> [:catn [:r :map]] :any]})
  (Operation binding-add
    "`:binding`'s add: the newest binding, handed in the order they were recorded."
    {:signature [:=> [:catn [:gkey [:maybe :map]] [:r :map]] :map]})
  (Operation binding-extract
    "`:binding`'s extract: whether the workstream's project declared :qa when it was last bound, and how
     it lands."
    {:signature [:=> [:catn [:acc [:maybe :map]] [:reads :any]] [:maybe :map]]})
  (Operation progress-add
    "`:loop-progress`'s add: where the stream's newest :progress record is kept."
    {:signature [:=> [:catn [:acc [:maybe :map]] [:r :map]] [:maybe :map]]})
  (Operation progress-extract
    "`:loop-progress`'s extract: the progress that record says."
    {:signature [:=> [:catn [:acc [:maybe :map]] [:reads :any]] [:maybe :map]]
     :delegates [entry/progress]})
  (Operation claim-loop
    "`:claim-loop`: the stream of the loop that holds the workstream's review claim."
    {:signature [:=> [:catn [:gkey :map] [:reads :map]] [:sequential :map]]
     :delegates [only sibling]}))
