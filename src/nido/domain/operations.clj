(ns nido.domain.operations
  "What may be done with nido's domain: the core's workstream commands as OPERATIONS over the
   vocabulary in `nido.domain.vocabulary`, and the INVARIANTS every workstream keeps, declared as
   data in verdict's form (Lexicon's repository, `verdict/`). The core (`nido.core.domain`) is
   held to them by `nido.domain.operations-test`, which generates operations from these
   declarations alone.

   An operation's input is a value shape of the `nido.operations` vocabulary, which uses the
   domain's: a reference in it names something the workstream holds, and one marked
   `{:verdict/mint true}` names something the operation creates. Every other key is drawn from
   its schema, so an input is always well formed: what the core refuses for a malformed command
   is the input schema's to rule out, and `:operation/requires` states only what the STATE must
   be for the core to admit it.

     :operation/requires  the core admits the operation exactly when it holds
     :operation/assumes   what the actor promises and the core never checks: control reports a
                          session's outcome only for a want the core owes it (`sessions-owed`)
     :operation/ensures   what holds after, where [:before k] reads the state before
     :operation/enacts    the core command it is: {:command kw :keys {input-key core-key}
                          :const {..} :when {bool-key {..}} :stamp kw}; read by the test's
                          adapter, never by the core

   Conditions are verdict's (`verdict.condition`). Shared parts of them are named below as
   literal data, never built by a function, so a reader of this file sees every condition whole
   once it follows a name.

   Commands left out, and why, are listed in `left-out`."
  (:require [lexicon.core :as lexicon]
            [nido.domain.vocabulary :as v]))

;; ── inputs ───────────────────────────────────────────────────────────────────

(def ^:private Text [:string {:min 1 :max 12}])

(def CreateWorkstream
  [:map {:lexicon/value true}
   [:create-workstream/workstream {:lexicon/ref :workstream} :string]
   [:create-workstream/project [:enum :nido :fukan]]])

(def OnWorkstream
  "Every operation that acts on the workstream as a whole and carries nothing else."
  [:map {:lexicon/value true}
   [:on-workstream/workstream {:lexicon/ref :workstream} :string]])

(def OpenUnit
  [:map {:lexicon/value true}
   [:open-unit/workstream {:lexicon/ref :workstream} :string]
   [:open-unit/unit {:lexicon/ref :unit-of-work :verdict/mint true} :string]
   [:open-unit/project [:enum "p1" "p2"]]
   [:open-unit/goal Text]])

(def OnUnit
  "Every operation that acts on one unit and carries nothing else."
  [:map {:lexicon/value true}
   [:on-unit/unit {:lexicon/ref :unit-of-work} :string]])

(def SessionCameUp
  [:map {:lexicon/value true}
   [:session-came-up/unit {:lexicon/ref :unit-of-work} :string]
   [:session-came-up/cwd [:enum "/w/a" "/w/b"]]])

(def SessionFailed
  [:map {:lexicon/value true}
   [:session-failed/unit {:lexicon/ref :unit-of-work} :string]
   [:session-failed/want [:enum :up :stopped :destroyed]]
   [:session-failed/gave-up? :boolean]])

(def SessionDestroyed
  [:map {:lexicon/value true}
   [:session-destroyed/unit {:lexicon/ref :unit-of-work} :string]
   [:session-destroyed/refused? :boolean]])

(def RetryProvision
  [:map {:lexicon/value true}
   [:retry-provision/unit {:lexicon/ref :unit-of-work} :string]
   [:retry-provision/now [:int {:min 0 :max 200}]]])

(def StartUnitJob
  [:map {:lexicon/value true}
   [:start-unit-job/job {:lexicon/ref :job :verdict/mint true} :string]
   [:start-unit-job/unit {:lexicon/ref :unit-of-work} :string]
   [:start-unit-job/instructions Text]])

(def StartConductorJob
  [:map {:lexicon/value true}
   [:start-conductor-job/job {:lexicon/ref :job :verdict/mint true} :string]
   [:start-conductor-job/workstream {:lexicon/ref :workstream} :string]
   [:start-conductor-job/instructions Text]])

(def JobEnded
  [:map {:lexicon/value true}
   [:job-ended/job {:lexicon/ref :job} :string]
   [:job-ended/outcome [:enum :completed :failed :cancelled]]
   [:job-ended/actions-unknown? :boolean]])

(def JobAsked
  [:map {:lexicon/value true}
   [:job-asked/job {:lexicon/ref :job} :string]
   [:job-asked/call v/AskContent]])

(def JobAskedMalformed
  "An ask whose question breaks the form: the job that wrote it failed."
  [:map {:lexicon/value true}
   [:job-asked-malformed/job {:lexicon/ref :job} :string]
   [:job-asked-malformed/question [:enum "" "Go" "Two\nlines?"]]])

(def OnJob
  [:map {:lexicon/value true}
   [:on-job/job {:lexicon/ref :job} :string]])

(def AnswerCall
  [:map {:lexicon/value true}
   [:answer-call/job {:lexicon/ref :job} :string]
   [:answer-call/answer Text]])

(def RaiseOperatorAsk
  [:map {:lexicon/value true}
   [:raise-operator-ask/ask {:lexicon/ref :operator-ask :verdict/mint true} :string]
   [:raise-operator-ask/binds {:lexicon/ref :job} :string]
   [:raise-operator-ask/concerns {:lexicon/ref :unit-of-work} [:maybe :string]]
   [:raise-operator-ask/content v/AskContent]])

(def RaiseOperatorAskOnTwo
  "An ask binding two calls; the same call drawn twice binds it once."
  [:map {:lexicon/value true}
   [:raise-on-two/ask {:lexicon/ref :operator-ask :verdict/mint true} :string]
   [:raise-on-two/binds {:lexicon/ref :job} :string]
   [:raise-on-two/also {:lexicon/ref :job} :string]
   [:raise-on-two/content v/AskContent]])

(def AnswerOperatorAsk
  [:map {:lexicon/value true}
   [:answer-operator-ask/ask {:lexicon/ref :operator-ask} :string]
   [:answer-operator-ask/answer Text]
   [:answer-operator-ask/by [:enum :person :conductor]]])

(def WithdrawOperatorAsk
  [:map {:lexicon/value true}
   [:withdraw-operator-ask/ask {:lexicon/ref :operator-ask} :string]
   [:withdraw-operator-ask/reason Text]
   [:withdraw-operator-ask/by [:enum :person :conductor]]])

(def RaiseConductorStop
  [:map {:lexicon/value true}
   [:raise-conductor-stop/workstream {:lexicon/ref :workstream} :string]
   [:raise-conductor-stop/ask {:lexicon/ref :operator-ask :verdict/mint true} :string]
   [:raise-conductor-stop/content v/AskContent]])

(def UnknownKey
  [:map {:lexicon/value true}
   [:unknown-key/unit {:lexicon/ref :unit-of-work} :string]
   [:unknown-key/key [:enum "k1" "k2"]]
   [:unknown-key/how [:enum :observed :rolled-back]]])

(def SetLandingOrder
  [:map {:lexicon/value true}
   [:set-landing-order/before {:lexicon/ref :unit-of-work} :string]
   [:set-landing-order/after {:lexicon/ref :unit-of-work} :string]])

