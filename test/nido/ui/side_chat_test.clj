(ns nido.ui.side-chat-test
  (:require [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]
            [hiccup2.core :as h]
            [nido.coordinator.work :as work]
            [nido.coordinator.work.core :as wcore]
            [nido.libraries.ui.names :as names]
            [nido.platform.clutch :as clutch]
            [nido.platform.core :as core]
            [nido.platform.project :as project]
            [nido.session.change :as change]
            [nido.session.chat :as chat]
            [nido.session.lifecycle :as lifecycle]
            [nido.session.snapshot :as snapshot]
            [nido.test.fake-core :as fake-core]
            [nido.ui.chat-host :as host]
            [nido.ui.server :as server]
            [nido.ui.side-chat :as side-chat]
            [nido.ui.views :as views]))

;; Every test gets a store of its own, workstreams the work plane knows, conversations that
;; start nothing, and a dashboard serving the legacy home, which lands nido — so the UI specialist
;; is offered unless a test says otherwise.
(defn- signals-of
  "The name one chat panel instance's signals are posted under, as the library derives it."
  [instance]
  (second (names/signal-root :chat instance)))

(def ^:private sent (atom []))

(use-fixtures :each
  (fn [t]
    (let [home (str (fs/create-temp-dir {:prefix "side-chat-test"}))]
      (reset! sent [])
      (try
        (with-redefs [core/nido-root    (constantly home)
                      clutch/current    (constantly [:legacy home])
                      chat/started?     (constantly false)
                      chat/transcript   (fn [c] {:items [] :busy? false :chat (:name c)})
                      chat/subscribe!   (fn [& _] (fn []))
                      chat/send!        (fn [c words refs images]
                                          (swap! sent conj {:chat (:name c) :words words :refs refs :images images})
                                          true)
                      work/workstream   (fn [p w _] {:project p :ws-id w :label (str "Workstream " w)
                                                     :stage :design})]
          (t))
        (finally (fs/delete-tree home))))))

(defn- at [path] {"referer" (str "http://localhost:8800" path)})

(defn- post!
  ([uri path] (post! uri path nil))
  ([uri path body]
   (side-chat/handle! {:request-method :post :uri uri :headers (at path)
                       :body (when body (java.io.ByteArrayInputStream. (.getBytes ^String body)))})))

