(ns nido.ui.session-route-test
  "The dashboard as the front door to a session's app: which hosts name a session, where the
   registry routes one, and the front joining a connection to its app byte for byte."
  (:require [babashka.http-client.websocket :as ws]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.session.container :as csession]
            [nido.session.preview :as preview]
            [nido.session.state :as state]
            [nido.ui.server :as server]
            [nido.ui.session-route :as route]
            [org.httpkit.server :as http]))

(defn- curl
  "curl's output for `args` (its -i head and body, or what -w asks)."
  [& args]
  (let [p (.start (ProcessBuilder. ^java.util.List (into ["curl" "-s" "--max-time" "10"] args)))]
    (slurp (.getInputStream p))))

(deftest a-host-names-a-session-of-a-project-under-localhost
  (is (= ["s1" "brian"] (route/session-of-host "s1.brian.localhost:8800")))
  (is (= ["feat-x" "brian"] (route/session-of-host "feat-x.brian.localhost")))
  (is (nil? (route/session-of-host "localhost:8800")))
  (is (nil? (route/session-of-host "brian.localhost:8800")) "a project alone names no session")
  (is (nil? (route/session-of-host "s1.brian.example.com")))
  (is (nil? (route/session-of-host nil))))

(deftest a-host-names-a-sessions-preview-apart-from-its-app
  (is (= ["s1" "nido"] (route/preview-of-host "s1.nido.preview.localhost:8800") (route/preview-of-host "s1.nido.PREVIEW.localhost")))
  (is (nil? (route/session-of-host "s1.nido.preview.localhost:8800")) "no session of a project named preview")
  (is (nil? (route/preview-of-host "s1.nido.localhost:8800")))
  (is (= ["s1" "preview"] (route/session-of-host "s1.preview.localhost")) "a project of that name keeps its sessions"))

