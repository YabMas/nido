(ns canvas.claims.poll-read-path
  "The claims the dashboard poll read-path design (workstream ws-20261208-2feb23) commits nido to:
   renders answer from held rows and take no project lock, a person's own act shows at once, and
   identical overlapping polls share one computation.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.work :refer [gate held? hold! read-gates refresh-list! refresh-selected! sweep! workstream]]
            [canvas.ui.surface :refer [coalesce-polls derive-screen handle-request start! ui-server]]))

(Claim renders-make-no-refresh
  "No dashboard GET render — the pages /, /workstreams and /workstreams/<project>/<id>, and the polls /_fragment/needs, /_fragment/workstreams and /_fragment/workstream/<project>/<id> — takes a project's held-rows lock on its request path: each draws the held rows as they are."
  {:evidence "round" :owner ui-server :reads [handle-request derive-screen] :kind "guarantee" :source "judged"})

(Claim render-never-builds
  "A dashboard render never builds or seeds a project's held rows: for a project whose rows are not held yet (coordinator-work's held? false) derive-screen answers without waiting, reads no held row of it, and draws that project's rows as still loading, never as a project with no workstreams, leaving the first build to the sweep's thread. A selected pane is not a held row: its detail is read on each call from the workstream's records [held-rows-staleness-read-per-call], held or not."
  {:evidence "round" :owner ui-server :reads [derive-screen ui-server] :kind "guarantee" :source "judged"})

(Claim acting-post-refreshes
  "handle-request makes a POST to /workstreams/<project>/<ws-id>/… run coordinator-work's refresh-selected! of that workstream once its act has taken effect and before the act can read as done: for an act made on the request thread, before the response is written; for an act run on a background thread (a gate resolve, a wind-down), on that thread after the act returns and before the workstream's pending mark is cleared. So a render made after the pending mark clears draws the act's effect on the held row."
  {:evidence "round" :owner handle-request :reads [handle-request] :kind "guarantee" :source "judged"})

(Claim one-computation-per-poll
  "Concurrent GET requests for the same polling fragment — /_fragment/needs, /_fragment/workstreams, /_fragment/workstream/<project>/<ws-id> — with the same path, query string and focus cookie share one computation: a request arriving while one is computing receives that computation's response, or its failure, and starts none; a request arriving after it finished computes afresh, so no response is answered from a computation that had finished before the request arrived. Each such fragment's response reads nothing of the request but those three."
  {:evidence "round" :owner ui-server :reads [coalesce-polls start!] :kind "guarantee" :source "judged"})

(Claim held-rows-staleness
  "With dashboard renders making no refresh, a held row shows a core commit to its workstream once the feed delivers it and the feed's selection refresh installs (or, while the feed is not connected, once a sweep run started after the commit installs), and everything else it reads — which finished workstreams the registry's live sessions place in the winding-down band, session event logs and files written with no core commit — once a sweep run started after the change installs [refresh-paths]: within the longer of sweep-period-ms (10 s) and one sweep run, plus one sweep run. A review claim shows as running until the core ends it [review-claim-in-core], which is a core commit like any other: a run that died shows as running until then, not only until its lease has passed."
  {:evidence "round" :owner canvas.coordinator.work/coordinator-work :reads [sweep! refresh-selected! workstream] :kind "guarantee" :source "judged"})

(Claim held-rows-staleness-read-per-call
  "What derive-screen reads on each call is not held and is as fresh as the request: the pane's detail and its question card [pane-gate-from-the-core], read-gates' core asks and stalls, and the machine facts (session ports, memory) beside a pane or a winding-down row."
  {:evidence "round" :owner derive-screen :reads [derive-screen] :kind "guarantee" :source "judged"})