(def SetSessionWatch
  [:map {:lexicon/value true}
   [:set-session-watch/workstream {:lexicon/ref :workstream} :string]
   [:set-session-watch/unit {:lexicon/ref :unit-of-work} :string]
   [:set-session-watch/status [:enum :ready :failed]]
   [:set-session-watch/by [:enum :conductor :person :unit]]
   [:set-session-watch/now [:int {:min 0 :max 200}]]
   [:set-session-watch/lapse-ms [:maybe [:enum 50 691200000]]]])

(def SetClaimWatch
  [:map {:lexicon/value true}
   [:set-claim-watch/workstream {:lexicon/ref :workstream} :string]
   [:set-claim-watch/by [:enum :conductor :person :unit]]
   [:set-claim-watch/now [:int {:min 0 :max 200}]]
   [:set-claim-watch/lapse-ms [:maybe [:enum 50 691200000]]]])

(def OnWatch
  [:map {:lexicon/value true}
   [:on-watch/watch {:lexicon/ref :watch} :string]])

(def FireWatch
  [:map {:lexicon/value true}
   [:fire-watch/watch {:lexicon/ref :watch} :string]
   [:fire-watch/how [:enum :fired :lapsed]]
   [:fire-watch/now [:int {:min 0 :max 100000000}]]])

(def GrantKind
  [:map {:lexicon/value true}
   [:grant-kind/workstream {:lexicon/ref :workstream} :string]
   [:grant-kind/kind [:enum :merge :intent]]])

(def PostChat
  [:map {:lexicon/value true}
   [:post-chat/workstream {:lexicon/ref :workstream} :string]
   [:post-chat/message [:enum "m1" "m2"]]
   [:post-chat/text Text]])

(def ReplyChat
  [:map {:lexicon/value true}
   [:reply-chat/workstream {:lexicon/ref :workstream} :string]
   [:reply-chat/message [:enum "m1" "r1" "r2"]]
   [:reply-chat/text Text]
   [:reply-chat/job {:lexicon/ref :job} :string]])

(def PostNotice
  [:map {:lexicon/value true}
   [:post-notice/workstream {:lexicon/ref :workstream} :string]
   [:post-notice/notice [:enum "n1" "n2" "m1"]]
   [:post-notice/text Text]])

(def Summary
  [:map {:lexicon/value true}
   [:summary/workstream {:lexicon/ref :workstream} :string]
   [:summary/text Text]])

(def TakeReviewClaim
  [:map {:lexicon/value true}
   [:take-review-claim/workstream {:lexicon/ref :workstream} :string]
   [:take-review-claim/loop [:enum "r1" "r2"]]
   [:take-review-claim/kind [:enum :diff-review :design-round]]
   [:take-review-claim/now [:int {:min 0 :max 200}]]])

(def ReviewClaimLoop
  [:map {:lexicon/value true}
   [:review-claim-loop/workstream {:lexicon/ref :workstream} :string]
   [:review-claim-loop/loop [:enum "r1" "r2"]]
   [:review-claim-loop/now [:int {:min 0 :max 200}]]])

(def LapseReviewClaim
  "Control lapses the claim it holds a lease of: `until` nil is the lease the claim is held under
   now; an int is a lease control read before a renewal."
  [:map {:lexicon/value true}
   [:lapse-review-claim/workstream {:lexicon/ref :workstream} :string]
   [:lapse-review-claim/loop [:enum "r1" "r2"]]
   [:lapse-review-claim/until [:maybe [:int {:min 0 :max 250}]]]
   [:lapse-review-claim/now [:int {:min 0 :max 300}]]])

(def NoteMainMoved
  [:map {:lexicon/value true}
   [:note-main-moved/workstream {:lexicon/ref :workstream} :string]
   [:note-main-moved/project {:lexicon/ref :project} :string]
   [:note-main-moved/commit [:enum "c1" "c2" "c3"]]
   [:note-main-moved/observed-at [:int {:min 0 :max 50}]]])

(def RecordRebase
  [:map {:lexicon/value true}
   [:record-rebase/unit {:lexicon/ref :unit-of-work} :string]
   [:record-rebase/onto [:enum "c1" "c2" "c3"]]
   [:record-rebase/failed? :boolean]])

(def operations-vocabulary
  "The inputs of nido's operations, in a vocabulary of their own that uses the domain's."
  (lexicon/vocabulary [CreateWorkstream OnWorkstream OpenUnit OnUnit SessionCameUp SessionFailed
                       SessionDestroyed RetryProvision StartUnitJob StartConductorJob JobEnded
                       JobAsked JobAskedMalformed OnJob AnswerCall RaiseOperatorAsk
                       RaiseOperatorAskOnTwo AnswerOperatorAsk WithdrawOperatorAsk RaiseConductorStop
                       UnknownKey SetLandingOrder SetSessionWatch SetClaimWatch OnWatch FireWatch
                       GrantKind PostChat ReplyChat PostNotice Summary TakeReviewClaim
                       ReviewClaimLoop LapseReviewClaim NoteMainMoved RecordRebase]
                      {:name :nido.operations :uses [v/nido]}))

;; ── shared conditions ───────────────────────────────────────────────────────

(def active-job
  "A job that counts against its unit: running, asking, or answered and awaiting resumption."
  [:in :job/status [:running :asked :resolved]])

(def recorded
  "A workstream that was created and is not discarded."
  [:and [:= :workstream/created? true] [:= :workstream/discarded? false]])

(def no-conductor-running
  [:not [:some :workstream/jobs [:and [:= :job/unit-of-work nil] [:= :job/status :running]]]])

(def unbound
  "A job whose call no open operator ask binds."
  [:not [:some :job/bindings [:some :binding/ask [:= :operator-ask/status :open]]]])

