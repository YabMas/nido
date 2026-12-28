(ns nido.ui.components.chat
  "A conversation with an agent, as a side panel: a bar with its toggle, then its transcript, the
   state of the running turn, and the composer; and beside it, the bar saying what the
   conversation changed that main does not have.

   Registered with the UI library as two blocks: `panel`, the conversation, and `change-bar`, its
   unlanded change. Both render over props and the page's router, and every control is an action
   one of them declares, so the panel names no URL and no posted field of its own: a host routes
   the actions and reads a post back through `decode`.

   HIDES how a transcript reads — the order of its items, the turn's status row, how a reply
   streams, reasoning and tool calls disclosed, the permission prompt's buttons, the composer and
   its pick chips. Reads nothing: it takes a transcript value (`nido.acp.transcript` describes
   it, and this namespace reads only that).

   A stream keeps a panel live by patching its parts — an item, the status row, the chips, the
   staged images, the whole log. The panel renders one of them alone when its props name it in
   `:part` (`:item` with the item in `:item`), on the same instance, so the part carries the names
   the whole panel gives it and the patch lands in place.

   Disclosure follows what is happening: a thought is open while it streams and collapsed once it
   is finished; a tool call is collapsed unless it failed. The status row names the turn's phase
   from the transcript alone; the seconds it shows are counted by the browser from the turn's
   start, which the transcript carries.

   A panel with `:attach?` also offers attaching images — a picker, paste into the text box, drop
   onto the panel — each uploaded as it is chosen, raw, by the browser's own fetch, to where the
   router sends `:attach`; the images staged so far are the host's, rendered by `attachments` and
   patched in by the stream. Images, staged or sent, are only ever `<img>`s naming the router's
   `:image` of their digest: no image's bytes are in the panel's markup.

   A panel given `:roles` offers them as a choice beside New chat. The chosen role travels with New
   chat, and a composer's message carries its own `:role` signal, read only where that message
   starts a chat; each listed chat's row names its role. What a role is, and what it
   does, is its host's — the block only shows the roles it is given and carries the choice.

   The composer's page state is the panel's signals — the draft (`:text`), the picks (`:picks`, a
   JSON array, each pick `{block scene path label}` and whatever else its host keeps), whether a
   turn is running (`:busy`), whether the side panel is open (`:open`), whether New
   conversation is asking (`:reset`) and the role chosen for a chat to start (`:role`) — seeded by
   the panel's morph contract, so a patch never resets them. Send and Stop switch on the busy signal, so a turn starting or ending never
   re-renders the composer and never loses a draft or a pick."
  (:require [clojure.string :as str]
            [nido.libraries.ui.action :as action]
            [nido.libraries.ui.block :as block]
            [nido.ui.components.control :as c]
            [nido.libraries.ui.names :as names]
            [nido.ui.markdown :as md]))

(def ^:private scope
  "The panel's scope: what every name it derives, and the change bar's reach to its busy signal,
   are derived under."
  :chat)

(def ^:private panel-actions
  {:send       [:post :send {:text  [:signal :text :string]
                             :picks [:signal :picks :string {:optional true}]
                             ;; The role a chat this message starts is in; read only there.
                             :role  [:signal :role :string {:optional true}]}]
   :cancel     [:post :cancel {}]
   :reset      [:post :reset {}]
   :stream     [:get :stream {}]
   :answer     [:post :permission {}]
   :unpick     [:post :unpick {:picks [:signal :picks :string]}]
   :unattach   [:post :unattach {}]
   :sync-picks [:post :picks {:picks [:signal :picks :string]}]
   ;; A panel listing several conversations: each by its `:chat` param.
   :open-chat  [:post :open {}]
   :pin        [:post :pin {}]
   :unlink     [:post :unlink {}]
   :close      [:post :close {}]
   :new-chat   [:post :new {:role [:signal :role :string {:optional true}]}]})

;; ---------------------------------------------------------------------------
;; Items

(def ^:private tool-status
  "A tool call's status as its mark: a glyph, the class that colours it, and its words."
  {:pending     ["○" "chat-st-waiting" "waiting to run"]
   :in-progress ["●" "chat-st-running" "running"]
   :completed   ["✓" "chat-st-ok" "done"]
   :failed      ["✗" "chat-st-failed" "failed"]})

(defn- tool-item [{:keys [title status body diffs]}]
  (let [[glyph cls words] (tool-status status (tool-status :pending))]
    [:details.chat-tool (when (= :failed status) {:open true})
     [:summary [:span {:class (str "chat-st " cls) :title words} glyph]
      [:span.chat-tool-t title]]
     (when (seq body) [:pre.chat-tool-out body])
     (for [{:keys [path old new]} diffs]
       [:div.chat-diff
        [:div.chat-diff-path path]
        (when (seq old) [:pre.chat-diff-old old])
        [:pre.chat-diff-new new]])]))



