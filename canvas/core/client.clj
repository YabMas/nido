(ns canvas.core.client
  "Self-spec: `nido.core.client`, how a process outside the daemon reaches the core."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.core.api :as api]
            [canvas.core.local :as local]
            [fukan.common.typing.malli]))

(Kind CoreRequest
  "A request the core answers: a keyed command, or a read of one state, the states under a key
   prefix, entry contents by seq, a project's summaries, the states of a project's workstreams a
   person owes a move, a project's workstreams in one read, the workstreams held, the
   AccountingRows that ended in a span, or the Enclosures Attempts recorded whose Jobs are live or
   ended in a span."
  [:multi {:dispatch :op}
   [:command     [:map [:op [:= :command]] [:key :string] [:ws :string] [:command :map]
                  [:input? {:optional true} :boolean]]]
   [:state       [:map [:op [:= :state]] [:ws :string]]]
   [:states      [:map [:op [:= :states]] [:prefix :string]]]
   [:entries     [:map [:op [:= :entries]] [:ws :string] [:seqs [:vector :int]]]]
   [:summaries   [:map [:op [:= :summaries]] [:project :string]]]
   [:stamp       [:map [:op [:= :stamp]] [:ws :string]]]
   [:stamps      [:map [:op [:= :stamps]] [:project :string]]]
   [:asking      [:map [:op [:= :asking]] [:project :string]]]
   [:project-states [:map [:op [:= :project-states]] [:project :string]
                     [:open? {:optional true} :boolean]
                     [:summaries? {:optional true} :boolean]
                     [:newest-of {:optional true} [:vector :keyword]]]]
   [:workstreams [:map [:op [:= :workstreams]]]]
   [:accounting  [:map [:op [:= :accounting]] [:from :int] [:to :int]
                  [:prefix {:optional true} :string]]]
   [:enclosures  [:map [:op [:= :enclosures]] [:from :int] [:to :int]]]
   [:queues      [:map [:op [:= :queues]]]]])

(Kind Unavailable
  "No core answered: the daemon at the socket named is not running, or did not reply. Answered as
   data, never thrown."
  [:map [:unavailable [:map [:socket :string] [:message :string]]]])

(Kind CommandOutcome
  "What a keyed command came to: committed (its events), refused, undecided, or Unavailable."
  [:or [:map [:events [:vector :map]]]
       [:map [:refused :map]]
       [:map [:error :any]]
       Unavailable])

(Kind ReadReply
  "A read's reply — a state, the states by key, entry contents by seq, a stream's records, the
   workstreams held, an error — or Unavailable."
  [:or [:map [:state :map]]
       [:map [:states [:map-of :string :map]]]
       [:map [:entries [:map-of :int :string]]]
       [:map [:summaries [:map-of :string :map]]]
       [:map [:stamp [:maybe :int]]]
       [:map [:stamps [:map-of :string :int]]]
       [:map [:asking [:map-of :string :map]]]
       [:map [:records [:vector :map]]]
       [:map [:states [:map-of :string :map]]
        [:summaries {:optional true} [:map-of :string :map]]
        [:contents {:optional true} [:map-of :string [:map-of :int :string]]]]
       [:map [:workstreams [:vector :string]]]
       [:map [:rows [:vector :map]]]
       [:map [:enclosures [:vector :map]]]
       [:map [:queues [:vector :map]]]
       [:map [:error :any]]
       Unavailable])

