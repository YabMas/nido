(ns nido.ui.own-pages-test
  "The dashboard answers its own pages, under its own names: another site's page, open in the same
   browser, presses none of its buttons."
  (:require [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.coordinator.control :as control]
            [nido.coordinator.work :as work]
            [nido.platform.enclosure.container :as container]
            [nido.platform.process :as proc]
            [nido.platform.runtime :as runtime]
            [nido.session.preview :as preview]
            [nido.ui.domain :as domain]
            [nido.ui.person-key :as person-key]
            [nido.ui.presentation :as presentation]
            [nido.ui.server :as server]
            [nido.ui.side-chat :as side-chat]
            [nido.ui.structure :as structure]))

(def ^:private hosts ["localhost:8800" "127.0.0.1:8800" "localhost:12800" "LOCALHOST:8800" "[::1]:8800" "localhost"])

(defn- why [method headers] (server/foreign-refusal {:request-method method :uri "/x" :headers headers}))

(deftest a-page-of-the-dashboard-is-answered-under-each-of-its-names
  (doseq [host hosts, method [:get :head :post]]
    (is (nil? (why method {"host" host "origin" (str "http://" host) "sec-fetch-site" "same-origin" "sec-fetch-dest" "empty"})) host)
    (is (nil? (why method {"host" host})) "a program that says nothing of a page")
    (is (nil? (why method {"host" host "sec-fetch-site" "none"})) "an address the person typed"))
  (is (nil? (why :post {})) "a request with no headers at all"))

(deftest a-name-that-is-not-the-dashboards-is-refused-reading-included
  (doseq [host ["evil.example" "evil.example:8800" "localhost.evil.example:8800" "127.0.0.1.evil.example" "app.localhost:8800" "10.0.0.5:8800"]
          method [:get :head :post]]
    (is (str/includes? (str (why method {"host" host "origin" (str "http://" host) "sec-fetch-site" "same-origin"})) host))))

(deftest another-origins-page-does-not-act
  (doseq [host hosts, method [:post :put :delete :options]
          headers [{"origin" "https://evil.example" "sec-fetch-site" "cross-site" "sec-fetch-mode" "navigate" "sec-fetch-dest" "document"}
                   {"origin" "https://evil.example"} {"origin" "null"} {"sec-fetch-site" "cross-site"}
                   ;; a session's own app, on another port of the same machine
                   {"origin" "http://localhost:3100" "sec-fetch-site" "same-site"} {"origin" "http://localhost:3100"} {"sec-fetch-site" "same-site"}
                   {"origin" (str "https://" host)}]]
    (is (some? (why method (assoc headers "host" host))) (pr-str method host headers)))
  (is (some? (why :post {"host" "localhost:8800" "origin" "http://127.0.0.1:8800"})) "one of its names is another origin than the other"))

(deftest another-origins-page-loads-nothing-but-a-link-opens
  (doseq [site ["cross-site" "same-site"]]
    (is (nil? (why :get {"host" "localhost:8800" "sec-fetch-site" site "sec-fetch-mode" "navigate" "sec-fetch-dest" "document"})))
    (doseq [dest ["iframe" "image" "empty" "script" nil]]
      (is (some? (why :get (cond-> {"host" "localhost:8800" "sec-fetch-site" site} dest (assoc "sec-fetch-dest" dest)))) (str site " " dest)))))

(deftest in-the-runtime-its-own-containers-name-is-its-own-and-no-other
  (with-redefs [container/runtime? (constantly true)
                server/clutch-name (constantly "c1")]
    (is (nil? (why :get {"host" "nido-c1-dashboard:8800"})) "what serves after an upgrade, and the census, ask it so")
    (is (nil? (why :get {"host" "localhost:8800"})))
    (doseq [host ["nido-c2-dashboard:8800" "nido-c1-core" "x.nido-c1-dashboard" "s1.brian.localhost:8800" "s1.brian.preview.localhost:8800"]]
      (is (some? (why :get {"host" host})) host))))

(deftest a-previews-process-answers-to-the-names-it-was-started-under
  (with-redefs [preview/previewing? (constantly true)
                preview/own-names   (constantly ["S1.nido.preview.localhost" "nido-ctr-9"])
                container/runtime?  (constantly true)]
    (is (nil? (why :get {"host" "s1.nido.preview.localhost:8800"})) "as a browser opens it")
    (is (nil? (why :post {"host" "nido-ctr-9:24000"})) "as the dashboard forwards to it")
    (doseq [host ["s2.nido.preview.localhost:8800" "s1.nido.localhost:8800" "nido-ctr-8:24000"]]
      (is (some? (why :get {"host" host})) host))))

