(ns nido.domain.vocabulary
  "Nido's domain, in Lexicon's words: what a workstream holds and what is done with it, as one
   vocabulary. The core keeps its own state shape (`nido.core.domain`), unqualified and keyed by
   what each fold needs; this is the conceptual reading of it, the words a person, a test and a
   design reading share. `nido.domain.operations` declares what may be done with them.

   Literal defs, so a tool reads the declarations from source as they evaluate (Lexicon's rule).
   Requires Lexicon alone: the Domain band depends on no band of nido's.

   Its nouns are the Factory's (ws-20261205-0d3cbd: canvas/core/job.clj, canvas/core/domain.clj,
   canvas/claims/factory.clj): WorkStream, UnitOfWork, Job, Attempt, Session. Run and Turn name
   no entity: the core dropped them. Recipe and Pipeline are Factory words the workstream's state
   holds none of (a Recipe is what the owed verb reads, a Pipeline the queue in front of a
   JobType), so they are not declared here until the state holds them. Each entity is declared
   whole; a part of nido that needs only some of an entity declares its own view of it.

   Choices the core's state did not make for us:
   - SESSION is an entity: a UnitOfWork holds one, and so does every person's chat and session
     service the Factory owns by it. The core keys a session by its own stream; a UnitOfWork's
     state holds its session's status without an id, so a world names it by its UnitOfWork.
   - ATTEMPT is an entity: one execution of a Job, numbered within it, in an Enclosure of its own.
   - BINDING is an entity: an operator ask binds a SET of calls, and a reference is to-one, so the
     binding of one call by one ask is the thing that has an identity. It is what lets the
     vocabulary say \"a call is bound by at most one open ask\".
   - HEARING likewise: a conductor job hears a set of inbox items.
   - PROJECT is an entity because a UnitOfWork belongs to one and a project's noted main is the
     project's, read by every UnitOfWork of it.
   - REVIEW CLAIM is a value embedded in Workstream: at most one is held, it has no identity
     beyond the loop holding it, and it ends when released or lapsed."
  (:require [lexicon.core :as lexicon]))

;; ── value shapes ─────────────────────────────────────────────────────────────

(def Unknown
  "What a UnitOfWork's Job may have done that nobody has observed: a key, settled by observing it."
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
   [:workstream/units-of-work {:optional true :lexicon/many :unit-of-work/workstream} [:* :string]]
   [:workstream/jobs {:optional true :lexicon/many :job/workstream} [:* :string]]
   [:workstream/operator-asks {:optional true :lexicon/many :operator-ask/workstream} [:* :string]]
   [:workstream/watches {:optional true :lexicon/many :watch/workstream} [:* :string]]
   [:workstream/grants {:optional true :lexicon/many :grant/workstream} [:* :string]]
   [:workstream/chat {:optional true :lexicon/many :chat-message/workstream} [:* :string]]
   [:workstream/notices {:optional true :lexicon/many :notice/workstream} [:* :string]]
   [:workstream/inbox {:optional true :lexicon/many :inbox-item/workstream} [:* :string]]
   [:workstream/landing-order {:optional true :lexicon/many :precedence/workstream} [:* :string]]])

(def Project
  "A project UnitOfWorks are opened in, and the newest main of it the workstream noted. Its id is
   its name; the coordinator holds it as a keyword, the core's streams as a string."
  [:map
   [:project/id [:or :keyword :string]]
   [:project/main {:optional true} [:maybe :string]]
   [:project/main-observed-at {:optional true} [:maybe :int]]
   [:project/units-of-work {:optional true :lexicon/many :unit-of-work/project} [:* :string]]
   [:project/inbox {:optional true :lexicon/many :inbox-item/project} [:* :string]]])

(def Session
  "Where a UnitOfWork's Jobs run: a worktree, a session home and the services it declares, owning
   the Enclosures of its services and of a person's chat in it."
  [:map
   [:session/id :string]
   ;; the UnitOfWork holding it; absent for a person's session no UnitOfWork holds
   [:session/unit-of-work {:optional true :lexicon/ref :unit-of-work :lexicon/parent true} [:maybe :string]]
   [:session/project {:optional true :lexicon/ref :project} [:maybe :string]]
   ;; the work episode's name, as a person and the session verbs name it
   [:session/name {:optional true} [:maybe :string]]
   ;; the runtime instance its services run as, which keys its state on the host
   [:session/instance-id {:optional true} [:maybe :string]]
   [:session/status [:enum :none :ready :failed :stopped :destroyed :refused]]
   [:session/cwd {:optional true} [:maybe :string]]
   ;; the want control gave up on, owed nothing more until the want changes
   [:session/gave-up {:optional true} [:maybe [:enum :up :stopped :destroyed]]]])

