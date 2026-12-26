(ns nido.ui.components.notice
  "What the dashboard says that asks no move on any workstream: over the page a person is on, of
   something they did there, and among Operations' cards, of something nido could not do itself.

   HIDES the words and the look. A notice over a page covers a corner and takes no focus: the page
   under it still works, and a control of its own puts it away. One among the cards is a card. It
   reads nothing and keeps no state: where it is drawn, when it is seen and what putting it away does
   are the caller's."
  (:require [nido.ui.components.control :as c]))

(defn ^{:malli/schema [:=> [:cat [:maybe :string] :string] :any]}
  refused-act
  "That what was just pressed did nothing, since this browser holds no key of the dashboard's:
   `command` is the one whose printed address hands it over, run on the machine the clutch runs on;
   nil in a preview, which no key makes act. `dismiss` is the Datastar expression that puts it away."
  [command dismiss]
  [:div.act-refused {:role "alert"}
   (if command
     [:div
      [:strong "Nothing happened: this browser has no key"]
      [:p "It reads the dashboard but does not act on it. On the machine the clutch runs on, run"]
      [:p [:code command]]
      [:p "and open the address it prints in this browser. Then press again here."]]
     [:div
      [:strong "Nothing happened: this is a preview"]
      [:p "It shows a session's code and only reads: nothing pressed here acts."]])
   (c/icon-button {:label "Dismiss" "data-on:click" dismiss} "✕")])

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  ops-notice
  "An operational notice among Operations' cards: something to know that asks no move on any
   workstream. Not a link — it has no page of its own; its lines say what to do, or link to the
   workstream it is about."
  [{:keys [title headline lines]}]
  [:div.ops-card
   [:div.ops-card-title title]
   [:div.ops-card-num headline]
   (for [l lines :when l] [:div.meta l])])

(defn ^{:malli/schema [:=> [:cat [:or :map [:= :unreadable]]] :any]}
  failed-upgrade
  "The upgrade the landings owed that failed, or was given up on: which commit nido's services are not
   on, why, and what puts them there. `upgrade` is :unreadable when it could not be read, which is said."
  [{:keys [commit words] :as upgrade}]
  (ops-notice
   {:title    "Failed upgrade"
    :headline (if (= :unreadable upgrade) "could not be read" "nido's services were not upgraded")
    :lines    (when (map? upgrade)
                [(list "landed as " [:code (subs (str commit) 0 (min 8 (count (str commit))))]
                       (when (seq words) (str " — " words)))
                 (list "nido tries again with the next landing; to put it in now, run "
                       [:code "nido core:upgrade"])])}))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  cut-off-upgrade
  "The upgrade cut off that the core gave up putting back: what stayed set aside, why, and what a
   person does."
  [{:keys [words]}]
  (ops-notice
   {:title    "Cut-off upgrade"
    :headline "nido could not put it back"
    :lines    [(str "an upgrade was cut off with " words)
               (list "repair the cause, then run " [:code "nido core:upgrade"]
                     ", which puts it back before it upgrades")]}))
