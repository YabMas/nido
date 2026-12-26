(ns nido.core.client
  "How a process outside the daemon reaches the core: one request at a time over the command
   socket. A workstream is addressed by `ws-key` — \"<project>/<ws-id>\" — so the core needs no
   table of projects.

   A process may instead be given a core of its own (`use-local!`), which answers the same
   requests from memory; the bb test suite and the surface bench's measuring child are the two
   such processes, each over a nido home of its own. A process that has neither is answered
   `Unavailable`, naming the daemon, never a quiet second store.

   Whatever a process was given, the daemon answers only the person's own processes
   (`daemon-answers?`): never one pointed at a nido home the daemon does not serve, and never a
   request made while a test runs. Those are answered by the in-process core, so a test run any
   way at all — not only through `bb nido:test` — cannot write the person's workstreams."
  (:require [clojure.string :as str]
            [nido.core.api :as api]
            [nido.core.local :as local]
            [nido.core.release :as release]
            [nido.core.streams :as streams]
            [nido.platform.core :as core]))

;; ── addressing ───────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :any :string] :string]} ws-key
  "The core's name for workstream `ws-id` of `project`."
  [project ws-id]
  (str (name project) "/" ws-id))

(defn ^{:malli/schema [:=> [:cat :any :string] :string]} unit-of-work-key
  "The core's name for UnitOfWork `id` of `project` that has no workstream — one fire of a :run?
   trigger. What precedes its slash is `work:<project>`, which is no project: every read of a
   project's workstreams passes it by."
  [project id]
  (str streams/unit-of-work-prefix (name project) "/" id))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]} unit-of-work-key?
  "Whether `k` names a UnitOfWork with no workstream rather than a workstream."
  [k]
  (str/starts-with? (str k) streams/unit-of-work-prefix))

(defn ^{:malli/schema [:=> [:cat :any :string] :string]} journal-key
  "The core's name for journal `jname` of `project`: `journal:<project>/<name>`, which no read of a
   project's workstreams or units of work returns."
  [project jname]
  (str streams/journal-prefix (name project) "/" jname))

(def loop-prefix
  "What every review loop's core key starts with (`loop-key`)."
  streams/loop-prefix)

(defn ^{:malli/schema [:=> [:cat :any :string] :string]} loop-key
  "The core's name for review loop `run-id` of `project`: `loop:<project>/<run-id>`, which no read
   of a project's workstreams, units of work or journals returns."
  [project run-id]
  (str loop-prefix (name project) "/" run-id))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]} loop-key?
  "Whether `k` names a review loop."
  [k]
  (str/starts-with? (str k) loop-prefix))

(defn ^{:malli/schema [:=> [:cat :any :string] :string]} session-key
  "The core's name for the Session that runtime `instance-id` of `project` is: `session:<project>/<instance-id>`,
   the stream holding its service Jobs and its downs, which no read of a project's workstreams,
   units of work, journals or loops returns. It is also the id of that Session's Owner."
  [project instance-id]
  (str streams/session-prefix (name project) "/" instance-id))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]} session-key?
  "Whether `k` names a Session."
  [k]
  (str/starts-with? (str k) streams/session-prefix))

(defn ^{:malli/schema [:=> [:cat] :string]} operator-key
  "The core's name for its clutch's operator — one per core store, so one per clutch: the stream
   holding the Jobs a person's verb run in no Job opens, which no read of a project's workstreams,
   units of work, journals, loops or Sessions returns. It is also the id of the :operator Owner."
  []
  streams/operator-stream)

(defn ^{:malli/schema [:=> [:cat :any] :boolean]} operator-key?
  "Whether `k` names its clutch's operator."
  [k]
  (= streams/operator-stream (str k)))

