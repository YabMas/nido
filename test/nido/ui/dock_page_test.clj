(ns nido.ui.dock-page-test
  "The workstream page laid out by the dock: the browser arranges the panels and keeps the
   arrangement; the server draws the panels' contents and pushes them by id. The pane is two
   patched regions around the Ask's embed slot, which no patch reaches; the Ask is a panel of its
   own, drawn absent while nothing is asked; the page's fragment, and an action posted from the
   page, answer those three elements and nothing of the frame."
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [nido.coordinator.work :as work]
            [nido.ui.dev :as dev]
            [nido.ui.server :as server]
            [nido.ui.views :as views]))

(def ^:private gate
  {:ask     {:kind :generic :question "Ship it?" :questions [{:question "Ship it?" :context [] :options []}]
             :answer-does []}
   :actions [{:id :apply :label "Apply" :kind :mutation}]})

(def ^:private asking
  {:project "nido" :ws-id "ws-9" :label "Dock me" :stage :in-progress :origin :scratch :gate gate})

(def ^:private quiet (dissoc asking :gate))

(defn- page [ws]
  (str (views/workstream-page {:title "x"}
                              {:scope "nido" :selection {:project "nido" :ws-id "ws-9" :ws ws
                                                         :dev-states {} :machine {}}})))

(defn- ids [html] (set (map second (re-seq #"\bid=\"(ws-[a-z-]+)\"" html))))

(defn- tag
  "The opening tag of the element `id` names in `html`, whatever order its attributes are in."
  [html id]
  (some #(when (str/includes? % (str " id=\"" id "\"")) %) (re-seq #"<[a-z-]+ [^>]*>" html)))

(deftest the-page-is-a-frame-around-the-pane-and-the-ask
  (let [html (page asking)]
    (is (re-find #"<dock-frame [^>]*data-dock-page=\"workstream\"" html))
    (is (str/includes? html "src=\"/_dock/dockview.js\"") "dockview, served by the dashboard")
    (is (str/includes? html "data-dock-panel=\"workstream\""))
    (is (str/includes? html "data-dock-panel=\"ask\""))
    (is (= #{"ws-pane" "ws-pane-tail" "ws-ask"} (ids html)))
    (is (= 1 (count (re-seq #"Ship it\?" html))) "the Ask drawn once")
    (testing "the slot sits between the pane's two regions, inside neither"
      (let [head (str/index-of html (tag html "ws-pane"))
            slot (str/index-of html "data-dock-slot=\"workstream\"")
            tail (str/index-of html (tag html "ws-pane-tail"))]
        (is (< head slot tail))))
    (testing "the default puts the Ask in the slot"
      (is (str/includes? html "&quot;embeds&quot;:{&quot;workstream&quot;:[&quot;ask&quot;]}")))))

(deftest a-workstream-asking-nothing-draws-the-ask-absent
  (let [html (page quiet)]
    (is (str/includes? (tag html "ws-ask") "data-dock-present=\"false\""))
    (is (not (str/includes? html "Ship it?")))))

(deftest the-detail-says-all-of-why-its-rebase-waits
  (let [words "somebody is in /w/a: a shell is open in container nido-m-nido-a"
        pane  (views/workstream-pane (assoc quiet :rebase-held-back {:since-at "2026-09-21T15:33:20" :today "2026-12-28" :words words}) {} {})]
    (is (re-find (re-pattern (str "Behind main since [^:]*:\\d\\d: " words "<")) pane))
    (is (not (str/includes? (views/workstream-pane quiet {} {}) "Behind main")))))

(deftest the-board-pane-still-shows-the-ask-inline
  (let [pane (views/workstream-pane asking {} {})]
    (is (str/includes? pane "Ship it?"))
    (is (= #{"ws-pane"} (ids pane)))
    (is (not (str/includes? pane "dock-")))))

;; ── the server ──────────────────────────────────────────────────────────────────────────────

(def ^:private ^:dynamic *ws* asking)

(use-fixtures :each
  (fn [t]
    (with-redefs [work/refresh-selected!      (fn [& _] nil)
                  work/workstream             (fn [& _] *ws*)
                  work/machine-facts          (fn [& _] {})
                  dev/ws-session-dev-states   (fn [& _] {})
                  dev/failed-ws-errors        (fn [] {})
                  dev/pending-resolve-keys    (fn [] #{})]
      (t))))

(def ^:private page-signals {:dock {:page "workstream"}})

(defn- patched [body]
  (set (keep #(second (re-find #"\bid=\"([^\"]+)\"" %)) (re-seq #"elements <div[^>]*>" body))))

(deftest the-page-fragment-answers-the-three-regions
  (let [body (:body (server/handle-request {:request-method :get :uri "/_fragment/workstream-page/nido/ws-9"}))]
    (is (= #{"ws-pane" "ws-pane-tail" "ws-ask"} (patched body)))
    (is (not (str/includes? body "dock-frame")) "nothing of the frame")
    (is (not (str/includes? body "data-dock-slot")) "nor the slot, which is the browser's")
    (is (= 1 (count (re-seq #"Ship it\?" body))))))

(deftest the-board-fragment-is-the-pane-alone
  (testing "whatever signals ride on it"
    (let [sigs (java.net.URLEncoder/encode (json/generate-string {:dock {:page "other"}}) "UTF-8")
          body (:body (server/handle-request {:request-method :get :uri "/_fragment/workstream/nido/ws-9"
                                              :query-string   (str "datastar=" sigs)}))]
      (is (= #{"ws-pane"} (patched body))))))

(deftest a-pane-action-answers-the-page-it-came-from
  (with-redefs [work/pause!         (fn [& _] nil)
                work/resume!        (fn [& _] nil)
                work/file-findings! (fn [& _] nil)
                dev/dev-action!     (fn [& _] nil)]
    (doseq [uri ["/workstreams/nido/ws-9/pause" "/workstreams/nido/ws-9/resume"
                 "/workstreams/nido/ws-9/findings" "/workstreams/nido/ws-9/sessions/s1/dev/stop"]]
      (let [post (fn [sigs] (:body (server/handle-request
                                    {:request-method :post :uri uri
                                     :body (java.io.ByteArrayInputStream.
                                            (.getBytes (json/generate-string sigs)))})))]
        (is (= #{"ws-pane" "ws-pane-tail" "ws-ask"} (patched (post page-signals))) uri)
        (is (= #{"ws-pane"} (patched (post {}))) (str uri " — from the board, the pane"))))))

(deftest a-gate-toast-on-the-page-polls-the-page-s-fragment
  (with-redefs [work/resolve-gate! (fn [& _] {:decision :applied})
                work/read-gates    (fn [] {:gates [] :unavailable {}})]
    (let [body (:body (server/handle-request
                       {:request-method :post :uri "/workstreams/nido/ws-9/gate/apply"
                        :body (java.io.ByteArrayInputStream.
                               (.getBytes (json/generate-string page-signals)))}))]
      (is (str/includes? body "/_fragment/workstream-page/nido/ws-9")))))

(defn- sent
  "The signals of `sigs`, one map level per path segment, that the browser posts through the
   signal filter of the control in `html` posting to `uri` — Datastar tests each leaf's path."
  [html uri sigs]
  (let [html   (str/replace html "&apos;" "'")
        at     (str/index-of html (str "@post('" uri))
        filt   (re-pattern (second (re-find #"include: /(.*?)/\}" (subs html at))))
        leaves (fn leaves [path m] (mapcat (fn [[k v]] (let [p (conj path k)] (if (map? v) (leaves p v) [[p v]]))) m))]
    (reduce (fn [acc [p v]] (cond-> acc (re-find filt (str/join "." (map name p))) (assoc-in p v)))
            {} (leaves [] sigs))))

(deftest an-answer-given-on-the-page-refreshes-the-page
  (with-redefs [work/resolve-gate! (fn [& _] {:decision :applied})
                work/read-gates    (fn [] {:gates [] :unavailable {}})]
    (let [uri  (str "/workstreams/nido/ws-9/gate/" (name (:id (first (get-in asking [:gate :actions])))))
          page (:body (server/handle-request {:request-method :get :uri "/_fragment/workstream-page/nido/ws-9"}))
          post (fn [sigs] (:body (server/handle-request
                                  {:request-method :post :uri uri
                                   :body (java.io.ByteArrayInputStream.
                                          (.getBytes (json/generate-string (sent page uri sigs))))})))]
      (testing "the card's own filter lets the page's name through, and nothing else of the page"
        (is (= page-signals (sent page uri (assoc page-signals :findings "x")))))
      (let [body (post page-signals)]
        (is (= #{"ws-pane" "ws-pane-tail" "ws-ask"} (patched body)))
        (is (str/includes? body "/_fragment/workstream-page/nido/ws-9")))
      (is (= #{"ws-pane"} (patched (post {}))) "the same card on the board answers the pane"))))

(deftest the-dashboard-serves-the-frame-s-assets
  (doseq [[asset type] [["dockview.js" "text/javascript"] ["dock.js" "text/javascript"] ["dock.css" "text/css"]]]
    (let [resp (server/handle-request {:request-method :get :uri (str "/_dock/" asset)})]
      (is (= 200 (:status resp)) asset)
      (is (str/starts-with? (get-in resp [:headers "Content-Type"]) type) asset)))
  (is (= 404 (:status (server/handle-request {:request-method :get :uri "/_dock/deps.edn"})))))
