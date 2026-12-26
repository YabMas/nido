(ns nido.core.rebase
  "The rules of a unit's rebase onto a moved main: who owes it, when the core may try it, and what
   each end of a try leaves. Pure.

   HIDES how a try that found somebody in the session differs from one that failed, how many
   failures in a row hand the rebase over, and how a newer main starts the count again.

   A unit carries :base, the commit it was last brought onto, and, once the core tried a rebase of
   it, :rebase — the tries onto one main:
     {:onto     the main they were onto
      :failures how many in a row failed
      :retry-at epoch ms before which the core does not try again, absent when nothing is waited for
      :paths [..], what a try onto it that could not be put back conflicts in
      :handed-over {:paths [..]}, {:words str} or both, once the rebase is an agent's
      :held     {:since epoch ms :words str}, from the first try that did not bring the unit on, until
                the rebase is made or handed over: since when, and what the newest try said}
   What it holds of another main than the one owed now says nothing: a newer main starts over — but
   for :held, since a unit may be kept off main after main.
   `nido.core.domain` folds what these rules answer and `nido.core.buffer` opens the Job they say is
   due."
  (:require [clojure.string :as str]
            [nido.core.policy :as policy]))

(def ^{:malli/schema [:vector :any]} RebaseOutcome
  "How one rebase the core ran ended, one of four, each naming the main it was tried onto. :rebased
   says the working copy holds that main with no conflict left, and the commit the arc stood on
   before. :conflicted names the conflicted paths; the arc is back on the commits it had. :occupied
   says somebody is in the session; nothing was moved. :failed says why the rebase could not be
   made, that it could not be told whether somebody is there included; the arc is on the commits it had, or the reason says it is
   not, and :paths names what the rebase conflicts in where that is why."
  [:multi {:dispatch :outcome}
   [:rebased [:map {:closed true} [:outcome [:= :rebased]] [:onto :string] [:from {:optional true} :string]]]
   [:conflicted [:map {:closed true} [:outcome [:= :conflicted]] [:onto :string] [:paths [:vector :string]]]]
   [:occupied [:map {:closed true} [:outcome [:= :occupied]] [:onto :string] [:words :string]]]
   [:failed [:map {:closed true} [:outcome [:= :failed]] [:onto :string] [:words :string]
             [:paths {:optional true} [:vector :string]]]]])

(defn- tries
  "What `unit` holds of its tries onto commit `onto`, or nil when its last were onto another."
  [unit onto]
  (let [r (:rebase unit)]
    (when (= onto (:onto r)) r)))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :map]] [:maybe [:enum :core :agent]]]} owed-by
  "Who owes the rebase of `unit` onto `main`, its project's noted one ({:commit}): :core, :agent
   once it was handed over for that main, or nil when none is owed — no main noted, the unit on it
   already, or an agent's failed rebase recorded onto it."
  [unit {:keys [commit]}]
  (cond
    (or (nil? commit) (= commit (:base unit)) (= commit (:rebase-failed unit))) nil
    (:handed-over (tries unit commit)) :agent
    :else :core))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :map] :int] :boolean]} due?
  "Whether the core may try the rebase of `unit` onto `main` at `now`: the core owes it, and no wait
   after an earlier try onto that main still runs."
  [unit main now]
  (boolean (and (= :core (owed-by unit main))
                (not (some-> (:retry-at (tries unit (:commit main))) (> now))))))

(defn ^{:malli/schema [:=> [:cat :map :RebaseOutcome :int] :map]} settled
  "`unit` after a try of its rebase ended with `outcome` at `at`: :rebased makes the commit its base;
   :conflicted hands the rebase over with its paths; :failed waits longer with each in a row, and
   at the policy's cap hands it over with its words and the paths its tries named; :occupied waits the recheck time and counts
   as no failure, and breaks no row of them. :held is kept as the ns says."
  [unit {:keys [outcome onto paths words]} at]
  (let [{:keys [failures] known :paths :or {failures 0}} (tries unit onto)
        ;; a conflict a try could not put back is still named when a later one hands the rebase
        ;; over for another reason, or for none [handed-over-names-the-conflict]
        paths (or (not-empty (vec paths)) known)
        tried (cond-> {:onto onto :failures failures} paths (assoc :paths paths))
        words (if (str/blank? words) "no reason was given" words)
        held  {:since (get-in unit [:rebase :held :since] at) :words words}]
    (case outcome
      :rebased    (-> unit (assoc :base onto) (dissoc :rebase))
      :conflicted (assoc unit :rebase (assoc tried :handed-over {:paths (vec paths)}))
      :occupied   (assoc unit :rebase (assoc tried :retry-at (+ at (policy/of [:rebase :occupied-recheck-ms]))
                                                      :held held))
      :failed     (let [n (inc failures)]
                    (assoc unit :rebase
                           (cond-> (assoc tried :failures n)
                             (>= n (policy/of [:rebase :max-failures]))
                             (assoc :handed-over (cond-> {:words words}
                                                   paths (assoc :paths paths)))
                             (< n (policy/of [:rebase :max-failures]))
                             (assoc :retry-at (+ at (policy/backoff-ms (policy/of [:rebase :backoff]) n))
                                    :held held)))))))

(defn ^{:malli/schema [:=> [:cat :map [:maybe :map] :int] [:maybe [:map [:since :int] [:words :string]]]]} held-back
  "Since when the core has tried in vain to bring `unit` onto `main` or one before it, and what the
   newest try said, {:since :words}, once that is as long as the policy's [:rebase :held-told-ms] at
   `now` and while the core still owes it; else nil. A newer main starts the row of failures over, so
   without it one that never reaches the cap would be told to nobody."
  [unit main now]
  (when-let [{:keys [since] :as held} (get-in unit [:rebase :held])]
    (when (and (= :core (owed-by unit main)) (>= (- now since) (policy/of [:rebase :held-told-ms])))
      held)))

(defn ^{:malli/schema [:=> [:cat [:map-of :string :map] :int] [:maybe :int]]} next-due
  "The next moment after `now` a wait among the open units of `states` ({ws state}) ends and its
   rebase may be tried again, which no commit announces, or nil when none is waited for."
  [states now]
  (->> (for [st (vals states)
             u  (vals (:units st))
             :let [main (get-in st [:mains (:project u)])
                   at   (:retry-at (tries u (:commit main)))]
             :when (and at (= :open (:status u)) (> at now) (= :core (owed-by u main)))]
         at)
       (reduce (fn [a b] (if a (min a b) b)) nil)))
