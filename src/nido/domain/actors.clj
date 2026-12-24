(ns nido.domain.actors
  "The actors: who may take which action (read off each action's `:by`), the views each sees, and
   what each assumes of itself — an assumption the core never checks, which the generator honours.
   What an actor owes is read off the obligations naming it."
  (:require [lexicon.core :as lexicon]))

(defn views
  "The views the actors see, over vocabulary `vocab`."
  [vocab]
  (lexicon/views
   vocab
   {:person/ask       [:operator-ask/id :operator-ask/question :operator-ask/explored :operator-ask/options
                       :operator-ask/status]
    :person/unit      [:unit-of-work/id :unit-of-work/goal :unit-of-work/status :unit-of-work/held?]
    :person/grant     [:grant/id :grant/kind]
    :person/landing   [:landing/id :landing/unit-of-work :landing/step]
    :conductor/inbox  [:inbox-item/id :inbox-item/kind [:inbox-item/unit {:optional true}]
                       [:inbox-item/job {:optional true}] [:inbox-item/ask {:optional true}]]
    :conductor/unit   [:unit-of-work/id :unit-of-work/status :unit-of-work/held? :unit-of-work/landing?
                       [:unit-of-work/lands-after {:optional true}] [:unit-of-work/unknowns {:optional true}]
                       {:unit-of-work/session [:session/id :session/status]}]
    :conductor/job    [:job/id :job/status [:job/call {:optional true}] [:job/resolution {:optional true}]
                       [:job/reply {:optional true}]]
    :conductor/ask    [:operator-ask/id :operator-ask/status]
    :conductor/grant  [:grant/id :grant/kind]
    :conductor/watch  [:watch/id :watch/kind :watch/lapses-at]
    :control/session  [:session/id :session/status :session/want]
    :control/inbox    [:inbox-item/id :inbox-item/status]
    :control/job      [:job/id :job/status]
    :control/landing  [:landing/id :landing/unit-of-work :landing/step]
    :control/claim    [:review-claim/id :review-claim/loop :review-claim/lease-until]
    :control/watch    [:watch/id :watch/kind :watch/lapses-at]
    :agent/job        [:job/id :job/status :job/attempt [:job/cwd {:optional true}] [:job/reply {:optional true}]]}))

(def Person
  '{:lexicon/actor :person
    :doc "Holds units still and lets them go, answers what is put to them, grants landings, records workstreams."
    :sees [:person/ask :person/unit :person/grant :person/landing]})

(def Conductor
  '{:lexicon/actor :conductor
    :doc "Directs the workstream from its inbox: opens units, starts and settles their jobs, orders their landing, puts decisions to the person, sets watches."
    :sees [:conductor/inbox :conductor/unit :conductor/job :conductor/ask :conductor/grant :conductor/watch]})

(def Control
  '{:lexicon/actor :control
    :doc "nido's machinery: brings sessions to what they are owed and reports it, starts conductor turns, holds review leases, fires watches, brings queued changes to main and upgrades the services onto them, discards a workstream whose work never started."
    :sees [:control/session :control/inbox :control/job :control/landing :control/claim :control/watch]
    :assumes
    {:session/came-up   {:doc "It reports a session up only when it was owed up, and again at the working copy it was first brought up at."
                          :holds [(session/owed ?s :up) (not [?s :session/cwd ?was] [(not= ?was ?cwd)])]}
     :session/stopped   {:doc "It reports a session stopped only when it was owed stopped." :holds [(session/owed ?s :stopped)]}
     :session/destroyed {:doc "It reports a session destroyed only when it was owed destroyed." :holds [(session/owed ?s :destroyed)]}
     :session/failed    {:doc "It reports a failure only of what the session was owed." :holds [(session/owed ?s ?want)]}}})

(def Job
  '{:lexicon/actor :job
    :doc "A running job reports how its attempt ended, the call it stopped on, a merge it saw, or how a landing step went."
    :sees [:agent/job]})

(def actors [Person Conductor Control Job])
