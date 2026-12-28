(ns canvas.claims.dashboard-read-path
  "The claims the dashboard read-path design commits nido to — the census that measures every page,
   and the history read the Operations pages share — declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.work :refer [coordinator-work session-recovery]]
            [canvas.coordinator.record.records :as records]
            [canvas.tasks.nido-bench :refer [nido-bench]]
            [canvas.ui.surface :refer [ui-server]]))

(Claim census-every-page
  "nido-bench's census reports every page ui-server lists, each parameterised route by one concrete instance: a page it loaded with its median and its samples, and one it could not measure — no instance to load, a load that failed or missed its deadline, or the census's time spent — as that, never dropped. It names each route left out with the reason."
  {:evidence "round" :owner nido-bench :reads [canvas.tasks.nido-bench/census nido-bench] :kind "guarantee" :source "judged"})

(Claim census-every-page-routes-listed
  "ui-server's page-routes holds every page route ui-server renders to a browser, and names each route it leaves out with the reason."
  {:evidence "round" :owner ui-server :reads [canvas.ui.surface/page-routes ui-server] :kind "guarantee" :source "judged"})

(Claim census-browser-median
  "A page's figure is the median of at least three loads in a browser driven through agent-browser, each sample read from the browser's navigation timing of that load; a page with fewer samples is given no figure."
  {:evidence "round" :owner nido-bench :reads [nido-bench] :kind "guarantee" :source "judged"})

(Claim census-bounded
  "A census run ends within 10 minutes on this host, the build of the image it runs in and the wait for its Job's turn included: every load has a deadline, and a page whose load misses it is reported as timed out with the samples it has, never dropped; a census whose image is not built, or whose Job has not had its turn, in that time ends without loading a page, exits non-zero and says to run it again."
  {:evidence "round" :owner nido-bench :reads [nido-bench] :kind "guarantee" :source "judged"})

(Claim archive-read-once
  "Once record-records holds a reading of a project's archived holders, it answers every read of them in this process from it, and asks the core again only after an archive journal of that project has moved. Reads that meet before a reading is held may each ask."
  {:evidence "round" :owner records/record-records :reads [records/record-records records/holders] :kind "guarantee" :source "judged"})

(Claim history-read-once-per-move
  "Every history derivation of a project — session recovery, and the reads within it — answers from records' runs, which reads that project's runs from the core again only once a run of the project has moved; reads that meet before one is held may each ask. A request answers from a read at least as new as the project stood when the request first asked, and from that one reading to its end, unless this process writes to a run of the project meanwhile, which the request then reads again. A reading asks for the runs' summaries, then for their records: a commit between the two leaves a run's records newer than its summary, never older, and the next request reads both again."
  {:evidence "round" :owner coordinator-work :reads [coordinator-work session-recovery] :kind "guarantee" :source "judged"})
