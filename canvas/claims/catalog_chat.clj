(ns canvas.claims.catalog-chat
  "The claims the catalog-chat design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements it
   is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.integration.acp :refer [acp-transcript]]
            [canvas.session.chat :refer [session-chat]]
            [canvas.session.preview :refer [session-preview]]
            [canvas.strata :refer [ui-blocks]]
            [canvas.ui.catalog-chat :refer [ui-catalog-chat]]
            [canvas.ui.surface :refer [ui-catalog ui-catalog-scenes ui-components-chat ui-server]]))

(Claim closed-is-just-the-catalog
  "With the chat closed, /_catalog shows the scene frame beside the chat's side panel narrowed to its toggle; no composer, prompt text, status row, picker or mark is on screen, and the scene page inside the frame carries none of them outside the chat block's own scenes, which render the panel as the catalog renders every block. The toggle at the panel's top-left, or ⌘I from the page or the frame, opens the panel, which widens from the right and narrows the frame rather than covering it; below 1000px wide it overlays. The same toggle closes it, and closing ends select mode and removes every mark from the frame. The open state is in the page's URL, so a reload keeps it."
  {:evidence "round" :owner canvas.ui.catalog-chat/page :reads [canvas.ui.catalog-chat/page] :kind "guarantee" :source "judged"})

(Claim turn-state-from-send-to-end
  "From the fold of the person's message until the turn ends, the panel shows a status row, derived from the transcript alone, naming the phase: waiting before the agent's first update, thinking while a thought streams, running with the tool's title while a tool call is pending or in progress, writing while a reply streams, and working otherwise; while a permission request made in this turn, after the person's message, is unanswered, the phase is waiting for your answer whatever else holds, and one left from an earlier turn counts for nothing. It shows the time since the turn started, counted in the browser from the time the transcript carries, and it is a polite live region. A reply's text appears as its chunks arrive. Stop is offered for the whole turn and keeps what has arrived. With no turn running there is no status row."
  {:evidence "round" :owner ui-components-chat :reads [ui-components-chat] :kind "guarantee" :source "judged"})

(Claim progressive-disclosure
  "A thought is shown open while it streams and collapsed once it is finished. A tool call is collapsed while it is pending, running or completed, and open when it has failed. A tool's output scrolls inside a bounded box rather than growing the log without limit."
  {:evidence "round" :owner ui-components-chat :reads [ui-components-chat] :kind "guarantee" :source "judged"})

(Claim picks-are-removable-context
  "In select mode, which stays on until the person turns it off, presses Esc or closes the chat, clicking an element of a scene toggles it in or out of the picks; the picker's own controls and the scene's frame are never picked. Each pick is a numbered chip in the composer with a control that removes it, and the element it names carries that chip's number as a mark on the frame; the picks are numbered in the order they were made, so removing one renumbers those after it, chip and mark alike, and unmarks its element. A send carries every pick to the agent, with the person's words, and the sent message shows them as numbered chips, including after a replay. A send clears the picks and their marks."
  {:evidence "round" :owner ui-catalog-chat :reads [canvas.ui.catalog-chat/page canvas.ui.catalog-chat/handle!] :kind "guarantee" :source "judged"})

(Claim one-acp-parse
  "ACP's update shapes are read in the transcript fold alone: what it yields are transcript items, the only thing the panel renders."
  {:evidence "round" :owner acp-transcript :reads [canvas.integration.acp/fold acp-transcript] :kind "guarantee" :source "judged"})

(Claim transcript-is-derived
  "A chat without a :history-file keeps only its ACP session id on disk, and its transcript is rebuilt by load-and-replay whenever its process is gone — save that a conversation moved from the directory it was kept for, or one whose agent was refused its sign-in before it answered anything, is not loaded: the next message begins a fresh one, with a note saying so. A chat with one also keeps its transcript there — after each accepted message, at each turn's end and with each note, answer and start — and a process that does not hold the transcript seeds it from that file rather than replaying it. Either way a daemon restart costs a conversation nothing it kept but its replay or reading time; a chat without a :history-file loses the notes and errors this process alone held, which its agent's history never carried."
  {:evidence "round" :owner session-chat :reads [session-chat] :kind "guarantee" :source "judged"})

(Claim chat-denied-the-named-push-and-land-forms
  "A chat's agent runs with permissions skipped, and session-chat starts it denied the command forms its deny list names — `jj git push`, `git push`, `command git push`, `jj bookmark set main`, `jj bookmark move main`, `bb nido:land` bare or with arguments, and `bb nido:land:record` or `nido land:record` — which Claude Code applies before it consults the mode. The claim covers those forms and no other: a push or a landing written another way is not denied by it."
  {:evidence "round" :owner session-chat :reads [session-chat] :kind "guarantee" :source "judged"})

