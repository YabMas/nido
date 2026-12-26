(ns nido.core.api
  "How anything outside the daemon changes or reads nido: requests over a Unix domain socket.

   Two servers speak it, both in the core's process. The command socket answers commands and
   `:position` only — no read waits behind a command [read-cannot-stall-write]. The read socket
   (`nido.core.read`) answers every read, the feed and `:position`, and refuses commands. A server answers an op it does not
   serve {:error :not-served-here :op op}.

   The wire is one EDN map per line each way. A request is one of
     {:op :command :key k :ws ws :command {...} :input? bool}
         -> the outcome committed under k (see `nido.core.writer/submit!`)
     {:op :state :ws ws}            -> {:state ...}, read from committed state
     {:op :states :prefix p}        -> {:states {ws state}}, every workstream whose key starts with p
     {:op :entries :ws ws :seqs [n]} -> {:entries {n content}}, the content of ledger entries
     {:op :records :ws ws [:from n :to m :kinds [k]]}
                                    -> {:records [record]}, a stream's records by seq
     {:op :records :prefix p [:kinds [k]]}
                                    -> {:streams {ws [record]}}, every stream under p's records
     {:op :summaries :project p}   -> {:summaries {ws summary}}, every workstream of project p
                                       summarised (`nido.core.domain/summary`)
     {:op :asking :project p}      -> {:asking {ws state}}, the states of project p's workstreams
                                       a person owes a move now
     {:op :project-states :project p [:open? b :summaries? b :newest-of [kind]]}
                                    -> {:states {ws state} [:summaries {ws summary}]
                                        [:contents {ws {seq content}}]}, project p's workstreams in
                                       one read (`nido.core.store/project-states`)
     {:op :workstreams}             -> {:workstreams [...]}
     {:op :accounting :from t :to t [:prefix p]}
                                    -> {:rows [row]}, every AccountingRow ended in [from, to), of
                                       streams whose key starts with p
     {:op :enclosures :from t :to t} -> {:enclosures [enclosure]}, every Enclosure an Attempt
                                       recorded whose Job is live or ended in [from, to)
                                       (`nido.core.store/enclosures`)
     {:op :queues}                  -> {:queues [queue]}, every resource of the catalogue a live Job
                                       holds or waits on, as the dispatcher counts it
                                       (`nido.core.buffer/queues`)
     {:op :subscribe :from pos}     -> a stream of feed messages, one per line: the catch-up,
                                       then {:caught-up true :pos p}, then live, ending in
                                       {:cut-off true :resume-from pos} if the reader falls behind
     {:op :follow :rel r :where slice [:from {:life id :pos p}]}
                                    -> the rows of a derived relation whose attributes equal the
                                       slice's, kept as they change: {:following id :resumed? b},
                                       then messages as `nido.libraries.murmur.client` reads them,
                                       one per line, the whole first unless :resumed?, until a
                                       :cut-off, where the connection ends, and among them
                                       {:behind {:since t :pos p}} where a commit made at t is not in
                                       them yet: they are current again from p on; or {:error rule
                                       :why w} alone, with :standing where they will be had later. `:from` names a view held of the same life, or is
                                       {:wrong why} where the rows held were found not to be the core's
                                       (`nido.core.derivation/subscribe!`)
     {:op :position}                -> {:position p}, the last transaction of the log it holds
     {:op :runtime :verb v :arg a [:env {name value}] [:token t]}
                                    -> the runtime command a process that reaches no runtime
                                       asks the core to make for it, as the core answers it
                                       (`nido.platform.runtime/answer`): a Job's container
                                       started, read, ended or removed, a session verb, or an
                                       upgrade begun. Served by the command socket — for a
                                       container whose token `t` the core handed it, and only
                                       for Jobs it opened and session verbs — and by the control
                                       socket, which only the clutch's privileged containers
                                       mount, for everything.
   A read may name `:at-least` a position — the one a command was answered with — and is then
   answered once the server holds that position, or {:error :behind :position p :at-least n} when
   it does not within `:await`'s deadline: so whoever sent a command reads what it wrote.
   Anything else is answered {:error ...}. The text is only ever read as EDN data.

   The server is given what it serves as functions, and requires nothing of the daemon — each
   optional, an op whose function is not given being one it does not serve:
     :submit        (fn [envelope]) -> a promise of the outcome (`nido.core.writer/submit!`)
     :position      (fn []) -> the last position held
     :runtime       (fn [{:keys [verb arg env]}]) -> the answer to a runtime command
     :await         (fn [pos]) -> whether `pos` is held, waiting for it under a deadline
     :admit         (fn [f]) -> what (f) answers, once a read may run — answered and its reply
                    written out to text, or a subscription's catch-up read: how a server bounds
                    the reads it builds at once
     :open-session  (fn []) -> {:state (fn [ws]) :states (fn [prefix]) :entries (fn [ws seqs])
                     :records (fn [ws opts]) :prefix-records (fn [prefix opts])
                     :summaries (fn [project]) :asking (fn [project])
                     :project-states (fn [project opts]) :accounting (fn [from to prefix])
                     :enclosures (fn [from to]) :queues (fn []) :workstreams (fn []) :subscribe (fn [from]) :follow (fn [rel where from]) :close (fn [])}, one per connection, opened on its first read; :subscribe
                     answers {:next (fn [timeout-ms]) -> message, nil or a cut-off; :close (fn [])},
                     and :follow, which may be left out, {:ok {:life :resumed? :next :overdue :close}} or {:failed f}
   Reads never go through the writer: a session reads the committed state the store it is given
   last published, each read from one snapshot of it, so a read never waits on a commit. Each connection is served by a virtual thread
   that blocks on its socket, so an idle connection costs nothing.

   So this namespace, which holds the wire format, loads under bb too, and the client below is
   what bb tasks and agents' tools use."
  (:require [clojure.edn :as edn]
            [clojure.java.io :as io])
  (:import [java.io BufferedReader BufferedWriter InputStreamReader OutputStreamWriter]
           [java.net StandardProtocolFamily UnixDomainSocketAddress]
           [java.nio.channels Channels ServerSocketChannel SocketChannel]
           [java.nio.charset StandardCharsets]
           [java.nio.file Files Path]))

