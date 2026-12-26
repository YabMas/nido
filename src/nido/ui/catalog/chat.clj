(ns nido.ui.catalog.chat
  "The catalog's chat: which conversation the catalog talks to, the page that hosts it, and the
   requests its panel makes.

   HIDES which conversation that is — one design session of nido's, `catalog-design`, made on the
   first send and resumed after — how a picked element is worded for the agent, that the frame's
   requests are forwarded to the design session's preview, and that the frame reloads whenever
   that preview is refreshed.

   Until the design conversation exists the frame shows this dashboard's own scene page; then it shows a
   guest (`nido.ui.person-key`): the design session's
   preview, the code the agent is editing, restarted at the end of every turn. The dashboard passes that frame's requests on to it, so the
   page names no other port. The daemon's dashboard never loads that code. Where no preview answers, the
   frame is answered with how it stands, worked out as it asks, on a page that asks again by itself: no
   page is told of it. Passing requests on starts no preview: the page around the frame asks for one
   whenever the frame has loaded, with a POST, which carries the person's key.

   The change bar above the log is the session's unlanded change, with Publish and Cancel. How it
   is shown, published, rejoined onto main and thrown away — the worktree lock, the sealed
   revision, the preview refreshes that follow — is `nido.ui.chat-change`'s, the one protocol every
   editing chat runs; this namespace names its session and redraws the bar and the frame when told.

   The panel's markup is the chat block's and the page's is the catalog's; the conversation and the
   preview are the Session band's, and keeping a panel live — its stream, send, stop and permission
   answers — is `nido.ui.chat-host`'s. What this adds to the host is the picks, the frame and the
   change bar."
  (:require [cheshire.core :as json]
            [clojure.string :as str]
            [nido.libraries.ui.block :as block]
            [nido.session.chat :as chat]
            [nido.session.preview :as preview]
            [nido.ui.person-key :as person-key]
            [nido.ui.catalog :as catalog]
            [nido.ui.chat-change :as change]
            [nido.ui.chat-host :as host]
            [nido.ui.components.chat :as panel]
            [nido.ui.components.notice :as notice]
            [nido.ui.explorer-frame :as frame]
            [nido.libraries.ui.wire :as wire]
            [nido.ui.views :as views]))

(def ^:private project "nido")
(def ^:private design-session "catalog-design")
(def ^:private panel-id "catalog-chat")

