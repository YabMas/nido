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
   whatever the engine applied meanwhile and swapped in at once. Keys away in the store stay away:
   what a relation computed whole reads of them is read from the store. A base relation redefined is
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
   stepped under an :admission (`engine/from-store`). A derived relation redefined since the cut is
   computed over what the cut restores, not folded from the log. A store whose cut the log does not
   reach, or holding any base relation under another definition, or cut under another :admission or
   another :ends or :clock of its :residency, is cleared and the whole log folded — as is one where a
   redefined relation that must stay resident newly reads a base relation no key owns, whose rows the
   cut does not hold. Answers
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

(defn- built-beside
  "What the engine's state now is under `vocab` (`engine/rebuilt`), computed beside the engine:
   `{:v v :r r}`, `v` the engine value it was built from. What it reads of keys away is the store as
   `v` left it (the store's :snapshot, taken with `v` under the engine's lock), since the engine steps and
   evicts over the store meanwhile: rows of a later position would be counted again when the
   adopted state catches up over it."
  [engine vocab]
  (let [[{old :vocab :keys [policies state] :as v} away]
        (locking (:lock engine)
          (let [v (engine/value engine)]
            [v (when (and (:store engine) (seq (get-in v [:state :evicted])))
                 ((:snapshot (:store engine))))]))]
    (try
      {:v v :r (engine/rebuilt vocab policies (cond-> (assoc state :log (:log engine)) away (assoc :store away))
                               (:hashes old))}
      (finally (some-> away groups/close-store!)))))

(defn ^{:malli/schema [:=> [:cat :any :map] :map]}
  rebuild!
  "Move a running engine onto the checked vocabulary `vocab`, blue/green: every relation whose
   definition hash changed is computed beside the old ones, which keep serving, then caught up and
   swapped in at once. Under an :admission, a base relation nothing read before and one of them
   reads now, whose rows were never held, is read from the log first (`engine/rebuilt`); a key a
   changed relation reads that is not read yet is admitted to the engine, and the relations
   computed again. Keys away in the engine's store stay away: what a changed relation reads of
   them is read from the store as it was then (`built-beside`), and a changed relation whose groups leave with their owner has
   its away owners recomputed when each comes back (`engine/rebuilt`). Answers `{:ok {:rebuilt [rel …]}}`, or the failure, leaving the engine on its
   old vocabulary, with the keys admitted on the way still read."
  [engine vocab]
  ;; a restart's pending rebuild first: what is rebuilt here is built from the engine's settled state
  (or (some->> (engine/settle! engine) (hash-map :failed))
  (loop []
    (let [{{old :vocab :keys [state] :as v} :v r :r} (built-beside engine vocab)
          changed (filterv #(not= (get-in old [:hashes %]) (get-in vocab [:hashes %])) (:order vocab))
          ;; the keys building needs resident: those a relation reads that are not read yet
          needed (seq (:admit r))]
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
            :else {:ok {:rebuilt changed}})))))))
