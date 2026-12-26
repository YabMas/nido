(ns nido.ui.side-chat
  "The dashboard's side chats: each a conversation of its own, in the role the person chose for it
   when it started, in a side panel on every page the server draws through the shell with the
   dashboard's context — the catalog, which keeps its own chat, aside. A chat belongs to the place
   it was started from: it is shown there, and keeps working while the person is elsewhere, until
   the person unlinks it, when it follows them from page to page — or pins it again, at the place
   they are. A panel shows every chat visible where the person is: those pinned to that place and
   those that follow the person.

   HIDES the roles — for each, what its agent is told and where it runs — each chat's anchor log
   and where it is kept, when the person last had each chat open, the paths a chat's actions are
   served under, and that whether the panel is open is kept in a cookie, so the next page renders
   it the same way rather than flashing it open.

   Three roles, chosen when a chat starts — by New chat, or by the first message written in the
   empty panel — written in its `started` entry and never changed after:

   - The operator operates nido through its own bb verbs and changes no code. It is the clutch's,
     not a project's: it runs in the clutch's operator directory, not a session (see
     `write-operator!`), keeps its conversation id and history in the chat's own directory, and
     reaches a workstream's conductor only through `bb nido:workstream:tell`, by its own judgment,
     so nothing the person sends is a core command. A chat whose `started` entry names no role —
     every chat begun before roles — is an operator.
   - The UI specialist edits nido's dashboard code in a session of its own, named from its chat id,
     so no two of them share a worktree. Its change is shown, published and thrown away through
     `nido.ui.chat-change`: its open row carries the change bar of its own session, and a link that
     opens the page its latest message was sent from as its session's preview draws it, in a tab of
     its own on the preview's origin. The dashboard the person browses serves none of its code until
     Publish lands it. It is told, at each agent start, the command that runs nido's verbs for the
     dashboard's clutch on nido's live source, through which it may start a workstream when the
     person asks for one and read where one stands — and nothing else of nido's work it may change.
     Closing it ends its conversation, stops its preview and destroys its session, and it is closed
     once that is done: a destroy that is refused is said in it, where the person pressed —
     refused itself while it holds a change main does not have, or while a publish or a turn runs.
     It is offered and started only in the clutch that lands nido — the mothership, or the legacy
     home on a machine not yet adopted — since its change lands nowhere else; a UI specialist
     already started is kept, listed and worked with as before, whichever clutch serves it.
   - The Explorer reads one project's code and changes nothing. It is offered only on a page of the
     Structure slice, and its `started` entry names the project that page shows and pins it to that
     project's Explore tab, whichever tab of the slice it was begun from; it is never pinned
     elsewhere or unlinked, so only that tab lists it and it is kept for that project. Its agent runs in a
     read-only copy of that project's main that `nido.session.snapshot` makes for the chat alone —
     no repository inside it — is told the Explore guideline nido ships, and is denied Bash and every
     file-editing tool on top of the deny list every chat has. It is not confined to the copy: a
     path named outright is read wherever it is. Closing it ends its conversation and
     deletes the copy — refused while a turn runs — decided under a lock its sends are accepted
     under too, and a send is accepted only while the chat is live, so none makes the copy again
     after the close. The Explore tab starts one through `new` with
     `?role=explorer`, announcing `nido-chat-open` on the window so the panel opens on it.

   Every chat of either role is a `nido.session.chat` conversation, denied, like every chat, the
   commands that push or land. A dashboard that is itself a preview draws no panel and answers no
   request under /_chat, so no chat is driven from code that has not landed.

   Where a chat belongs is its anchor log, which only grows: `started` at the anchor of the place
   it was begun from, `unlinked` where the person took it from, `pinned` at the anchor of the
   place they pinned it at, `closed` where they ended it. The first entry is where it came from;
   the last says where it is now. A place's anchor is its workstream, by project and id, when it
   has one open, else its page's path — together with the project the page shows when it is a page
   of the Structure slice, whose path does not name it, so each project's Structure pages keep
   their own chats. A workstream anchor is told from a page anchor by its id, never by its project.
   The entry or gate open on a workstream is not part of it.
   The log is kept apart from the conversation, under nido's home, so a dashboard restart or a
   reset of the conversation leaves it whole.

   Where a message was sent from is read on the server for each send, from the send request:
   `nido.ui.place`'s place of it, and the chat's anchor at that moment beside it, so nothing the
   page set up in the browser decides either, and a send whose page cannot be read still says so.
   A page showing one project its location does not name has the panel write that project into the
   location, so a send's location states it.
   A page draws its panel from its own location; every later change of the location — the pane
   replacing it as its reading position moves, a step back or forward — has the panel ask the
   server again for the chats visible at the place the request states. Each image a message
   carries is named to the agent by digest and kept in the side chat's own store, so a relay can
   pass it on."
  (:require [babashka.fs :as fs]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]
            [malli.core :as m]
            [nido.coordinator.work.core :as wcore]
            [nido.libraries.ui.action :as action]
            [nido.libraries.ui.block :as block]
            [nido.libraries.ui.names :as names]
            [nido.libraries.ui.wire :as wire]
            [nido.platform.clutch :as clutch]
            [nido.platform.core :as core]
            [nido.platform.project :as project]
            [nido.session.chat :as chat]
            [nido.session.lifecycle :as lifecycle]
            [nido.session.preview :as preview]
            [nido.session.snapshot :as snapshot]
            [nido.ui.chat-change :as change]
            [nido.ui.chat-host :as host]
            [nido.ui.components.chat :as panel]
            [nido.ui.place :as place]))

(def ^:private panel-id "nido-chat")
(def ^:private draft-id "chat-new")
(def ^:private cookie "nidoChat")