(def ^:private instructions
  "What the design session's agent is told, appended to its system prompt."
  "You are the agent behind the chat panel in nido's component catalog (/_catalog). The person
reviews the dashboard's blocks there and asks you for changes. When they picked an element, their
message ends with a <nido-context> block naming the block (a function in nido.ui.components.*), the
scene (in nido.ui.catalog.scenes), the element's path from the scene's frame — one
tag.first-class:sibling-index step per level — and the markup it rendered as.

Edit the code in this worktree. Follow docs/reference/ui-principles.md, and put every class rule in
src/nido/ui/stylesheet.clj. When your turn ends, nido restarts the catalog preview the person is
looking at from this worktree as you left it, so a change shows as soon as you finish.
Keep each turn to the change asked for, and say in a sentence what you changed.

Keep the working copy's description current: at the end of every turn that changed code, run
`jj describe -m '<message>'` so it describes everything this worktree holds that main does not,
following the commit-message doctrine in CLAUDE.md. The catalog shows that description as what
Publish would land.

Between your turns the person may Publish the change or Cancel it. Publish fixes the change as it
stood and starts a new, empty change above it for you; while that lands on main through
`bb nido:land` you may keep working, and between your turns nido brings this worktree onto the new
main, dropping what landed. If that rebase conflicts with main, the conflicted files are in this
worktree for you to resolve in your next turn. Cancel throws every unlanded edit away and leaves the
worktree on main. Check `jj st` and `jj log -r 'main@origin..@'` before building on what you did
earlier.

Once a landing has run, each message's <nido-context> block carries how the last landing run of this
session's change went (\"publish · …\"), read from its kept output when the message was sent: landed
with its commit, or refused, with every refusal block bb nido:land printed — what refused it and how
to clear it — and the path of its whole output. When the person asks why a Publish did not land,
read that, and the file it names. This session's kept landing outputs, newest last, are in
publishes/nido/<this worktree's directory name>/ under nido's home ($NIDO_HOME, or ~/.nido when it
is unset).

Never push, fast-forward or move main, and never record a landing: landing is the person's own
deliberate act — Publish in the catalog, or a terminal — never a consequence of a chat message.")

(def ^:private view
  "The panel's view: every action of the panel and its change bar under /_catalog/chat. It offers
   attaching images, as the dashboard's own chat does; the host answers those requests itself."
  {:id panel-id :router (host/router "/_catalog/chat") :attach? true})

(def ^:private html host/html)

(declare desk chat-host design-chat)

(def ^:private preview-prefix
  "Where the dashboard passes requests on to the design session's preview (`preview-forward`)."
  "/_catalog/preview")

(defn- frame-src
  "Where the frame loads the scene page from: the design session's preview, a guest, once the
   conversation exists; before, and in a preview's own process, the dashboard's own."
  []
  (let [scenes "/_catalog?embed=1"]
    (if (and (chat/started? design-chat) (not (preview/previewing?)))
      (person-key/guest-address (str preview-prefix scenes))
      scenes)))

(defn- change-bar
  "The change bar as it stands: the design session's unlanded change and how the last publish
   went."
  []
  (block/render panel/change-bar panel-id (select-keys (change/bar desk) [:change :publishing])
                {} (:router view)))

(defn- bar-event []
  (wire/patch-elements-event (html (change-bar))))

(defn- reload-event
  "The event that reloads a page's frame at where it loads from now (`frame-src`), keeping the scene
   it was on. What follows the # only has to change."
  []
  (wire/patch-signals-event (json/generate-string {:catcFrame (str (frame-src) "#" (System/currentTimeMillis))})))

(defn- place-event
  "The event that tells a page where its frame loads from now, for it to go there only where it is
   elsewhere."
  []
  (wire/patch-signals-event (json/generate-string {:catcFrame (str (frame-src) "#here")})))

(defn- reload-frames!
  "Reload every open page's frame."
  []
  (host/broadcast! chat-host (reload-event)))

(def ^:private design-chat
  {:project project :session design-session :name "catalog" :role :design
   :instructions instructions :on-turn-end (fn [_] (change/after-turn! desk))})

(def ^:private desk
  "The design session as `nido.ui.chat-change` holds it: the bar is redrawn on every open page
   whenever the change moves, and every frame reloaded once a refresh of the preview ended."
  {:project    project
   :session    design-session
   :chat       design-chat
   :on-change  (fn [] (host/broadcast! chat-host (bar-event)))
   :on-preview (fn [] (reload-frames!))})

(defn- pick-ref
  "A pick as the agent reads it: its label, which the person reads on its chip — only the element
   as tag.class, since its numbered mark on the scene already says where it is — the title the
   chip shows on hover, block · scene · element, and the detail that lets the agent find the
   element in the code, where the full path is."
  [{:strs [block scene path text html]}]
  (let [el (-> (str path) (str/split #" > ") last (str/replace #":\d+$" ""))]
  {:label  el
   :title  (str block " · " scene " · " el)
   :detail (str "Selected in nido's component catalog.\n"
                "block: " block " (a function in nido.ui.components.*)\n"
                "scene: " scene " (in nido.ui.catalog.scenes)\n"
                "element path from the scene's frame: " path "\n"
                (when (seq text) (str "its text: " text "\n"))
                "it rendered as: " html)}))

(defn- parse-picks
  "The picks signal's JSON text as a vector of string-keyed maps; empty when absent or not an
   array of objects."
  [text]
  (let [v (try (some-> text not-empty json/parse-string) (catch Exception _ nil))]
    (if (and (sequential? v) (every? map? v)) (vec v) [])))

(defn- posted-picks
  "The picks a request posted through the panel's action `k`, read by the panel's decoder; nil
   when the decoder refused the body, which its caller acts on not at all."
  [k req]
  (when-let [fields (:ok (host/decode k panel-id req))]
    (parse-picks (:picks fields))))

(defn- picks-event [ps]
  (wire/patch-elements-event
   (html (host/part view :picks {:picks (mapv #(select-keys (pick-ref %) [:label :title]) ps)}))))

(def ^:private chat-host
  (assoc (host/host design-chat view ["_catalog" "chat"]
                    (fn [{:keys [fields]}]
                      ;; read under the worktree lock the send is accepted in
                      (into (mapv pick-ref (parse-picks (:picks fields))) (change/outcome-refs desk))))
         ;; A sent message took its picks with it.
         :on-sent (fn [] [(wire/patch-signals-event (host/signals-patch panel-id {:picks "[]"}))
                          (picks-event [])])
         ;; A send waits while a seal or a rejoin holds the worktree; a landing never refuses one.
         :guard   (fn [f] (change/guard desk f))
         ;; A dashboard restarted after a landing rejoins the worktree when the catalog is opened. A
         ;; page that was not listening when the frame moved is told where it is now.
         :opening (fn [] (change/rejoin! desk) [(bar-event) (place-event)])))

(defn- unpick [req i]
  (if-let [ps (posted-picks :unpick req)]
    (let [kept (vec (keep-indexed (fn [j p] (when (not= j i) p)) ps))]
      (host/sse (wire/patch-signals-event (host/signals-patch panel-id {:picks (json/generate-string kept)}))
                (picks-event kept)))
    (host/sse)))

(defn ^{:malli/schema [:=> [:cat :map] :boolean]}
  of-the-scenes?
  "Whether request `req` is one the catalog's scene page makes: the page itself, Datastar's script
   beside it, or a control's post to the dead end; its styles and pictures are in the page. A preview
   is a whole dashboard, and nothing else of it is its frame's to ask. Pure."
  [{:keys [uri request-method query-string]}]
  (let [path (str uri)]
    (boolean
     (case request-method
       :get  (or (= wire/bundle-path path)
                 (and (= "/_catalog" path) (contains? (set (str/split (str query-string) #"&")) "embed=1")))
       :post (and (re-find #"^/_catalog/nowhere(/|$)" path)
                  (not (re-find #"(?i)/(\.|%2e){1,2}(/|$)" path)))
       false))))

(defn ^{:malli/schema [:=> [:cat :map :string] [:maybe :map]]}
  preview-forward
  "A GET or POST the scene page makes under /_catalog/preview/ (`of-the-scenes?`), answered by the
   design session's preview as the request for the rest of its path; the page itself, where no preview
   answers, by one saying how it stands, which asks again by itself. nil for any other, and in a
   preview's own process. `nido` is what a command of nido's is typed as on the machine the clutch
   runs on."
  [{:keys [uri] :as req} nido]
  (when (str/starts-with? (str uri) (str preview-prefix "/"))
    (let [asked (assoc req :uri (subs uri (count preview-prefix)))]
      (when (of-the-scenes? asked)
        (let [answer (preview/forward! project design-session asked)]
          (person-key/passed-on
           req
           (if (and answer (not (:asked answer)) (= "/_catalog" (:uri asked)))
             (frame/notice (notice/preview-standing (preview/standing project design-session)
                                                    (boolean (:busy? (chat/transcript design-chat)))
                                                    nido)
                           true)
             answer)))))))

(defn ^{:malli/schema [:=> [:cat [:maybe :string] [:=> [:cat] :map]] :string]}
  page
  "/_catalog: the scene page alone when it is the frame (`embed=1`), else the catalog with its
   chat — closed, unless the query string says `chat=1` — inside the dashboard's page chrome.
   `chrome` returns that chrome's context (see `nido.ui.views/shell`); it is called only for the
   page around the frame, so a frame reload never pays for it."
  [query-string chrome]
  (let [params (set (str/split (str query-string) #"&"))]
    (if (params "embed=1")
      (catalog/catalog-page query-string)
      (views/shell (assoc (chrome) :title "UI Catalog" :bleed? true)
                   (list (catalog/chat-page (chat/transcript design-chat) (frame-src) view
                                            (boolean (params "chat=1"))
                                            (change-bar))
                         [:span {:hidden true
                                 "data-on:nidoframe__window" "@post('/_catalog/chat/preview')"}])))))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :map]]}
  handle!
  "One request under /_catalog/chat — the stream, a send, a cancel, a reset, a permission answer,
   the chips for the posted picks, removing one pick, starting the preview, a publish or a revert; nil
   for any other. A reset leaves the design session's change as it is, but ends its preview, and until
   the next send the frame is this dashboard's own."
  [{:keys [uri request-method] :as req}]
  (let [segs (vec (remove str/blank? (str/split (str uri) #"/")))]
    (or (when-let [answer (host/handle! chat-host req)]
          ;; a conversation that has ended takes its preview with it, off the request
          (when (and (= [:post "reset"] [request-method (get segs 2)]) (not (chat/started? design-chat)))
            (reload-frames!)
            (future (try (change/guard desk #(when-not (chat/started? design-chat) (preview/stop! project design-session)))
                         (catch Exception e (binding [*out* *err*] (println "catalog · preview not stopped:" (ex-message e)))))))
          answer)
        (when (= ["_catalog" "chat"] (take 2 segs))
          (case [request-method (get segs 2)]
            [:post "picks"]   (if-let [ps (posted-picks :sync-picks req)] (host/sse (picks-event ps)) (host/sse))
            [:post "unpick"]  (if-let [i (some-> (get segs 3) parse-long)]
                                (unpick req i)
                                {:status 404 :body ""})
            [:post "publish"] (do (change/publish! desk (some->> (:query-string req) (re-find #"(?:^|&)rev=([0-9a-f]+)") second))
                                  {:status 204})
            [:post "revert"]  (do (change/revert! desk) {:status 204})
            ;; the page's frame has loaded, whatever it shows
            [:post "preview"] (do (when (chat/started? design-chat) (change/ensure-preview! desk)) {:status 204})
            {:status 404 :body ""})))))
