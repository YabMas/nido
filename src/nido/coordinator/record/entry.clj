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

(defn- fetch
  "seq → content of the entries `seqs` of `w`, asked of the core in one request."
  [w seqs]
  (client/value! (client/entry-contents (client/ws-key (:project w) (:id w)) seqs) :entries))

(defn ^{:malli/schema [:=> [:cat :any :int] [:maybe :string]]}
  text
  "The content of the entry at `seq-n` on the workstream record `w` (a record `read-ws` answers),
   as it was written — EDN for a typed kind, markdown for any other — or nil when its ledger holds
   no such entry. A miss asks the core, in one request, for every entry of `w` of the same kind not
   yet read: a reader of one entry is usually folding that kind. (Every entry of the ledger was
   asked for before — 198MB for one review:figures, of which it read a fraction.) The core answers
   that request whole or not at all, so where it gives nothing for this entry, this one is asked for
   alone: another entry whose content is lost never makes it read as lost too."
  [w seq-n]
  (when (some #(= seq-n (:seq %)) (:entries w))
    (or (io/cache-lookup texts (text-key w seq-n))
        (let [kind    (some #(when (= seq-n (:seq %)) (:kind %)) (:entries w))
              missing (vec (remove #(io/cache-lookup texts (text-key w %))
                                   (keep #(when (= kind (:kind %)) (:seq %)) (:entries w))))
              bulk    (when (next missing) (try (fetch w missing) (catch Exception _ nil)))
              got     (if (get bulk seq-n)
                        bulk
                        ;; a core restart was waited out by the request before, where there was one
                        (binding [client/*restart-wait-ms* (when-not (next missing) client/*restart-wait-ms*)]
                          (merge bulk (fetch w [seq-n]))))]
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

(def ^:dynamic *deciding*
  "Bound true while what a ledger already says decides whether to append to it: an entry read
   meanwhile whose content could not be read is refused, as `every-of` refuses it, rather than read
   as absent. It holds for what is read before the binding ends, not for a lazy value it answers.
   The checks an append makes once it is decided run with it false again."
  false)

(defn- text-or-refuse
  "The content of the entry the index row names on `w`; throws, naming the entry, where it could not
   be read."
  [w {:keys [seq kind]}]
  (let [[t cause] (try [(text w seq) nil] (catch Throwable e [nil e]))]
    (or t
        (throw (ex-info (str "Entry " seq " of " (:id w) ", a " kind ", could not be read, so whether it already"
                             " says what is to be recorded is not known; nothing was appended")
                        {:reason :entry-unread :project (:project w) :ws-id (:id w) :seq seq :kind kind}
                        cause)))))

(defn- parsed-row
  "The entry index row `row` of `w` names, parsed and stamped as `parsed` answers it — refused,
   while `*deciding*`, where its content could not be read."
  [w {:keys [seq kind at] :as row}]
  (let [k (conj (text-key w seq) kind)]
    (some-> (or (io/cache-lookup parsed-cache k)
                ;; the content is read once, so what is refused and what is parsed are one reading
                (when-let [t (if *deciding*
                               (text-or-refuse w row)
                               (try (text w seq) (catch Throwable _ nil)))]
                  (try (io/cache-store parsed-cache cap k (report/parse-event kind (edn/read-string t)))
                       (catch Throwable _ nil))))
            (assoc :seq seq :at at))))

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

(defn ^{:malli/schema [:=> [:cat :any :keyword] [:sequential :map]]}
  every-of
  "Every entry of `kind` on `w` as `parsed-of` gives them, for a writer that appends only what is not
   there yet: throws, naming the entry, where the content of one could not be read, since one unread
   is not one that says something else. One whose content was read and does not parse is left out."
  [w kind]
  (doseq [row (:entries w) :when (= kind (:kind row))]
    (text-or-refuse w row))
  (parsed-of w kind))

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