(Module core-client
  "One request at a time to the core, addressed by a workstream key \"<project>/<ws-id>\".

   HIDES which core answers: the daemon over its socket, or — for the bb test suite and the surface
   bench's measuring child only, each over a nido home of its own — an in-process core over the
   same domain — and retrying a lost reply under the same key. Every request is a CoreRequest and
   every answer data: a CommandOutcome or a ReadReply, Unavailable naming the daemon when no core
   answered — never thrown, never a quiet second store; there is no fallback to files. The daemon
   answers only a person's own process: never one whose nido home it does not serve, nor a request
   made while a test runs — those the in-process core answers, so no test reaches the person's core."
  {:child [CoreRequest Unavailable CommandOutcome ReadReply]}
  (Operation ws-key
    "The core's name for a workstream of a project."
    {:signature [:=> [:catn [:project :any] [:ws-id :string]] :string]})
  (Operation unit-of-work-key
    "The core's name for a project's UnitOfWork with no workstream — one fire of a :run? trigger —
     filed under no project's workstreams."
    {:signature [:=> [:catn [:project :any] [:id :string]] :string]})
  (Operation unit-of-work-key?
    "Whether a core key names a UnitOfWork with no workstream rather than a workstream."
    {:signature [:=> [:catn [:k :any]] :boolean]})
  (Operation journal-key
    "The core's name for a project's named journal, which no read of its workstreams or runs
     returns."
    {:signature [:=> [:catn [:project :any] [:jname :string]] :string]})
  (Operation session-key
    "The core's name for the Session a project's runtime is — the stream holding its service Jobs
     and its downs, and its Owner's id — filed under no project's workstreams."
    {:signature [:=> [:catn [:project :any] [:instance-id :string]] :string]})
  (Operation session-key?
    "Whether a core key names a Session."
    {:signature [:=> [:catn [:k :any]] :boolean]})
  (Operation operator-key
    "The core's name for its clutch's operator — one per core store: the stream holding the Jobs a
     person's verb run in no Job opens, and the :operator Owner's id — filed under no project's
     workstreams."
    {:signature [:=> [:catn] :string]})
  (Operation operator-key?
    "Whether a core key names its clutch's operator."
    {:signature [:=> [:catn [:k :any]] :boolean]})
  (Operation open-operator!
    "Record its clutch's operator once, read first and sent under a key of its own, so an opening
     a core refused before it knew the command never answers for the cores after it."
    {:signature [:=> [:catn] CommandOutcome]
     :delegates [state command!]})
  (Operation owner-recorded
    "Whether an Owner is durable in the core store, as a recorder port answers it: its clutch's
     operator, recorded first if it is not yet, or a Session already recorded — :committed with
     the time its stream was opened, else :refused or :unreachable; any other Owner owns no process
     that is not a Job's Attempt."
    {:signature [:=> [:catn [:owner [:map [:kind :keyword] [:id :string]]]] :map]
     :delegates [open-operator! state]})
  (Operation workstream-key?
    "Whether a core key names a workstream — neither a UnitOfWork with no workstream, a journal,
     a loop, a Session nor its clutch's operator."
    {:signature [:=> [:catn [:k :any]] :boolean]
     :delegates [unit-of-work-key? session-key? operator-key?]})
  (Operation split-key
    "The project and workstream id of a core key, or nil — a run's or a journal's key included."
    {:signature [:=> [:catn [:k :string]] [:maybe [:tuple :string :string]]]})
  (Operation key-project
    "The project any core key names — a workstream's, a run's or a journal's — or nil: the one
     reading of a key's project, for whatever sorts keys by project."
    {:signature [:=> [:catn [:k :string]] [:maybe :string]]
     :delegates [unit-of-work-key?]})
  (Operation socket
    "The daemon's command socket."
    {:signature [:=> [:catn] :string]})
  (Operation read-socket
    "The core's read socket, which answers every read and the feed."
    {:signature [:=> [:catn] :string]})
  (Operation core-identity
    "Which core this process's next request would reach — the daemon by its socket, or the
     in-process core of a nido home — so a value read from one is never taken for another's."
    {:signature [:=> [:catn] [:tuple :keyword :string]]})
  (Operation writes
    "Every stream this process sent a command on, to the position its newest one was answered with,
     for the core it speaks to now."
    {:signature [:=> [:catn] [:map-of :string :int]]
     :delegates [core-identity]})
  (Operation wrote
    "The position the newest command this process sent on a stream was answered with, 0 for none:
     a copy of the stream held at a lower stamp is older than what this process wrote."
    {:signature [:=> [:catn [:k :string]] :int]
     :delegates [core-identity]})
  (Operation use-local!
    "Answer every request of this process from an in-process core. For the test suite and the surface
     bench's measuring child only."
    {:signature [:=> [:catn] :nil]})
  (Operation local?
    "Whether this process speaks to an in-process core: given one by use-local!, or by NIDO_CORE_LOCAL in its environment, which the test suite sets on every child."
    {:signature [:=> [:catn] :boolean]})
  (Operation request!
    "Send a request to the core and answer its reply, or Unavailable when the daemon does not answer."
    {:signature [:=> [:catn [:req CoreRequest]] [:or CommandOutcome ReadReply]]
     :delegates [api/connect api/request local/answer]})
  (Operation accounting
    "Every AccountingRow the core folded for a Job, a Session or an operator day that ended in
     [from, to) — of streams whose key starts with `prefix` where one is given — oldest first, each
     with its stream's key, when it ended and, for a row naming a review loop, that loop's terminal
     status where it has ended, as a ReadReply."
    {:signature [:=> [:catn [:from :int] [:to :int] [:prefix [:? [:maybe :string]]]] ReadReply]
     :delegates [request!]})
  (Operation enclosures
    "Every Enclosure an Attempt recorded whose Job is live now or ended in [from, to) — its id, its
     Job, that Job's stream, JobType and owner chain, and when it ended where it has — as a
     ReadReply."
    {:signature [:=> [:catn [:from :int] [:to :int]] ReadReply]
     :delegates [request!]})
  (Operation queues
    "Every resource of the catalogue a live Job holds or waits on, with its capacity, holders and
     waiters in the order the dispatcher admits them, as a ReadReply."
    {:signature [:=> [:catn] ReadReply]
     :delegates [request!]})
  (Operation workstreams
    "The key of every workstream, run and journal the core holds, whatever project it names and
     whether or not that project is still registered, as a ReadReply."
    {:signature [:=> [:catn] ReadReply]
     :delegates [request!]})
  (Operation state
    "A workstream's committed state, as a ReadReply."
    {:signature [:=> [:catn [:k :string]] ReadReply]
     :delegates [request!]})
  (Operation states
    "The committed state of every workstream whose key starts with a prefix, as a ReadReply."
    {:signature [:=> [:catn [:prefix :string]] ReadReply]
     :delegates [request!]})
  (Operation summaries
    "The summary of every workstream of a project, by key, as a ReadReply."
    {:signature [:=> [:catn [:project :any]] ReadReply]
     :delegates [request!]})
  (Operation stamp
    "A value for one workstream that moves whenever its state does, as a ReadReply — what a reader
     keeping a state checks before reading it again."
    {:signature [:=> [:catn [:k :string]] ReadReply]
     :delegates [request!]})
  (Operation prefix-stamp
    "A value that moves whenever any stream under a key prefix does, records included, as a
     ReadReply."
    {:signature [:=> [:catn [:prefix :string]] ReadReply]
     :delegates [request!]})
  (Operation stamps
    "A value per workstream of a project that moves whenever its state does, by key, as a
     ReadReply — what a reader keeping states re-reads only the moved ones by."
    {:signature [:=> [:catn [:project :any]] ReadReply]
     :delegates [request!]})
  (Operation units-of-work
    "The summary of every UnitOfWork with no workstream of a project, by its id, as a ReadReply."
    {:signature [:=> [:catn [:project :any]] ReadReply]
     :delegates [unit-of-work-key request!]})
  (Operation records
    "The records of a run or a journal, in append order, each with its seq, as a ReadReply."
    {:signature [:=> [:catn [:k :string] [:opts [:? :map]]] ReadReply]
     :delegates [state]})
  (Operation prefix-records
    "The records of every stream whose key starts with a prefix, by key, as a ReadReply."
    {:signature [:=> [:catn [:prefix :string] [:opts [:? :map]]] ReadReply]})
  (Operation record-count
    "How many records a stream holds, or Unavailable."
    {:signature [:=> [:catn [:k :string]] [:or [:map [:count :int]] Unavailable]]})
  (Operation loop-key
    "The core key of a project's review loop."
    {:signature [:=> [:catn [:project :any] [:run-id :string]] :string]})
  (Operation loop-key?
    "Whether a core key names a review loop."
    {:signature [:=> [:catn [:k :any]] :boolean]})
  (Operation loops
    "The summary of every review loop of a project, by key, as a ReadReply."
    {:signature [:=> [:catn [:project :any]] ReadReply]
     :delegates [loop-key request!]})
  (Operation append-record!
    "Append one record ({:kind k …}) to a run or a journal, naming how many of its records the
     author read: a later of two racing appends is refused stale. Opens a journal on its first."
    {:signature [:=> [:catn [:k :string] [:key :string] [:record :map] [:after :int]] CommandOutcome]
     :delegates [command!]})
  (Operation asking
    "The committed state of every workstream of a project a person owes a move now — an open ask
     on a workstream not closed — by key, as a ReadReply."
    {:signature [:=> [:catn [:project :any]] ReadReply]
     :delegates [request!]})
  (Operation project-states
    "Every workstream of a project in one request — states, optionally their summaries, optionally
     only the open ones, optionally the content of each one's newest entry of named kinds — as a
     ReadReply."
    {:signature [:=> [:catn [:project :any] [:opts :map]] ReadReply]
     :delegates [request!]})
  (Operation entry-contents
    "The content of named entries of a workstream's ledger, by seq, as a ReadReply."
    {:signature [:=> [:catn [:k :string] [:seqs [:sequential :int]]] ReadReply]
     :delegates [request!]})
  (Operation send-in-background!
    "Say that this process serves no person, so nothing it sends from here on is a person's input."
    {:signature [:=> [:catn] :any]})
  (Operation command!
    "Send a keyed command and answer its committed outcome; a lost reply is asked for again under
     the same key, which answers what was committed rather than deciding twice. One marked a
     person's input is taken ahead of background commands."
    {:signature [:=> [:catn [:k :string] [:key :string] [:command :map]
                       [:opts [:? [:map [:input? {:optional true} :boolean]]]]] CommandOutcome]
     :delegates [request!]})
  (Operation awaiting-restart
    "Call a function with every request made inside it waiting out a core restart: one that finds
     no core asks again until the core serves, for as long as an upgrade gives a new release to
     bind the socket, and answers Unavailable past that."
    {:signature [:=> [:catn [:f :any]] :any]})
  (Operation ctl-socket
    "The core's control socket, where this process mounts it — the clutch's own containers do — or
     nil."
    {:signature [:=> [:catn] [:maybe :string]]})
  (Operation runtime!
    "Ask the daemon to make a runtime command for this process, which reaches no runtime itself
     — a Job container started, read, ended or removed, or an upgrade begun — the values of the
     variables a start passes travelling on the socket, never in an argv: on the control socket
     where this process mounts it, else on the core's socket with the token the core handed this
     process's container; its answer, or Unavailable when no core answers."
    {:signature [:=> [:catn [:verb :keyword] [:arg :any] [:env [:? [:maybe [:map-of :string :string]]]]] :any]})
  (Operation unavailable?
    "Whether an answer says no core answered."
    {:signature [:=> [:catn [:answer :any]] :boolean]})
  (Operation unavailable
    "The Unavailable answer naming the daemon at a socket."
    {:signature [:=> [:catn [:socket :string]] Unavailable]})
  (Operation value!
    "The value under a key of a read's reply, for a caller that cannot go on without it: an
     Unavailable reply is raised as an error naming the daemon. The caller's conversion, not an
     answer of the core's."
    {:signature [:=> [:catn [:reply :map] [:k :keyword]] :any]
     :delegates [unavailable?]}))
