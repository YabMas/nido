;; src/nido/coordinator/source/sweep.clj
(ns nido.coordinator.source.sweep
  "The :improvement-sweep source. Emits one fire at a time: a plan for today when
   there is none and something is owed, then an implementation for the next claim
   that plan still owes.

   Replaces :improvement, which fires one PROPOSAL at a time. That unit is why
   six proposals describing one defect cost six sessions, and why a proposal
   whose own text says no change is needed gets a worktree and a budget like any
   other. The claim is the unit here; the address stays the unit of record.

   BOTH FIRES TAKE THE SAME ONE SLOT, the catalogue's improvement-sweep exclusive, which both legs'
   triggers name: the core admits a fire's Job only while no other holds it, and the fire holds it
   until its run is over, which the core records whatever the agent did. The poll emits nothing
   while an improvement attempt is open (`proposal/attempts`) — a run either fire started, or a
   workstream one minted before runs, open until a close — because a fire's session is brought up
   before its Job asks for the slot, so a fire emitted meanwhile would hold a session idle.

   The plan-for-today test is NOT a second hold and releases nothing. It stops a
   second plan being written on a day that already has one, and orders planning
   ahead of implementing within a day. Recording the plan does not free the slot:
   while the plan run runs nothing else fires. Nothing weaker than the turn's end releases it,
   because every weaker condition lets a second agent start on a branch the first abandoned
   mid-edit.

   Emits AT MOST ONE EVENT PER POLL, for the reason improvement.clj gives:
   provisioning mints workstream, run and session at drain time, before any
   scheduling gate runs, so two envelopes drained in one tick become two sessions
   whatever any cap says.

   A plan is carried through before the next is written. Each day used to plan afresh and fire
   only that day's claims, so a day whose claims could not run (the claim trigger's breaker open)
   left them unfired forever and the next day planned the same backlog again: three identical
   86-claim plans, 2026-10-20 to 22, each a planning session nobody could act on.

   And the sweep holds itself while the review loops converge worse than they did
   (`nido.coordinator.record.trend/regression`). It changes the machinery on one run's evidence at a
   time; whether those changes add up is only visible across runs, and between 2026-09-01 and
   2026-10-22 they added up to a regression nothing reported. A person releases the hold, dated,
   with `bb nido:improvement:release`."
  (:require
   [clojure.string :as str]
   [nido.coordinator.record.clock :as clock]
   [nido.coordinator.record.proposal :as proposal]
   [nido.coordinator.record.trend :as trend]
   [nido.coordinator.source.registry :as sources]))

(def ^:private title-cap
  "How much of a claim's statement rides in the ref title. The title labels the
   workstream on the board; the payload carries the claim whole."
  90)

(defn- clamp [s]
  (let [s (str s)]
    (if (> (count s) title-cap) (str (subs s 0 title-cap) "…") s)))

(defn ^{:malli/schema [:=> [:cat :string] :string]}
  day-of
  "The calendar day of an ISO timestamp — a plan is FOR a day, and `:at` is a
   moment. Substring rather than a date library because the ledger's timestamps
   are ISO-8601 UTC by construction and nothing here needs arithmetic."
  [iso]
  (subs (str iso) 0 10))

