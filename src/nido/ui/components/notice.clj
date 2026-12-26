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

(defn ^{:malli/schema [:=> [:cat :map :boolean :string] :any]}
  preview-standing
  "What the frame of a chat's preview reads where no preview answers: how it stands (`:status`,
   `:why` and `:run`, `nido.session.preview/standing`) and what moves it on. `busy?` is whether a turn
   of the chat runs, whose end starts it; `nido` is as in `failed-upgrade`."
  [{:keys [status why run]} busy? nido]
  (case status
    :starting "Starting the preview of this change…"
    :waiting  "The preview of this change waits for memory. It starts by itself once other work has ended."
    :failed   (str "The preview of this change did not start. It is started again when the agent's "
                   (if busy? "turn" "next turn") " ends.\n\n" why)
    :serving  "The preview of this change did not answer. Asking again…"
    (cond busy? "The preview starts when the agent's turn ends."
          run   (list why " To bring it up, on the machine the clutch runs on, run " [:code (str nido " " run)])
          why   why
          :else "The preview of this change is not running. This page starts it, in a browser that holds the dashboard's key.")))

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

(defn ^{:malli/schema [:=> [:cat :map :string] :any]}
  failed-upgrade
  "The upgrade the landings owed that failed, or was given up on: which commit nido's services are not
   on, why, and what puts them there. `upgrade` is {:unreadable why} when whether one failed could not
   be read, which is said, with what to ask. `nido` is what a command of nido's is typed as on the
   machine the clutch runs on."
  [{:keys [commit words unreadable]} nido]
  (ops-notice
   (if unreadable
     {:title    "Failed upgrade"
      :headline "Whether an upgrade failed could not be read"
      :lines    [unreadable
                 (list "whether the core answers, and what it runs: on the machine the clutch runs on, run "
                       [:code (str nido " core:status")])]}
     {:title    "Failed upgrade"
      :headline "nido's services were not upgraded"
      :lines    [(list "landed as " [:code (subs (str commit) 0 (min 8 (count (str commit))))]
                       (when (seq words) (str " — " words)))
                 (list "nido tries again with the next landing; to put it in now, on the machine the clutch runs on, run "
                       [:code (str nido " core:upgrade")])]})))

(defn ^{:malli/schema [:=> [:cat :map :string] :any]}
  cut-off-upgrade
  "The upgrade cut off that the core gave up putting back: what stayed set aside, why, and what a
   person does. `nido` is as in `failed-upgrade`."
  [{:keys [words]} nido]
  (ops-notice
   {:title    "Cut-off upgrade"
    :headline "nido could not put it back"
    :lines    [(str "an upgrade was cut off with " words)
               (list "repair the cause; then, on the machine the clutch runs on, run "
                     [:code (str nido " core:upgrade")] ", which puts it back before it upgrades")]}))
