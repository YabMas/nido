(ns nido.domain.model
  "nido's declared domain, assembled: one vocabulary of what a workstream holds, the behaviour
   declared beside each entity (its own namespace under `nido.domain`), the actors and the views
   they see, the scenarios saying what the domain is for, and the clock. All of it is literal data
   over Lexicon; nothing here runs. `nido.domain.model-test` holds the core to it.

   `left-out` names the core's commands no action declares, each group with why."
  (:require [lexicon.core :as lexicon]
            [nido.domain.actors :as actors]
            [nido.domain.grant :as grant]
            [nido.domain.inbox-item :as inbox-item]
            [nido.domain.job :as job]
            [nido.domain.landing :as landing]
            [nido.domain.operator-ask :as operator-ask]
            [nido.domain.project :as project]
            [nido.domain.review-claim :as review-claim]
            [nido.domain.session :as session]
            [nido.domain.unit-of-work :as unit-of-work]
            [nido.domain.watch :as watch]
            [nido.domain.workstream :as workstream]
            [nido.domain.world :as world]))

(def vocabulary
  (lexicon/vocabulary
   [world/World project/Project workstream/Workstream unit-of-work/UnitOfWork session/Session
    job/Call job/Job operator-ask/OperatorAsk grant/Grant landing/Landing watch/Watch inbox-item/InboxItem
    review-claim/ReviewClaim]
   {:name :nido}))

(def values
  "The value schemas inputs draw from. The questions include malformed ones, so the refusals for
   them are reached."
  {:text [:enum "go" "redo" "left" "yes" "no longer" "Try the landing again"]
   :drawn-call [:map
                [:call/key [:enum "c1" "c2" "c3"]]
                [:call/question [:enum "Which way?" "Ship it now?" "Which way?" "" "ship it" "Two\nlines?"]]
                [:call/explored [:enum "looked" ""]]
                [:call/options [:vector {:max 2} [:enum "go" "stop"]]]]
   :ask-content [:map
                 [:ask/question [:enum "Ship both now?" "Which way?" "Ship both now?" "Which way?" "" "ship it"]]
                 [:ask/explored [:enum "both asked" "both asked" "both asked" ""]]
                 [:ask/options [:enum ["yes"] ["yes" "no"] ["yes"] []]]]
   :lapse-ms [:maybe [:enum 0 30 100 700000000]]})

(def domain
  (lexicon/domain
   vocabulary
   {:behaviour [world/behaviour workstream/behaviour unit-of-work/behaviour session/behaviour job/behaviour
                operator-ask/behaviour grant/behaviour landing/behaviour watch/behaviour inbox-item/behaviour review-claim/behaviour]
    :actors actors/actors
    :scenarios [workstream/scenario workstream/discarded workstream/dismissed workstream/reopened unit-of-work/scenario
                unit-of-work/unknowns unit-of-work/held session/scenario session/retried session/lost session/kept-for-an-answer job/scenario operator-ask/scenario grant/scenario
                landing/landed landing/asked landing/push-unknown landing/taken landing/withdrawn landing/dismissed landing/by-hand
                watch/scenario inbox-item/scenario review-claim/scenario]
    :views (actors/views vocabulary)
    :values values
    :clock :world/now}))

(def time-decl
  "How time passes in a generated run: the world entity holding the clock, and the steps it moves by."
  {:id "world" :steps [5 20 60]})

(def left-out
  "The core's commands no action here declares, by why."
  {:other-streams
   {:why "admitted by a stream that is not a workstream: a UnitOfWork, a Session's, the operator's, a journal, a loop, the sources stream, the release stream, the triggers stream, each its own aggregate, to be declared beside this one"
    :commands #{:start-unit-of-work :open-journal :open-session :open-operator :commit-session-down
                :open-chat-enclosure :record-session-member :record-session-member-left
                :record-session-beat :record-session-silence :record-session-stopped
                :record-chat-conversation :append-record :open-loop :account-operator-day :end-loop
                :import-loop :record-running-sources :record-running-release :record-triggers
                :open-job}}
   :job-machine
   {:why "move a Job's machine, which a job has only when started under the writer's clock; the generated jobs start without one"
    :commands #{:admit-job :starve-job :unadmit-job :expire-job :record-attempt :record-stuck}}
   :ledger-and-identity
   {:why "append to or read the workstream's ledger of work records, whose entries this vocabulary does not declare"
    :commands #{:append-entry :revise-identity :send-back :wake-conductor}}
   :runtime
   {:why "name the runtime a session runs on, which is the fleet's, not the workstream's"
    :commands #{:record-session-runtime}}
   :recipe-binding
   {:why "bind the recipe a project's registry declares, which this vocabulary does not declare"
    :commands #{:bind-recipe}}
   :chat-and-notices
   {:why "post to the workstream's chat and the conductor's notices, which this vocabulary does not declare: a person's message, the conductor's reply, a notice of an event nido observed"
    :commands #{:post-chat :reply-chat :post-notice}}
   :conductor-stop
   {:why "raise the conductor's own stop, an ask of the workstream's conductor rather than of a call; the conductor's lifecycle beyond its turns is not declared"
    :commands #{:raise-conductor-stop}}
   :main-and-rebase
   {:why "note a project's main moving and record a unit's rebase onto it, which concern the code under the unit, not the workstream's coordination"
    :commands #{:note-main-moved :record-rebase :record-rebase-failed}}
   :claim-on-main
   {:why "note what main holds of a drain's waiting claim, which concerns the design on main, not the workstream's coordination"
    :commands #{:note-claim-on-main}}
   :control-records
   {:why "keep control's record of a unit's failed provision attempts, the backoff a failed stop or destroy waits out, which changes no state this vocabulary declares"
    :commands #{:keep-provision-attempts}}
   :hand-over
   {:why "record a hand-over summary and an arrival, text the conductor reads, with no state the vocabulary declares"
    :commands #{:hand-over :record-arrival}}})
