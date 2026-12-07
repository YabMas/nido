(ns nido.core.recipe
  "The Recipes and their advance, pure (the factory design, ws-20261205-0d3cbd). A Recipe is a
   versioned stage table the core advances itself from the typed output of the Job that served a
   stage — never a sequence an agent chooses, and never a CLI verb asked what comes next.

   A stage names the JobType that serves it, its mode (who owes it: a :human or :release stage's
   JobType is a :person one, so the person's move is that Job's output), its exits — each a
   predicate over the Job's typed output, written as a map every key of which the output must
   carry with that value (a set: one of its members), the empty map matching any output — and its
   exception transitions on :failed and :aborted. A stage that declares none Holds the UnitOfWork
   for the person, which is also what a cancelled Job and an output no exit matches do.

   A Dispose stage — one served by the :dispose JobType, the conductor's judgement — is answered
   only from a succeeded output naming one of the transitions its Job's input declares; any other
   end of it, failed and aborted included, Holds the UnitOfWork.

   HIDES the Recipes' stage tables, their versions and each stage's mode, and how a terminal Job's
   output selects the next stage.")

(def ^:private arc-v1
  "The recipe arc: intent, survey, design, the design's decision, the build, its review, and the
   person's landing. Its stages and modes are the arc nido's ledger positions described, now
   data the core advances."
  {:name :arc
   :version 1
   :entry :establish-intent
   :stages
   [{:id :establish-intent :job-type :author-intent :mode :authoring
     :exits [{:when {} :to :write-baseline}] :on {}}
    {:id :write-baseline :job-type :survey :mode :authoring
     :exits [{:when {} :to :design}] :on {}}
    {:id :design :job-type :author-design :mode :authoring
     :exits [{:when {} :to :decide-design}] :on {}}
    {:id :decide-design :job-type :design-review :mode :mechanical
     :exits [{:when {:status :cleared} :to :implement}
             {:when {:status :resurvey} :to :write-baseline}
             {:when {:status #{:recut :redesign}} :to :design}]
     :on {}}
    {:id :implement :job-type :implement :mode :working-copy
     :exits [{:when {} :to :review-implementation}] :on {}}
    {:id :review-implementation :job-type :diff-review :mode :mechanical
     :exits [{:when {:status :converged} :to :land}
             {:when {:status :findings} :to :address-findings}]
     :on {}}
    {:id :address-findings :job-type :implement :mode :working-copy
     :exits [{:when {} :to :review-implementation}] :on {}}
    {:id :land :job-type :land :mode :release
     :exits [{:when {:landed true} :to :done}] :on {}}]})

(def ^:private recipes
  {[:arc 1] arc-v1})

(defn ^{:malli/schema [:=> [:cat :keyword :int] :Recipe]}
  recipe
  "The Recipe of a name at a version. Throws for one this core does not hold: a UnitOfWork pinned
   to a version nobody can read is a defect, not a default."
  [name version]
  (or (get recipes [name version])
      (throw (ex-info (str "No Recipe " name " at version " version) {:name name :version version}))))

(defn- matches? [when output]
  (and (map? output)
       (every? (fn [[k v]] (let [o (get output k)] (if (set? v) (contains? v o) (= v o)))) when)))

(defn- held [question] {:advance :held :question question})

(defn- to-stage
  "The answer that takes a UnitOfWork to stage `to` of `recipe` after `job`: :done, or the next
   stage and the one Job it opens, given the Job that served the stage before it."
  [recipe to job]
  (if (= :done to)
    {:advance :done}
    (if-let [s (some #(when (= to (:id %)) %) (:stages recipe))]
      {:advance :next :stage to
       :open [(cond-> {:type (:job-type s) :stage to :input {:after (:id job)}}
                (contains? job :output) (assoc-in [:input :output] (:output job)))]}
      (held (str "The recipe " (:name recipe) " v" (:version recipe) " sends " (:stage job)
                 " to " to ", a stage it does not declare.")))))

(defn ^{:malli/schema [:=> [:cat :Recipe :keyword [:and :Job [:map [:state :TerminalState]]]] :Advance]}
  advance
  "Given a Recipe instance at a stage and the terminal Job that served it: the next stage and the
   Jobs it opens, :held with the question when no declared exit matches, or :done."
  [recipe stage job]
  (let [s     (some #(when (= stage (:id %)) %) (:stages recipe))
        state (:state job)]
    (cond
      (nil? s)
      (held (str "The recipe " (:name recipe) " v" (:version recipe) " has no stage " stage "."))

      (= :dispose (:job-type s))
      (let [t (get-in job [:output :transition])]
        (if (and (= :succeeded state) (some #{t} (get-in job [:input :transitions])))
          (to-stage recipe t job)
          (held (str "The conductor's judgement at " stage " named no transition its input declared"
                     (when (not= :succeeded state) (str " — it ended " (name state)))
                     ": the next move is yours."))))

      (= :succeeded state)
      (if-let [e (some #(when (matches? (:when %) (:output job)) %) (:exits s))]
        (to-stage recipe (:to e) job)
        (held (str "The " stage " stage's " (name (:job-type s)) " Job answered "
                   (pr-str (:output job)) ", which matches none of the exits the recipe declares.")))

      (contains? (:on s) state)
      (to-stage recipe (get (:on s) state) job)

      :else
      (held (str "The " stage " stage's " (name (:job-type s)) " Job ended " (name state)
                 ", and the recipe declares no way on from that: the next move is yours.")))))
