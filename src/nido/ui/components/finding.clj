(ns nido.ui.components.finding
  "What a findings round still owes, as the person works through it: one row per finding that is not
   done, each with the button that marks it done and the question that button asks first.

   HIDES how a finding is laid out and in which order, and how the question is asked. The field and the request a row uses are its
   caller's router's, so the catalog draws the rows posting nowhere."
  (:require [nido.libraries.ui.action :as action]
            [nido.ui.components.control :as c]))

(def ^:private severity-words
  "What each severity reads as, the most pressing first."
  [[:blocker "blocker"] [:tweak "tweak"] [:nice-to-have "nice to have"]])

(defn ^{:malli/schema [:=> [:cat :map :string fn?] :any]}
  open-findings
  "The findings of `round` still open, `items`, the most pressing first, or nil when none is.
   `router`, given an item's id, answers {:by the signal its field is typed into, :done the
   expression that marks it done}. `asking` is the signal naming the one finding, by its :by, that
   asks whether it is done; `Mark as done` only sets it, and the question's answer clears it.
   The question stands under the row, so a double click on the button meets no answer to it, and
   both signals are the page's, so a redraw keeps them."
  [{:keys [round items]} asking router]
  (when (seq items)
    (let [rank  (into {} (map-indexed (fn [i [k _]] [k i])) severity-words)
          words (into {} severity-words)]
      [:section.findings {:data-signals__ifmissing (action/signals {asking ""})}
       [:h2 (str "Open findings (" (count items) ")")]
       [:p.meta (str "Findings round " round ". The work goes on once none is left open.")]
       (for [{:keys [id summary severity area]} (sort-by #(rank (:severity %) 9) items)
             :let [{:keys [by done]} (router id)
                   as    (action/js-string by)
                   asks  (str "$" asking " === " as)
                   close (str "$" asking " = ''")]]
         [:div.finding
          [:p.finding-says summary]
          [:p.meta (str (words severity) (when area (str " · " area)))]
          [:div.finding-acts
           (c/text-input {"data-bind" by :aria-label (str "What fixed it: " summary)
                          :placeholder "What fixed it: a PR or commit (optional)"})
           (c/button {"data-show" (str "!(" asks ")") "data-on:click" (str "$" asking " = " as)
                      :aria-label (str "Mark as done: " summary)}
                     "Mark as done")]
          [:div.finding-ask {"data-show" asks}
           [:p "Is it done? A finding marked as done can't be reopened."]
           [:div.finding-answers
            (c/button {:emphasis :primary "data-on:click" (str close "; " done)
                       :aria-label (str "Yes, it's done: " summary)}
                      "Yes, it's done")
            (c/button {"data-on:click" close :aria-label (str "Keep it open: " summary)} "Keep it open")]]])])))