(defn- permission-item [{:keys [title options answer] item-id :id} {:keys [action]}]
  (if answer
    [:div.chat-perm.answered
     [:span.chat-st.chat-st-ok {:title "answered"} "✓"]
     [:span.chat-perm-t title]
     [:span.chat-perm-a (or (some #(when (= answer (:id %)) (:name %)) options) answer)]]
    [:div.chat-perm
     [:p.chat-perm-q title]
     (into [:div.chat-perm-opts]
           (for [{oid :id oname :name kind :kind} options]
             (c/button {:emphasis (case kind
                                    (:allow_once :allow_always) :primary
                                    (:reject_once :reject_always) :danger
                                    :default)
                        "data-on:click" (action :answer {:params {:item item-id :option oid}})}
                       oname)))]))

(defn- sent-picks
  "The picks a sent message carried, numbered as the person numbered them."
  [refs]
  (when (seq refs)
    (into [:ol.chat-picks.sent]
          (map-indexed (fn [i {:keys [label title]}]
                         [:li.chat-pick {:title (or title label)} [:span.chat-pick-n (inc i)]
                          [:span.chat-pick-l label]])
                       refs))))

(defn- sent-images
  "The images a sent message carried, as thumbnails that open the image itself — on a panel that
   offers attaching; one that does not shows none."
  [images {:keys [props router]}]
  (when (and (:attach? props) (seq images))
    (into [:div.chat-imgs]
          (for [{:keys [digest]} images
                :let [src (router :image {:digest digest})]]
            [:a {:href src :target "_blank" :rel "noopener"}
             [:img.chat-img {:src src :alt "Attached image" :loading "lazy"}]]))))

(defn- item-attrs
  "The attrs of one transcript item: a part of its own, named by the item's transcript id, which
   is what lets a stream morph it in place."
  [{:keys [id]} item]
  (assoc (names/part-attrs scope id (keyword (str "item-" (:id item)))) "data-part" "item"))

(defn- render-item [kit item]
  (let [a (item-attrs kit item)]
    (case (:kind item)
      :user       [:div.chat-msg.chat-you a
                   (sent-picks (:refs item))
                   (sent-images (:images item) kit)
                   (md/render (:text item))]
      :agent      [:div.chat-msg.chat-agent a
                   (md/render (:text item))
                   (when (:streaming? item) [:span.chat-caret {:title "writing"} "▍"])]
      :thought    [:details.chat-thought (cond-> a (:streaming? item) (assoc :open true))
                   [:summary (if (:streaming? item) "Thinking…" "Thought")]
                   [:div.chat-thought-text (md/render (:text item))]]
      :tool       [:div a (tool-item item)]
      :permission [:div a (permission-item item kit)]
      :error      [:div.chat-err a [:span.chat-st.chat-st-failed {:title "failed"} "⚠"]
                   [:span (:text item)]]
      :note       [:p.chat-note a (:text item)]
      [:div a])))

;; ---------------------------------------------------------------------------
;; The turn's status

(defn- phase
  "What a running turn is doing now, read off its transcript: nothing yet is waiting, a request
   still unanswered anywhere in the turn is asking, a tool call still pending or running anywhere
   in it is running, and otherwise the newest item decides."
  [{:keys [items]}]
  (let [turn    (reverse (take-while #(not= :user (:kind %)) (reverse items)))
        latest  (last turn)
        asking  (some #(and (= :permission (:kind %)) (nil? (:answer %))) turn)
        running (last (filter #(and (= :tool (:kind %)) (#{:pending :in-progress} (:status %))) turn))]
    (cond
      (nil? latest)                                              [:waiting "Waiting for the agent"]
      asking                                                     [:asking "Waiting for your answer"]
      running                                                    [:running (str "Running " (:title running))]
      (and (= :thought (:kind latest)) (:streaming? latest))     [:thinking "Thinking"]
      (and (= :agent (:kind latest)) (:streaming? latest))       [:writing "Writing"]
      :else                                                      [:working "Working"])))

(def ^:private elapsed-js
  "Time since the turn started, written into the element as 42s or 3m 07s — counted here because
   the panel reads no clock."
  "var s = Math.max(0, Math.round((Date.now() - Number(el.dataset.since)) / 1000)); el.textContent = s < 60 ? s + 's' : Math.floor(s / 60) + 'm ' + String(s % 60).padStart(2, '0') + 's'")


(defn- render-status [{:keys [part]} {:keys [busy? started-at] :as transcript}]
  [:div.chat-status (merge (part :status) {:role "status" :aria-live "polite"})
   (when busy?
     (let [[ph label] (phase transcript)]
       (list [:span {:class (str "chat-spin chat-spin-" (name ph)) :aria-hidden "true"}]
             [:span.chat-status-l {:title label} label]
             (when started-at
               [:span.chat-elapsed {:data-since (str started-at)
                                    "data-init" elapsed-js
                                    "data-on-interval__duration.1s" elapsed-js}]))))])

;; ---------------------------------------------------------------------------
;; The composer

(defn- render-picks [{:keys [part action]} ps]
  (into [:div.chat-picks (part :picks)]
        (map-indexed (fn [i {:keys [label title]}]
                       [:span.chat-pick {:title (or title label)}
                        [:span.chat-pick-n (inc i)]
                        [:span.chat-pick-l label]
                        (c/icon-button {:label "Remove" :class "chat-pick-x"
                                        "data-on:click" (action :unpick {:params {:index i}})}
                                       "✕")])
                     ps)))

(defn- render-attachments [{:keys [part action router]} images]
  (into [:div.chat-attachments (part :attachments)]
        (for [{:keys [digest]} images]
          [:span.chat-att
           [:img {:src (router :image {:digest digest}) :alt "Image to send"}]
           (c/icon-button {:label "Remove image" :class "chat-att-x"
                           "data-on:click" (action :unattach {:params {:digest digest}})}
                          "✕")])))

(def ^:private attach-types
  "The media types the browser offers to upload: the ones the agent accepts. The host checks the
   bytes again; this only spares an upload that would be refused."
  ["image/png" "image/jpeg" "image/gif" "image/webp"])

(def ^:private attach-max-bytes
  "The largest image the browser uploads; the host refuses anything larger again."
  (* 5 1024 1024))

(def ^:private attach-js
  "How images reach the host: chosen in the picker, pasted into the text box or dropped on the
   panel, each is checked for type and size here, then posted raw, one at a time, to the attach
   route. A refusal — here, or the host's answer — is said in the composer's error line and
   touches nothing else; an accepted one comes back to every page as the host's chips.

   No `$` or `@` in it: Datastar would read either as a signal or an action."
  "(function(box){
  if (box._chatAttach) return; box._chatAttach = true;
  var url = box.dataset.attachUrl, max = Number(box.dataset.attachMax), types = box.dataset.attachTypes.split(' ');
  var err = box.querySelector('.chat-attach-err'), panel = box.closest('.chat') || box;
  var input = box.querySelector('input[type=file]'), text = box.querySelector('textarea');
  function say(t){ err.textContent = t || ''; }
  async function upload(files){
    say('');
    for (var i = 0; i < files.length; i++) {
      var f = files[i], name = f.name || 'The image';
      if (types.indexOf(f.type) < 0) { say(name + ' is not an image the agent accepts: PNG, JPEG, GIF or WebP.'); continue; }
      if (f.size > max) { say(name + ' is larger than 5 MB.'); continue; }
      try {
        var r = await fetch(url, {method: 'POST', headers: {'Content-Type': f.type}, body: f});
        if (!r.ok) say(await r.text());
      } catch (e) { say(name + ' could not be uploaded.'); }
    }
  }
  function files(dt){ return dt && dt.files ? Array.prototype.slice.call(dt.files) : []; }
  box.querySelector('.chat-attach').addEventListener('click', function(){ input.click(); });
  input.addEventListener('change', function(){ var fs = files(input); input.value = ''; upload(fs); });
  text.addEventListener('paste', function(e){ var fs = files(e.clipboardData); if (fs.length) { e.preventDefault(); upload(fs); } });
  panel.addEventListener('dragover', function(e){
    if (e.dataTransfer && Array.prototype.indexOf.call(e.dataTransfer.types, 'Files') >= 0) { e.preventDefault(); panel.classList.add('chat-drop'); } });
  panel.addEventListener('dragleave', function(e){ if (!panel.contains(e.relatedTarget)) panel.classList.remove('chat-drop'); });
  panel.addEventListener('drop', function(e){
    panel.classList.remove('chat-drop');
    var fs = files(e.dataTransfer); if (fs.length) { e.preventDefault(); upload(fs); } });
})(el)")


(defn- role-choice
  "The choice of role for a chat about to start, among `roles` (`[value label]` each), bound to the
   panel's role signal."
  [{:keys [signal]} roles]
  (c/dropdown {:class "chat-role" "data-bind" (signal :role) :aria-label "Role of the chat to start"
             :title "What the agent of the chat you start is: what it is told, and where it works"}
            roles))

(defn- render-composer [{:keys [props part signal action router] :as kit}]
  (let [{:keys [attach? picks staged]} props
        busy (signal :busy)]
    [:div.chat-compose (cond-> (part :compose)
                         attach? (assoc "data-attach-url" (router :attach nil)
                                        "data-attach-max" (str attach-max-bytes)
                                        "data-attach-types" (str/join " " attach-types)
                                        "data-init" attach-js))
     (render-picks kit (or picks []))
     (when attach?
       (list (render-attachments kit (or staged []))
             [:p.chat-attach-err (merge (part :attach-err) {:role "alert"})]))
     ;; The attach control leads the field and Send/Stop follows it, on one line: the field
     ;; keeps the house look, and nothing is drawn over the text the person is writing.
     [:div.chat-field
      (when attach?
        (list (c/file-input {:accept (str/join "," attach-types) :multiple true})
              (c/icon-button {:label "Attach a file — or paste or drop one" :class "chat-attach"}
                             "+")))
      (c/textarea {"data-bind" (signal :text) :rows 3 :placeholder "Message the agent"
                   :aria-label "Message the agent"
                   "data-on:keydown" (str "if (!$" busy " && evt.key === 'Enter' && !evt.shiftKey && !evt.isComposing) "
                                          "{ evt.preventDefault(); " (action :send) " }")})
      [:div.chat-actions
       (c/button {:emphasis :primary "data-show" (str "!$" busy) "data-on:click" (action :send)} "Send")
       (c/button {"data-show" (str "$" busy) "data-on:click" (action :cancel)} "Stop")]]]))

;; ---------------------------------------------------------------------------
;; The log

(def ^:private scroll-js
  "How the log scrolls — brian's chat model, for a log that scrolls itself:

   - It opens at the bottom, and follows new content there until the person scrolls.
   - A message the person sends is pinned to the top of the log, and the log keeps room below
     the newest message (`--chat-tail`, under `.chat-log::after`) so the reply grows into the
     space under it rather than pushing it away. The room shrinks as the reply fills it, so the
     log never scrolls past the reply's end.
   - The person's own wheel, touch or scroll ends following and the pin; only a scroll this code
     made is not theirs.

   No `$` or `@` in it: Datastar would read either as a signal or an action."
  "(function(log){
  if (log._chatScroll) return;
  var st = log._chatScroll = {follow: true, until: 0};
  var MARGIN = 8;
  function mine(ms){ st.until = Math.max(st.until, Date.now() + ms); }
  function newest(){ var ys = log.querySelectorAll('.chat-you'); return ys.length ? ys[ys.length - 1] : null; }
  function topOf(m){ return m.getBoundingClientRect().top - log.getBoundingClientRect().top + log.scrollTop; }
  function room(){
    var m = newest(), last = log.lastElementChild;
    if (!m || !last) { log.style.removeProperty('--chat-tail'); return; }
    var below = last.getBoundingClientRect().bottom - m.getBoundingClientRect().top;
    var gap = parseFloat(getComputedStyle(log).rowGap) || 0;
    log.style.setProperty('--chat-tail', Math.max(0, log.clientHeight - below - gap - MARGIN) + 'px');
  }
  function bottom(){ mine(80); log.scrollTop = log.scrollHeight; }
  function pin(m){ st.follow = false; room(); mine(600); log.scrollTo({top: topOf(m) - MARGIN, behavior: 'smooth'}); }
  function release(){ st.follow = false; }
  log.addEventListener('wheel', release, {passive: true});
  log.addEventListener('touchmove', release, {passive: true});
  log.addEventListener('scroll', function(){ if (Date.now() >= st.until) release(); }, {passive: true});
  new MutationObserver(function(ms){
    var sent = null;
    ms.forEach(function(r){ r.addedNodes.forEach(function(n){
      if (n.nodeType === 1 && n.classList.contains('chat-you') && n === log.lastElementChild) sent = n; }); });
    if (sent) { pin(sent); return; }
    room();
    if (st.follow) bottom();
  }).observe(log, {childList: true, subtree: true, characterData: true});
  if (window.ResizeObserver) new ResizeObserver(function(){ room(); if (st.follow) bottom(); }).observe(log);
  room(); bottom();
})(el)")


(defn- render-log [{:keys [part] :as kit} items]
  (into [:div.chat-log (assoc (part :log) "data-init" scroll-js)] (map #(render-item kit %) items)))

;; ---------------------------------------------------------------------------
;; The panel

(defn- panel-icon
  "A right-hand panel glyph with a chevron drawn by `chevron` (an SVG path): pointing in, the
   panel opens; pointing out, it closes. The toggle stacks both and fades between them."
  [cls chevron]
  [:svg {:class cls :viewBox "0 0 24 24" :fill "none" :stroke "currentColor"
         :stroke-width "2" :stroke-linecap "round" :stroke-linejoin "round" :aria-hidden "true"}
   [:rect {:width "18" :height "18" :x "3" :y "3" :rx "2"}]
   [:path {:d "M15 3v18"}]
   [:path {:d chevron}]])

(defn- glyph
  "A glyph in the panel's icon form — 24 units, stroked, no fill — drawn by the SVG paths `ds`."
  [cls & ds]
  (into [:svg {:class cls :viewBox "0 0 24 24" :fill "none" :stroke "currentColor"
               :stroke-width "2" :stroke-linecap "round" :stroke-linejoin "round" :aria-hidden "true"}]
        (map (fn [d] [:path {:d d}]) ds)))

(def ^:private pin-glyph
  (glyph "chat-i-pin" "M12 17v5"
         "M9 10.76a2 2 0 0 1-1.11 1.79l-1.78.9A2 2 0 0 0 5 15.24V16a1 1 0 0 0 1 1h12a1 1 0 0 0 1-1v-.76a2 2 0 0 0-1.11-1.79l-1.78-.9A2 2 0 0 1 15 10.76V7a1 1 0 0 1 1-1 2 2 0 0 0 0-4H8a2 2 0 0 0 0 4 1 1 0 0 1 1 1z"))

(def ^:private pin-off-glyph
  (glyph "chat-i-pin-off" "M12 17v5" "M15 9.34V7a1 1 0 0 1 1-1 2 2 0 0 0 0-4H7.89" "m2 2 20 20"
         "M9 9v1.76a2 2 0 0 1-1.11 1.79l-1.78.9A2 2 0 0 0 5 15.24V16a1 1 0 0 0 1 1h11"))

(def ^:private close-glyph (glyph "chat-i-x" "M18 6 6 18" "m6 6 12 12"))

(def ^:private row-status
  "What a conversation's row says of it, when anything: its mark, and the mark's words."
  {:busy   ["chat-spin" "Working"]
   :asking ["chat-spin chat-spin-asking" "Waits on your answer"]
   :unseen ["chat-dot" "Finished since you last looked"]})

(defn- render-row
  "One conversation of several: a full-width row naming it and its role, its mark, and its pin
   control — a pin on one pinned here, which unlinks it, a struck pin on one that follows the
   person, which pins it here, and none on one that `stays?` where it is — then, when it is the
   open one, its conversation beneath."
  [{:keys [action]} {:keys [id label role where pinned? stays? status open? body]}]
  (let [[mark words] (row-status status)]
    [:div.chat-row {:class (when open? "open") :data-chat id}
     [:div.chat-row-head
      (c/quiet-button {:class "chat-row-title" :aria-expanded (str (boolean open?))
                       "data-on:click" (action :open-chat {:params {:chat id}})}
                      (when mark [:span {:class mark :title words :aria-label words}])
                      [:span.chat-row-label label]
                      [:span.chat-row-role role]
                      (when where [:span.chat-row-where where]))
      (when-not stays?
        (c/icon-button {:class "chat-pin"
                        :aria-pressed (str (boolean pinned?))
                        :title (if pinned? "Pinned to this place — unlink it to take it with you"
                                   "Follows you — pin it to this place")
                        :label (if pinned? "Unlink this chat" "Pin this chat here")
                        "data-on:click" (action (if pinned? :unlink :pin) {:params {:chat id}})}
                       (if pinned? pin-glyph pin-off-glyph)))
      (c/icon-button {:class "chat-close" :label "Close this chat"
                      "data-on:click" (action :close {:params {:chat id}})}
                     close-glyph)]
     (when open? body)]))

(def ^:private open-preview-js
  "Open the preview the pressed button names (data-preview) in a tab of its own: the tab first, while
   the press still lets a page open one, cut off from this page; then the preview asked for, whose
   answer is its address, or why there is none."
  "((b) => {
  const w = window.open('about:blank', '_blank');
  if (!w) return;
  w.opener = null;
  w.document.body.textContent = 'Starting the preview…';
  fetch(b.dataset.preview, {method: 'POST'})
    .then(async (r) => { const t = await r.text(); if (r.ok) w.location.replace(t); else w.document.body.textContent = t; })
    .catch(() => { w.document.body.textContent = 'The dashboard did not answer.'; });
})(el)")

(defn- render-section
  "The conversation alone — the bar its host gives it and a link to its preview when it has one,
   then its log, the turn's status and the composer — as the instance's root, for a panel listing
   several to set beneath a row."
  [{:keys [props part action] :as kit}]
  (let [{:keys [transcript extra bar preview]} props]
    (into [:section.chat (cond-> (part :root)
                           (:live? props) (assoc "data-init" (action :stream {:cleanup? true})))
           bar
           (when preview
             [:p.chat-preview
              (c/button {:title "The pages as this chat's code draws them, in a tab of their own"
                         :data-preview preview
                         "data-on:click" open-preview-js}
                        "Open the preview ↗")
              [:span "A preview only reads: nothing pressed there acts."]])
           (render-log kit (:items transcript))
           (render-status kit transcript)
           (render-composer kit)]
          extra)))

(defn- render-side
  [{:keys [props part signal action] :as kit}]
  (let [{:keys [transcript open? heading reset? bar top extra chats busy-of roles]} props
        open    (signal :open)
        busy    (if busy-of (names/signal scope busy-of :busy) (signal :busy))
        confirm (signal :reset)
        asking  (str "$" confirm " && !$" busy)]
    (-> [:aside.chat-side (merge (part :root)
                                 {:class (not-empty (str/join " " (cond-> [] (:boxed? props) (conj "boxed") open? (conj "open"))))
                                  :aria-label "Chat with the agent"
                                  "data-class:open" (str "$" open)})
         (into [:div.chat-side-bar
                (c/icon-button (merge (part :toggle)
                                      {:class "chat-toggle"
                                       :title "Chat with the agent (⌘I)" :label "Chat with the agent"
                                       :aria-expanded (str (boolean open?))
                                       "data-attr:aria-expanded" (str "$" open)
                                       "data-on:click" (str "$" open " = !$" open)
                                       "data-class:busy" (str "$" busy)})
                               (panel-icon "chat-i-open" "m10 15-3-3 3-3")
                               (panel-icon "chat-i-close" "m8 9 3 3-3 3")
                               [:span.chat-spin {:aria-hidden "true"}])
                [:h1 (when reset? {"data-show" (str "!(" asking ")")}) (or heading "Chat")]
                (when reset?
                  (c/button {:class "chat-new" :title "Start a new conversation"
                             "data-show" (str "!$" confirm " && !$" busy)
                             "data-on:click" (str "$" confirm " = true")}
                            "New conversation"))
                (when reset?
                  [:div.chat-new-ask {"data-show" asking}
                   [:span "Start over? This conversation can't be brought back."]
                   (c/button {"data-on:click" (str "$" confirm " = false")} "Back")
                   (c/button {:emphasis :danger "data-on:click" (str "$" confirm " = false; " (action :reset))}
                             "Start over")])
                (when (and chats (seq roles))
                  (role-choice kit roles))
                (when chats
                  (c/button {:class "chat-new" :title "Start another chat, pinned to this place"
                             "data-on:click" (action :new-chat)}
                            "New chat"))]
               bar)]
        (into top)
        (conj (if chats
                (into [:div.chat-stack (part :stack)]
                      (if (seq chats) (map #(render-row kit %) chats) [(:empty props)]))
                (into [:section.chat (cond-> (part :panel)
                                       (:live? props) (assoc "data-init" (action :stream {:cleanup? true})))
                       (render-log kit (:items transcript))
                       (render-status kit transcript)
                       (render-composer kit)]
                      extra)))
        (cond-> chats (into extra)))))

(defn- render-panel
  "The side panel, the conversation alone (`:bare?`), or the one part of it `:part` names — what a
   stream patches in place."
  [{:keys [props] :as kit}]
  (let [{:keys [transcript picks staged item]} props]
    (case (:part props)
      :log         (render-log kit (:items transcript))
      :item        (render-item kit item)
      :status      (render-status kit transcript)
      :picks       (render-picks kit (or picks []))
      :attachments (when (:attach? props) (render-attachments kit (or staged [])))
      (if (:bare? props) (render-section kit) (render-side kit)))))

;; ---------------------------------------------------------------------------
;; The change bar

(defn- first-line [s] (some-> s str/trim not-empty str/split-lines first))

(defn- landing-line
  "The latest landing, as `nido.coordinator.control/latest-landing` answers it, in one line; nil for
   none."
  [{:keys [landing waits unreadable]}]
  (let [short (fn [c] [:code (subs c 0 (min 12 (count c)))])]
    (cond
      unreadable
      [:p.chat-change-refused {:role "alert"} "The latest landing cannot be read: " unreadable]

      (= :owed (:state landing))
      [:p.chat-change-status {:role "status"} "The dashboard restarts onto " (short (:commit landing))
       (if (seq waits) (str " · waiting for " (str/join "; " waits)) " now") "."]

      (= :running (:state landing))
      [:p.chat-change-done {:role "status"} "The dashboard runs " (short (:commit landing))
       " since " (:since landing) "."])))

(defn- files-summary
  "A change's files folded away under `label`."
  [label files]
  (let [n (count files)]
    [:details.chat-change-files
     [:summary (str n (if (= 1 n) " file" " files") " " label)]
     [:ul (for [{:keys [path status]} files]
            [:li [:span.chat-change-st (name status)] " " [:code path]])]]))

(defn- landing-summary
  "The change a publish sealed (`{:description :files}`), its files folded away under `label`; nil
   for none."
  [label landing]
  (when landing
    (list (files-summary label (:files landing))
          [:p.chat-change-desc (or (first-line (:description landing)) [:em "Not described."])])))

(defn- refusal-blocks
  "Each refusal block of a landing run's output, every line as printed, then where its whole output
   is kept."
  [blocks log]
  (list
   (for [b blocks] [:pre.chat-change-block (str/join "\n" b)])
   [:p.chat-change-kept "Full output: " [:code log]]))

(defn- outcome-lines
  "How the last landing run went (`nido.ui.chat-change/read-outcome`, with its `:log`), as the bar
   says it: published, with what failed after the push and an upgrade of the services that did not
   complete; not known whether it published; not published, with every refusal block; or no end
   recorded yet. Where the landing recorded no exit of its own, how its Job ended (`:core-end`)
   stands in the exit's place."
  [{:keys [blocks exit pushed failed upgrade log core-end unknown?]} landing]
  (let [short    (fn [c] [:code (subs c 0 (min 12 (count c)))])
        upgraded (when upgrade
                   (list [:p.chat-change-refused {:role "alert"} "The services were not put onto it: " (:words upgrade)]
                         [:p.chat-change-kept "The upgrade's output: " [:code (:log upgrade)]]))]
    (cond
      (and pushed (= 0 exit))
      (list [:p.chat-change-done {:role "status"} "Published " (short pushed) " to main."]
            (landing-summary "landed" landing)
            upgraded)

      pushed
      (list [:p.chat-change-done {:role "status"} "Published " (short pushed) " to main."]
            (landing-summary "landed" landing)
            [:p.chat-change-refused {:role "alert"} "What followed the push did not complete"
             (when failed (str ": " failed)) " (" (or core-end (str "exit " exit)) ")."]
            (refusal-blocks blocks log)
            upgraded)

      unknown?
      (list [:p.chat-change-refused {:role "alert"} "Whether this landing published is not known: " core-end "."]
            (refusal-blocks blocks log))

      exit
      (list [:p.chat-change-refused {:role "alert"} "Not published"
             (cond core-end     (str ": " core-end ".")
                   (seq blocks) ":"
                   :else        (str ": bb nido:land exited " exit "."))]
            (refusal-blocks blocks log))

      :else
      (list [:p.chat-change-status {:role "status"} "The last landing has recorded no end yet."]
            [:p.chat-change-kept "Its output: " [:code log]]))))

(defn- render-change-bar
  [{:keys [id props part signal action]}]
  (let [{:keys [change publishing]} props
        {:keys [running? step landing refused reverted? restart outcome]} publishing
        busy      (names/signal scope id :busy)
        confirm   (signal :confirm)
        desc      (first-line (:description change))
        conflicts (seq (:conflicts change))
        held      (or running? (nil? desc) conflicts)
        asking    (fn [v] (str "$" confirm " === " (action/js-string v)))
        publish   (action :publish {:query (if-let [rev (:rev change)] {:rev rev} {})})]
    [:section.chat-change (part :root)
     (cond
       running?
       (list
        [:p.chat-change-status {:role "status"} [:span.chat-spin {:aria-hidden "true"}]
         "Publishing · " (or step "starting")]
        (landing-summary "landing" landing))

       refused
       [:p.chat-change-refused {:role "alert"} "Not published: " refused]

       reverted?
       [:p.chat-change-done {:role "status"} "Edits thrown away. The preview shows main."]

       outcome
       (outcome-lines outcome landing))
     (landing-line restart)
     (when change
       (list
        (files-summary (if landing "changed since Publish" "changed, not on main") (:files change))
        (when conflicts
          [:p.chat-change-refused {:role "alert"} "Conflicts with main in "
           (interpose ", " (for [p conflicts] [:code p]))
           " — the agent resolves them in its next turn; Publish waits until then."])
        [:p.chat-change-desc
         (or desc [:em "Not described yet — the agent describes its change as it works."])]
        [:div.chat-change-acts {"data-show" (str "$" confirm " === ''")}
         (c/button {"data-attr:disabled" (if running? "true" (str "$" busy))
                    "data-on:click" (str "$" confirm " = 'revert'")} "Cancel")
         (c/button (cond-> {:emphasis :primary
                            "data-attr:disabled" (if held "true" (str "$" busy))
                            "data-on:click" (str "$" confirm " = 'publish'")}
                     (nil? desc) (assoc :title "Publish waits for the change's description")
                     running?    (assoc :title "Publish waits for the landing that is running"))
                   "Publish")]
        [:div.chat-change-ask {"data-show" (asking "publish")}
         [:span "Land this on main? Tests and the landing check run first."]
         (c/button {"data-on:click" (str "$" confirm " = ''")} "Back")
         (c/button {:emphasis :primary "data-attr:disabled" (if held "true" (str "$" busy))
                    "data-on:click" (str "$" confirm " = ''; " publish)}
                   "Publish")]
        [:div.chat-change-ask {"data-show" (asking "revert")}
         [:span "Throw these edits away? The conversation stays."]
         (c/button {"data-on:click" (str "$" confirm " = ''")} "Back")
         (c/button {:emphasis :danger "data-attr:disabled" (if running? "true" (str "$" busy))
                    "data-on:click" (str "$" confirm " = ''; " (action :revert))}
                   "Throw away")]))]))

;; ---------------------------------------------------------------------------
;; Scenes: literal conversations

(defn- transcript
  "A literal transcript of `items`, each given the id its position would give it. A running one
   carries no start time — a scene renders the same markup at any hour, so it cannot say when
   its turn began — and so shows no elapsed time but where the scene gives it one (`just-begun`)."
  [busy? & items]
  {:busy? busy? :items (vec (map-indexed (fn [i item] (assoc item :id (str "i" i))) items))})

(def ^:private just-begun
  "A start time no clock has reached (the year 2100), so the elapsed time a scene shows stands at 0s."
  4102444800000)

(def ^:private chip
  {:label "span.pos-chip" :title "position-chip · every position · span.pos-chip"})

(def ^:private you
  {:kind :user :text "Make the needs-you chip a little quieter — it shouts beside the title."
   :refs [chip]})

(def ^:private you-two
  {:kind :user :text "These two should read as one family — same weight, same tint."
   :refs [chip
          {:label "span.row-stage" :title "row · a running workstream · span.row-stage"}]})

(def ^:private reply
  {:kind :agent :text "The chip takes `--needs` at full strength. I will move it to `--needs-dim`
for the text and keep the tint, so it still reads as **yours** without competing with the title."})

(def ^:private edit-call
  {:kind :tool :title "Edit src/nido/ui/stylesheet.clj" :status :completed :tool-kind :edit
   :body nil
   :diffs [{:path "src/nido/ui/stylesheet.clj"
            :old ".pos-you { background:var(--needs-bg); color:var(--needs); }"
            :new ".pos-you { background:var(--needs-bg); color:var(--needs-dim); }"}]})

(def ^:private asking
  {:kind :permission :title "Run bb nido:test :only nido.ui" :request-id 3 :answer nil
   :options [{:id "allow" :name "Allow" :kind :allow_once}
             {:id "always" :name "Always allow" :kind :allow_always}
             {:id "deny" :name "Deny" :kind :reject_once}]})

(def ^:private two-images
  [{:mime "image/png" :data "" :digest "a1"} {:mime "image/png" :data "" :digest "b2"}])

(defn- open-panel
  "A scene's panel: open, able to reset, and boxed, since a scene is not a column of a page."
  [t & {:as more}]
  (merge {:transcript t :open? true :reset? true :boxed? true} more))

(def ^:private a-change
  {:description "Tighten the catalog chat's composer\n\nSend sits inside the message box."
   :files [{:path "src/nido/ui/components/chat.clj" :status :modified}
           {:path "src/nido/ui/stylesheet.clj" :status :modified}
           {:path "src/nido/ui/catalog/new_scene.clj" :status :added}]})

(def ^:private a-newer-change
  {:description "Give the composer's Send a quieter border"
   :files [{:path "src/nido/ui/stylesheet.clj" :status :modified}]
   :rev "fedcba9876543210"})

(def ^:private landed-outcome
  {:log "/home/me/.nido/publishes/nido/c-17961-c48855d4/20261202-191200-000000Z-0123456789ab.log"
   :blocks [] :exit 0 :pushed "0123456789abcdef"})

(def ^:private refused-outcome
  {:log "/home/me/.nido/publishes/nido/c-17961-c48855d4/20261202-191200-000000Z-0123456789ab.log"
   :exit 1
   :blocks [["land:check REFUSED · no-design"
             "  nido's recipe runs on this workstream, and it holds no design record."
             ""
             "How to clear it:"
             "  This workstream is owed a design — write what it owes (the /design skill), let"
             "  bb nido:review:design clear the design, then land."]
            ["land REFUSED · bb nido:land:check refused the tip"
             ""
             "How to clear it:"
             "  clear what it names above, then run it again"]]})

;; ---------------------------------------------------------------------------
;; The registrations

(def ^{:malli/schema :map}
  panel
  "A conversation with an agent, as a side panel."
  (block/block
   {:id      scope
    :doc     "A conversation with an agent, as a side panel: a toggle that opens and closes it,
              leading a bar over its transcript, the turn's status and the composer. Closed, the
              toggle is all that shows; the page gives it the width, or `:boxed?` sets it in a box
              of its own, as a scene shows it. Reads a transcript value only, so a workstream pane
              or the catalog can host one. Given `:chats`, it lists several conversations instead,
              each a full-width row stacked under the last — its mark, its label, and a pin control
              that unlinks one pinned here or pins one that follows — the open one with its
              conversation beneath its row; `:bare?` renders one conversation alone, as that row's
              body, under the `:bar` its host gives it and, given `:preview`, a button opening that
              href in a tab of its own. Each listed chat's row names its `:role`; given `:roles`
              (`[value label]` each), the panel offers them as a choice beside New chat, and New chat
              and a sent message carry the chosen one."
    :render  render-panel
    :props   [:map
              [:transcript [:map [:items [:sequential :map]]]]
              [:open? {:optional true} :boolean]
              [:heading {:optional true} [:maybe :string]]
              [:reset? {:optional true} :boolean]
              [:attach? {:optional true} :boolean]
              [:live? {:optional true} :boolean]
              [:boxed? {:optional true} :boolean]
              [:picks {:optional true} [:sequential :map]]
              [:staged {:optional true} [:sequential :map]]
              [:bar {:optional true} :any]
              [:top {:optional true} :any]
              [:extra {:optional true} :any]
              [:part {:optional true} [:enum :log :item :status :picks :attachments]]
              [:item {:optional true} :map]
              [:bare? {:optional true} :boolean]
              [:roles {:optional true} [:sequential [:tuple :string :string]]]
              [:preview {:optional true} [:maybe :string]]
              [:chats {:optional true} [:sequential [:map
                                                     [:id :string]
                                                     [:label :string]
                                                     [:role :string]
                                                     [:where {:optional true} [:maybe :string]]
                                                     [:pinned? :boolean]
                                                     [:stays? {:optional true} :boolean]
                                                     [:status [:maybe [:enum :busy :asking :unseen]]]
                                                     [:open? :boolean]
                                                     [:body {:optional true} :any]]]]
              [:busy-of {:optional true} [:maybe :string]]
              [:empty {:optional true} :any]]
    :css     ""
    :actions panel-actions
    :morph   {:signals (fn [{:keys [transcript open? roles]}]
                         {:text "" :picks "[]" :busy (boolean (:busy? transcript))
                          :open (boolean open?) :reset false :role (or (ffirst roles) "")})}
    :scenes
    [{:title "empty"
      :note  "Nothing said yet: only the composer, waiting for the first message."
      :props (open-panel (transcript false))}
     {:title "sent, nothing back yet"
      :note  "The moment after Send: the message with the elements it carried, and the status row
              saying the turn is under way before the agent has said anything."
      :props (open-panel (transcript true you-two))}
     {:title "a streaming reply"
      :note  "The reply grows, the caret marks where, the thought before it has folded, the status
              row says writing, and Send is Stop."
      :props (open-panel (transcript true you
                                     {:kind :thought :text "The chip sits beside an --fs-lg title…"}
                                     (assoc reply :text "The chip takes `--needs` at full strength. I will"
                                            :streaming? true)))}
     {:title "a finished reply"
      :note  "A turn ended: the reply settled, a tool call folded, no status, and Send is back."
      :props (open-panel (transcript false you edit-call reply))}
     {:title "a permission request"
      :note  "The agent asks before a tool runs: the request and its answers, each a button, and
              the status row saying it waits for you."
      :props (open-panel (transcript true you asking))}
     {:title "an error"
      :note  "A turn that failed: what went wrong, and the composer ready again."
      :props (open-panel (transcript false you {:kind :error :text "The agent process stopped."}))}
     {:title "closed"
      :note  "Only the toggle, pointing in."
      :props (open-panel (transcript false you reply) :open? false)}
     {:title "closed while a turn runs"
      :note  "The running dot on the toggle's corner says the agent is still at work."
      :props (open-panel (transcript true you) :open? false)}
     {:title "thinking"
      :note  "The status row's phase while a thought streams."
      :props (open-panel (transcript true you {:kind :thought :streaming? true :text "The chip sits…"}))}
     {:title "running a tool"
      :note  "The status row names the tool, by its title. A running and a failed call: the failed
              one opens itself, so its output is read without a click."
      :props (open-panel (transcript true you
                                     {:kind :tool :title "Read src/missing.clj" :status :failed
                                      :body "File does not exist." :diffs []}
                                     {:kind :tool :title "bb nido:test" :status :in-progress :diffs []}))}
     {:title "a tool waiting to run, and the time so far"
      :note  "A call the agent has named and not started: its mark is hollow. The status row counts
              the time since the turn began, held at 0s here."
      :props (open-panel (assoc (transcript true you
                                            {:kind :tool :title "bb nido:test" :status :pending :diffs []})
                                :started-at just-begun))}
     {:title "between two steps"
      :note  "A turn still running whose last step has ended: the status row says only that it works."
      :props (open-panel (transcript true you edit-call))}
     {:title "a note"
      :note  "Something done to the chat's worktree from outside a turn, in a quiet line of its own
              that the agent does not hear."
      :props (open-panel (transcript false you edit-call reply
                                     {:kind :note :text "Edits thrown away."}))}
     {:title "an answered permission request"
      :note  "Once answered, a request folds to one line saying what was chosen."
      :props (open-panel (transcript false you
                                     {:kind :permission :title "Run bb nido:test" :answer "allow"
                                      :request-id 3 :options [{:id "allow" :name "Allow" :kind :allow_once}]}))}
     {:title "a long conversation"
      :note  "Opens on the newest message, at the top, with the reply under it and the room the
              reply still has. Scroll up for the earlier turns; your own scroll lets go."
      :props (open-panel (transcript false you edit-call reply you-two reply))}
     {:title "picks for the next message"
      :note  "Two elements picked: their chips above the text box, numbered as the page marks them,
              each removable."
      :props (open-panel (transcript false) :picks (:refs you-two))}
     {:title "several chats at one place"
      :note  "Rows stacked full width, one open beneath its row. The first follows the person
              (struck pin: click pins it here) and is working; the others are pinned here (pin:
              click unlinks it), one finished since it was last looked at and one waiting on an
              answer."
      :props (open-panel (transcript false)
                         :roles [["operator" "Operator"] ["ui" "UI specialist"]]
                         :chats [{:id "c1" :label "Why did the review round stall?" :where "follows you"
                                  :role "Operator" :pinned? false :status :busy :open? false}
                                 {:id "c2" :label "Land this once the tests pass" :pinned? true
                                  :role "Operator" :status nil :open? true
                                  :body [:section.chat [:div.chat-log [:p.meta "The open chat's conversation."]]]}
                                 {:id "c3" :label "What does the design round still ask?" :pinned? true
                                  :role "Operator" :status :unseen :open? false}
                                 {:id "c8" :label "Clear the stale checkouts" :pinned? true
                                  :role "Operator" :status :asking :open? false}])}
     {:title "a UI specialist's chat among them"
      :note  "Each row names its chat's role. The open one is a UI specialist's, whose agent edits
              the dashboard's code; New chat starts one in the role chosen beside it."
      :props (open-panel (transcript false)
                         :roles [["operator" "Operator"] ["ui" "UI specialist"]]
                         :chats [{:id "c4" :label "Drop the drain overview's status strip" :role "UI specialist"
                                  :pinned? true :status nil :open? true
                                  :body [:section.chat [:div.chat-log [:p.meta "The open chat's conversation."]]]}
                                 {:id "c5" :label "What is this drain waiting on?" :role "Operator"
                                  :pinned? true :status nil :open? false}])}
     {:title "an Explorer among them"
      :note  "An Explorer stays at its project's Explore tab, so its row offers no pin: the operator
              chat beside it does."
      :props (open-panel (transcript false)
                         :roles [["operator" "Operator"] ["explorer" "Explorer"]]
                         :chats [{:id "c6" :label "Where does a drain decide its next slice?" :role "Explorer"
                                  :pinned? true :stays? true :status nil :open? true
                                  :body [:section.chat [:div.chat-log [:p.meta "The open chat's conversation."]]]}
                                 {:id "c7" :label "Which sessions are up?" :role "Operator"
                                  :pinned? true :status nil :open? false}])}
     {:title "a UI specialist's conversation"
      :note  "Beneath its row: the bar its host gives it (its unlanded change — see the change bar's
              scenes), then the link opening the page its last message was sent from as its preview
              draws it, in a tab of its own."
      :props {:transcript (transcript false you edit-call reply) :bare? true :preview "#"}}
     {:title "no chat here yet"
      :note  "Nothing pinned here and nothing following: the composer a first message starts a chat
              pinned here from, in the role chosen beside New chat."
      :props (open-panel (transcript false) :chats []
                         :roles [["operator" "Operator"] ["ui" "UI specialist"]]
                         :empty [:section.chat [:p.meta "Message the agent to start a chat here."]])}
     {:title "images attached"
      :note  "A panel that offers attaching: a sent image as a thumbnail that opens it, two staged
              for the next message above the text box, and the + attach control leading the text
              box, with Send after it. The box
              takes a pasted image and the panel a dropped one."
      :props (open-panel (transcript false {:kind :user :text "What is wrong with this row?" :refs []
                                            :images (subvec two-images 0 1)})
                         :attach? true :staged two-images)}]}))

(def ^{:malli/schema :map}
  change-bar
  "The conversation's unlanded change, and what a person can do with it."
  (block/block
   {:id      :chat-change
    :doc     "The conversation's change that main does not have, above the log, and the two things
              a person can do with it: Publish lands it on main, Cancel throws it away, each
              confirmed in place. Its instance is the panel's id, and both actions are withheld
              while that panel's turn runs. Props: `:change` — `{:description :files :rev
              :conflicts}`, see `nido.session.change`, or nil for none — and `:publishing`:
              `{:running? :step :landing}` while a publish runs, `:landing` the change being
              landed; `{:refused <why>}` for a Publish that started no landing; `{:reverted? true}`
              after a throw-away; or {} — each beside `:restart`, the latest landing as
              `nido.coordinator.control/latest-landing` answers it, and `:outcome`, how the last
              landing run went as its kept output reads (`{:log :blocks :exit :pushed :failed}`,
              see `nido.ui.chat-change/read-outcome`, and `:upgrade`, `{:words :log}`, where the
              services were not put onto it), shown when nothing above is: published, with
              what failed after the push and every refusal block; or not published, with every
              refusal block — headline, detail and way-out as printed — and the path of the whole
              output; `:landing` shown beside a publish until the worktree is back on main. While a change lands,
              `:change` is what the conversation made since, listed apart. Publish posts the
              change's `:rev` as its query, so it lands only the change the bar showed; it is
              withheld while a publish runs, while the change has no description (it would land
              unnamed) or holds a conflict. No change, nothing to say and no landing renders the
              empty element, which takes no space."
    :render  render-change-bar
    :props   [:map [:change [:maybe :map]] [:publishing :map]]
    :css     ""
    :actions {:publish [:post :publish {}]
              :revert  [:post :revert {}]}
    :morph   {:signals {:confirm ""}}
    :scenes
    [{:title "no change"
      :note  "Nothing unlanded and nothing to say: the empty element, which takes no space."
      :props {:change nil :publishing {}}}
     {:title "a change"
      :note  "Its files fold away; what it would land as is its description."
      :props {:change a-change :publishing {}}}
     {:title "a change not yet described"
      :note  "Publish waits: an undescribed change would land unnamed."
      :props {:change (assoc a-change :description "") :publishing {}}}
     {:title "publishing"
      :note  "The landing verb's current step and the change it lands, which stays shown until the
              worktree is back on main. Nothing has been made since Publish, so there is nothing
              pending beside it."
      :props {:change nil :publishing {:running? true :step "running bb nido:test at 0123456789ab"
                                       :landing a-change}}}
     {:title "publishing, with newer edits"
      :note  "The chat stays open while a change lands: what the agent made since Publish is
              listed apart, and waits for the landing before it can be published."
      :props {:change a-newer-change
              :publishing {:running? true :step "running bb nido:test at 0123456789ab"
                           :landing a-change}}}
     {:title "conflicting with main"
      :note  "Brought onto main after a landing, the newer edits conflict: the paths are named,
              and Publish waits for the agent to resolve them."
      :props {:change (assoc a-newer-change :conflicts ["src/nido/ui/stylesheet.clj"])
              :publishing {}}}
     {:title "refused"
      :note  "Why it did not land — every refusal block the landing printed, with its way out —
              where its whole output is kept, and the change still there to fix and publish again."
      :props {:change a-change :publishing {:outcome refused-outcome}}}
     {:title "refused before it started"
      :note  "A Publish that started no landing says why, and names no output."
      :props {:change a-change
              :publishing {:refused (str "another chat's change is being published; publish this "
                                         "one once that has ended — nothing here was touched")}}}
     {:title "published"
      :note  "Landed: the commit it landed as, and nothing made since."
      :props {:change nil :publishing {:outcome landed-outcome}}}
     {:title "published, then failed"
      :note  "Main took the push, and what followed it did not complete: said beside the
              landing, with the whole output's path."
      :props {:change nil
              :publishing {:outcome (assoc landed-outcome :exit 1
                                           :failed "the core upgrade refused: release did not serve")}}}
     {:title "published, recorded in part"
      :note  "Main took the push, and its recording wrote only part of what it is due: in the
              recording's own words, with its way out."
      :props {:change nil
              :publishing {:outcome (assoc landed-outcome :exit 1
                                           :blocks [["land:record INCOMPLETE · the landing of 0123456789ab is recorded on the ledger of ws-1; the core did not take the merge, so the close is not written and the workstream stays open"
                                                     ""
                                                     "How to complete it:"
                                                     "  repair what it names, then run this again: bb nido:land:record :project nido :ws ws-1 :commit 0123456789abcdef"]])}}}
     {:title "published, services not upgraded"
      :note  "The core puts the services onto a landing after it ended: where that did not complete,
              the upgrade's own words stand beside the landing, with where its output is kept."
      :props {:change nil
              :publishing {:outcome (assoc landed-outcome :upgrade
                                           {:words "core not upgraded · FAILED · the core upgrade refused: the new release did not serve"
                                            :log   "/nido/home/runtime/verbs/0123456789ab/out"})}}}
     {:title "published, restart owed"
      :note  "The landing's restart is owed, and the bar names what the daemon waits for."
      :props {:change nil
              :publishing {:outcome landed-outcome
                           :restart {:landing {:state :owed :commit "0123456789abcdef"
                                               :owed-at "2026-11-17T12:00:00Z" :by-pid 4242}
                                     :waits ["1 run(s) to finish: 2026-11-17-nido-review-1a2b"]}}}}
     {:title "running the landing"
      :note  "After the restart: the bar says which commit the dashboard runs, with no publish in
              its memory."
      :props {:change nil
              :publishing {:restart {:landing {:state :running :commit "0123456789abcdef"
                                               :owed-at "2026-11-17T12:00:00Z"
                                               :since "2026-11-17T12:03:10Z" :pid 5151}}}}}
     {:title "landing unreadable"
      :note  "A record nobody can read is said, never taken for no landing."
      :props {:change nil
              :publishing {:restart {:unreadable "restart-owed.edn does not hold a landing"}}}}]}))