(defn- read-request [^String line]
  (try (let [r (edn/read-string line)] (if (map? r) r {:op ::malformed}))
       (catch Exception _ {:op ::malformed})))

(defn- send-text! [^BufferedWriter w ^String text]
  (.write w text) (.newLine w) (.flush w))

(defn- send! [w x] (send-text! w (pr-str x)))

(def ^:private command-timeout-ms
  "How long a connection waits for a command's outcome before answering {:error :timeout}. The
   command may still commit; resending it under the same key answers its outcome."
  60000)

(defn- stream-feed! [session ^BufferedWriter w from admit]
  ;; the catch-up is read under the server's admission, like any read; what follows is not
  (let [{:keys [next close]} (admit #((:subscribe session) (or from 0)))]
    (try
      (loop []
        ;; No heartbeat: a client that went away is found by the write that fails, or, while
        ;; nothing is written to it, costs one parked virtual thread until its buffer fills.
        (let [m (next Integer/MAX_VALUE)]
          (cond
            (nil? m)        (recur)
            (:cut-off m)    (send! w m)
            :else           (do (send! w m) (recur)))))
      (finally (close)))))

(def ^:private look-ms "How often a client that follows rows, and is sent nothing, is looked after for being behind." 5000)

(defn- stream-rows!
  "Send what a `:follow` asks for until it is cut off or its client is gone. Not under the server's
   admission: it may wait for the engine, and a read never does."
  [session ^BufferedWriter w {:keys [rel where from]}]
  (let [follow (:follow session)
        {:keys [ok failed]} (cond (nil? follow) {:failed {:rule :not-served-here}}
                                  (and (keyword? rel) (map? where)) (follow rel where from)
                                  :else {:failed {:rule :follow-needs-a-relation-and-a-slice}})]
    (if failed
      (send! w (-> failed (dissoc :rule) (assoc :error (:rule failed))))
      (let [{:keys [life resumed? next overdue close]} ok]
        (try
          (send! w {:following life :resumed? resumed?})
          (loop [said nil]
            (let [m (next (if overdue look-ms Integer/MAX_VALUE))
                  late (when overdue (overdue))]
              ;; before the rows, which else read as current from one late commit to the next
              (when (and late (not= late said) (not= :cut-off (:type m))) (send! w {:behind late}))
              (when m (send! w m))
              (when-not (= :cut-off (:type m)) (recur late))))
          (finally (close)))))))

(defn- read-answer [session req]
  (case (:op req)
    :state       (if (string? (:ws req)) {:state ((:state @session) (:ws req))} {:error :workstream-missing})
    :states      (if (string? (:prefix req))
                   {:states ((:states @session) (:prefix req))}
                   {:error :prefix-missing})
    :entries     (if (and (string? (:ws req)) (sequential? (:seqs req)) (every? int? (:seqs req)))
                   {:entries ((:entries @session) (:ws req) (:seqs req))}
                   {:error :entries-need-a-workstream-and-seqs})
    :records     (let [opts (select-keys req [:from :to :kinds])]
                   (cond
                     (string? (:ws req))     {:records ((:records @session) (:ws req) opts)}
                     (string? (:prefix req)) {:streams ((:prefix-records @session) (:prefix req) opts)}
                     :else                   {:error :records-need-a-stream-or-prefix}))
    :summaries   (if (string? (:project req))
                   {:summaries ((:summaries @session) (:project req))}
                   {:error :project-missing})
    :stamp       (cond (string? (:ws req))     {:stamp ((:stamp @session) (:ws req))}
                       (string? (:prefix req)) {:stamp ((:prefix-stamp @session) (:prefix req))}
                       :else                   {:error :workstream-or-prefix-missing})
    :stamps      (if (string? (:project req))
                   {:stamps ((:stamps @session) (:project req))}
                   {:error :project-missing})
    :asking      (if (string? (:project req))
                   {:asking ((:asking @session) (:project req))}
                   {:error :project-missing})
    :project-states (if (string? (:project req))
                      ((:project-states @session) (:project req)
                       (select-keys req [:open? :summaries? :newest-of]))
                      {:error :project-missing})
    :workstreams {:workstreams ((:workstreams @session))}
    :accounting  (if (and (int? (:from req)) (int? (:to req)))
                   {:rows ((:accounting @session) (:from req) (:to req) (:prefix req))}
                   {:error :accounting-needs-from-and-to})
    :queues      {:queues ((:queues @session))}
    :enclosures  (if (and (int? (:from req)) (int? (:to req)))
                   {:enclosures ((:enclosures @session) (:from req) (:to req))}
                   {:error :enclosures-need-from-and-to})
    {:error :unknown-op :op (:op req)}))

(def ^:private reads
  #{:state :states :entries :records :summaries :stamp :stamps :asking :project-states
    :workstreams :accounting :queues :enclosures})

(defn- answer
  "The reply to `req`, or ::read when it is a read to answer from the session — which the caller
   answers and sends under the server's admission."
  [{:keys [submit position await open-session] :as handlers} req]
  (cond
    (= ::malformed (:op req))
    {:error :malformed}

    (= :command (:op req))
    (if submit
      (deref (submit (select-keys req [:key :ws :command :input?])) command-timeout-ms {:error :timeout})
      {:error :not-served-here :op :command})

    (= :position (:op req))
    (if position {:position (position)} {:error :not-served-here :op :position})

    (= :runtime (:op req))
    (if-let [f (:runtime handlers)]
      (try (f (select-keys req [:verb :arg :env :token]))
           (catch Exception e {:error :runtime-failed :message (or (ex-message e) (str (class e)))}))
      {:error :not-served-here :op :runtime})

    (and (or (reads (:op req)) (#{:subscribe :follow} (:op req))) (not open-session))
    {:error :not-served-here :op (:op req)}

    (and (int? (:at-least req)) await (not (await (:at-least req))))
    {:error :behind :position (position) :at-least (:at-least req)}

    :else ::read))


(defn- serve-connection!
  "Serve one connection until its client hangs up. A client that hangs up first is the ordinary end
   of a connection, wherever it is noticed — reading, writing, or the writer's flush as it closes."
  [{:keys [open-session admit] :as handlers} ^SocketChannel ch]
  (let [session (delay (open-session))
        ;; a read is admitted while it is answered and its reply written out to text, so the
        ;; bound covers the reply's building too
        admit (or admit (fn [f] (f)))]
    (try
      (with-open [ch ch
                  r (BufferedReader. (InputStreamReader. (Channels/newInputStream ch) StandardCharsets/UTF_8))
                  w (BufferedWriter. (OutputStreamWriter. (Channels/newOutputStream ch) StandardCharsets/UTF_8))]
        (loop []
          (when-let [line (.readLine r)]
            (let [req (read-request line)]
              (cond
                (and (= :subscribe (:op req)) open-session) (stream-feed! @session w (:from req) admit)
                (and (= :follow (:op req)) open-session)    (stream-rows! @session w req)
                :else
                (let [a (answer handlers req)]
                  (if (= ::read a)
                    ;; built and written out to text under admission; sent after it, so a client
                    ;; that stops reading holds its own connection only, never a turn
                    (send-text! w (admit #(pr-str (read-answer session req))))
                    (send! w a))
                  (recur)))))))
      (catch java.io.IOException _ nil)
      (finally (when (realized? session) ((:close @session)))))))

(defn ^{:malli/schema [:=> [:cat :map] :map]} serve!
  "Listen on the Unix socket at `:socket` (a stale file there is replaced) and serve each
   connection on a virtual thread with `:submit` and `:open-session` (see the namespace doc).
   Answers the server; `close!` stops it."
  [{:keys [socket] :as handlers}]
  (let [path (Path/of ^String socket (make-array String 0))
        _    (io/make-parents (io/file socket))
        _    (Files/deleteIfExists path)
        srv  (doto (ServerSocketChannel/open StandardProtocolFamily/UNIX)
               (.bind (UnixDomainSocketAddress/of path)))
        acceptor (Thread/startVirtualThread
                  (fn []
                    (try
                      (loop []
                        (let [ch (.accept srv)]
                          (Thread/startVirtualThread #(serve-connection! handlers ch))
                          (recur)))
                      (catch java.nio.channels.ClosedChannelException _ nil))))]
    {:server srv :acceptor acceptor :path path}))

(defn ^{:malli/schema [:=> [:cat :map] :nil]} close!
  "Stop accepting connections and remove the socket file. Connections already open run on until
   their client closes them."
  [{:keys [^ServerSocketChannel server ^Path path]}]
  (.close server)
  (Files/deleteIfExists path)
  nil)

;; ── a client, for JVM callers and tests ──────────────────────────────────────

(defn ^{:malli/schema [:=> [:cat :string] :string]} read-socket-of
  "The read model's socket beside the core's socket `socket`."
  [socket]
  (str (.getParent (io/file socket)) "/read.sock"))

(defn ^{:malli/schema [:=> [:cat :string] :map]} connect
  "Open a connection to the daemon listening at `socket`."
  [socket]
  (let [ch (SocketChannel/open (UnixDomainSocketAddress/of ^String socket))]
    {:channel ch
     :reader (BufferedReader. (InputStreamReader. (Channels/newInputStream ch) StandardCharsets/UTF_8))
     ;; read of the connection past the last line answered
     :past   (StringBuilder.)
     :writer (BufferedWriter. (OutputStreamWriter. (Channels/newOutputStream ch) StandardCharsets/UTF_8))}))

(defn- next-line!
  "The next whole line on connection `conn`, or nil where it ended after one. Throws an IOException
   where it ended within one, as when the core was killed while it wrote: what came of that line says
   nothing."
  [{:keys [^BufferedReader reader ^StringBuilder past]}]
  (let [chars (char-array 8192)]
    (loop [from 0]
      (let [end (.indexOf past "\n" (int from))]
        (if-not (neg? end)
          (let [line (.substring past 0 end)] (.delete past 0 (inc end)) line)
          (let [from (.length past), n (.read reader chars)]
            (cond (pos? n)     (do (.append past chars 0 n) (recur from))
                  (pos? from)  (throw (java.io.IOException. "the connection ended within a message"))
                  :else        nil)))))))

(defn ^{:malli/schema [:=> [:cat :map :map] :any]} request
  "Send `req` on connection `conn` and answer the reply."
  [conn req]
  (send! (:writer conn) req)
  (some-> (next-line! conn) edn/read-string))

(def ^:private answer-ms
  "How long one question whether a daemon answers waits. A daemon may take the connection and say
   nothing, its process stuck, and a read of its reply would then never end."
  5000)

(declare disconnect)

(defn ^{:malli/schema [:=> [:cat :string] :any]} answer-of
  "What the daemon listening at `socket` replies when asked for its position, or nil where nothing
   listens there or no reply came within `answer-ms`: whether it answers, asked so that the asking
   always ends."
  [socket]
  (let [reply (promise)
        conn  (atom nil)
        t     (doto (Thread. ^Runnable
                             (fn []
                               (deliver reply (try (let [c (connect socket)]
                                                     (reset! conn c)
                                                     (try (request c {:op :position}) (finally (disconnect c))))
                                                   (catch Throwable _ nil)))))
                (.setDaemon true)
                (.setName "nido-answer-of")
                (.start))
        r     (deref reply answer-ms ::none)]
    (if (not= ::none r)
      r
      ;; either ends what the thread is blocked in: the connecting, or the reading
      (do (.interrupt t)
          (some-> @conn disconnect)
          nil))))

(defn ^{:malli/schema [:=> [:cat :map :int] :nil]} subscribe
  "Turn connection `conn` into a subscription from position `from`; read it with `next-message`."
  [conn from]
  (send! (:writer conn) {:op :subscribe :from from})
  nil)

(defn ^{:malli/schema [:=> [:cat :map :keyword :map [:maybe :map]] :nil]} follow
  "Turn connection `conn` into a subscription to the slice `where` of the derived relation `rel`, going
   on `from` {:life :pos} where that is still to be had; read it with `next-message`."
  [conn rel where from]
  (send! (:writer conn) {:op :follow :rel rel :where where :from from})
  nil)

(defn ^{:malli/schema [:=> [:cat :map] :any]} next-message
  "The next line of a subscription stream on `conn`, read as EDN; nil once the stream has ended. Throws
   an IOException where the connection ended within a line."
  [conn]
  (some-> (next-line! conn) edn/read-string))

(defn ^{:malli/schema [:=> [:cat :map] :nil]} disconnect
  "Close a connection."
  [conn]
  (.close ^SocketChannel (:channel conn))
  nil)
