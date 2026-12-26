(ns nido.ui.catalog.chat-test
  (:require [babashka.fs :as fs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [cheshire.core]
            [nido.coordinator.control :as control]
            [nido.session.change :as change]
            [nido.session.chat :as chat]
            [nido.session.preview :as preview]
            [nido.ui.catalog.chat :as catalog-chat]
            [nido.ui.chat-change :as chat-change]
            [nido.ui.chat-host :as host]
            [nido.ui.components.chat :as panel]
            [org.httpkit.server :as http]))

(use-fixtures :each
  ;; the design session these tests stand in for has no worktree here; whether one is there is
  ;; nido.session.preview-test's
  (fn [t] (with-redefs [preview/unless-destroyed (fn [_ _ f] (f))] (t))))

(def ^:private design-key ["nido" "catalog-design"])
(defn- desk [] @#'catalog-chat/desk)
(defn- publishing [] (get @@#'chat-change/publishing design-key {}))
(defn- set-publishing! [v] (swap! @#'chat-change/publishing assoc design-key v))
(defn- turn-ended! [] ((:on-turn-end @#'catalog-chat/design-chat) nil))

(defn- changed-events [old new] (host/changed-events @#'catalog-chat/view old new))

(deftest a-stream-patches-only-what-changed
  (let [t0 {:items [{:id "i0" :kind :user :text "hi"}] :busy? true :started-at 1000}
        t1 (update t0 :items conj {:id "i1" :kind :agent :text "wor" :streaming? true})
        t2 (assoc-in t1 [:items 1 :text] "working")
        t3 (-> t2 (assoc :busy? false) (dissoc :started-at)
               (assoc-in [:items 1] {:id "i1" :kind :agent :text "working"}))]
    (testing "a new item is appended to the log, and the status row says what the agent now does"
      (let [[e status & more] (changed-events t0 t1)]
        (is (nil? more))
        (is (str/includes? e "data: mode append"))
        (is (str/includes? e "data: selector #chat\\:catalog-chat\\:log"))
        (is (str/includes? e "chat:catalog-chat:item-i1"))
        (is (str/includes? status "chat:catalog-chat:status"))
        (is (str/includes? status "Writing"))))
    (testing "a changed item is morphed in place by its id, and an unchanged status is not resent"
      (let [[e & more] (changed-events t1 t2)]
        (is (nil? more))
        (is (not (str/includes? e "mode append")))
        (is (str/includes? e "working"))))
    (testing "a turn ending empties the status row and clears the busy signal"
      (let [events (changed-events t2 t3)]
        (is (= 3 (count events)))
        (is (some #(str/includes? % "chat:catalog-chat:status") events))
        (is (some #(and (str/includes? % "datastar-patch-signals")
                        (str/includes? % "{\"chat\":{\"catalog_2dchat\":{\"busy\":false}}}"))
                  events))))
    (is (empty? (changed-events t3 t3)))))

(defn- chrome [] {:needs-count 0 :daemon {:state :up} :scope "nido" :projects ["nido"]})

(deftest the-frame-is-the-scene-page-alone-and-the-chat-page-wraps-it
  (with-redefs [chat/started? (constantly false)
                change/pending (constantly nil)]
    (is (not (str/includes? (catalog-chat/page "embed=1" #(throw (ex-info "the frame renders no chrome" {}))) "id=\"catc-frame\"")))
    (let [page (catalog-chat/page nil chrome)]
      (is (str/includes? page "id=\"catc-frame\""))
      (is (str/includes? page "src=\"/_catalog?embed=1\"") "with no design session the frame is this dashboard's own page")
      (is (str/includes? page "class=\"topbar\"") "the page around the frame sits in the dashboard's chrome")
      (is (str/includes? page "class=\"content bleed\"") "and fills its content area"))))

(deftest the-chat-starts-closed-and-opens-from-the-url
  (with-redefs [chat/started? (constantly false)
                change/pending (constantly nil)]
    (let [closed (catalog-chat/page nil chrome)
          open   (catalog-chat/page "chat=1" chrome)]
      (is (str/includes? closed "&quot;open&quot;:false"))
      (is (not (str/includes? closed "class=\"chat-side open\"")))
      (is (str/includes? closed "id=\"chat:catalog-chat:toggle\"") "one toggle opens the chat")
      (is (str/includes? closed "aria-expanded=\"false\""))
      (is (not (str/includes? closed "catc-close")) "and nothing else closes it")
      (is (str/includes? open "aria-expanded=\"true\""))
      (is (str/includes? open "&quot;open&quot;:true"))
      (is (str/includes? open "class=\"chat-side open\"")))))

(deftest picks-become-chips-and-a-chip-removes-its-pick
  (let [picks [{"block" "position-chip" "scene" "every position" "path" "div.scene-rail:0 > span:3"
                "text" "yours" "html" "<span>yours</span>"}
               {"block" "chat-panel" "scene" "empty" "path" "section.chat:0" "text" "" "html" "<section>"}]
        body  (fn [ps] (java.io.ByteArrayInputStream.
                        (.getBytes (cheshire.core/generate-string
                                    {"chat" {"catalog_2dchat" {"picks" (cheshire.core/generate-string ps)}}})
                                   "UTF-8")))
        posted (catalog-chat/handle! {:request-method :post :uri "/_catalog/chat/picks"
                                      :body (body picks)})]
    (is (= 200 (:status posted)))
    (is (str/includes? (:body posted) "chat:catalog-chat:picks"))
    (is (str/includes? (:body posted) "chat-pick-l\">span<")
        "a chip names the element by tag alone; the path is the agent's")
    (is (str/includes? (:body posted) "title=\"position-chip · every position · span\"")
        "where the element sits is on hover")
    (is (str/includes? (:body posted) "/_catalog/chat/unpick/1"))
    (let [removed (catalog-chat/handle! {:request-method :post :uri "/_catalog/chat/unpick/0"
                                         :body (body picks)})]
      (is (= 200 (:status removed)))
      (is (not (str/includes? (:body removed) "position-chip · every position")))
      (is (str/includes? (:body removed) "chat-panel · empty")))))

(deftest a-picks-body-the-decoder-refuses-changes-no-pick
  (doseq [uri ["/_catalog/chat/picks" "/_catalog/chat/unpick/0"]]
    (let [r (catalog-chat/handle! {:request-method :post :uri uri
                                   :body (java.io.ByteArrayInputStream. (.getBytes "not json" "UTF-8"))})]
      (is (not (str/includes? (str (:body r)) "picks")) (str uri " patches neither the picks nor their chips")))))

(defn- with-open-panel [f]
  (let [sent (atom [])
        streams (:streams @#'catalog-chat/chat-host)
        ch (Object.)]
    ;; A stream that has opened: it was sent its log.
    (swap! streams assoc ch {:sent {:items []}})
    (try
      (with-redefs [http/send! (fn [_ e _] (swap! sent conj e))]
        (f sent))
      (finally (swap! streams dissoc ch)))))

(deftest a-finished-turn-reloads-every-open-frame-from-the-preview
  (with-open-panel
    (fn [sent]
      (with-redefs [preview/refresh! (constantly nil)
                    chat/started?    (constantly true)
                    change/pending   (constantly nil)]
        (turn-ended!))
      (is (= 2 (count @sent)))
      (is (re-find #"\"/_guest/[0-9a-f]{40}/_catalog/preview/_catalog\?embed=1#\d+\"" (first @sent)) "at the preview's guest address")
      (is (str/includes? (first @sent) "datastar-patch-signals"))
      (is (str/includes? (first @sent) "catcFrame"))
      (is (not (str/includes? (first @sent) "localhost")) "the frame reloads from the dashboard's own origin")
      (is (str/includes? (second @sent) "chat-change:catalog-chat:root") "the change bar follows the turn"))))

(deftest a-frame-open-before-a-reload-is-still-refreshed-after-it
  ;; `require :reload` rebuilds the host; a page whose stream opened before it must still be
  ;; reached by the next finished turn, or it stops refreshing until it reconnects.
  (with-open-panel
    (fn [sent]
      (require 'nido.ui.catalog.chat :reload)
      (with-redefs [preview/refresh! (constantly nil)
                    change/pending   (constantly nil)]
        (turn-ended!))
      (is (some #(str/includes? % "catcFrame") @sent) "the frame opened before the reload is reloaded"))))

(deftest a-refused-sync-is-said-in-the-conversation-and-the-frame-stays
  (let [noted (atom nil)]
    (with-open-panel
      (fn [sent]
        (with-redefs [preview/refresh! (fn [& _] (throw (ex-info "the working copies conflict" {})))
                      change/pending   (constantly nil)
                      chat/started?    (constantly true)
                      chat/note-error! (fn [c text] (reset! noted [(:session c) text]))]
          (turn-ended!))
        (is (re-find #"_catalog/preview/_catalog\?embed=1#\d" (str (first @sent)))
            "the frame asks again, and is told how the preview stands: what it showed is gone")
        (is (= "catalog-design" (first @noted)) "the note goes to the catalog's conversation")
        (is (str/includes? (second @noted) "the working copies conflict"))))))

(deftest the-frame-shows-the-dashboards-own-scenes-until-there-is-a-conversation-and-then-its-preview
  (let [src (fn [] (second (re-find #"<iframe[^>]*src=\"([^\"]*)\"" (catalog-chat/page nil (constantly {})))))]
    (with-redefs [chat/started? (constantly false)]
      (is (= "/_catalog?embed=1" (src))))
    (with-redefs [chat/started? (constantly true)]
      (is (re-matches #"/_guest/[0-9a-f]{40}/_catalog/preview/_catalog\?embed=1" (src)) "whether one answers or not")
      (with-redefs [preview/previewing? (constantly true)]
        (is (= "/_catalog?embed=1" (src)) "a preview shows no preview of its own")))))

(deftest the-previews-prefix-alone-is-passed-on-to-it
  (let [forwarded (atom [])]
    (with-redefs [chat/started? (constantly true)
                  preview/forward! (fn [_ _ req] (swap! forwarded conj [(:request-method req) (:uri req) (:query-string req)])
                                     {:status 200 :asked "http://p:1/" :headers {} :body "preview"})]
      (doseq [[method uri] [[:get "/_catalog/preview/_catalog"] [:post "/_catalog/preview/_catalog/nowhere/x"] [:get "/_catalog/preview/_wire/datastar.js"]]
              :let [r (catalog-chat/preview-forward {:request-method method :uri uri :query-string "embed=1"} "nido")]]
        (is (= "preview" (:body r)))
        (is (str/starts-with? (str (get-in r [:headers "Content-Security-Policy"])) "sandbox ") "a page of no origin"))
      (is (= [[:get "/_catalog" "embed=1"] [:post "/_catalog/nowhere/x" "embed=1"] [:get "/_wire/datastar.js" "embed=1"]] @forwarded))
      (doseq [[method uri] [[:get "/_catalog"] [:post "/_catalog/nowhere/x"] [:get "/_catalog/preview"] [:get "/_catalog/previews/x"]
                            [:post "/_catalog/chat/preview"] [:delete "/_catalog/preview/x"]
                            ;; the preview is a whole dashboard, and the rest of it is not its frame's
                            [:get "/_catalog/preview/"] [:get "/_catalog/preview/workstreams"] [:post "/_catalog/preview/ops/halt"]
                            [:post "/_catalog/preview/_catalog"] [:get "/_catalog/preview/_catalog/nowhere/x"]
                            [:post "/_catalog/preview/_catalog/nowherex"] [:post "/_catalog/preview/_catalog/nowhere/../../ops/halt"]
                            [:post "/_catalog/preview/_catalog/nowhere/%2e%2e/%2E./ops/halt"]]]
        (is (nil? (catalog-chat/preview-forward {:request-method method :uri uri :query-string "embed=1"} "nido")) uri))
      (is (nil? (catalog-chat/handle! {:request-method :get :uri "/_catalog" :query-string "embed=1"})) "the own scene page stays the dashboard's")
      (is (nil? (catalog-chat/preview-forward {:request-method :get :uri "/_catalog/preview/_catalog" :query-string "chat=1"} "nido")))
      (is (= 3 (count @forwarded))))))

(defn- signal-of
  "What the events `events` set the signal `k` to, or nil."
  [k events]
  (some #(second (re-find (re-pattern (str "\"" k "\":\"?([^\",}]*)")) (str %))) events))

(deftest a-page-that-listens-again-is-told-where-its-frame-is-now
  ;; a tab's stream closes while it is hidden: it may have been away when the conversation began or was
  ;; started over. However the preview stands, the place is the same, so no telling can come too late.
  (let [opening (:opening @#'catalog-chat/chat-host)
        told    (fn [started? status]
                  (with-redefs [chat/started? (constantly started?) preview/standing (constantly {:status status})
                                nido.ui.chat-change/rejoin! (constantly nil) change/pending (constantly nil)]
                    (signal-of "catcFrame" (vec (opening)))))]
    (is (= "/_catalog?embed=1#here" (told false :stopped)))
    (doseq [status [:serving :starting :waiting :failed :ended :stopped]]
      (is (re-matches #"/_guest/[0-9a-f]{40}/_catalog/preview/_catalog\?embed=1#here" (told true status)) status))))

(deftest a-frame-whose-preview-does-not-answer-is-told-how-it-stands-as-it-asks
  (with-open-panel
    (fn [sent]
      (let [stands (atom nil) busy? (atom false) answer (atom {:status 503 :headers {} :body "none"})
            ask    (fn [method uri] (catalog-chat/preview-forward {:request-method method :uri (str "/_catalog/preview" uri) :query-string "embed=1"} "docker exec nido-c-cli nido"))
            reads  (fn [standing turn?] (reset! stands standing) (reset! busy? turn?) (ask :get "/_catalog"))]
        (with-redefs [chat/started? (constantly true) chat/transcript (fn [_] {:items [] :busy? @busy?})
                      preview/standing (fn [& _] @stands) preview/forward! (fn [& _] @answer)]
          (doseq [[standing turn? text] [[{:status :stopped} true "The preview starts when the agent&apos;s turn ends."]
                                         [{:status :ended :why "No preview starts: session x has no worktree."} true "The preview starts when the agent&apos;s turn ends."]
                                         [{:status :ended :why "Session x is being destroyed."} false "Session x is being destroyed."]
                                         [{:status :ended :why "Session x is down." :run "session:up :project nido x"} false
                                          "Session x is down. To bring it up, on the machine the clutch runs on, run <code>docker exec nido-c-cli nido session:up :project nido x</code>"]
                                         [{:status :stopped} false "is not running"]
                                         [{:status :starting} false "Starting the preview"]
                                         [{:status :waiting} false "waits for memory"]
                                         [{:status :failed :why "load error"} false "load error"]
                                         [{:status :serving} false "did not answer"]]
                  :let [r (reads standing turn?)]]
            (is (str/includes? (str (:body r)) text) (pr-str standing turn?))
            (is (str/includes? (str (:body r)) "http-equiv=\"refresh\"") "and it asks again by itself")
            (is (str/starts-with? (str (get-in r [:headers "Content-Security-Policy"])) "sandbox ")))
          (doseq [[method uri] [[:post "/_catalog/nowhere/x"] [:get "/_wire/datastar.js"]]]
            (is (= "none" (:body (ask method uri))) "a page is no answer to these"))
          (reset! answer {:status 503 :headers {} :body "the app's own" :asked "http://127.0.0.1:1/_catalog"})
          (is (= "the app's own" (:body (reads {:status :serving} false))) "what a preview answers itself is left"))
        (is (= [] @sent) "nothing is pushed to any page")))))

(deftest a-page-asks-for-the-preview-whenever-its-frame-has-loaded
  (let [page (catalog-chat/page nil (constantly {}))]
    (is (re-find #"<span[^>]*data-on:nidoframe__window=\"@post\(&apos;/_catalog/chat/preview&apos;\)\"" page))
    (is (str/includes? page "frame.addEventListener('load', function(){ window.dispatchEvent(new Event('nidoframe'))")))
  (let [started (atom 0) notes (atom [])
        ask (fn [begun? status busy? ensure!]
              (reset! started 0) (reset! notes [])
              (with-redefs [chat/started? (constantly begun?) chat/transcript (constantly {:items [] :busy? busy?})
                            chat/note-error! (fn [_ t] (swap! notes conj t))
                            preview/standing (constantly {:status status}) preview/ensure! (fn [& _] (swap! started inc) (ensure!))]
                (is (= 204 (:status (catalog-chat/handle! {:request-method :post :uri "/_catalog/chat/preview"})))))
              @started)]
    (is (= 0 (ask false :stopped false (constantly true))) "none before there is a conversation")
    (is (= 1 (ask true :stopped false (constantly true))))
    (is (= 0 (ask true :stopped true (constantly true))) "a turn's end starts it")
    (doseq [status [:serving :starting :waiting :failed :ended]]
      (is (= 0 (ask true status false (constantly true))) status))
    (is (= 1 (ask true :stopped false #(throw (ex-info "load error" {})))))
    (is (= ["The preview did not start: load error"] @notes))))

(defn- settle-publish []
  (let [deadline (+ (System/currentTimeMillis) 5000)]
    (while (and (:running? (publishing)) (< (System/currentTimeMillis) deadline))
      (Thread/sleep 10))))

(defn- publish-req [rev]
  {:request-method :post :uri "/_catalog/chat/publish" :query-string (str "rev=" rev)})

(def ^:private kept-output
  ;; The design session's newest kept output, as the stubbed publish! last wrote it.
  (atom nil))

(defn- landing!
  "A stub publish! that prints `lines` through on-line, keeps them as its output with the exit line,
   and answers as session-change's does."
  [lines exit]
  (fn [_ _ _ on-line]
    (doseq [l lines] (on-line l))
    (let [f (str (fs/create-temp-file {:prefix "publish-" :suffix ".log"}))]
      (spit f (str (str/join "\n" (conj (vec lines) (str "publish exited · " exit))) "\n"))
      (reset! kept-output f)
      {:exit exit :log f})))

(defmacro ^:private with-catalog
  "A quiet catalog: no turn running, the worktree already on main, no output kept but what a stubbed
   publish! keeps, notes collected in `notes` — and read back as the conversation's transcript."
  [[notes] & body]
  `(let [~notes (atom [])]
     (set-publishing! {})
     (reset! kept-output nil)
     (swap! @#'chat-change/noted-conflicts dissoc design-key)
     (with-redefs [chat/transcript   (fn [_#] {:items (mapv (fn [t#] {:kind :note :text t#}) @~notes) :busy? false})
                   change/latest-output (fn [& _#] @kept-output)
                   chat/note!        (fn [_# text#] (swap! ~notes conj text#))
                   change/pending    (constantly nil)
                   change/landing    (constantly nil)
                   change/onto-main! (constantly [])
                   preview/refresh!  (constantly nil)]
       ~@body)))

(deftest publish-lands-the-revision-it-was-shown-and-says-how-it-ended
  (with-open-panel
    (fn [sent]
      (with-catalog [notes]
        (let [landed-rev (atom nil)]
          (with-redefs [change/seal!    (fn [_ _ rev] (when (= "abc1" rev) "s1"))
                        change/publish! (let [land (landing! ["land · fetching origin" "land · running bb nido:test at abc"
                                                              "Ran 12 tests" "land pushed · 0123456789ab"
                                                              "land ok · 0123456789ab is on origin's main"]
                                                             0)]
                                          (fn [p s rev on-line]
                                            (reset! landed-rev rev)
                                            (land p s rev on-line)))]
            (is (= 204 (:status (catalog-chat/handle! (publish-req "abc1")))))
            (settle-publish))
          (is (= "s1" @landed-rev) "the verb is told the sealed revision")
          (is (= {} (publishing)) "back on main, the seal is forgotten")
          (is (= "0123456789ab" (get-in (chat-change/bar (desk)) [:publishing :outcome :pushed])))
          (is (some #(str/includes? % "running bb nido:test") @sent) "each step reaches the bar as it starts")
          (is (= 1 (count @notes)))
          (is (str/starts-with? (first @notes) "Published to main as 0123456789ab."))
          (is (str/includes? (first @notes) @kept-output)))))))

(deftest a-change-that-moved-since-the-bar-showed-it-is-not-sealed
  (with-open-panel
    (fn [_]
      (with-catalog [_]
        (let [published (atom 0)]
          (with-redefs [change/seal!    (constantly nil)
                        change/publish! (fn [& _] (swap! published inc) {:exit 0 :log "/nowhere.log"})]
            (catalog-chat/handle! (publish-req "dead"))
            (settle-publish))
          (is (zero? @published))
          (is (not (:running? (publishing))))
          (testing "a press that names no revision publishes nothing"
            (with-redefs [change/seal! (fn [& _] (swap! published inc) "s")]
              (catalog-chat/handle! {:request-method :post :uri "/_catalog/chat/publish"})
              (settle-publish))
            (is (zero? @published))))))))

(deftest a-message-is-accepted-while-the-change-lands
  (with-open-panel
    (fn [_]
      (with-catalog [_]
        (let [lock     (#'chat-change/lock-of (desk))
              accepted (atom [])
              guard    (:guard @#'catalog-chat/chat-host)]
          (with-redefs [change/seal!    (constantly "s1")
                        change/publish! (fn [p s r on-line]
                                          (swap! accepted conj [:before-load (.tryAcquire lock)])
                                          (on-line "land · fetching origin")
                                          (swap! accepted conj [:after-load (guard (constantly :sent))])
                                          ((landing! ["land pushed · abc"] 0) p s r on-line))]
            (catalog-chat/handle! (publish-req "abc1"))
            (settle-publish))
          (is (= [[:before-load false] [:after-load :sent]] @accepted)
              "a send waits only while the verb loads its code from the sealed tree"))))))

(deftest a-refused-publish-names-why-and-keeps-every-edit
  (with-open-panel
    (fn [_]
      (with-catalog [notes]
        (with-redefs [change/seal!    (constantly "s1")
                      change/publish! (landing! ["land · fetching origin"
                                                 "land REFUSED · bb nido:test is red at the tip"
                                                 "" "How to clear it:"
                                                 "  fix what it reports; a red landing is a red main for everyone"]
                                                1)]
          (catalog-chat/handle! (publish-req "abc1"))
          (settle-publish))
        (is (= [["land REFUSED · bb nido:test is red at the tip" "" "How to clear it:"
                 "  fix what it reports; a red landing is a red main for everyone"]]
               (get-in (chat-change/bar (desk)) [:publishing :outcome :blocks])))
        (is (= 1 (count @notes)))
        (is (str/includes? (first @notes) "land REFUSED · bb nido:test is red at the tip\n\nHow to clear it:\n  fix what it reports"))
        (is (str/includes? (first @notes) @kept-output))
        (is (str/includes? (first @notes) "Nothing was pushed"))
        (is (str/includes? (first @notes) "the ones made since Publish included"))))))

(deftest a-push-origin-took-is-a-landing-whatever-failed-after-it
  (with-open-panel
    (fn [_]
      (with-catalog [notes]
        (with-redefs [change/seal!    (constantly "s1")
                      change/publish! (landing! ["land pushed · 0123456789ab"
                                                 "land:record REFUSED · the design no longer stands"]
                                                1)]
          (catalog-chat/handle! (publish-req "abc1"))
          (settle-publish))
        (is (= "0123456789ab" (get-in (chat-change/bar (desk)) [:publishing :outcome :pushed])))
        (is (str/includes? (first @notes) @kept-output))
        (is (str/includes? (first @notes) "Published to main as 0123456789ab."))
        (is (str/includes? (first @notes) "the design no longer stands"))))))

(deftest the-bar-shows-the-sealed-arc-until-the-worktree-rejoins
  (with-catalog [_]
    (with-redefs [change/landing          (fn [_ _ sealed] {:description (str "landing " sealed) :files []})
                  control/latest-landing  (constantly nil)]
      (doseq [p [{:running? true :step "pushing main" :sealed "s1"} {:sealed "s1"}]]
        (set-publishing! p)
        (is (= {:description "landing s1" :files []} (:landing (:publishing (chat-change/bar (desk))))) (pr-str p)))
      (set-publishing! {})
      (is (nil? (:landing (:publishing (chat-change/bar (desk))))) "back on main, nothing is shown as landing"))))

(deftest a-rejoin-waits-for-the-turn-and-says-its-conflicts-once
  (with-open-panel
    (fn [_]
      (with-catalog [notes]
        (let [rebased (atom 0)]
          (with-redefs [change/onto-main! (fn [& _] (swap! rebased inc) ["a.clj"])]
            (testing "not while a turn runs"
              (with-redefs [chat/transcript (constantly {:items [] :busy? true})]
                (chat-change/rejoin! (desk)))
              (is (zero? @rebased)))
            (testing "not while a publish runs"
              (set-publishing! (assoc (publishing) :running? true))
              (chat-change/rejoin! (desk))
              (set-publishing! (dissoc (publishing) :running?))
              (is (zero? @rebased)))
            (set-publishing! (assoc (publishing) :sealed "s1"))
            (turn-ended!)
            (turn-ended!)
            (is (= 2 @rebased) "every turn's end asks")
            (is (nil? (:sealed (publishing))))
            (is (= 1 (count @notes)) "the same conflicts are said once")
            (is (str/includes? (first @notes) "a.clj"))))))))

(deftest a-rejoin-that-finds-the-worktree-held-is-made-when-it-is-released
  (with-open-panel
    (fn [_]
      (with-catalog [_]
        (let [rebased (atom 0)]
          (with-redefs [change/onto-main! (fn [& _] (swap! rebased inc) [])]
            ;; A send holds the worktree while a turn ends, then starts no turn of its own.
            (chat-change/guard
             (desk)
             (fn []
               (turn-ended!)
               (is (zero? @rebased) "not while the send holds the worktree")))
            (is (= 1 @rebased) "the turn's rejoin is made once the send releases it")))))))

(deftest nothing-is-published-or-thrown-away-while-a-turn-runs
  (let [touched (atom [])]
    (set-publishing! {})
    (with-redefs [chat/transcript (constantly {:items [] :busy? true})
                  change/seal!    (fn [& _] (swap! touched conj :seal) "s")
                  change/publish! (fn [& _] (swap! touched conj :publish) {:exit 0 :log "/nowhere.log"})
                  change/revert!  (fn [& _] (swap! touched conj :revert))]
      (catalog-chat/handle! (publish-req "abc1"))
      (catalog-chat/handle! {:request-method :post :uri "/_catalog/chat/revert"}))
    (is (empty? @touched))))

(deftest cancel-throws-the-change-away-and-notes-it
  (let [notes (atom []) reverted (atom 0)]
    (with-open-panel
      (fn [_]
        (set-publishing! {})
        (with-redefs [chat/transcript  (constantly {:items [] :busy? false})
                      chat/note!       (fn [_ text] (swap! notes conj text))
                      change/pending   (constantly nil)
                      preview/refresh! (constantly nil)
                      change/revert!   (fn [& _] (swap! reverted inc))]
          (catalog-chat/handle! {:request-method :post :uri "/_catalog/chat/revert"}))))
    (is (= 1 @reverted))
    (is (= {:reverted? true} (publishing)))
    (is (= 1 (count @notes)))
    (set-publishing! {})))

(deftest a-conversation-started-over-redraws-the-whole-log
  (let [t0 {:items [{:id "i0" :kind :user :text "hi"} {:id "i1" :kind :agent :text "done"}] :busy? false}
        es (changed-events t0 {:items [] :busy? false})]
    (is (= 3 (count es)) "the log, the status row and the busy signal")
    (is (str/includes? (first es) "id=\"chat:catalog-chat:log\""))
    (is (not (str/includes? (first es) "chat:catalog-chat:item-i0")) "no earlier item is left on the page")
    (is (not (str/includes? (first es) "mode append")))))

(deftest a-reset-is-the-hosts-to-answer
  (let [reset (atom 0)]
    (with-redefs [chat/reset! (fn [_] (swap! reset inc) true)]
      (is (= 204 (:status (catalog-chat/handle! {:request-method :post :uri "/_catalog/chat/reset"}))))
      (is (= 1 @reset))))
  (testing "a conversation started over has no preview, so every open frame goes back to the dashboard's own scenes"
    (with-open-panel
      (fn [sent]
        (with-redefs [chat/reset! (constantly true) chat/started? (constantly false) preview/stop! (constantly nil)]
          (catalog-chat/handle! {:request-method :post :uri "/_catalog/chat/reset"}))
        (is (some #(re-find #"\{\"catcFrame\":\"/_catalog\?embed=1#" %) @sent))))))