(defn ^{:malli/schema [:=> [:cat :any] :boolean]} workstream-key?
  "Whether `k` names a workstream — neither a UnitOfWork with no workstream, a journal, a loop, a
   Session nor its clutch's operator."
  [k]
  (not (or (unit-of-work-key? k) (loop-key? k) (session-key? k) (operator-key? k)
           (str/starts-with? (str k) streams/journal-prefix))))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe [:tuple :string :string]]]} split-key
  "[project ws-id] of a core workstream key, or nil when it is not one — a UnitOfWork's or a journal's
   key is not."
  [k]
  (let [i (str/index-of (str k) "/")]
    (when (and i (pos? i) (workstream-key? k)) [(subs k 0 i) (subs k (inc i))])))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :string]]} key-project
  "The project any core key names — a workstream's `<project>/<id>`, a UnitOfWork's `work:<project>/<id>`
   a review loop's `loop:<project>/<run-id>` or a journal's `journal:<project>/<name>` — or nil
   when it names none."
  [k]
  (let [k (str k)
        ;; every kind of stream but a workstream prefixes its key with its kind (`work:`,
        ;; `loop:`, `journal:`) — a key a stream had before the factory vocabulary included
        k (str/replace-first k #"^[a-z]+:" "")
        i (str/index-of k "/")]
    (when (and i (pos? i)) (subs k 0 i))))

(defn ^{:malli/schema [:=> [:cat] :string]} socket
  "The core daemon's command socket."
  []
  (:socket (release/paths)))

(defn ^{:malli/schema [:=> [:cat] :string]} read-socket
  "The core's read socket, which answers every read and the feed."
  []
  (:read-socket (release/paths)))