(Claim panel-renders-a-value
  "The chat panel, its side form, its items, its status row and its chips render from a transcript or picks value, the URLs their controls post to and the options they are given, and read nothing else."
  {:evidence "round" :owner ui-components-chat :reads [ui-components-chat] :kind "guarantee" :source "judged"})

(Claim panel-renders-a-value-scenes
  "Every state of a conversation the panel draws differently has a scene over a literal value: the empty panel; every kind of transcript item, a tool call in each of its statuses, one that finished folded and one that failed open, a permission request before and after its answer, a thought and a reply while they stream and once done, a message with and without picks and images; every phase the status row names, and the time since the turn began; the composer with picks and with staged images; a list of several chats, with each mark a chat's row carries; and the side panel open, closed, and closed while a turn runs."
  {:evidence "round" :owner ui-components-chat :reads [ui-components-chat] :kind "guarantee" :source "judged"})

(Claim chat-leads-the-catalog
  "The chat panel's group is the first in groups."
  {:evidence "round" :owner canvas.ui.surface/groups :reads [canvas.ui.surface/groups] :kind "guarantee" :source "judged"})

(Claim chat-leads-the-catalog-catalog-covers-chat
  "The catalog test covers the chat block's namespace, so the catalog renders every one of the panel's scenes."
  {:evidence "round" :owner ui-catalog-scenes :reads [canvas.ui.surface/groups ui-catalog-scenes] :kind "guarantee" :source "judged"})

(Claim pick-is-stable
  "A picked element is named by its block, its scene and a path of child steps from the scene's frame. The same element gets the same path on every render of the same code, so a mark is redrawn on the same element after the frame reloads."
  {:evidence "round" :owner ui-catalog :reads [ui-catalog] :kind "guarantee" :source "judged"})

(Claim preview-is-the-sessions-code
  "While the conversation of the catalog's design session has begun and was not reset, the catalog's frame shows that session's worktree, served by session-preview's process started from it, while that process answers, and never the dashboard's own scenes in its place: while none answers it shows a page that says how the preview stands, worked out as the frame asks, and that asks again by itself until one does. The pages open when a conversation's first message was sent are excepted: each keeps the dashboard's own scenes, which it showed until then, until that turn has ended and its preview was refreshed, or until the page's stream is opened anew. A preview that is only stopped is started when a catalog page's frame has loaded, unless a turn runs or a publish or a rejoin holds the worktree then; one whose last start failed is not started so, but by the refresh that follows the agent's next turn or a change published or thrown away. After each refresh every open frame reloads from it. When the process does not start, the conversation says, under the turn, that the preview was not refreshed and why, and so it does of one that waits for memory; one that waited and then exited, or never answered, or whose session has ended, is said in the frame alone."
  {:evidence "round" :owner ui-catalog-chat :reads [canvas.ui.catalog-chat/page canvas.ui.catalog-chat/handle!] :kind "guarantee" :source "judged"})

(Claim preview-is-the-sessions-code-refresh
  "Each agent turn of the catalog's design session ends, while its chat is open and its session has not ended, with refresh!: a restart of the preview process on the session's worktree as the turn left it, or as it is once brought onto main where a landing had left it behind; nothing is synced or copied. A preview that does not start leaves none running, save one whose process could not be confirmed ended, the one before it or its own, which is tried again each minute until it is [a-preview-ends]; and the conversation says why."
  {:evidence "round" :owner session-preview :reads [canvas.session.preview/refresh! canvas.session.preview/url] :kind "guarantee" :source "judged"})

(Claim streams-are-scoped-to-a-panel
  "The dashboard's open responses are a chat panel's stream and a page's one live stream (/_live, nido.ui.live), which pushes the fragments the page names and a heartbeat; every other response is a finished body."
  {:evidence "round" :owner ui-server :reads [canvas.ui.surface/handle-request ui-server] :kind "guarantee" :source "judged"})

(Claim streams-are-scoped-to-a-panel-patches
  "A chat panel's stream subscription patches only the transcript items, the status row and the busy signal that changed, and is unsubscribed when the browser goes away. A conversation started over — a transcript holding fewer items than the one the stream last sent — is the one exception: it re-renders the whole log, the status row and the busy signal."
  {:evidence "round" :owner session-chat :reads [canvas.session.chat/subscribe! session-chat] :kind "guarantee" :source "judged"})


(Claim preview-holds-every-library-the-dashboard-needs
  "A session's preview is started with every classpath entry the dashboard that starts it was started with: what lies in nido's own tree, its libraries included, is taken from the session's code and never from the tree that dashboard runs, and every dependency from outside that tree is taken as it is."
  {:evidence "test" :owner session-preview :reads [session-preview] :kind "guarantee" :source "judged"})
