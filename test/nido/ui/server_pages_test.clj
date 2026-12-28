(ns nido.ui.server-pages-test
  "The dashboard's page list is what a census measures, so every page on it must be one
   `handle-get` renders — and every parameterised one must name a concrete instance."
  (:require
   [babashka.fs :as fs]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]
   [nido.libraries.ui.wire :as wire]
   [nido.platform.core :as core]
   [nido.ui.catalog.scenes :as scenes]
   [nido.ui.server :as server]
   [nido.ui.structure :as structure]))

(defn- with-home [f]
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))
                    server/read-rail-daemon (constantly {:state :up})
                    ;; The structure page starts fukan's explorer over the project's main.
                    structure/ensure! (constantly {:status :unmodelled})]
        (cstate/ensure-dirs!)
        (f))
      (finally (fs/delete-tree tmp)))))

(deftest every-listed-page-renders
  (with-home
    (fn []
      (let [w (ws/create! :nido {:external-refs []})
            {:keys [pages left-out]} (server/page-routes)]
        (is (seq left-out) "the routes it leaves out are named")
        (is (every? #(and (:route %) (not (str/blank? (:why %)))) left-out) "each with why")
        (doseq [{:keys [path instance found-by]} pages]
          (let [uri (if instance (instance {:project "nido"}) path)]
            (testing path
              (when instance
                (is (string? found-by) "a parameterised page says how its instance is found"))
              (case path
                "/workstreams/:project/:ws-id" (is (= (str "/workstreams/nido/" (:id w)) uri))
                ;; A fresh home holds no drain, so the drain page has no instance to render;
                ;; nido.ui.server-drains-test renders one.
                "/structure/drains/:project/:ws-id" (is (nil? uri))
                nil)
              (when uri
                (let [resp (server/handle-request {:request-method :get :uri uri})]
                  (is (= 200 (:status resp)) (str uri " renders"))
                  (is (str/includes? (str (get-in resp [:headers "Content-Type"])) "text/html")))))))))))

(deftest what-an-address-names-is-no-code-in-the-page
  ;; a page's data-* attributes are run by Datastar with the person's session: a value of the address
  ;; that closes a string there would run as the person
  (with-home
    (fn []
      (let [w   (ws/create! :nido {:external-refs []})
            bad "x') || marker(1) || ('"
            enc (fn [s] (str/replace (java.net.URLEncoder/encode s "UTF-8") "+" "%20"))
            ran (fn [html]
                  (for [[_ k v] (re-seq #"\s(data-[^\s=>\"]+)=\"([^\"]*)\"" (str html))
                        ;; an address the live stream's script reads as text
                        :when (not= "data-live" k)
                        :let [x (-> v (str/replace #"&apos;|&#39;" "'") (str/replace "&quot;" "\"") (str/replace "&amp;" "&"))]
                        ;; what is left of the expression without its strings
                        :when (str/includes? (str/replace x #"\"(?:\\.|[^\"\\])*\"|'(?:\\.|[^'\\])*'" "") "marker")]
                    (str k "=" x)))]
        (doseq [{:keys [path instance]} (:pages (server/page-routes))
                :let [uri (if instance (instance {:project "nido"}) path)]
                :when uri
                [query cookie] [[(str "sel=nido:" (enc bad))] [(str "sel=" (enc bad) ":" (:id w))] [(str "scope=" (enc bad))]
                                [(str "sel=nido:" (:id w) "&scope=" (enc bad))] [nil (enc bad)]
                                [(str/join "&" (for [p ["kind" "entry" "ask" "rounds" "stage" "window" "days" "ws" "feed" "view"]] (str p "=" (enc bad))))]]]
          (testing (str uri " " query cookie)
            (is (empty? (ran (:body (server/handle-request
                                     {:request-method :get :uri uri :query-string query
                                      :headers (if cookie {"cookie" (str "nido-focus=" cookie)} {})})))))))))))

(defn- script-elements
  "Every script element of `html`, as [attributes text]."
  [html]
  (map rest (re-seq #"(?s)<script([^>]*)>(.*?)</script>" html)))

(defn- hash-of [text]
  (str "'sha256-" (.encodeToString (java.util.Base64/getEncoder)
                                   (.digest (java.security.MessageDigest/getInstance "SHA-256")
                                            (.getBytes ^String text "UTF-8")))
       "'"))

(deftest no-page-runs-a-script-but-the-dashboards-own
  ;; decision 22: a page's scripts can read the key its browser holds
  (with-home
    (fn []
      (let [w (ws/create! :nido {:external-refs []})
            uris (concat ["/_enter" "/nowhere" (str "/workstreams/nido/" (:id w))]
                         (remove #(re-find #":|^/_catalog$" %) (map :path (:pages (server/page-routes))))
                         (for [g (scenes/groups) q ["" "&embed=1"]] (str "/_catalog?block=" (:id g) q)))
            key (apply str (repeat 64 "a"))
            ask (server/wrap-page-policy (server/wrap-person-key server/handle-request))]
        (with-redefs [nido.platform.enclosure.container/runtime? (constantly true)
                      nido.platform.runtime/ui-key (constantly key)]
          (doseq [u uris
                  :let [[uri q] (str/split u #"\?" 2)
                        {:keys [headers body]} (ask {:request-method :get :uri uri
                                                     :query-string (if (= "/_enter" uri) (str "key=" key) q)})
                        policy (str (get headers "Content-Security-Policy"))
                        page (str body)]]
            (testing u
              (is (str/starts-with? policy "script-src 'self' ") "it says which scripts it runs")
              (is (not (re-find #"unsafe-inline|https?:|\*" policy)))
              (is (seq (script-elements page)))
              (doseq [[attrs text] (script-elements page)]
                (if-let [src (second (re-find #"src=\"([^\"]*)\"" attrs))]
                  (is (str/starts-with? (str (.resolve (java.net.URI. "http://own/x") ^String src)) "http://own/_") "a script of this origin")
                  (is (str/includes? policy (hash-of text)) "an inline script the policy names")))
              (is (not (re-find #"(?i)<[a-z][^>]*\son[a-z]+=" page)) "no handler written in an attribute"))))))))

(defn- served
  "The handler `server/start!` hands its HTTP server."
  []
  (let [handler (atom nil)]
    (with-redefs [org.httpkit.server/run-server (fn [h _] (reset! handler h) (with-meta (fn [] nil) {:local-port 1}))
                  nido.ui.session-route/front! (fn [_] (fn [] nil))
                  nido.coordinator.work/hold! (fn [] nil)
                  nido.coordinator.work/release! (fn [] nil)]
      (with-out-str (server/start! {:port 0}) (server/stop!)))
    @handler))

(defn- routes-of
  "The routes of `method` server.clj says it answers — each names itself in a comment above it, and
   the fixed ones are its `case` keys — their parameters filled in."
  [method]
  (let [src   (slurp "src/nido/ui/server.clj")
        named (map second (re-seq (re-pattern (str ";; " method " (/[^ ?\\[{…]*)")) src))
        keys* (when (= "GET" method) (map second (re-seq #"(?m)^\s+\(?\"(/[^\" ]*)\"" src)))]
    (distinct (map #(str/replace % #":[a-z-]+" (fn [p] (if (= ":project" p) "nido" "x"))) (concat named keys*)))))

(deftest every-route-a-browser-can-get-is-on-the-page-list
  ;; [census-every-page-routes-listed]: one served and on neither list is a page nobody measures
  (let [{:keys [pages left-out]} (server/page-routes)
        listed (concat (map :path pages) (mapcat #(str/split (:route %) #", ") left-out))
        named  (fn [file] (map second (re-seq #"\"(/_[a-z]+)" (slurp file))))
        listed? (fn [route]
                  (some #(or (= route %)
                             (and (str/ends-with? % "…") (str/starts-with? route (subs % 0 (dec (count %)))))
                             ;; a comment's {png,ico}, and a prefix a handler names alone
                             (and (re-find #"\.$|^/_[a-z]+$" route) (str/starts-with? % route)))
                        listed))
        served (concat (map second (re-seq #";; GET (/[^ ?\[{…]*)" (slurp "src/nido/ui/server.clj")))
                       (mapcat named ["src/nido/ui/server.clj" "src/nido/ui/person_key.clj"]))]
    (is (< 30 (count served)) "the routes were read")
    (is (= [] (vec (distinct (remove listed? served)))))))

(deftest every-answer-says-what-a-browser-may-run-of-it
  ;; round 12, I3: the key a browser holds is readable to any script of the dashboard's origin
  (with-home
    (fn []
      (let [ask (served)
            key (apply str (repeat 64 "a"))
            says (fn [method uri]
                   (let [resp   (ask {:request-method method :uri uri :headers {}})
                         h      (:headers resp)
                         type   (str (some h ["Content-Type" "content-type"]))
                         policy (str (get h "Content-Security-Policy"))]
                     (testing (str method " " uri)
                       (is (map? resp))
                       (is (= "nosniff" (get h "X-Content-Type-Options")))
                       (cond
                         (str/starts-with? type "text/event-stream") nil
                         (str/starts-with? type "text/html")
                         (is (re-find #"^(script-src 'self' 'unsafe-eval'( 'sha256-|$)|sandbox )" policy))
                         :else (is (str/starts-with? policy "sandbox")))
                       (is (not (re-find #"allow-same-origin" policy))))
                     resp))]
        (with-redefs [nido.platform.enclosure.container/runtime? (constantly true)
                      nido.platform.runtime/ui-key (constantly key)]
          (let [gets (routes-of "GET") posts (routes-of "POST")]
            (is (< 30 (count gets)) "the routes were read")
            (is (< 15 (count posts)))
            (doseq [uri (concat gets ["/nowhere" "/_enter" "/presentation/app/nido/x" "/_catalog/nowhere/x"])] (says :get uri))
            (doseq [uri posts] (says :post uri))
            (testing "one refused before it reaches the dashboard's own handler"
              (is (= 421 (:status (ask {:request-method :get :uri "/" :headers {"host" "s.p.localhost"}}))))
              (is (= "nosniff" (get-in (ask {:request-method :get :uri "/" :headers {"host" "s.p.localhost"}}) [:headers "X-Content-Type-Options"])))))))
      (testing "a stream that stays open writes its own head"
        (doseq [f (filter #(str/ends-with? (str %) ".clj") (file-seq (java.io.File. "src/nido/ui")))
                head (re-seq #"(?s)http/send! ch \{:status.*?\}" (slurp f))]
          (is (str/includes? head "nosniff") (str f)))))))

(deftest datastar-is-the-releases-own-copy
  (let [{:keys [sha256 version]} (read-string (slurp "resources/nido/libraries/ui/vendor/datastar.edn"))
        {:keys [status headers body]} (server/handle-request {:request-method :get :uri wire/bundle-path})]
    (is (= 200 status))
    (is (str/starts-with? (get headers "Content-Type") "text/javascript"))
    (is (= sha256 (apply str (map #(format "%02x" %) (.digest (java.security.MessageDigest/getInstance "SHA-256")
                                                              (.getBytes ^String body "UTF-8"))))))
    (is (str/starts-with? body (str "// Datastar v" version "\n")))
    (is (= "*" (get headers "Access-Control-Allow-Origin")) "a frame of no origin loads it too")))