(def UnitOfWork
  "The smallest aggregate that imposes a change: one goal in one project, holding a Session and
   owning its Jobs. The core's former 'unit'."
  [:map
   [:unit-of-work/id :string]
   [:unit-of-work/workstream {:lexicon/ref :workstream :lexicon/parent true} :string]
   [:unit-of-work/project {:lexicon/ref :project} :string]
   [:unit-of-work/goal :string]
   [:unit-of-work/status [:enum :open :merged :retracted :finished]]
   [:unit-of-work/held? :boolean]
   [:unit-of-work/landing? :boolean]
   [:unit-of-work/session {:lexicon/ref :session} :string]
   ;; what its session should be (`session-want`): it reads the workstream's closure too, which
   ;; :lexicon/derived cannot name (it lists attributes of the same entity only)
   [:unit-of-work/session-want {:lexicon/derived [:unit-of-work/status :unit-of-work/workstream]} [:enum :up :stopped :destroyed]]
   [:unit-of-work/unknowns [:vector Unknown]]
   ;; the main it was last brought onto, and the main its last failed rebase was tried against
   [:unit-of-work/base {:optional true} [:maybe :string]]
   [:unit-of-work/rebase-failed {:optional true} [:maybe :string]]
   [:unit-of-work/jobs {:optional true :lexicon/many :job/unit-of-work} [:* :string]]
   [:unit-of-work/concerning-asks {:optional true :lexicon/many :operator-ask/concerns} [:* :string]]
   [:unit-of-work/watches {:optional true :lexicon/many :watch/unit-of-work} [:* :string]]
   [:unit-of-work/preceded-by {:optional true :lexicon/many :precedence/after} [:* :string]]])

(def Job
  [:map
   [:job/id :string]
   [:job/workstream {:lexicon/ref :workstream :lexicon/parent true} :string]
   ;; nil: the workstream's conductor job
   [:job/unit-of-work {:lexicon/ref :unit-of-work} [:maybe :string]]
   [:job/status [:enum :running :asked :resolved :completed :failed :cancelled]]
   ;; the number of its latest Attempt: 1 at start, one more per resumption
   [:job/latest-attempt :int]
   ;; the latest Attempt whose exit is recorded: an Attempt is awaited while this differs
   [:job/exited {:optional true} [:maybe :int]]
   ;; where it runs: its UnitOfWork's session's cwd when it started
   [:job/cwd {:optional true} [:maybe :string]]
   [:job/call {:optional true} [:maybe AskContent]]
   ;; the state of its machine, once the core admits Jobs (`:start-job` under a clock)
   ;; Held waits on the person, Starved on capacity
   [:job/machine {:optional true} [:maybe [:enum :pending :starved :running :held :succeeded
                                           :failed :aborted :cancelled]]]
   [:job/attempts {:optional true :lexicon/many :attempt/job} [:* :string]]
   [:job/bindings {:optional true :lexicon/many :binding/job} [:* :string]]
   [:job/hearings {:optional true :lexicon/many :hearing/job} [:* :string]]])

(def Attempt
  "One execution of a Job, once the core admits Jobs: its number within the Job, the Enclosure it
   ran in, when it started and, once over, when and how it ended."
  [:map
   [:attempt/id :string]
   [:attempt/job {:lexicon/ref :job :lexicon/parent true} :string]
   [:attempt/n :int]
   [:attempt/enclosure {:optional true} [:maybe :string]]
   [:attempt/started-at :int]
   [:attempt/ended-at {:optional true} [:maybe :int]]
   [:attempt/ended {:optional true} [:maybe :keyword]]])

(def OperatorAsk
  [:map
   [:operator-ask/id :string]
   [:operator-ask/workstream {:lexicon/ref :workstream :lexicon/parent true} :string]
   ;; nil: a question for the person; :conductor-stopped: the machine's own failure
   [:operator-ask/kind {:optional true} [:maybe [:enum :conductor-stopped]]]
   [:operator-ask/status [:enum :open :answered :withdrawn]]
   ;; the unit it holds still; nil holds every unit of the workstream
   [:operator-ask/concerns {:lexicon/ref :unit-of-work} [:maybe :string]]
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
   [:watch/unit-of-work {:lexicon/ref :unit-of-work} [:maybe :string]]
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
   [:precedence/before {:lexicon/ref :unit-of-work} :string]
   [:precedence/after {:lexicon/ref :unit-of-work} :string]])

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
  (lexicon/vocabulary [Unknown AskOption AskContent ReviewClaim
                       Workstream Project UnitOfWork Session Job Attempt OperatorAsk Binding Grant Watch Precedence
                       ChatMessage Notice InboxItem Hearing]
                      {:name :nido}))
