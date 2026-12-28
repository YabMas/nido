(ns nido.ui.expressions-test
  "No value is ever text of a Datastar expression.

   A page's data-* attributes hold JavaScript the dashboard writes, run with the person's key within
   reach. A value of a request or a record belongs in one only as data: a string the library quotes
   (`action/js-string`), the URL of a request (`action/url`, `action/request`) or a seeded signal
   (`action/signals`). Two checks hold it. The sources are read as Clojure forms, and an expression
   built around a value by hand is refused. And every surface is drawn with hostile values in every
   parameter a request can name and in every string a record holds, and each expression it writes is
   read as Datastar reads it: the value is nowhere outside a string."
  (:require
   [babashka.fs :as fs]
   [clojure.java.io :as io]
   [clojure.string :as str]
   [clojure.test :refer [deftest is testing]]
   [clojure.walk :as walk]
   [edamame.core :as e]
   [hiccup2.core :as h]
   [nido.coordinator.control :as control]
   [nido.coordinator.record.state :as cstate]
   [nido.coordinator.record.workstream :as ws]
   [nido.coordinator.work :as work]
   [nido.libraries.ui.action :as action]
   [nido.platform.core :as core]
   [nido.ui.catalog.scenes :as scenes]
   [nido.ui.components.ask :as ui-ask]
   [nido.ui.components.chat :as panel]
   [nido.ui.chat-host :as host]
   [nido.ui.dev :as dev]
   [nido.ui.domain :as domain]
   [nido.ui.presentation :as presentation]
   [nido.ui.server :as server]
   [nido.ui.side-chat :as side-chat]
   [nido.ui.structure :as structure]
   [nido.ui.views :as views]
   [nido.libraries.ui.block :as block]))

;; ---------------------------------------------------------------------------
;; Reading an expression as Datastar does

(def ^:private hostiles
  "What closes a string of either kind, what escapes the quote that would, and what Datastar itself
   rewrites into code wherever it stands."
  ["x') || pwned(1) || ('\"); pwned(2); (\""
   "x\\') || pwned(1) || (\\'\\\"); pwned(2); (\\\""
   "x $pwned @pwned(1) ;pwned(3); `${pwned(4)}` pwned"])

