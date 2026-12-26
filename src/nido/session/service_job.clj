(ns nido.session.service-job
  "The Session band's port to the core (the factory design, ws-20261205-0d3cbd): a Session's
   chat, which is no Job — the Enclosure it runs in, recorded on the Session, and the conversations
   it runs, recorded on the Session or, for a chat run for no Session, on its clutch's operator
   [session-enclosure] [session-row] — the down of a Session, committed so its chat is metered,
   and a runner of a command as a Job of a JobType.

   The Session band reaches neither the core nor the job-client, so these arrive through `*port*`,
   which the composition root of every process that brings Sessions up or down binds (bb.edn's
   :init, for every task). Unbound, no chat runs and no down is committed.

   HIDES the Session's key and how its chat's Enclosure and its down are recorded.")

(def ^:dynamic *port*
  "The job port — a map, or a delay of one, of:
     :session-key (fn [project instance-id]) -> the Session's key, its Owner's id
     :up          (fn [{:session :project :instance-id :name :member}]) -> the job-client's answer
                  recording that the session `:name` is up on that Session, registered as `:member`
     :stopped     (fn [{:session :name :registered-at :looked-at}]) -> the job-client's answer recording that
                  one was taken down while another is up there
     :down        (fn [{:session :project :dirs :stopped}]) -> the job-client's DownCommitted, its
                  chat metered over the directories `:dirs` and those of every session of `:project`
                  the Session carried since the down before; `:stopped` the {:name :registered-at
                  :looked-at} of the session whose stop commits it, with when it looked who else is up
     :runner      (fn [type]) -> a runner of a command as a Job of JobType `type`
                  (`command-runner`)
     :chat-enclosure    (fn [{:session :project :instance-id}]) -> the job-client's answer naming
                        the Enclosure the Session's chat runs in until its next down
     :chat-conversation (fn [{:session :conversation}]) -> the job-client's answer recording a
                        chat's conversation on that Session, or on its clutch's operator where
                        :session is nil
     :session-verb (fn [req]) -> the core's answer to starting session verb request `req`
                   ({:verb :session :opts}) in a verb container: {:started id :dir}, a refusal,
                   or Unavailable
     :session-wait (fn [id]) -> the core's reading of verb container `id`: {:running true},
                   {:exit n …}, or Unavailable
     :chat-agent (fn [req]) -> the core's answer to a chat's request for its agent's container
                   (`nido.platform.chat/ask!`): {:host :port :key :wait :running?}, {:ended true}, a
                   refusal, or Unavailable
     :claude-token (fn []) -> the core's answer naming the Claude account a call now goes to:
                   {:account :token}, a refusal, or Unavailable
   nil until a composition root binds it."
  nil)

(defn- port []
  (let [p *port*]
    (or (if (delay? p) @p p)
        (throw (ex-info (str "No job port is bound in this process: a Session's chat runs only "
                             "in an Enclosure recorded on it")
                        {:reason :no-job-port})))))

(defn- on-session
  "What the port's `op` answers of runtime `instance-id`'s Session, handed `more` beside its key:
   :no-port where no port is bound, :no-session where no project names it."
  [op project instance-id more]
  (let [p *port*
        p (if (delay? p) @p p)]
    (cond
      (not p)        {:answer :no-port}
      (nil? project) {:answer :no-session}
      :else          ((op p) (assoc more :session ((:session-key p) project instance-id))))))

(defn ^{:malli/schema [:=> [:cat :any :string :string :map] :map]}
  session-up!
  "Record that session `name` is up on runtime `instance-id`'s Session, as its registry entry says
   (`member`, `nido.session.state/member`)."
  [project instance-id name member]
  (on-session :up project instance-id {:project project :instance-id instance-id :name name :member member}))

(defn ^{:malli/schema [:=> [:cat :any :string :map] :map]}
  session-stopped!
  "Record that the session `stopped` names, {:name :registered-at}, was taken down while another is up
   on runtime `instance-id`."
  [project instance-id stopped]
  (on-session :stopped project instance-id stopped))

(defn ^{:malli/schema [:function [:=> [:cat :any :string] :map]
                       [:=> [:cat :any :string [:sequential :string]] :map]
                       [:=> [:cat :any :string [:sequential :string] [:maybe :map]] :map]]}
  commit-down!
  "Commit a down of runtime `instance-id`'s Session as the last container on it stops, its chat
   metered over `chat-dirs`, the directories of the session stopped, and those of every session it
   carried since the down before [session-row]: {:answer :committed …}, the core's refusal, or that it was not
   reached — :no-port where no port is bound, :no-session where no project names it. `stopped`,
   {:name :registered-at :looked-at}, is that session, with when its stop looked who else is up."
  ([project instance-id] (commit-down! project instance-id []))
  ([project instance-id chat-dirs] (commit-down! project instance-id chat-dirs nil))
  ([project instance-id chat-dirs stopped]
   (on-session :down project instance-id {:project project :dirs (vec chat-dirs) :stopped stopped})))

(defn ^{:malli/schema [:=> [:cat :keyword] [:maybe fn?]]}
  command-runner
  "The port's runner of a command as a Job of JobType `type` — (fn [argv {:dir :env :timeout-ms
   :echo?}]) answered as a CallResult [jobs-by-type] — or nil where no port is bound."
  [type]
  (let [p *port*
        p (if (delay? p) @p p)]
    (some-> (:runner p) (as-> r (r type)))))

