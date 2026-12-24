(ns nido.coordinator.reading.ledger
  "A workstream's ledger as a reading is handed it — its index rows and the entries the reading
   weighs, already parsed — and that ledger cut into the generations of its design.

   A reading fetches nothing: whoever asks one hands it this value, and the core's derivation
   hands it the same value built from relations. It holds the entries either by kind, already
   parsed (`handed`), or by a function that answers the entry at a seq (`read-by`), for a reading
   that follows citations or wants one entry of a kind that holds many. `of-kind` refuses a kind
   nobody handed, so a caller that forgot one is told, and never reads a ledger that merely looks
   empty.

   A :generation entry opens a generation: every entry from it to the next one belongs to it, and
   a ledger holding none is wholly its first. Intents, baselines, their reviews and the retractions
   of these belong to none and are read in every generation — a re-cut changes the design, never
   what the arc is for or the status quo it was surveyed against, so a new generation re-enters at
   the design round with the workstream's intent and baseline.

   The one place a ledger is cut by generation: `nido.coordinator.record.generation` answers the
   work plane's readers from here.")

;; ── the ledger a reading is handed ───────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :any :any [:maybe [:sequential :map]] [:map-of :keyword [:sequential :map]]] :Ledger]}
  handed
  "The ledger of workstream `ws-id` of `project`: its index `rows`, nil when there is no such
   workstream, and `parsed`, by kind, every entry of that kind that reads, oldest first, each
   parsed through the read contract and stamped with its :seq and :at. An entry that does not read
   is left out, so a reading counting them against the rows sees it missing."
  [project ws-id rows parsed]
  {:project project :id ws-id :entries rows :parsed parsed})

(defn ^{:malli/schema [:=> [:cat :any :any [:maybe [:sequential :map]] :any] :Ledger]}
  read-by
  "The ledger of workstream `ws-id` of `project` over its index `rows`, nil when there is no such
   workstream, whose entries `read` answers: seq → the entry there, parsed through the read contract
   and stamped with its :seq and :at, or nil when it does not read. Every kind is handed, and an
   entry is read only when a reading asks for it."
  [project ws-id rows read]
  (assoc (handed project ws-id rows {}) :read read))

(defn ^{:malli/schema [:=> [:cat :Ledger :any] :Ledger]}
  with-text
  "`ledger`, handed the words of its entries too: `text` answers the content of the entry at a seq as
   it was written, or nil when there is none — for a reading that shows an entry that is no record, or
   that no longer parses."
  [ledger text]
  (assoc ledger :text text))

(defn ^{:malli/schema [:=> [:cat :Ledger :any] [:maybe :string]]}
  text-at
  "The content of the entry at `seq-n` as it was written, or nil when there is none. Throws, :reason
   :text-not-handed, when the ledger was handed no text (`with-text`)."
  [ledger seq-n]
  (if-let [text (:text ledger)]
    (text seq-n)
    (throw (ex-info (str "a reading asked for the words of entry " seq-n " of " (:id ledger)
                         ", which its caller did not hand it")
                    {:reason :text-not-handed :seq seq-n :ws-id (:id ledger)}))))