(def unit-free-of-asks
  "No open operator ask holds this unit still (`concerns-open-ask?`): none names it, none names no
   unit (which holds every unit, save the machine's own stop ask), none binds a call of its jobs."
  [:and
   [:not [:some :unit-of-work/concerning-asks [:= :operator-ask/status :open]]]
   [:not [:some :unit-of-work/workstream
          [:some :workstream/operator-asks
           [:and [:= :operator-ask/status :open] [:= :operator-ask/concerns nil]
            [:= :operator-ask/kind nil]]]]]
   [:not [:some :unit-of-work/jobs [:some :job/bindings [:some :binding/ask [:= :operator-ask/status :open]]]]]])

(def unit-startable
  "A unit a job may start on (`unit-blocker` finds nothing) whose session is ready."
  [:and [:some :unit-of-work/workstream [:= :workstream/closed? false]]
   [:= :unit-of-work/status :open] [:= :unit-of-work/held? false] [:= :unit-of-work/unknowns []]
   [:not [:some :unit-of-work/jobs active-job]]
   unit-free-of-asks
   [:some :unit-of-work/session [:= :session/status :ready]]])

(def reportable
  "A job an outcome may be reported for: one running, or one the store cancelled whose current
   Attempt's exit is not yet recorded (`attempt-awaited?`) — whose report records only that exit."
  [:or [:= :job/status :running]
   [:and [:= :job/status :cancelled] [:not [:= :job/exited [:path :job/latest-attempt]]]]])

(def owed-up
  "Control is owed the unit's session up (`sessions-owed`)."
  [:and [:= :unit-of-work/session-want :up]
   [:some :unit-of-work/session [:and [:not [:in :session/status [:refused :ready :failed]]]
                         [:not [:= :session/gave-up :up]]]]])

(def owed-stopped
  [:and [:= :unit-of-work/session-want :stopped]
   [:some :unit-of-work/session [:and [:not [:in :session/status [:refused :stopped :none :destroyed]]]
                         [:not [:= :session/gave-up :stopped]]]]
   [:not [:some :unit-of-work/jobs active-job]]])

(def owed-destroyed
  [:and [:= :unit-of-work/session-want :destroyed]
   [:some :unit-of-work/session [:and [:not [:in :session/status [:refused :destroyed :none]]]
                         [:not [:= :session/gave-up :destroyed]]]]
   [:not [:some :unit-of-work/jobs active-job]]])

(def readiness-watched
  "An open watch on this unit's session coming up, decided over this workstream."
  [:some :unit-of-work/watches [:and [:= :watch/kind :session] [:= :watch/status :ready]
                        [:= :watch/elsewhere? false]]])

(def takes-watches
  "A workstream a watch may be set on (`watches-on?`): one recorded or holding units, not closed."
  [:and [:or recorded [:some :workstream/units-of-work true]] [:= :workstream/closed? false]])

(def room-for-a-watch
  "Fewer watches open than a workstream may hold (`max-watches`, 8)."
  [:at-most 7 :workstream/watches true])

;; ── the operations ──────────────────────────────────────────────────────────

(def operations
  [{:operation/name :workstream/create
    :operation/by :control
    :operation/input :create-workstream
    :operation/on :create-workstream/workstream
    :operation/requires [:some :create-workstream/workstream
                         [:and [:= :workstream/created? false] [:= :workstream/discarded? false]]]
    :operation/ensures [:some :create-workstream/workstream [:= :workstream/created? true]]
    :operation/enacts {:command :create-workstream :keys {:create-workstream/project [:identity :project]}
                       :const {:identity {:created-at "t"}}}}

   {:operation/name :workstream/discard
    :operation/by :control
    :operation/input :on-workstream
    :operation/on :on-workstream/workstream
    :operation/requires [:some :on-workstream/workstream
                         [:and recorded
                          [:not [:some :workstream/units-of-work [:= :unit-of-work/status :open]]]
                          [:not [:some :workstream/jobs active-job]]]]
    :operation/ensures [:some :on-workstream/workstream [:= :workstream/discarded? true]]
    :operation/enacts {:command :discard-workstream}}

   {:operation/name :workstream/close
    :operation/by :person
    :operation/input :on-workstream
    :operation/on :on-workstream/workstream
    :operation/requires [:some :on-workstream/workstream
                         [:and [:= :workstream/closed? false]
                          [:not [:some :workstream/units-of-work [:= :unit-of-work/status :open]]]]]
    :operation/ensures [:some :on-workstream/workstream
                        [:and [:= :workstream/closed? true] [:not [:some :workstream/watches true]]]]
    :operation/enacts {:command :close-workstream}}

   {:operation/name :workstream/reopen
    :operation/by :person
    :operation/input :on-workstream
    :operation/on :on-workstream/workstream
    :operation/requires [:some :on-workstream/workstream [:= :workstream/closed? true]]
    :operation/ensures [:some :on-workstream/workstream [:= :workstream/closed? false]]
    :operation/enacts {:command :reopen-workstream}}

   {:operation/name :workstream/hand-over
    :operation/by :conductor
    :operation/input :summary
    :operation/on :summary/workstream
    :operation/requires [:some :summary/workstream [:= :workstream/closed? false]]
    :operation/ensures [:some :summary/workstream [:some :workstream/inbox [:= :inbox-item/kind :hand-over]]]
    :operation/enacts {:command :hand-over :keys {:summary/text :summary}}}

   {:operation/name :unit-of-work/open
    :operation/by :conductor
    :operation/input :open-unit
    :operation/on :open-unit/workstream
    :operation/requires [:some :open-unit/workstream [:= :workstream/closed? false]]
    :operation/ensures [:some :open-unit/unit
                        [:and [:= :unit-of-work/status :open] [:= :unit-of-work/held? false] [:= :unit-of-work/landing? false]
                         [:some :unit-of-work/session [:= :session/status :none]]
                         [:= :unit-of-work/goal [:param :open-unit/goal]]
                         [:= :unit-of-work/project [:param :open-unit/project]]]]
    :operation/enacts {:command :open-unit
                       :keys {:open-unit/unit :unit :open-unit/project :project :open-unit/goal :goal}}}

   {:operation/name :unit-of-work/retract
    :operation/by :conductor
    :operation/input :on-unit
    :operation/on :on-unit/unit
    :operation/requires [:some :on-unit/unit [:and [:= :unit-of-work/status :open]
                                              [:not [:some :unit-of-work/jobs active-job]]]]
    :operation/ensures [:some :on-unit/unit [:= :unit-of-work/status :retracted]]
    :operation/enacts {:command :retract-unit-goal :keys {:on-unit/unit :unit}}}

   {:operation/name :unit-of-work/hold
    :operation/by :person
    :operation/input :on-unit
    :operation/on :on-unit/unit
    :operation/requires [:some :on-unit/unit [:= :unit-of-work/held? false]]
    :operation/ensures [:some :on-unit/unit [:and [:= :unit-of-work/held? true]
                                             [:not [:some :unit-of-work/jobs active-job]]]]
    :operation/enacts {:command :hold-unit :keys {:on-unit/unit :unit}}}

   {:operation/name :unit-of-work/release
    :operation/by :person
    :operation/input :on-unit
    :operation/on :on-unit/unit
    :operation/requires [:some :on-unit/unit [:= :unit-of-work/held? true]]
    :operation/ensures [:some :on-unit/unit [:= :unit-of-work/held? false]]
    :operation/enacts {:command :release-unit :keys {:on-unit/unit :unit}}}

   {:operation/name :unit-of-work/record-unknown
    :operation/by :conductor
    :operation/input :unknown-key
    :operation/on :unknown-key/unit
    :operation/requires [:not [:some :unknown-key/unit
                               [:some :unit-of-work/unknowns [:= :unknown/key [:param :unknown-key/key]]]]]
    :operation/ensures [:some :unknown-key/unit
                        [:some :unit-of-work/unknowns [:= :unknown/key [:param :unknown-key/key]]]]
    :operation/enacts {:command :record-unknown :keys {:unknown-key/unit :unit :unknown-key/key :key}}}

   {:operation/name :unit-of-work/settle-unknown
    :operation/by :conductor
    :operation/input :unknown-key
    :operation/on :unknown-key/unit
    :operation/requires [:some :unknown-key/unit
                         [:some :unit-of-work/unknowns [:= :unknown/key [:param :unknown-key/key]]]]
    :operation/ensures [:not [:some :unknown-key/unit
                              [:some :unit-of-work/unknowns [:= :unknown/key [:param :unknown-key/key]]]]]
    :operation/enacts {:command :settle-unknown
                       :keys {:unknown-key/unit :unit :unknown-key/key :key :unknown-key/how :how}}}

   {:operation/name :unit-of-work/set-landing-order
    :operation/by :conductor
    :operation/input :set-landing-order
    :operation/on :set-landing-order/after
    ;; one pair names two UnitOfWorks, and one UnitOfWork before itself is a cycle; a UnitOfWork already landing is
    ;; never put after one that has not merged
    :operation/requires [:and
                         [:not [:= [:param :set-landing-order/before] [:param :set-landing-order/after]]]
                         [:not [:and [:some :set-landing-order/after [:= :unit-of-work/landing? true]]
                                [:some :set-landing-order/before [:not [:= :unit-of-work/status :merged]]]]]]
    :operation/ensures [:some :set-landing-order/after
                        [:some :unit-of-work/preceded-by
                         [:some :precedence/before [:= :unit-of-work/id [:param :set-landing-order/before]]]]]
    :operation/enacts {:command :set-landing-order :pair [:set-landing-order/before :set-landing-order/after]}}

   {:operation/name :unit-of-work/begin-landing
    :operation/by :conductor
    :operation/input :on-unit
    :operation/on :on-unit/unit
    :operation/requires [:some :on-unit/unit
                         [:and [:= :unit-of-work/status :open]
                          [:not [:some :unit-of-work/preceded-by
                                 [:some :precedence/before [:not [:= :unit-of-work/status :merged]]]]]]]
    :operation/ensures [:some :on-unit/unit [:= :unit-of-work/landing? true]]
    :operation/enacts {:command :begin-landing :keys {:on-unit/unit :unit}}}

   {:operation/name :unit-of-work/merge
    :operation/by :control
    :operation/input :on-unit
    :operation/on :on-unit/unit
    ;; an observed fact: recorded whatever the landing order, and it leaves a running job running
    :operation/requires [:some :on-unit/unit [:= :unit-of-work/status :open]]
    :operation/ensures [:some :on-unit/unit [:and [:= :unit-of-work/status :merged] [:= :unit-of-work/landing? false]]]
    :operation/enacts {:command :record-merge :keys {:on-unit/unit :unit}}}

   ;; ── a UnitOfWork's session, as control reports it ──

   {:operation/name :session/came-up
    :operation/by :control
    :operation/input :session-came-up
    :operation/on :session-came-up/unit
    :operation/requires true
    ;; control brings an owed session up at the cwd the core holds for it, once it holds one
    ;; (`sessions-owed` hands it on, and a lost session keeps its worktree): the same session
    :operation/assumes [:and [:some :session-came-up/unit owed-up]
                        [:not [:some :session-came-up/unit
                               [:some :unit-of-work/session [:and [:not [:= :session/cwd nil]]
                                                     [:not [:= :session/cwd [:param :session-came-up/cwd]]]]]]]]
    :operation/ensures [:some :session-came-up/unit
                        [:some :unit-of-work/session [:and [:= :session/status :ready]
                                              [:= :session/cwd [:param :session-came-up/cwd]]]]]
    :operation/enacts {:command :record-provision-outcome
                       :keys {:session-came-up/unit :unit :session-came-up/cwd :cwd}
                       :const {:want :up :outcome :done :attempt "p"}}}

   {:operation/name :session/failed
    :operation/by :control
    :operation/input :session-failed
    :operation/on :session-failed/unit
    ;; giving up is on the want the core holds now
    :operation/requires [:or [:= [:param :session-failed/gave-up?] false]
                         [:some :session-failed/unit [:= :unit-of-work/session-want [:param :session-failed/want]]]]
    :operation/assumes [:or
                        [:and [:= [:param :session-failed/want] :up] [:some :session-failed/unit owed-up]]
                        [:and [:= [:param :session-failed/want] :stopped] [:some :session-failed/unit owed-stopped]]
                        [:and [:= [:param :session-failed/want] :destroyed] [:some :session-failed/unit owed-destroyed]]]
    :operation/ensures [:some :session-failed/unit [:some :unit-of-work/session [:= :session/status :failed]]]
    :operation/enacts {:command :record-provision-outcome
                       :keys {:session-failed/unit :unit :session-failed/want :want
                              :session-failed/gave-up? :gave-up?}
                       :const {:outcome :failed :attempt "p"}}}

   {:operation/name :session/stopped
    :operation/by :control
    :operation/input :on-unit
    :operation/on :on-unit/unit
    :operation/requires true
    :operation/assumes [:some :on-unit/unit owed-stopped]
    :operation/ensures [:some :on-unit/unit [:some :unit-of-work/session [:= :session/status :stopped]]]
    :operation/enacts {:command :record-provision-outcome :keys {:on-unit/unit :unit}
                       :const {:want :stopped :outcome :done :attempt "p"}}}

   {:operation/name :session/destroyed
    :operation/by :control
    :operation/input :session-destroyed
    :operation/on :session-destroyed/unit
    :operation/requires true
    :operation/assumes [:some :session-destroyed/unit owed-destroyed]
    :operation/ensures [:some :session-destroyed/unit
                        [:some :unit-of-work/session [:in :session/status [:destroyed :refused]]]]
    :operation/enacts {:command :record-provision-outcome :keys {:session-destroyed/unit :unit}
                       :const {:want :destroyed :outcome :done :attempt "p"}
                       :when {:session-destroyed/refused? {:outcome :refused}}}}

   {:operation/name :session/lost
    :operation/by :control
    :operation/input :on-unit
    :operation/on :on-unit/unit
    :operation/requires [:some :on-unit/unit
                         [:and [:some :unit-of-work/session [:= :session/status :ready]]
                          [:not [:some :unit-of-work/jobs [:= :job/status :running]]]]]
    :operation/ensures [:some :on-unit/unit [:some :unit-of-work/session [:= :session/status :none]]]
    :operation/enacts {:command :record-session-lost :keys {:on-unit/unit :unit}}}

   {:operation/name :session/retry
    :operation/by :conductor
    :operation/input :retry-provision
    :operation/on :retry-provision/unit
    ;; a retried bring-up waits on a readiness watch, one per UnitOfWork: an open one is the wake, and
    ;; none is set beside it; a retried teardown waits on nothing
    :operation/requires [:some :retry-provision/unit
                         [:and [:some :unit-of-work/session [:= :session/status :failed]]
                          [:or [:not [:= :unit-of-work/session-want :up]]
                               readiness-watched
                               [:some :unit-of-work/workstream room-for-a-watch]]]]
    :operation/ensures [:some :retry-provision/unit
                        [:or [:and [:= :unit-of-work/session-want :up]
                              [:some :unit-of-work/session [:= :session/status :none]] readiness-watched]
                             [:and [:not [:= :unit-of-work/session-want :up]]
                              [:some :unit-of-work/session [:= :session/status :failed]]]]]
    :operation/enacts {:command :retry-provision
                       :keys {:retry-provision/unit :unit :retry-provision/now :now}}}

   ;; ── jobs ──

   {:operation/name :job/start-in-unit
    :operation/by :conductor
    :operation/input :start-unit-job
    :operation/on :start-unit-job/unit
    :operation/requires [:some :start-unit-job/unit unit-startable]
    :operation/ensures [:some :start-unit-job/job
                        [:and [:= :job/status :running] [:= :job/latest-attempt 1]
                         [:= :job/unit-of-work [:param :start-unit-job/unit]]
                         [:= :job/cwd [:path :job/unit-of-work :unit-of-work/session :session/cwd]]]]
    :operation/enacts {:command :start-job
                       :keys {:start-unit-job/job :job :start-unit-job/unit :unit
                              :start-unit-job/instructions [:spec :instructions]}}}

   {:operation/name :job/start-conductor
    :operation/by :control
    :operation/input :start-conductor-job
    :operation/on :start-conductor-job/workstream
    :operation/requires [:some :start-conductor-job/workstream
                         [:and [:= :workstream/closed? false] no-conductor-running]]
    ;; it hears the whole inbox, which leaves it
    :operation/ensures [:and [:some :start-conductor-job/job [:and [:= :job/status :running] [:= :job/unit-of-work nil]]]
                        [:some :start-conductor-job/workstream [:not [:some :workstream/inbox true]]]]
    :operation/enacts {:command :start-job
                       :keys {:start-conductor-job/job :job
                              :start-conductor-job/instructions [:spec :instructions]}
                       :stamp :hears-the-inbox}}

   {:operation/name :job/ended
    :operation/by :job
    :operation/input :job-ended
    :operation/on :job-ended/job
    :operation/requires [:some :job-ended/job reportable]
    ;; a running job takes the outcome; a cancelled one only records its Attempt's exit
    :operation/ensures [:some :job-ended/job
                        [:and [:= :job/exited [:path :job/latest-attempt]]
                         [:or [:and [:= [:before :job/status] :running]
                               [:= :job/status [:param :job-ended/outcome]]]
                              [:and [:= [:before :job/status] :cancelled] [:= :job/status :cancelled]]]]]
    :operation/enacts {:command :record-outcome
                       :keys {:job-ended/job :job :job-ended/outcome :outcome
                              :job-ended/actions-unknown? :actions-unknown?}}}

   {:operation/name :job/asked
    :operation/by :job
    :operation/input :job-asked
    :operation/on :job-asked/job
    :operation/requires [:some :job-asked/job reportable]
    :operation/ensures [:some :job-asked/job
                        [:or [:and [:= [:before :job/status] :running] [:= :job/status :asked]
                              [:= :job/call [:param :job-asked/call]]]
                             [:and [:= [:before :job/status] :cancelled] [:= :job/status :cancelled]]]]
    :operation/enacts {:command :record-outcome
                       :keys {:job-asked/job :job :job-asked/call :call}
                       :const {:outcome :asked}}}

   {:operation/name :job/asked-malformed
    :operation/by :job
    :operation/input :job-asked-malformed
    :operation/on :job-asked-malformed/job
    :operation/requires [:some :job-asked-malformed/job reportable]
    ;; the question never reaches anyone: the job that wrote it failed
    :operation/ensures [:some :job-asked-malformed/job
                        [:or [:and [:= [:before :job/status] :running] [:= :job/status :failed]]
                             [:and [:= [:before :job/status] :cancelled] [:= :job/status :cancelled]]]]
    :operation/enacts {:command :record-outcome
                       :keys {:job-asked-malformed/job :job
                              :job-asked-malformed/question [:call :question]}
                       :const {:outcome :asked :call {:id "c-bad"}}}}

   {:operation/name :job/answer-call
    :operation/by :conductor
    :operation/input :answer-call
    :operation/on :answer-call/job
    ;; the conductor disposes of a UnitOfWork's call that no operator ask binds; its own goes to the person
    :operation/requires [:some :answer-call/job
                         [:and [:= :job/status :asked] [:not [:= :job/unit-of-work nil]] unbound]]
    :operation/ensures [:some :answer-call/job [:and [:= :job/status :resolved] [:= :job/call nil]]]
    :operation/enacts {:command :answer-call :keys {:answer-call/job :job :answer-call/answer :answer}}}

   {:operation/name :job/return-call
    :operation/by :conductor
    :operation/input :answer-call
    :operation/on :answer-call/job
    :operation/requires [:some :answer-call/job
                         [:and [:= :job/status :asked] [:not [:= :job/unit-of-work nil]] unbound]]
    :operation/ensures [:some :answer-call/job [:and [:= :job/status :resolved] [:= :job/call nil]]]
    :operation/enacts {:command :return-call
                       :keys {:answer-call/job :job :answer-call/answer :instructions}}}

   {:operation/name :job/resume
    :operation/by :conductor
    :operation/input :on-job
    :operation/on :on-job/job
    :operation/requires [:some :on-job/job
                         [:and [:= :job/status :resolved]
                          [:or [:and [:= :job/unit-of-work nil] [:some :job/workstream no-conductor-running]]
                               [:some :job/unit-of-work [:and [:= :unit-of-work/held? false] unit-free-of-asks
                                                 [:= :unit-of-work/unknowns []]
                                                 [:some :unit-of-work/session [:= :session/status :ready]]]]]]]
    :operation/ensures [:some :on-job/job
                        [:and [:= :job/status :running] [:= :job/latest-attempt [:+ [:before :job/latest-attempt] 1]]]]
    :operation/enacts {:command :resume-job :keys {:on-job/job :job}}}

   ;; ── asking the person ──

   {:operation/name :operator-ask/raise
    :operation/by :conductor
    :operation/input :raise-operator-ask
    :operation/on :raise-operator-ask/binds
    :operation/requires [:and [:some :raise-operator-ask/binds [:and [:= :job/status :asked] unbound]]
                         [:or [:= [:param :raise-operator-ask/concerns] nil]
                              [:some :raise-operator-ask/concerns [:= :unit-of-work/status :open]]]]
    :operation/ensures [:and [:some :raise-operator-ask/ask [:= :operator-ask/status :open]]
                        [:some :raise-operator-ask/binds
                         [:some :job/bindings [:= :binding/ask [:param :raise-operator-ask/ask]]]]]
    :operation/enacts {:command :raise-operator-ask
                       :keys {:raise-operator-ask/ask :ask :raise-operator-ask/binds :binds
                              :raise-operator-ask/concerns :concerns :raise-operator-ask/content :content}
                       :vector #{:binds}}}

   {:operation/name :operator-ask/raise-on-two
    :operation/by :conductor
    :operation/input :raise-on-two
    :operation/on :raise-on-two/binds
    ;; the conductor's own call is bound alone
    :operation/requires [:and [:some :raise-on-two/binds [:and [:= :job/status :asked] unbound]]
                         [:some :raise-on-two/also [:and [:= :job/status :asked] unbound]]
                         [:or [:= [:param :raise-on-two/binds] [:param :raise-on-two/also]]
                              [:and [:some :raise-on-two/binds [:not [:= :job/unit-of-work nil]]]
                               [:some :raise-on-two/also [:not [:= :job/unit-of-work nil]]]]]]
    :operation/ensures [:some :raise-on-two/ask [:= :operator-ask/status :open]]
    :operation/enacts {:command :raise-operator-ask
                       :keys {:raise-on-two/ask :ask :raise-on-two/content :content}
                       :binds [:raise-on-two/binds :raise-on-two/also]}}

   {:operation/name :operator-ask/answer
    :operation/by :person
    :operation/input :answer-operator-ask
    :operation/on :answer-operator-ask/ask
    :operation/requires [:some :answer-operator-ask/ask [:= :operator-ask/status :open]]
    :operation/ensures [:some :answer-operator-ask/ask
                        [:and [:= :operator-ask/status :answered]
                         [:each-before :operator-ask/bindings [:some :binding/job [:= :job/status :resolved]]]]]
    :operation/enacts {:command :answer-operator-ask
                       :keys {:answer-operator-ask/ask :ask :answer-operator-ask/answer :answer
                              :answer-operator-ask/by :by}}}

   {:operation/name :operator-ask/withdraw
    :operation/by :person
    :operation/input :withdraw-operator-ask
    :operation/on :withdraw-operator-ask/ask
    :operation/requires [:some :withdraw-operator-ask/ask [:= :operator-ask/status :open]]
    :operation/ensures [:some :withdraw-operator-ask/ask [:= :operator-ask/status :withdrawn]]
    :operation/enacts {:command :withdraw-operator-ask
                       :keys {:withdraw-operator-ask/ask :ask :withdraw-operator-ask/reason :reason
                              :withdraw-operator-ask/by :by}}}

   {:operation/name :conductor/stop
    :operation/by :control
    :operation/input :raise-conductor-stop
    :operation/on :raise-conductor-stop/workstream
    :operation/requires [:some :raise-conductor-stop/workstream [:= :workstream/conductor-stopped? false]]
    :operation/ensures [:and [:some :raise-conductor-stop/workstream [:= :workstream/conductor-stopped? true]]
                        [:some :raise-conductor-stop/ask [:and [:= :operator-ask/status :open]
                                                          [:= :operator-ask/kind :conductor-stopped]]]]
    :operation/enacts {:command :raise-conductor-stop
                       :keys {:raise-conductor-stop/ask :ask :raise-conductor-stop/content :content}}}

   ;; ── watches ──

   {:operation/name :watch/set-on-session
    :operation/by :conductor
    :operation/input :set-session-watch
    :operation/on :set-session-watch/unit
    ;; a readiness watch on a UnitOfWork takes over the one already open on it, so it needs no room
    :operation/requires [:and
                         [:some :set-session-watch/workstream takes-watches]
                         [:or [:= [:param :set-session-watch/lapse-ms] nil]
                              [:<= [:param :set-session-watch/lapse-ms] 604800000]]
                         [:or [:and [:= [:param :set-session-watch/status] :ready]
                               [:some :set-session-watch/unit readiness-watched]]
                              [:some :set-session-watch/workstream room-for-a-watch]]]
    :operation/ensures [:some :set-session-watch/unit
                        [:some :unit-of-work/watches [:and [:= :watch/kind :session]
                                              [:= :watch/status [:param :set-session-watch/status]]]]]
    :operation/enacts {:command :set-watch
                       :keys {:set-session-watch/unit [:on :unit] :set-session-watch/status [:on :status]
                              :set-session-watch/by :by :set-session-watch/now :now
                              :set-session-watch/lapse-ms :lapse-ms}
                       :const {:on {:kind :session} :why "w"}}}

   {:operation/name :watch/set-on-claim
    :operation/by :conductor
    :operation/input :set-claim-watch
    :operation/on :set-claim-watch/workstream
    :operation/requires [:and
                         [:some :set-claim-watch/workstream [:and takes-watches room-for-a-watch]]
                         [:or [:= [:param :set-claim-watch/lapse-ms] nil]
                              [:<= [:param :set-claim-watch/lapse-ms] 604800000]]]
    :operation/ensures [:some :set-claim-watch/workstream
                        [:some :workstream/watches [:= :watch/kind :review-claim-free]]]
    :operation/enacts {:command :set-watch
                       :keys {:set-claim-watch/by :by :set-claim-watch/now :now
                              :set-claim-watch/lapse-ms :lapse-ms}
                       :const {:on {:kind :review-claim-free} :why "w"}}}

   {:operation/name :watch/withdraw
    :operation/by :conductor
    :operation/input :on-watch
    :operation/on :on-watch/watch
    :operation/requires true
    :operation/ensures [:not [:some :on-watch/watch true]]
    :operation/enacts {:command :withdraw-watch :keys {:on-watch/watch :watch}}}

   {:operation/name :watch/fire
    :operation/by :control
    :operation/input :fire-watch
    :operation/on :fire-watch/watch
    ;; lapsed once its lapse has come; fired when the core, deciding it again over the
    ;; workstream's own state, finds it holds
    :operation/requires [:some :fire-watch/watch
                         [:or [:and [:= [:param :fire-watch/how] :lapsed]
                               [:<= :watch/lapses-at [:param :fire-watch/now]]]
                              [:and [:= [:param :fire-watch/how] :fired] [:= :watch/elsewhere? false]
                               [:or [:and [:= :watch/kind :session] [:= :watch/status :ready]
                                     [:some :watch/unit-of-work [:some :unit-of-work/session [:= :session/status :ready]]]]
                                    [:and [:= :watch/kind :session] [:= :watch/status :failed]
                                     [:some :watch/unit-of-work [:some :unit-of-work/session [:= :session/status :failed]]]]
                                    [:and [:= :watch/kind :review-claim-free]
                                     [:some :watch/workstream [:not [:some :workstream/review-claim true]]]]]]]]
    :operation/ensures [:not [:some :fire-watch/watch true]]
    :operation/enacts {:command :fire-watch
                       :keys {:fire-watch/watch :watch :fire-watch/how :how :fire-watch/now :now}}}

   ;; ── grants ──

   {:operation/name :grant/give
    :operation/by :person
    :operation/input :grant-kind
    :operation/on :grant-kind/workstream
    :operation/requires [:not [:some :grant-kind/workstream
                               [:some :workstream/grants [:= :grant/kind [:param :grant-kind/kind]]]]]
    :operation/ensures [:some :grant-kind/workstream
                        [:some :workstream/grants [:= :grant/kind [:param :grant-kind/kind]]]]
    :operation/enacts {:command :give-grant :keys {:grant-kind/kind :grant} :const {:by "p"}}}

   {:operation/name :grant/spend
    :operation/by :conductor
    :operation/input :grant-kind
    :operation/on :grant-kind/workstream
    :operation/requires [:some :grant-kind/workstream
                         [:some :workstream/grants [:= :grant/kind [:param :grant-kind/kind]]]]
    :operation/ensures [:not [:some :grant-kind/workstream
                              [:some :workstream/grants [:= :grant/kind [:param :grant-kind/kind]]]]]
    :operation/enacts {:command :spend-grant :keys {:grant-kind/kind :grant}}}

   ;; ── what the conductor hears and says ──

   {:operation/name :chat/post
    :operation/by :person
    :operation/input :post-chat
    :operation/on :post-chat/workstream
    :operation/requires [:not [:some :post-chat/workstream
                               [:some :workstream/chat [:= :chat-message/id [:param :post-chat/message]]]]]
    :operation/ensures [:some :post-chat/workstream
                        [:some :workstream/chat [:and [:= :chat-message/id [:param :post-chat/message]]
                                                 [:= :chat-message/from :person]]]]
    :operation/enacts {:command :post-chat :keys {:post-chat/message :message :post-chat/text :text}}}

   {:operation/name :chat/reply
    :operation/by :conductor
    :operation/input :reply-chat
    :operation/on :reply-chat/job
    :operation/requires [:and
                         [:not [:some :reply-chat/workstream
                                [:some :workstream/chat [:= :chat-message/id [:param :reply-chat/message]]]]]
                         [:some :reply-chat/job [:and [:= :job/status :running] [:= :job/unit-of-work nil]]]]
    :operation/ensures [:some :reply-chat/workstream
                        [:some :workstream/chat [:and [:= :chat-message/id [:param :reply-chat/message]]
                                                 [:= :chat-message/from :conductor]]]]
    :operation/enacts {:command :reply-chat
                       :keys {:reply-chat/message :message :reply-chat/text :text :reply-chat/job :job}}}

   {:operation/name :notice/post
    :operation/by :control
    :operation/input :post-notice
    :operation/on :post-notice/workstream
    :operation/requires [:some :post-notice/workstream
                         [:and [:= :workstream/closed? false]
                          [:not [:some :workstream/notices [:= :notice/id [:param :post-notice/notice]]]]]]
    :operation/ensures [:some :post-notice/workstream
                        [:some :workstream/notices [:= :notice/id [:param :post-notice/notice]]]]
    :operation/enacts {:command :post-notice :keys {:post-notice/notice :notice :post-notice/text :text}}}

   {:operation/name :workstream/record-arrival
    :operation/by :control
    :operation/input :summary
    :operation/on :summary/workstream
    :operation/requires [:some :summary/workstream [:= :workstream/closed? false]]
    :operation/ensures [:some :summary/workstream [:some :workstream/inbox [:= :inbox-item/kind :arrival]]]
    :operation/enacts {:command :record-arrival :keys {:summary/text :summary} :const {:arrival "a1"}}}

   ;; ── the review claim ──

   {:operation/name :review-claim/take
    :operation/by :control
    :operation/input :take-review-claim
    :operation/on :take-review-claim/workstream
    ;; its holder taking it again is granted again: a lost reply asked again must not read as refused
    :operation/requires [:some :take-review-claim/workstream
                         [:and recorded
                          [:or [:not [:some :workstream/review-claim true]]
                               [:some :workstream/review-claim
                                [:= :review-claim/loop [:param :take-review-claim/loop]]]]]]
    ;; a renewal is control's to hold: the claim keeps the lease it was taken under
    :operation/ensures [:some :take-review-claim/workstream
                        [:and [:some :workstream/review-claim
                               [:= :review-claim/loop [:param :take-review-claim/loop]]]
                         [:or [:= [:path :workstream/review-claim] [:before :workstream/review-claim]]
                              [:some :workstream/review-claim
                               [:= :review-claim/lease-until [:+ [:param :take-review-claim/now] 50]]]]]]
    :operation/enacts {:command :take-review-claim
                       :keys {:take-review-claim/loop :loop :take-review-claim/kind :kind
                              :take-review-claim/now :now}
                       :const {:target nil :lease-ms 50}}}

   {:operation/name :review-claim/renew
    :operation/by :control
    :operation/input :review-claim-loop
    :operation/on :review-claim-loop/workstream
    :operation/requires [:some :review-claim-loop/workstream
                         [:some :workstream/review-claim
                          [:= :review-claim/loop [:param :review-claim-loop/loop]]]]
    ;; the renewed lease is control's; the claim the workstream holds is unchanged
    :operation/ensures [:some :review-claim-loop/workstream
                        [:= [:path :workstream/review-claim] [:before :workstream/review-claim]]]
    :operation/enacts {:command :renew-review-claim
                       :keys {:review-claim-loop/loop :loop :review-claim-loop/now :now}
                       :const {:lease-ms 50}}}

   {:operation/name :review-claim/release
    :operation/by :control
    :operation/input :review-claim-loop
    :operation/on :review-claim-loop/workstream
    :operation/requires [:some :review-claim-loop/workstream
                         [:some :workstream/review-claim
                          [:= :review-claim/loop [:param :review-claim-loop/loop]]]]
    :operation/ensures [:not [:some :review-claim-loop/workstream [:some :workstream/review-claim true]]]
    :operation/enacts {:command :release-review-claim :keys {:review-claim-loop/loop :loop}}}

   {:operation/name :review-claim/lapse
    :operation/by :control
    :operation/input :lapse-review-claim
    :operation/on :lapse-review-claim/workstream
    ;; refused once the lease was renewed since control read it, or before it has passed
    :operation/requires [:some :lapse-review-claim/workstream
                         [:some :workstream/review-claim
                          [:and [:= :review-claim/loop [:param :lapse-review-claim/loop]]
                           [:or [:= [:param :lapse-review-claim/until] nil]
                                [:= :review-claim/lease-until [:param :lapse-review-claim/until]]]
                           [:<= :review-claim/lease-until [:param :lapse-review-claim/now]]]]]
    :operation/ensures [:not [:some :lapse-review-claim/workstream [:some :workstream/review-claim true]]]
    :operation/enacts {:command :lapse-review-claim
                       :keys {:lapse-review-claim/loop :loop :lapse-review-claim/until :until
                              :lapse-review-claim/now :now}
                       :stamp :the-held-lease}}

   ;; ── main moving, and rebases onto it ──

   {:operation/name :project/note-main-moved
    :operation/by :control
    :operation/input :note-main-moved
    :operation/on :note-main-moved/project
    ;; ordered by observation alone: an older observation arriving late replaces nothing
    :operation/requires [:and [:some :note-main-moved/workstream [:= :workstream/closed? false]]
                         [:not [:some :note-main-moved/project
                                [:>= :project/main-observed-at [:param :note-main-moved/observed-at]]]]]
    :operation/ensures [:some :note-main-moved/project
                        [:and [:= :project/main [:param :note-main-moved/commit]]
                         [:at-most 1 :project/inbox [:= :inbox-item/kind :main-moved]]]]
    :operation/enacts {:command :note-main-moved
                       :keys {:note-main-moved/project :project :note-main-moved/commit :commit
                              :note-main-moved/observed-at :observed-at}
                       :const {:holding []}}}

   {:operation/name :unit-of-work/record-rebase
    :operation/by :job
    :operation/input :record-rebase
    :operation/on :record-rebase/unit
    ;; onto exactly the main its project has noted
    :operation/requires [:some :record-rebase/unit
                         [:and [:some :unit-of-work/workstream recorded]
                          [:some :unit-of-work/project [:= :project/main [:param :record-rebase/onto]]]]]
    :operation/ensures [:some :record-rebase/unit
                        [:or [:and [:= [:param :record-rebase/failed?] false]
                              [:= :unit-of-work/base [:param :record-rebase/onto]]]
                             [:and [:= [:param :record-rebase/failed?] true]
                              [:= :unit-of-work/rebase-failed [:param :record-rebase/onto]]]]]
    :operation/enacts {:command :record-rebase
                       :keys {:record-rebase/unit :unit :record-rebase/onto :onto}
                       :const {:at "t"}
                       :when {:record-rebase/failed? {:command :record-rebase-failed
                                                      :reason "checks failed"}}}}])

;; ── the invariants ──────────────────────────────────────────────────────────
;;
;; Every one of `nido.core.domain/violations`, each declared on the entity it is about and named
;; by the core's word for it in :invariant/system, so the two checks are held to each other.

(def invariants
  [{:invariant/name :job/call-iff-asked
    :invariant/on :job
    :invariant/holds [:or [:and [:= :job/status :asked] [:not [:= :job/call nil]]]
                      [:and [:not [:= :job/status :asked]] [:= :job/call nil]]]
    :invariant/system :ask-without-asked-job}

   {:invariant/name :job/status-agrees-with-machine
    :invariant/on :job
    :invariant/holds [:or [:= :job/machine nil]
                      [:and [:in :job/status [:completed :failed :cancelled]]
                       [:in :job/machine [:succeeded :failed :aborted :cancelled]]]
                      [:and [:not [:in :job/status [:completed :failed :cancelled]]]
                       [:not [:in :job/machine [:succeeded :failed :aborted :cancelled]]]]]
    :invariant/system :status-disagrees-with-machine}

   {:invariant/name :unit-of-work/one-active-job
    :invariant/on :unit-of-work
    :invariant/holds [:at-most 1 :unit-of-work/jobs active-job]
    :invariant/system :unit-has-two-active-jobs}

   {:invariant/name :workstream/one-running-conductor-job
    :invariant/on :workstream
    :invariant/holds [:at-most 1 :workstream/jobs [:and [:= :job/unit-of-work nil] [:= :job/status :running]]]
    :invariant/system :conductor-has-two-running-jobs}

   {:invariant/name :binding/open-binds-an-asked-call
    :invariant/on :binding
    :invariant/holds [:or [:not [:some :binding/ask [:= :operator-ask/status :open]]]
                      [:some :binding/job [:= :job/status :asked]]]
    :invariant/system :open-ask-binds-resolved-call}

   {:invariant/name :operator-ask/open-binds-a-call
    :invariant/on :operator-ask
    :invariant/holds [:or [:not [:= :operator-ask/status :open]] [:= :operator-ask/kind :conductor-stopped]
                      [:some :operator-ask/bindings true]]
    :invariant/system :open-ask-binds-nothing}

   {:invariant/name :job/runs-in-its-units-session
    :invariant/on :job
    :invariant/holds [:or [:= :job/unit-of-work nil] [:not [:= :job/status :running]]
                      [:and [:some :job/unit-of-work [:some :unit-of-work/session [:= :session/status :ready]]]
                       [:= :job/cwd [:path :job/unit-of-work :unit-of-work/session :session/cwd]]]]
    :invariant/system :unit-job-outside-its-session}

   {:invariant/name :job/bound-once
    :invariant/on :job
    :invariant/holds [:at-most 1 :job/bindings [:some :binding/ask [:= :operator-ask/status :open]]]
    :invariant/system :call-bound-twice}

   {:invariant/name :unit-of-work/held-runs-nothing
    :invariant/on :unit-of-work
    :invariant/holds [:or [:= :unit-of-work/held? false] [:not [:some :unit-of-work/jobs active-job]]]
    :invariant/system :held-unit-has-active-job}

   {:invariant/name :unit-of-work/lands-after-its-predecessors
    :invariant/on :unit-of-work
    :invariant/holds [:or [:= :unit-of-work/landing? false]
                      [:not [:some :unit-of-work/preceded-by [:some :precedence/before [:not [:= :unit-of-work/status :merged]]]]]]
    :invariant/system :landed-before-predecessor}

   {:invariant/name :workstream/closed-has-no-open-unit
    :invariant/on :workstream
    :invariant/holds [:or [:= :workstream/closed? false] [:not [:some :workstream/units-of-work [:= :unit-of-work/status :open]]]]
    :invariant/system :closed-with-open-unit}

   {:invariant/name :operator-ask/holds-its-units-still
    :invariant/on :operator-ask
    :invariant/holds [:or [:not [:= :operator-ask/status :open]] [:= :operator-ask/kind :conductor-stopped]
                      [:and
                       [:or [:= :operator-ask/concerns nil]
                            [:some :operator-ask/concerns [:not [:some :unit-of-work/jobs [:= :job/status :running]]]]]
                       [:or [:not [:= :operator-ask/concerns nil]]
                            [:some :operator-ask/workstream
                             [:not [:some :workstream/jobs [:and [:not [:= :job/unit-of-work nil]]
                                                            [:= :job/status :running]]]]]]
                       [:not [:some :operator-ask/bindings
                              [:some :binding/job [:some :job/unit-of-work [:some :unit-of-work/jobs [:= :job/status :running]]]]]]]]
    :invariant/system :ask-concerns-a-running-unit}

   {:invariant/name :hearing/heard-once
    :invariant/on :hearing
    :invariant/holds [:or [:not [:some :hearing/job [:and [:= :job/unit-of-work nil] active-job]]]
                      [:not [:some :hearing/item true]]]
    :invariant/system :heard-twice}

   {:invariant/name :workstream/closed-has-no-watch
    :invariant/on :workstream
    :invariant/holds [:or [:= :workstream/closed? false] [:not [:some :workstream/watches true]]]
    :invariant/system :closed-with-open-watch}

   {:invariant/name :workstream/at-most-eight-watches
    :invariant/on :workstream
    :invariant/holds [:at-most 8 :workstream/watches true]
    :invariant/system :too-many-watches}

   {:invariant/name :unit-of-work/one-readiness-watch
    :invariant/on :unit-of-work
    :invariant/holds [:at-most 1 :unit-of-work/watches [:and [:= :watch/kind :session] [:= :watch/status :ready]
                                                [:= :watch/elsewhere? false]]]
    :invariant/system :two-readiness-watches}

   {:invariant/name :watch/lapses-within-seven-days
    :invariant/on :watch
    :invariant/holds [:<= :watch/lapses-at [:+ [:path :watch/set-at] 604800000]]
    :invariant/system :watch-lapse-out-of-bounds}

   {:invariant/name :project/main-moved-heard-once
    :invariant/on :project
    :invariant/holds [:at-most 1 :project/inbox [:= :inbox-item/kind :main-moved]]
    :invariant/system :main-moved-twice}])

;; ── what is left out ────────────────────────────────────────────────────────

(def left-out
  "The core's commands no operation here declares, by why. Each is admitted by another stream
   than a workstream's, or needs a clock or a record the generated workstreams do not carry."
  {:other-streams
   {:why "admitted by a stream that is not a workstream: a UnitOfWork, a Session's, the operator's, a journal, a loop, the sources stream — each its own aggregate, to be declared beside this one"
    :commands #{:start-unit-of-work :open-journal :open-session :open-operator :commit-session-down
                :open-chat-enclosure :record-session-member :record-session-member-left
                :record-chat-conversation :append-record :open-loop :account-operator-day :end-loop
                :import-loop :record-running-sources :open-job}}
   :job-machine
   {:why "move a Job's machine, which a job has only when started under the writer's clock; the generated jobs start without one, as the property before this did"
    :commands #{:admit-job :starve-job :expire-job :record-attempt :record-stuck}}
   :ledger-and-identity
   {:why "append to or read the workstream's ledger of work records, whose entries this vocabulary does not declare yet"
    :commands #{:append-entry :revise-identity :send-back :wake-conductor :open-generation}}
   :runtime
   {:why "name the runtime a session runs on, which is the fleet's, not the workstream's"
    :commands #{:record-session-runtime}}})