(deftest a-session-apps-origin-is-refused-though-a-browser-calls-it-the-same-site
  (let [app {"host" "localhost:8800" "origin" "http://s1.brian.localhost:8800" "sec-fetch-site" "same-site"}]
    (doseq [uri ["/ops/halt" "/_catalog/nowhere/x" "/presentation/app/brian/x" (person-key/frame-address "/presentation/app/brian/x")]]
      (is (some? (server/foreign-refusal (person-key/unframed {:request-method :post :uri uri :headers app}))) uri))
    (is (some? (why :get (-> app (dissoc "origin") (assoc "sec-fetch-dest" "iframe")))) "nor does it frame the dashboard")))

(deftest a-page-of-no-origin-is-answered-under-its-frames-address-alone
  ;; what Chrome sends for a page answered with `sandbox allow-scripts`: its scripts, its fetches and
  ;; posts, what it asks before one, and its own reload
  (let [asks [[:get {"sec-fetch-site" "cross-site" "sec-fetch-dest" "script"}]
              [:get {"sec-fetch-site" "cross-site" "sec-fetch-dest" "empty" "origin" "null"}]
              [:get {"sec-fetch-site" "cross-site" "sec-fetch-dest" "iframe"}]
              [:post {"sec-fetch-site" "cross-site" "sec-fetch-dest" "empty" "origin" "null"}]
              [:options {"sec-fetch-site" "cross-site" "sec-fetch-dest" "empty" "origin" "null"}]]
        refused? (fn [method uri query headers]
                   (some? (server/foreign-refusal (person-key/unframed {:request-method method :uri uri :query-string query
                                                                        :headers (assoc headers "host" "localhost:8800")}))))]
    (doseq [path ["/structure/explorer/nido/api/graph" "/domain/explorer/nido/" "/presentation/app/brian/_catalog/x"]
            [method headers] asks]
      (is (not (refused? method (person-key/frame-address path) nil headers)) (str method " " path))
      (is (refused? method path nil headers) (str method " " path " under no frame's address: any site could name it"))
      (is (refused? method (str "/_framed/" (apply str (repeat 40 "0")) path) nil headers) "nor under a guessed one"))
    (testing "the catalog's scene page and its controls' posts, under their frame's address alone"
      (let [at (person-key/frame-address "/_catalog")]
        (doseq [[_ headers] (take 3 asks)]
          (is (not (refused? :get at "block=chat&embed=1" headers)))
          (is (refused? :get "/_catalog" "block=chat&embed=1" headers) "any site could name it"))
        (doseq [[method headers] (drop 3 asks)]
          (is (not (refused? method (str at "/nowhere/x") nil headers)))
          (is (refused? method "/_catalog/nowhere/x" nil headers)))
        (is (refused? :get at "chat=1" (second (first asks))) "the catalog around it is no framed page")
        (is (refused? :post (str at "/chat/send") nil (second (last asks))))))
    (is (not (refused? :get "/_wire/datastar.js" nil (second (first asks)))) "the release's own file")))

(deftest the-server-refuses-before-any-handler-and-says-so
  ;; the requests a form on another site's page makes, over a socket, to the server as it is started
  (let [seen (atom [])
        port (proc/find-available-port 20000 200)]
    (with-redefs [work/hold! (fn [] nil) work/release! (fn [] nil)
                  server/handle-request (fn [{:keys [request-method uri]}] (swap! seen conj [request-method uri]) {:status 200 :body "ok"})]
      (let [log  (java.io.StringWriter.)
            curl (fn [& args] (str/trim (:out (apply p/sh "curl" "-s" "-m" "10" "-w" " %{http_code}" args))))
            at   (fn [path] (str "http://localhost:" port path))
            evil ["-H" "Origin: https://evil.example" "-H" "Sec-Fetch-Site: cross-site" "-H" "Sec-Fetch-Mode: navigate" "-H" "Sec-Fetch-Dest: document"]]
        (binding [*out* log] (server/start! {:port port}))
        (try
          (doseq [path ["/workstreams/brian/ws-1/gate/land" "/_chat/new/send" "/_catalog/chat/send" "/presentation/app/brian/x" "/ops/halt"]
                  body [["-d" "a=b"] ["-F" "a=b"] ["-H" "Content-Type: text/plain" "--data-binary" "{\"a\":\"=\"}"]]]
            (is (re-find #"^nido: only the dashboard's own pages may act; this came from https://evil.example\.\s+403$"
                         (apply curl (at path) (concat evil body)))))
          (doseq [path ["/" "/_live" "/_chat/new/stream" "/_fragment/needs"]]
            (is (str/ends-with? (curl "-H" "Host: evil.example" (at path)) "403") path)
            (is (str/ends-with? (curl "-H" "Sec-Fetch-Site: cross-site" "-H" "Sec-Fetch-Dest: iframe" (at path)) "403") path))
          (is (= [] @seen) "no handler saw one of them")
          (testing "its own page's act, a plain program's and a read reach the handler"
            (is (= "ok 200" (curl "-X" "POST" "-H" (str "Origin: http://localhost:" port) "-H" "Sec-Fetch-Site: same-origin" (at "/a"))))
            (is (= "ok 200" (curl "-X" "POST" (str "http://127.0.0.1:" port "/b"))))
            (is (= "ok 200" (curl "-H" "Host: localhost:12800" (at "/c"))) "through a desk that forwards it to another port")
            (is (= [[:post "/a"] [:post "/b"] [:get "/c"]] @seen)))
          (testing "a framed page's request reaches it as one for the address its frame's stands for"
            (is (= "ok 200" (curl "-H" "Sec-Fetch-Site: cross-site" "-H" "Sec-Fetch-Dest: script"
                                  (at (person-key/frame-address "/structure/explorer/nido/app.js")))))
            (is (= [:get "/structure/explorer/nido/app.js"] (peek @seen))))
          (finally (binding [*out* log] (server/stop!))))))))