(defn- code-of
  "What expression `x` leaves outside its strings once Datastar has rewritten each `@name(`, which it
   does inside strings too; and a template's text, which it may run."
  [x]
  (-> x
      (str/replace #"@([A-Za-z_$][\w$]*)\(" "__action(\"$1\",evt,")
      (str/replace #"\"(?:\\.|[^\"\\])*\"|'(?:\\.|[^'\\])*'" "_")))

(defn- broken-by
  "What is wrong with `x`, an expression drawn from hostile values, or nil: the values' own name
   standing in its code — not as part of a signal's, which a name is spelled into — a name of theirs
   Datastar rewrites, or a quote closing nothing."
  [x]
  (let [code (code-of x)]
    (cond (re-find #"(?<![\w%])pwned(?!\w)" code) "a value is code"
          (re-find #"[$@]pwned" x) "a value names a signal or an action"
          (re-find #"[\"']" code) "a value unbalances the quotes")))

(defn- unescape [s]
  (-> s (str/replace "&quot;" "\"") (str/replace "&#39;" "'") (str/replace "&apos;" "'")
      (str/replace "&lt;" "<") (str/replace "&gt;" ">") (str/replace "&amp;" "&")))

(def ^:private plain-data
  "The data-* attributes of the dashboard's markup that hold no expression: names and values its own
   scripts read as text."
  #{"data-chat" "data-scope" "data-part" "data-live" "data-id" "data-since" "data-ignore-morph" "data-preserve-attr"
    "data-ignore" "data-path" "data-digest" "data-tone" "data-stage"})

(defn- expressions
  "Every expression in `html`, as [attribute text]."
  [html]
  (for [[_ k v] (re-seq #"\s(data-[^\s=>\"]+)=\"([^\"]*)\"" (str html))
        :when (not (or (plain-data k) (str/starts-with? k "data-dock")))]
    [k (unescape v)]))

(defn- check!
  "Hold every expression of `html` harmless; answers how many there were."
  [html]
  (let [xs (expressions html)]
    (doseq [[k x] xs]
      (is (nil? (broken-by x)) (str k "=" x)))
    (count xs)))

(deftest the-reading-tells-a-spliced-value-from-a-quoted-one
  (is (= "a value is code" (broken-by (str "@get('/x?sel=" (first hostiles) "')"))))
  (is (= "a value is code" (broken-by (str "$a = '" (str/replace (second hostiles) "'" "\\'") "'"))))
  (is (some? (broken-by (str "$a = '" (nth hostiles 2) "'"))))
  (is (some? (broken-by (str "{\"a\": \"" (first hostiles) "\"}"))))
  (is (nil? (broken-by "$_a && @get('/x?sel=1', {filterSignals: {include: /^$/}})")))
  (doseq [v hostiles]
    (is (nil? (broken-by (str "$a = " (action/js-string v)))))
    (is (nil? (broken-by (action/request :get (action/url ["x" v] {:sel v})))))
    (is (nil? (broken-by (action/signals {"a" v}))))))

;; ---------------------------------------------------------------------------
;; The sources

(def ^:private builder "src/nido/libraries/ui/action.clj")

(def ^:private sources
  (->> (mapcat #(file-seq (io/file %)) ["src/nido/ui" "src/nido/libraries/ui"])
       (filter #(.isFile ^java.io.File %))
       (map str)
       (filter #(str/ends-with? % ".clj"))
       ;; the terminal's, which draws no page
       (remove #{builder "src/nido/ui/tui.clj"})
       sort vec))

(defn- read-forms [s]
  (e/parse-string-all s {:all true
                         :auto-resolve (fn [k] (if (= :current k) 'user (symbol (name k))))
                         :readers (fn [_] identity)}))

(defn- request-by-hand?
  "Whether string literal `s` spells a request whose URL it does not hold whole. `@get(…)` is words."
  [s]
  (boolean (some (fn [[_ after]] (not (re-find #"^'[^']*'\s*[,)+]" after)))
                 (re-seq #"(?s)@(?:get|post|put|patch|delete)\((?!…)(.*)" s))))

(defn- quoted-by-hand
  "The forms standing right behind a quote that a literal of the `(str …)` form `x` opens — any quote
   where `x` is an expression's, a single one anywhere."
  [x expression?]
  (when (and (seq? x) (= 'str (first x)))
    (for [[a b] (partition 2 1 (rest x))
          :when (and (string? a) (not (string? b))
                     (re-find (if expression? #"(?<!')'$|(?<!\")\"$|(?<!`)`$" #"(?<!')'$") a))]
      b)))

(defn- offences
  "What of `forms` builds an expression around a value by hand."
  [forms]
  (let [all   (tree-seq coll? seq forms)
        ;; a shell's words are quoted for a shell
        shell (set (mapcat #(tree-seq coll? seq %)
                           (filter #(and (seq? %) (= 'defn- (first %)) (= 'sq (second %))) all)))
        datas (for [m all :when (map? m) [k v] m
                    :when (and (or (string? k) (keyword? k)) (str/starts-with? (name k) "data-"))]
                v)]
    (concat (filter #(and (string? %) (request-by-hand? %)) all)
            (mapcat #(quoted-by-hand % false) (remove shell all))
            (mapcat #(quoted-by-hand % true) (mapcat #(tree-seq coll? seq %) datas)))))

(deftest no-expression-is-built-around-a-value-by-hand
  (is (< 20 (count sources)))
  (doseq [f sources]
    (testing f
      (is (empty? (map pr-str (offences (read-forms (slurp f)))))
          "a value enters an expression through nido.libraries.ui.action alone"))))

(deftest the-check-sees-what-it-refuses
  (doseq [bad ["(defn a [x] (str \"@get('/x?sel=\" x \"')\"))"
               "(defn a [x] (str \"@post('\" x \"')\"))"
               "(defn a [x] (str \"$open && @get('\" (url x) \"')\"))"
               "(defn a [x] {\"data-on:click\" (str \"$sel = '\" x \"'\")})"
               "(defn a [x] (str \"$sel === '\" x \"'\"))"
               "(defn a [x] {:data-signals__ifmissing (str \"{\\\"\" x \"\\\": 1}\")})"]]
    (is (seq (offences (read-forms bad))) bad))
  (doseq [good ["(defn a [x] (str \"$sel = \" (action/js-string x)))"
                "(defn a [] {\"data-on:click\" \"@post('/_chat/here', {filterSignals: {include: /^$/}})\"})"
                "(defn a [p] (str p \"'s main\"))"]]
    (is (empty? (offences (read-forms good))) good)))

;; ---------------------------------------------------------------------------
;; What a record holds

(defn- hostile
  "Record `x` with `v` behind every string it holds but a time, which is read as one."
  [v x]
  (walk/postwalk (fn [y] (if (and (string? y) (not (re-find #"^\d{4}-\d\d-\d\d" y))) (str y v) y)) x))

(def ^:private a-gate
  {:ws-id "ws-1" :project "brian" :origin :notion :stage :triage :label "BR-7" :href nil
   :raised-by ["x"]
   :report {:format :markdown :kind :triage :at "2026-06-18T00:00:00Z" :title "Verdict" :markdown "bug" :seq 1}
   :actions [{:id :apply :label "Apply" :kind :resume :input "apply" :style :primary :ask-id "ask" :seq 1}
             {:id :reply :label "Reply" :kind :resume :style :default}]
   :session "auto"})

(def ^:private an-ask
  {:subject "s" :submit :answer
   :questions [{:question "q" :options [{:letter "A" :label "a" :summary "s" :consequence "c"}
                                        {:letter "B" :label "b" :summary "s" :consequence "c" :action :apply}]}
               {:question "r" :options [{:letter "A" :label "a" :summary "s" :consequence "c"}]}]})

(def ^:private a-ws
  {:ws-id "ws-1" :project "brian" :origin :notion :stage :in-progress :label "BR-7 · t" :tag "BR-7"
   :links [{:label "notion" :id "BR-7" :title "t" :url "https://x"}]
   :gate (assoc a-gate :ask an-ask) :selected-seq 1 :report (:report a-gate)
   :findings {:seq 3 :round 1 :items [{:id "f/1" :summary "s" :severity :blocker :area "a"}]}
   :entries [{:seq 1 :kind :report :at "2026-06-18T00:00:00Z" :format :markdown :title "t"}]
   :arc {:stages [{:stage :intent :state :done :entries 1 :visits 1 :last-seq 1 :seqs [1]}
                  {:stage :design :state :current :entries 1 :visits 1 :last-seq 2 :seqs [2]}]
         :excursions []}
   :environment {:name "auto"}
   :sessions [{:name "auto" :autonomy-level :interactive :parked? false :status :up :brakes nil}]})

(def ^:private a-row {:ws-id "w1" :origin :notion :stage :triage :label "BR-1" :needs-you true})

(defn- drawn
  "Every surface over records whose strings hold `v`, as [name, a function drawing it]."
  [v]
  (let [x      #(hostile v %)
        ctx    (x {:active :workstreams :title "t" :daemon {:state :up} :scope "brian" :projects ["brian" "nido"]
                   :tally {} :spend-ws "ws-1"})
        ws     (x a-ws)
        states {(x "auto") (x {:state :running :url "http://x" :warning "w"})}
        board  {:scope (x "brian") :kind :ask
                :selection {:project (:project ws) :ws-id (:ws-id ws) :ws ws :dev-states states}
                :gates [(x a-gate)]
                :groups [{:project (x "brian")
                          :grouped {:triage {:in-flight [(x a-row)] :queued []}
                                    :in-progress [(x (assoc a-row :ws-id "w3" :stage :in-progress))]
                                    :winding-down [(x (assoc a-row :ws-id "w4" :stage :done))]}}]}
        drains (mapv #(x @(resolve %)) ['nido.ui.catalog.scenes/chartered-drain 'nido.ui.catalog.scenes/draining-drain])
        router (host/router "/_chat")]
    (concat
     [["the shell" #(views/shell ctx [:p])]
      ["a slice" #(views/slice-page ctx :functionality)]
      ["Structure" #(views/structure-page ctx {:status :serving} "view=x")]
      ["Domain" #(views/domain-page ctx {:status :failed :error v} "view=x")]
      ["Presentation" #(views/presentation-page ctx {:src (str "/presentation/app/" (action/js-string v) "/")})]
      ["the top bar's counts" #(views/rail-status-fragment ctx)]
      ["Needs you" #(views/needs-page ctx board)]
      ["the board" #(views/workstreams-page ctx board)]
      ["a workstream's page" #(views/workstream-page ctx board)]
      ["a workstream paused" #(views/workstream-pane (assoc ws :pause {:note v}) states)]
      ["a workstream with a stage open"
       #(views/workstream-pane (assoc ws :open-stage :intent :open-rounds #{1} :history? true) states)]
      ["a workstream done" #(views/workstream-pane (assoc ws :stage :done :gate nil) {(x "auto") {:state :down}})]
      ["a workstream whose session failed" #(views/workstream-pane ws {(x "auto") {:state :failed :error-msg v}})]
      ["an act said" #(views/gate-action-confirm-fragment :apply (:project ws) (:ws-id ws) "ws-pane")]
      ["an act skipped" #(views/gate-action-skip-fragment v (:project ws) (:ws-id ws) "ws-pane" true)]
      ["a pickup" #(h/html (views/pickup-bar (:project ws)))]
      ["the fleet" #(h/html (views/fleet-card (x {:sessions 1 :in-use 1 :machine 2 :signals-ok? true
                                                  :candidates [{:project "brian" :session "a/b" :idle-ms 1 :error-msg "e"}]})
                                              (x "brian")))]
      ["the ops panel" #(views/ops-panel-fragment
                         {:halt nil :scope (x "brian")
                          :breakers [{:project (keyword (x "p")) :trigger (keyword (x "t"))
                                      :info {:tripped? true :disabled-by-user? true :note v}}]
                          :held [{:project (keyword (x "p")) :trigger (keyword (x "t")) :identity (x "a/b") :ref "r"}]
                          :triggers {(keyword (x "p")) [{:name (keyword (x "t")) :payload "{\"u\":\"{{event/a-b}}\"}"}]}})]
      ["the drains" #(views/drains-page ctx drains [(x {:ws-id "ws-1" :candidate "c" :project "brian"})])]
      ["the Establish tab"
       #(views/establish-page
         ctx [(x {:project "brian" :ws-id "ws-1" :candidate "c" :state :proposed
                  :pending {:seq 3 :proposal {:outcome :invalidated :counterexample "no"}}})])]
      ["the review queue"
       #(views/review-queue-page
         ctx [(x {:project :brian :stage :deciding :run-id "run-1" :counts {:undecided 1 :approved 0} :flags ["f"] :log []
                  :general [{:n "g1" :kind :schema :summary "s" :detail "d"}]
                  :tickets [{:br "BR-1" :title "t" :url "u" :priority "2" :items [{:n "1" :kind :brief :summary "s" :detail "d"}]}]})]
         #{})]
      ["the recovery page" #(views/recovery-page ctx {:feed {:from (x "p")}})]
      ["Spend" #(views/spend-page (assoc ctx :spend-query [[:days 1] [:ws (x "ws-1")]]) nil)]
      ["a question card" #(h/html (block/render ui-ask/card (:ws-id ws)
                                                {:project (:project ws) :ws-id (:ws-id ws) :ask (x an-ask)
                                                 :actions (x (:actions a-gate)) :session "s"}
                                                {} (fn [_ {:keys [project ws-id action]}]
                                                     (action/url ["workstreams" project ws-id "gate" action]))))]
      ["the chat panel"
       #(h/html (block/render panel/panel (x "c1")
                              {:transcript {:items [{:type :permission :id (x "i") :title v :status :pending
                                                     :options [{:id (x "o") :name v :kind :allow_once}]}]}
                               :open? true :chats [{:id (x "c1") :label v :role v :pinned? false :status nil :open? false}
                                                    {:id (x "c2") :label v :role v :pinned? true :status nil :open? true}]}
                              {} router))]]
     (for [d drains tab [:overview :coverage :recipe :activity]]
       [(str "a drain, " (name tab)) #(views/drain-page ctx d tab)]))))

(deftest no-records-value-is-code-on-any-surface
  (doseq [v hostiles
          [surface draw] (drawn v)]
    (testing surface
      (is (pos? (check! (draw))) "it writes expressions to be checked"))))

(deftest the-side-chat-states-a-project-as-data
  (doseq [v hostiles]
    (is (nil? (broken-by (#'side-chat/state-project-js v))))
    (is (nil? (broken-by (#'side-chat/restate-project-js v (str "/workstreams?sel=" v)))))))

;; ---------------------------------------------------------------------------
;; What a request names

(def ^:private parameters
  ["scope" "sel" "kind" "entry" "ask" "rounds" "stage" "history" "window" "days" "ws" "feed" "tab" "view"
   "block" "reread" "chat" "role" "f" "source" "app-domain"])

(def ^:private gets
  "The routes server.clj says it answers a GET at: each names itself above its branch, and the fixed ones
   are its case's keys."
  (delay (let [src (slurp "src/nido/ui/server.clj")]
           (distinct (concat (map second (re-seq #";; GET (/[^ ?\[{…]*)" src))
                             (map #(str "/" (str/join "/" (map second (re-seq #"\"([^\"]+)\"" (second %)))))
                                  (re-seq #"(?m)^      (\[(?:\"[^\"]+\" ?)+\])" src)))))))

(deftest no-requests-value-is-code-on-any-page
  (let [tmp (fs/create-temp-dir)]
    (try
      (with-redefs [core/nido-root (constantly (str tmp))
                    server/read-rail-daemon (constantly {:state :up})
                    presentation/target (constantly {:status :no-catalog :why "none"})
                    domain/ensure! (constantly {:status :unmodelled})
                    structure/ensure! (constantly {:status :unmodelled})]
        (cstate/ensure-dirs!)
        (ws/create! :nido {:external-refs []})
        (is (< 25 (count @gets)) "the routes were read")
        (doseq [v hostiles
                :let [part (str/replace (java.net.URLEncoder/encode ^String v "UTF-8") "+" "%20")
                      q    (str/join "&" (for [p parameters]
                                           (str p "=" (when (= "sel" p) "nido%3A") part)))
                      req  (fn [uri] {:request-method :get :uri uri :query-string q
                                      :headers {"cookie" (str "nido-focus=" part)
                                                "referer" (str "http://localhost/workstreams?" q)}})]
                route @gets
                uri (distinct [(str/replace route #":[a-z-]+" part)
                               (str/replace route #":[a-z-]+" #(if (= ":project" %) "nido" part))])
                :when (not (str/starts-with? uri "/_live"))]
          (testing uri
            ;; a project nido does not hold has no pane to draw, and says so by throwing
            (let [{:keys [body]} (try (server/handle-request (req uri)) (catch NullPointerException _ nil))]
              (when (string? body) (check! body)))))
        (testing "the board and Needs you hold expressions there"
          (is (pos? (check! (:body (server/handle-request
                                    {:request-method :get :uri "/workstreams"
                                     :query-string "sel=nido:x%27)%20%7C%7C%20pwned(1)%20%7C%7C%20(%27"})))))))
      (finally (fs/delete-tree tmp)))))

(deftest a-name-in-an-address-is-read-only-where-it-has-the-form-of-one
  (let [seen (atom [])
        note (fn [& xs] (swap! seen conj xs) nil)]
    (with-redefs [work/workstream note work/drain note work/pause! note work/resume! note
                  work/bring-down! note work/pickup! note work/drain-act! note work/establish-act! note
                  dev/dev-action! note dev/stop-session! note
                  control/fire! note control/fire-held! note control/clear-breaker! note
                  structure/forward note domain/forward note presentation/forward note]
      (doseq [bad ["..", ".", "-x", "a%2Fb", "a'b", "a%00", "%2e%2e"]
              [method path] (concat
                             (for [p ["/_fragment/workstream/%s/ws-1" "/_fragment/workstream/nido/%s"
                                      "/_fragment/workstream-page/%s/ws-1" "/_fragment/workstream-page/nido/%s"
                                      "/_fragment/drain/%s/ws-1" "/_fragment/drain/nido/%s"
                                      "/structure/drains/%s/ws-1" "/structure/drains/nido/%s"
                                      "/workstreams/%s/ws-1" "/workstreams/nido/%s"
                                      "/gate/%s/ws-1" "/gate/nido/%s"
                                      "/structure/explorer/%s/x" "/domain/explorer/%s/x" "/presentation/app/%s/x"]]
                               [:get p])
                             (for [p ["/workstreams/%s/ws-1/gate/apply" "/workstreams/nido/%s/pause"
                                      "/workstreams/%s/ws-1/winddown" "/workstreams/%s/ws-1/sessions/s/dev/stop"
                                      "/workstreams/pickup/%s" "/drains/%s/ws-1/land" "/drains/nido/%s/census"
                                      "/establish/%s/ws-1/confirm/1" "/ops/fleet/%s/s/down" "/ops/fire/%s/t"
                                      "/ops/breakers/%s/t/clear" "/ops/held/%s/t/i/fire"
                                      "/operations/review-queue/%s/run" "/presentation/app/%s/x"]]
                               [:post p]))
              :let [uri (format path bad)]]
        (testing (str method " " uri)
          (is (= 404 (:status (server/handle-request {:request-method method :uri uri :headers {}}))))))
      (is (= [] @seen) "nothing was looked up by one"))))
