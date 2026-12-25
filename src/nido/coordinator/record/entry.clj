(ns nido.coordinator.record.entry
  "What a ledger entry says: its content as the core holds it, fetched by seq, and that content
   parsed through the read contract. An entry is never rewritten, so what was read once answers
   every later read of it in this process.

   Every reader of an entry's content goes through here — the ledger's own readings
   (`nido.coordinator.record.workstream`), the generations it is cut into, and the surfaces."
  (:require [clojure.edn :as edn]
            [nido.coordinator.reading.ledger :as ledger]
            [nido.coordinator.report :as report]
            [nido.core.client :as client]
            [nido.platform.core :as core]
            [nido.platform.io :as io]))

(def ^:private texts
  "[nido-root ws-key seq] → that entry's content. Bounded, because a long-lived process reads
   many ledgers: as `io/cache-store` bounds it, at twice `cap`."
  (atom {}))

(def ^:private parsed-cache
  "[nido-root ws-key seq kind] → that entry parsed through the read contract, bounded as `texts`
   is. A failure is never kept."
  (atom {}))

(def ^:private cap 8192)

(defn- text-key [w n] [(str (core/nido-root)) (client/ws-key (:project w) (:id w)) n])

(defn ^{:malli/schema [:=> [:cat :any :int] [:maybe :string]]}
  text
  "The content of the entry at `seq-n` on the workstream record `w` (a record `read-ws` answers),
   as it was written — EDN for a typed kind, markdown for any other — or nil when its ledger holds
   no such entry. A miss asks the core, in one request, for every entry of `w` of the same kind not
   yet read: a reader of one entry is usually folding that kind. (Every entry of the ledger was
   asked for before — 198MB for one review:figures, of which it read a fraction.)"
  [w seq-n]
  (when (some #(= seq-n (:seq %)) (:entries w))
    (or (io/cache-lookup texts (text-key w seq-n))
        (let [kind    (some #(when (= seq-n (:seq %)) (:kind %)) (:entries w))
              missing (vec (remove #(io/cache-lookup texts (text-key w %))
                                   (keep #(when (= kind (:kind %)) (:seq %)) (:entries w))))
              got     (client/value! (client/entry-contents (client/ws-key (:project w) (:id w)) missing)
                                     :entries)]
          (doseq [[n t] got] (io/cache-store texts cap (text-key w n) t))
          (get got seq-n)))))

(defn ^{:malli/schema [:=> [:cat :any [:map-of :int :string]] :nil]}
  prime!
  "Keep `contents` (seq → content), read for the workstream record `w` in some bulk read, as what
   `text` answers for those entries — so a reader folding many ledgers asks the core for them
   once, never ledger by ledger."
  [w contents]
  (doseq [[n t] contents] (io/cache-store texts cap (text-key w n) t))
  nil)

(defn- parsed-row
  "The entry index row `row` of `w` names, parsed and stamped as `parsed` answers it."
  [w {:keys [seq kind at]}]
  (try (let [k (conj (text-key w seq) kind)]
         (some-> (or (io/cache-lookup parsed-cache k)
                     (when-let [t (text w seq)]
                       (io/cache-store parsed-cache cap k (report/parse-event kind (edn/read-string t)))))
                 (assoc :seq seq :at at)))
       (catch Throwable _ nil)))

(defn ^{:malli/schema [:=> [:cat :any :int] [:maybe :map]]}
  parsed
  "The entry at `seq-n` on `w` parsed through the READ contract and stamped with its :seq and :at,
   or nil when it is absent, holds no content, or does not parse — a reader following a citation
   has to be able to find nothing without the caller crashing, and a reader that counts what it
   read against the index (standing's `readable`) has to see a contentless entry as missing."
  [w seq-n]
  (when-let [row (some #(when (= seq-n (:seq %)) %) (:entries w))]
    (parsed-row w row)))

(defn ^{:malli/schema [:=> [:cat :any :keyword] [:sequential :map]]}
  parsed-of
  "Every entry of `kind` on `w` as `parsed` gives it, oldest first, those it gives nil for left out."
  [w kind]
  (into [] (keep #(parsed-row w %))
        (->> (:entries w) (filter #(= kind (:kind %))) (sort-by :seq))))

(defn ^{:malli/schema [:=> [:cat :any :any [:maybe :map]] :Ledger]}
  ledger-of
  "The ledger of workstream `ws-id` of `project`, whose record is `w` (nil when there is no such
   workstream), as a pure reading is handed it: each entry `parsed`, and its `text`, as the reading
   asks for it."
  [project ws-id w]
  ;; by seq, so a reading folding a long ledger looks no entry's row up along it
  (let [rows (delay (into {} (map (juxt :seq identity)) (:entries w)))]
    (-> (ledger/read-by project ws-id (when w (vec (:entries w))) #(some->> (get @rows %) (parsed-row w)))
        (ledger/with-text #(text w %)))))