(defn- page-panel
  "The panel the page at `path` draws, as markup."
  [path]
  (let [[uri q] (str/split path #"\?" 2)]
    (str (h/html (side-chat/panel {:uri uri :query-string q :headers {}} true)))))

(defn- chats-shown
  "The ids of the chats the page at `path` shows, in order."
  [path]
  (map second (re-seq #"data-chat=\"([^\"]+)\"" (page-panel path))))

(defn- new-chat!
  "Start a chat from the page at `path`; its id."
  [path]
  (let [before (set (chats-shown path))]
    (post! "/_chat/new" path)
    (first (remove before (chats-shown path)))))

(defn- say!
  "Send `words` from chat `id`, from the page at `path`."
  [id path words]
  (post! (str "/_chat/c/" id "/send") path
         (json/generate-string {"chat" {(signals-of (str "chat-" id)) {"text" words}}})))

(defn- log-of [id] (#'side-chat/read-log id))

(deftest the-cookie-says-whether-the-next-page-opens-the-chat
  (is (side-chat/open? {:headers {"cookie" "nidoChat=1"}}))
  (is (side-chat/open? {:headers {"cookie" "a=b; nidoChat=1; c=d"}}))
  (is (not (side-chat/open? {:headers {"cookie" "nidoChat=0"}})))
  (is (not (side-chat/open? {:headers {"cookie" "xnidoChat=1"}})) "another cookie's name is not ours")
  (is (not (side-chat/open? {:headers {}})) "no cookie: closed"))

(deftest a-chat-stays-at-the-workstream-it-was-started-on
  (let [id (new-chat! "/workstreams/nido/ws-1")]
    (is id)
    (is (= [{:event :started :anchor {:project "nido" :ws-id "ws-1"} :role :operator}]
           (map #(dissoc % :at) (log-of id))))
    (testing "it is shown wherever that workstream is open, whatever entry or page shows it"
      (is (= [id] (chats-shown "/workstreams/nido/ws-1")))
      (is (= [id] (chats-shown "/workstreams/nido/ws-1?entry=4")))
      (is (= [id] (chats-shown "/workstreams?sel=nido:ws-1")))
      (is (= [id] (chats-shown "/?sel=nido:ws-1"))))
    (testing "and nowhere else"
      (is (empty? (chats-shown "/workstreams/nido/ws-2")))
      (is (empty? (chats-shown "/workstreams")))
      (is (empty? (chats-shown "/operations"))))))

(deftest a-chat-on-a-page-with-no-workstream-is-pinned-to-its-path
  (let [id (new-chat! "/operations/recovery?scope=nido")]
    (is (= {:path "/operations/recovery"} (:anchor (first (log-of id)))))
    (is (= [id] (chats-shown "/operations/recovery")))
    (is (empty? (chats-shown "/operations")))))

(deftest an-unlinked-chat-follows-the-person-until-it-is-pinned-again
  (let [id (new-chat! "/workstreams/nido/ws-1")]
    (post! (str "/_chat/unlink/" id) "/workstreams/nido/ws-1")
    (testing "unlinked, it is shown on every page"
      (is (= [id] (chats-shown "/workstreams/nido/ws-2")))
      (is (= [id] (chats-shown "/operations"))))
    (testing "a message from it names the place it was sent from, and that it follows"
      (say! id "/operations" "what broke?")
      (let [{:keys [chat refs]} (last @sent)]
        (is (= id chat))
        (is (= ["page · Operations" "chat · follows the person"] (map :label refs)))))
    (testing "pinned again from another page, it is that page's chat and no other's"
      (post! (str "/_chat/pin/" id) "/workstreams?sel=nido:ws-2")
      (is (= [id] (chats-shown "/workstreams/nido/ws-2")))
      (is (empty? (chats-shown "/workstreams/nido/ws-1")))
      (is (empty? (chats-shown "/operations")))
      (say! id "/workstreams/nido/ws-2" "and here?")
      (is (= "chat · pinned to nido/ws-2" (:label (last (:refs (last @sent)))))))
    (testing "its story reads back in order, its start unchanged"
      (is (= [[:started {:project "nido" :ws-id "ws-1"}]
              [:unlinked {:project "nido" :ws-id "ws-1"}]
              [:pinned {:project "nido" :ws-id "ws-2"}]]
             (map (juxt :event :anchor) (log-of id)))))))

(deftest a-chats-story-outlives-the-dashboard
  ;; The log is on disk, apart from the conversation: what a fresh read sees is what was written.
  (let [id (new-chat! "/workstreams/nido/ws-1")]
    (post! (str "/_chat/unlink/" id) "/workstreams/nido/ws-1")
    (let [f (str (fs/path (core/nido-root) "side-chats" id "anchor.log"))]
      (is (= [:started :unlinked]
             (map (comp :event read-string) (str/split-lines (slurp f))))))))

(deftest several-chats-at-one-place-are-each-their-own
  (let [a (new-chat! "/workstreams/nido/ws-1")
        b (new-chat! "/workstreams/nido/ws-1")]
    (is (not= a b))
    (is (= #{a b} (set (chats-shown "/workstreams/nido/ws-1"))))
    (say! a "/workstreams/nido/ws-1" "one")
    (say! b "/workstreams/nido/ws-1" "two")
    (is (= [[a "one"] [b "two"]] (map (juxt :chat :words) @sent))
        "each message goes to its own chat's conversation")
    (testing "the open one is the one last opened, and opening another switches"
      (let [open-of (fn [] (let [[_ x y] (re-find #"class=\"chat-row open\" data-chat=\"([^\"]+)\"|data-chat=\"([^\"]+)\" class=\"chat-row open\""
                                                   (page-panel "/workstreams/nido/ws-1"))]
                             (or x y)))]
        (Thread/sleep 3)
        (post! (str "/_chat/open/" a) "/workstreams/nido/ws-1")
        (is (= a (open-of)))
        (Thread/sleep 3)
        (post! (str "/_chat/open/" b) "/workstreams/nido/ws-1")
        (is (= b (open-of)))
        (is (= 1 (count (re-seq #"chat-row open" (page-panel "/workstreams/nido/ws-1")))) "one open at a time")))))

(deftest a-closed-chat-is-shown-nowhere
  (let [id (new-chat! "/workstreams/nido/ws-1")]
    (post! (str "/_chat/unlink/" id) "/workstreams/nido/ws-1")
    (post! (str "/_chat/close/" id) "/operations")
    (is (empty? (chats-shown "/workstreams/nido/ws-1")))
    (is (empty? (chats-shown "/operations")))
    (is (= :closed (:event (last (log-of id)))))))

(deftest closing-an-operator-chat-ends-its-agent
  (let [id (new-chat! "/workstreams/nido/ws-1") stopped (atom []) working? (atom false)]
    (with-redefs [chat/stop! (fn [c] (when-not @working? (swap! stopped conj (:name c)) true))]
      (reset! working? true)
      (post! (str "/_chat/close/" id) "/operations")
      (is (= :closed (:event (last (log-of id)))) "closed though its turn runs")
      (is (= [] @stopped) "which is not cut off")
      (reset! working? false)
      ((:on-turn-end (#'side-chat/conversation id)) {:name id})
      (is (= [id] @stopped) "and its agent ends with it"))))

(deftest a-dashboard-that-starts-looks-at-the-chats-whose-turn-is-owed-its-end
  (let [ids   (vec (repeatedly 3 #(new-chat! "/workstreams/nido/ws-1")))
        [a _ c'] ids
        looked (atom [])
        owed  (atom #{a c'})]
    (with-redefs [chat/end-owed?  (fn [c] (contains? @owed (:name c)))
                  chat/subscribe! (fn [c _] (swap! looked conj (:name c)) (fn []))]
      (with-redefs [nido.session.preview/previewing? (constantly true)] (side-chat/catch-up!))
      (is (= [] @looked) "a preview drives no chat")
      (side-chat/catch-up!)
      (is (= #{a c'} (set @looked)) "those, and not the one that is owed nothing"))))

(deftest a-first-message-where-there-is-no-chat-starts-one-pinned-there
  (is (empty? (chats-shown "/workstreams/nido/ws-1")))
  (is (str/includes? (page-panel "/workstreams/nido/ws-1") "/_chat/new/send") "an empty panel still has a composer")
  (post! "/_chat/new/send" "/workstreams/nido/ws-1"
         (json/generate-string {"chat" {(signals-of "chat-new") {"text" "  "}}}))
  (is (empty? (chats-shown "/workstreams/nido/ws-1")) "no words, no chat")
  (post! "/_chat/new/send" "/workstreams/nido/ws-1"
         (json/generate-string {"chat" {(signals-of "chat-new") {"text" "is this ready to land?"}}}))
  (let [[id] (chats-shown "/workstreams/nido/ws-1")]
    (is id)
    (is (= [[id "is this ready to land?"]] (map (juxt :chat :words) @sent)))
    (is (= ["page · Workstreams" "workstream · nido/ws-1" "chat · pinned to nido/ws-1"]
           (map :label (:refs (first @sent)))))
    (is (str/includes? (page-panel "/workstreams/nido/ws-1") "is this ready to land?")
        "the chat is labelled by its first message")))

(def ^:private png
  "The smallest bytes the host reads as a PNG: its signature, then anything."
  (byte-array (concat [0x89 0x50 0x4E 0x47 0x0D 0x0A 0x1A 0x0A] (repeat 8 0))))

(deftest an-image-attached-where-there-is-no-chat-goes-with-the-first-message
  (let [panel (page-panel "/workstreams/nido/ws-1")]
    (is (str/includes? panel "data-attach-url=\"/_chat/new/attach\"") "the empty panel attaches too")
    (is (str/includes? panel "/_chat/new/stream") "and streams its staged images"))
  (is (= 204 (:status (side-chat/handle! {:request-method :post :uri "/_chat/new/attach"
                                          :headers (at "/workstreams/nido/ws-1")
                                          :body (java.io.ByteArrayInputStream. png)}))))
  (post! "/_chat/new/send" "/workstreams/nido/ws-1"
         (json/generate-string {"chat" {(signals-of "chat-new") {"text" "what is in this picture?"}}}))
  (is (= 1 (count (:images (first @sent)))) "the staged image is sent with the message")
  (post! "/_chat/new/send" "/workstreams/nido/ws-2"
         (json/generate-string {"chat" {(signals-of "chat-new") {"text" "and now?"}}}))
  (is (empty? (:images (second @sent))) "and leaves the empty panel's stage"))

(deftest an-image-alone-starts-a-chat-where-there-is-none
  (side-chat/handle! {:request-method :post :uri "/_chat/new/attach"
                      :headers (at "/workstreams/nido/ws-1")
                      :body (java.io.ByteArrayInputStream. png)})
  (post! "/_chat/new/send" "/workstreams/nido/ws-1"
         (json/generate-string {"chat" {(signals-of "chat-new") {"text" ""}}}))
  (is (= 1 (count (chats-shown "/workstreams/nido/ws-1"))))
  (is (= 1 (count (:images (first @sent)))) "the image is the message"))

(deftest a-body-the-decoder-refuses-starts-no-chat-and-keeps-the-staged-image
  (side-chat/handle! {:request-method :post :uri "/_chat/new/attach"
                      :headers (at "/workstreams/nido/ws-1")
                      :body (java.io.ByteArrayInputStream. png)})
  (post! "/_chat/new/send" "/workstreams/nido/ws-1" "not json")
  (is (empty? (chats-shown "/workstreams/nido/ws-1")) "no chat is started")
  (is (empty? @sent) "nothing is sent")
  (post! "/_chat/new/send" "/workstreams/nido/ws-1"
         (json/generate-string {"chat" {(signals-of "chat-new") {"text" ""}}}))
  (is (= 1 (count (:images (first @sent)))) "the image stayed staged for the next message"))

(deftest a-chat-started-with-an-image-alone-is-labelled-by-its-first-words
  (let [label (fn [] (second (re-find #"chat-row-label\">([^<]*)<" (page-panel "/workstreams/nido/ws-1"))))]
    (with-redefs [wcore/keep-chat-image! (fn [img] (:digest img))]
      (side-chat/handle! {:request-method :post :uri "/_chat/new/attach"
                          :headers (at "/workstreams/nido/ws-1")
                          :body (java.io.ByteArrayInputStream. png)})
      (post! "/_chat/new/send" "/workstreams/nido/ws-1"
             (json/generate-string {"chat" {(signals-of "chat-new") {"text" ""}}}))
      (is (= "New chat" (label)) "an image alone gives the chat no blank title")
      (say! (first (chats-shown "/workstreams/nido/ws-1")) "/workstreams/nido/ws-1" "what is this?")
      (is (= "what is this?" (label)) "the first words label it"))))

(deftest a-turn-that-ends-while-the-person-is-away-marks-its-workstream
  (let [id (new-chat! "/workstreams/nido/ws-1")
        c  (#'side-chat/conversation id)]
    (is (empty? (side-chat/unseen)))
    (Thread/sleep 5)
    ((:on-turn-end c) c)
    (is (= #{{:project "nido" :ws-id "ws-1"}} (side-chat/unseen)))
    (testing "opening it there clears the mark"
      (Thread/sleep 5)
      (post! (str "/_chat/open/" id) "/workstreams/nido/ws-1")
      (is (empty? (side-chat/unseen))))
    (testing "a chat that follows the person marks no row"
      (post! (str "/_chat/unlink/" id) "/workstreams/nido/ws-1")
      (Thread/sleep 5)
      ((:on-turn-end c) c)
      (is (empty? (side-chat/unseen))))))

(deftest the-board-marks-a-row-with-news
  (let [row (fn [chat?] (str (h/html (nido.libraries.ui.block/render
                                     nido.ui.components.row/board-row "nido:ws-1"
                                     {:project "nido" :row {:ws-id "ws-1" :label "x"} :href "#" :chat? chat?}
                                     {} (fn [& _] "")))))]
    (is (str/includes? (row true) "kind-chat"))
    (is (not (str/includes? (row false) "kind-chat")))))

(deftest the-panel-follows-the-location
  (let [p (page-panel "/workstreams/nido/ws-1")]
    (is (str/includes? p "data-on:nido-location__window"))
    (is (str/includes? p "/_chat/here"))
    (is (str/includes? p "replaceState") "the location's writers are announced")
    (testing "asked again, the server reads the place from the request"
      (let [id (new-chat! "/workstreams/nido/ws-1")
            r  (post! "/_chat/here" "/workstreams/nido/ws-1?entry=3")]
        (is (str/includes? (:body r) id))
        (is (not (str/includes? (:body (post! "/_chat/here" "/workstreams/nido/ws-2")) id)))))))

(deftest every-page-carries-the-panel-as-the-person-left-it
  (let [page (fn [open?] (views/shell {:title "Workstreams"
                                       :side-chat (side-chat/panel {:uri "/workstreams" :headers {}} open?)}
                                      [:h1 "Workstreams"]))]
    (testing "closed"
      (let [p (page false)]
        (is (str/includes? p "id=\"chat:nido-chat:toggle\""))
        (is (str/includes? p "&quot;open&quot;:false"))))
    (testing "open"
      (is (str/includes? (page true) "class=\"chat-side open\"")))
    (testing "a page without a chat has none"
      (is (not (str/includes? (views/shell {:title "x"} [:p]) "<aside"))))))

(deftest an-open-chat-is-live-and-ends-its-stream-when-it-leaves-the-page
  (new-chat! "/workstreams/nido/ws-1")
  (let [p (page-panel "/workstreams/nido/ws-1")]
    (is (re-find #"/_chat/c/[a-z0-9-]+/stream" p))
    (is (str/includes? p "requestCancellation: &apos;cleanup&apos;"))))

(deftest the-chat-answers-only-its-own-paths
  (is (nil? (side-chat/handle! {:request-method :get :uri "/workstreams"})))
  (is (nil? (side-chat/handle! {:request-method :get :uri "/_chat/nowhere"})))
  (is (nil? (side-chat/handle! {:request-method :post :uri "/_chat/c/no-such-chat/cancel"})) "an unknown chat")
  (is (nil? (side-chat/handle! {:request-method :post :uri "/_chat/c/../../etc/send"})))
  (let [id (new-chat! "/operations")]
    (with-redefs [chat/cancel! (fn [_] nil)]
      (is (= 204 (:status (side-chat/handle! {:request-method :post :uri (str "/_chat/c/" id "/cancel")})))))))

(deftest the-catalog-carries-its-own-chat-and-not-the-dashboards
  ;; The catalog sits in the dashboard's chrome but has a chat of its own; the dashboard's would be
  ;; a second panel beside it. Development, a page of the same chrome, carries the dashboard's.
  (with-redefs [change/pending          (constantly nil)
                server/view-state       (fn [_] {:scope "nido" :surface :development})
                server/needs-screen     (constantly {:needs-count 0})]
    (let [body (fn [uri] (:body (server/handle-request {:request-method :get :uri uri :headers {}})))]
      (is (str/includes? (body "/_catalog") "id=\"chat:catalog-chat:toggle\""))
      (is (not (str/includes? (body "/_catalog") "chat:nido-chat:toggle")))
      (is (str/includes? (body "/development") "id=\"chat:nido-chat:toggle\"")))))

(deftest the-operator-is-told-how-to-reach-a-conductor-and-where-its-chat-belongs
  (let [i (:instructions (#'side-chat/conversation "c-1"))]
    (is (str/includes? i "nido:workstream:tell :project <p> :ws-id <id>"))
    (is (str/includes? i ":images <digest>"))
    (is (not (str/includes? i ":grants merge")) "no word in a chat grants the landing")
    (is (str/includes? i "tell them to press Land"))
    (is (str/includes? i "chat · …"))))

(deftest the-operator-reports-a-nido-defect-only-on-the-persons-ask
  (let [i (:instructions (#'side-chat/conversation "c-1"))]
    (is (str/includes? i "nido:phonehome :kind defect :asked"))
    (is (str/includes? i "only when the person asks you to"))
    (is (str/includes? i "offer to report it; send nothing until the person asks"))))

(deftest the-operator-runs-in-its-clutchs-operator-directory-with-no-session
  ;; A clutch without the nido project must still have an operator, so it brings up no session and
  ;; names no project.
  (let [home (str (fs/create-temp-dir {:prefix "op-home"}))
        src  (str (fs/create-temp-dir {:prefix "op-src"}))]
    (try
      (spit (str (fs/path src "bb.edn")) "{}")
      (with-redefs [core/nido-home       (constantly home)
                    core/nido-source-dir (constantly src)
                    clutch/current       (constantly [:clutch {:name "brian" :home home}])
                    project/list-projects (constantly {"brian" {} "babel" {}})
                    lifecycle/up!        (fn [& _] (throw (ex-info "no session may be brought up" {})))]
        (let [c   (#'side-chat/conversation "c-1")
              dir ((:dir c) c)]
          (is (= (str (fs/path home "operator")) dir))
          (is (= (str (fs/path src "bb.edn")) (str (fs/read-link (fs/path dir "bb.edn"))))
              "its bb.edn is nido's own")
          (let [md (slurp (str (fs/path dir "CLAUDE.md")))]
            (is (str/includes? md "clutch `brian`"))
            (is (str/includes? md "babel, brian"))
            (is (str/includes? md (str "NIDO_HOME='" home "' bb")) "every verb it gives acts for this clutch"))
          (is (nil? (:project c)) "it names no project")
          (is (= "c-1" (:name c)) "each chat is its own conversation")))
      (finally (fs/delete-tree home) (fs/delete-tree src)))))

(deftest a-chat-keeps-its-conversation-id-in-its-own-directory
  (let [home (str (fs/create-temp-dir {:prefix "op-home"}))]
    (try
      (with-redefs [core/nido-home (constantly home)]
        (let [legacy (fs/path home "chats" "nido" "operator" "c-1.edn")]
          (fs/create-dirs (fs/parent legacy))
          (spit (str legacy) (pr-str {:acp-session-id "acp-1"}))
          (let [f (:id-file (#'side-chat/conversation "c-1"))]
            (is (= (str (fs/path (core/nido-root) "side-chats" "c-1" "conversation.edn")) f))
            (is (= "{:acp-session-id \"acp-1\"}" (slurp f)) "one kept the old way is taken in")
            (is (not (fs/exists? legacy))))))
      (finally (fs/delete-tree home)))))

(def ^:private png-bytes
  (byte-array (concat [0x89 0x50 0x4e 0x47 0x0d 0x0a 0x1a 0x0a] (.getBytes "not much of a png"))))

(deftest an-operator-message-keeps-its-images-and-says-nothing-to-the-core
  (fake-core/with-fake-core
    (fn [c]
      (fake-core/seed! c :brian "ws-1" [{:command :post-chat :message "m0" :text "earlier"}])
      (let [kept (atom [])
            id   (new-chat! "/operations")]
        (with-redefs [wcore/keep-chat-image! (fn [img] (swap! kept conj img) (:digest img))]
          (is (= 204 (:status (side-chat/handle! {:request-method :post :uri (str "/_chat/c/" id "/attach")
                                                  :headers {} :body (java.io.ByteArrayInputStream. png-bytes)}))))
          (say! id "/operations" "what is in this picture?")
          (let [{:keys [words refs images]} (last @sent)
                digest (:digest (first images))]
            (testing "the message, its place, its anchor and its images go to the chat's conversation"
              (is (= "what is in this picture?" words))
              (is (= 1 (count images)))
              (is (= ["page · Operations" "chat · pinned to /operations"] (take 2 (map :label refs))))
              (is (= (str "image 1 · " (subs digest 0 12)) (:label (last refs))))
              (is (str/includes? (:detail (last refs)) digest) "the agent can name the image by digest"))
            (testing "the image is kept by the side chat, ready for a relay"
              (is (= [digest] (map :digest @kept))))
            (testing "nothing of it reaches the core"
              (is (= ["earlier"] (map :text (:chat (get @(:states c) "brian/ws-1")))))
              (is (empty? @(:sent c))))))))))

(deftest an-entry-gets-a-line-of-its-own-after-a-log-not-ending-its-last
  (let [id (new-chat! "/operations")
        f  (str (#'side-chat/log-file id))]
    (spit f (str/trim-newline (slurp f)))
    (post! (str "/_chat/unlink/" id) "/operations")
    (is (= [:started :unlinked] (map :event (log-of id))))
    (is (= [id] (chats-shown "/operations")))))

(deftest a-stored-log-is-trusted-only-when-it-parses
  (let [parse #'side-chat/parse-log
        e     (fn [event anchor] (pr-str {:event event :anchor anchor :at 1}))]
    (is (= [:started :pinned] (map :event (:log (parse (str (e :started nil) "\n" (e :pinned {:path "/x"}) "\n"))))))
    (testing "refused, saying why"
      (is (:refused (parse "")))
      (is (re-find #"line 2" (:refused (parse (str (e :started nil) "\n{:event :moved}\n")))))
      (is (re-find #"line 1" (:refused (parse (str (e :started nil) " {:event :bogus}")))) "a line is one entry, not its first")
      (is (:refused (parse (str (e :started nil) " :nido.ui.side-chat/end {:event :bogus}"))) "whatever follows it")
      (is (re-find #"line 1" (:refused (parse (str (e :started nil) " }")))))
      (is (re-find #"begin" (:refused (parse (e :pinned {:path "/x"})))))
      (is (re-find #"twice" (:refused (parse (str (e :started nil) "\n" (e :started nil))))))
      (is (re-find #"after its close" (:refused (parse (str (e :started nil) "\n" (e :closed nil) "\n" (e :pinned {:path "/x"})))))))
    (testing "a refused chat is shown nowhere and never written to"
      (let [id  "c-broken"
            dir (fs/path (core/nido-root) "side-chats" id)]
        (fs/create-dirs dir)
        (spit (str (fs/path dir "anchor.log")) "not edn at all\n")
        (is (empty? (chats-shown "/operations")))
        (is (nil? (post! (str "/_chat/pin/" id) "/operations")))
        (is (= "not edn at all\n" (slurp (str (fs/path dir "anchor.log")))))))
    (testing "a refused log is reported once, naming the chat and why"
      (let [dir (fs/path (core/nido-root) "side-chats" "c-reported")
            err (java.io.StringWriter.)]
        (fs/create-dirs dir)
        (spit (str (fs/path dir "anchor.log")) "\n")
        (binding [*err* err] (page-panel "/operations") (page-panel "/operations"))
        (is (= 1 (count (re-seq #"c-reported .*the log is empty" (str err)))))))
    (testing "an append that fails fails its action and leaves the log as it was"
      (let [id     (new-chat! "/domain")
            before (slurp (str (#'side-chat/log-file id)))]
        (with-redefs [nido.platform.sealed/into-place! (fn [& _] (throw (java.io.IOException. "disk full")))]
          (is (thrown? java.io.IOException (post! (str "/_chat/unlink/" id) "/domain"))))
        (is (= before (slurp (str (#'side-chat/log-file id)))))))
    (testing "a closed chat takes no further entries"
      (let [id (new-chat! "/operations")]
        (post! (str "/_chat/close/" id) "/operations")
        (is (nil? (post! (str "/_chat/pin/" id) "/operations")))
        (is (= [:started :closed] (map :event (log-of id))))))))

(deftest a-winding-down-row-carries-the-mark-too
  (let [row (fn [chat?] (str (h/html (nido.libraries.ui.block/render
                                     nido.ui.components.row/winddown-row "nido:ws-1"
                                     {:row {:project "nido" :ws-id "ws-1" :label "x" :sessions []} :chat? chat?}
                                     {} (fn [& _] "")))))]
    (is (str/includes? (row true) "kind-chat"))
    (is (not (str/includes? (row false) "kind-chat")))))

(deftest a-collapsed-panel-is-not-the-person-reading
  (let [id (new-chat! "/workstreams/nido/ws-1")
        c  (#'side-chat/conversation id)]
    (testing "a stream with the panel collapsed: a turn ending is news"
      (post! (str "/_chat/hidden/" id) "/workstreams/nido/ws-1")
      (with-redefs [nido.ui.chat-host/host (let [h nido.ui.chat-host/host]
                                             (fn [& args] (assoc (apply h args) :streams (atom {:ch {}}))))]
        (Thread/sleep 5)
        ((:on-turn-end c) c))
      (is (= #{{:project "nido" :ws-id "ws-1"}} (side-chat/unseen))))
    (testing "expanded on it, a turn ending is read as it lands"
      (Thread/sleep 5)
      (post! (str "/_chat/shown/" id) "/workstreams/nido/ws-1")
      (is (empty? (side-chat/unseen)))
      (with-redefs [nido.ui.chat-host/host (let [h nido.ui.chat-host/host]
                                             (fn [& args] (assoc (apply h args) :streams (atom {:ch {}}))))]
        (Thread/sleep 5)
        ((:on-turn-end c) c))
      (is (empty? (side-chat/unseen))))))

(deftest a-pin-always-names-where
  (let [parse #'side-chat/parse-log]
    (is (re-find #"line 2" (:refused (parse (str (pr-str {:event :started :anchor nil :at 1}) "\n"
                                                 (pr-str {:event :pinned :anchor nil :at 2}))))))
    (testing "a pin from an unknown place changes nothing"
      (let [id (new-chat! "/operations")]
        (post! (str "/_chat/unlink/" id) "/operations")
        (side-chat/handle! {:request-method :post :uri (str "/_chat/pin/" id) :headers {}})
        (is (= [:started :unlinked] (map :event (log-of id))))))))

;; ---------------------------------------------------------------------------
;; Roles

(require '[nido.session.preview :as preview]
         '[nido.ui.chat-change :as chat-change])

(defn- new-chat-in!
  "Start a chat in `role` (\"operator\" or \"ui\") from the page at `path`, as New chat posts it; its id."
  [path role]
  (let [before (set (chats-shown path))]
    (post! "/_chat/new" path (json/generate-string {"chat" {(signals-of "nido-chat") {"role" role}}}))
    (first (remove before (chats-shown path)))))

(defn- role-of [id] (#'side-chat/role-of (log-of id)))

(deftest a-chats-role-is-chosen-when-it-starts-and-written-in-its-start
  (let [op (new-chat-in! "/workstreams/nido/ws-1" "operator")
        ui (new-chat-in! "/workstreams/nido/ws-1" "ui")]
    (is (= :operator (role-of op)))
    (is (= :ui (role-of ui)))
    (is (= :ui (:role (first (log-of ui)))) "the started entry names it")
    (testing "no later entry names a role"
      (post! (str "/_chat/unlink/" ui) "/workstreams/nido/ws-1")
      (post! (str "/_chat/pin/" ui) "/workstreams/nido/ws-2")
      (is (every? #(not (contains? % :role)) (rest (log-of ui)))))
    (testing "New chat posting no role starts an operator"
      (is (= :operator (role-of (new-chat! "/workstreams/nido/ws-3")))))
    (testing "a first message from the empty panel starts a chat in the role chosen above it"
      (post! "/_chat/new/send" "/workstreams/nido/ws-4"
             (json/generate-string {"chat" {(signals-of "chat-new") {"text" "drop the strip" "role" "ui"}}}))
      (is (= [:ui] (map role-of (chats-shown "/workstreams/nido/ws-4")))))
    (testing "each row names its role, and the panel offers the choice"
      (let [out (page-panel "/workstreams/nido/ws-1")]
        (is (str/includes? (page-panel "/workstreams/nido/ws-2") "chat-row-role\">UI specialist</span>"))
        (is (str/includes? out "chat-row-role\">Operator</span>"))
        (is (str/includes? out "chat-role"))))))

(declare with-projects)

(defn- in-clutch
  "Run `f` with the dashboard serving clutch `name`, the mothership when `mothership?`."
  [name mothership? f]
  (with-redefs [clutch/current (constantly [:clutch {:name name :home (str "/h/" name) :machine "/h"
                                                     :band [8800 8899] :mothership? mothership?}])]
    (f)))

(defn- offered
  "The role values the panel at `path` offers beside New chat."
  [path]
  (set (map second (re-seq #"<option[^>]*value=\"([a-z]+)\"" (page-panel path)))))

(deftest the-ui-specialist-is-offered-and-started-only-where-nido-lands
  (testing "in the mothership, and in the legacy home, it is offered and starts"
    (doseq [run [#(%) (partial in-clutch "mothership" true)]]
      (run #(do (is (contains? (offered "/workstreams/nido/ws-1") "ui"))
                (is (= :ui (role-of (new-chat-in! "/workstreams/nido/ws-1" "ui"))))))))
  (in-clutch "brian" false
    #(let [err (java.io.StringWriter.)]
       (testing "in any other clutch it is not offered, and Operator still is"
         (is (= #{"operator"} (offered "/workstreams/nido/ws-5")))
         (with-projects
           (fn [] (is (= #{"operator" "explorer"} (offered "/structure?scope=nido"))
                      "Explorer stays offered where a page shows one project"))))
       (binding [*err* err]
         (testing "a posted role=ui starts nothing, by body or ?role=, on either endpoint"
           (is (nil? (new-chat-in! "/workstreams/nido/ws-5" "ui")))
           (side-chat/handle! {:request-method :post :uri "/_chat/new" :query-string "role=ui"
                               :headers (at "/workstreams/nido/ws-5")})
           (post! "/_chat/new/send" "/workstreams/nido/ws-5"
                  (json/generate-string {"chat" {(signals-of "chat-new") {"text" "drop the strip" "role" "ui"}}}))
           (side-chat/handle! {:request-method :post :uri "/_chat/new/send" :query-string "role=ui"
                               :headers (at "/workstreams/nido/ws-5")
                               :body (java.io.ByteArrayInputStream.
                                      (.getBytes (json/generate-string {"chat" {(signals-of "chat-new") {"text" "x"}}})))})
           (is (empty? (chats-shown "/workstreams/nido/ws-5")) "no chat is listed")
           (is (empty? @sent) "no message is sent")))
       (testing "each refusal answers a redraw, and writes a line naming role and clutch"
         (let [r (post! "/_chat/new" "/workstreams/nido/ws-5"
                        (json/generate-string {"chat" {(signals-of "nido-chat") {"role" "ui"}}}))]
           (is (some? r) "it answers, with the panel redrawn")
           (is (not (<= 400 (or (:status r) 200)))))
         (is (= 4 (count (re-seq #"role ui is not offered here, in clutch brian" (str err))))))
       (testing "an operator starts as before, by name or by naming no role"
         (is (= :operator (role-of (new-chat-in! "/workstreams/nido/ws-2" "operator"))))
         (is (= :operator (role-of (new-chat! "/workstreams/nido/ws-3")))))))
  (testing "a UI specialist started in the mothership is listed and sent to as before in any clutch"
    (let [ui (new-chat-in! "/workstreams/nido/ws-9" "ui")]
      (in-clutch "brian" false
        #(do (is (= [ui] (chats-shown "/workstreams/nido/ws-9")))
             (say! ui "/workstreams/nido/ws-9" "hi")
             (is (= [{:chat ui :words "hi"}] (map (fn [m] (select-keys m [:chat :words])) @sent)))
             (is (= :ui (role-of ui)))))))
  (testing "a clutch that does not resolve offers no UI specialist"
    (with-redefs [clutch/current (constantly [:refused {:why "no clutch" :clutches []}])]
      (is (= #{"operator"} (offered "/workstreams/nido/ws-1"))))))

(deftest a-refused-start-names-the-word-it-was-asked-for
  (in-clutch "brian" false
    #(doseq [[uri query panel body]
             [["/_chat/new" "role=wizard" "nido-chat" {}]
              ["/_chat/new" nil "nido-chat" {"role" "wizard"}]
              ["/_chat/new/send" "role=wizard" "chat-new" {"text" "x"}]
              ["/_chat/new/send" nil "chat-new" {"text" "x" "role" "wizard"}]]]
       (let [err (java.io.StringWriter.)]
         (binding [*err* err]
           (side-chat/handle! {:request-method :post :uri uri :query-string query :headers (at "/operations")
                               :body (java.io.ByteArrayInputStream.
                                      (.getBytes (json/generate-string {"chat" {(signals-of panel) body}})))}))
         (is (re-find #"^[^\n]*role \"wizard\" is not offered here, in clutch brian\n$" (str err))
             (str uri " " query))
         (is (empty? (chats-shown "/operations")))))))

(deftest a-start-whose-role-does-not-read-starts-nothing
  (binding [*err* (java.io.StringWriter.)]
    (testing "a role nido does not know, posted or in the address"
      (is (nil? (new-chat-in! "/operations" "wizard")))
      (side-chat/handle! {:request-method :post :uri "/_chat/new" :query-string "role=wizard"
                          :headers (at "/operations")})
      (side-chat/handle! {:request-method :post :uri "/_chat/new" :query-string "role=UI"
                          :headers (at "/operations")}))
    (testing "a body the panel's decoder refuses"
      (doseq [body ["not json" (json/generate-string {"chat" {(signals-of "nido-chat") {"role" 7}}})]]
        (is (some? (post! "/_chat/new" "/operations" body)) "it answers, with the panel redrawn")))
    (is (empty? (chats-shown "/operations")))))

(deftest a-stored-start-that-names-no-role-is-an-operator
  (let [parse #'side-chat/parse-log
        {:keys [log]} (parse (pr-str {:event :started :anchor nil :at 1}))]
    (is (= :operator (#'side-chat/role-of log))))
  (is (:refused (#'side-chat/parse-log (pr-str {:event :started :anchor nil :at 1 :role :wizard})))
      "a role that is neither is refused, not read as one"))

(deftest the-role-alone-decides-the-conversation
  (let [op  (new-chat-in! "/x" "operator")
        ui  (new-chat-in! "/x" "ui")
        ui2 (new-chat-in! "/x" "ui")
        c   #(#'side-chat/conversation %)]
    (testing "an operator runs in the clutch's operator directory, naming no project, told the operator's words"
      (is (= "operator" (:session (c op))))
      (is (nil? (:project (c op))))
      (is (fn? (:dir (c op))))
      (is (str/ends-with? (:id-file (c op)) (str op "/conversation.edn")))
      (is (= @#'side-chat/instructions (:instructions (c op)))))
    (testing "a UI specialist runs with no :dir in a session named by its chat alone"
      (is (= ui (:session (c ui))))
      (is (not (contains? (c ui) :dir)))
      (is (= (#'side-chat/ui-instructions) (:instructions (c ui))))
      (is (str/includes? (:instructions (c ui)) "ui-principles")))
    (testing "two UI specialists never share a session"
      (is (not= (:session (c ui)) (:session (c ui2)))))))

(deftest a-ui-chat-shows-its-own-bar-and-an-operator-none
  (with-redefs [chat-change/bar (fn [d] {:change {:description "Drop the strip" :files [] :rev (str "r-" (:session d))}
                                         :publishing {}})]
    (let [op (new-chat-in! "/y" "operator")
          _  (post! (str "/_chat/open/" op) "/y")
          op-out (page-panel "/y")
          ui (new-chat-in! "/y" "ui")
          _  (post! (str "/_chat/open/" ui) "/y")
          ui-out (page-panel "/y")]
      (is (not (str/includes? op-out "chat-change")) "an operator's open row has no bar")
      (is (str/includes? ui-out (str "chat-change:chat-" ui ":root")) "a UI chat's bar is its conversation's")
      (is (str/includes? ui-out (str "/_chat/c/" ui "/publish?rev=r-" ui)) "Publish names its own session's revision"))))

(deftest publish-and-cancel-act-on-the-chats-own-session
  (let [acted (atom [])
        ui    (new-chat-in! "/z" "ui")
        op    (new-chat-in! "/z" "operator")]
    (with-redefs [chat-change/publish! (fn [d rev] (swap! acted conj [:publish (:session d) rev]) true)
                  chat-change/revert!  (fn [d] (swap! acted conj [:revert (:session d)]) true)]
      (is (= 204 (:status (side-chat/handle! {:request-method :post :uri (str "/_chat/c/" ui "/publish")
                                              :query-string "rev=abc1" :headers (at "/z")}))))
      (post! (str "/_chat/c/" ui "/revert") "/z")
      (testing "an operator chat publishes nothing"
        (is (nil? (side-chat/handle! {:request-method :post :uri (str "/_chat/c/" op "/publish")
                                      :query-string "rev=abc1" :headers (at "/z")})))))
    (is (= [[:publish ui "abc1"] [:revert ui]] @acted))))

(deftest a-ui-chat-previews-the-page-its-latest-message-was-sent-from
  (let [ui (new-chat-in! "/structure/drains/nido/ws-9" "ui")]
    (post! (str "/_chat/open/" ui) "/structure/drains/nido/ws-9")
    (is (not (str/includes? (page-panel "/structure/drains/nido/ws-9") "/preview"))
        "no link before a message has been sent")
    (with-redefs [chat-change/guard (fn [_ f] (f))]
      (say! ui "/structure/drains/nido/ws-9?tab=overview" "drop the status strip"))
    (is (str/includes? (page-panel "/structure/drains/nido/ws-9") (str "/_chat/c/" ui "/preview")))
    (with-redefs [preview/url (fn [p s] (is (= ["nido" ui] [p s])) "http://c.nido.preview.localhost:8800")]
      (let [r (side-chat/handle! {:request-method :post :uri (str "/_chat/c/" ui "/preview") :headers {}})]
        (is (= 200 (:status r)))
        (is (= "http://c.nido.preview.localhost:8800/structure/drains/nido/ws-9?tab=overview" (:body r)))))
    (testing "a read starts no session's code: it carries no key"
      (with-redefs [preview/url (fn [& _] (throw (ex-info "started" {})))]
        (is (not (#{200 302 502} (:status (side-chat/handle! {:request-method :get :uri (str "/_chat/c/" ui "/preview")
                                                              :headers {}})))))))))

(deftest a-preview-drives-no-chat
  (new-chat-in! "/p" "ui")
  (with-redefs [preview/previewing? (constantly true)]
    (is (nil? (side-chat/panel {:uri "/p" :headers {}} true)))
    (is (nil? (post! "/_chat/new" "/p")))
    (is (nil? (post! "/_chat/here" "/p")))))

(defn- await-until [f]
  (let [deadline (+ (System/currentTimeMillis) 5000)]
    (while (and (not (f)) (< (System/currentTimeMillis) deadline)) (Thread/sleep 10))))

(deftest a-destroy-refused-after-a-close-is-said-in-the-chat-it-was-pressed-in
  (let [other   (new-chat-in! "/r" "operator")
        ui      (new-chat-in! "/r" "ui")
        said    (atom [])
        events  (atom [])
        answer  (atom (promise))
        begun   (atom 0)
        partly? (atom false)
        close!  #(post! (str "/_chat/close/" ui) "/r")
        ended!  (fn [] (await-until #(not (contains? @@#'side-chat/closing ui))))
        bar     (atom {:change nil :publishing {}})]
    (with-redefs [chat-change/guard        (fn [d f] (when ((:open? d)) (f)))
                  chat-change/bar          (fn [_] @bar)
                  chat/note!               (fn [_ t] (swap! said conj t))
                  chat/note-error!         (fn [_ t] (swap! said conj t))
                  chat/reset!              (constantly true)
                  host/broadcast!          (fn [h e] (swap! events conj [(:prefix h) e]))
                  preview/stop!            (fn [& _] (throw (ex-info "the preview did not stop" {})))
                  lifecycle/removal-begun? (fn [& _] @partly?)
                  lifecycle/destroy!       (fn [& _] (swap! begun inc) (when-let [why @@answer] (throw (ex-info why {}))))]
      (post! (str "/_chat/open/" other) "/r")
      (close!)
      (testing "while its session is being destroyed it is shown, open, and takes nothing"
        (is (some #{ui} (chats-shown "/r")))
        (is (str/includes? (page-panel "/r") (str "/_chat/shown/" ui)) "the chat pressed is the open one")
        (is (str/includes? (first @said) "Closing this chat"))
        (say! ui "/r" "one more edit")
        (is (empty? @sent))
        (is (nil? (post! (str "/_chat/c/" ui "/publish?rev=abc") "/r")))
        (close!)
        (is (= 1 (count @said)) "a second press starts no second destroy"))
      (deliver @answer "Refusing to destroy it: commit or discard it.")
      (ended!)
      (testing "refused, the chat stays, saying why and the way out"
        (is (= 1 @begun))
        (is (not= :closed (:event (peek (log-of ui)))))
        (is (some #{ui} (chats-shown "/r")))
        (is (str/includes? (last @said) "Refusing to destroy it: commit or discard it."))
        (is (str/includes? (last @said) (str "nido session:destroy :project nido " ui)))
        (is (empty? @events))
        (say! ui "/r" "commit it")
        (is (= [ui] (map :chat @sent)) "and it takes messages again"))
      (testing "one whose worktree was partly removed takes none, and is closed by closing it again"
        (reset! partly? true)
        ;; what is gone from it reads as an edit
        (reset! bar {:change {:description "x" :files []} :publishing {}})
        (say! ui "/r" "go on")
        (is (= 1 (count @sent)))
        (reset! answer (doto (promise) (deliver nil)))
        (close!)
        (ended!)
        (is (= 2 @begun))
        (is (= :closed (:event (peek (log-of ui)))))
        (is (not (some #{ui} (chats-shown "/r"))))
        (let [[[prefix event] & more] @events]
          (is (nil? more))
          (is (= ["_chat" "c" ui] prefix))
          (is (str/includes? event "nido-location") "the panel it was pressed in asks again"))))))

(deftest a-close-whose-destroy-hangs-is-said-and-may-be-taken-again
  (let [ui      (new-chat-in! "/h" "ui")
        said    (atom [])
        runs    (atom [])
        close!  #(post! (str "/_chat/close/" ui) "/h")
        late?   #(:late? (get @@#'side-chat/closing ui))
        closes  #(count (filter (comp #{:closed} :event) (log-of ui)))]
    (with-redefs [side-chat/destroy-ms     50
                  chat-change/guard        (fn [d f] (when ((:open? d)) (f)))
                  chat-change/bar          (constantly {:change nil :publishing {}})
                  chat/note!               (fn [& _])
                  chat/note-error!         (fn [_ t] (swap! said conj t))
                  chat/reset!              (constantly true)
                  host/broadcast!          (fn [& _])
                  preview/stop!            (fn [& _])
                  lifecycle/removal-begun? (constantly false)
                  lifecycle/destroy!       (fn [& _]
                                             (let [p (promise)]
                                               (swap! runs conj p)
                                               (when-let [why @p] (throw (ex-info why {})))))]
      (close!)
      (await-until #(and (late?) (seq @said)))
      (testing "past its bound the chat says so, with the way out, and still takes nothing"
        (is (= 1 (count @said)))
        (is (str/includes? (first @said) "Close the chat again"))
        (is (str/includes? (first @said) (str "nido session:destroy :project nido " ui)))
        (is (some #{ui} (chats-shown "/h")))
        (say! ui "/h" "one more edit")
        (is (empty? @sent)))
      (testing "Close starts another destroy, and what the first one comes to is not that one's"
        (close!)
        (await-until #(= 2 (count @runs)))
        (is (= 2 (count @runs)))
        (deliver (first @runs) "the first one's reason")
        (await-until #(and (late?) (= 2 (count @said))))
        (is (contains? @@#'side-chat/closing ui) "the second close still stands")
        (is (not-any? #(str/includes? % "the first one's reason") @said)))
      (testing "it ends late: the chat is closed, once"
        (deliver (second @runs) nil)
        (await-until #(not (contains? @@#'side-chat/closing ui)))
        (is (= 1 (closes)))
        (is (not (some #{ui} (chats-shown "/h"))))))))

(deftest closing-a-ui-chat-is-refused-while-it-holds-a-change
  (let [ui      (new-chat-in! "/q" "ui")
        notes   (atom [])
        stopped (atom [])]
    (with-redefs [chat-change/guard   (fn [_ f] (f))
                  chat/note!          (fn [_ t] (swap! notes conj t))
                  chat/reset!         (fn [_] true)
                  preview/stop!       (fn [_ s] (swap! stopped conj [:preview s]))
                  lifecycle/destroy!  (fn [s _] (swap! stopped conj [:destroy s]))]
      (with-redefs [chat-change/bar (constantly {:change {:description "x" :files []} :publishing {}})]
        (post! (str "/_chat/close/" ui) "/q"))
      (is (not= :closed (:event (peek (log-of ui)))) "the chat stays open")
      (is (str/includes? (first @notes) "edit main does not have"))
      (with-redefs [chat-change/bar (constantly {:change nil :publishing {:running? true}})]
        (post! (str "/_chat/close/" ui) "/q"))
      (is (not= :closed (:event (peek (log-of ui)))))
      (with-redefs [chat-change/bar (constantly {:change nil :publishing {}})
                    chat/reset!     (constantly nil)]
        (post! (str "/_chat/close/" ui) "/q"))
      (is (not= :closed (:event (peek (log-of ui)))) "nor while its conversation will not end")
      (is (empty? @stopped))
      (testing "a close that is taken ends it, then stops its preview and destroys its session"
        (with-redefs [chat-change/bar (constantly {:change nil :publishing {}})]
          (post! (str "/_chat/close/" ui) "/q")
          (await-until #(= :closed (:event (peek (log-of ui))))))
        (is (= :closed (:event (peek (log-of ui)))))
        (is (= [[:preview ui] [:destroy ui]] @stopped))))))

(deftest a-send-that-waited-out-a-close-is-not-accepted
  (let [ui   (new-chat-in! "/s" "ui")
        lock (#'chat-change/lock-of {:project "nido" :session ui})]
    ;; A close holds the session's lock while the send, already past the request's own liveness
    ;; check, waits for it; the close is written, and only then is the lock let go.
    (.acquire lock)
    (let [send (future (say! ui "/s" "one more edit"))
          deadline (+ (System/currentTimeMillis) 3000)]
      (while (and (not (.hasQueuedThreads lock)) (< (System/currentTimeMillis) deadline))
        (Thread/sleep 5))
      (is (.hasQueuedThreads lock) "the send waits on the close")
      (#'side-chat/append! ui :closed nil)
      (#'chat-change/release-worktree! {:project "nido" :session ui})
      @send)
    (is (empty? @sent) "the conversation of a closed chat accepts nothing")))

(deftest nothing-is-written-after-a-close
  (let [id (new-chat-in! "/t" "operator")]
    (#'side-chat/append! id :closed nil)
    ;; A pin that found the chat live before the close was written.
    (#'side-chat/append! id :pinned {:path "/t"})
    (is (= :closed (:event (peek (log-of id)))))
    (is (some? (log-of id)) "the log still parses")))

(deftest a-ui-specialist-may-start-a-workstream-through-the-clutchs-command
  (with-redefs [clutch/current       (constantly [:clutch {:name "m" :home "/h/m" :machine "/h" :band [8800 8899]
                                                           :mothership? true}])
                core/nido-source-dir (constantly "/src/nido")]
    (let [i   (:instructions (#'side-chat/conversation (new-chat-in! "/i" "ui")))
          cmd "NIDO_HOME='/h/m' NIDO_MACHINE='/h' bb --config '/src/nido/bb.edn'"]
      (testing "its verbs run for the dashboard's clutch, on nido's live source"
        (is (str/includes? i (str cmd " <verb>")))
        (is (str/includes? i "never through this worktree's own bb.edn")))
      (testing "it may start a workstream when the person asks, under a session name no session has"
        (is (str/includes? i (str cmd " nido:workstream:start :project <p> <session> :brief")))
        (is (str/includes? i "When the person asks you to start a workstream"))
        (is (str/includes? i "no session has"))
        (is (not (re-find #"TUI|Operator chat" i)) "it is not sent to the person to start one"))
      (testing "and reads where one stands through the same command"
        (is (str/includes? i (str cmd " nido:workstream:show :project <p> :ws-id <id>")))
        (is (str/includes? i (str cmd " nido:workstream:list :project <p>"))))
      (testing "every other prohibition stands"
        (doseq [w ["Do not change existing workstreams, tickets, sessions, triggers or breakers"
                   "post\nnothing to Slack, Notion or GitHub" "Never push, fast-forward or move main"
                   "never record a\nlanding"]]
          (is (str/includes? i w) w)))
      (testing "it is told what the publish reference says"
        (is (str/includes? i "publish · …"))))))

;; ── the Explorer ────────────────────────────────────────────────────────────

(defn- with-projects [f]
  (with-redefs [project/list-projects (constantly {"nido" {:directory "/src/nido"}
                                                   "brian" {:directory "/src/brian"}})]
    (f)))

(deftest a-structure-page-anchors-with-the-project-it-shows
  (with-projects
    #(let [id (new-chat! "/structure?scope=brian")]
       (is (= {:path "/structure" :project "brian"} (:anchor (first (log-of id)))))
       (is (= [id] (chats-shown "/structure?scope=brian")))
       (is (empty? (chats-shown "/structure?scope=nido")) "another project's Explore tab lists it not")
       (is (= "brian" (side-chat/kept-for (slurp (str (#'side-chat/log-file id)))))
           "it is kept for the project it was pinned at")
       (is (empty? (side-chat/unseen)) "a page anchor naming a project is no workstream's"))))

(deftest a-page-writes-the-project-it-shows-into-its-location
  (with-projects
    #(let [drawn (fn [uri] (str (h/html (side-chat/panel {:uri uri :headers {"cookie" "nido-focus=nido"}} true))))
           write "{scope: &apos;"]
       (is (str/includes? (drawn "/structure") write))
       (is (str/includes? (drawn "/structure") "&apos;nido&apos;"))
       (is (< (str/index-of (drawn "/structure") write) (str/index-of (drawn "/structure") "window.nidoLocation"))
           "before the panel listens for the location changing")
       (is (not (str/includes? (drawn "/operations") write)) "a page showing no one project writes nothing"))))

(deftest a-location-changed-to-name-no-project-shows-what-a-page-drawn-there-shows
  (with-projects
    #(let [brians (new-chat! "/structure?scope=brian")
           nidos  (new-chat! "/structure?scope=nido")
           here   (fn [path cookie]
                    (:body (side-chat/handle! {:request-method :post :uri "/_chat/here"
                                               :headers (cond-> (at path) cookie (assoc "cookie" cookie))})))
           shown  (fn [markup] (map second (re-seq #"data-chat=\"([^\"]+)\"" markup)))
           write  "{scope: &apos;"]
       (doseq [[cookie id] [["nido-focus=nido" nidos] [nil brians]]]
         (let [out (here "/structure" cookie)]
           (is (= [id] (shown out)
                  (shown (str (h/html (side-chat/panel {:uri "/structure" :headers {"cookie" (str cookie)}} true))))))
           (is (str/includes? out "Explorer"))
           (is (str/includes? out write) "the project is written into the location, for the sends from it")
           (is (str/includes? out "location.pathname + location.search === &apos;/structure&apos;")
               "only while the page is still at the location the panel was redrawn for")))
       (is (not= (here "/structure" nil) (here "/structure" nil))
           "worded anew each time, so it runs again when the page comes back to that location")
       (is (= [nidos] (shown (here "/structure?scope=nido" "nido-focus=brian"))) "a named project wins")
       (is (not (str/includes? (here "/operations" nil) write))))))

(deftest an-explorer-is-offered-and-starts-only-where-a-page-shows-one-project
  (with-projects
    #(do
       (is (str/includes? (page-panel "/structure?scope=nido") "Explorer"))
       (is (not (str/includes? (page-panel "/operations") ">Explorer<")))
       (is (nil? (new-chat-in! "/operations" "explorer")) "nothing starts where no one project is shown")
       (let [before (set (chats-shown "/structure?scope=nido"))
             _      (side-chat/handle! {:request-method :post :uri "/_chat/new" :query-string "role=explorer"
                                        :headers (at "/structure?scope=nido")})
             id     (first (remove before (chats-shown "/structure?scope=nido")))]
         (is id "the Explore tab's start, by ?role=explorer")
         (is (= {:event :started :anchor {:path "/structure" :project "nido"} :role :explorer :project "nido"}
                (dissoc (first (log-of id)) :at))
             "its started entry names the project it explores")
         (let [c (#'side-chat/conversation id)]
           (testing "it reads a copy of main made for it alone, denied Bash and every edit"
             (is (fn? (:dir c)))
             (is (= ["Bash" "Edit" "Write" "MultiEdit" "NotebookEdit"] (:denied c)))
             (is (str/includes? (:instructions c) "read-only copy of the project's main")
                 "told the Explore guideline")
             (is (str/includes? (:instructions c) "The project you explore is nido")))
           (testing "closing it ends its conversation and deletes its copy"
             (let [released (atom nil)]
               (with-redefs [chat/reset! (constantly true)
                             snapshot/release! (fn [p o] (reset! released [p o]))]
                 (post! (str "/_chat/close/" id) "/structure?scope=nido"))
               (is (= ["nido" id] @released))
               (is (= :closed (:event (last (log-of id))))))))))))

(deftest an-explorer-is-pinned-to-the-explore-tab-whichever-tab-starts-it
  (with-projects
    #(doseq [tab ["/structure/establish?scope=brian" "/structure/drains?scope=brian"]]
       (let [before (set (chats-shown "/structure?scope=brian"))]
         (side-chat/handle! {:request-method :post :uri "/_chat/new" :query-string "role=explorer"
                             :headers (at tab)})
         (let [id (first (remove before (chats-shown "/structure?scope=brian")))]
           (is id (str "started from " tab ", the project's Explore tab lists it"))
           (is (= {:path "/structure" :project "brian"} (:anchor (first (log-of id)))))
           (is (empty? (chats-shown "/structure?scope=nido")) "another project's Explore tab lists it not")
           (testing "neither pinned elsewhere nor unlinked"
             (post! (str "/_chat/pin/" id) "/structure?scope=nido")
             (post! (str "/_chat/unlink/" id) "/structure?scope=brian")
             (is (= {:path "/structure" :project "brian"} (:anchor (#'side-chat/where (log-of id)))))
             (is (= "brian" (side-chat/kept-for (slurp (str (#'side-chat/log-file id))))))))))))

(deftest an-explorer-send-after-its-close-starts-nothing
  (with-projects
    #(let [before (set (chats-shown "/structure?scope=nido"))
           _      (side-chat/handle! {:request-method :post :uri "/_chat/new" :query-string "role=explorer"
                                      :headers (at "/structure?scope=nido")})
           id     (first (remove before (chats-shown "/structure?scope=nido")))
           ;; a send that found the chat live, its acceptance not yet run when the close lands
           h      (#'side-chat/chat-host id)]
       (with-redefs [chat/reset! (constantly true)
                     snapshot/release! (fn [& _])]
         (post! (str "/_chat/close/" id) "/structure?scope=nido"))
       (is (= :closed (:event (last (log-of id)))))
       (nido.ui.chat-host/handle!
        h {:request-method :post :uri (str "/_chat/c/" id "/send") :headers (at "/structure?scope=nido")
           :body (java.io.ByteArrayInputStream.
                  (.getBytes ^String (json/generate-string {"chat" {(signals-of (str "chat-" id)) {"text" "still there?"}}})))})
       (is (empty? @sent) "no turn starts, so nothing makes its copy of main again"))))

