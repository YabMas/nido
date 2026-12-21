(ns nido.acp.client
  "One Agent Client Protocol connection: an agent adapter's process, spoken to in JSON-RPC 2.0 over
   its stdio, one JSON message per line.

   HIDES the process, the framing, request-id correlation, and which ACP methods and protocol
   version are spoken. A caller creates or loads sessions and prompts them. Every notification and
   every request the agent makes of the client goes to the one `:on-message` handler the caller
   supplied, as the decoded message with keyword keys. That handler runs on the reader thread, so it
   must not block on a request to the same connection.

   Speaks ACP protocol version 1, and advertises no client file-system or terminal capability: the
   agent edits and runs commands with its own tools, in the directory its session was created in.
   What the agent advertises back is kept on the connection, and `accepts-images?` reads it.

   A request answers with the decoded `result`, or throws ex-info carrying the agent's `error`. When
   the process exits, every request still waiting throws, and the handler receives one
   `{:method \"_nido/exited\"}`."
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [nido.platform.clutch :as clutch]
            [nido.platform.launch :as launch]))

(def ^:private protocol-version 1)

(def ^:private request-timeout-ms
  "How long a request other than a prompt waits for its answer. A session load replays the whole
   history before it answers, which is the slowest of them."
  120000)

(defn- open-process
  "The agent's process, as `{:in OutputStream :out InputStream :destroy fn}`, started in
   `:enclosure`, else in its clutch's operator Enclosure. A seam, so tests can
   speak the protocol over pipes. With `:pid-file`, its pid is written there for as long as it
   runs — the record by which a reader of the home (adopt, split) sees an agent still running,
   one its parent's death left behind included — and the file removed once it exits."
  [{:keys [command dir env pid-file enclosure]}]
  (let [sp  (launch/start-owned! (or enclosure (launch/operator-enclosure))
                                 ;; this process's environment is inherited; only the clutch and `env` are added
                                 (launch/argv-in dir (merge (clutch/child-env) env) (mapv str command))
                                 {:in :pipe :out :pipe :err :inherit} :enclosure)
        _   (when-not (:started sp)
              (throw (ex-info (str "the agent could not be started: " (:because sp)) sp)))
        pid (:pid sp)
        end! #(when-let [h (.orElse (java.lang.ProcessHandle/of pid) nil)]
                (doseq [^java.lang.ProcessHandle d (cons h (iterator-seq (.iterator (.descendants h))))]
                  (.destroy d)))]
    (when pid-file
      (when-let [h (.orElse (java.lang.ProcessHandle/of pid) nil)]
        (.thenRun (.onExit ^java.lang.ProcessHandle h) #(io/delete-file pid-file true)))
      ;; unrecorded, it is not left running: nothing would hold or wait for it
      (try (io/make-parents pid-file)
           (spit pid-file (str pid))
           (catch Throwable e (end!) (throw e))))
    {:in (:in sp) :out (:out sp) :destroy end!}))

(defn- write! [{:keys [writer]} msg]
  (locking writer
    (.write writer (str (json/generate-string (assoc msg :jsonrpc "2.0")) "\n"))
    (.flush writer)))

(defn- fail-pending! [pending why]
  (doseq [[_ pr] (first (reset-vals! pending {}))]
    (deliver pr {:error {:message why}})))

(defn- read-loop
  "Read the agent's stdout until it closes: a response delivers its request's promise, anything
   else goes to the handler. A line that is not JSON is skipped — an adapter's stray log line must
   not end the conversation."
  [{:keys [reader pending]} on-message]
  (try
    (doseq [line (line-seq reader)]
      (when-let [msg (try (json/parse-string line true) (catch Exception _ nil))]
        (if (and (contains? msg :id) (not (:method msg)))
          (when-let [pr (get @pending (:id msg))]
            (swap! pending dissoc (:id msg))
            (deliver pr msg))
          (try (on-message msg) (catch Throwable _ nil)))))
    (catch Throwable _ nil))
  (fail-pending! pending "the agent process exited")
  (try (on-message {:method "_nido/exited"}) (catch Throwable _ nil)))

(def ^:private held-poll-ms
  "The longest a request waits between two readings of `held?`."
  1000)

(defn- await-answer
  "`pr`'s answer, or ::timeout once `timeout-ms` has passed without one, counted from the last
   moment `held?` said the agent's process was still waiting to start the agent. Each wait ends
   at the deadline or after `held-poll-ms`, whichever comes first, so the timeout fires on time."
  [pr timeout-ms held?]
  (loop [deadline (+ (System/currentTimeMillis) timeout-ms)]
    (let [resp (deref pr (max 1 (min held-poll-ms (- deadline (System/currentTimeMillis)))) ::timeout)]
      (if (not= ::timeout resp)
        resp
        ;; The clock is read once held? has answered, so a slow reading that ends past the
        ;; deadline times out at once rather than waiting and reading held? again.
        (let [held (held?)
              now  (System/currentTimeMillis)]
          (cond
            held              (recur (+ now timeout-ms))
            (>= now deadline) ::timeout
            :else             (recur deadline)))))))

(defn- request
  "Send a request and wait for its answer, up to `timeout-ms` (nil waits for as long as it takes)
   of the time `held?` does not say the process is still waiting."
  ([conn method params timeout-ms] (request conn method params timeout-ms (constantly false)))
  ([{:keys [pending next-id] :as conn} method params timeout-ms held?]
   (let [id (swap! next-id inc)
         pr (promise)]
     (swap! pending assoc id pr)
     (write! conn {:id id :method method :params params})
     (let [resp (if timeout-ms (await-answer pr timeout-ms held?) @pr)]
       (cond
         (= ::timeout resp) (do (swap! pending dissoc id)
                                (throw (ex-info (str "ACP " method " timed out") {:method method})))
         (:error resp)      (throw (ex-info (str "ACP " method ": " (get-in resp [:error :message]))
                                            {:method method :error (:error resp)}))
         :else              (:result resp))))))

(defn ^{:malli/schema [:=> [:cat :map] :map]}
  connect!
  "Start the agent `:command` (a vector) in `:dir` with `:env` added, inside `:enclosure` — an
   Enclosure whose Owner the core holds — else its clutch's operator Enclosure, its pid kept in
   `:pid-file` while it runs when one is given, and initialize it. Returns the connection. `:on-message`
   receives every notification and agent request. While `:held?` (a fn of no arguments) answers
   true — the command is waiting to start the agent, as an admission wrapper does — initialize's
   timeout does not run. A connect that throws destroys the process it started."
  [{:keys [on-message held?] :or {held? (constantly false)} :as opts}]
  (let [{:keys [in out destroy]} (open-process opts)
        conn {:writer  (io/writer in)
              :reader  (io/reader out)
              :pending (atom {})
              :next-id (atom 0)
              :destroy destroy}]
    (doto (Thread. #(read-loop conn (or on-message (fn [_]))) "acp-reader")
      (.setDaemon true)
      (.start))
    (let [init (try (request conn "initialize"
                             {:protocolVersion    protocol-version
                              :clientCapabilities {:fs {:readTextFile false :writeTextFile false} :terminal false}}
                             request-timeout-ms held?)
                    (catch Throwable e (destroy) (throw e)))]
      (assoc conn :agent-capabilities (:agentCapabilities init)))))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]}
  accepts-images?
  "Whether the connection's agent advertised image prompts (`promptCapabilities.image`) when it
   initialized. An agent that said nothing accepts none."
  [conn]
  (true? (get-in conn [:agent-capabilities :promptCapabilities :image])))

