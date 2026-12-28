(ns nido.ui.session-route
  "The dashboard as the front door to every session's app in nido's runtime: a connection whose
   first request's Host is `<session>.<project>.localhost` — any port — is joined to the app port of
   that session's container on the clutch's network, as the session's registry entry records it
   (`:route` {:host :port}), for that one request and its answer: the browser's own request — its Host, every
   header, a WebSocket handshake with its subprotocols — reaches the app as the browser sent it, and
   the app's answer — a redirect built from that Host, an event stream as it is written, the
   subprotocol the app chose — reaches the browser as the app wrote it, but for what each says of its
   connection, which is that it ends. Only the dashboard's port is
   published, so this is how a browser reaches an app. A host naming no session that is up is
   answered 404 saying so; every other connection is the dashboard's own, joined to its HTTP server
   on a loopback port of its own (`front!`).

   Such a connection is a guest's page's, and its request is read before the app gets it, and none behind it
   passes: one that a page of any other origin sent, a WebSocket's handshake among them, is
   answered 403 and ends the connection (`refused`), so no session's page asks another's app. A link
   followed into an app in a tab of its own is answered.

   A Host `<session>.<project>.preview.localhost` is joined the same way to the running
   preview of that session's code, where `nido.session.preview/running-at` finds it — a container of
   its own. Joining it starts none. The preview, a dashboard itself, is reached under that name and reads it as naming no
   session of its own to route to.

   A request naming a session that reaches the dashboard's HTTP server anyway — on a connection
   whose first request was the dashboard's — is answered 421, which tells a client to ask again on a
   connection of its own (`wrap`).

   HIDES the host-name parsing, the registry lookup, how a request is read of a connection, and the
   joining of connections and their end."
  (:require [clojure.string :as str]
            [nido.session.container :as csession]
            [nido.session.preview :as preview]
            [nido.session.state :as state])
  (:import [java.io InputStream OutputStream]
           [java.net InetSocketAddress ServerSocket Socket SocketException]))

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] [:maybe [:tuple :string :string]]]}
  preview-of-host
  "[session-part project] a Host header `host` names as `<session>.<project>.preview.localhost[:port]`,
   or nil where it names none. Pure."
  [host]
  (when-let [[_ s p] (re-matches #"(?i)([A-Za-z0-9-]+)\.([A-Za-z0-9_-]+)\.preview\.localhost(?::\d+)?" (str host))]
    [s p]))

(defn ^{:malli/schema [:=> [:cat [:maybe :string]] [:maybe [:tuple :string :string]]]}
  session-of-host
  "[session-part project] a Host header `host` names as `<session>.<project>.localhost[:port]`, or
   nil where it names none — a session's preview (`preview-of-host`) included. Pure."
  [host]
  (when-let [[_ s p] (re-matches #"(?i)([A-Za-z0-9_.-]+?)\.([A-Za-z0-9_-]+)\.localhost(?::\d+)?" (str host))]
    (when-not (preview-of-host host) [s p])))

(defn ^{:malli/schema [:=> [:cat :map :string :string] [:maybe :map]]}
  route-in
  "The {:host :port} registry `registry` routes session part `s` of project `p` to: the `:route`
   of the entry whose project is `p` and whose session's container name part is `s`. Pure."
  [registry s p]
  ;; a host name is case-insensitive: a browser may send it in any case
  (some (fn [[_ e]] (when (and (= (str/lower-case p) (str/lower-case (str (:project-name e))))
                               (= (str/lower-case s) (csession/session-part (str (:session-name e))))
                               (:route e))
                      (:route e)))
        registry))

(def ^:private head-limit
  "The most bytes of a connection's first request read to find its Host: past it, or before a head
   ends, the connection is the dashboard's, whose server answers what it makes of it."
  65536)

(defn ^{:malli/schema [:=> [:cat :any] [:maybe :string]]}
  host-of-head
  "The Host header's value in request head `head` (bytes, or a string: the request line and header
   lines up to the blank line), trimmed; nil where it names none. Pure."
  [head]
  (let [s (if (string? head) head (String. ^bytes head java.nio.charset.StandardCharsets/ISO_8859_1))]
    (some (fn [line] (when-let [[_ v] (re-matches #"(?i)host:\s*(.*?)\s*" line)] (not-empty v)))
          (rest (str/split (first (str/split s #"\r?\n\r?\n" 2)) #"\r?\n")))))

(defn- head-end
  "The index just past the blank line ending a request head in the first `n` bytes of `buf`, or nil."
  [^bytes buf n]
  (loop [i 3]
    (cond (>= i n) nil
          (and (= 10 (aget buf i)) (= 13 (aget buf (- i 1))) (= 10 (aget buf (- i 2))) (= 13 (aget buf (- i 3))))
          (inc i)
          (and (= 10 (aget buf i)) (= 10 (aget buf (- i 1)))) (inc i)
          :else (recur (inc i)))))

(defn- read-head
  "What `in` delivers until its first request's head has ended, it ends, or `head-limit` bytes
   arrived: {:bytes the bytes read (the head, and whatever of the body came with it) :head? whether
   a whole head is among them}."
  [^InputStream in]
  (let [buf (byte-array head-limit)]
    (loop [n 0]
      (let [r (if (< n head-limit) (.read in buf n (- head-limit n)) -1)
            n (if (pos? r) (+ n r) n)]
        (cond (and (pos? r) (head-end buf n)) {:bytes (java.util.Arrays/copyOf buf n) :head? true}
              (pos? r) (recur n)
              :else {:bytes (java.util.Arrays/copyOf buf n) :head? false})))))

(defn- plain-answer!
  "Answer on `out` with `status` and text `body`, closing the connection."
  [^OutputStream out status reason body]
  (let [b (.getBytes (str body) "UTF-8")]
    (.write out (.getBytes (str "HTTP/1.1 " status " " reason "\r\nContent-Type: text/plain; charset=utf-8\r\n"
                                "X-Content-Type-Options: nosniff\r\n"
                                "Content-Length: " (alength b) "\r\nConnection: close\r\n\r\n") "ISO-8859-1"))
    (.write out b)
    (.flush out)))

(def ^:private ended-wait-ms
  "How long a joined connection is kept once one side has ended and nothing more has moved over it: long
   enough for an app to answer what a client that has done sending asked."
  30000)

(defn- pump!
  "Copy `from` to `to` as it arrives until `from` ends or either fails, calling `moved!` at each piece."
  [^InputStream from ^OutputStream to moved!]
  (let [buf (byte-array 16384)]
    (loop []
      (let [n (.read from buf)]
        (when-not (neg? n)
          (when (pos? n) (.write to buf 0 n) (.flush to) (moved!))
          (recur))))))

(defn- joined-until-ended!
  "Run `up!` and `down!`, which each carry one way of a connection between `client` and `upstream` and are
   handed a fn to call as something moves, each on a virtual thread of its own; as one returns or throws,
   the socket it wrote to is told there is no more. Ends once both have, or once one has and nothing has
   moved for `ended-wait-ms`; then both sockets are closed. While neither side has ended it is kept,
   however long nothing moves: an event stream or a WebSocket at rest."
  [^Socket client ^Socket upstream up! down!]
  (let [moved  (atom (System/currentTimeMillis))
        moved! #(reset! moved (System/currentTimeMillis))
        a-side (promise)
        both   (promise)
        left   (atom 2)
        carry! (fn [way ^Socket to]
                 (Thread/startVirtualThread
                  (fn []
                    (try (way moved!) (catch Throwable _ nil))
                    (try (.shutdownOutput to) (catch Exception _ nil))
                    (moved!)
                    (deliver a-side true)
                    (when (zero? (swap! left dec)) (deliver both true)))))]
    (try
      (carry! up! upstream)
      (carry! down! client)
      @a-side
      (loop []
        (let [wait (- (+ @moved ended-wait-ms) (System/currentTimeMillis))]
          (when (and (pos? wait) (= ::waiting (deref both wait ::waiting))) (recur))))
      (finally (try (.close upstream) (catch Exception _ nil))
               (try (.close client) (catch Exception _ nil))))
    nil))

(defn ^{:malli/schema [:=> [:cat :any :any :any] :nil]}
  join!
  "Join connection `client` to connection `upstream`, `first-bytes` — what was read of `client`
   already — sent upstream first: each way copied as it arrives, until both have ended, or one has and
   the other has been silent for `ended-wait-ms`; then both closed. Blocks its caller until then."
  [^Socket client ^Socket upstream ^bytes first-bytes]
  (joined-until-ended!
   client upstream
   (fn [moved!]
     (let [out (.getOutputStream upstream)]
       (.write out first-bytes)
       (.flush out)
       (pump! (.getInputStream client) out moved!)))
   (fn [moved!] (pump! (.getInputStream upstream) (.getOutputStream client) moved!))))

;; ---------------------------------------------------------------------------
;; Who asks a session's app
;;
;; A browser lets any page it has open send a request to any host name, so the app of one session could be
;; asked by the page of another. Only the browser knows who asks, and says so in the request's own headers,
;; so each request of a connection is read before the app gets it.

(defn- parse-head
  "{:method :headers} of request head `s`, its header names in lower case, as pairs in their order; nil where
   it is not written exactly as HTTP/1 has it, which another reader could take for another request."
  [s]
  (let [[line & fields] (str/split s #"\r\n")
        [_ method]      (re-matches #"([!#$%&'*+.^_`|~0-9A-Za-z-]+) [^\s\u0000]+ HTTP/1\.[01]" (str line))
        headers         (map #(re-matches #"([!#$%&'*+.^_`|~0-9A-Za-z-]+):[ \t]*([^\r\n\u0000]*?)[ \t]*" %) fields)]
    (when (and method (every? some? headers))
      {:method method :headers (mapv (fn [[_ k v]] [(str/lower-case k) v]) headers)})))

(defn- header-values [{:keys [headers]} k]
  (keep (fn [[n v]] (when (= k n) (str/lower-case v))) headers))

(defn- body-of
  "How request `head`'s body is framed: its length, 0 where it has none, or :chunked; nil where that is not
   said in one way alone."
  [head]
  (let [length (distinct (header-values head "content-length")) coding (header-values head "transfer-encoding")]
    (cond
      (seq coding)   (when (and (= ["chunked"] coding) (empty? length)) :chunked)
      (empty? length) 0
      (and (= 1 (count length)) (re-matches #"\d{1,18}" (first length))) (parse-long (first length)))))

(defn ^{:malli/schema [:=> [:cat :string :string] [:maybe [:tuple :int :string :string]]]}
  refused
  "[status reason why] a request whose head is `head` (the request line and header lines up to the blank
   line) is refused with on a connection joined to what `host` names, or nil where it goes on: one that
   cannot be read in one way alone; one for another host; and one that the browser says a page of any
   other origin sent — another session's or another port's among them — by a Sec-Fetch-Site other than
   same-origin and none, or an Origin that is not this host's own. A link followed here in a tab of its
   own is no such request, a WebSocket's handshake is one as any other. A request that says nothing of
   these comes from no browser page, and goes on. Pure."
  [head host]
  (let [{:keys [method] :as h} (parse-head head)
        own      (str/lower-case (str host))
        one      (fn [k] (let [vs (header-values h k)] (when (= 1 (count vs)) (first vs))))
        foreign? (or (some #(not (#{"same-origin" "none"} %)) (header-values h "sec-fetch-site"))
                     (some #(not= % (str "http://" own)) (header-values h "origin")))
        opened?  (and (= "GET" method) (= "navigate" (one "sec-fetch-mode")) (= "document" (one "sec-fetch-dest")))]
    (cond
      (or (nil? h) (nil? (body-of h))) [400 "Bad Request" "this request is not written so that it can be read in one way alone"]
      (not= own (one "host"))          [421 "Misdirected Request" (str "this connection is " own "'s; ask again on a new one")]
      (and foreign? (not opened?))     [403 "Forbidden" (str "only a page of " own " may ask it; this came from " (or (one "origin") "another site's page"))])))

(defn- source
  "What reads a connection of which `first-bytes` were read already: a mutable [bytes from to in], the bytes
   between the two indexes read and not taken yet."
  [first-bytes in]
  (volatile! [first-bytes 0 (alength ^bytes first-bytes) in]))

(defn- more!
  "Read more of `src` behind what it holds; false at its end."
  [src]
  (let [[^bytes held from to ^InputStream in] @src
        have (- to from)
        buf  (byte-array (+ have 16384))]
    (System/arraycopy held from buf 0 have)
    (let [n (.read in buf have 16384)]
      (vreset! src [buf 0 (+ have (max 0 n)) in])
      (not (neg? n)))))

(defn- take-through!
  "What `src` delivers up to and with the first of `ends`, at most `limit` bytes, as a string of one char a
   byte; ::ended where it ends before, ::long where the limit comes first."
  [src ends limit]
  (loop []
    (let [[^bytes held from to in] @src
          s  (String. held (int from) (int (- to from)) "ISO-8859-1")
          at (->> ends (keep (fn [e] (let [i (.indexOf s ^String e)] (when-not (neg? i) (+ i (count e)))))) sort first)]
      (cond (and at (<= at limit)) (do (vreset! src [held (+ from at) to in]) (subs s 0 at))
            (or at (< limit (count s))) ::long
            (more! src) (recur)
            :else ::ended))))

(defn- pass!
  "Copy `n` bytes of `src` to `out` as they arrive; false where it ends before."
  [src n ^OutputStream out moved!]
  (loop [n (long n)]
    (let [[^bytes held from to in] @src
          k (min n (- to from))]
      (cond (zero? n) true
            (pos? k)  (do (.write out held (int from) (int k)) (.flush out) (moved!)
                          (vreset! src [held (+ from k) to in])
                          (recur (- n k)))
            (more! src) (recur n)
            :else false))))

(defn- text! [^OutputStream out s] (.write out (.getBytes ^String s "ISO-8859-1")) (.flush out))

(defn- pass-chunks!
  "Copy one chunked body of `src` to `out`, its trailers with it; false where it ends before or is not one."
  [src ^OutputStream out moved!]
  (loop []
    (let [line (take-through! src ["\n"] 8192)
          size (when (string? line) (some-> (re-matches #"([0-9A-Fa-f]{1,12})(?:[ \t]*;[^\r\n]*)?\r\n" line) second (Long/parseLong 16)))]
      (cond
        (nil? size)  false
        (pos? size)  (do (text! out line)
                         (and (pass! src size out moved!)
                              (= "\r\n" (take-through! src ["\n"] 2))
                              (do (text! out "\r\n") (recur))))
        :else        (do (text! out line)
                         (loop []
                           (let [t (take-through! src ["\n"] 8192)]
                             (if (and (string? t) (str/ends-with? t "\r\n"))
                               (do (text! out t) (or (= "\r\n" t) (recur)))
                               false))))))))

(defn- refuse!
  "Answer on `client` why its request is refused, and end it: what it still sends is read for a moment and
   dropped, since a connection closed on unread bytes can lose the answer."
  [^Socket client [status reason why]]
  (plain-answer! (.getOutputStream client) status reason (str "nido: " why "\n"))
  (.shutdownOutput client)
  (.setSoTimeout client 1000)
  (let [in (.getInputStream client) buf (byte-array 16384) until (+ 2000 (System/currentTimeMillis))]
    (loop [] (when (and (nat-int? (.read in buf)) (< (System/currentTimeMillis) until)) (recur)))))

;; One request a connection: the app is told that its connection ends with the answer, and so is the
;; browser. So no request is ever looked for behind another, and of an answer only its head is read.

(defn- websocket?
  "Whether request `head`, parsed, asks for its connection to be a WebSocket's."
  [head]
  (and (= "GET" (:method head)) (= 0 (body-of head)) (= ["websocket"] (header-values head "upgrade"))
       (some #(str/includes? % "upgrade") (header-values head "connection"))))

(defn- closing
  "The head `s` of a request or an answer, saying Connection: close in place of what it says of the connection."
  [s]
  (str (str/join "\r\n" (remove #(re-find #"(?i)^(connection|proxy-connection|keep-alive|upgrade)[ \t]*:" %) (str/split s #"\r?\n")))
       "\r\nConnection: close\r\n\r\n"))

(defn- pass-rest!
  "Copy what `src` holds and all that follows to `out`."
  [src ^OutputStream out moved!]
  (let [[_ from to in] @src]
    (pass! src (- to from) out moved!)
    (pump! in out moved!)))

(defn- pass-answer!
  "Copy an app's one answer from `src` to `out`, with those before it that only say it is on its way (100,
   103). `taken!` is handed whether it takes up a WebSocket (101), before its client can know. A head that is
   no HTTP answer's, or is too long, ends the app's side there, nothing of it passed on: behind it nobody
   can say what the app sends, or whether it is done."
  [src ^OutputStream out moved! taken!]
  (loop []
    (let [head (take-through! src ["\n\r\n" "\n\n"] (* 16 head-limit))
          code (when (string? head) (second (re-find #"^HTTP/1\.[01] (\d{3})" head)))]
      (cond (= ::ended head)                             (pass-rest! src out moved!)
            (nil? code)                                  nil
            (= "101" code)                               (do (taken! true) (text! out head) (pass-rest! src out moved!))
            (str/starts-with? code "1")                  (do (text! out head) (moved!) (recur))
            :else                                        (do (taken! false) (text! out (closing head)) (pass-rest! src out moved!))))))

(defn- pass-request!
  "Copy the one request of head `head` from `src` to `out`, then read its client only to see it leave: what
   it sends behind its request reaches no one. Behind a WebSocket's handshake it is copied where `taken`, a
   promise, says that the app took it up, which is waited for no longer than `ended-wait-ms`: a client that
   sends before it knows is not read meanwhile, and could have left."
  [src head ^OutputStream out moved! taken]
  (let [h    (parse-head head)
        body (body-of h)
        ws?  (websocket? h)]
    (text! out (if ws? head (closing head)))
    (when (cond ws?               (let [[_ from to] @src] (or (< from to) (more! src)))
                (= :chunked body) (pass-chunks! src out moved!)
                :else             (pass! src body out moved!))
      (if (and ws? (deref taken ended-wait-ms false))
        (pass-rest! src out moved!)
        (pump! (last @src) (OutputStream/nullOutputStream) (fn []))))))

(defn- join-guest!
  "Pass the one request read of `client`, of which `first-bytes` came already and which is not `refused`, to
   `upstream`, an app or a preview, and its answer back, until both have ended (`joined-until-ended!`)."
  [^Socket client ^Socket upstream first-bytes]
  (let [asked (source first-bytes (.getInputStream client))
        head  (take-through! asked ["\n\r\n" "\n\n"] head-limit)
        taken (promise)]
    (joined-until-ended!
     client upstream
     #(pass-request! asked head (.getOutputStream upstream) % taken)
     #(pass-answer! (source (byte-array 0) (.getInputStream upstream)) (.getOutputStream client) % (fn [it] (deliver taken it))))))

(defn- connect ^Socket [host port]
  (doto (Socket.) (.connect (InetSocketAddress. (str host) (int port)) 5000) (.setTcpNoDelay true)))

(defn- serve-connection!
  "Serve one accepted connection `client`: joined to the app, or the preview, its first request's
   Host names, to the dashboard's own server at loopback port `inner-port` when it names none, or
   refused where a page elsewhere asks it (`refused`), or
   answered 404 (no such session is up, no preview of it runs) or 502 (what it names does not
   answer). In a preview's own process a preview's name is the dashboard's own."
  [^Socket client inner-port]
  (try
    (.setTcpNoDelay client true)
    (let [{:keys [bytes head?]} (read-head (.getInputStream client))
          host    (when head? (host-of-head bytes))
          shown   (when-not (preview/previewing?) (preview-of-host host))
          [s p]   (or shown (session-of-host host))
          to!     (fn [what {at :host port :port}]
                    (if-let [up (try (connect at port)
                                     (catch Exception e
                                       (plain-answer! (.getOutputStream client) 502 "Bad Gateway"
                                                      (str "nido: " what " at " at ":" port
                                                           " did not answer: " (or (ex-message e) (class e)) "\n"))
                                       nil))]
                      (join-guest! client up bytes)
                      (.close client)))
          ;; refused before anything is asked or joined
          no      (when s (refused (first (str/split (String. ^bytes bytes "ISO-8859-1") #"(?<=\n)\r?\n" 2)) host))
          absent! (fn [why] (plain-answer! (.getOutputStream client) 404 "Not Found" (str "nido: " why "\n")) (.close client))]
      (cond
        (zero? (alength ^bytes bytes)) (.close client)

        (nil? s) (join! client (connect "127.0.0.1" inner-port) bytes)

        no (try (refuse! client no) (finally (.close client)))

        ;; in use for as long as it is joined, from before it is looked for: a page left open keeps its
        ;; preview, and none is found that is about to be stopped as unused
        shown (preview/joined! s p
                               #(if-let [at (preview/running-at s p)]
                                  (to! (str "the preview of " s "." p) at)
                                  (absent! (str "no preview of " s " of " p " runs; open it from its chat again"))))

        :else (if-let [route (route-in (state/read-registry) s p)]
                (to! (str s "." p "'s app") route)
                (absent! (str "no session " s " of " p " is up with an app to serve")))))
    (catch Exception _ (try (.close client) (catch Exception _ nil)))))

(defn- log-accept-failure! [e]
  (binding [*out* *err*]
    (println (str "nido session route: accepting a connection failed — " (or (ex-message e) e)))))

(defn ^{:malli/schema [:=> [:cat :map] fn?]}
  front!
  "Listen on `:ip`:`:port` (port 0: any) as the dashboard's published port, serving each connection
   on a virtual thread of its own (`serve-connection!`, through its var, so a reload's definition
   serves the next one): a session's app's, or the dashboard's own HTTP server's at loopback port
   `:inner-port`. Answers a fn that stops listening, with the port bound as its :port metadata;
   connections already joined run on to their end."
  [{:keys [ip port inner-port]}]
  (let [ss (doto (ServerSocket.) (.setReuseAddress true) (.bind (InetSocketAddress. (str ip) (int port)) 512))]
    (doto (Thread. ^Runnable
           (fn []
             ;; only the socket's close ends the loop: any other failure to accept (no file
             ;; descriptor left, say) is said and the next connection waited for (r4-sessions N2)
             (loop []
               (let [c (try (.accept ss)
                            (catch SocketException e (if (.isClosed ss) ::closed (do (log-accept-failure! e) nil)))
                            (catch Throwable e (log-accept-failure! e) nil))]
                 (when-not (= ::closed c)
                   (if c
                     (Thread/startVirtualThread #((var-get #'serve-connection!) c inner-port))
                     (Thread/sleep 100))
                   (recur)))))
           "nido-session-route-front")
      (.setDaemon true)
      .start)
    (with-meta (fn [] (try (.close ss) (catch Exception _ nil)) nil) {:port (.getLocalPort ss)})))

(defn ^{:malli/schema [:=> [:cat fn?] fn?]}
  wrap
  "`handler`, with a request whose Host names a session (`session-of-host`) or its preview
   (`preview-of-host`) answered 421: it reached the dashboard's own server on a connection whose
   first request was the dashboard's, and a session's app is served only on a connection of its own
   (`front!`). In a preview's own process its preview's name is its own."
  [handler]
  (fn [req]
    (if-let [[s p] (let [host (get-in req [:headers "host"])]
                     (or (when-not (preview/previewing?) (preview-of-host host)) (session-of-host host)))]
      {:status 421 :headers {"Content-Type" "text/plain" "Connection" "close"}
       :body (str "nido: " s "." p " is served on a connection of its own; ask again on a new one\n")}
      (handler req))))
