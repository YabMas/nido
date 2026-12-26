(ns canvas.core.answers
  "Self-spec: `nido.core.answers`, what the core says of one workstream, as a board row is handed it."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.core.domain :as domain]
            [canvas.core.landing :as landing]
            [fukan.common.typing.malli]))

(Module core-answers
  "What the core says of one workstream, over its committed state alone: what it is doing, the failure
   only a person clears, where it stands by its coordination, and what it asks; and its units and their
   sessions. It fetches nothing, so a
   reading above can be handed the same answers whoever derives them, all of one moment."
  (Operation held-units?
    "Whether a person holds every open unit of the workstream, and it has one."
    {:signature [:=> [:catn [:state [:maybe :map]]] :boolean]})
  (Operation failed-start
    "The first open unit nobody holds whose session failed to start, or nil."
    {:signature [:=> [:catn [:state [:maybe :map]]] [:maybe :map]]})
  (Operation failure
    "The failure only the person clears: a stopped conductor, else a failed start, or nil."
    {:signature [:=> [:catn [:state [:maybe :map]]] [:maybe [:enum :conductor-stopped :start-failed]]]
     :delegates [failed-start]})
  (Operation position
    "Where the workstream stands by its coordination alone: asking the person, under way, or nil."
    {:signature [:=> [:catn [:state [:maybe :map]]] [:maybe :map]]
     :delegates [domain/activity domain/core-rebase?]})
  (Operation questions
    "The questions the person has not answered: the open asks but the machine's failures."
    {:signature [:=> [:catn [:state [:maybe :map]]] [:vector :map]]
     :delegates [domain/awaiting-person domain/machine-ask?]})
  (Operation of
    "All of it, with whether the landing queue moves its change on by itself and the asks awaiting the person, the machine's apart from the questions."
    {:signature [:=> [:catn [:state :map]] :map]
     :delegates [held-units? failed-start failure questions domain/activity domain/awaiting-person domain/machine-ask?
                 landing/moves-on?]})
  (Operation settled
    "The same once the workstream's close has reached the core: nothing asked, and no failed start."
    {:signature [:=> [:catn [:state :map]] :map]
     :delegates [of]})
  (Operation session-name
    "The session an attempt works on: its unit's id, or its adopted working directory's last segment."
    {:signature [:=> [:catn [:attempt :map]] :string]})
  (Operation unit-session-name
    "The session a unit works on: the one its newest :up was recorded under, else what session-name says."
    {:signature [:=> [:catn [:unit :map]] :string]
     :delegates [session-name]})
  (Operation unit-sessions
    "The sessions of its units, one per unit, whatever became of the unit."
    {:signature [:=> [:catn [:state [:maybe :map]]] [:vector :map]]
     :delegates [session-name]})
  (Operation units
    "Its units, as what is granted on each and whether its landing failed under the grant held now."
    {:signature [:=> [:catn [:state [:maybe :map]]] [:vector :map]]
     :delegates [domain/core-rebase?]}))