(defonce ^{:private true
           :doc "The highest position a command this process sent was answered with: every read it
  makes after names it `:at-least`, so it reads what it wrote."}
  written
  (atom 0))

(defonce ^{:private true
           :doc "{[core-identity stream-key] position}: the position each stream's newest command from this
  process was answered with — what `wrote` answers."}
  wrote-on
  (atom {}))

;; ── the core this process speaks to ──────────────────────────────────────────

(defonce ^:private local-core
  (atom false))

(def ^{:malli/schema :string} local-env
  "The environment variable whose presence (any non-empty value) gives a process an in-process
   core from its start, as `use-local!` would: set by the bb test suite on every child, so every
   process a test starts is answered by one too."
  "NIDO_CORE_LOCAL")

(defn- local-by-env? [] (boolean (not-empty (System/getenv local-env))))

(defn ^{:malli/schema [:=> [:cat] :nil]} use-local!
  "Answer every request of this process from an in-process core (`nido.core.local`) rather than
   the daemon. For the bb test suite and the surface bench's measuring child only, each over a
   nido home no person's process serves."
  []
  (reset! local-core true)
  nil)

(defn ^{:malli/schema [:=> [:cat] :boolean]} local?
  "Whether this process speaks to an in-process core: given one by `use-local!`, or by `local-env`."
  []
  (or @local-core (local-by-env?)))

(defn- in-a-test?
  "Whether a clojure.test test is running on this thread (or one it conveyed its bindings to)."
  []
  (boolean (some-> (find-ns 'clojure.test) (ns-resolve '*testing-vars*) deref seq)))

(defn- daemon-answers?
  "Whether the daemon may answer this request: the process was not given an in-process core, its
   nido home (`nido-root`, the seam tests redirect) is the one the daemon serves, and no test is
   running. A test that redirects the home, or one run straight from `bb -e` / a REPL rather than
   `bb nido:test`, would otherwise write its fixtures into the person's core — where every one
   showed up on the board as a workstream nobody started."
  []
  (and (not (local?))
       (= (str (core/nido-root)) (:home (release/paths)))
       (not (in-a-test?))))

(defn ^{:malli/schema [:=> [:cat] [:tuple :keyword :string]]} core-identity
  "Which core this process's next request would reach: `[:daemon <socket>]`, or `[:local <nido
   home>]` for the in-process core of that home. Two requests with equal identities are answered
   by the same core, so a value read from one may stand for what the other would read."
  []
  (if (daemon-answers?)
    [:daemon (socket)]
    [:local (str (core/nido-root))]))

;; ── what the core answers ──────────────────────────────────────────────────────
;; Every request is one of the variants core-api serves, and every answer is data — a command's
;; outcome, a read's reply, or `Unavailable` when no core answered. Nothing here throws; a caller
;; that needs the value turns `Unavailable` into its error with `value!`.

(def CoreRequest
  "A request the core answers: a keyed command, or a read."
  [:multi {:dispatch :op}
   [:command     [:map [:op [:= :command]] [:key :string] [:ws :string] [:command :map]
                  [:input? {:optional true} :boolean]]]
   [:state       [:map [:op [:= :state]] [:ws :string]]]
   [:states      [:map [:op [:= :states]] [:prefix :string]]]
   [:entries     [:map [:op [:= :entries]] [:ws :string] [:seqs [:vector :int]]]]
   [:records     [:map [:op [:= :records]] [:ws {:optional true} :string]
                  [:prefix {:optional true} :string]
                  [:from {:optional true} :int] [:to {:optional true} :int]
                  [:kinds {:optional true} [:vector :keyword]]]]
   [:summaries   [:map [:op [:= :summaries]] [:project :string]]]
   [:stamp       [:map [:op [:= :stamp]] [:ws {:optional true} :string] [:prefix {:optional true} :string]]]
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

(def Unavailable
  "No core answered: the daemon at `:socket` is not running, or did not reply."
  [:map [:unavailable [:map [:socket :string] [:message :string]]]])

(def CommandOutcome
  "What a keyed command came to: committed, refused, undecided, or no core to ask."
  [:or [:map [:events [:vector :map]]]
       [:map [:refused :map]]
       [:map [:error :any]]
       Unavailable])

(def ReadReply
  "A read's reply, or no core to ask."
  [:or [:map [:state :map]]
       [:map [:states [:map-of :string :map]]]
       [:map [:entries [:map-of :int :string]]]
       [:map [:summaries [:map-of :string :map]]]
       [:map [:stamp [:maybe :int]]]
       [:map [:stamps [:map-of :string :int]]]
       [:map [:asking [:map-of :string :map]]]
       [:map [:records [:vector :map]]]
       [:map [:streams [:map-of :string [:vector :map]]]]
       [:map [:states [:map-of :string :map]]
        [:summaries {:optional true} [:map-of :string :map]]
        [:contents {:optional true} [:map-of :string [:map-of :int :string]]]]
       [:map [:workstreams [:vector :string]]]
       [:map [:rows [:vector :map]]]
       [:map [:enclosures [:vector :map]]]
       [:map [:queues [:vector :map]]]
       [:map [:error :any]]
       Unavailable])

(defn ^{:malli/schema [:=> [:cat :any] :boolean]} unavailable?
  "Whether `answer` says no core answered."
  [answer]
  (contains? answer :unavailable))

(defn ^{:malli/schema [:=> [:cat :string] Unavailable]} unavailable
  "The `Unavailable` answer for the daemon at `socket` — its command socket or its read socket."
  [socket]
  {:unavailable {:socket socket
                 :message (str (if (str/ends-with? socket "read.sock") "the core's read socket" "the core daemon")
                               " is not running at " socket " (bb nido:core:status)")}})

(defn ^{:malli/schema [:=> [:cat :map :keyword] :any]} value!
  "The value under `k` of a read's `reply`, for a caller that cannot go on without it: an
   `Unavailable` reply is thrown as an error naming the daemon, {:core :unreachable}."
  [reply k]
  (if (unavailable? reply)
    (throw (ex-info (get-in reply [:unavailable :message])
                    {:core :unreachable :socket (get-in reply [:unavailable :socket])}))
    (get reply k)))

(def ^:dynamic *restart-wait-ms*
  "How long a request that finds no core keeps asking before it answers `Unavailable`, in ms; nil
   asks once. Bound by a caller that would rather pause through a core restart than fail on it
   (`awaiting-restart`). Asking again is safe for every request: a read changes nothing, and a
   command is keyed, so one the core committed before it went away commits nothing the second
   time."
  nil)

(def ^:private restart-poll-ms 500)

(defn ^{:malli/schema [:=> [:cat :any] :any]} awaiting-restart
  "Call `f` with every request made inside it — on this thread or one it conveys its bindings to —
   waiting out a core restart: a request that finds no core asks again until the core serves or
   as long as an upgrade gives a new release to bind the socket
   (`nido.core.release/upgrade-timeout-ms`) has passed.
   Past that it answers `Unavailable`, as it would have at once."
  [f]
  (binding [*restart-wait-ms* release/upgrade-timeout-ms]
    (f)))

(defn- ask-at
  "`req` asked of the server on socket `s`: its reply, nil when nothing is listening there, or
   `Unavailable` when the server took the request and gave no reply."
  [s req]
  (when-let [c (try (api/connect s) (catch Exception _ nil))]
    (try (or (api/request c req) (unavailable s))
         (catch Exception _ (unavailable s))
         (finally (api/disconnect c)))))

(defn ^{:malli/schema [:=> [:cat] [:map-of :string :int]]} writes
  "Every stream this process sent a command on, to the position its newest one was answered with
   (`wrote`), for the core it speaks to now."
  []
  (let [c (core-identity)]
    (into {} (keep (fn [[[c' k] pos]] (when (= c c') [k pos]))) @wrote-on)))

(defn ^{:malli/schema [:=> [:cat :string] :int]} wrote
  "The position the newest command this process sent on stream `k` was answered with, 0 for none:
   a copy of `k` held at a lower stamp is older than what this process wrote."
  [k]
  (get @wrote-on [(core-identity) k] 0))

(defn- ask!
  "One attempt at `req`: its reply, or `Unavailable` when the daemon does not answer. A command goes
   to the command socket and keeps the position it was answered with; a read goes to the read
   socket, naming the highest such position `:at-least`. With nothing listening there the read is
   asked of the command socket, which answered reads before the core had a read socket — one that
   no longer does refuses it, answered as `Unavailable` — as is a read answered `:behind`, not yet
   holding what this process wrote."
  [req]
  (if-not (daemon-answers?)
    (let [r (local/answer req)]
      (when (and (= :command (:op req)) (int? (:position r)))
        (swap! wrote-on update [(core-identity) (:ws req)] (fnil max 0) (:position r)))
      r)
    (if (= :command (:op req))
      (let [s (socket)
            r (or (ask-at s req) (unavailable s))]
        (when (int? (:position r))
          (swap! written max (:position r))
          (swap! wrote-on update [(core-identity) (:ws req)] (fnil max 0) (:position r)))
        r)
      (let [rs (read-socket)
            req (cond-> req (pos? @written) (assoc :at-least @written))
            r (or (ask-at rs req)
                  (let [r (ask-at (socket) (dissoc req :at-least))]
                    (if (or (nil? r) (= :not-served-here (:error r))) (unavailable rs) r)))]
        ;; a read socket that does not yet hold what this process wrote, or a server that serves no
        ;; reads, answered nothing the caller may read as state
        (if (#{:behind :not-served-here} (:error r))
          (update (unavailable rs) :unavailable assoc :message
                  (str "the core's read socket did not answer the read (" (pr-str r) ") at " rs))
          r)))))

(defonce ^{:private true :doc "Whether nothing this process sends is a person's input."} background? (atom false))

(defn ^{:malli/schema [:=> [:cat] :any]} send-in-background!
  "Say that this process serves no person: from here on nothing it sends the core is a person's
   input, whatever a sender it shares with a surface marks its command, so it is queued behind
   what a person sends from one."
  []
  (reset! background? true))

(defn ^{:malli/schema [:=> [:cat CoreRequest] [:or CommandOutcome ReadReply]]} request!
  "Send `req` to the core and answer its reply, or `Unavailable` when the daemon does not answer —
   at once, or once `*restart-wait-ms*` has passed without it answering."
  [req]
  (let [req (cond-> req @background? (dissoc :input?))
        r   (ask! req)]
    (if-let [wait (and (unavailable? r) *restart-wait-ms*)]
      (let [end (+ (System/currentTimeMillis) wait)]
        (loop [r r]
          (if (or (not (unavailable? r)) (>= (System/currentTimeMillis) end))
            r
            (do (Thread/sleep (long restart-poll-ms))
                (recur (ask! req))))))
      r)))

;; ── reads and commands ───────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :int :int [:? [:maybe :string]]] ReadReply]} accounting
  "{:rows [row …]}: every AccountingRow the core folded for a Job or a Session that ended in
   [from, to) — of streams whose key starts with `prefix` where one is given — oldest first, each
   with :ws, its stream's key, and :ended-at; or `Unavailable`."
  ([from to] (accounting from to nil))
  ([from to prefix]
   (let [r (request! (cond-> {:op :accounting :from from :to to} prefix (assoc :prefix prefix)))]
     (if (unavailable? r) r (update r :rows #(vec (or % [])))))))

(defn ^{:malli/schema [:=> [:cat :int :int] ReadReply]} enclosures
  "{:enclosures [{:enclosure :ws :job :type :owners [:ended-at]} …]}: every Enclosure an Attempt
   recorded whose Job is live now — no :ended-at — or ended in [from, to), with its Job's stream,
   JobType and owner chain; or `Unavailable`."
  [from to]
  (let [r (request! {:op :enclosures :from from :to to})]
    (if (unavailable? r) r (update r :enclosures #(vec (or % []))))))

(defn ^{:malli/schema [:=> [:cat] ReadReply]} queues
  "{:queues [queue …]}: every resource of the catalogue a live Job holds or waits on, with its
   capacity, holders and waiters in the order the dispatcher admits them
   (`nido.core.buffer/queues`); or `Unavailable`."
  []
  (let [r (request! {:op :queues})]
    (if (unavailable? r) r (update r :queues #(vec (or % []))))))

(defn ^{:malli/schema [:=> [:cat] ReadReply]} workstreams
  "{:workstreams [key …]}: the key of every workstream, UnitOfWork and journal the core holds, whatever
   project it names and whether or not that project is still registered — or `Unavailable`."
  []
  (request! {:op :workstreams}))

(defn ^{:malli/schema [:=> [:cat :string] ReadReply]} state
  "Workstream `k`'s committed state as {:state st} — the state before any event when the core
   never heard of it — or `Unavailable`."
  [k]
  (request! {:op :state :ws k}))

(defn ^{:malli/schema [:=> [:cat :string] ReadReply]} states
  "{:states {key state}} for every workstream whose key starts with `prefix`, or `Unavailable`."
  [prefix]
  (let [r (request! {:op :states :prefix prefix})]
    (if (unavailable? r) r (update r :states #(or % {})))))

(defn ^{:malli/schema [:=> [:cat :any] ReadReply]} summaries
  "{:summaries {key summary}} for every workstream of `project` (`nido.core.domain/summary`), or
   `Unavailable`."
  [project]
  (let [r (request! {:op :summaries :project (name project)})]
    (if (unavailable? r) r (update r :summaries #(or % {})))))

(defn ^{:malli/schema [:=> [:cat :string] ReadReply]} stamp
  "{:stamp s} for workstream `k`: a value that moves whenever its state does, nil when the core holds
   none — or `Unavailable`."
  [k]
  (request! {:op :stamp :ws k}))

(defn ^{:malli/schema [:=> [:cat :string] ReadReply]} prefix-stamp
  "{:stamp s} for every stream whose key starts with `prefix`: a value that moves whenever any of
   them does, records included; nil when the core holds none — or `Unavailable`."
  [prefix]
  (request! {:op :stamp :prefix prefix}))

(defn ^{:malli/schema [:=> [:cat :any] ReadReply]} stamps
  "{:stamps {key stamp}} for every workstream of `project`: a value that moves whenever its state
   does — or `Unavailable`."
  [project]
  (let [r (request! {:op :stamps :project (name project)})]
    (if (unavailable? r) r (update r :stamps #(or % {})))))

(defn ^{:malli/schema [:=> [:cat :any] ReadReply]} units-of-work
  "{:units-of-work {id summary}} for every UnitOfWork with no workstream of `project`, each its
   `nido.core.domain/summary` — identity under :unit-of-work, :status, :detail — or `Unavailable`."
  [project]
  (let [prefix (unit-of-work-key project "")
        r (request! {:op :summaries :project (str streams/unit-of-work-prefix (name project))})]
    (if (unavailable? r)
      r
      {:units-of-work (into {} (map (fn [[k sm]] [(subs k (count prefix)) sm])) (:summaries r))})))

(defn ^{:malli/schema [:=> [:cat :any] ReadReply]} loops
  "{:loops {run-id summary}} for every review loop of `project`, each its
   `nido.core.domain/summary` — identity under :loop, :status, :record-count — or `Unavailable`."
  [project]
  (let [prefix (loop-key project "")
        r (request! {:op :summaries :project (str loop-prefix (name project))})]
    (if (unavailable? r)
      r
      {:loops (into {} (map (fn [[k sm]] [(subs k (count prefix)) sm])) (:summaries r))})))

(defn ^{:malli/schema [:=> [:cat :any] ReadReply]} asking
  "{:asking {key state}} for every workstream of `project` a person owes a move now — an open ask
   on a workstream that is not closed — or `Unavailable`."
  [project]
  (let [r (request! {:op :asking :project (name project)})]
    (if (unavailable? r) r (update r :asking #(or % {})))))

(defn ^{:malli/schema [:=> [:cat :any :map] ReadReply]} project-states
  "Every workstream of `project` in one request, as `nido.core.store/project-states` reads it —
   {:states {key state}}, with `opts` `:summaries? true` {:summaries {key summary}}, with
   `:open? true` only those neither closed nor discarded, with `:newest-of [kind …]`
   {:contents {key {seq content}}} — or `Unavailable`."
  [project opts]
  (let [r (request! (merge {:op :project-states :project (name project)}
                           (select-keys opts [:open? :summaries? :newest-of])
                           (when (:newest-of opts) {:newest-of (vec (:newest-of opts))})))]
    (if (unavailable? r) r (update r :states #(or % {})))))

(defn ^{:malli/schema [:=> [:cat :string [:sequential :int]] ReadReply]} entry-contents
  "{:entries {seq content}} for each entry of workstream `k` named in `seqs`, or `Unavailable`."
  [k seqs]
  (if (empty? seqs)
    {:entries {}}
    (let [r (request! {:op :entries :ws k :seqs (vec seqs)})]
      (if (unavailable? r) r (update r :entries #(or % {}))))))


(defn ^{:malli/schema [:=> [:cat :string :string :map [:? [:map [:input? {:optional true} :boolean]]]] CommandOutcome]} command!
  "Send `command` on workstream `k` under `key` and answer its outcome: {:events [...]},
   {:refused {...}}, {:error ...} or `Unavailable`. A reply lost on the way is asked for again
   under the same key, which answers the outcome committed under it rather than deciding the
   command twice. With `:input? true` it is a person's, and taken ahead of background commands —
   unless this process serves no person (`send-in-background!`)."
  [k key command & [{:keys [input?]}]]
  (loop [tries 3]
    (let [o (request! (cond-> {:op :command :key key :ws k :command command} input? (assoc :input? true)))]
      (if (and (> tries 1) (or (unavailable? o) (= :timeout (:error o))))
        (recur (dec tries))
        o))))

;; ── the operator ─────────────────────────────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat] CommandOutcome]} open-operator!
  "Record its clutch's operator once: {:events []} when it is recorded already, else the core's
   outcome of recording it, or `Unavailable`.

   Read before it is sent, and sent under a key of its own each time rather than one fixed key.
   Recording it is idempotent by state — a second is refused :stream-not-empty — so the key buys
   nothing, and a fixed one costs a clutch its operator: a key is answered by the outcome first
   committed under it, so one refused by a core that did not know the command yet would answer
   that refusal to every core after it."
  []
  (let [k (operator-key)
        r (state k)]
    (cond
      (unavailable? r)                     r
      (get-in r [:state :operator-stream]) {:events []}
      :else
      (let [o (command! k (str "open/" k "/" (random-uuid)) {:command :open-operator :operator {:id k}})]
        (if (= :stream-not-empty (get-in o [:refused :reason])) {:events []} o)))))

;; ── records: what a UnitOfWork did, and journals ────────────────────────────────────


(defn ^{:malli/schema [:=> [:cat [:map [:kind :keyword] [:id :string]]] :map]} owner-recorded
  "The recorder port's answer for whether `owner` is durable in the core store: its clutch's
   operator, recorded first if it is not yet (`open-operator!`), or a Session already recorded —
   :committed with the time its stream was opened; any other Owner owns no process that is not a
   Job's Attempt [owned-before-it-exists]."
  [{:keys [kind id] :as owner}]
  (let [o (case kind
            :operator (open-operator!)
            :session  {:events []}
            nil)]
    (cond
      (nil? o)                  {:recorded :refused :reason :not-an-owned-process}
      (unavailable? o)   {:recorded :unreachable :cause (str (get-in o [:unavailable :message]))}
      (:refused o)              {:recorded :refused :reason (or (get-in o [:refused :reason]) :refused)}
      :else
      (let [r  (state id)
            st (:state r)
            at (case kind
                 :operator (get-in st [:operator-stream :at])
                 :session  (when (= id (get-in st [:session-stream :id])) 0))]
        (cond (unavailable? r) {:recorded :unreachable :cause (str (get-in r [:unavailable :message]))}
              (and (= :operator kind) (not= id (get-in st [:operator-stream :id])))
              {:recorded :refused :reason :owner-not-held}
              (nil? at)               {:recorded :refused :reason :owner-not-held}
              :else                   {:recorded :committed :position 0 :committed-at at})))))

(defn ^{:malli/schema [:=> [:cat :string [:? :map]] ReadReply]} records
  "{:records [record …]} of the UnitOfWork, journal or loop `k`, in append order, each with its `:seq` —
   empty for a stream that holds none — or `Unavailable`. `opts` narrows them: `:from`/`:to` a seq
   range, `:kinds` the kinds kept. Read from the store's records table, never from a state."
  ([k] (records k {}))
  ([k opts]
   (let [r (request! (merge {:op :records :ws k}
                            (select-keys opts [:from :to])
                            (when (:kinds opts) {:kinds (vec (:kinds opts))})))]
     (if (unavailable? r) r (update r :records #(vec (or % [])))))))

(defn ^{:malli/schema [:=> [:cat :string] [:or [:map [:count :int]] Unavailable]]} record-count
  "{:count n}: how many records stream `k` holds, read off its bounded state — or `Unavailable`."
  [k]
  (let [r (state k)]
    (if (unavailable? r)
      r
      {:count (or (get-in r [:state :record-count]) (count (get-in r [:state :records])))})))

(defn ^{:malli/schema [:=> [:cat :string [:? :map]] ReadReply]} prefix-records
  "{:streams {key [record …]}} for every stream whose key starts with `prefix` and holds records —
   one request, for a reader folding many — or `Unavailable`. `:kinds` keeps only those."
  ([prefix] (prefix-records prefix {}))
  ([prefix opts]
   (let [r (request! (merge {:op :records :prefix prefix}
                            (when (:kinds opts) {:kinds (vec (:kinds opts))})))]
     (if (unavailable? r) r (update r :streams #(or % {}))))))

(defn ^{:malli/schema [:=> [:cat :string :string :map :int] CommandOutcome]} append-record!
  "Append `record` ({:kind k …}) to the UnitOfWork or journal `k` under `key`, having read `after` of its
   records. A journal not yet opened is opened first, named by its key. Answers the outcome:
   refused `:stale` with the seq it holds when another append got there first — read again and
   decide again, never resend — and `:unit-of-work-is-over` on a UnitOfWork whose unit finished."
  [k key record after]
  (let [o (command! k key {:command :append-record :record record :after after})]
    (if (and (= :not-a-record-stream (get-in o [:refused :reason]))
             (str/starts-with? k streams/journal-prefix))
      (let [[project jname] (str/split (subs k (count streams/journal-prefix)) #"/" 2)]
        (command! k (str "open/" k) {:command :open-journal :journal {:project project :name jname}})
        ;; Under a key of its own: `key` answers the refusal it committed, every time it is asked.
        (command! k (str key "/opened") {:command :append-record :record record :after after}))
      o)))

(defn ^{:malli/schema [:=> [:cat] [:maybe :string]]} ctl-socket
  "The core's control socket where this process mounts it (NIDO_CTL_SOCKET names a socket that is
   there: the clutch's dashboard, cli and intake), else nil."
  []
  (when-let [s (not-empty (System/getenv "NIDO_CTL_SOCKET"))]
    (when (.exists (java.io.File. s)) s)))

(def ^:private upgrade-ask-ms
  "How long the core has to say whether it started an upgrade: past what starting its container may
   take. A core may take the connection and say nothing, its process stuck, and that is the core an
   upgrade is asked for to replace."
  300000)

(defn- ask-upgrade
  "`ask-at` of an upgrade's start, `Unavailable` with :silent true where the core took the question and
   said nothing within `upgrade-ask-ms`: one may have been started all the same. The asking is left on
   a thread of its own, which holds no process open and ends when that core does."
  [s req]
  (let [said (promise)]
    (doto (Thread. ^Runnable (fn [] (deliver said (ask-at s req))))
      (.setDaemon true) (.setName "nido-upgrade-asked") (.start))
    (deref said upgrade-ask-ms
           {:silent true
            :unavailable {:socket s
                          :message (str "the core took the question and did not say within " (quot upgrade-ask-ms 1000)
                                        "s whether it started the upgrade; where it stays silent, restart its container"
                                        " (docker restart nido-<clutch>-core, on the runtime's host) and ask again")}})))

(defn ^{:malli/schema [:=> [:cat :keyword :any [:? [:maybe [:map-of :string :string]]]] :any]} runtime!
  "Ask the core to make runtime command `verb` on `arg` for this process, which reaches no runtime
   itself (`nido.platform.enclosure.container/delegated?`), `env` the values of the variables a
   Job's container is given by name: its answer, or `Unavailable` when no core answers. Asked on the
   core's control socket where this process mounts it (`ctl-socket`), else on its socket with the
   token the core handed this process's container (NIDO_JOB_TOKEN), which is all the core answers
   there. An upgrade's start alone is asked for a bounded time (`ask-upgrade`): the core it is to
   replace may be the one that answers nothing. Always the daemon's: no in-process core starts containers."
  [verb arg & [env]]
  (let [ctl (ctl-socket)
        s   (or ctl (socket))
        tok (when-not ctl (not-empty (System/getenv "NIDO_JOB_TOKEN")))]
    (or ((if (#{:upgrade :land-upgrade} verb) ask-upgrade ask-at)
         s (cond-> {:op :runtime :verb verb :arg arg}
             (seq env) (assoc :env env)
             tok (assoc :token tok)))
        (unavailable s))))
