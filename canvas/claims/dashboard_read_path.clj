(ns canvas.claims.dashboard-read-path
  "The claims the dashboard read-path design commits nido to — the census that measures every page,
   and the history read the Operations pages share — declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.work :refer [coordinator-work session-recovery]]
            [canvas.core.client :refer [core-client]]
            [canvas.tasks.nido-bench :refer [nido-bench]]
            [canvas.ui.surface :refer [ui-server]]))

(Claim census-every-page
  "nido-bench's census measures every page ui-server lists, each parameterised route by at least one concrete instance, prints every page it measured with its median and its samples, and names in its source each route it leaves out with the reason."
  {:evidence "round" :owner nido-bench :reads [canvas.tasks.nido-bench/census nido-bench] :kind "guarantee" :source "judged"})

(Claim census-every-page-routes-listed
  "ui-server's page-routes holds every page route ui-server renders to a browser, and names each route it leaves out with the reason."
  {:evidence "round" :owner ui-server :reads [canvas.ui.surface/page-routes ui-server] :kind "guarantee" :source "judged"})

(Claim census-browser-median
  "A page's figure is the median of at least three loads in a browser driven through agent-browser, each sample read from the browser's navigation timing of that load."
  {:evidence "round" :owner nido-bench :reads [nido-bench] :kind "guarantee" :source "judged"})

(Claim census-bounded
  "A census run ends within 10 minutes on this host: every load has a deadline, and a page whose load misses it is reported as timed out with the samples it has, never dropped."
  {:evidence "round" :owner nido-bench :reads [nido-bench] :kind "guarantee" :source "judged"})

(Claim archive-read-once
  "Between two writes of a project's archive by the same process (a write no runtime path makes), core-client asks each core for that project's archived holders at most once, and answers every other history read against that core from what it holds of that core's archive; a write drops what the process holds for that project, so the next read asks again."
  {:evidence "round" :owner core-client :reads [core-client canvas.core.client/records] :kind "guarantee" :source "judged"})

(Claim history-read-once-per-move
  "Every history derivation of a project — session recovery, and the reads within it — answers from records' runs, which reads that project's runs from the core again only once a run of the project has moved (replica/derived): every request between two such moves answers from a read made since the last of them, which may be one an earlier request made — two that both find the runs moved may each read them — and none answers from a read the core has moved past."
  {:evidence "round" :owner coordinator-work :reads [coordinator-work session-recovery] :kind "guarantee" :source "judged"})