(defn- with-dashboard
  "Run `f` with the dashboard served by `start!` as in nido's runtime: every wrapper, the person's key
   and the real routes; only what a route would start or change stands in. `f` gets `ask` — method,
   path and headers over a socket, answered {:status :headers :body} — and `did`, what the stand-ins
   were called with."
  [f]
  (let [did  (atom [])
        port (proc/find-available-port 20300 200)
        to   (fn [what] (fn [project path & _] (swap! did conj [what project (if (map? path) (:path path) path)])
                          {:status 200 :headers {"Content-Type" "text/plain"} :body "forwarded"}))]
    (with-redefs [work/hold! (fn [] nil) work/release! (fn [] nil)
                  side-chat/catch-up!  (fn [& _] nil)
                  container/runtime?   (constantly true)
                  runtime/ui-key       (constantly "abc123")
                  structure/forward    (comp person-key/framed (to :structure))
                  domain/forward       (comp person-key/framed (to :domain))
                  presentation/forward (to :app)
                  control/halt!        (fn [& _] (swap! did conj [:halted]))]
      (binding [*out* (java.io.StringWriter.)] (server/start! {:port port}))
      (try
        (f (fn [method path headers]
             (let [out (:out (apply p/sh "curl" "-s" "-i" "-m" "10" "--path-as-is" "-X" (str/upper-case (name method))
                                    (concat (mapcat (fn [[k v]] ["-H" (str k ": " v)]) headers)
                                            [(str "http://localhost:" port path)])))
                   [head body] (str/split out #"\r\n\r\n" 2)]
               {:status  (parse-long (second (re-find #"^HTTP/\S+ (\d+)" out)))
                :headers (into {} (for [l (rest (str/split-lines head)) :let [[k v] (str/split l #": *" 2)]] [(str/lower-case k) (str/trim (str v))]))
                :body    body}))
           did)
        (finally (binding [*out* (java.io.StringWriter.)] (server/stop!)))))))

(def ^:private no-origin {"Origin" "null" "Sec-Fetch-Site" "cross-site" "Sec-Fetch-Dest" "empty"})

(deftest through-the-whole-server-a-framed-page-reaches-its-own-explorer-or-app-alone
  (with-dashboard
    (fn [ask did]
      (let [did! (fn [] (let [d @did] (reset! did []) d))
            at   person-key/frame-address
            under (fn [prefix path] (str/replace (at (str prefix "/")) (re-pattern (str prefix "/$")) path))]
        (testing "under its own address"
          (doseq [[path what] [["/structure/explorer/nido/api/graph" [:structure "nido" "api/graph"]]
                               ["/domain/explorer/nido/x.js" [:domain "nido" "x.js"]]
                               ["/presentation/app/brian/_catalog/x" [:app "brian" "_catalog/x"]]]
                  :let [{:keys [status headers]} (ask :get (at path) no-origin)]]
            (is (= [200 [what]] [status (did!)]) path)
            (is (= "no-referrer" (get headers "referrer-policy")) "nothing it loads elsewhere is told that address")
            (is (str/starts-with? (str (get headers "content-security-policy")) "sandbox ")))
          (is (= [200 [[:app "brian" "save"]]] [(:status (ask :post (at "/presentation/app/brian/save") no-origin)) (did!)])
              "a session app's page posts to it with no key"))
        (testing "not under the plain address, nor under another prefix's token"
          (doseq [[method path] [[:post "/ops/halt"] [:get "/ops/halt"] [:get "/structure/explorer/nido/api/graph"]
                                 [:get "/presentation/app/brian/x"] [:post "/presentation/app/brian/x"]
                                 [:get (under "/structure/explorer/nido" "/structure/explorer/brian/x")]
                                 [:get (under "/structure/explorer/nido" "/domain/explorer/nido/x")]
                                 [:post (under "/structure/explorer/nido" "/presentation/app/nido/x")]
                                 [:post (under "/presentation/app/brian" "/presentation/app/nido/x")]
                                 [:post (under "/presentation/app/brian" "/ops/halt")]
                                 [:get (under "/presentation/app/brian" "/")]]]
            (is (= [403 []] [(:status (ask method path no-origin)) (did!)]) (str method " " path))))
        (testing "dots and slashes after a valid token, plain or encoded, stay with that one explorer or app"
          (doseq [prefix ["/structure/explorer/nido" "/presentation/app/brian"]
                  climb  ["/../../../ops/halt" "/%2e%2e/%2e%2e/%2e%2e/ops/halt" "/..%2f..%2f..%2fops%2fhalt" "/%2E%2E%2F%2E%2E%2Fops/halt"
                          "/%252e%252e/%252e%252e/ops/halt" "/..;/..;/ops/halt" "//ops/halt" "/./../../../structure/explorer/brian/x"
                          "/..%5c..%5cops%5chalt"]
                  method [:get :post]
                  :let [status (:status (ask method (under prefix (str prefix climb)) no-origin))
                        where  (map (fn [[what project]] [what project]) (did!))]]
            ;; an explorer is asked by GET alone: a POST to one is refused for want of the key
            (if (and (= :post method) (= prefix "/structure/explorer/nido"))
              (is (= [403 []] [status where]) (str method " " prefix climb))
              (is (= [200 [(if (= prefix "/structure/explorer/nido") [:structure "nido"] [:app "brian"])]] [status where])
                  (str method " " prefix climb)))))
        (testing "the project's own name climbs nowhere either"
          (doseq [path ["/structure/explorer/../ops/halt" "/presentation/app/%2e%2e/x" "/presentation/app/brian%2f..%2fnido/x"]]
            (is (= [403 []] [(:status (ask :post (under "/presentation/app/brian" path) no-origin)) (did!)]) path)))))))

(deftest the-scene-page-is-answered-in-its-frame-alone
  (with-dashboard
    (fn [ask did]
      (let [at    (str/replace (person-key/frame-address "/_catalog?embed=1") "?embed=1" "")
            page  (:body (ask :get "/_catalog" {}))
            other (str/replace (person-key/frame-address "/structure/explorer/nido/") "/structure/explorer/nido/" "/_catalog")]
        (is (str/includes? (str page) (str "src=\"" at "?embed=1\"")) "the catalog frames it there")
        (testing "under that address: the page and its controls' posts, with no key"
          (is (= 200 (:status (ask :get (str at "?embed=1") no-origin))))
          (is (= 200 (:status (ask :get (str at "?block=chat&embed=1") no-origin))))
          (is (= 204 (:status (ask :options (str at "/nowhere/x") no-origin))))
          (doseq [path ["/nowhere/x" "/nowhere" "/nowhere/../../ops/halt" "/nowhere/%2e%2e/%2e%2e/ops/halt"]]
            (is (= 204 (:status (ask :post (str at path) no-origin))) path)))
        (testing "and nothing else of the catalog, nor of the dashboard"
          (doseq [[method path] [[:get at] [:get (str at "?chat=1")] [:get (str at "?embed=10")] [:get (str at "/chat/stream")]
                                 [:post at] [:post (str at "?embed=1")] [:post (str at "/chat/send")] [:post (str at "/chat/preview")]
                                 [:post (str at "/nowherex")] [:post (str at "/../ops/halt")] [:post (str at "/%2e%2e/ops/halt")]
                                 [:get (str at "/../structure/explorer/nido/x")] [:get (str at "x?embed=1")]
                                 [:post (str/replace at "/_catalog" "/ops/halt")]]]
            (is (= 403 (:status (ask method path no-origin))) (str method " " path))))
        (testing "nor under its plain address or another frame's token"
          (doseq [[method path] [[:get "/_catalog?embed=1"] [:options "/_catalog/nowhere/x"] [:post "/_catalog/nowhere/x"]
                                 [:get (str other "?embed=1")] [:post (str other "/nowhere/x")]]]
            (is (= 403 (:status (ask method path no-origin))) (str method " " path))))
        (is (= [] @did))))))

(deftest datastars-script-is-all-that-is-answered-without-a-frames-address
  (with-dashboard
    (fn [ask did]
      (is (= 200 (:status (ask :get "/_wire/datastar.js" no-origin))))
      (doseq [path ["/_catalog/../ops/halt?embed=1" "/ops/halt?embed=1" "/_wire/datastar.js" "/_wire/../ops/halt"]]
        (is (= 403 (:status (ask :post path no-origin))) path))
      (is (= [] @did)))))
