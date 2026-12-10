(ns nido.libraries.murmur.trace
  "Traces and explanation.

   HIDES what a derived group's trace records and how staleness and explanation are read from it.
   A trace is kept per group, not per row:

       {:reads {[rel by values] position} :def hash :changed-at p :verified-at p}

   — the position at which each input slice the group's derivation read last moved, the
   definition hash it was computed under, the position its output last changed and the position
   it was last checked. A group is stale exactly when a slice it read has moved past the position
   its trace holds, or its relation's hash is no longer the one it was computed under. A slice
   withheld from a cold group has no position in its trace, so its moving can never make the group
   stale.

   Explain answers why a row holds by re-running its group's derivation over the slices the
   engine hands it now, and returning the rows of each slice it read.")

(def Failure
  "Why a workflow over the log failed: the position, the relation, the rule broken and why."
  [:map {:closed true} [:pos :int] [:rel :keyword] [:rule :keyword] [:why :string]])

(def ExplainResult
  "What explaining a derived row answers: the rows of each input slice its group's derivation
   read; that no row holds at the key; or the failure re-running the group met."
  [:or [:map {:closed true} [:ok :map]]
   [:map {:closed true} [:absent :any]]
   [:map {:closed true} [:failed Failure]]])

(defn ^{:malli/schema [:=> [:cat :map :string :int [:maybe :map] :boolean] :map]}
  record
  "The trace of a group just computed at position `pos` under the definition hash `def-hash`,
   having read the slices `reads` (slice to the position it last moved at). `prior` is the
   group's previous trace, or nil; `changed?` says whether its output differs from the output
   `prior` was recorded for — when it does not, changed-at stays where it was."
  [reads def-hash pos prior changed?]
  {:reads reads
   :def def-hash
   :changed-at (if (or changed? (nil? prior)) pos (:changed-at prior))
   :verified-at pos})

(defn ^{:malli/schema [:=> [:cat [:maybe :map] :map :string] :boolean]}
  stale?
  "Whether a group whose trace is `trace` must be computed again, given the position each slice
   last moved at (`moved`, slice to position) and its relation's current definition hash. A group
   with no trace is stale."
  [trace moved def-hash]
  (boolean
   (or (nil? trace)
       (not= def-hash (:def trace))
       (some (fn [[slice p]] (< p (get moved slice 0))) (:reads trace)))))

(defn ^{:malli/schema [:=> [:cat :any :keyword :any] ExplainResult]}
  explain
  "Why the derived row at row key `k` of `rel` holds: the rows of each input slice its group's
   derivation read, and of its tier under :murmur/tier — every slice its trace records — at the
   engine's position, re-running that one group with its reads recorded.
   Answers that no row holds at the key, or the failure re-running the group met."
  [engine rel k]
  (let [{:keys [pin locate rerun]} (:explain engine)
        v (pin)
        found (locate v rel k)]
    (cond
      (:failed found) found
      (:absent found) found
      :else
      (let [{:keys [gkey row] k :key} found
            read (atom {})
            run (rerun v rel gkey (fn [read-name rows] (swap! read assoc read-name rows) rows))]
        (cond
          (:failed run) run
          (not= row (get (:ok run) k))
          {:failed {:pos (:pos run) :rel rel :rule :explain-diverged
                    :why (str "re-running " rel "'s group " (pr-str gkey) " does not reproduce the row at " (pr-str k))}}
          :else {:ok @read})))))
