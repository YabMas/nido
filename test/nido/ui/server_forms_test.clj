(ns nido.ui.server-forms-test
  "Each form the dashboard's pages draw, filled in and posted as the page does: every control's
   text goes under the signal its rendered markup binds it to, to the address its button names, and
   what the act behind it receives is asserted. No field is named here, so a field the page and the
   server spell differently fails."
  (:require
   [cheshire.core :as json]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [hiccup2.core :as h]
   [nido.coordinator.work :as work]
   [nido.notion.client :as client]
   [nido.ui.server :as server]
   [nido.ui.views :as views]))

(defn- unescaped [s]
  (-> s (str/replace "&apos;" "'") (str/replace "&#39;" "'") (str/replace "&quot;" "\"") (str/replace "&amp;" "&")))

(defn- page [uri qs]
  (str (:body (server/handle-request {:request-method :get :uri uri :query-string qs}))))

(defn- bound-to
  "The signal the control of `html` carrying `mark`, an attribute's text, is bound to."
  [html mark]
  (let [tag (first (filter #(str/includes? % mark) (re-seq #"<(?:input|textarea|select)\b[^>]*>" html)))]
    (second (re-find #"data-bind=\"([^\"]+)\"" (str tag)))))

(defn- select-after
  "The signal of the first select of `html` after the text `label`."
  [html label]
  (bound-to (subs html (str/index-of html (str ">" label "<"))) "<select"))

(defn- address
  "The whole address `html` posts to that starts with `prefix`."
  [html prefix]
  (first (filter #(str/starts-with? % prefix)
                 (map second (re-seq #"@post\('([^']+)'" (unescaped html))))))

(defn- submit! [html prefix signals]
  (let [[uri qs] (str/split (address html prefix) #"\?" 2)]
    (server/handle-request {:request-method :post :uri uri :query-string qs
                            :body (java.io.ByteArrayInputStream. (.getBytes (json/generate-string signals) "UTF-8"))})))

(def ^:private established
  [{:project "brian" :ws-id "ws-e" :candidate "one summing path" :state :established :open? false
    :conclusion {:seq 4 :proposal {:outcome :established :pattern "sum in the aggregate"}}}])

(deftest the-start-of-a-drain-reaches-the-work-plane-as-typed
  (let [called (atom nil)]
    (with-redefs [work/start-drain! (fn [p opts] (reset! called [p opts]) {:ok "d1"})
                  work/drains       (fn [_] [])]
      (doseq [scope    ["brian" "all"]
              [source by-ws by-commit] [["ws" "ws-e" nil] ["commit" nil "abcdef1"]]]
        (testing (str scope ", established by " source)
          (let [html (str (views/drains-page {:scope scope :projects ["brian" "nido"]} [] established))]
            (reset! called nil)
            (submit! html "/drains/start"
                     (cond-> {(bound-to html "what is true when the drain is done") "the door is the only way in"
                              (select-after html "Established by") source
                              (select-after html "Established by the Establish workstream") "ws-e"
                              (bound-to html "placeholder=\"rev\"") "abcdef1"}
                       (= "all" scope) (assoc (select-after html "Project") "nido")))
            (is (= [(if (= "all" scope) "nido" "brian")
                    {:exit "the door is the only way in" :established-by-ws by-ws :established-by-commit by-commit}]
                   @called))))))))

(deftest a-field-the-form-did-not-send-is-refused-by-name
  (with-redefs [work/start-drain!     (fn [& _] (is false "nothing is started"))
                work/start-establish! (fn [& _] (is false "nothing is started"))
                work/drains           (fn [_] [])
                work/establishes      (fn [_] [])]
    (doseq [[uri prefix] [["/structure/drains" "/drains/start"] ["/structure/establish" "/establish/start"]]]
      (testing prefix
        (let [answer (str (:body (submit! (page uri "scope=brian") prefix {"a_name_no_form_binds" "typed"})))]
          (is (str/includes? answer "meta-failed") "the list says why nothing was started"))))))

(deftest a-rejected-recipe-proposal-carries-the-reason-typed-on-its-card
  (let [acts (atom [])]
    (with-redefs [work/drain-act! (fn [_ _ act arg] (swap! acts conj [act arg]) {:ok {}})
                  work/drain      (fn [_ _] {:project "brian" :ws-id "d1" :charter {:exit "e"} :steps {:current :draining}
                                             :next {:owner :nido :why "w"} :instances [] :slices [] :sites []
                                             :proposals [{:seq 7 :standing :pending}]
                                             :tally {:total 0} :needs [{:kind :proposal :seq 7 :reason "add a gate"}] :recipes [] :entries []})]
      (let [html (page "/structure/drains/brian/d1" "scope=brian&tab=recipe")]
        (submit! html "/drains/brian/d1/reject/7" {(bound-to html "why you reject it") "too broad"})
        (is (= [[:reject "7 too broad"]] @acts))))))

(deftest an-establish-session-starts-on-the-pattern-typed
  (let [called (atom nil)]
    (with-redefs [work/start-establish! (fn [p opts] (reset! called [p opts]) {:ok "ws-1"})
                  work/establishes      (fn [_] [])]
      (let [html (page "/structure/establish" "scope=brian")]
        (submit! html "/establish/start" {(bound-to html "the way of structuring the code") "every reader uses the door"})
        (is (= ["brian" {:candidate "every reader uses the door"}] @called))))))

(deftest a-rejected-pattern-carries-the-reason-typed-on-its-row
  (let [acts (atom [])]
    (with-redefs [work/establish-act! (fn [p w act arg] (swap! acts conj [p w act arg]) {:ok {}})
                  work/establishes    (fn [_] [{:project "brian" :ws-id "ws-2026.p" :candidate "a door"
                                                :state :establish-proposed :open? true
                                                :pending {:seq 7 :proposal {:outcome :invalidated :counterexample "the cache"}}}])]
      (let [html (page "/structure/establish" "scope=brian")]
        (submit! html "/establish/brian/ws-2026.p/reject/7" {(bound-to html "why you reject it") "too narrow"})
        (is (= [["brian" "ws-2026.p" :reject "7 too narrow"]] @acts))))))

(deftest a-pasted-ticket-is-the-one-picked-up
  (let [called (atom nil)]
    (with-redefs [client/keychain-token (fn [] "tok")
                  work/pickup!          (fn [p input _] (reset! called [p input])
                                          {:decision :unresolved :error :unrecognized-input})]
      (let [html (str (h/html (views/pickup-bar "brian")))]
        (submit! html "/workstreams/pickup/brian" {(bound-to html "Ticket to drive") " BR-104 "})
        (is (= [:brian "BR-104"] @called))))))

(deftest staging-findings-are-filed-as-typed
  (let [called (atom nil)]
    (with-redefs [work/file-findings! (fn [p ws m] (reset! called [p ws m]))]
      (let [html (str (h/html (#'views/file-findings-form "brian" "ws-1")))]
        (submit! html "/workstreams/brian/ws-1/findings"
                 {(bound-to html "Findings, one per line") "blocker | Login | Save fails"
                  (bound-to html "Staging ref") "staging-12"})
        (is (= [:brian "ws-1" {:items [{:summary "Save fails" :severity :blocker :area "Login"}]
                               :staging-ref "staging-12"}]
               @called))))))