(defn- row-at [entries n]
  (some #(when (= n (:seq %)) %) entries))

(defn ^{:malli/schema [:=> [:cat :Ledger :keyword] [:sequential :map]]}
  of-kind
  "The entries of `kind` the ledger was handed, oldest first. Throws, :reason :kind-not-handed,
   when it was handed none of that kind to look among — which is not the same as there being none."
  [ledger kind]
  (or (get (:parsed ledger) kind)
      (when-let [read (:read ledger)]
        (into [] (keep #(read (:seq %)))
              (->> (:entries ledger) (filter #(= kind (:kind %))) (sort-by :seq))))
      (throw (ex-info (str "a reading asked for the " kind " entries of " (:id ledger)
                           ", which its caller did not hand it")
                      {:reason :kind-not-handed :kind kind :ws-id (:id ledger)}))))

(defn ^{:malli/schema [:=> [:cat :Ledger :keyword :any] [:maybe :map]]}
  entry-at
  "The entry of `kind` at `seq-n`, or nil when it does not read or the ledger holds none there."
  [ledger kind seq-n]
  (if (and (:read ledger) (not (contains? (:parsed ledger) kind)))
    (when (= kind (:kind (row-at (:entries ledger) seq-n)))
      ((:read ledger) seq-n))
    (some #(when (= seq-n (:seq %)) %) (of-kind ledger kind))))

(defn ^{:malli/schema [:=> [:cat :Ledger :any] [:maybe :map]]}
  cited
  "The entry at `seq-n`, whatever its kind, or nil when it does not read or the ledger holds none
   there — what a citation resolves to."
  [ledger seq-n]
  (when-let [row (row-at (:entries ledger) seq-n)]
    (entry-at ledger (:kind row) seq-n)))

(defn ^{:malli/schema [:=> [:cat :Ledger :keyword] [:maybe :map]]}
  newest
  "The newest entry of `kind`, or nil when the ledger holds none or the newest does not read —
   never an older one in its place."
  [ledger kind]
  (when-let [row (->> (:entries ledger) (filter #(= kind (:kind %))) (sort-by :seq) last)]
    (entry-at ledger kind (:seq row))))

(defn ^{:malli/schema [:=> [:cat :Ledger :keyword :any] [:maybe :map]]}
  newest-where
  "The newest entry of `kind` that reads and satisfies `pred`, or nil when none does: what the last
   of `of-kind`'s entries satisfying it would be, an entry that does not read passed over there as
   here. Entries are read newest first and none past the one answered, so a reading wanting one
   entry of a kind that holds many does not read them all. Throws as `of-kind` does."
  [ledger kind pred]
  (if-let [read (when-not (get (:parsed ledger) kind) (:read ledger))]
    (some (fn [{n :seq}] (when-let [e (read n)] (when (pred e) e)))
          (->> (:entries ledger) (filter #(= kind (:kind %))) (sort-by :seq) reverse))
    (last (filter pred (of-kind ledger kind)))))

(def status-kinds
  "Entry kinds that record a decision about a workstream's status — settled, reopened, put at a
   stage, findings resolved, born a one-off, the pipeline activated, a Notion status seen, a
   conductor's answer to a hand-back, a unit brought onto a moved main or failing to be — rather
   than a record of the work. They are the ledger's copy of what used to be overwritten in place.

   Kept apart because the work's own records are what everything asking `what happened last`
   means: a close appended after a completed implementation must not become the answer to
   `how did the merge run end`."
  #{:closed :reopened :stage-set :findings-resolved :scratch :activated :deactivated :paused :resumed :notion-status
    :conduct-decision :drain :slice :rebased :rebase-failed})

(defn ^{:malli/schema [:=> [:cat :any] [:maybe :map]]}
  newest-record
  "The index row of the newest entry that records the work rather than its status, or nil."
  [w]
  (last (remove #(status-kinds (:kind %)) (:entries w))))

;; ── generations ──────────────────────────────────────────────────────────────

(def ^:private spanless-kinds
  "Kinds that belong to no generation."
  #{:intent :baseline :baseline-review})

(defn- spanless?
  "Whether the index row belongs to no generation: an intent, a baseline, a baseline's review, or
   a retraction of one of these — read off the target its row mirrors."
  [entries row]
  (or (contains? spanless-kinds (:kind row))
      (and (= :retraction (:kind row))
           (contains? spanless-kinds (:kind (row-at entries (:retracts row)))))))

(defn- openings
  "The seqs of the :generation rows, oldest first."
  [entries]
  (->> entries (filter #(= :generation (:kind %))) (map :seq) sort vec))

(defn- generation-at
  "The generation an entry at `n` would belong to if it belonged to one."
  [entries n]
  (inc (count (filter #(<= % n) (openings entries)))))

(defn ^{:malli/schema [:=> [:cat [:sequential :map] :int] [:maybe :int]]}
  generation-of
  "The generation the entry at `seq` belongs to — 1 on a ledger with no :generation entry, and for
   a :generation entry the one it opens — or nil for an intent, a baseline, a baseline review or a
   retraction of one of these, and for a seq the ledger does not hold."
  [entries seq]
  (when-let [row (row-at entries seq)]
    (when-not (spanless? entries row)
      (generation-at entries seq))))

(defn ^{:malli/schema [:=> [:cat [:sequential :map]] :int]}
  current
  "The number of the current generation: 1 until a :generation entry opens another."
  [entries]
  (inc (count (openings entries))))

(defn- span-of
  "The index rows of generation `g`, with every entry that belongs to no generation.

   One pass over `entries`: generation `g` is the seqs from its opening (none for the first) up to
   but excluding the next opening, so membership is a bounds check rather than `generation-at` per
   row — which, rescanning the ledger for each row, made a ledger of n entries cost n² and held the
   coordinator for seconds on ledgers of thousands of entries."
  [entries g]
  (let [ops     (openings entries)
        kind-of (into {} (map (juxt :seq :kind)) entries)
        exists? (<= 1 g (inc (count ops)))
        lo      (when (>= g 2) (nth ops (- g 2) nil))
        hi      (nth ops (dec g) nil)
        in-g?   (fn [n] (and exists? (or (nil? lo) (>= n lo)) (or (nil? hi) (< n hi))))
        free?   (fn [row] (or (contains? spanless-kinds (:kind row))
                              (and (= :retraction (:kind row))
                                   (contains? spanless-kinds (kind-of (:retracts row))))))]
    (filterv #(or (free? %) (in-g? (:seq %))) entries)))

(defn ^{:malli/schema [:=> [:cat [:sequential :map]] [:sequential :map]]}
  current-span
  "The index rows of the current generation, with every entry that belongs to no generation."
  [entries]
  (span-of entries (current entries)))

(defn ^{:malli/schema [:=> [:cat [:sequential :map]] [:maybe :map]]}
  opened-by
  "The :generation row that opened the current generation, or nil for the first."
  [entries]
  (when-let [n (last (openings entries))]
    (row-at entries n)))

(defn- governing
  "The seq of the design whose plan governs over `rows`: the newest phase gate's design while no
   design follows the gate, else the newest design — or nil when the rows hold none."
  [rows]
  (let [gate   (->> rows (filter #(= :phase-gate (:kind %))) (sort-by :seq) last)
        newest (->> rows (filter #(= :design (:kind %))) (map :seq) (reduce max 0))]
    (cond (and gate (> (:seq gate) newest)) (:under gate)
          (pos? newest)                     newest)))

(defn- paused-on
  "The design a :between-phases close names, when the ledger's newest status row is that close."
  [ledger]
  (let [newest (last (filter #(#{:closed :reopened :phase-gate} (:kind %)) (:entries ledger)))]
    (when (= :closed (:kind newest))
      (let [close (entry-at ledger :closed (:seq newest))]
        (when (= :between-phases (:outcome close))
          (get-in close [:design :seq]))))))

(defn ^{:malli/schema [:=> [:cat :Ledger] [:maybe :int]]}
  current-design
  "The seq of the current span's design whose plan governs the workstream: the one its
   :between-phases close names, else the one the span's newest phase gate is under while no design
   follows that gate, else the span's newest design — or nil when the span holds none. Weighs the
   :closed entries."
  [ledger]
  (or (paused-on ledger) (governing (current-span (:entries ledger)))))

(defn ^{:malli/schema [:=> [:cat [:sequential :map] :int] [:maybe :int]]}
  closed-design
  "The seq of the design that governed the generation the :generation entry at `seq` closes, read
   over that generation's span as current-design reads the current one — or nil when it held none.
   A generation is opened only while the workstream is not paused between phases, so no close is
   read."
  [entries seq]
  (when (= :generation (:kind (row-at entries seq)))
    (governing (span-of entries (dec (generation-at entries seq))))))
