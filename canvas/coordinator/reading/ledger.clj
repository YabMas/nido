(ns canvas.coordinator.reading.ledger
  "Self-spec: `nido.coordinator.reading.ledger` — the ledger a reading is handed, cut by generation."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.typing.malli]))

(Kind Ledger
  "A workstream's ledger as a reading is handed it: whose it is, its index rows — nil when there is
   no such workstream — and the entries the reading weighs, each parsed and stamped: by kind, or,
   under :read, by a function that answers the one at a seq — with, under :text, a function that
   answers an entry's words, where a reading shows them."
  [:map [:project :any] [:id :any]
        [:entries [:maybe [:sequential :map]]]
        [:parsed [:map-of :keyword [:sequential :map]]]
        [:read {:optional true} :any]
        [:text {:optional true} :any]])

(Module reading-ledger
  "What a reading is handed of a workstream, and the one place that ledger is cut into the
   generations of its design. It fetches nothing: the work plane's readers and the core's
   derivation each build the value from what they hold.

   HIDES how `:generation` entries partition a ledger: an entry other than an intent, a baseline, a
   baseline's review or a retraction of one of these belongs to the generation the newest
   `:generation` entry at or before it opened, and a ledger holding none is wholly its first; those
   four belong to none and are in every span; and which design of a generation's span governs its
   plan."
  {:child [Ledger]}
  (Operation handed
    "The ledger of a workstream from its index rows and its parsed entries by kind, an entry that
     does not read left out so a reading counting it against the rows sees it missing."
    {:signature [:=> [:catn [:project :any] [:ws-id :any] [:rows [:maybe [:sequential :map]]]
                        [:parsed [:map-of :keyword [:sequential :map]]]] Ledger]})
  (Operation read-by
    "The ledger of a workstream from its index rows and a function that answers the parsed entry at a
     seq, or nil when it does not read: every kind is handed, and an entry read only when asked for."
    {:signature [:=> [:catn [:project :any] [:ws-id :any] [:rows [:maybe [:sequential :map]]] [:read :any]]
                 Ledger]
     :delegates [handed]})
  (Operation with-text
    "The ledger with a function that answers an entry's words by seq, for a reading that shows them."
    {:signature [:=> [:catn [:ledger Ledger] [:text :any]] Ledger]})
  (Operation text-at
    "The words of the entry at a seq; refuses a ledger nobody handed any."
    {:signature [:=> [:catn [:ledger Ledger] [:seq-n :any]] [:maybe :string]]})
  (Operation of-kind
    "The entries of a kind the ledger was handed, oldest first; refuses a kind nobody handed it, so
     a caller that forgot one is told rather than answered from an emptier ledger."
    {:signature [:=> [:catn [:ledger Ledger] [:kind :keyword]] [:sequential :map]]}
    (Claim a-reading-refuses-what-it-was-not-handed
      "of-kind throws, naming the kind, when a ledger was handed no entries of that kind to look among, so a caller that forgot to fetch one never gets an answer read off an emptier ledger; a test asserts it."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation entry-at
    "The entry of a kind at a seq, or nil when it does not read or is not there."
    {:signature [:=> [:catn [:ledger Ledger] [:kind :keyword] [:seq-n :any]] [:maybe :map]]
     :delegates [of-kind]})
  (Operation cited
    "The entry at a seq whatever its kind, or nil — what a citation resolves to."
    {:signature [:=> [:catn [:ledger Ledger] [:seq-n :any]] [:maybe :map]]
     :delegates [entry-at]})
  (Operation newest
    "The newest entry of a kind, or nil when there is none or the newest does not read — never an
     older one in its place."
    {:signature [:=> [:catn [:ledger Ledger] [:kind :keyword]] [:maybe :map]]
     :delegates [entry-at]})
  (Operation newest-where
    "The newest entry of a kind that reads and satisfies a predicate, or nil: read newest first, and
     none past the one answered."
    {:signature [:=> [:catn [:ledger Ledger] [:kind :keyword] [:pred :any]] [:maybe :map]]
     :delegates [of-kind]})
  (Operation newest-record
    "The index row of the newest entry that records the work rather than a status decision, or nil."
    {:signature [:=> [:catn [:w :any]] [:maybe :map]]})
  (Operation generation-of
    "The generation number the entry at `seq` belongs to, or nil for a kind that belongs to none."
    {:signature [:=> [:catn [:entries [:sequential :map]] [:seq :int]] [:maybe :int]]})
  (Operation current
    "The number of the current generation: 1 until a `:generation` entry opens another."
    {:signature [:=> [:catn [:entries [:sequential :map]]] :int]})
  (Operation current-span
    "The index rows of the current generation, with every entry that belongs to no generation."
    {:signature [:=> [:catn [:entries [:sequential :map]]] [:sequential :map]]
     :delegates [current]})
  (Operation opened-by
    "The `:generation` row that opened the current generation, or nil for the first."
    {:signature [:=> [:catn [:entries [:sequential :map]]] [:maybe :map]]})
  (Operation current-design
    "The seq of the current span's design whose plan governs the workstream: the one its
     `:between-phases` close names, else the one the span's newest phase gate is under while no
     design follows that gate, else the span's newest design — or nil when the span holds none."
    {:signature [:=> [:catn [:ledger Ledger]] [:maybe :int]]
     :delegates [current-span entry-at]})
  (Operation closed-design
    "The seq of the design that governed the generation the `:generation` entry at `seq` closes, or
     nil when it held none."
    {:signature [:=> [:catn [:entries [:sequential :map]] [:seq :int]] [:maybe :int]]}))
