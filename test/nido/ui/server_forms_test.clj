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
   [nido.ui.dev :as dev]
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

(deftest a-finding-is-marked-done-from-the-pane
  (let [called (atom [])]
    (with-redefs [work/finding-done! (fn [& args] (swap! called conj (vec args)) {:open #{}})]
      (let [html (str (h/html (#'views/open-findings "brian" "ws-1"
                                                     {:round 1 :seq 2 :items [{:id "f 1" :severity :blocker :summary "Save fails"}]})))]
        (submit! html "/workstreams/brian/ws-1/findings/2/f%201/done"
                 {(bound-to html "What fixed it: Save fails") "#812"})
        (submit! html "/workstreams/brian/ws-1/findings/2/f%201/done" {})
        (is (= [[:brian "ws-1" 2 "f 1" "#812"] [:brian "ws-1" 2 "f 1" nil]] @called))))))

(deftest marking-a-finding-done-leaves-a-running-acts-mark
  (let [html  (str (h/html (#'views/open-findings "brian" "ws-mark"
                                                  {:round 1 :seq 2 :items [{:id "f1" :severity :blocker :summary "Save fails"}]})))
        done! #(str (:body (submit! html "/workstreams/brian/ws-mark/findings/2/f1/done" {})))
        k     "brian/ws-mark"]
    (try
      (doseq [state [:resolving :resuming :stopping]
              answer [{:open #{}} {:refused "a newer round stands"}]]
        (testing (str state " " answer)
          (dev/set-app-state! k state)
          (with-redefs [work/finding-done! (fn [& _] answer)
                        work/workstream    (fn [& _] {:project "brian" :ws-id "ws-mark" :label "Save" :sessions []})]
            (is (= (boolean (:refused answer))
                   (str/includes? (done!) "Not marked done: a newer round stands"))
                "a refusal is said, and gone once a finding is marked"))
          (is (= {:state state} (dev/current-app-state k)) "the act still running keeps its mark")))
      (testing "one recorded whose conductor was not told is said as that"
        (with-redefs [work/finding-done! (fn [& _] {:open #{} :untold "timeout"})
                      work/workstream    (fn [& _] {:project "brian" :ws-id "ws-mark" :label "Save" :sessions []})]
          (let [answer (done!)]
            (is (str/includes? answer "Marked done, but the conductor was not told: timeout"))
            (is (not (str/includes? answer "Not marked done")))))
        (with-redefs [work/finding-done! (fn [& _] {:open #{} :unsettled "the workstream was not returned"})
                      work/workstream    (fn [& _] {:project "brian" :ws-id "ws-mark" :label "Save" :sessions []})]
          (is (str/includes? (done!) "Marked done, but the workstream was not returned"))))
      (testing "the next gate action drops the refusal"
        (dev/clear-app-state! k)
        (with-redefs [work/resolve-gate!      (fn [& _] {:decision :applied})
                      work/refresh-selected!  (fn [& _])
                      server/*run-resolve*    (fn [f] (f))]
          (#'server/gate-resolve! "brian" "ws-mark" :apply nil))
        (is (empty? (filter #(str/starts-with? (key %) k) (dev/failed-ws-errors)))))
      (finally
        (dev/clear-app-state! k)
        (dev/clear-app-state! (#'server/finding-key "brian" "ws-mark"))))))

(deftest a-finding-is-done-only-once-confirmed
  ;; [a-finding-is-done-only-once-confirmed]
  (let [html   (unescaped (str (h/html (#'views/open-findings "brian" "ws-1"
                                                              {:round 1 :seq 2 :items [{:id "f1" :severity :blocker :summary "Save fails"}
                                                                                {:id "f2" :severity :tweak :summary "The date wraps"}]}))))
        click  (fn [mark] (let [tag (first (filter #(str/includes? % (str "aria-label=\"" mark "\"")) (re-seq #"<button\b[^>]*>" html)))]
                            (second (re-find #"data-on:click=\"([^\"]*)\"" (str tag)))))
        shown  (fn [class] (map second (re-seq (re-pattern (str "class=\"" class "\" data-show=\"([^\"]*)\"")) html)))
        asks   (fn [finding] (click (str "Mark as done: " finding)))
        yes    (fn [finding] (click (str "Yes, it's done: " finding)))
        signal (second (re-find #"^(\$\w+) = '\w+'$" (asks "Save fails")))]
    (is (some? signal) "Mark as done only names the finding that asks")
    (is (re-matches (re-pattern (str "\\" signal " = '\\w+'")) (asks "The date wraps")) "one signal, so one finding asks at a time")
    (is (not= (asks "Save fails") (asks "The date wraps")))
    (is (= [(str/replace (asks "Save fails") " = " " === ") (str/replace (asks "The date wraps") " = " " === ")] (shown "finding-ask"))
        "each question shows in its own finding's card")
    (doseq [[finding id] [["Save fails" "f1"] ["The date wraps" "f2"]]]
      (is (= (str signal " = ''") (click (str "Keep it open: " finding))) "takes the question back, and leaves the typed text")
      (is (str/starts-with? (yes finding) (str signal " = ''; ")) "the question goes with its answer")
      (is (str/includes? (yes finding) (str "/workstreams/brian/ws-1/findings/2/" id "/done"))))
    (is (= 2 (count (re-seq #"@post" html))) "nothing but the two answers posts")
    (is (= 2 (count (re-seq #"can't be reopened" html))))
    (is (str/includes? html (str "data-signals__ifmissing=\"{\"" (subs signal 1) "\":\"\"}\"")) "a redraw keeps the question")))

(deftest findings-whose-ids-differ-share-no-signal
  ;; [a-finding-is-done-only-once-confirmed]
  (let [ids    ["login-1" "login.1" "login_1" "login 1" "login_002d1" "login1" "-" "--" "é" "è"]
        html   (unescaped (str (h/html (#'views/open-findings "brian" "ws-1"
                                                              {:round 1 :seq 2 :items (mapv (fn [id] {:id id :severity :tweak :summary (str "<" id ">")}) ids)}))))
        fields (map second (re-seq #"data-bind=\"([^\"]*)\"" html))
        asks   (map second (re-seq #"class=\"finding-ask\" data-show=\"([^\"]*)\"" html))]
    (is (= (count ids) (count (distinct fields))) "each fix is typed into its own field")
    (is (= (count ids) (count (distinct asks))) "one card asks at a time")
    (is (every? #(re-matches #"[A-Za-z]\w*" %) fields))
    (is (not-any? #(str/includes? % "__") fields) "Datastar keeps the double underscore for modifiers")))
