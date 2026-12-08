(ns nido.libraries.murmur.zset
  "Keyed deltas.

   HIDES the arithmetic of deltas keyed by row key. A delta maps each row key whose row changed to
   one entry comparing the row it held before with the row it holds after — `{:op :added :after
   row}`, `{:op :removed :before row}` or `{:op :changed :change [before after]}` — so a changed
   value at a key is one entry and a key that ends where it started has none. Netting a
   transaction applies its changes in order to the rows their keys held before it and compares the
   two endpoints; cancellation (an assert then a retract of a key that held nothing) is a
   consequence of that comparison, not a rule of its own.")

(def Change
  "One change to a base relation, tagged by :op: an :assert carries the row it asserts at its key,
   a :retract only the relation and the key."
  [:multi {:dispatch :op}
   [:assert [:map {:closed true} [:op [:= :assert]] [:rel :keyword] [:key :any] [:row :map]]]
   [:retract [:map {:closed true} [:op [:= :retract]] [:rel :keyword] [:key :any]]]])

(def DeltaEntry
  "What one row key's row did in a step, comparing its row before with its row after."
  [:multi {:dispatch :op}
   [:added [:map {:closed true} [:op [:= :added]] [:after :map]]]
   [:removed [:map {:closed true} [:op [:= :removed]] [:before :map]]]
   [:changed [:and [:map {:closed true} [:op [:= :changed]] [:change [:tuple :map :map]]]
              [:fn {:error/message "a changed entry's before and after rows differ"}
               (fn [{[before after] :change}] (not= before after))]]]])

(def Delta
  "A net delta of one relation: row key to the entry of the one key whose row changed."
  [:map-of :any DeltaEntry])

(def Vocabulary
  "A checked vocabulary: the declaration's relations, each relation's height and every relation's
   definition hash. Only murmur-vocab's `vocabulary` produces one."
  [:map [:relations [:map-of :keyword :map]] [:heights [:map-of :keyword :int]]
   [:hashes [:map-of :keyword :string]]])

(defn- entry
  "The entry comparing a key's row `before` with its row `after` (either nil when the key held no
   row), or nil when they are the same."
  [before after]
  (cond
    (= before after) nil
    (nil? before)    {:op :added :after after}
    (nil? after)     {:op :removed :before before}
    :else            {:op :changed :change [before after]}))

(defn ^{:malli/schema [:=> [:cat Vocabulary [:map-of :keyword [:map-of :any :map]] [:sequential Change]]
                        [:map-of :keyword Delta]]}
  net
  "A transaction's changes applied in order to the rows their keys held before it — `before` maps
   each relation to its rows by key — answering per relation an entry for each key whose row
   before differs from its row after. An assert sets its key's row; a retract removes it. A
   relation none of whose keys ends changed is absent from the answer."
  [_vocab before changes]
  (let [after (reduce (fn [acc {:keys [op rel key row]}]
                        (assoc-in acc [rel key] (when (= op :assert) row)))
                      {} changes)]
    (reduce-kv (fn [out rel by-key]
                 (let [d (reduce-kv (fn [d k row]
                                      (if-let [e (entry (get-in before [rel k]) row)]
                                        (assoc d k e)
                                        d))
                                    {} by-key)]
                   (cond-> out (seq d) (assoc rel d))))
               {} after)))

(defn ^{:malli/schema [:=> [:cat [:map-of :any :map] [:map-of :any :map]] Delta]}
  diff
  "The delta that takes the rows `old` to the rows `new`, both row key to row."
  [old new]
  (let [d (reduce-kv (fn [d k row]
                       (if-let [e (entry (get old k) row)] (assoc d k e) d))
                     {} new)]
    (reduce-kv (fn [d k row]
                 (if (contains? new k) d (assoc d k {:op :removed :before row})))
               d old)))

(defn ^{:malli/schema [:=> [:cat [:map-of :any :map] Delta] [:map-of :any :map]]}
  apply-delta
  "The rows `rows` with the delta `delta` applied: each key's row set to the row its entry holds
   after, or removed."
  [rows delta]
  (reduce-kv (fn [rows k {:keys [op after change]}]
               (case op
                 :added   (assoc rows k after)
                 :removed (dissoc rows k)
                 :changed (assoc rows k (second change))))
             rows delta))