(defn ^{:malli/schema [:=> [:cat :map :map] :string]}
  new-session!
  "Create a session in `:cwd`. `:meta` is the adapter-specific `_meta` (claude-agent-acp reads
   Claude Code options under `:claudeCode`). Its session id."
  [conn {:keys [cwd meta]}]
  (:sessionId (request conn "session/new"
                       (cond-> {:cwd cwd :mcpServers []} meta (assoc :_meta meta))
                       request-timeout-ms)))

(defn ^{:malli/schema [:=> [:cat :map :string :map] :any]}
  load-session!
  "Load session `session-id`, which replays its history to the handler as session updates before
   this returns. Takes the same `:cwd` and `:meta` as `new-session!`."
  [conn session-id {:keys [cwd meta]}]
  (request conn "session/load"
           (cond-> {:sessionId session-id :cwd cwd :mcpServers []} meta (assoc :_meta meta))
           request-timeout-ms))

(defn ^{:malli/schema [:=> [:cat :map :string :string] :any]}
  set-mode!
  "Set a session's mode — for claude-agent-acp, its permission mode, e.g. \"bypassPermissions\"."
  [conn session-id mode]
  (request conn "session/set_mode" {:sessionId session-id :modeId mode} request-timeout-ms))

(defn ^{:malli/schema [:=> [:cat :map :string [:sequential :map]] :any]}
  prompt!
  "Send `blocks`, ACP content blocks, as one prompt, as given. Returns a future of the turn's
   result (`:stopReason` among it), which throws when the turn fails. Updates arrive at the handler
   while it runs; a turn has no time limit here, and `cancel!` is how one is stopped."
  [conn session-id blocks]
  (future (request conn "session/prompt" {:sessionId session-id :prompt (vec blocks)} nil)))

(defn ^{:malli/schema [:=> [:cat :map :string] :any]}
  cancel!
  "Ask the agent to stop a session's running turn. The turn's prompt then ends with stop reason
   \"cancelled\"."
  [conn session-id]
  (write! conn {:method "session/cancel" :params {:sessionId session-id}}))

(defn ^{:malli/schema [:=> [:cat :map :any :any] :any]}
  respond!
  "Answer the agent's request `request-id` with `result`."
  [conn request-id result]
  (write! conn {:id request-id :result result}))

(defn ^{:malli/schema [:=> [:cat :map] :any]}
  close!
  "Stop the agent process. Requests still waiting throw."
  [{:keys [destroy pending]}]
  (try (destroy) (catch Throwable _ nil))
  (fail-pending! pending "the connection was closed"))