(deftest a-preview-is-served-under-its-own-name-on-the-dashboards-port
  (let [seen  (atom nil)
        srv   (http/run-server (fn [req] (reset! seen (get-in req [:headers "host"])) {:status 200 :body "the session's code"})
                               {:port 0 :ip "127.0.0.1" :legacy-return-value? false})
        dash  (http/run-server (route/wrap (fn [_] {:status 200 :body "dashboard"})) {:port 0 :ip "127.0.0.1" :legacy-return-value? false})
        front (route/front! {:ip "127.0.0.1" :port 0 :inner-port (http/server-port dash)})
        fp    (:port (meta front))
        host  (str "Host: chat-1.nido.preview.localhost:" fp)
        get!  (fn [h] (curl "-w" " %{http_code}" "-H" h (str "http://127.0.0.1:" fp "/")))]
    (try
      (with-redefs [state/read-registry  (constantly {})
                    preview/running-at (fn [s p] (when (= ["chat-1" "nido"] [s p]) {:host "127.0.0.1" :port (http/server-port srv)}))]
        (is (= "the session's code 200" (get! host)))
        (is (= (str "chat-1.nido.preview.localhost:" fp) @seen) "it reads the browser's own Host")
        (reset! seen nil)
        (is (= "403" (curl "-o" "/dev/null" "-w" "%{http_code}" "-H" host "-H" "Sec-Fetch-Site: same-site" "-H" "Origin: http://chat-2.nido.preview.localhost"
                           (str "http://127.0.0.1:" fp "/"))) "another's page asks nothing of it")
        (is (nil? @seen))
        (is (re-find #"no preview of chat-2 of nido runs.* 404$" (str/replace (get! "Host: chat-2.nido.preview.localhost") "\n" "")))
        (is (= 421 (:status ((route/wrap (fn [_] {:status 200})) {:headers {"host" "chat-1.nido.preview.localhost"}})))
            "on a connection of the dashboard's own it is told to ask again")
        (testing "the preview's own process, a dashboard too, takes that name as its own"
          (with-redefs [preview/previewing? (constantly true)]
            (is (= "dashboard 200" (get! host))))))
      (finally (front) (http/server-stop! dash) (http/server-stop! srv)))))

(deftest a-request-head-names-its-host
  (is (= "s.p.localhost:8800" (route/host-of-head "GET / HTTP/1.1\r\nAccept: */*\r\nhOsT:  s.p.localhost:8800 \r\n\r\nbody host: x")))
  (is (nil? (route/host-of-head "GET / HTTP/1.1\r\nAccept: */*\r\n\r\n")))
  (is (nil? (route/host-of-head "GET / HTTP/1.1\r\nX-Host: a\r\n\r\nHost: b")) "a body's text is no header"))

(def ^:private registry
  {"/nido/code/brian/.worktrees/feat/x" {:project-name "brian" :session-name "feat/x"
                                         :route {:host "nido-b-brian-feat-x" :port 8000}}
   "/nido/code/brian/.worktrees/lite"   {:project-name "brian" :session-name "lite"}})

(deftest the-registry-routes-a-session-with-an-app
  (let [part (csession/session-part "feat/x")]
    (is (= {:host "nido-b-brian-feat-x" :port 8000} (route/route-in registry part "brian")))
    (is (nil? (route/route-in registry "feat-x" "brian")) "the host names the session's own part, not another's")
    (is (= [part "brian"] (route/session-of-host (str part ".brian.localhost:8800"))))
    (is (nil? (route/route-in registry part "fukan"))))
  (is (nil? (route/route-in registry "lite" "brian")) "a session without an app is not routed")
  (is (= {:host "nido-b-brian-feat-x" :port 8000}
         (route/route-in registry (csession/session-part "feat/x") "BRIAN"))
      "the project part of a host in any case"))

(deftest a-session-request-on-the-dashboards-own-connection-is-told-to-ask-again
  (let [h (route/wrap (fn [_] {:status 200 :body "dashboard"}))]
    (is (= "dashboard" (:body (h {:headers {"host" "localhost:8800"} :uri "/"}))))
    (is (= 421 (:status (h {:headers {"host" "s1.brian.localhost:8800"} :uri "/"}))))))

(defn- absolute-location
  "What brian's absolute-redirects middleware makes of a relative Location (brian
   server_components/middleware/absolute_redirects.clj): X-Forwarded-Host with X-Forwarded-Proto
   where both are sent, else the request's own scheme and Host."
  [req loc]
  (let [xfh (get-in req [:headers "x-forwarded-host"]) xfp (get-in req [:headers "x-forwarded-proto"])]
    (str (if (and xfh xfp) (str xfp "://" xfh) (str (name (:scheme req)) "://" (get-in req [:headers "host"]))) loc)))

(defn- read-until
  "What `sock` delivers up to and with `end`, or all it does until it ends."
  [^java.net.Socket sock end]
  (let [sb (StringBuilder.) in (.getInputStream sock)]
    (loop [] (let [b (.read in)]
               (when-not (neg? b)
                 (.append sb (char b))
                 (when-not (str/ends-with? (str sb) end) (recur)))))
    (str sb)))

(defn- loopback
  "A server socket on a free port of 127.0.0.1 alone: one of every address shares its port with whoever binds
   that address after it, who then gets its connections."
  []
  (java.net.ServerSocket. 0 50 (java.net.InetAddress/getByName "127.0.0.1")))

(defn- raw-app
  "A one-connection app on a ServerSocket of its own answering each connection with `answer` (fn
   [head-string] -> response string). Answers [port stop]."
  [answer]
  (let [ss (loopback)]
    (future (try (loop []
                   (let [c (.accept ss)
                         in (.getInputStream c)
                         buf (byte-array 8192)
                         n (.read in buf)
                         head (String. buf 0 (max 0 n) "ISO-8859-1")]
                     (when-let [a (answer head)]
                       (.write (.getOutputStream c) (.getBytes ^String a "ISO-8859-1"))
                       (.flush (.getOutputStream c))
                       (Thread/sleep 200)
                       (.close c))
                     (recur)))
                 (catch Exception _ nil)))
    [(.getLocalPort ss) #(.close ss)]))

(deftest the-front-joins-a-session-connection-to-its-app-byte-for-byte
  (let [seen  (atom nil)
        app   (http/run-server
               (fn [req]
                 (reset! seen req)
                 (cond
                   (:websocket? req) (http/as-channel req {:on-receive (fn [ch m] (http/send! ch (str "echo:" m)))})
                   (= "/sse" (:uri req))
                   (http/as-channel req {:on-open (fn [ch]
                                                    (http/send! ch {:status 200 :headers {"Content-Type" "text/event-stream"}} false)
                                                    (future (dotimes [i 3] (Thread/sleep 400) (http/send! ch (str "data: " i "\n\n") false))
                                                            (http/close ch)))})
                   (= "/" (:uri req)) {:status 302 :headers {"Location" (absolute-location req "/login")} :body ""}
                   :else {:status 200
                          :headers {"Set-Cookie" ["a=1; Expires=Wed, 21 Oct 2026 07:28:00 GMT" "b=2; Path=/"]}
                          :body (str "got " (some-> (:body req) slurp))}))
               {:port 0 :legacy-return-value? false})
        [ws-port ws-stop] (raw-app (fn [head]
                                     (when-let [[_ k] (re-find #"(?i)sec-websocket-key: (\S+)" head)]
                                       (str "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                                            "Sec-WebSocket-Accept: " (http/sec-websocket-accept k) "\r\n"
                                            "Sec-WebSocket-Protocol: graphql-ws\r\n\r\n"))))
        [mute-port mute-stop] (raw-app (fn [_] (Thread/sleep 20000) nil))
        dash  (http/run-server (route/wrap (fn [_] {:status 200 :body "dashboard"})) {:port 0 :ip "127.0.0.1" :legacy-return-value? false})
        front (route/front! {:ip "127.0.0.1" :port 0 :inner-port (http/server-port dash)})
        fp    (:port (meta front))
        base  (str "http://127.0.0.1:" fp)
        reg   {"/wt"  {:project-name "p" :session-name "s" :route {:host "127.0.0.1" :port (http/server-port app)}}
               "/wt2" {:project-name "p" :session-name "w" :route {:host "127.0.0.1" :port ws-port}}
               "/wt3" {:project-name "p" :session-name "m" :route {:host "127.0.0.1" :port mute-port}}
               "/wt4" {:project-name "p" :session-name "gone" :route {:host "127.0.0.1" :port 1}}}]
    (try
      (with-redefs [state/read-registry (constantly reg)]
        (testing "every other connection is the dashboard's own"
          (is (= "dashboard" (curl (str base "/"))))
          (is (re-find #"^404" (curl "-o" "/dev/null" "-w" "%{http_code}" "-H" "Host: nope.p.localhost" (str base "/")))))

        (testing "r3-sessions B1: the app reads the browser's Host, so a redirect it builds names the session's URL"
          (let [out (curl "-i" "-H" (str "Host: s.p.localhost:" fp) (str base "/"))]
            (is (re-find (re-pattern (str "(?im)^location: http://s\\.p\\.localhost:" fp "/login\\r?$")) out) out)
            (is (= (str "s.p.localhost:" fp) (get-in @seen [:headers "host"])))))

        (testing "r3-sessions N2: a header the JDK's client refuses to send passes like any other"
          (let [out (curl "-i" "-H" "Host: s.p.localhost" "-H" "Via: 1.1 corp-proxy" "-H" "Date: Tue, 15 Nov 1994 08:12:31 GMT"
                          "-H" "Warning: 199 x" (str base "/x"))]
            (is (re-find #"HTTP/1.1 200" out) out)
            (is (= "1.1 corp-proxy" (get-in @seen [:headers "via"])))))

        (testing "an event stream reaches the browser as the app writes it"
          (let [proc (.start (ProcessBuilder. ["curl" "-sN" "-H" "Host: s.p.localhost" (str base "/sse")]))
                rdr  (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream proc)))
                t0   (System/currentTimeMillis)
                first-line (.readLine rdr)]
            (is (= "data: 0" first-line))
            (is (< (- (System/currentTimeMillis) t0) 1000) "the first event arrives before the app has finished writing")
            (is (= ["" "data: 1" "" "data: 2"] (vec (take 4 (repeatedly #(.readLine rdr))))))
            (.destroy proc)))

        (testing "each Set-Cookie stays a header of its own, and a request body is passed as it is read"
          (let [out (curl "-i" "-H" "Host: S.P.localhost" "--data-binary" "hello body" (str base "/c"))]
            (is (= ["a=1; Expires=Wed, 21 Oct 2026 07:28:00 GMT" "b=2; Path=/"]
                   (mapv second (re-seq #"(?im)^set-cookie: (.*?)\r?$" out))))
            (is (re-find #"got hello body" out))))

        (testing "r3-sessions I4: a WebSocket handshake reaches the app whole, and the subprotocol it chose comes back"
          (let [sock (java.net.Socket. "127.0.0.1" (int fp))
                out  (.getOutputStream sock)]
            (.setSoTimeout sock 5000)
            (.write out (.getBytes (str "GET /graphql HTTP/1.1\r\nHost: w.p.localhost\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                                        "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==\r\nSec-WebSocket-Version: 13\r\n"
                                        "Sec-WebSocket-Protocol: graphql-ws, graphql-transport-ws\r\n\r\n")))
            (.flush out)
            (let [resp (read-until sock "\r\n\r\n")]
              (is (re-find #"^HTTP/1.1 101" resp) resp)
              (is (re-find #"(?im)^sec-websocket-protocol: graphql-ws\r?$" resp)))
            (.close sock)))

        (testing "a WebSocket passes message for message both ways"
          ;; a WebSocket client sets no Host of its own: it needs `s.p.localhost` to resolve
          (if-not (try (= "127.0.0.1" (.getHostAddress ^java.net.InetAddress (java.net.InetAddress/getByName "s.p.localhost"))) (catch Exception _ false))
            (println "nido.ui.session-route-test: s.p.localhost does not resolve here; the WebSocket's messages are skipped")
            (let [got (promise)
                  c (ws/websocket {:uri (str "ws://s.p.localhost:" fp "/ws")
                                   :on-message (fn [_ d _] (deliver got (str d)))})]
              (ws/send! c "hi")
              (is (= "echo:hi" (deref got 5000 :timeout)))
              (ws/close! c))))

        (testing "r3-sessions I4: an app that does not answer holds only its own connection"
          (let [slow (future (curl "-o" "/dev/null" "-w" "%{http_code}" "--max-time" "3" "-H" "Host: m.p.localhost" (str base "/")))
                t0 (System/currentTimeMillis)]
            (Thread/sleep 200)
            (is (= "dashboard" (curl (str base "/"))))
            (is (< (- (System/currentTimeMillis) t0) 2500) "the dashboard answers while a session's app is mute")
            (deref slow 6000 nil)))

        (testing "an app that is not listening is answered 502"
          (is (= "502" (curl "-o" "/dev/null" "-w" "%{http_code}" "-H" "Host: gone.p.localhost" (str base "/"))))))
      (finally (front) (http/server-stop! dash) (http/server-stop! app) (ws-stop) (mute-stop)))))

(defn- exchange!
  "Write request `req` (a string) on socket `sock` and read one response to it: its head, then a
   body of the Content-Length it names. Answers the response as a string."
  [^java.net.Socket sock req]
  (let [out (.getOutputStream sock) in (.getInputStream sock)
        head (StringBuilder.)]
    (.write out (.getBytes ^String req "ISO-8859-1"))
    (.flush out)
    (loop [] (let [b (.read in)]
               (when-not (neg? b)
                 (.append head (char b))
                 (when-not (.endsWith (str head) "\r\n\r\n") (recur)))))
    (let [n (or (some-> (re-find #"(?im)^content-length:\s*(\d+)" (str head)) second parse-long) 0)
          body (byte-array n)]
      (loop [off 0] (when (< off n) (let [r (.read in body off (- n off))] (when (pos? r) (recur (+ off r))))))
      (str head (String. body "ISO-8859-1")))))

(deftest the-dashboards-key-holds-through-the-front-and-no-connection-crosses-over
  ;; design §7: the dashboard acts only for a holder of the clutch's key. The front puts every
  ;; dashboard connection through the dashboard's own server — its key check included — and a
  ;; connection joined to a session's app never reaches the dashboard, nor one of the dashboard's
  ;; a session's app.
  (let [k     (apply str (repeat 64 "a"))
        acted (atom [])
        app-saw (atom [])
        app   (http/run-server (fn [req] (swap! app-saw conj [(:request-method req) (:uri req) (get-in req [:headers "host"])])
                                 {:status 200 :headers {"Content-Type" "text/plain"} :body "app"})
                               {:port 0 :ip "127.0.0.1" :legacy-return-value? false})
        dash  (http/run-server (fn [req] ((route/wrap (server/wrap-person-key
                                                         (fn [r] (swap! acted conj [(:request-method r) (:uri r)])
                                                           {:status 200 :headers {"Content-Type" "text/plain"} :body "dashboard"})))
                                          req))
                               {:port 0 :ip "127.0.0.1" :legacy-return-value? false})
        front (route/front! {:ip "127.0.0.1" :port 0 :inner-port (http/server-port dash)})
        fp    (:port (meta front))
        sock  #(doto (java.net.Socket. "127.0.0.1" (int fp)) (.setSoTimeout 5000))
        post  (fn [host & hs] (str "POST /api/answer HTTP/1.1\r\nHost: " host "\r\nContent-Length: 0\r\n"
                                   (apply str (map #(str % "\r\n") hs)) "\r\n"))
        get   (fn [host] (str "GET / HTTP/1.1\r\nHost: " host "\r\n\r\n"))]
    (try
      (with-redefs [state/read-registry (constantly {"/wt" {:project-name "p" :session-name "s"
                                                            :route {:host "127.0.0.1" :port (http/server-port app)}}})
                    nido.platform.enclosure.container/runtime? (constantly true)
                    nido.platform.runtime/ui-key (constantly k)]
        (testing "an act on the dashboard through the front needs the key"
          (with-open [c (sock)]
            (is (re-find #"^HTTP/1.1 403" (exchange! c (post (str "localhost:" fp))))))
          (is (empty? @acted) "refused before the dashboard acted")
          (with-open [c (sock)]
            (is (re-find #"^HTTP/1.1 200" (exchange! c (post (str "localhost:" fp) (str "x-nido-key: " k))))))
          (is (= [[:post "/api/answer"]] @acted)))
        (reset! acted [])
        (testing "a connection joined to a session's app ends with its one answer: a later request naming the dashboard reaches neither"
          (with-open [c (sock)]
            (is (re-find #"app$" (exchange! c (get "s.p.localhost"))))
            (is (= "" (exchange! c (post "localhost" (str "x-nido-key: " k))))))
          (is (empty? @acted) "the dashboard saw nothing of it")
          (is (= [[:get "/" "s.p.localhost"]] @app-saw)))
        (reset! app-saw [])
        (testing "a connection of the dashboard's is never joined to an app: a later request naming a session is told to ask again"
          (with-open [c (sock)]
            (is (re-find #"dashboard$" (exchange! c (get "localhost"))))
            (is (re-find #"^HTTP/1.1 421" (exchange! c (get "s.p.localhost")))))
          (is (empty? @app-saw) "the app saw nothing of it")))
      (finally (front) (http/server-stop! dash) (http/server-stop! app)))))

;; ---------------------------------------------------------------------------
;; Who asks

(defn- request
  "A request as text: `line`, a Host of `host`, and `headers`, lines."
  [line host & headers]
  (str line " HTTP/1.1\r\nHost: " host "\r\n" (apply str (map #(str % "\r\n") headers)) "\r\n"))

(def ^:private foreign
  "What browsers say of a request a page elsewhere made, by what it was."
  {"another session's page, by fetch"        ["Sec-Fetch-Site: same-site" "Sec-Fetch-Mode: cors" "Sec-Fetch-Dest: empty" "Origin: http://b.p.localhost:8800"]
   "a page of no origin, by fetch"           ["Sec-Fetch-Site: cross-site" "Sec-Fetch-Mode: cors" "Sec-Fetch-Dest: empty" "Origin: null"]
   "an image"                                ["Sec-Fetch-Site: cross-site" "Sec-Fetch-Mode: no-cors" "Sec-Fetch-Dest: image"]
   "a frame"                                 ["Sec-Fetch-Site: cross-site" "Sec-Fetch-Mode: navigate" "Sec-Fetch-Dest: iframe"]
   "this host's other port"                  ["Sec-Fetch-Site: same-site" "Origin: http://a.p.localhost:9900"]
   "an Origin alone"                         ["Origin: http://b.p.localhost:8800"]
   "an Origin beside this host's own"        ["Origin: http://a.p.localhost:8800" "Origin: http://b.p.localhost:8800"]
   "two Sec-Fetch-Sites"                     ["Sec-Fetch-Site: same-origin" "Sec-Fetch-Site: cross-site"]})

(def ^:private handshake ["Connection: Upgrade" "Upgrade: websocket" "Sec-WebSocket-Version: 13" "Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ=="])

(deftest a-page-elsewhere-asks-nothing-of-a-sessions-app
  (let [host "a.p.localhost:8800"
        no   (fn [& req] (first (route/refused (apply request req) host)))]
    (doseq [[what hs] foreign line ["GET /" "POST /x" "OPTIONS /x" "HEAD /"]]
      (is (= 403 (apply no line host hs)) (str line " by " what)))
    (is (= 403 (apply no "GET /ws" host (conj handshake "Origin: http://b.p.localhost:8800"))) "nor by a WebSocket")
    (is (= 403 (apply no "POST /x" host ["Sec-Fetch-Site: cross-site" "Sec-Fetch-Mode: navigate" "Sec-Fetch-Dest: document" "Origin: null"]))
        "nor by a form posted into a tab")
    (testing "its own page, the person's tab and a program are answered"
      (doseq [[line & hs] [["POST /x" "Sec-Fetch-Site: same-origin" "Origin: http://A.p.localhost:8800"]
                           (into ["GET /ws"] (conj handshake "Origin: http://a.p.localhost:8800" "Sec-Fetch-Site: same-origin"))
                           ["GET /" "Sec-Fetch-Site: none" "Sec-Fetch-Mode: navigate" "Sec-Fetch-Dest: document"]
                           ["GET /" "Sec-Fetch-Site: cross-site" "Sec-Fetch-Mode: navigate" "Sec-Fetch-Dest: document"]
                           ["GET /x"] ["POST /x" "Content-Length: 2"] ["DELETE /x"]]]
        (is (nil? (apply no line host hs)) (str line hs))))
    (testing "a request two readers could read as two is answered by none"
      (doseq [hs [["Content-Length: 1" "Content-Length: 2"] ["Content-Length: 1" "Transfer-Encoding: chunked"]
                  ["Transfer-Encoding: gzip, chunked"] ["Content-Length: +1"] ["Content-Length : 1"] ["A: b" " folded: c"] ["A: b\nOrigin: c"]]]
        (is (= 400 (apply no "POST /" host hs)) (str hs))))
    (is (= 421 (no "GET /" "b.p.localhost:8800")))
    (is (= 421 (no "GET /" host "Host: b.p.localhost:8800")))))

(defn- with-front
  "`(f sock saw port)` over the front with session `a` of `p`'s app on `app-port`, `sock` opening a connection."
  [app-port f]
  (let [front (route/front! {:ip "127.0.0.1" :port 0 :inner-port 1}) fp (:port (meta front))]
    (try (with-redefs [state/read-registry (constantly {"/wt" {:project-name "p" :session-name "a" :route {:host "127.0.0.1" :port app-port}}})]
           (f #(doto (java.net.Socket. "127.0.0.1" (int fp)) (.setSoTimeout 8000))))
         (finally (front)))))

(defn- all-of [^java.net.Socket c] (try (slurp (.getInputStream c)) (catch java.io.IOException e (str "cut: " e))))

(deftest a-refused-request-reaches-no-app-and-a-large-one-reaches-it-whole
  (let [saw  (atom [])
        app  (http/run-server (fn [r] (swap! saw conj [(:uri r) (some-> (:body r) slurp)]) {:status 200 :body "app"})
                              {:port 0 :ip "127.0.0.1" :legacy-return-value? false})
        host "a.p.localhost"
        evil (request "POST /evil" host "Sec-Fetch-Site: cross-site" "Origin: null" "Content-Length: 0")]
    (try
      (with-front (http/server-port app)
        (fn [sock]
          (with-open [c (sock)] (is (re-find #"^HTTP/1.1 403" (exchange! c (str evil "body the front never reads")))))
          (is (empty? @saw))
          (with-open [c (sock)]
            (is (re-find #"app$" (exchange! c (str (request "POST /big" host "Content-Length: 300000") (apply str (repeat 300000 "x")))))))
          (is (= [300000] (map (comp count second) @saw)))))
      (finally (http/server-stop! app)))))

;; ---------------------------------------------------------------------------
;; The end of a joined connection

(defn- app-side
  "A listening app handing each connection it accepts, once it has read a request on it, to `f`. [port stop]"
  [f]
  (let [ss (loopback)]
    (Thread/startVirtualThread
     #(try (loop [] (let [c (.accept ss)]
                      (Thread/startVirtualThread (fn [] (try (.read (.getInputStream c) (byte-array 8192)) (f c) (catch Exception _ nil)))))
                    (recur))
           (catch Exception _ nil)))
    [(.getLocalPort ss) #(.close ss)]))

(deftest the-end-of-one-side-ends-a-joined-connection
  (let [seen-end (promise) say! (fn [^java.net.Socket c s] (doto (.getOutputStream c) (.write (.getBytes ^String s)) (.flush)))
        [port stop] (app-side (fn [^java.net.Socket c]
                                (say! c "HTTP/1.1 200 OK\r\n\r\n")
                                ;; it reads on, and never ends its own side
                                (while (nat-int? (.read (.getInputStream c))))
                                (Thread/sleep 600)
                                (say! c "late")
                                (deliver seen-end (try (while (nat-int? (.read (.getInputStream c)))) (Thread/sleep 60000) (catch Exception _ :cut)))))
        [gone-port gone-stop] (app-side (fn [^java.net.Socket c] (say! c "HTTP/1.1 200 OK\r\n\r\nbye") (.close c)))
        over  (atom 0)
        serve @#'route/serve-connection!]
    (with-redefs [route/ended-wait-ms 1500
                  route/serve-connection! (fn [& args] (try (apply serve args) (finally (swap! over inc))))]
      (try
        (testing "a client that has done sending has its answer, and then the app, silent, is let go"
          (with-front port
            (fn [sock]
              (with-open [c (sock)]
                (say! c (request "GET /" "a.p.localhost"))
                (.shutdownOutput c)
                (let [t0 (System/currentTimeMillis)]
                  (is (str/ends-with? (all-of c) "late") "what the app still says arrives")
                  (is (< 1500 (- (System/currentTimeMillis) t0) 5000)))
                (Thread/sleep 100)
                (is (= 1 @over))))))
        (testing "an app that has ended lets its client go, which says nothing and stays"
          (with-front gone-port
            (fn [sock]
              (with-open [c (sock)]
                (say! c (request "GET /" "a.p.localhost"))
                (is (str/ends-with? (all-of c) "bye"))
                (Thread/sleep 2200)
                (is (= 2 @over) "though the client never closes")))))
        (finally (stop) (gone-stop))))))

;; ---------------------------------------------------------------------------
;; One request and its answer

(defn- wire
  "`lines` as they go over a connection, each ended as HTTP ends one."
  [& lines]
  (apply str (map #(str % "\r\n") lines)))

(def ^:private exchanges
  "By what each is: what a client sends, what the app answers it with, what the app gets to hear, and what
   the client gets. `:then` is what the client sends once it has its answer; an app `:ends?` its connection
   behind its answer or, as one that heeds no Connection: close, holds it until its client leaves."
  (let [host "Host: a.p.localhost" own "Connection: close"
        get1 (wire "GET /1 HTTP/1.1" host "") heard1 (wire "GET /1 HTTP/1.1" host own "")
        evil (wire "POST /evil HTTP/1.1" host "Origin: null" "Content-Length: 0" "")
        ok   (str (wire "HTTP/1.1 200 OK" "Content-Length: 3" "") "app") got (str (wire "HTTP/1.1 200 OK" "Content-Length: 3" own "") "app")
        post (fn [& more] (apply wire "POST /1 HTTP/1.1" host more))
        up   (apply wire "GET /ws HTTP/1.1" host (concat handshake [""]))
        took (wire "HTTP/1.1 101 Switching Protocols" "Connection: Upgrade" "Upgrade: websocket" "")
        chunks "5;x=y\r\nhello\r\n1\r\n!\r\n0\r\nT: r\r\n\r\n"]
    {"a plain one"                                {:asks get1 :answers ok :heard heard1 :gets got}
     "what either says of its connection"         {:asks    (wire "GET /1 HTTP/1.1" host "Connection: keep-alive" "Keep-Alive: timeout=5" "X: y" "")
                                                   :answers (str (wire "HTTP/1.1 200 OK" "Connection: keep-alive" "Keep-Alive: timeout=5" "Content-Length: 3" "") "app")
                                                   :heard   (wire "GET /1 HTTP/1.1" host "X: y" own "") :gets got}
     "a body of a length"                         {:asks (str (post "Content-Length: 5" "") "hello") :answers ok
                                                   :heard (str (post "Content-Length: 5" own "") "hello") :gets got}
     "a chunked body with a trailer"              {:asks (str (post "Transfer-Encoding: chunked" "") chunks) :answers ok
                                                   :heard (str (post "Transfer-Encoding: chunked" own "") chunks) :gets got}
     "a chunked answer with a trailer"            {:asks get1 :answers (str (wire "HTTP/1.1 200 OK" "Transfer-Encoding: chunked" "") chunks)
                                                   :heard heard1 :gets (str (wire "HTTP/1.1 200 OK" "Transfer-Encoding: chunked" own "") chunks)}
     "an answer of no length"                     {:asks get1 :answers (str (wire "HTTP/1.1 200 OK" "") "until it closes") :ends? true
                                                   :heard heard1 :gets (str (wire "HTTP/1.1 200 OK" own "") "until it closes")}
     "HEAD, whose length is of no body"           {:asks (wire "HEAD /1 HTTP/1.1" host "") :answers (wire "HTTP/1.1 200 OK" "Content-Length: 3" "")
                                                   :heard (wire "HEAD /1 HTTP/1.1" host own "") :gets (wire "HTTP/1.1 200 OK" "Content-Length: 3" own "")}
     "204"                                        {:asks get1 :answers (wire "HTTP/1.1 204 No Content" "") :heard heard1 :gets (wire "HTTP/1.1 204 No Content" own "")}
     "304, whose length is of no body"            {:asks get1 :answers (wire "HTTP/1.1 304 Not Modified" "Content-Length: 3" "")
                                                   :heard heard1 :gets (wire "HTTP/1.1 304 Not Modified" "Content-Length: 3" own "")}
     "100 without a header, then the answer"      {:asks (str (post "Expect: 100-continue" "Content-Length: 5" "") "hello") :answers (str (wire "HTTP/1.1 100 Continue" "") ok)
                                                   :heard (str (post "Expect: 100-continue" "Content-Length: 5" own "") "hello") :gets (str (wire "HTTP/1.1 100 Continue" "") got)}
     "100 with a header, then the answer"         {:asks get1 :answers (str (wire "HTTP/1.1 100 Continue" "X: y" "") ok)
                                                   :heard heard1 :gets (str (wire "HTTP/1.1 100 Continue" "X: y" "") got)}
     "103 with and without a header"              {:asks get1 :answers (str (wire "HTTP/1.1 103 Early Hints" "Link: </a>" "") (wire "HTTP/1.1 103 Early Hints" "") ok)
                                                   :heard heard1 :gets (str (wire "HTTP/1.1 103 Early Hints" "Link: </a>" "") (wire "HTTP/1.1 103 Early Hints" "") got)}
     "two sent at once"                           {:asks (str get1 get1) :answers ok :then get1 :heard heard1 :gets got}
     "one of a page elsewhere behind another"     {:asks (str get1 evil) :answers ok :then evil :heard heard1 :gets got}
     "one of a page elsewhere behind a body"      {:asks (str (post "Content-Length: 5" "") "hello" evil) :answers ok
                                                   :heard (str (post "Content-Length: 5" own "") "hello") :gets got}
     "one of a page elsewhere behind chunks"      {:asks (str (post "Transfer-Encoding: chunked" "") chunks evil) :answers ok
                                                   :heard (str (post "Transfer-Encoding: chunked" own "") chunks) :gets got}
     "a WebSocket"                                {:asks up :answers (str took "\u0081hi") :then evil :heard (str up evil) :gets (str took "\u0081hi")}
     "a WebSocket whose client does not wait"     {:asks (str up "\u0001") :answers took :then "\u0002" :heard (str up "\u0001\u0002") :gets took}
     "a WebSocket after 103"                      {:asks up :answers (str (wire "HTTP/1.1 103 Early Hints" "") took) :then "\u0001"
                                                   :heard (str up "\u0001") :gets (str (wire "HTTP/1.1 103 Early Hints" "") took)}
     "a WebSocket the app does not take up"       {:asks up :answers ok :then evil :heard up :gets got}
     "the same, and one of a page elsewhere"      {:asks (str up evil) :answers ok :heard up :gets got}
     "a WebSocket as a later request"             {:asks (str get1 up) :answers ok :then "\u0001" :heard heard1 :gets got}
     "an upgrade to anything else"                {:asks (wire "GET /1 HTTP/1.1" host "Connection: Upgrade, HTTP2-Settings" "Upgrade: h2c" "") :answers ok :heard heard1 :gets got}}))

(defn- say!
  "Write `s` on `c`, at once or, `apart`, a byte at a time."
  [^java.net.Socket c s apart]
  (.setTcpNoDelay c true)
  (let [out (.getOutputStream c) b (.getBytes ^String s "ISO-8859-1")]
    (if apart (doseq [x b] (.write out (int (bit-and 255 x))) (.flush out)) (do (.write out b) (.flush out)))))

(defn- answering-app
  "An app that, asked anything, says `answers` and ends or, `ends?` false, stays until its client leaves; all it
   hears goes to the atom `heard`. [port stop]"
  [answers ends? apart heard]
  (let [ss (loopback)]
    (Thread/startVirtualThread
     #(try
        (loop []
          (let [c (.accept ss) asked (promise)
                reader (Thread/startVirtualThread
                        (fn [] (let [b (byte-array 4096)]
                                 (try (loop [] (let [n (.read (.getInputStream c) b)]
                                                 (when (pos? n) (swap! heard str (String. b 0 n "ISO-8859-1")) (deliver asked true) (recur))))
                                      (catch Exception _ nil))
                                 (deliver asked true))))]
            (Thread/startVirtualThread
             (fn [] (try @asked (say! c answers apart) (if ends? (.shutdownOutput c) (.join ^Thread reader)) (when-not ends? (.close c))
                         (catch Exception _ nil)))))
          (recur))
        (catch Exception _ nil)))
    [(.getLocalPort ss) #(.close ss)]))

(defn- comes-to
  "What atom `a` holds once it is `v`, or after two seconds."
  [a v]
  (loop [n 0] (if (or (= v @a) (= n 400)) @a (do (Thread/sleep 5) (recur (inc n))))))

(deftest one-request-and-its-answer-pass-as-they-were-written
  (doseq [[what {:keys [asks answers then heard gets ends?]}] exchanges
          apart [false true]]
    (testing (str what (when apart ", a byte at a time"))
      (let [hears (atom "") [port stop] (answering-app answers ends? apart hears)]
        (try
          (with-front port
            (fn [sock]
              (with-open [^java.net.Socket c (sock)]
                (.setSoTimeout c 3000)
                (say! c asks apart)
                (is (= gets (try (let [b (byte-array (count gets))] (String. b 0 (.readNBytes (.getInputStream c) b 0 (count gets)) "ISO-8859-1"))
                                 (catch java.io.IOException e (str e)))))
                (when then (say! c then apart))
                (is (= heard (comes-to hears heard)))
                (.shutdownOutput c)
                (is (= "" (all-of c)) "and nothing behind it")
                (is (= heard @hears)))))
          (finally (stop)))))))

(defn- cuts
  "`s` cut off at each point that means something: before it, in and behind each of its lines."
  [s]
  (let [ends (keep-indexed (fn [i ch] (when (= \newline ch) (inc i))) s)]
    (distinct (map #(subs s 0 %) (sort (concat [0 (count s)] ends (map dec ends) (map #(max 0 (- % 5)) ends)))))))

(deftest either-side-leaving-anywhere-ends-the-connection
  (let [opened (atom 0) over (atom 0) serve @#'route/serve-connection!
        ended! (fn [what] (is (= @opened (comes-to over @opened)) what))]
    (with-redefs [route/ended-wait-ms 300
                  route/serve-connection! (fn [& args] (try (apply serve args) (finally (swap! over inc))))]
      (doseq [[what {:keys [asks answers]}] exchanges]
        (testing what
          (doseq [[who answers] [["an app that says nothing" ""] ["an app that has answered" answers]]]
            (let [[port stop] (answering-app answers false false (atom ""))]
              (try
                (with-front port
                  (fn [sock]
                    (doseq [part (cuts asks)] (swap! opened inc) (with-open [c (sock)] (say! c part false)))
                    (ended! (str "its client leaves " who))))
                (finally (stop)))))
          (doseq [part (cuts answers)]
            (let [[port stop] (answering-app part true false (atom ""))]
              (try
                (with-front port
                  (fn [sock]
                    (swap! opened inc)
                    (with-open [^java.net.Socket c (sock)]
                      (say! c asks false)
                      (is (not (str/starts-with? (all-of c) "cut")) (str "its client is told of an app gone after " (pr-str part))))
                    (ended! "its app leaves")))
                (finally (stop))))))))))

(deftest an-answer-that-is-no-http-ends-its-side
  (with-redefs [route/ended-wait-ms 300]
    (doseq [said ["hello there\r\n\r\n" "HTTP/2 200\r\n\r\n" "HTTP/1.1 OK\n\n"]]
      (let [[port stop] (answering-app said false false (atom ""))]
        (try
          (with-front port
            (fn [sock]
              (with-open [^java.net.Socket c (sock)]
                (.setSoTimeout c 3000)
                (say! c "GET /1 HTTP/1.1\r\nHost: a.p.localhost\r\n\r\n" false)
                (is (= "" (all-of c)) "while both stay, silent"))))
          (finally (stop)))))))

(deftest a-connection-both-sides-hold-open-is-not-cut
  (let [say!  (fn [^java.net.Socket c s] (doto (.getOutputStream c) (.write (.getBytes ^String s)) (.flush)))
        [port stop] (app-side (fn [^java.net.Socket c]
                                (say! c "HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n\r\n")
                                (while true (let [b (byte-array 100) n (.read (.getInputStream c) b)]
                                              (when (neg? n) (throw (Exception. "ended")))
                                              (say! c (str "echo:" (String. b 0 n)))))))
        [sse sse-stop] (app-side (fn [^java.net.Socket c]
                                   (say! c "HTTP/1.1 200 OK\r\nContent-Type: text/event-stream\r\n\r\n")
                                   (Thread/sleep 1500) (say! c "data: 1\n\n") (Thread/sleep 5000)))]
    (with-redefs [route/ended-wait-ms 300]
      (try
        (with-front port
          (fn [sock]
            (with-open [c (sock)]
              (say! c (apply request "GET /ws" "a.p.localhost" handshake))
              (is (re-find #"^HTTP/1.1 101" (read-until c "\r\n\r\n")))
              (Thread/sleep 1200)
              ;; what is no request any more passes, whatever it says
              (say! c "\u0001 not HTTP, Origin: null")
              (is (= "echo:\u0001 not HTTP, Origin: null" (read-until c "null"))))))
        (with-front sse
          (fn [sock]
            (with-open [c (sock)]
              (say! c (request "GET /sse" "a.p.localhost"))
              (is (re-find #"event-stream" (read-until c "\r\n\r\n")))
              (is (= "data: 1\n\n" (read-until c "\n\n"))))))
        (finally (stop) (sse-stop))))))
