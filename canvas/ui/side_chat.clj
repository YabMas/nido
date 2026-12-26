(ns canvas.ui.side-chat
  "Self-spec: `nido.ui.side-chat` — the dashboard's side chats: each a conversation of its own in
   the role the person chose for it when it started, pinned to the place it was started from unless
   the person unlinks it, shown on every page the server draws through the shell with the
   dashboard's context, other than the catalog."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.session.chat :as chat]
            [canvas.session.preview :as preview]
            [canvas.ui.chat-host :as host]
            [canvas.ui.chat-change :as change]
            [canvas.ui.place :as place]
            [canvas.libraries.ui :refer [render signal]]
            [canvas.platform.clutch :as clutch]
            [fukan.common.typing.malli]))

(Kind AnchorEntry
  "One entry of a side chat's anchor log, which only grows: `started` where the chat was begun,
   `unlinked` at the anchor the person took it from, `pinned` at the anchor they pinned it to, or
   `closed` where they ended it — each with when. A `started` entry also says the chat's role,
   `operator`, `ui` or `explorer` — an explorer's naming the project it explores; one that says
   none is an operator, as every chat begun before roles is. An
   anchor is a workstream by project and id when
   the place has one open, else the page's path — together with the project the page shows when
   it is one of the Structure slice's, whose path does not name it — so a workstream anchor is
   told from a page anchor by its id, never by its project. A `pinned` and an `unlinked` entry always name
   one; a `started` entry names one — pinned there — or none, following the person, as a start
   from an unknown place does; a `closed` entry names none when closed from an unknown place. The
   first entry is where the chat came from; the last says where it is: `started` or `pinned` at
   an anchor pins it there, `started` at none or `unlinked` has it follow the person, and `closed`
   shows it nowhere. A log is legal when it starts once, first, and goes on after no close.")

(Module ui-side-chat
  "The dashboard's side chats: each a conversation of its own, in a side panel on every page the
   server draws through the shell with the dashboard's context, other than the catalog, which keeps
   its own chat. A panel shows the chats visible where the person is: those pinned to that place's
   anchor and those that follow the person. A dashboard serving a preview of a session's code shows
   no panel and answers no request under /_chat.

   The operator is the clutch's, not a project's: its agent runs in the clutch's operator
   directory, which this module writes before each agent start — a briefing of the clutch and the
   projects it registers, and nido's bb.edn — with no session brought up. Each chat keeps all
   that is its own, its conversation id and dashboard history included, in its directory, so a
   split that moves the directory moves both; the agent's conversation, which the agent keeps
   outside every home, starts fresh after the move, and the chat says so.

   HIDES the roles — for each, what its agent is told and where it runs: the operator in the
   clutch's operator directory, reaching a workstream's conductor only through nido's tell verb, by
   its own judgment; a UI specialist in a session of its own, named from its chat, whose change is
   previewed, published and thrown away through ui-chat-change, told at each agent start the
   command that runs nido's verbs for the dashboard's clutch, through which it may start a
   workstream when the person asks for one, offered and started only in the clutch that lands
   nido; an Explorer in a read-only copy of
   its project's main that session-snapshot makes for the chat and releases when it closes, told
   the Explore guideline and denied Bash and every file-editing tool, so it reads and writes nothing — each chat's anchor log, where it
   is kept and the one parse through which a stored chat becomes a trusted log or is refused, when
   the person last had each chat open and when each of its permission requests began, the paths a
   chat's actions are served under,
   that each send carries the place of the send request and the chat's anchor and names each image
   to the agent by digest, keeping it for a relay, and that open or closed is kept in a cookie so
   the next page renders it the same. A page draws its panel from its own location, and every
   later change of the location has the panel ask again for the chats visible at the place the
   request states."
  {:child [AnchorEntry]}
  (Operation kept-for
    "The project a chat is kept for, from its stored anchor log: the project of the anchor it is at
     now, its log's last entry, or for a closed chat the one it was closed at — a workstream's, or
     the project a Structure page shows; nothing for a chat following the person, at a page that
     shows no one project, or whose log does not parse."
    {:signature [:=> [:catn [:log-text :string]] [:maybe :string]]})
  (Operation write-operator!
    "Write the clutch's operator directory before an agent start: a briefing naming the current
     clutch and the projects it registers, each command it gives prefixed with shell-env of that
     clutch's child-env, and nido's bb.edn."
    {:signature [:=> [:catn] :string]
     :delegates [clutch/current clutch/child-env clutch/shell-env]})
  (Operation open? "Whether a request's page renders the chat open: what the person last left it as."
    {:signature [:=> [:catn [:req :map]] :boolean]})
  (Operation panel
    "The side panel for the page a request draws, open or closed: the chats visible at that page's
     place, one of them open — the one the person last had open."
    {:signature [:=> [:catn [:req :map] [:open? :boolean]] :any]
     :delegates [render signal host/router chat/transcript place/page-place change/bar preview/previewing?
                 clutch/current]})
  (Operation unseen
    "The workstream anchors with a chat pinned to them whose turn ended, or which waits on a
     permission, since the person last had it open."
    {:signature [:=> [:catn] [:set :map]]
     :delegates [chat/transcript]})
  (Operation catch-up!
    "As a dashboard starts, look at each chat with a turn whose end's work is owed: have it done where
     the turn ended, watch it where it runs; a UI chat whose session is down waits until it is opened."
    {:signature [:=> [:catn] :any]
     :delegates [chat/end-owed? preview/previewing?]})
  (Operation handle!
    "One request under /_chat: the chats visible at the place a request states, or one request of
     one chat — its stream, a send, a stop, a permission answer, an image, opening, unlinking or
     pinning it, the panel expanding or collapsing onto it, starting a new one in a role the place offers, closing
     one, and for a UI specialist publishing or throwing away its change — or nil for any other
     path."
    {:signature [:=> [:catn [:req :map]] [:maybe :map]]
     :delegates [host/host host/handle! place/place place/references write-operator!
                 change/guard change/after-turn! change/publish! change/revert! change/rejoin! change/outcome-refs
                 preview/url preview/stop! preview/previewing? chat/stop! clutch/current]}))
