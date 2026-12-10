(ns nido.coordinator.record.operator-day
  "The operator chat's days as the core accounts them (the factory design, ws-20261205-0d3cbd):
   which UTC days of this clutch's operator Enclosure have a row, and committing the row of one
   that has none [operator-row].

   HIDES that the operator is a stream of the core's — opened here if it never was — and that a
   day's row is one keyed command, so committing a day twice keeps one row."
  (:require [nido.core.client :as client]))

(defn ^{:malli/schema [:=> [:cat] [:or [:map {:closed true} [:days [:set :string]]
                                      [:conversations [:set :string]]]
                                     [:map {:closed true} [:unreadable :string]]]]}
  accounted
  "The UTC days (YYYY-MM-DD) whose operator row the core holds, and the conversations the chats
   run in its operator Enclosure recorded — those a day's row is metered from — none of either
   before the operator was recorded; or why they could not be read."
  []
  (let [r (client/state (client/operator-key))]
    (if (client/unavailable? r)
      {:unreadable (str "the core did not answer: " (get-in r [:unavailable :message]))}
      {:days          (set (get-in r [:state :operator-days]))
       :conversations (set (keys (get-in r [:state :chat-conversations])))})))

(defn ^{:malli/schema [:=> [:cat :string :string :map] :any]}
  account!
  "Commit the row of UTC day `day` of clutch `clutch`'s operator chat: `conversations`, what each
   conversation run in its operator Enclosure spent that day, by model and kind. Answers the
   core's outcome — refused as :operator-day-accounted for a day that has its row already, and
   :operator-day-not-over for one not yet ended."
  [clutch day conversations]
  (client/open-operator!)
  (let [k (client/operator-key)]
    (client/command! k (str "operator-day/" day)
                     {:command :account-operator-day :day day :clutch clutch
                      :measured {:conversations conversations}})))
