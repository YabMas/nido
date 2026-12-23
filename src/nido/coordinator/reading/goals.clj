(ns nido.coordinator.reading.goals
  "Which goal a record serves, read off the citations of the ledger it is handed: the goals it
   rests on, the one root that makes it a unit's, and how far the amendment of a goal has got.

   Citation facts, over a ledger's index rows and the entries it is handed a reading of, and nothing
   about what to do with them. The append checks (`nido.coordinator.record.workstream`) and the
   position (`nido.coordinator.reading.pipeline`) ask the same walk, so a record the boundary
   admits and the arc places cannot be read as belonging to two units."
  (:require
   [nido.coordinator.reading.ledger :as ledger]))

(def rests-on
  "Entry kind → the citations a record of that kind RESTS on, as paths into it.

   A baseline's goal; a design's baseline and goal; and the subject of every
   record that judges a rung of the arc. A :review names its design only where
   it carries one.

   Not every citation. :supersedes names what a record REPLACES, and a baseline
   written because the goal moved supersedes one whose ground moved with it —
   walking that edge would refuse the one append the amendment exists to make.
   The trail's facts — :implementation-completed, :pr-opened, :merged — record
   that something happened rather than that something holds, so they are absent."
  {:baseline        [[:intent :seq]]
   :design          [[:baseline :seq] [:intent :seq]]
   :baseline-review [[:baseline-seq]]
   :design-decision [[:design-seq]]
   :design-verdict  [[:design-seq]]
   :design-approved [[:design :seq]]
   :review          [[:design :seq]]
   :design-cleared  [[:design :seq]]})

