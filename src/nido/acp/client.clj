(ns nido.acp.client
  "One Agent Client Protocol connection: an agent adapter in a container of its own, spoken to in
   JSON-RPC 2.0, one JSON message per line, over the one TCP connection its container's relay takes
   (`nido.platform.chat-relay`), which passes the lines on unchanged.

   HIDES the connection, the framing, request-id correlation, and which ACP methods and protocol
   version are spoken. A caller creates or loads sessions and prompts them. Every notification and
   every request the agent makes of the client goes to the one `:on-message` handler the caller
   supplied, as the decoded message with keyword keys. That handler runs on the reader thread, so it
   must not block on a request to the same connection.

   Speaks ACP protocol version 1, and advertises no client file-system or terminal capability: the
   agent edits and runs commands with its own tools, in the directory its session was created in.
   What the agent advertises back is kept on the connection, and `accepts-images?` reads it.

   A request answers with the decoded `result`, or throws ex-info carrying the agent's `error`. When
   the connection ends, as it does with its agent, every request still waiting throws, and the handler receives one
   `{:method \"_nido/exited\"}`. A connection that took over a turn an earlier one began starts no
   session: the handler receives the questions that turn's agent asks and, at its end, one
   `{:method \"_nido/turn-ended\"}`; it can be cancelled, and nothing else asked."
  (:require [cheshire.core :as json]
            [clojure.java.io :as io]
            [nido.platform.chat-relay :as relay]))

(def ^:private protocol-version 1)

(def ^:private request-timeout-ms
  "How long a request other than a prompt waits for its answer. A session load replays the whole
   history before it answers, which is the slowest of them."
  120000)

(def ^:private reach-ms
  "How long the relay of a container just started is given to answer: its image starts, and the
   network learns its name."
  60000)

(defn- hello
  "The relay's answer to the key on socket `s`, or nil where it closed the connection, as it does to
   a wrong one, or said nothing it could be."
  [^java.net.Socket s ^java.io.BufferedReader r key]
  (.setSoTimeout s 10000)
  (doto (.getOutputStream s)
    (.write (.getBytes (str (json/generate-string {:nido-relay relay/version :key key}) "\n") "UTF-8"))
    (.flush))
  (let [m (try (json/parse-string (.readLine r) true) (catch Exception _ nil))]
    (.setSoTimeout s 0)
    (when (:nido-relay m) m)))

(defn- open-process
  "The agent `agent` ({:host :port :key}) as its container's relay passes it on
   (`nido.platform.chat-relay`): {:in OutputStream :reader Reader :destroy fn :took-over}, :took-over nil where
   the agent was started for this connection, else :turn where a turn an earlier one began still
   runs, or :idle where none does. Waits up to `reach-ms` for a relay that does not answer yet, as
   a container just started. `:destroy` ends the agent with its container. A seam, so tests can
   speak the protocol over pipes."
  [{{:keys [host port key]} :agent}]
  (let [deadline (+ (System/currentTimeMillis) reach-ms)]
    (loop []
      (let [s (java.net.Socket.)
            r (try
                (.connect s (java.net.InetSocketAddress. ^String host (int port)) 5000)
                (let [rd (io/reader (.getInputStream s))]
                  (if-let [m (hello s rd key)]
                    {:m m :reader rd}
                    {:why "it did not take the key"}))
                (catch Exception e {:why (or (ex-message e) (str e))}))]
        (if-let [m (:m r)]
          (do (.setTcpNoDelay s true)
              {:in (.getOutputStream s) :reader (:reader r)
               :took-over (when-not (:fresh m) (if (:turn m) :turn :idle))
               :destroy (fn []
                          (try (doto (.getOutputStream s)
                                 (.write (.getBytes "{\"nido-relay\":\"end\"}\n" "UTF-8"))
                                 (.flush))
                               (catch Exception _ nil))
                          (.close s))})
          (do (try (.close s) (catch Exception _ nil))
              (when (> (System/currentTimeMillis) deadline)
                (throw (ex-info (str "the agent's container did not answer: " (:why r)) {:host host :port port})))
              (Thread/sleep 250)
              (recur)))))))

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
  "Connect to the agent `:agent` ({:host :port :key}, as the core answers it) and initialize it.
   Returns the connection. `:on-message` receives every notification and agent request. While
   `:held?` (a fn of no arguments) answers true — the agent waits to be started, as its admission
   makes it — initialize's timeout does not run. A connect that throws ends the agent.

   Where the agent was started for an earlier connection it is not initialized again, and the
   connection says so: `:took-over` :turn where a turn runs, :idle where none does, for a caller to
   close and have a new agent started."
  [{:keys [on-message held?] :or {held? (constantly false)} :as opts}]
  (let [{:keys [in out reader destroy took-over]} (open-process opts)
        conn {:writer  (io/writer in)
              ;; the relay's first line was read from it already
              :reader  (or reader (io/reader out))
              :pending (atom {})
              :next-id (atom 0)
              :destroy destroy}]
    (doto (Thread. #(read-loop conn (or on-message (fn [_]))) "acp-reader")
      (.setDaemon true)
      (.start))
    (if took-over
     (assoc conn :took-over took-over)
     (let [init (try (request conn "initialize"
                             {:protocolVersion    protocol-version
                              :clientCapabilities {:fs {:readTextFile false :writeTextFile false} :terminal false}}
                             request-timeout-ms held?)
                    (catch Throwable e (destroy) (throw e)))]
      (assoc conn :agent-capabilities (:agentCapabilities init))))))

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
  "End the agent and the connection. Requests still waiting throw."
  [{:keys [destroy pending]}]
  (try (destroy) (catch Throwable _ nil))
  (fail-pending! pending "the connection was closed"))
