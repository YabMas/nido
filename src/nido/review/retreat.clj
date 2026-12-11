;; src/nido/review/retreat.clj
(ns nido.review.retreat
  "How a record round's report of what an amendment GAVE UP is read back.

   The record rounds measured each superseding record against the one it superseded and recorded
   every retreat on the run's report: what it claimed less, with the detail and whether a finding
   asked for it. Those rounds are retired (the Design stage envisions and converges a design on the
   fabric instead), and nothing measures a retreat any more; the reports they wrote are still read
   — by the run renderer and the loop analysis — and this is how a retreat is classed, counted and
   shown there."
  (:require
   [clojure.string :as str]))

(defn- retreat-class
  "Which of four a retreat is: `:relocated`, what it gave up still stands elsewhere in the record;
   `:requested`, a finding asked for it (`:ordered`) and it went no further than the repair named
   (`:past-repair`); `:declared`, the amender said it narrowed and why; or `:unasked`, none of
   these — a weakening, the one a reader acts on."
  [r]
  (cond (:relocated r)   :relocated
        (:declared r)    :declared
        (:past-repair r) :unasked
        (:ordered r)     :requested
        :else            :unasked))

(defn ^{:malli/schema [:=> [:cat [:maybe [:sequential :map]]] [:map-of :keyword :int]]}
  classes
  "How many of `retreats` are of each `retreat-class`, every class present, zero or not."
  [retreats]
  (merge {:unasked 0 :requested 0 :relocated 0 :declared 0}
         (frequencies (map retreat-class retreats))))

(defn ^{:malli/schema [:=> [:cat [:maybe [:sequential :map]]] [:vector :map]]}
  unasked
  "The retreats nothing accounts for (`retreat-class` `:unasked`). The count a headline leads with —
   the others are reported, but a reader looking for an amender that gave ground unasked should
   not have to read past them to learn there was none."
  [retreats]
  (filterv #(= :unasked (retreat-class %)) retreats))

(defn ^{:malli/schema [:=> [:cat [:map-of :keyword :int]] :string]}
  tally
  "`classes` as a headline says it: the unasked as `weakenings`, then each other class with any.
   `weakenings` names the unasked alone because it is the word a reader acts on — read off the
   total, a round whose every retreat was relocated or asked for sent people looking for an
   amender that gave ground."
  [{:keys [unasked requested relocated declared]}]
  (let [n      (or unasked 0)
        others (for [[k label] [[requested "requested"] [relocated "relocated"]
                                [declared (str "narrowing" (when (not= 1 declared) "s") " declared")]]
                     :when (pos? (or k 0))]
                 (str k " " label))]
    (str n " weakening" (when (not= 1 n) "s")
         (when (seq others) (str " (" (str/join ", " others) ")")))))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  edits
  "What changed between runs as one line, kept apart from a run's own weakenings: whose edits, since
   which entry and who judged that one, how many narrowings with those asked for or relocated, the
   subjects given up though readings had confirmed them — a retreat from what a judge could not
   reach, not a correction — and the claims stated more broadly, which round 1 is the first to test.
   `by-hand` is the retired record rounds' by-hand edit, as a report's JSON holds it."
  [{:keys [record-by after run-id retreats widened] n :seq}]
  (let [ids    (fn [xs] (str/join ", " (distinct (keep #(or (:id %) (:claim-id %)) xs))))
        k      (count retreats)
        {:keys [requested relocated]} (classes retreats)
        others (for [[c label] [[requested "requested"] [relocated "relocated"]] :when (pos? c)]
                 (str c " " label))
        held   (filter (comp seq :confirmed) retreats)]
    (str (if (= "hand" (name record-by)) "Person's" (str "Run " record-by "'s"))
         " edits since entry " after " (entry " n "; entry " after " "
         (if run-id (str "judged by " run-id) "judged by no run") "): "
         k " narrowing" (when (not= 1 k) "s")
         (when (seq others) (str " (" (str/join ", " others) ")"))
         (when (seq held) (str " · reach-driven, readings had confirmed: " (ids held)))
         (when (seq widened) (str " · strengthened, for round 1 to test: " (ids widened))))))

(defn ^{:malli/schema [:=> [:cat :map] :string]}
  line
  "One retreat as a line: what, the detail, and its class when it is not unasked."
  [r]
  (str (name (:what r)) " — " (:detail r)
       (case (retreat-class r)
         :requested " [asked for]"
         :relocated " [relocated]"
         :declared  " [declared]"
         (when (:past-repair r) " [past the repair asked for]"))))

