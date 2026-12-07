(ns nido.review.posing
  "A stand-in for a design run's posing judge (`nido.review.record/pose-the-rest`) in tests: it
   reads the questions its prompt shows and poses each in the words it was shown, or in the words a
   test hands it for an id — so a fixture whose questions reached the stop unposed is still asked,
   in words the test knows."
  (:require [cheshire.core :as json]
            [clojure.string :as str]))

(defn shown
  "The questions a posing prompt shows, in order, as [{:id :text :context}]."
  [prompt]
  (let [lines (some-> (second (str/split (str prompt) #"THE QUESTIONS:\n" 2)) str/split-lines)]
    (reduce (fn [acc line]
              (if-let [[_ id text] (re-matches #"^  (\S+): (.*)$" line)]
                (conj acc {:id id :text text})
                (if-let [[_ c] (re-matches #"^      context: (.*)$" line)]
                  (if (seq acc) (assoc-in acc [(dec (count acc)) :context] c) acc)
                  acc)))
            [] lines)))

(defn answer
  "The posing judge's answer to round `r`: each question shown posed as `restated` (id -> the
   question's parts, {:text :context? :options?}, options as the judge writes them) has it, else in
   the words it was shown; the summary `summary` where the prompt asks for one restated."
  ([r] (answer r {}))
  ([r restated] (answer r restated "What the design commits to."))
  ([r restated summary]
   {:ok (json/generate-string
         {:questions (mapv (fn [{:keys [id text context]}]
                             (merge {:id id :text text :context (or context "") :options []}
                                    (get restated id)))
                           (shown (:prompt r)))
          :summary   (if (str/includes? (str (:prompt r)) "restate it under") summary "")})}))

(defn posing
  "`stub`, a `run-round!` stand-in, with every posing round answered by `answer` over `restated`."
  ([stub] (posing stub {}))
  ([stub restated]
   (fn [r] (if (= :pose-questions (:kind r)) (answer r restated) (stub r)))))
