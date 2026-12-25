(ns nido.ui.own-pages-test
  "The dashboard answers its own pages, under its own names: another site's page, open in the same
   browser, presses none of its buttons."
  (:require [babashka.process :as p]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [nido.coordinator.work :as work]
            [nido.platform.process :as proc]
            [nido.ui.server :as server]))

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
          (finally (binding [*out* log] (server/stop!))))))))