(defn ^{:malli/schema [:=> [:cat :Ledger :keyword [:maybe :map]] [:set :int]]}
  goals-reached
  "Every goal — an :intent, and only an :intent — that `record`, of
   `kind`, rests on through `rests-on`, however many citations away.

   Follows the kind of the entry each citation resolves to, so a design reached
   from an approval is walked as a design. A dangling or unreadable entry reaches
   nothing, which `cites!` has already refused on the edges it checks."
  [ledger kind record]
  (loop [todo  (vec (keep #(get-in record %) (rests-on kind)))
         seen  #{}
         goals #{}]
    (if-let [n (peek todo)]
      (let [todo (pop todo)
            k    (->> (:entries ledger) (filter #(= n (:seq %))) first :kind)]
        (cond
          (contains? seen n)       (recur todo seen goals)
          (= :intent k)            (recur todo (conj seen n) (conj goals n))
          :else
          (recur (into todo (keep #(get-in (ledger/cited ledger n) %) (rests-on k)))
                 (conj seen n) goals)))
      goals)))

(defn- supersessions
  "Each :intent :seq that supersedes another → the :seq it supersedes."
  [ledger]
  (into {} (keep #(when-let [n (get-in (ledger/cited ledger (:seq %)) [:supersedes :seq])]
                    [(:seq %) n]))
        (filter #(= :intent (:kind %)) (:entries ledger))))

(defn ^{:malli/schema [:=> [:cat :Ledger :int] :int]}
  live-tip
  "The live goal of the chain `goal-seq` is on — forward along :supersedes until nothing
   replaces it. Every link was refused unless its target was live, so the chain has one tip;
   `seen` bounds a cycle only a hand-written ledger could hold."
  [ledger goal-seq]
  (let [by-old (into {} (map (fn [[new old]] [old new])) (supersessions ledger))]
    (loop [n goal-seq seen #{}]
      (let [nxt (by-old n)]
        (if (or (nil? nxt) (seen nxt)) n (recur nxt (conj seen n)))))))

(def stands-on
  "Which citation on each kind reaches the record it stands on.

   A record belongs to the unit its citations reach, so this is the whole of the
   walk's knowledge about shape. A kind absent here reaches nothing, and every
   absent kind roots nowhere — a `:triage`, a `:note`, a `:blocker`, a
   `:review-analysis`. They are the WORKSTREAM's rather than any unit's, and
   inventing a root for them would put records in units their authors never
   placed them in.

   THE LANDINGS ARE ABSENT TOO, by a different route to the same answer. A
   `:pr-opened` and a `:merged` NAME the design whose work they carry and stand
   on none of it: `/land` collapses a reviewed stack into a SINGLE PR, so one
   landing may carry work from several units, and a citation that names is not
   one that rests. Walking it here would seat a landing in whichever unit its
   citation happened to reach while the arc reports it as the workstream's — one
   record with two owners. `rests-on` draws the same line between naming and
   resting for the same two kinds."
  {:intent          [[:supersedes :seq]]
   :baseline        [[:intent :seq] [:supersedes :seq]]
   :design          [[:baseline :seq] [:intent :seq] [:supersedes :seq]]
   :baseline-review [[:baseline-seq]]
   :design-decision [[:design-seq]]
   :design-verdict  [[:design-seq]]
   :design-approved [[:design :seq]]
   :design-cleared  [[:design :seq]]
   :implementation-completed [[:design :seq]]
   :review          [[:design :seq]]})

(defn ^{:malli/schema [:=> [:cat :Ledger [:maybe :map] :keyword [:? :any]] [:set :int]]}
  roots-of
  "Every root this record reaches, as a set. A root is a goal citing no other —
   an :intent that supersedes nothing. `#{}` means the record reaches none.

   The same ONE kind a baseline's and a design's :intent may cite, and the two
   sets have to stay equal. A goal kind the citation admits and this walk does
   not root would make every arc written from it rootless; one this walk roots
   and the citation refuses could never be reached at all.

   ONE WALK WITH THREE ANSWERS — one root, several, or none — rather than a
   rule beside the closure that could disagree with it about the same record.
   ONE is a unit. NONE and SEVERAL are the workstream's: a triage report, a
   note, a blocker, a landing that names a design without standing on it, or a
   record descending from one written before the contract. `check-one-root!`
   is what confines several to that last route.

   Each ledger entry is walked once per `memo`: a design cites its survey and
   supersedes the design before it, which does the same, so the citations share
   most of their paths and an unshared walk re-reads each one once per path
   reaching it — seconds per call on a workstream with a few dozen rounds. The
   memo holds entry seq → roots for ONE snapshot `ledger`; a caller asking several
   questions of the same `ledger` passes one memo to all of them. An entry reached
   again while its own walk is in progress is a citation cycle and reaches
   nothing through that path."
  ([ledger record kind] (roots-of ledger record kind (volatile! {})))
  ([ledger record kind memo]
   (let [by-seq (into {} (map (juxt :seq identity)) (:entries ledger))]
     (letfn [(step [k rec]
               (if (nil? rec)
                 #{}
                 (let [targets (keep #(get-in rec %) (get stands-on k))]
                   (if (and (= :intent k) (empty? targets))
                     ;; A goal citing nothing IS a root, and :intent is the only
                     ;; kind that can be one.
                     #{(:seq rec)}
                     (into #{} (mapcat at) targets)))))
             (at [n]
               (let [known (get @memo n ::unwalked)]
                 (cond
                   (= ::walking known)   #{}
                   (not= ::unwalked known) known
                   :else
                   (if-let [e (by-seq n)]
                     (do (vswap! memo assoc n ::walking)
                         (let [r (step (:kind e) (ledger/cited ledger n))]
                           (vswap! memo assoc n r)
                           r))
                     #{}))))]
       (step kind record)))))

(defn ^{:malli/schema [:=> [:cat :Ledger :int [:? :any]] [:set :int]]}
  roots-at
  "Every root the entry at `seq-n` reaches — `#{}` when no entry is there. `memo`
   as `roots-of` takes it, shared by a caller asking of several entries of one `ledger`."
  ([ledger seq-n] (roots-at ledger seq-n (volatile! {})))
  ([ledger seq-n memo]
   (if-let [e (->> (:entries ledger) (filter #(= seq-n (:seq %))) first)]
     (let [known (get @memo seq-n)]
       (if (set? known)
         known
         (let [r (roots-of ledger (ledger/cited ledger seq-n) (:kind e) memo)]
           (vswap! memo assoc seq-n r)
           r)))
     #{})))

(defn ^{:malli/schema [:=> [:cat :Ledger :int] [:maybe :map]]}
  amendment
  "How far the amendment of the goal at `goal-seq` has got, or nil when there is none to read:
   `{:goal <the live goal> :replaces <the goal it supersedes>
     :baseline <seq>? :baseline-stale? <bool> :design <seq>? :design-stale? <bool>}`.

   `goal-seq` may name any intent on the amended chain — the goal a record still stands on, or
   the live one — and the answer is about that chain's unit alone, so a workstream holding several
   units is told about THIS amendment. :baseline and :design are the unit's newest of each kind,
   stale while it still reaches a goal the amendment replaced. nil when the goal was never
   amended, or nothing in the unit was ever built on a goal the amendment replaced: then there is
   nothing to redo, only the ordinary arc.

   Citation facts, and nothing about what to do with them — which stages they leave owed, and
   whether a replacement has been judged, are the arc's to say. A replacement counts by the goal
   it cites: the ledger does not require it to :supersedes what it replaces, so this does not ask."
  [ledger goal-seq]
  (let [supers   (supersessions ledger)
        goal     (live-tip ledger goal-seq)
        replaced (loop [n (supers goal) acc #{}]
                   (if (or (nil? n) (acc n)) acc (recur (supers n) (conj acc n))))]
    (when (seq replaced)
      (let [memo    (volatile! {})
            root    (roots-at ledger goal memo)
            in-unit (fn [kind]
                      (filterv #(= root (roots-at ledger (:seq %) memo))
                               (filter #(= kind (:kind %))
                                       (if (= :design kind)
                                         (ledger/current-span (:entries ledger))
                                         (:entries ledger)))))
            stale?  (fn [kind n] (boolean (some replaced (goals-reached ledger kind (ledger/cited ledger n)))))
            bls     (in-unit :baseline)
            dss     (in-unit :design)]
        (when (or (some #(stale? :baseline (:seq %)) bls)
                  (some #(stale? :design (:seq %)) dss))
          (let [b  (:seq (peek bls))
                d  (:seq (peek dss))
                bs (and b (stale? :baseline b))
                ds (and d (stale? :design d))]
            (cond-> {:goal goal :replaces (supers goal)
                     :baseline-stale? (boolean bs) :design-stale? (boolean ds)}
              b (assoc :baseline b)
              d (assoc :design d))))))))
