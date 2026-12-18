(ns nido.libraries.murmur.store
  "Materialization kept across restarts.

   HIDES where derived state is kept beyond the engine's memory and how it is brought back. It is
   kept in a per-group store (`nido.libraries.murmur.groups`), never in the log's database: one row
   per group, keyed by its relation and group key and holding the definition key it was computed
   under, written incrementally — what a step repaired, at each `engine/flush!`, and what a key owns,
   when `engine/evict!` lets it go — each state only when it reads back holding every value as the
   engine holds it. A key's base rows are kept with its groups, so it comes back whole.

   A cold start reads back what must be resident from the store's last cut and folds only the log
   after it, as one batch; every other key stays in the store until it is faulted in, and a key
   whose stored groups were computed under another definition is recomputed from the log then.

   Rebuilding a running engine onto a changed vocabulary is blue/green: the relations whose hash
   moved, and so everything that reads them, are computed beside the engine from the state it held
   when the rebuild began, while the old relations keep serving; then the new state is stepped over
   whatever the engine applied meanwhile and swapped in at once. Keys away in the store are made
   resident first, since a relation is computed whole from every row it reads. A base relation redefined is
   refused here — the log has to be read again under its new declaration, which is a cold start.

   The policies themselves — :eager, :lazy with its eviction, :none — are the engine's to honour;
   they are declared apart from the vocabulary and no part of any hash."
  (:require [nido.libraries.murmur.engine :as engine]
            [nido.libraries.murmur.groups :as groups]))

(defn- printed [x] (groups/printed x))

(defn- same-representation? [x y] (groups/same-representation? x y))

(defn- reads-back? [x s] (groups/reads-back? x s))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  cold-start
  "An engine over `(:log opts)` for the checked vocabulary `(:vocab opts)` under `(:policies
   opts)`, keeping its derived state in the per-group store `(:store opts)` (`groups/open-store`): from
   the store's last cut, every group that must be resident read back and every other key's left in
   the store until it is faulted in, then the log after the cut folded as one batch
   (`engine/from-store`). A store holding a relation that must be resident under another
   definition, or any base relation under another, or cut under another :admission, is cleared and
   the whole log folded. Answers
   `{:ok engine :from pos}` — `pos` the cut's position, 0 when folded whole — or `{:failed f}`."
  [opts]
  (engine/from-store opts))

(defn ^{:malli/schema [:=> [:cat :any :map] :map]}
  rebuild!
  "Move a running engine onto the checked vocabulary `vocab`, blue/green: every relation whose
   definition hash changed is computed beside the old ones, which keep serving, then caught up and
   swapped in at once. Answers `{:ok {:rebuilt [rel …]}}`, or the failure, leaving the engine as
   it was."
  [engine vocab]
  (loop []
    (let [v (engine/value engine)
          changes #(vec (filter (fn [rel] (not= (get-in % [:vocab :hashes rel]) (get-in vocab [:hashes rel]))) (:order vocab)))
          v (if (and (seq (changes v)) (seq (get-in v [:state :evicted])))
              (do (engine/admit! engine (vec (get-in v [:state :evicted]))) (engine/value engine))
              v)
          {old :vocab :keys [policies state]} v
          changed (changes v)
          r (engine/rebuilt vocab policies state (:hashes old))]
      (cond
        ;; a sweep came between making the keys resident and reading the engine's value
        (= :evicted-keys (get-in r [:failed :rule])) (recur)
        (:failed r) r
        :else
        (let [a (engine/adopt! engine {:vocab vocab :state (:ok r) :expect v})]
          (cond
            (= :adopt-conflict (get-in a [:failed :rule])) (recur)
            (:failed a) a
            :else {:ok {:rebuilt changed}}))))))
