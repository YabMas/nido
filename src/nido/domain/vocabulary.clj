(ns nido.domain.vocabulary
  "Nido's domain, in Lexicon's words: what a workstream holds and what is done with it, as one
   vocabulary. The core keeps its own state shape (`nido.core.domain`), unqualified and keyed by
   what each fold needs; this is the conceptual reading of it, the words a person, a test and a
   design reading share. `nido.domain.operations` declares what may be done with them.

   Literal defs, so a tool reads the declarations from source as they evaluate (Lexicon's rule).
   Requires Lexicon alone: the Domain band depends on no band of nido's.

   Choices the core's state did not make for us:
   - SESSION is a value shape embedded in Unit, not an entity. In a workstream a unit's session
     has no identity of its own: it is born with the unit, its lifecycle is the unit's, and
     nothing else refers to it. (The runtime a session runs on is the fleet's, not this.)
   - BINDING is an entity: an operator ask binds a SET of calls, and a reference is to-one, so the
     binding of one call by one ask is the thing that has an identity. It is what lets the
     vocabulary say \"a call is bound by at most one open ask\".
   - HEARING likewise: a conductor job hears a set of inbox items.
   - PROJECT is an entity because a unit belongs to one and a project's noted main is the
     project's, read by every unit of it.
   - REVIEW CLAIM is a value embedded in Workstream: at most one is held, it has no identity
     beyond the loop holding it, and it ends when released or lapsed."
  (:require [lexicon.core :as lexicon]))

;; ── value shapes ─────────────────────────────────────────────────────────────

(def Session
  [:map {:lexicon/value true}
   [:session/status [:enum :none :ready :failed :stopped :destroyed :refused]]
   [:session/cwd {:optional true} [:maybe :string]]
   ;; the want control gave up on, owed nothing more until the want changes
   [:session/gave-up {:optional true} [:maybe [:enum :up :stopped :destroyed]]]])

(def Unknown
  "What a unit's job may have done that nobody has observed: a key, settled by observing it."
  [:map {:lexicon/value true}
   [:unknown/key :string]])

(def AskOption
  [:map {:lexicon/value true}
   [:ask-option/option [:string {:min 1 :max 12}]]
   [:ask-option/consequence [:string {:min 1 :max 12}]]])

(def AskContent
  "What a job or the conductor puts to someone: the question form the core holds an ask to
   (`ask-problems`) — one line of at most 240 characters ending in '?' — the context its answer
   depends on, and the options of the decision. Written as enums, so a generator draws only
   well-formed ones (malli generates `:re` only with test.chuck, which babashka lacks). The core names a call's content by `:id`; a value shape holds no id key, so
   the call it names is `call` here."
  [:map {:lexicon/value true}
   [:ask-content/call [:enum "c1" "c2" "c3" "c4"]]
   [:ask-content/question [:enum "Which way?" "Ship it now?"]]
   [:ask-content/explored [:string {:min 1 :max 20}]]
   [:ask-content/options [:vector {:min 1 :max 3} AskOption]]])

(def ReviewClaim
  "The review loop holding the workstream's review claim, and the lease it was taken under. A
   renewal moves the lease control holds, not this: the log records no renewal's lease."
  [:map {:lexicon/value true}
   [:review-claim/loop :string]
   [:review-claim/kind [:enum :diff-review :design-round]]
   [:review-claim/lease-until :int]])

;; ── entities ─────────────────────────────────────────────────────────────────

(def Workstream
  [:map
   [:workstream/id :string]
   [:workstream/created? :boolean]
   [:workstream/discarded? :boolean]
   [:workstream/closed? :boolean]
   ;; an open stop ask on the conductor: nothing wakes it until a person answers
   [:workstream/conductor-stopped? :boolean]
   [:workstream/review-claim {:optional true} [:maybe ReviewClaim]]
   [:workstream/units {:optional true :lexicon/many :unit/workstream} [:* :string]]
   [:workstream/jobs {:optional true :lexicon/many :job/workstream} [:* :string]]
   [:workstream/operator-asks {:optional true :lexicon/many :operator-ask/workstream} [:* :string]]
   [:workstream/watches {:optional true :lexicon/many :watch/workstream} [:* :string]]
   [:workstream/grants {:optional true :lexicon/many :grant/workstream} [:* :string]]
   [:workstream/chat {:optional true :lexicon/many :chat-message/workstream} [:* :string]]
   [:workstream/notices {:optional true :lexicon/many :notice/workstream} [:* :string]]
   [:workstream/inbox {:optional true :lexicon/many :inbox-item/workstream} [:* :string]]
   [:workstream/landing-order {:optional true :lexicon/many :precedence/workstream} [:* :string]]])

(def Project
  "A project units are opened in, and the newest main of it the workstream noted."
  [:map
   [:project/id :string]
   [:project/main {:optional true} [:maybe :string]]
   [:project/main-observed-at {:optional true} [:maybe :int]]
   [:project/units {:optional true :lexicon/many :unit/project} [:* :string]]
   [:project/inbox {:optional true :lexicon/many :inbox-item/project} [:* :string]]])

(def Unit
  [:map
   [:unit/id :string]
   [:unit/workstream {:lexicon/ref :workstream :lexicon/parent true} :string]
   [:unit/project {:lexicon/ref :project} :string]
   [:unit/goal :string]
   [:unit/status [:enum :open :merged :retracted :finished]]
   [:unit/held? :boolean]
   [:unit/landing? :boolean]
   [:unit/session Session]
   ;; what its session should be (`session-want`): it reads the workstream's closure too, which
   ;; :lexicon/derived cannot name (it lists attributes of the same entity only)
   [:unit/session-want {:lexicon/derived [:unit/status :unit/workstream]} [:enum :up :stopped :destroyed]]
   [:unit/unknowns [:vector Unknown]]
   ;; the main it was last brought onto, and the main its last failed rebase was tried against
   [:unit/base {:optional true} [:maybe :string]]
   [:unit/rebase-failed {:optional true} [:maybe :string]]
   [:unit/jobs {:optional true :lexicon/many :job/unit} [:* :string]]
   [:unit/concerning-asks {:optional true :lexicon/many :operator-ask/concerns} [:* :string]]
   [:unit/watches {:optional true :lexicon/many :watch/unit} [:* :string]]
   [:unit/preceded-by {:optional true :lexicon/many :precedence/after} [:* :string]]])

(def Job
  [:map
   [:job/id :string]
   [:job/workstream {:lexicon/ref :workstream :lexicon/parent true} :string]
   ;; nil: the workstream's conductor job
   [:job/unit {:lexicon/ref :unit} [:maybe :string]]
   [:job/status [:enum :running :asked :resolved :completed :failed :cancelled]]
   ;; how many Attempts it has had: 1 at start, one more per resumption
   [:job/attempt :int]
   ;; the latest Attempt whose exit is recorded: an Attempt is awaited while this differs
   [:job/exited {:optional true} [:maybe :int]]
   ;; where it runs: its unit's session's cwd when it started
   [:job/cwd {:optional true} [:maybe :string]]
   [:job/call {:optional true} [:maybe AskContent]]
   ;; the state of its machine, once the core admits Jobs (`:start-job` under a clock)
   [:job/machine {:optional true} [:maybe [:enum :pending :admitted :starved :held :succeeded
                                           :failed :aborted :cancelled]]]
   [:job/bindings {:optional true :lexicon/many :binding/job} [:* :string]]
   [:job/hearings {:optional true :lexicon/many :hearing/job} [:* :string]]])

(def OperatorAsk
  [:map
   [:operator-ask/id :string]
   [:operator-ask/workstream {:lexicon/ref :workstream :lexicon/parent true} :string]
   ;; nil: a question for the person; :conductor-stopped: the machine's own failure
   [:operator-ask/kind {:optional true} [:maybe [:enum :conductor-stopped]]]
   [:operator-ask/status [:enum :open :answered :withdrawn]]
   ;; the unit it holds still; nil holds every unit of the workstream
   [:operator-ask/concerns {:lexicon/ref :unit} [:maybe :string]]
   [:operator-ask/content AskContent]
   [:operator-ask/bindings {:optional true :lexicon/many :binding/ask} [:* :string]]])

(def Binding
  "One call an operator ask binds: answered or withdrawn with the ask."
  [:map
   [:binding/id :string]
   [:binding/ask {:lexicon/ref :operator-ask :lexicon/parent true} :string]
   [:binding/job {:lexicon/ref :job} :string]])

(def Grant
  "What the person granted the workstream and it has not yet spent."
  [:map
   [:grant/id :string]
   [:grant/workstream {:lexicon/ref :workstream :lexicon/parent true} :string]
   [:grant/kind [:enum :merge :intent]]])

(def Watch
  "A standing wait: wake the conductor when its condition holds, or when it lapses."
  [:map
   [:watch/id :string]
   [:watch/workstream {:lexicon/ref :workstream :lexicon/parent true} :string]
   [:watch/kind [:enum :review-claim-free :session :entry :time :event]]
   ;; a :session watch: the unit whose session it waits on, and the status it waits for
   [:watch/unit {:lexicon/ref :unit} [:maybe :string]]
   [:watch/status {:optional true} [:maybe [:enum :none :ready :failed :stopped :destroyed :refused]]]
   ;; whether it is decided over another workstream's state
   [:watch/elsewhere? :boolean]
   [:watch/by [:enum :conductor :person :unit :core]]
   [:watch/set-at :int]
   [:watch/lapses-at :int]])

(def Precedence
  "One pair of the landing order: `after` lands only once `before` has merged."
  [:map
   [:precedence/id :string]
   [:precedence/workstream {:lexicon/ref :workstream :lexicon/parent true} :string]
   [:precedence/before {:lexicon/ref :unit} :string]
   [:precedence/after {:lexicon/ref :unit} :string]])

(def ChatMessage
  [:map
   [:chat-message/id :string]
   [:chat-message/workstream {:lexicon/ref :workstream :lexicon/parent true} :string]
   [:chat-message/from [:enum :person :conductor]]
   [:chat-message/job {:lexicon/ref :job} [:maybe :string]]])

(def Notice
  "Something nido observed and told the conductor, once per id for the workstream's life."
  [:map
   [:notice/id :string]
   [:notice/workstream {:lexicon/ref :workstream :lexicon/parent true} :string]])

(def InboxItem
  "Something the conductor has yet to hear."
  [:map
   [:inbox-item/id :string]
   [:inbox-item/workstream {:lexicon/ref :workstream :lexicon/parent true} :string]
   [:inbox-item/kind [:enum :job-ended :job-asked :unit-merged :unit-released :unit-ready :unknown
                      :session-failed :watch-fired :chat :notice :hand-over :arrival
                      :ask-answered :landing-granted :main-moved :woken :blocker-answered
                      :conductor-woken :other]]
   ;; a :main-moved item: the project whose main moved
   [:inbox-item/project {:lexicon/ref :project} [:maybe :string]]
   [:inbox-item/hearings {:optional true :lexicon/many :hearing/item} [:* :string]]])

(def Hearing
  "An inbox item a conductor job heard when it started: taken out of the inbox then."
  [:map
   [:hearing/id :string]
   [:hearing/job {:lexicon/ref :job :lexicon/parent true} :string]
   [:hearing/item {:lexicon/ref :inbox-item} :string]])

(def nido
  "Nido's domain vocabulary."
  (lexicon/vocabulary [Session Unknown AskOption AskContent ReviewClaim
                       Workstream Project Unit Job OperatorAsk Binding Grant Watch Precedence
                       ChatMessage Notice InboxItem Hearing]
                      {:name :nido}))