(defn ^{:malli/schema [:=> [:cat [:vector :map] :string] [:maybe :map]]}
  plan-for
  "Today's plan, or nil."
  [plans day]
  (first (filter #(= day (:date %)) plans)))

(defn ^{:malli/schema [:=> [:cat [:vector :map]] [:maybe :map]]}
  latest-plan
  "The newest plan, or nil."
  [plans]
  (last (sort-by (juxt :date :seq) plans)))

(defn ^{:malli/schema [:=> [:cat :map :string [:vector :map]] [:maybe :map]]}
  next-claim
  "The next :land claim of `plan` that has not been attempted, with its index, or
   nil when the plan is discharged.

   Only :land claims fire. :no-op and :file are settled by the plan itself —
   nothing landed and nothing is going to — and spawning a session to discover
   that is the waste this design exists to remove.

   Attempted rather than open: a claim whose workstream exists at all has had its
   session, and re-firing it would spend a budget every poll for as long as the
   ledger stands. A vetoed claim is attempted too; its survivors come back
   through the owed set and are grouped again tomorrow, not re-fired here."
  [plan plan-ws-id attempts]
  (let [tried (into #{} (map :address) attempts)]
    (->> (map-indexed vector (:claims plan))
         (filter (fn [[_ c]] (= :land (:disposition c))))
         (remove (fn [[i _]]
                   (contains? tried (proposal/claim-address plan-ws-id (:seq plan) i))))
         first
         (#(when % {:index (first %) :claim (second %)})))))

(defn ^{:malli/schema [:=> [:cat :map :string :int :map] :map]}
  claim-payload
  "The envelope payload for one claim's implementation.

   `:leg` is what routes it. One source emits two kinds of fire and
   `route-broadcast` returns EVERY trigger whose source-config matches — so two
   triggers sharing this source would both fire on every emission, and the
   one-at-a-time rule would be broken by the very envelope meant to honour it.
   A trigger filter keys on this to take only its own leg."
  [claim plan-ws-id plan-seq {:keys [index]}]
  {:kind      "claim"
   :leg       "claim"
   :adapter   :improvement
   :id        (proposal/claim-address plan-ws-id plan-seq index)
   :title     (str "improve: " (clamp (:statement claim)))
   :statement (str (:statement claim))
   :addresses (str/join "," (:addresses claim))
   :plan-ws   plan-ws-id
   :plan-seq  plan-seq
   :claim     index
   :covers    (str (count (:addresses claim)))})

(defn ^{:malli/schema [:=> [:cat :string :int] :map]}
  plan-payload
  "The envelope payload for a day's planning pass."
  [day owed-count]
  {:kind    "plan"
   :leg     "plan"
   :adapter :improvement
   :id      (str "plan/" day)
   :title   (str "plan improvements for " day)
   :date    day
   :owed    (str owed-count)})

(defn ^{:malli/schema [:=> [:cat :map :any] :map]}
  poll-once!
  "One poll. Returns the state to persist; emits at most one event."
  [source-config emit-fn]
  (let [project  (:project source-config)
        attempts (proposal/attempts project)
        open     (some #(when (:open? %) %) attempts)
        day      (day-of (clock/now-iso))
        plans    (proposal/plans-of project)
        today    (plan-for plans day)
        latest   (latest-plan plans)
        ;; Derived held or not: the hold stops the poll firing, not the backlog
        ;; growing, and a state file reading :owed 0 during a wedge says the
        ;; opposite of what is happening.
        owed     (proposal/owed (proposal/of-project project)
                                plans
                                (proposal/claim-attempts project))
        pick     (when-not open
                   (if-let [c (some->> latest (#(next-claim % (:ws-id %) attempts)))]
                     {:kind :implement
                      :payload (claim-payload (:claim c) (:ws-id latest) (:seq latest) c)}
                     (when (and (nil? today) (seq owed))
                       {:kind :plan :payload (plan-payload day (count owed))})))
        ;; Read only when something would fire: a held or discharged sweep has nothing to stop.
        regressed (when (and pick (not (trend/released? project day)))
                    (not-empty (trend/regression (trend/read-recent! 28) day)))
        pick     (when-not regressed pick)]
    (when pick (emit-fn (:payload pick)))
    {:type             :improvement-sweep
     :source-config    source-config
     :last-polled-at   (clock/now-iso)
     :last-poll-result :ok
     ;; What this poll DID, because the honest failure mode is silence: a source
     ;; emitting nothing because it is held looks exactly like one emitting
     ;; nothing because the day is discharged, and only the first needs clearing.
     :held-by          (cond open      (:ws-id open)
                             regressed "convergence-regressed")
     :regressed        (some->> regressed (mapv trend/regression-line))
     :day              day
     :planned?         (some? today)
     :owed             (count owed)
     :emitted          (when pick (get-in pick [:payload :id]))}))

(defn ^{:malli/schema [:function [:=> [:cat :map :any] :map] [:=> [:cat :map :any :map] :map]]}
  start-instance!
  "Start one instance on `deliver`: a poller of its own (`sources/poller`) runs `poll-once!`."
  ([source-config deliver] (start-instance! source-config deliver {}))
  ([source-config deliver opts]
   (let [emit (fn [p] (deliver {:type :improvement-sweep :source-config source-config :event-id (:id p) :payload p}))]
     (sources/poller source-config (fn [_] {:result :ok :state (poll-once! source-config emit)}) opts))))

(def events
  "What this source delivers, tagged by :kind: the day's plan or one claim of it. Each also carries
   :leg, equal to its :kind, which its triggers' filters read."
  [:or
   [:map [:kind [:= "plan"]] [:leg [:= "plan"]] [:adapter [:= :improvement]] [:id :string]
    [:title :string] [:date :string] [:owed :string]]
   [:map [:kind [:= "claim"]] [:leg [:= "claim"]] [:adapter [:= :improvement]] [:id :string]
    [:title :string] [:statement :string] [:addresses :string] [:plan-ws :string]
    [:plan-seq :int] [:claim :int] [:covers :string]]])

(defn ^{:malli/schema [:=> [:cat] :any]}
  register! []
  (sources/register-source!
   {:type   :improvement-sweep
    :schema [:map
             [:type    [:= :improvement-sweep]]
             [:project keyword?]
             [:poll    {:optional true} string?]]
    :events events
    :start! start-instance!}))
