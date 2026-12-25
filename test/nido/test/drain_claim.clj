(ns nido.test.drain-claim
  "A drain's claim comes first: no recipe is proposed for a drain whose claim the person has not
   approved. `claimed!` gives a test's drain that approved claim — an intent, a :design stating what
   it establishes, and its approval citing a canvas commit — so a test about what follows reads as
   it did. `claiming!` leaves it unapproved."
  (:require
   [nido.coordinator.record.drain :as drain]
   [nido.coordinator.record.workstream :as ws]))

(defn ^{:malli/schema [:=> [:cat :any :string] :string]} claiming!
  "State a claim on drain `d` of `project`, waiting on the person; answers `d`."
  [project d]
  (let [project (keyword (name project))
        first?  (not-any? #(= :intent (:kind %)) (:entries (ws/read-ws project d)))]
    (ws/append-entry! project d {:kind :intent}
                      (pr-str (cond-> {:format :intent :goal "The pattern holds everywhere."
                                       :done-when ["The pattern holds everywhere."]}
                                (not first?) (assoc :independent true))))
    (ws/append-entry! project d {:kind :design}
                      (pr-str {:format :design :envisioned true
                               :intent {:seq (count (:entries (ws/read-ws project d)))}
                               :summary "The pattern holds everywhere." :scope ["app"]
                               :serves {} :argue [] :establishes {"rule" [1]}
                               :design {:elements {"rule" {:doc "The rule."}}}}))
    d))

(defn ^{:malli/schema [:=> [:cat :any :string] :string]} claimed!
  "Approve a claim on drain `d` of `project`; answers `d`."
  [project d]
  (let [project (keyword (name project))]
    (claiming! project d)
    (drain/approve-claim! project d {:design (count (:entries (ws/read-ws project d)))
                                     :commit "c1a1m00000"})
    d))
