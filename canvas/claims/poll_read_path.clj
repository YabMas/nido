(ns canvas.claims.poll-read-path
  "The claims the dashboard poll read-path design (workstream ws-20261208-2feb23) commits nido to:
   renders answer from held rows and take no project lock, a person's own act shows at once, and
   identical overlapping polls share one computation.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.work :refer [bring-down! gate held? hold! live-session-names read-gates refresh-list! refresh-selected! sweep! workstream]]
            [canvas.ui.surface :refer [coalesce-polls derive-screen handle-request start! ui-server]]))

(Claim renders-make-no-refresh
  "No dashboard GET render — the pages /, /workstreams and /workstreams/<project>/<id>, and the polls /_fragment/needs, /_fragment/workstreams and /_fragment/workstream/<project>/<id> — takes a project's held-rows lock on its request path: each draws the held rows as they are."
  {:evidence "round" :owner ui-server :reads [handle-request derive-screen] :kind "guarantee" :source "judged"})

(Claim render-never-builds
  "A dashboard render never builds or seeds a project's held rows: for a project whose rows are not held yet (coordinator-work's held? false) derive-screen answers without waiting, reads no held row of it, and draws that project's rows as still loading, never as a project with no workstreams, leaving the first build to the sweep's thread. A selected pane is not a held row: its detail is read on each call from the workstream's records [held-rows-staleness-read-per-call], held or not."
  {:evidence "round" :owner ui-server :reads [derive-screen ui-server] :kind "guarantee" :source "judged"})

(Claim a-dropped-bring-down-says-so
  "A Bring down click that starts nothing because a gate act on the same workstream still runs says so: the answer puts in the board's pane the message a dropped gate click gets. A second click while the workstream's sessions are being brought down starts nothing either, and its row reads as stopping."
  {:evidence "test" :owner handle-request :reads [handle-request] :kind "guarantee" :source "judged"})

(Claim acting-post-refreshes
  "handle-request makes a POST to /workstreams/<project>/<ws-id>/… run coordinator-work's refresh-selected! of that workstream once its act has taken effect and before the act can read as done: for an act made on the request thread, before the response is written; for an act run on a background thread (a gate resolve, a wind-down), on that thread after the act returns and before the workstream's pending mark is cleared. So a render made after the pending mark clears draws the act's effect on the held row."
  {:evidence "round" :owner handle-request :reads [handle-request] :kind "guarantee" :source "judged"})

(Claim one-computation-per-poll
  "Concurrent GET requests for the same polling fragment — /_fragment/needs, /_fragment/workstreams, /_fragment/workstream/<project>/<ws-id> — that are answered as a person's, with the same path, query string and focus cookie, share one computation: a request arriving while one is computing receives that computation's response, or its failure, and starts none; a request arriving after it finished computes afresh, so no response is answered from a computation that had finished before the request arrived. What such a fragment draws reads nothing of the request but those three. A request that says it is asked for a guest's frame, as a dashboard marks each one it passes on to a preview, is not answered as a person's: it shares no computation, and one for such a fragment is told that nothing is served there."
  {:evidence "round" :owner ui-server :reads [coalesce-polls start!] :kind "guarantee" :source "judged"})

(Claim held-rows-staleness
  "With dashboard renders making no refresh, what the held rows show is current as of the last refresh that reached it. A change the core feed makes a refresh for, whether of a workstream's row or of which sessions are up, shows once that refresh installs. Every other change to what they show, one the feed missed among them, shows at the latest once a sweep run started after it installs [refresh-paths]: while the sweep's runs can read the project from the core, within the longer of sweep-period-ms (10 s) and one sweep run, plus one sweep run. Which sessions are up, and with it which finished workstreams the winding-down band shows, is live-session-names' answer, and where it reads that is its own to say. A review claim says what a working turn is doing, never that something runs. While what the core does on the workstream is a working turn, the row shows the review whose claim the core holds, whichever turn took it: a review that died, alone or with its turn, shows beside a working turn until the core ends its claim. While it is anything else, the row shows no review, whether or not the core still holds a claim."
  {:evidence "round" :owner canvas.coordinator.work/coordinator-work :reads [sweep! refresh-selected! hold! live-session-names workstream] :kind "guarantee" :source "judged"})

(Claim shown-from-the-log-acted-on-by-the-runtime
  "What says on the dashboard or in the TUI that a session is up — the board, its winding-down band, a pane's machine facts, the revives owed, the fleet card — goes by live-session-names, read from what the core committed, which asks no heartbeat, port or registry. A revive owed also ends once the registry names its session as registered since it was lost. Two say what the runtime holds instead: the machine page, whose rows are the memory of what runs, and the dev environment's control and status in a workstream's pane or its TUI screen, which say what its start or stop would act on."
  {:evidence "test" :owner live-session-names :reads [live-session-names] :kind "guarantee" :source "judged"})

(Claim a-workstream-s-stop-asks-the-runtime
  "bring-down! asks to stop each session of a workstream that runs now — whose container's heartbeat is fresh, or which runs no service and is not known to have been registered before this host boot — whatever the core last committed of it. It tries every one, and throws naming each whose stop failed."
  {:evidence "test" :owner bring-down! :reads [bring-down!] :kind "guarantee" :source "judged"})

(Claim held-rows-staleness-read-per-call
  "What derive-screen reads on each call is not held and is as fresh as the request, what is the core's being as current as this process's copy of it is on that call: the pane's detail and its question card [pane-gate-from-the-core], read-gates' core asks and stalls, and the machine facts beside a pane: which of its sessions are up, as live-session-names answers, and each one's app address and container. A winding-down row is a held row, its sessions as the held rows have them [held-rows-staleness]; beside it a call reads only what this dashboard itself keeps of that workstream, such as whether its Bring down runs or has failed."
  {:evidence "round" :owner derive-screen :reads [derive-screen] :kind "guarantee" :source "judged"})