(def ^:private instructions
  "What the operator's agent is told, appended to its system prompt."
  "You are nido's operator: the agent in the chat panel beside every page of nido's dashboard. The
person runs nido, the orchestrator of their development workstreams, and asks you about the work it
holds — workstreams, tickets, runs, sessions, triggers, breakers, reviews — and to act on it.

Each message ends with a <nido-context> block saying where the person was when they sent it, read
by nido at that moment: the page (\"page · …\"), and on a workstream page the workstream by project
and id with its stage (\"workstream · …\"), the gate open on it with its question and answers
(\"gate · open\"), and the ledger entry open in its pane (\"entry · …\"). \"This\", \"here\", \"the
open one\" and the like mean that subject — the workstream, its gate, its entry — so act on it
without asking which. When the block names no subject (\"nothing is open on it\"), or the place is
unknown (\"place · unknown\"), or what it names does not fit what was asked, do not choose one: say
what you cannot resolve and ask. Each block is the place at that message; an earlier one says
where the person was then, not now.

The block also says where this chat belongs (\"chat · …\"): pinned to a workstream or a page, where
the person left it and will come back to it, or following them from page to page. A chat pinned to
a workstream is about that workstream unless the person says otherwise. A chat that follows them
may have earlier messages sent from other places.

The block also names each image the message carries, in order, as \"image n · <digest>\".

Work through nido's own bb verbs, run from where you stand, this clutch's operator directory, as
its briefing shows: its bb.edn is nido's own, so `bb tasks` lists them, and the briefing names the
clutch every verb must act for. Never point `--config` at another bb.edn — a copy of nido elsewhere
is not the one that runs. Three things you cannot do, because you run in a container without the
clutch's control socket: upgrade the clutch (`bb nido:core:upgrade`), stop its services (`bb nido:core:stop`) and prune its
images (the core does that itself). When the person asks for one of the first two, name the command
and say it is run from the clutch's cli. `nido:workstream:list :project <p>` says where
a project's workstreams stand, `nido:workstream:show` reads one, `nido:workstream:start :project <p>
<session> :brief \"…\"` starts a new one from a goal, and `nido:workstream:close` and
`nido:deactivate` stop one. Read freely. An action that changes something —
a workstream, ticket, session, trigger or breaker, or anything posted to Slack, Notion or GitHub —
you take when the person asked for that action; when it is your own idea, say what you would run and
wait for them.

A workstream's conductor decides what its work does next. Pass word on to it only when the work needs
it — a change of direction, an answer the work is waiting on, a grant the person gives — and only
when the person asked you to or plainly meant it; questions, explanations and remarks stay here.
Pass word on with `nido:workstream:tell :project <p> :ws-id <id> :text \"…\"`, in the person's terms
and with what the conductor needs to act on it; when an answer is waiting on the person, the text
answers it. Add `:images <digest>,<digest>` for the person's images the conductor needs to see, by
the digests the context block names. Never infer a grant they did not give.

Landing is the person's own act, given with the Land button on the workstream and never in words.
When they say \"land it\" or \"merge it\", pass nothing on: tell them to press Land, which nido
offers once the implementation review has passed, and where it is not offered yet, what the
workstream still owes.

You operate nido; you do not change it. Do not edit nido's code — if something in nido itself looks
wrong, say so. Never push, fast-forward or move main, and never record a landing.

Reporting a defect in nido itself to the mothership, which fixes nido, is such an action. Report one
only when the person asks you to, with `nido:phonehome :kind defect :asked \"<the person's words,
as they wrote them>\" :body \"…\"`; the body says what is wrong, where it shows, how to reproduce it
and what you found, so a session that fixes nido can act on it cold. When you notice a defect in
nido yourself, say so and offer to report it; send nothing until the person asks.

Answer briefly, and name workstreams and tickets as the dashboard does.")

(defn- sq
  "`s` single-quoted for a shell."
  [s]
  (str "'" (str/replace (str s) "'" "'\"'\"'") "'"))

(defn- verb-command
  "The one command through which a UI specialist runs nido's verbs: the shell-env of the
   dashboard clutch's child-env — the clutch the operator's briefing names — then bb told nido's
   own bb.edn in its live source, the one the operator's directory links, never the worktree's."
  []
  (str (clutch/shell-env (clutch/child-env))
       "bb --config " (sq (fs/path (core/nido-source-dir) "bb.edn"))))

(defn- ui-instructions
  "What a UI specialist's agent is told, appended to its system prompt — rendered at each of its
   agent starts, so it carries the command that runs nido's verbs for the dashboard's clutch
   (`verb-command`)."
  []
  (let [cmd (try (verb-command)
                 (catch clojure.lang.ExceptionInfo e
                   (when-not (= :no-clutch (:refused (ex-data e))) (throw e))
                   nil))]
    (str "You are a UI specialist: the agent of a side chat in nido's dashboard that the person opened to
change the dashboard itself — how its pages look and read. The person runs nido, the orchestrator
of their development workstreams, and asks you for small changes to the page they are on.

Each message ends with a <nido-context> block saying where the person was when they sent it, read
by nido at that moment: the page (\"page · …\") with its path, and on a workstream page the
workstream and what is open on it. \"This\", \"here\" and the like mean that page and what it shows;
when the block names no page (\"place · unknown\"), ask which. The block also names each image the
message carries.

Edit nido's dashboard code in this worktree, which is yours alone: the pages under src/nido/ui,
drawn from the blocks in nido.ui.components.*. Follow docs/reference/ui-principles.md and the
\"Dashboard UI — house components only\" rule in CLAUDE.md: build from the house components, write no
inline style, and put every class rule in src/nido/ui/stylesheet.clj. Run the tests that reach what
you changed (`bb nido:test :only nido.ui`). When your turn ends, nido syncs this worktree and
restarts this chat's preview — a dashboard serving this worktree's code — and the person opens it
from the chat, at the page they last wrote from, to see your change. The dashboard they browse keeps
serving main until they publish. Keep each turn to the change asked for, and say in a sentence what
you changed.

Keep the working copy's description current: at the end of every turn that changed code, run
`jj describe -m '<message>'` so it describes everything this worktree holds that main does not,
following the commit-message doctrine in CLAUDE.md. The chat shows that description as what Publish
would land.

Between your turns the person may Publish the change or Cancel it. Publish fixes the change as it
stood and starts a new, empty change above it for you; while that lands on main through
`bb nido:land` you may keep working, and between your turns nido brings this worktree onto the new
main, dropping what landed. If that rebase conflicts with main, the conflicted files are in this
worktree for you to resolve in your next turn. Cancel throws every unlanded edit away and leaves the
worktree on main. Check `jj st` and `jj log -r 'main@origin..@'` before building on what you did
earlier.

Once a landing has run, each message's <nido-context> block carries how the last landing run of this
chat's change went (\"publish · …\"), read from its kept output when the message was sent: landed
with its commit, or refused, with every refusal block bb nido:land printed — what refused it and how
to clear it — and the path of its whole output. When the person asks why a Publish did not land,
read that, and the file it names. This session's kept landing outputs, newest last, are in
publishes/nido/<this worktree's directory name>/ under nido's home ($NIDO_HOME, or ~/.nido when it
is unset).

"
         (if cmd
           (str "Run nido's verbs only through this command, which acts for the dashboard's clutch on nido's
live source — never through this worktree's own bb.edn:

    " cmd " <verb> ...

When the person asks you to start a workstream — work outside the change you were asked for, such
as a change to nido beyond the dashboard — start it yourself:

    " cmd " nido:workstream:start :project <p> <session> :brief \"…\"

under a session name of your own choosing that no session has, with a brief that says the goal and
what you found. Read where a workstream you started stands with

    " cmd " nido:workstream:show :project <p> :ws-id <id>
    " cmd " nido:workstream:list :project <p>

")
           "This dashboard resolves no clutch, so you can run none of nido's verbs: when the person asks
you to start a workstream, say that you cannot, and why.

")
         "Beyond starting a workstream the person asked for, you change the dashboard; you do not operate
nido's work. Do not change existing workstreams, tickets, sessions, triggers or breakers, and post
nothing to Slack, Notion or GitHub. Never push, fast-forward or move main, and never record a
landing: landing is the person's own deliberate act — Publish in the chat, or a terminal — never a
consequence of a chat message.")))

(def ^:private explore-guideline "guidelines/explore.md")

(defn- explorer-instructions
  "What an Explorer's agent is told, appended to its system prompt: the Explore guideline nido
   ships — the one source of it — and the project it explores."
  [project]
  (str (slurp (or (io/resource explore-guideline)
                  (throw (ex-info (str "nido ships no " explore-guideline) {}))))
       "\n\nThe project you explore is " project ". Your working directory is its main, as it stood "
       "when this chat started."))

(defn- lands-nido?
  "Whether the clutch this dashboard serves lands nido: the mothership, or the legacy home on a
   machine not yet adopted — the rule nido-land's landing gate keeps. A clutch that does not
   resolve lands nothing."
  []
  (let [[tag c] (clutch/current)]
    (case tag
      :legacy true
      :clutch (boolean (:mothership? c))
      false)))

(defn- clutch-named
  "The clutch this dashboard serves, by name, for a log line: `legacy` for the legacy home, and
   why it does not resolve when it does not."
  []
  (let [[tag c] (clutch/current)]
    (case tag
      :clutch  (:name c)
      :legacy  "legacy"
      (str "unresolved (" (:why c) ")"))))

(defn- roles-at
  "The roles the panel offers at `anchor`, each its value and its name: the operator everywhere,
   the UI specialist where this clutch lands nido, and the Explorer at a page showing one project."
  [anchor]
  (cond-> [["operator" "Operator"]]
    (lands-nido?)                          (conj ["ui" "UI specialist"])
    (and (:path anchor) (:project anchor)) (conj ["explorer" "Explorer"])))

(defn- role-named
  "The role a posted value names: the UI specialist for `ui`, the Explorer for `explorer`, the
   operator for `operator` or for none — a blank value is no choice — and nil for any other word,
   which names no role."
  [v]
  (case (str v) "ui" :ui "explorer" :explorer ("operator" "") :operator nil))

(defn- role-label [role]
  (case role :ui "UI specialist" :explorer "Explorer" "Operator"))

;; ---------------------------------------------------------------------------
;; Anchors

(defn- anchor-of
  "The anchor of `place`, read from it alone: its workstream by project and id when it has one open,
   else its page's path without the query — with the project the place says the page shows, when it
   says one — or nil for an unknown place."
  [{:keys [known? page subject]}]
  (when known?
    (if (= :workstream (:kind subject))
      {:project (name (:project subject)) :ws-id (str (:ws-id subject))}
      (cond-> {:path (first (str/split (str (:path page)) #"\?" 2))}
        (:project page) (assoc :project (:project page))))))

(defn- anchor-words [{:keys [project ws-id path]}]
  (if ws-id (str project "/" ws-id) (str path (when project (str " of " project)))))

;; ---------------------------------------------------------------------------
;; The store: one directory per chat under nido's home, holding its anchor log (one AnchorEntry
;; per line, only ever added to) and its state (its label, and when its turn last ended
;; and the person last had it open), which is rewritten. A stored log is trusted only through
;; `parse-log`.

(defonce ^:private store-lock (Object.))

(defn- store-dir [] (fs/path (core/nido-root) "side-chats"))

(defn- valid-id? [id] (boolean (and (string? id) (re-matches #"[a-z0-9][a-z0-9-]{0,63}" id))))

(defn- log-file [id] (fs/path (store-dir) id "anchor.log"))
(defn- state-file [id] (fs/path (store-dir) id "state.edn"))

(defn- history-file
  "Where chat `id` keeps its dashboard history, the transcript the person sees: in its own
   directory, so whatever moves the chat moves its history, which is shown from there whether or
   not the agent can resume the conversation."
  [id]
  (str (fs/path (store-dir) id "history.edn")))

(defn- conversation-file
  "Where chat `id` keeps its ACP conversation id: in its own directory, so whatever moves the chat
   moves its conversation. One kept where the operator was a session of the nido project,
   `<home>/chats/nido/operator/<id>.edn`, is moved here the first time it is asked for. That one
   carries no directory, as its agent ran in that session's worktree, so the chat's next start
   begins a fresh conversation and says so (`chat/resumable-id`)."
  [id]
  (let [f      (fs/path (store-dir) id "conversation.edn")
        legacy (fs/path (core/nido-home) "chats" "nido" "operator" (str id ".edn"))]
    (when (and (not (fs/exists? f)) (fs/exists? legacy))
      (fs/create-dirs (fs/parent f))
      (try (fs/move legacy f {:atomic-move true})
           (catch java.nio.file.NoSuchFileException _ nil)
           (catch java.nio.file.FileAlreadyExistsException _ nil)))
    (str f)))

(def ^:private AnchorEntry
  "One entry of a chat's anchor log: what happened, at which anchor — a workstream by project and
   id, or a page's path — and when. A `pinned` entry, and an `unlinked` one (where the chat was
   taken from), always name one; a `started` entry names one when the chat was begun at a known
   place, and none when it was begun following the person; a `closed` one names where it was
   closed, or none for an unknown place. A page anchor names the project the page shows, for a page
   of the Structure slice. A `started` entry also names the chat's role, `:operator`, `:ui` or
   `:explorer` — an Explorer's naming the project it explores; one that names none — every chat
   begun before roles — is an operator. No other entry names one."
  (let [anchor [:or [:map {:closed true} [:project :string] [:ws-id :string]]
                    [:map {:closed true} [:path :string]]
                    [:map {:closed true} [:path :string] [:project :string]]]
        entry  (fn [ev a] [:map {:closed true} [:event [:= ev]] [:anchor a] [:at :int]])]
    (m/schema [:multi {:dispatch :event}
               [:started  (conj (entry :started [:maybe anchor])
                                [:role {:optional true} [:enum :operator :ui :explorer]]
                                [:project {:optional true} :string])]
               [:pinned   (entry :pinned anchor)]
               [:unlinked (entry :unlinked anchor)]
               [:closed   (entry :closed [:maybe anchor])]])))

(defn- read-entry
  "The one form `line` holds, or ::unreadable when it holds none, more than one, or does not read."
  [line]
  (try (let [end (Object.) ; not a keyword, which the line could spell
             r   (java.io.PushbackReader. (java.io.StringReader. line))
             e   (edn/read {:eof ::unreadable} r)]
         (if (identical? end (edn/read {:eof end} r)) e ::unreadable))
       (catch Exception _ ::unreadable)))

(defn- parse-log
  "The text of a stored anchor log as `{:log entries}`, oldest first, when every line is an
   AnchorEntry and the log is legal — one `started`, first, and nothing after a `closed` — or
   `{:refused why}`. The one place stored text becomes a log anything here trusts."
  [text]
  (let [lines (remove str/blank? (str/split-lines (str text)))
        entries (map-indexed (fn [i line]
                               (let [e (read-entry line)]
                                 (if (m/validate AnchorEntry e) e {::bad (inc i)})))
                             lines)]
    (if-let [{n ::bad} (some #(when (::bad %) %) entries)]
      {:refused (str "line " n " is not an anchor entry")}
      (let [log (vec entries)]
        (cond
          (empty? log)                                   {:refused "the log is empty"}
          (not= :started (:event (first log)))           {:refused "the log does not begin with its start"}
          (some #(= :started (:event %)) (rest log))     {:refused "the log starts twice"}
          (some #(= :closed (:event %)) (butlast log))   {:refused "the log goes on after its close"}
          :else                                          {:log log})))))

(defonce ^:private refusals-said
  ;; chat id -> why its stored log was refused, as last written to the error log, so a refused chat
  ;; is reported once and not at every panel drawn.
  (atom {}))

(defn- stored
  "Chat `id` as the store holds it — `{:log entries}`, `{:refused why}` for a stored log that does
   not parse, which nothing shows and nothing writes to again — or nil for no such chat. A refusal
   is written to the error log, naming the chat and why, the first time it is met."
  [id]
  (let [f (log-file id)]
    (when (and (valid-id? id) (fs/exists? f))
      (let [{why :refused :as parsed} (parse-log (slurp (str f)))]
        (when (and why (not= why (get (first (swap-vals! refusals-said assoc id why)) id)))
          (binding [*out* *err*] (println "side chat" id "· not shown: its anchor log is refused:" why)))
        parsed))))

(defn- read-log
  "Chat `id`'s trusted anchor log, oldest first, or nil for a chat with none or one refused."
  [id]
  (:log (stored id)))

(declare live-chat?)

(defn- append!
  "Append one AnchorEntry, `event` at `anchor` (nil for none) — with `more`, a started entry's
   role — to chat `id`'s log. The log is replaced whole, by a rename of a copy holding the new line, so a
   write that fails throws, failing the action that asked for it, and leaves the stored log as it was.
   The entry gets a line of its own, whether or not the stored log ends its last one.
   Any entry but a start is written only while the chat is live,
   decided under the store's lock — a request that found it live before a close was written writes
   nothing after it."
  ([id event anchor] (append! id event anchor nil))
  ([id event anchor more]
   (locking store-lock
     (when (or (= :started event) (live-chat? id))
       (let [f    (log-file id)
             next (fs/path (fs/parent f) "anchor.log.next")
             kept (if (fs/exists? f) (slurp (str f)) "")]
         (fs/create-dirs (fs/parent f))
         (spit (str next)
               (str kept (when-not (or (= "" kept) (str/ends-with? kept "\n")) "\n")
                    (pr-str (merge {:event event :anchor anchor :at (System/currentTimeMillis)} more)) "\n"))
         (fs/move next f {:replace-existing true :atomic-move true}))))))

(defn- explore-anchor
  "The anchor of project `p`'s Explore tab, where every Explorer on `p` is pinned."
  [p]
  {:path "/structure" :project p})

(defn- start!
  "Begin chat `id` at `anchor` (nil to follow the person) in `role`, the person having it open,
   answering whether it began. It begins only in a role the panel offers at `anchor` (`roles-at`);
   a role not offered, a word that names no role (a string, as it was asked for), or nil for a request
   whose role could not be read, begins nothing and is written to the error log, on one line naming
   what was asked for and the clutch. An Explorer's started entry names the project its page shows, and it is pinned to that
   project's Explore tab whichever tab it was begun from."
  [id anchor role]
  (cond
    (not (some #{(some-> role name)} (map first (roles-at anchor))))
    (do (binding [*out* *err*]
          (println "side chat" id "· not started: role"
                   (cond (keyword? role) (name role) role (pr-str role) :else "unknown") "is not offered here, in clutch"
                   (clutch-named)))
        false)

    (= :explorer role)
    (do (append! id :started (explore-anchor (:project anchor)) {:role role :project (:project anchor)})
        true)

    :else (do (append! id :started anchor {:role role}) true)))

(defn- role-of
  "The role a chat's log says it has: what its started entry names, an operator when it names none."
  [log]
  (or (:role (first log)) :operator))

(defn- explored
  "The project an Explorer's log says it explores."
  [log]
  (:project (first log)))

(defn- read-state [id]
  (let [f (state-file id)]
    (or (when (fs/exists? f) (try (edn/read-string (slurp (str f))) (catch Exception _ nil))) {})))

(defn- update-state! [id f & args]
  (locking store-lock
    (fs/create-dirs (fs/parent (state-file id)))
    (spit (str (state-file id)) (pr-str (apply f (read-state id) args)))))

(defn- where
  "Where chat `id`'s log says it is: `{:anchor a}` pinned to `a`, `{:anchor nil}` following the
   person, `{:closed? true}` shown nowhere, nil for a chat that has no log."
  [log]
  (when-let [{:keys [event anchor]} (peek log)]
    (case event
      (:started :pinned) {:anchor anchor}
      :unlinked          {:anchor nil}
      :closed            {:closed? true})))

(defn ^{:malli/schema [:=> [:cat :string] [:maybe :string]]}
  kept-for
  "The project a chat whose stored anchor log is `log-text` is kept for: the project of the anchor
   `where` says it is at now — the LAST entry, a later pin or unlink included — or, for a closed
   chat, of the anchor it was closed at: a workstream's, or the project a Structure page shows. nil
   for a chat following the person, one at a page that shows no one project, or a log that does not
   parse."
  [log-text]
  (let [{:keys [log]} (parse-log log-text)
        {:keys [anchor closed?]} (where log)]
    (some-> (if closed? (:anchor (peek log)) anchor) :project str)))

(def ^:private legacy
  "The one conversation the side chat was before chats had places, which the store takes in as a
   chat that follows the person, so it is not lost."
  "operator")

(defn- chat-ids
  "Every chat the store holds, closed ones included."
  []
  (locking store-lock
    (when-not (fs/exists? (store-dir))
      (fs/create-dirs (store-dir))
      (when (fs/exists? (conversation-file legacy))
        (start! legacy nil :operator)
        (update-state! legacy assoc :label "Earlier conversation")))
    (->> (fs/list-dir (store-dir))
         (map (comp str fs/file-name))
         (filter #(and (valid-id? %) (fs/exists? (log-file %))))
         sort)))

(defn- live-chat?
  "Whether `id` names a chat whose log parses and which is not closed: the only chats a request
   may act on, so nothing is appended to a refused log or after a close."
  [id]
  (let [w (some-> (read-log id) where)]
    (boolean (and w (not (:closed? w))))))

(defonce ^:private closing
  ;; the UI specialist chats whose close was taken and whose session is being destroyed: id to
  ;; {:token which close it was, :late? its destroy outlasted `destroy-ms`, so it may be closed again}
  (atom {}))

(def ^:private destroy-ms
  "How long the destroy of a closed chat's session may take before the chat says it has not ended and
   takes another close. The destroy itself goes on."
  (* 5 60 1000))

(defn- leaving?
  "Whether UI specialist chat `id`'s session is being destroyed, or a destroy of it stopped with its
   worktree partly removed: the chat is still shown, and nothing works on that worktree."
  [id]
  (or (contains? @closing id)
      (try (lifecycle/removal-begun? id {:project "nido"}) (catch Exception _ false))))

(defn- new-id []
  (str "c-" (System/currentTimeMillis) "-" (subs (str (java.util.UUID/randomUUID)) 0 8)))

(defn- seen!
  "Record that the person has chat `id` open now."
  [id]
  (update-state! id assoc :seen-at (System/currentTimeMillis)))

;; ---------------------------------------------------------------------------
;; The operator, one conversation per chat

(defn- image-refs
  "A reference per image a message carries, in order, naming its digest — so the agent can pass an
   image on by digest."
  [images]
  (map-indexed (fn [i {:keys [digest]}]
                 {:label  (str "image " (inc i) " · " (subs digest 0 12))
                  :detail (str "Image " (inc i) " of this message, attached after its words, digest " digest ".")})
               images))

(defn- clutch-words
  "The clutch this dashboard serves, as its operator is told it: its name and home."
  []
  (let [[tag v] (clutch/current)]
    (case tag
      :clutch  {:name (:name v) :home (str (:home v))}
      :legacy  {:name "legacy" :home (str v)}
      :refused (throw (ex-info (:why v) (assoc v :refused :no-clutch))))))

(defn- briefing
  "What the operator's directory tells its agent: the clutch, the projects it registers, and that
   every verb runs against this clutch — each command prefixed with `prefix`, the clutch's
   child-env as a shell prefix."
  [{:keys [name home]} projects prefix]
  (str "# nido operator · clutch " name "\n\n"
       "You are the operator of the nido clutch `" name "`, whose home is `" home "`.\n"
       "It registers these projects: " (if (seq projects) (str/join ", " projects) "none") ".\n\n"
       "Run nido's verbs from this directory, always against this clutch:\n\n"
       "    " prefix "bb <verb> ...\n\n"
       "`" prefix "bb tasks` lists them. Never point `--config` at another bb.edn.\n"))

(defn ^{:malli/schema [:=> [:cat] :string]}
  write-operator!
  "Write the clutch's operator directory, `<home>/operator/`, before an agent start, and answer
   it: a briefing naming the current clutch and the projects it registers, each command it gives
   prefixed with the shell-env of that clutch's child-env, and a bb.edn linked to nido's. No
   session is brought up and no project named, so the operator runs in every clutch alike."
  []
  (let [c   (clutch-words)
        dir (fs/path (core/nido-home) "operator")
        bb  (fs/path dir "bb.edn")
        src (fs/path (core/nido-source-dir) "bb.edn")
        md  (briefing c (sort (map str (keys (project/list-projects))))
                      (clutch/shell-env (clutch/child-env)))]
    (fs/create-dirs dir)
    (when-not (and (fs/sym-link? bb) (= (str (fs/read-link bb)) (str src)))
      (fs/delete-if-exists bb)
      (fs/create-sym-link bb src))
    (doseq [f ["CLAUDE.md" "AGENTS.md"]]
      (spit (str (fs/path dir f)) md))
    (str dir)))

(declare chat-host)

(defonce ^:private shown
  ;; chat id -> whether the last panel to report on it had it as its open row with the panel
  ;; expanded. A panel reports when it is drawn and whenever it is expanded or collapsed.
  (atom {}))

(defn- watching?
  "Whether the person has chat `id` open now: an expanded panel shows it as its open row, and its
   stream is live. A collapsed panel's stream keeps the toggle's mark live but is not the person
   reading the chat."
  [id]
  (boolean (and (get @shown id) (seq @(:streams (chat-host id))))))

(defonce ^:private watched
  ;; chat id -> when the permission it waits on was first seen, or nil when it waits on none. A
  ;; chat is watched from its first send in this process; a restart drops what it waited on, as
  ;; it drops the agent that asked.
  (atom {}))

(defn- asking? [t]
  (boolean (some #(and (= :permission (:kind %)) (nil? (:answer %))) (:items t))))

(declare conversation)

(defn- watch!
  "Keep track of when chat `id` begins waiting on a permission, once per process."
  [id]
  (when-not (contains? @watched id)
    (swap! watched assoc id nil)
    (chat/subscribe! (conversation id)
                     (fn [t]
                       (if (asking? t)
                         (when-not (get @watched id)
                           (swap! watched assoc id (System/currentTimeMillis))
                           (when (watching? id) (seen! id)))
                         (swap! watched assoc id nil))))))

(defn ^{:malli/schema [:=> [:cat] :any]}
  catch-up!
  "Look at each chat with a turn whose end's work is owed (`chat/end-owed?`), as a dashboard that starts:
   one that ended while none was there has it done — its chat is marked as having an answer the person
   has not seen, a UI chat's worktree put back onto main — and one that runs is watched to its end. A UI chat whose
   session is down is left until it is opened, since looking at it would bring that up. Nothing in a preview."
  []
  (when-not (preview/previewing?)
    (doseq [id (chat-ids)
            :let [c (conversation id)]
            :when (and (chat/end-owed? c) (or (:dir c) (lifecycle/runtime-of (:session c) {:project (:project c)})))]
      (try (watch! id) (catch Exception e (println (str "[nido] chat " id " was not looked at: " (ex-message e))))))))

(defn- label-of
  "A chat's label from a message's words: their first line, cut to 60; nil when they have none,
   so a message of images alone leaves the chat to be labelled by the next one with words."
  [words]
  (let [line (str/trim (str (first (str/split-lines (str words)))))]
    (cond (str/blank? line)    nil
          (> (count line) 60) (str (subs line 0 59) "…")
          :else               line)))

(defonce ^:private sent-from
  ;; chat id -> the page path of the send being accepted now, read by its refs and kept as the
  ;; chat's :page once the agent took the message. A send's refs and its acceptance run one after
  ;; the other inside the same guard, so the value read is the send's own.
  (atom {}))

(declare desk)

(defn- conversation
  "Chat `id`'s conversation, as its role makes it, told what its role is told: the operator as the
   clutch's, run in its operator directory (`write-operator!`), its conversation id and its history
   kept in the chat's own directory (`conversation-file`, `history-file`); a UI specialist in a
   session of nido's own named by the chat's id, run in that session's worktree, which a turn's end
   hands to `nido.ui.chat-change`. A send keeps each image it carries for a relay before the agent
   hears of it, recording its digest in the chat's own state, names it to the agent by digest, and
   gives a chat its label from its first message with words; a UI specialist's also keeps the page
   it was sent from. A turn's end is when the chat has something the person has not seen, unless a
   panel has it open."
  [id]
  (let [log   (read-log id)
        role  (role-of log)
        ui?   (= :ui role)
        ended (fn [_]
                (update-state! id assoc :turn-ended-at (System/currentTimeMillis))
                (when (watching? id) (seen! id)))]
    (merge
     (case role
       :ui
       {:project "nido" :session id :name id :role :ui :instructions (ui-instructions)
        :on-turn-end (fn [c] (ended c) (change/after-turn! (desk id)))}
       :explorer
       (let [p (explored log)]
         {:project nil :session "explorer" :name id :role :explorer :instructions (explorer-instructions p)
          :dir (fn [_] (let [r (snapshot/checkout! p id)]
                         (or (:dir r) (throw (ex-info (str "No copy of " p "'s main to explore: " (:why r)) r)))))
          :denied ["Bash" "Edit" "Write" "MultiEdit" "NotebookEdit"]
          :id-file (conversation-file id)
          :history-file (history-file id)
          :on-turn-end ended})
       {:project nil :session "operator" :name id :role :operator :instructions instructions
        :dir (fn [_] (write-operator!))
        :id-file (conversation-file id)
        :history-file (history-file id)
        ;; one closed while a turn ran ends with the turn
        :on-turn-end (fn [c] (ended c) (when-not (live-chat? id) (chat/stop! c)))})
     {:backend {:send! (fn [c words refs images]
                         ;; the digests it kept are recorded in the chat's own state, so whatever
                         ;; moves the chat knows the attachments it names
                         (when-let [kept (seq (filter string? (map wcore/keep-chat-image! images)))]
                           (update-state! id update :images (fnil into #{}) kept))
                         (when-let [sent (chat/send! c words (into (vec refs) (image-refs images)) images)]
                           (when-let [label (when (str/blank? (:label (read-state id))) (label-of words))]
                             (update-state! id assoc :label label))
                           (when-let [page (and ui? (get @sent-from id))]
                             (update-state! id assoc :page page))
                           (watch! id)
                           sent))}})))

(defn- anchor-refs
  "Chat `id`'s anchor as the reference a message carries: where the chat belongs at the send."
  [id]
  (let [{:keys [anchor]} (where (read-log id))]
    [(if anchor
       {:label  (str "chat · pinned to " (anchor-words anchor))
        :detail (str "This chat is pinned to "
                     (if (:ws-id anchor)
                       (str "workstream " (:project anchor) " " (:ws-id anchor)
                            ": it is shown wherever that workstream is open")
                       (str "the page " (anchor-words anchor) ": it is shown there"))
                     ", where the person comes back to it.")}
       {:label  "chat · follows the person"
        :detail (str "This chat is pinned nowhere: it follows the person from page to page, so its "
                     "earlier messages may have been sent from other places.")})]))

(defn- view-of [id]
  {:id (str "chat-" id) :router (host/router (str "/_chat/c/" id)) :attach? true})

(def ^:private draft-chat
  "What the panel with no conversation yet stands on: a transcript that is empty and never
   changes, so its stream carries only the images staged for the first message — which starts a
   chat and takes them with it."
  {:backend {:transcript (fn [_] {:items []})
             :subscribe! (fn [_ _] (fn []))}})

(defn- draft-host
  "The host serving the empty panel's composer under /_chat/new: its stream, and the images
   staged before any chat exists."
  []
  (host/host draft-chat {:id draft-id :router (host/router "/_chat/new") :attach? true}
             ["_chat" "new"] (constantly [])))

(defn- bar
  "Chat `id`'s change bar — a UI specialist's unlanded change and how its last publish went — on
   its conversation's panel instance, whose busy signal holds it back while a turn runs."
  [id]
  (let [{vid :id router :router} (view-of id)]
    (block/render panel/change-bar vid (select-keys (change/bar (desk id)) [:change :publishing])
                  {} router)))

(defn- bar-event [id] (wire/patch-elements-event (host/html (bar id))))

(defonce ^:private explorer-locks (atom {}))

(defn- explorer-lock
  "The one lock an Explorer chat's send acceptance and its close are each decided under, interned
   per chat so every thread asking about `id` gets the same object."
  [id]
  (or (get @explorer-locks id)
      (get (swap! explorer-locks update id #(or % (Object.))) id)))

(defn- chat-host
  "The host serving chat `id`'s conversation under /_chat/c/<id>. A UI specialist's send is
   accepted inside its session's worktree lock, and a stream opening on it rejoins main — a
   dashboard restarted after a landing does that when the chat is opened — and draws its bar;
   neither while its session is `leaving?`. An
   Explorer's send is accepted under its chat's lock, which its close is decided under too, and
   only while the chat is live — so no send starts a turn, and makes its copy of main again, after
   the close deleted it."
  [id]
  (let [p   (fn [req] (place/place req))
        role (role-of (read-log id))
        ui? (= :ui role)
        h   (host/host (conversation id) (view-of id) ["_chat" "c" id]
                       (fn [req]
                         (let [pl (p req)]
                           (when ui? (swap! sent-from assoc id (get-in pl [:page :path])))
                           (concat (place/references pl) (anchor-refs id)
                                   ;; read under the worktree lock the send is accepted in
                                   (when ui? (change/outcome-refs (desk id)))))))]
    (cond-> h
      ui? (assoc :guard   (fn [f] (change/guard (desk id) f))
                 :opening (fn [] (when-not (leaving? id) (change/rejoin! (desk id)) [(bar-event id)])))
      (= :explorer role)
      (assoc :guard (fn [f] (locking (explorer-lock id) (when (live-chat? id) (f))))))))

(defn- desk
  "A UI specialist's session as `nido.ui.chat-change` holds it: its conversation takes the notes,
   and every open panel's bar is redrawn when the change moves."
  [id]
  {:project   "nido"
   :session   id
   :chat      (conversation id)
   :on-change (fn [] (host/broadcast! (chat-host id) (bar-event id)))
   :open?     (fn [] (and (live-chat? id) (not (leaving? id))))})

;; ---------------------------------------------------------------------------
;; What a place shows

(defn- visible
  "The ids of the chats visible at `anchor`: those pinned to it and those following the person."
  [anchor]
  (for [id (chat-ids)
        :let [w (where (read-log id))]
        :when (and w (not (:closed? w))
                   (or (nil? (:anchor w)) (and anchor (= anchor (:anchor w)))))]
    id))

(defn- unseen?
  "Whether chat `id` ended a turn, or began waiting on a permission, after the person last had it
   open."
  [id]
  (let [{:keys [seen-at turn-ended-at]} (read-state id)
        seen (or seen-at 0)
        asked (get @watched id)]
    (boolean (or (and turn-ended-at (> turn-ended-at seen))
                 (and asked (> asked seen))))))

(defn- status-of [id t]
  (cond (asking? t)  :asking
        (:busy? t)   :busy
        (unseen? id) :unseen))

(def ^:private follow-js
  "Announce every change of the page's location as a `nido-location` event on the window, once per
   page. No `$` or `@` in it: Datastar would read either as a signal or an action."
  "(function(){
  if (window.nidoLocation) return;
  window.nidoLocation = location.href;
  function moved(){ if (location.href !== window.nidoLocation) { window.nidoLocation = location.href; window.dispatchEvent(new Event('nido-location')); } }
  ['pushState', 'replaceState'].forEach(function(k){ var f = history[k]; history[k] = function(){ var r = f.apply(this, arguments); moved(); return r; }; });
  window.addEventListener('popstate', moved);
  window.addEventListener('pageshow', function(e){ if (e.persisted) window.dispatchEvent(new Event('nido-location')); });
})()")

(defn- state-project-js
  "Write `project`, the one the panel was drawn for, into the page's location as its `?scope=` when
   the location does not name it already. No `$` or `@`, as in `follow-js`, and one expression, no
   statements: Datastar splits an expression on semicolons."
  [project]
  (let [p (action/js-string project)]
    (str "new URLSearchParams(location.search).get('scope') === " p
         " || history.replaceState(history.state, '', location.pathname + '?'"
         " + new URLSearchParams(Object.assign(Object.fromEntries(new URLSearchParams(location.search)), {scope: " p "}))"
         " + location.hash)")))

(defn- restate-project-js
  "`state-project-js` for a panel redrawn for the location `path`: it writes only while the page is
   still there, since a redraw can arrive after the location moved on. Each is worded uniquely:
   Datastar runs a patched expression again only when its text changed, and the page can come back
   to a location naming no project."
  [project path]
  (str (action/js-string (random-uuid)) " && location.pathname + location.search === " (action/js-string path)
       " && (" (state-project-js project) ")"))

(def ^:private ask-again-id "nido-chat-ask-again")

(defn- ask-again-event
  "Has each panel that hears it ask again for the chats at the place it is at, as a change of its
   location does. Worded uniquely, as `restate-project-js` is."
  []
  (wire/patch-elements-event
   (host/html [:span {:id ask-again-id :hidden true
                      "data-init" (str (action/js-string (random-uuid)) " && window.dispatchEvent(new Event('nido-location'))")}])))

(defn- render-panel
  "The side panel showing the chats visible at `anchor`, open or closed as `open?` says: those that
   follow the person first, then those pinned here, each newest first, with the one the person
   last had open, open. `state-js`, given when the page shows one project, is the script writing
   that project into the page's location (`state-project-js`, `restate-project-js`)."
  [anchor open? state-js]
  (let [ids     (visible anchor)
        logs    (into {} (map (juxt identity read-log)) ids)
        states  (into {} (map (juxt identity read-state)) ids)
        latest  (fn [id] (max (or (:at (peek (logs id))) 0)
                              (or (get-in states [id :seen-at]) 0)
                              (or (get-in states [id :turn-ended-at]) 0)))
        pinned? (fn [id] (some? (:anchor (where (logs id)))))
        ordered (sort-by (juxt pinned? (comp - latest)) ids)
        open-id (when (seq ordered)
                  (apply max-key #(or (get-in states [% :seen-at]) 0) (reverse ordered)))
        open    (names/signal (:id panel/panel) panel-id :open)
        busy-of (when open-id (str "chat-" open-id))]
    (list
     ;; The toggle lights while the open chat's turn runs, reading that chat's busy signal; the
     ;; signal is seeded here, ahead of the toggle, since an expression reading a signal that
     ;; does not exist yet never runs again.
     (when busy-of
       [:div {:id "nido-chat-busy" :hidden true
              "data-signals__ifmissing"
              (action/signals
               (assoc-in {} (conj (names/signal-root (:id panel/panel) busy-of) "busy")
                         (boolean (:busy? (chat/transcript (conversation open-id))))))}])
     (block/render
     panel/panel panel-id
     {:transcript {:items []}
      :open?      open?
      :heading    "nido"
      :busy-of    busy-of
      :roles      (roles-at anchor)
      :chats      (vec (for [id ordered
                             :let [t    (chat/transcript (conversation id))
                                   o?   (= id open-id)
                                   role (role-of (logs id))
                                   ui?  (= :ui role)]]
                         {:id      id
                          :label   (or (not-empty (get-in states [id :label])) "New chat")
                          :where   (when-not (pinned? id) "follows you")
                          :role    (role-label role)
                          :pinned? (boolean (pinned? id))
                          ;; An Explorer is neither moved nor unlinked (`handle!`), so its row
                          ;; offers no control that would do nothing.
                          :stays?  (= :explorer role)
                          :status  (status-of id t)
                          :open?   o?
                          :body    (when o?
                                     (let [{vid :id router :router} (view-of id)]
                                       (block/render panel/panel vid
                                                     (cond-> {:transcript t :bare? true :attach? true :live? true}
                                                       (and ui? (not (leaving? id))) (assoc :bar (bar id))
                                                       ;; Once a message was sent from a page, the
                                                       ;; preview opens at that page.
                                                       (and ui? (get-in states [id :page]) (not (leaving? id)))
                                                       (assoc :preview (str "/_chat/c/" id "/preview")))
                                                     {} router)))}))
      :empty      (block/render panel/panel draft-id
                                {:transcript {:items []} :bare? true :attach? true :live? true
                                 :roles (roles-at anchor)}
                                {} (host/router "/_chat/new"))
      :extra      [;; The empty panel offers no role choice of its own: its first message starts a
                   ;; chat in the role chosen beside New chat, copied into the draft's role signal.
                   [:span {:hidden true
                           "data-effect" (str "$" (names/signal (:id panel/panel) draft-id :role)
                                              " = $" (names/signal (:id panel/panel) panel-id :role))}]
                   [:span {:hidden true
                           "data-effect" (str "document.cookie = " (action/js-string (str cookie "=")) " + ($" open " ? 1 : 0)"
                                              " + '; path=/; max-age=31536000; samesite=lax'")
                           "data-on:keydown__window"
                           (str "if ((evt.metaKey || evt.ctrlKey) && (evt.key === 'i' || evt.key === 'I'))"
                                " { evt.preventDefault(); $" open " = !$" open " }")}]
                   ;; Whether the person is reading the open chat: reported when the panel is
                   ;; drawn and whenever it is expanded or collapsed.
                   (when open-id
                     [:span {:hidden true
                             "data-effect" (str "$" open " ? " (action/request :post (action/url ["_chat" "shown" open-id]) "{filterSignals: {include: /^$/}}")
                                                " : " (action/request :post (action/url ["_chat" "hidden" open-id]) "{filterSignals: {include: /^$/}}"))}])
                   ;; Ahead of the listener below: the panel is already drawn for that project.
                   (when state-js
                     [:span {:hidden true "data-init" state-js}])
                   ;; Where a chat's own streams have a panel ask again (`ask-again-event`).
                   [:span {:id ask-again-id :hidden true}]
                   ;; Every change of the location after the page was drawn — the pane's
                   ;; replaceState as its reading position moves, a step back or forward, a page
                   ;; restored from the browser's cache — has the panel ask again for the chats
                   ;; at the place the request states (its Referer).
                   ;; A start made outside the panel — the Explore tab's — opens it.
                   [:span {:hidden true
                           "data-on:nido-chat-open__window" (str "$" open " = true")}]
                   [:span {:hidden true
                           "data-init" follow-js
                           "data-on:nido-location__window"
                           (str "@post('/_chat/here', {filterSignals: {include: /^$/}})")}]]}
     {} (host/router "/_chat")))))

;; ---------------------------------------------------------------------------
;; The interface

(defn ^{:malli/schema [:=> [:cat :map] :boolean]}
  open?
  "Whether the request's page should render the chat open: what the person last left it as."
  [req]
  (boolean (some->> (get-in req [:headers "cookie"])
                    (re-find (re-pattern (str "(?:^|;\\s*)" cookie "=1(?:;|$)"))))))

(defn ^{:malli/schema [:=> [:cat :map :boolean] :any]}
  panel
  "The side panel for the page `req` draws, open or closed as `open?` says: the chats visible at
   that page's own place, with what keeps it honest across pages — the cookie that remembers it
   open or closed, ⌘I/Ctrl+I to open and close it, and its following the location as it changes.
   nil in a dashboard that is itself a preview, which drives no chat."
  [req open?]
  (when-not (preview/previewing?)
    (let [pl (place/page-place req)]
      (render-panel (anchor-of pl) open? (some-> (get-in pl [:page :project]) state-project-js)))))

(defn ^{:malli/schema [:=> [:cat] [:set :map]]}
  unseen
  "The anchors of workstreams with a chat pinned to them that ended a turn, or began waiting on a
   permission, after the person last had it open — each `{:project :ws-id}`. A page anchor naming a
   project is no workstream's, and is never among them."
  []
  (into #{}
        (keep (fn [id]
                (let [{:keys [anchor closed?]} (where (read-log id))]
                  (when (and (:ws-id anchor) (not closed?) (unseen? id)) anchor))))
        (chat-ids)))

(defn- panel-patch
  "The SSE event redrawing the panel for the location `req` was sent from, as a page drawn there
   would draw it: a location naming no project shows the one such a page is drawn for, which is
   then written into the location, so a send from it is placed there too."
  [req]
  (let [path    (get-in (place/place req) [:page :path])
        [uri q] (some-> path (str/split #"\?" 2))
        pl      (place/page-place (assoc req :uri uri :query-string q))]
    (wire/patch-elements-event
     (host/html (render-panel (anchor-of pl) (open? req)
                              (some-> (get-in pl [:page :project]) (restate-project-js path)))))))

(defn- body-bytes [req]
  (when-let [b (:body req)] (if (string? b) (.getBytes ^String b "UTF-8") (.readAllBytes ^java.io.InputStream b))))

(defn- with-body [req ^bytes bs]
  (assoc req :body (when bs (java.io.ByteArrayInputStream. bs))))

(declare role-asked)

(defn- start-from-draft!
  "A first message written where no chat was visible: a chat pinned to the place it was sent from,
   in the role it asks for (`role-asked`), started with it. Nothing starts when the draft has
   neither words nor staged images, when the panel's decoder refused the body, or when the place
   does not offer the role."
  [req]
  (let [bs     (body-bytes req)
        fields (:ok (host/decode :send draft-id (with-body req bs)))
        words  (str/trim (str (:text fields)))]
    (if (or (nil? fields) (and (str/blank? words) (not (host/staged? (draft-host)))))
      (host/sse)
      (let [id     (new-id)
            p      (place/place req)]
        (if-not (start! id (anchor-of p) (role-asked req (:role fields)))
          (host/sse (panel-patch req))
          (do
            (seen! id)
            ;; The images staged in the empty panel go with the message that starts the chat.
            (host/take-staged! (draft-host) (chat-host id))
            (host/handle! (assoc (chat-host id)
                                 :view (assoc (view-of id) :id draft-id :attach? false)
                                 :on-sent (fn [] [(panel-patch req)]))
                          (with-body (assoc req :uri (str "/_chat/c/" id "/send")) bs))))))))

(defn- role-asked
  "The role a start asks for, read one way on both start endpoints: `?role=` when the request
   carries it (the Explore tab's start), else `posted`, the choice the panel's decoder read; the
   operator when neither names one, and the word itself, a string, when it names no role, so a
   refusal can say what was asked for."
  [req posted]
  (let [v (or (some->> (:query-string req) (re-find #"(?:^|&)role=([^&]*)") second)
              posted)]
    (or (role-named v) (str v))))

(defn- new-role
  "The role a New chat asks for, or nil when the panel's decoder refused the body: an unread choice
   is not the operator's."
  [req]
  (when-let [fields (:ok (host/decode :new-chat panel-id req))]
    (role-asked req (:role fields))))

(defn- preview-address
  "The address of the page chat `id`'s latest message was sent from, as its session's preview serves
   it, started where none runs: on the preview's own origin, so the page and every request it makes
   are the preview's. A preview that will not start says why. Asked under its session's worktree
   lock, so no preview is started for a chat a close has been decided for."
  [id]
  (try
    (if-let [base (change/guard (desk id) #(preview/url "nido" id))]
      {:status 200 :headers {"Content-Type" "text/plain; charset=utf-8"}
       :body (str base (or (:page (read-state id)) "/"))}
      {:status 404 :body ""})
    (catch Exception e
      {:status 502 :headers {"Content-Type" "text/plain; charset=utf-8"}
       :body (if (preview/waiting? e) (ex-message e) (str "The preview did not start: " (ex-message e)))})))

(defn- worktree-of [id]
  (:wt-path (lifecycle/session-coords id {:project "nido"})))

(defn- destroy-session!
  "Destroy the session of the UI specialist chat `id`, whose close at `at` was taken, off the
   request: its preview stopped, then its session destroyed, worktree included, and only then the
   chat closed, every panel showing it asking again. A destroy that is refused or fails leaves the
   chat open and says why in it, with the way out; one that has not ended within `destroy-ms` is
   said there too and may be closed again, which its own late end then neither undoes nor reports."
  [id at token]
  (let [c     (conversation id)
        mine? (fn [m] (= token (get-in m [id :token])))
        ended (future
    (let [why (try
                ;; the destroy stops it too, and says of one it cannot end
                (try (preview/stop! "nido" id) (catch Exception _ nil))
                (lifecycle/destroy! id {:project "nido"})
                (when (live-chat? id) (append! id :closed at))
                nil
                (catch Throwable e (or (ex-message e) (str e))))
          [was] (swap-vals! closing #(cond-> % (mine? %) (dissoc id)))]
      (cond
        (nil? why) (host/broadcast! (chat-host id) (ask-again-event))
        (and (mine? was) (live-chat? id))
        (chat/note-error! c (str "The chat was not closed: " why
                                 "\n\nClose the chat again to go on, or run `nido session:destroy :project nido "
                                 id "` yourself.")))))]
    (future
      (when (and (= ::late (deref ended destroy-ms ::late))
                 (mine? (swap! closing #(cond-> % (mine? %) (assoc-in [id :late?] true)))))
        (chat/note-error! c (str "The chat is not closed yet: taking its session down has not ended after "
                                 (quot destroy-ms 60000) " minutes. It may still end by itself, and the chat then closes."
                                 "\n\nClose the chat again to try once more, or run `nido session:destroy :project nido "
                                 id "` in a terminal to see where it stops."))))))

(defn- close-ui!
  "Close the UI specialist chat `id` at `at`, deciding inside its session's worktree lock, so no
   send is accepted meanwhile: refused — said in the conversation, the chat left open — while its
   session holds a change main does not have, a publish of it runs, its worktree exists but cannot
   be read, or a turn runs or a send has not begun its turn (its conversation will not end). A
   close that is taken has ended the conversation; its session is then destroyed
   (`destroy-session!`), the chat shown, and taking no message, until that is done; no other close
   is taken meanwhile, unless that destroy has outlasted its bound. Taken again
   after a destroy that stopped part-way, it goes on with that: what is missing from its worktree
   is no edit, and the destroy itself looks at what is still there."
  [id at]
  (let [;; the chat's own say of whether it is open: one whose worktree is partly removed is closed again
        d (assoc (desk id) :open? (fn [] (and (live-chat? id)
                                             (let [begun (get @closing id)] (or (nil? begun) (:late? begun))))))
        token (str (java.util.UUID/randomUUID))
        c (:chat d)
        refuse (fn [why] (chat/note! c (str "The chat was not closed: " why)) false)
        taken  (change/guard
                d
                (fn []
                  (let [{:keys [change publishing unreadable]} (when-not (leaving? id) (change/bar d))]
                    (cond
                      change               (refuse (str "it holds an edit main does not have. Publish it "
                                                        "or throw it away, then close the chat."))
                      (:running? publishing) (refuse "its change is being published.")
                      (and unreadable (some-> (worktree-of id) fs/exists?))
                      (refuse (str "its worktree cannot be read, so whether it holds an edit is not "
                                   "known: " unreadable))
                      (not (chat/reset! c)) (refuse "a turn is running; stop it first.")
                      :else (do (swap! closing assoc id {:token token}) true)))))]
    (when taken
      (chat/note! c "Closing this chat: its session is being taken down.")
      (destroy-session! id at token))
    ;; what came of it is said in the chat, so the chat pressed is the one shown
    (seen! id)
    (boolean taken)))

(defn- close-explorer!
  "Close the Explorer chat `id` at `at`: its conversation ended and its copy of main deleted —
   refused, said in the conversation, while a turn runs. Decided under the chat's lock, which a
   send's acceptance holds too (`chat-host`), so no send falls between the close and the copy's
   deletion, and none is accepted after it."
  [id at]
  (locking (explorer-lock id)
    (let [c (conversation id)]
      (if-not (chat/reset! c)
        (do (chat/note! c "The chat was not closed: a turn is running; stop it first.") false)
        (do (append! id :closed at)
            (snapshot/release! (explored (read-log id)) id)
            true)))))

(defn- ui-request
  "One request of a UI specialist chat's own beyond its conversation's: publishing the change its
   bar showed (`publish?rev=`), throwing it away (`revert`), or asking where its preview is
   (`preview`), which starts it — so it is a POST, which carries the person's key; nil for any
   other."
  [id {:keys [request-method query-string]} verb]
  (case [request-method verb]
    [:post "publish"] (do (change/publish! (desk id) (some->> query-string (re-find #"(?:^|&)rev=([0-9a-f]+)") second))
                          {:status 204})
    [:post "revert"]  (do (change/revert! (desk id)) {:status 204})
    [:post "preview"] (preview-address id)
    nil))

(defn ^{:malli/schema [:=> [:cat :map] [:maybe :map]]}
  handle!
  "One request under /_chat: the chats visible at the place the request states (`here`), a new
   chat pinned there in the role it posts (`new`, or a first message sent from the empty panel,
   `new/send`, taking the images staged there — `new/attach`, `new/unattach`, `new/image`, over
   `new/stream`), opening, pinning, unlinking or closing one (`open`, `pin`, `unlink`, `close`,
   each `/<id>`), the panel saying it shows one expanded or collapsed (`shown`, `hidden`), or one
   request of one chat's conversation (`c/<id>/…`) — for a UI specialist also `c/<id>/publish`,
   `c/<id>/revert` and `c/<id>/preview`, none of them while its session is `leaving?` — or nil for
   any other path, and for every path in a dashboard that is itself a preview."
  [{:keys [uri request-method] :as req}]
  (let [[root verb id & more] (vec (remove str/blank? (str/split (str uri) #"/")))
        now-at (fn [] (anchor-of (place/place req)))
        redraw (fn [] (host/sse (panel-patch req)))]
    (when (and (= "_chat" root) (not (preview/previewing?)))
      (if (and (= "new" verb) (#{"stream" "attach" "unattach" "image"} id))
        (host/handle! (draft-host) req)
        (case [request-method verb]
          [:post "here"]   (redraw)
          [:post "new"]    (if (= "send" id)
                             (start-from-draft! req)
                             (let [nid (new-id)]
                               (when (start! nid (now-at) (new-role req)) (seen! nid))
                               (redraw)))
          [:post "open"]   (when (live-chat? id) (swap! shown assoc id true) (seen! id) (redraw))
          [:post "shown"]  (when (live-chat? id) (swap! shown assoc id true) (seen! id) {:status 204})
          [:post "hidden"] (when (live-chat? id) (swap! shown assoc id false) {:status 204})
          ;; An Explorer stays pinned to its project's Explore tab: it is neither moved nor
          ;; unlinked, so no other place lists it and it is kept for the project it explores.
          [:post "pin"]    (when (live-chat? id)
                             (when-let [a (when-not (= :explorer (role-of (read-log id))) (now-at))]
                               (append! id :pinned a))
                             (redraw))
          [:post "unlink"] (when (live-chat? id)
                             (when-let [a (when-not (= :explorer (role-of (read-log id)))
                                            (:anchor (where (read-log id))))]
                               (append! id :unlinked a))
                             (redraw))
          [:post "close"]  (when (live-chat? id)
                             (case (role-of (read-log id))
                               :ui       (close-ui! id (now-at))
                               :explorer (close-explorer! id (explore-anchor (explored (read-log id))))
                               ;; an agent whose turn runs ends at the turn's end (`conversation`)
                               (do (append! id :closed (now-at)) (chat/stop! (conversation id))))
                             (redraw))
          (when (and (= "c" verb) (live-chat? id) (seq more))
            (let [ui? (= :ui (role-of (read-log id)))
                  h   (cond-> (chat-host id)
                        ;; A UI specialist's first message from a row redraws the panel, which
                        ;; then offers the preview at the page it was sent from.
                        (and ui? (nil? (:page (read-state id))))
                        (assoc :on-sent (fn [] [(panel-patch req)])))]
              (or (host/handle! h req)
                  (when (and ui? (not (leaving? id))) (ui-request id req (first more)))))))))))
