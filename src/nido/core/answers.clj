(ns nido.core.answers
  "What the core says of one workstream, as a board row is handed it: what it is doing, what failed that
   only a person clears, where the workstream stands by its coordination alone, and what it asks. Pure
   over the workstream's committed state, so every answer about it is of one moment."
  (:require [nido.core.domain :as d]
            [nido.core.landing :as landing]))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] :boolean]} held-units?
  "Whether a person holds every open unit of the workstream with `state`, and it has one."
  [state]
  (let [open (filter #(= :open (:status %)) (vals (:units state)))]
    (boolean (and (seq open) (every? :held? open)))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:maybe :map]]} failed-start
  "The open unit of `state` nobody holds whose session failed to start — the first by id — or nil: the
   one failed start a card describes and its Retry hands back to the core."
  [state]
  (first (filter #(and (= :open (:status %)) (not (:held? %)) (= :failed (get-in % [:session :status])))
                 (sort-by :id (vals (:units state))))))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:maybe [:enum :conductor-stopped :start-failed]]]} failure
  "The failure in `state` only the person clears, or nil: :conductor-stopped while the core holds the
   conductor stopped — it failed until the core asked the person — else :start-failed while an open
   unit nobody holds has a session that failed to start. Whether a failed start is the person's yet —
   the conductor still deciding on it is not — is the activity's to say."
  [state]
  (cond
    (:conductor-stopped? state) :conductor-stopped
    (failed-start state)        :start-failed))

(defn- position-of
  "`position`, over the activity `a` of `state`."
  [state a]
  (cond
    (:closed? state)          nil
    (= :asking (:kind a))     {:at :core-asking :next {:stage :answer-ask :mode :human}}
    (or (and a (not (:rebase? a)))
        (some #(and (:unit %) (not (d/core-rebase? %))) (vals (:jobs state)))) {:at :core-under-way}))

(defn ^{:malli/schema [:=> [:cat [:maybe :map]] [:maybe :map]]} position
  "Where the workstream with `state` stands by its coordination, for one whose ledger records none of
   the work: {:at :core-asking} — the next move the person's — while an ask awaits them, {:at
   :core-under-way} once a unit's turn has run, else nil. A unit turn records its outcome in the core and
   writes no record of the arc, so the ledger alone reads such a workstream as never started."
  [state]
  (position-of state (some-> state d/activity)))

(defn ^{:malli/schema [:=> [:cat :map] :map]} of
  "What a board row is handed of the core's `state` of a workstream (`reading.board`'s :core): the
   :state, its :activity, :failure, :held-units?, :position and :failed-start, whether the landing queue
   moves its change on by itself (:moves-on?), and the asks awaiting the person, the machine's :failures
   apart from the :questions."
  [state]
  (let [a        (d/activity state)
        awaiting (d/awaiting-person state)]
    {:state        state
     :activity     a
     :failure      (failure state)
     :held-units?  (held-units? state)
     :position     (position-of state a)
     :failed-start (failed-start state)
     :moves-on?    (landing/moves-on? state)
     :failures     (filterv d/machine-ask? awaiting)
     :questions    (into [] (remove d/machine-ask?) awaiting)}))

(defn ^{:malli/schema [:=> [:cat :map] :map]} settled
  "`of` the workstream with `state` as it stands once its close has reached the core, which withdraws
   what is asked there, and with no failed start on it. A person's hold on its units stands."
  [state]
  (of (-> state
          (assoc :closed? true :conductor-stopped? false :operator-asks {})
          (update :units update-vals
                  #(cond-> % (= :failed (get-in % [:session :status])) (dissoc :session))))))
