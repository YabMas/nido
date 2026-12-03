(ns canvas.coordinator.lane.establish
  "Self-spec: `nido.coordinator.lane.establish` — an Establish workstream's life."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]
            [canvas.coordinator.record.establish :refer [EstablishAppended]]
            [canvas.coordinator.record.state :refer [WorkstreamId]]
            [canvas.platform.project :refer [ProjectName]]))

(Kind EstablishActed
  "What an act on an Establish workstream answers: what record-establish's append answered — the
   entry's seq or its refusal — or the lane's own refusal: :invalid for a proposal that does not
   parse as an EstablishOutcome, :not-on-main naming what an established proposal leverages
   that is not on main, or :core-refused naming what the core answered when it would not close
   the workstream a confirm concludes."
  [:or EstablishAppended
       [:map {:closed true}
        [:refused [:= :invalid]]
        [:why [:string {:min 1}]]]
       [:map {:closed true}
        [:refused [:= :not-on-main]]
        [:missing [:vector {:min 1} [:string {:min 1}]]]
        [:why [:string {:min 1}]]]
       [:map {:closed true}
        [:refused [:= :core-refused]]
        [:why [:string {:min 1}]]]])

(Module lane-establish
  "An Establish workstream's life: how one is started on a candidate pattern and what its session
   is told, how its session proposes an outcome, and how the person confirms or rejects it.

   Its session is a unit of its own workstream, opened in the core with the Establish guideline
   and the candidate pattern as its first turn, and nido's recipe runs on it, so whatever util,
   module or lib the pattern leverages is designed, reviewed and landed like any other change.
   The session proposes its outcome before it lands anything, since a landing closes its
   workstream and its session with it. Confirming an established proposal is refused while what it
   leverages is not on main: the workstream's own landing, when it says it leverages that landing,
   until its ledger records it merged, and each further commit it names, until the project's main
   holds it; one that leverages nothing new is confirmable without either. Confirming either outcome
   closes the workstream where it is still open. A rejection of an open workstream's proposal is
   told to its conductor once, with the person's reason; a closed one stays closed, unconcluded.

   THE TRUST BOUNDARY is propose!: the session's proposal arrives as data from outside and is
   parsed there into an EstablishOutcome, refused :invalid otherwise, so record-establish is handed
   only parsed values.

   Starting, confirming and rejecting are the person's acts, which the commit gate refuses from
   every turn;
   proposing is refused from any session but the workstream's own, and every act on a workstream
   that is no Establish one is refused (:not-establish) by record-establish's append. The core is reached only
   through the map of functions its caller injects."
  (Operation start!
    "Start an Establish workstream on a candidate pattern: its :establish birth, then its unit
     opened in the core with session-brief as its first turn. Answers its ws-id."
    {:signature [:=> [:catn [:core :map] [:project ProjectName] [:candidate [:string {:min 1}]]]
                 WorkstreamId]})
  (Operation session-brief
    "What an Establish session is told when it starts: the Establish guideline, which names the
     verb it proposes its outcome through, and the candidate pattern."
    {:signature [:=> [:catn [:project ProjectName] [:ws-id WorkstreamId]] :string]})
  (Operation propose!
    "The session proposing its outcome, parsed here into an EstablishOutcome."
    {:signature [:=> [:catn [:project ProjectName] [:ws-id WorkstreamId] [:proposal :any]]
                 EstablishActed]})
  (Operation confirm!
    "The person confirming the pending proposal: refused (:not-on-main) for an established one
     that leverages its own landing while that landing is not recorded merged, or that names a
     commit main does not hold; refused (:core-refused), recording nothing, when the core will
     not close the workstream; else closed in the core where it is still open, its open units
     retired first, then concluded and closed on its ledger where it is still open — decided under
     the workstream's append lock, so no rejection lands between. Confirming the proposal already
     concluded finishes the closing an earlier confirm left undone."
    {:signature [:=> [:catn [:core :map] [:project ProjectName] [:ws-id WorkstreamId]
                            [:proposal-seq [:int {:min 1}]]]
                 EstablishActed]})
  (Operation reject!
    "The person rejecting the pending proposal with their reason, which the workstream's conductor
     is told once, while the workstream is open — told from the ledger, so rejecting it again
     tells the recorded reason if an earlier telling never got through."
    {:signature [:=> [:catn [:core :map] [:project ProjectName] [:ws-id WorkstreamId]
                            [:proposal-seq [:int {:min 1}]] [:reason [:string {:min 1}]]]
                 EstablishActed]})
  (Operation conclusion-text
    "An established workstream's conclusion as a drain's coordinator is told it — the pattern, the
     edge cases, the leveraged commits and the census counter — or nil for a workstream concluded
     no such thing."
    {:signature [:=> [:catn [:project ProjectName] [:ws-id WorkstreamId]] [:maybe :string]]}))
