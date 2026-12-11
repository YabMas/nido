(ns nido.review.slice
  "INTERIM: a drain slice's review against its recipe — a stand-in until drains move to fukan's
   generic claim over design elements (Claim<T>), when a slice's recipe becomes claims on its held
   sites and this namespace is to be removed.

   A slice writes no design of its own, so its yardstick is its drain's recipe at the version it
   runs under, over the sites of its plan it still holds (`drain/sites-held`): the recipe's steps,
   ready gates and standing orders, verbatim (`yardstick`). The implementation review runs that
   yardstick as standing checks beside the fabric's agenda (`checks`): each item is judged over the
   slice's working copy, an item that fails goes to the review's fixer, and the review is not clear
   until every item holds. Nothing outside this namespace and the review verb's slice branch reads
   a recipe."
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [nido.coordinator.record.drain :as drain]
            [nido.coordinator.record.workstream :as ws]
            [nido.review.launch :as launch]))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] [:maybe :map]]}
  yardstick
  "A drain slice's yardstick: the recipe version it runs under and the plan it was started from —
   the recipe's steps, ready gates and standing orders as its `:items`, verbatim, and the sites of
   the plan the slice still holds (`drain/sites-held`) as its `:shape` — carrying `{:recipe {:seq
   v}}`. nil for a workstream that is no slice, or a slice whose recipe version or plan cannot be
   read.

   The recipe's text is verbatim, so a gate reading \"every site in the plan\" still says so; the
   shape is what narrows it, naming the sites the coordinator took off the slice as none of its.
   Judged against the whole plan, a slice whose site was carved out could never pass, and nothing
   but a new recipe version — which lapses an autonomous drain's autonomy — would free it."
  [project ws-id]
  ;; An unreadable ledger reads as no slice.
  (let [w (try (ws/read-ws project ws-id) (catch Exception _ nil))]
    (when (and w (drain/slice? w))
      (let [d    (drain/drain-of w)
            v    (drain/slice-version w)
            r    (some->> v (ws/entry-at-seq project d) :recipe)
            n    (:plan (drain/slice-birth w))
            plan (some->> n (ws/entry-at-seq project d))]
        (when (and r plan)
          (let [held (drain/sites-held (ws/read-ws project d) ws-id plan)
                off  (remove (set held) (:sites plan))]
            {:shape  (str "Slice " ws-id " of drain " d " applies recipe version " v
                          " to the sites of its plan (entry " n " on the drain): "
                          (str/join ", " held)
                          ". It applies the recipe to those sites and no others, and writes no"
                          " design of its own: a site the recipe does not cover is a misfit for"
                          " the drain's coordinator, not something to resolve here."
                          (when (seq off)
                            (str " The drain's coordinator took " (str/join ", " off)
                                 " off this slice as residue — carved from its misfit or left"
                                 " at its clearance — so " (if (next off) "they are" "it is")
                                 " not of its plan here: a step, ready gate or standing order"
                                 " that speaks of every site in the plan asks nothing of "
                                 (if (next off) "them" "it") " on this slice.")))
             :items  (vec (concat (map #(str "Step: " %) (:steps r))
                                  (map #(str "Ready gate: " %) (:ready-gates r))
                                  (map #(str "Standing order: " %) (:standing-orders r))))
             :recipe {:seq v}}))))))

(def ^:private answer-schema
  {:type "object" :additionalProperties false :required ["verdicts"]
   :properties {:verdicts {:type "array"
                           :items {:type "object" :additionalProperties false
                                   :required ["item" "verdict" "reason"]
                                   :properties {:item    {:type "string"}
                                                :verdict {:type "string" :enum ["holds" "fails"]}
                                                :reason  {:type "string"}}}}}})

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  prompt
  "What the judge is asked of yardstick `y`: whether each of its items holds over the slice."
  [y]
  (str "You judge a drain slice against its recipe, in this working copy. You may not edit anything.\n\n"
       (:shape y) "\n\n"
       "For each item below, read the code of the slice's sites and answer whether it holds there:\n"
       "`holds`, or `fails` saying where. Answer each item exactly as given.\n\n"
       (str/join "\n" (map #(str "- " %) (:items y))) "\n"))

(defn ^{:malli/schema [:=> [:cat :map] [:vector :map]]}
  judge!
  "Ask the judge whether each item of yardstick `(:yardstick ctx)` holds in `(:worktree ctx)`:
   `[{:id item :holds? bool :reason}]`, an item it did not answer reading as failing, unanswered.
   Its prompt, schema, answer and launch are kept under `(:dir ctx)`."
  [{:keys [worktree dir budget reviewer yardstick]}]
  (fs/create-dirs dir)
  (let [stamp (str (System/currentTimeMillis) "-" (subs (str (random-uuid)) 0 6))
        f     #(str (fs/path dir (str "recipe-" stamp %)))]
    (spit (f "-schema.json") (json/generate-string answer-schema))
    (spit (f "-prompt.txt") (prompt yardstick))
    (let [r (launch/run-reviewer! (cond-> {:cwd worktree :prompt (prompt yardstick) :schema-path (f "-schema.json")
                                           :out-path (f "-out.json") :log-path (f ".log") :budget (or budget "30m")}
                                    reviewer (assoc :reviewer reviewer)
                                    launch/*loop-launch* (assoc :loop-launch (assoc launch/*loop-launch* :role :review-judge))))]
      (spit (f "-launch.edn") (pr-str (select-keys r [:exit :timed-out :unavailable :judged-by :why :usage]))))
    (let [answers (when (fs/exists? (f "-out.json"))
                    (into {} (map (juxt :item identity)) (:verdicts (json/parse-string (slurp (f "-out.json")) true))))]
      (vec (for [item (:items yardstick) :let [a (get answers item)]]
             {:id item :holds? (= "holds" (:verdict a))
              :reason (or (:reason a) "the judge gave no answer for this item")})))))

(defn ^{:malli/schema [:=> [:cat :project/id :workstream/id] [:maybe :map]]}
  checks
  "The standing checks a review of slice `ws-id` runs — `{:yardstick y :check (fn [ctx] results)}`,
   the function judging `y`'s items (`judge!`) — or nil for a workstream that is no slice, or one
   whose yardstick cannot be read."
  [project ws-id]
  (when-let [y (yardstick project ws-id)]
    {:yardstick y
     :check     (fn [ctx] (judge! (assoc ctx :yardstick y)))}))
