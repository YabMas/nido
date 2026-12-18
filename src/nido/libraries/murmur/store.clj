(ns nido.libraries.murmur.store
  "Materialization kept across restarts.

   HIDES where derived state is kept beyond the engine's memory and how it is brought back. It is
   kept in a per-group store (`nido.libraries.murmur.groups`), never in the log's database: one row
   per group, keyed by its relation and group key and holding the definition key it was computed
   under, written incrementally — what a step repaired, at each `engine/flush!`, and what a key owns,
   when `engine/evict!` lets it go — each state only when it reads back holding every value as the
   engine holds it. A key's base rows are kept with its groups, so it comes back whole.

   A cold start reads back what must be resident from the store's last cut and folds only the log
   after it — as one batch or, under an :admission, step by step, since which keys are read depends
   on the steps; every other key stays in the store until it is faulted in, and a key
   whose stored groups were computed under another definition is recomputed from the log then.

   Rebuilding a running engine onto a changed vocabulary is blue/green: the relations whose hash
   moved, and so everything that reads them, are computed beside the engine from the state it held
   when the rebuild began, while the old relations keep serving; then the new state is stepped over
   whatever the engine applied meanwhile and swapped in at once. Keys away in the store are made
   resident first, since a relation is computed whole from every row it reads. A base relation redefined is
   refused here — the log has to be read again under its new declaration, which is a cold start —
   and so is a vocabulary with another :admission, whose keys' history the running state lacks.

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
   the store until it is faulted in, then the log after the cut folded as one batch, or
   stepped under an :admission (`engine/from-store`). A store whose cut the log does not reach, or holding a relation that must be resident under another
   definition, or any base relation under another, or cut under another :admission or another :ends or :clock of its :residency, is cleared and
   the whole log folded. Answers
   `{:ok engine :from pos}` — `pos` the cut's position, 0 when folded whole — or `{:failed f}`."
  [opts]
  (engine/from-store opts))

(defn- admit-failure
  "Admit the keys `ks` to the engine, whose value was at `pos`: nil, or the Failure admitting them met."
  [engine pos ks]
  (try (engine/admit! engine (vec ks))
       (catch clojure.lang.ExceptionInfo e
         (if-let [rule (:murmur/rule (ex-data e))]
           {:pos pos :rel (:murmur/rel (ex-data e) :rebuild) :rule rule :why (ex-message e)}
           (throw e)))))

(defn ^{:malli/schema [:=> [:cat :any :map] :map]}
  rebuild!
  "Move a running engine onto the checked vocabulary `vocab`, blue/green: every relation whose
   definition hash changed is computed beside the old ones, which keep serving, then caught up and
   swapped in at once. Under an :admission, a base relation nothing read before and one of them
   reads now, whose rows were never held, is read from the log first (`engine/rebuilt`); a key a
   changed relation reads that is not resident is admitted to the engine, and the relations
   computed again. Answers `{:ok {:rebuilt [rel …]}}`, or the failure, leaving the engine on its
   old vocabulary, with the keys admitted on the way still read."
  [engine vocab]
  (loop []
    (let [{old :vocab :keys [policies state] :as v} (engine/value engine)
          changed (filterv #(not= (get-in old [:hashes %]) (get-in vocab [:hashes %])) (:order vocab))
          away (when (seq changed) (seq (:evicted state)))
          r (when-not away (engine/rebuilt vocab policies (assoc state :log (:log engine)) (:hashes old)))
          ;; the keys building needs resident: those away in the store, then those a relation reads
          needed (or away (seq (:admit r)))]
      (cond
        ;; a halted engine admits nothing, so its failure stands
        (and needed (not (:halted state)))
        (if-let [f (admit-failure engine (:pos state) needed)] {:failed f} (recur))
        (:failed r) {:failed (:failed r)}
        :else
        (let [a (engine/adopt! engine {:vocab vocab :state (:ok r) :expect v})]
          (cond
            (= :adopt-conflict (get-in a [:failed :rule])) (recur)
            (:failed a) a
            :else {:ok {:rebuilt changed}}))))))
