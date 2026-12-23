(ns nido.coordinator.view.rebases
  "How a project's units were brought onto its moving main over a window: the conductor turns a moved
   main alone woke, the delay from a main move to the rebase that answered it, and the share of owed
   rebases an agent was needed for. Read from the core's records alone (`record.rebases/walk`), so any
   past window can be read; it writes nothing.

   HIDES how a main move is paired with the rebase that answered it, and how a rebase owed is followed
   to its end.

   A rebase is owed by one unit onto one main, for one move of the project to that main: a main that
   moves away and back is owed anew, and what the unit owed the first time keeps its end. It ends :rebased or :failed by the entry recorded onto
   that main, :overtaken once a newer main is noted first, :dropped when the unit stops owing it some
   other way — it closed — and has no end while it is still owed at the window's end."
  (:require [nido.coordinator.record.rebases :as records]))

(defn- newest
  "What `owed`, the rebases owed by [ws unit main], holds of the newest one under `k`, or nil: its
   end, when it began and whether an agent was handed it."
  [owed k]
  (peek (get owed k)))

(defn- noted
  "`owed` with `f` applied to the newest rebase under `k`, where there is one."
  [owed k f & args]
  (if-let [r (newest owed k)]
    (update owed k #(conj (pop %) (apply f r args)))
    owed))

(defn- owed-now
  "`owed` with a rebase under `k` owed at `at`, by `by`, since its project's main made its `move`th
   move. Owed again within one move, having ended no way but :dropped — its change left the landing
   queue, say — it is the same rebase; after any other end, or a later move, it is a new one."
  [owed k at by move]
  (let [r     (newest owed k)
        same? (and r (= move (:move r)) (contains? #{nil :dropped} (:end r)))]
    (-> (if same? owed (update owed k (fnil conj []) {:at at :move move}))
        (noted k #(cond-> (dissoc % :end) (= :agent by) (assoc :agent? true))))))

(defn- moved
  "`acc` with the newest mains `mains`, {unit commit}, of stream `ws`: :moves holds by [ws unit] the
   main and how many times it has moved."
  [acc ws mains]
  (reduce-kv (fn [a unit main]
               (cond-> a
                 (not= main (get-in a [:moves [ws unit] :main]))
                 (update-in [:moves [ws unit]] (fn [{:keys [n]}] {:main main :n (inc (or n 0))}))))
             acc (or mains {})))

(defn- ended
  "`acc` with rebase `r` of stream `ws` recorded at `at`."
  [{:keys [from] :as acc} ws at {:keys [unit onto how by observed-at]}]
  (let [k [ws unit onto]]
    (cond-> (update acc :owed noted k assoc :end how)
      ;; an agent made it or failed it: it was handed to one, whether or not an owed reading said
      ;; so — history from before the core handed rebases over never did
      (= :agent by)
      (update :owed noted k assoc :agent? true)
      (and (= :rebased how) (>= at from) observed-at)
      (update :delays conj (- at observed-at)))))

(defn- rebases
  "`acc` with what transaction `tx` did to the rebases owed: :owed holds, by [ws unit main], each
   one oldest first, :live what each stream owes now. One counts in the window its owing began
   in, a delay in the window its rebase was recorded in."
  [acc {:keys [ws at recorded handed owed mains]}]
  (let [now  (into {} (for [{:keys [unit onto by]} owed] [[ws unit onto] by]))
        acc  (moved (reduce #(ended %1 ws at %2) acc recorded) ws mains)
        ;; what this stream owed before and owes no more, with no entry saying how it ended
        acc  (reduce (fn [a [_ unit onto :as k]]
                       (let [main (get mains unit)]
                         (cond-> (update-in a [:live ws] disj k)
                           (nil? (:end (newest (:owed a) k)))
                           (update :owed noted k assoc :end (if (and main (not= onto main)) :overtaken :dropped)))))
                     acc
                     (remove #(contains? now %) (get-in acc [:live ws])))]
    (as-> (reduce-kv (fn [a [_ unit :as k] by]
                       (-> a
                           (update-in [:live ws] (fnil conj #{}) k)
                           (update :owed owed-now k at by (get-in a [:moves [ws unit] :n]))))
                     acc now) a
      ;; an agent's Job started as it: handed to one, whether or not an owed reading said so —
      ;; history from before the core handed rebases over never did, and an agent's rebase still
      ;; open, or overtaken, records no entry saying who made it
      (reduce (fn [a {:keys [unit onto]}]
                (update a :owed noted [ws unit onto] assoc :agent? true))
              a handed))))

(defn- turns
  "`acc` with the conductor turns transaction `tx` started."
  [acc tx]
  (reduce #(cond-> (update-in %1 [:turns :all] inc)
             (:moved-main-alone? %2) (update-in [:turns :moved-main-alone] inc))
          acc (:turns tx)))

(defn- quantile
  "The `q` quantile of the sorted vector `xs`, nearest rank; nil of none."
  [xs q]
  (when (seq xs) (nth xs (max 0 (dec (long (Math/ceil (* q (count xs)))))))))

(defn- started
  "The accumulator of the window [from, to) before any transaction."
  [from to]
  {:from from :to to :turns {:all 0 :moved-main-alone 0} :delays [] :owed {} :live {} :moves {}})

(defn- counted
  "`acc` with transaction `tx` counted. What came to be owed before the window is followed into it.
   A transaction with no time is taken to be of the time of the one before it."
  [{:keys [from to last] :as acc} tx]
  (let [at (or (:at tx) last 0)
        tx (assoc tx :at at)]
    (cond-> (-> acc (assoc :last at) (update :since #(or % (when (pos? at) at))))
      (< at to)                    (rebases tx)
      (and (<= from at) (< at to)) (turns tx))))

(defn- answered
  "The figures accumulator `acc` comes to."
  [{:keys [from to since turns delays owed]}]
  (let [owed (filter #(<= from (:at %)) (mapcat val owed))
        n    (fn [k] (count (filter #(= k (:end %)) owed)))
        ans  (filter #(or (:agent? %) (#{:rebased :failed} (:end %))) owed)
        ;; handed to an agent: owed by one at some point — every other rebase was the core's
        ag   (count (filter :agent? owed))
        ds   (vec (sort delays))]
    {:from from :to to :since since :turns turns
     :delay {:rebases (count ds) :median-ms (quantile ds 0.5) :p90-ms (quantile ds 0.9)}
     :owed  {:all (count owed) :rebased (n :rebased) :failed (n :failed) :overtaken (n :overtaken)
             :dropped (n :dropped) :open (n nil) :answered (count ans) :agent ag
             :agent-share (when (seq owed) (double (/ ag (count owed))))}}))

(defn ^{:malli/schema [:=> [:cat :project/id :int :int] :map]} figures
  "`project`'s rebase figures over [from, to), epoch ms:
     :turns  {:all :moved-main-alone} — conductor turns started, and those that heard nothing but
             what a moved main caused
     :delay  {:rebases :median-ms :p90-ms} — over the rebases recorded, from the move that named
             their main to their entry
     :owed   {:all :rebased :failed :overtaken :dropped :open :answered :agent :agent-share} — the
             rebases that came to be owed, how they stood at the window's end, :answered those
             rebased, failed or handed over, :agent the ones of them handed to an agent, and
             :agent-share that share of all of them
     :since  when the first commit read was made: what lies before it is in no figure
   Read on the JVM, as the records are."
  [project from to]
  (assoc (answered (records/walk project counted (started from to))) :project (name project)))