(defn ^{:malli/schema [:=> [:cat :any :string] :Enclosure]}
  chat-enclosure
  "The Enclosure the chat of runtime `instance-id` of `project`'s Session runs in until the
   Session's next down, which ends it: recorded on the Session, made now when none was since its
   latest down [session-enclosure]. Throws, naming why, where no port is bound or the core refused
   it or could not be reached: a Session's chat runs nowhere else."
  [project instance-id]
  (let [{:keys [session-key chat-enclosure]} (port)
        a (chat-enclosure {:session (session-key project instance-id) :project project
                           :instance-id instance-id})]
    (or (:enclosure a)
        (throw (ex-info (str "The Session's chat Enclosure was not recorded: "
                             (or (some-> (:reason a) name) (:cause a) (pr-str a)))
                        {:reason :chat-enclosure-not-recorded :answer a})))))

(defn ^{:malli/schema [:=> [:cat [:maybe [:tuple :any :string]] :string] :nil]}
  record-chat-conversation!
  "Record that a chat runs conversation `conversation` — the id its agent keeps its transcript
   under — on the Session of `[project instance-id]`, else, where that is nil, on its clutch's
   operator: what the Session's row, or the operator's day, is metered from [session-row].
   Throws, naming why, where no port is bound or the core refused it or could not be reached."
  [[project instance-id :as of] conversation]
  (let [{:keys [session-key chat-conversation]} (port)
        a (chat-conversation {:session (when of (session-key project instance-id))
                              :conversation conversation})]
    (when-not (= :recorded (:answer a))
      (throw (ex-info (str "The chat's conversation was not recorded: "
                           (or (some-> (:reason a) name) (:cause a) (pr-str a)))
                      {:reason :chat-conversation-not-recorded :answer a})))
    nil))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  session-verb!
  "Ask the core to start session verb request `req` ({:verb :session :opts}) in a verb container,
   for a process that reaches no runtime: its answer, {:started id :dir} or why not."
  [req]
  ((:session-verb (port)) req))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  chat-agent!
  "Ask the core for the container of a dashboard chat's agent, `req` {:chat :role :dir :session}: where
   its relay is reached, {:host :port :key :wait :running?} — one that runs, else one started now;
   with :renew?, one started now whatever ran; with :end?, none, what ran ended. Throws, naming why,
   where no port is bound or the core refused it or could not be reached: a chat runs nowhere else."
  [req]
  (let [a ((:chat-agent (port)) req)]
    (if (or (:key a) (:ended a))
      a
      (throw (ex-info (str "The chat's agent " (if (:end? req) "was not ended: " "was not started: ")
                           (or (:refused a) (:cause a) (some-> (:reason a) name) (pr-str a)))
                      {:reason :no-chat-agent})))))

(defn ^{:malli/schema [:=> [:cat] :any]}
  claude-token
  "Ask the core for the Claude account an agent started now runs under, for a process that reaches
   no secrets: {:account :token}, a refusal, or Unavailable; nil where the port names no way to
   ask."
  []
  (when-let [f (:claude-token (port))] (f)))

(defn ^{:malli/schema [:=> [:cat :string] :map]}
  session-verb-state
  "Ask the core where verb container `id` is: {:running true}, {:exit n …}, or Unavailable."
  [id]
  ((:session-wait (port)) id))
