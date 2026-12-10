(ns canvas.claims.poll-read-path
  "The claims the dashboard poll read-path design (workstream ws-20261208-2feb23) commits nido to:
   renders answer from held rows and take no project lock, a person's own act shows at once, and
   identical overlapping polls share one computation.

   Each Claim's name is the claim's id, its docstring the statement, and its :about the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.work :refer [gate held? hold! read-gates refresh-list! refresh-selected! sweep! workstream]]
            [canvas.ui.surface :refer [coalesce-polls derive-screen handle-request start! ui-server]]))

(Claim renders-make-no-refresh
  "No dashboard GET render — the pages /, /workstreams and /workstreams/<project>/<id>, and the polls /_fragment/needs, /_fragment/workstreams and /_fragment/workstream/<project>/<id> — calls refresh-list! or refresh-selected!, or otherwise takes a project's held-rows lock, on its request path: each draws the held rows as they are."
  {:about [derive-screen handle-request refresh-list! refresh-selected!] :evidence "round" :reads [derive-screen handle-request refresh-list! refresh-selected!] :kind "guarantee" :source "judged"})

(Claim render-never-builds
  "A dashboard render never builds or seeds a project's held rows. For a project whose rows are not held yet (held? false) it answers without waiting, reads no row of it, and draws that project's rows as still loading, never as a project with no workstreams; the first build is made on the sweep's thread."
  {:about [derive-screen held? ui-server] :evidence "round" :reads [derive-screen held? ui-server] :kind "guarantee" :source "judged"})

(Claim acting-post-refreshes
  "A POST to /workstreams/<project>/<ws-id>/… makes a selection refresh of that workstream once its act has taken effect and before the act can read as done: for an act made on the request thread, before the response is written; for an act run on a background thread (a gate resolve, a wind-down), on that thread after the act returns and before the workstream's pending mark is cleared. So a render made after the pending mark clears draws the act's effect on the held row."
  {:about [handle-request refresh-selected!] :evidence "round" :reads [handle-request refresh-selected!] :kind "guarantee" :source "judged"})

(Claim one-computation-per-poll
  "Concurrent GET requests for the same polling fragment — /_fragment/needs, /_fragment/workstreams, /_fragment/workstream/<project>/<ws-id> — with the same path, query string and focus cookie share one computation: a request arriving while one is computing receives that computation's response, or its failure, and starts none; a request arriving after it finished computes afresh, so no response is answered from a computation that had finished before the request arrived. Each such fragment's response reads nothing of the request but those three."
  {:about [coalesce-polls start!] :evidence "round" :reads [coalesce-polls start!] :kind "guarantee" :source "judged"})

(Claim held-rows-staleness
  "With dashboard renders making no refresh, a held row shows a core commit to its workstream once the feed delivers it and the feed's selection refresh installs (or, while the feed is not connected, once a sweep run started after the commit installs), and everything else it reads — its own page's Notion facts and the rows of watched pages no workstream covers, which finished workstreams the registry's live sessions place in the winding-down band, session event logs and files written with no core commit, a review claim's lease lapsing — once a sweep run started after the change installs [refresh-paths]: within the longer of sweep-period-ms (10 s) and one sweep run, plus one sweep run. What a render reads on each call is not held and is as fresh as the request: the pane's detail and its question card [pane-gate-from-the-core], read-gates' core asks and stalls, and the machine facts (session ports, memory) beside a pane or a winding-down row."
  {:about [hold! sweep! workstream read-gates derive-screen gate] :evidence "round" :reads [hold! sweep! workstream read-gates derive-screen gate] :kind "guarantee" :source "judged"})

(Claim poll-read-path-verified
  "The change lands with tests that show [renders-make-no-refresh] by holding a project's held-rows lock (or blocking its refresh) while every render route named there still answers, [render-never-builds] by rendering while a project's first build is held back, [one-computation-per-poll] by counting the fragment's computations under concurrent identical requests, and [acting-post-refreshes] by a gate answered through the dashboard drawn as answered on the next render once its pending mark clears, and [pane-gate-from-the-core] by a pane drawn while its held row still carries a card its records no longer owe, whose question card follows the records; with a workstream entry recording pane and list fragment p50 and p95, before and after, under four tabs' worth of 3 s and 5 s polls plus a core feed burst, and the after figures showing no request waiting on another request's refresh; and with bb nido:test green and bb nido:land:check clean on the landed revision."
  {:about [handle-request coalesce-polls derive-screen refresh-selected! gate] :evidence "round" :reads [handle-request coalesce-polls derive-screen refresh-selected! gate] :kind "guarantee" :source "judged"})
