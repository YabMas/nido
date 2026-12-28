(ns canvas.claims.host-card
  "The claims the Operations host-card design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.platform.host :refer [platform-host read-host]]
            [canvas.coordinator.view.host :refer [view-host host-model process-kind]]
            [canvas.coordinator.control :refer [coordinator-control coordinator-pid]]
            [canvas.ui.surface :refer [ui-views ui-server operations-home-cards machine-page]]))

(Claim host-read-without-a-process
  "read-host reads only files and JVM APIs — /proc/loadavg, /proc/meminfo, /proc/<pid>/status, /cmdline and /stat, Runtime.availableProcessors and the volume's total and usable space — and starts no process; it never throws. Load, memory and processes come from /proc alone, so on a host without it they are nil; cores and disk come from the JVM, so they are read there too, and disk is nil only when the volume itself cannot be read."
  {:evidence "round" :owner read-host :reads [read-host] :kind "guarantee" :source "judged"})

(Claim host-model-pure
  "view-host reads nothing and stores nothing: host-model is a function of what it is handed — the two readings, the coordinator's pid and the memory gate's status."
  {:evidence "round" :owner view-host :reads [view-host] :kind "guarantee" :source "judged"})

(Claim host-kinds-partition
  "Every process in a reading except the coordinator is counted in exactly one kind: its own by argv — claude (argv0 basename claude, or under a claude versions directory), mcp (node, npm, npx), repl (java, or bb running nrepl), postgres — else its nearest classified ancestor's, else other. The coordinator pid is shown on its own line and counted in no kind."
  {:evidence "round" :owner view-host :reads [process-kind view-host] :kind "guarantee" :source "judged"})

(Claim host-tone-thresholds
  "The card is toned :you when memory available is under 10% of total, or the volume's free space is under 10% of its size, or the 15-minute load exceeds the core count, or a start is waiting at the memory gate, and carries the reasons that set it; otherwise, and whenever the host could not be read, its tone is nil. A brief load spike — the 1-minute average over the cores while the 15-minute is not — is shown in the figures and does not tone the card."
  {:evidence "test" :owner host-model :reads [host-model] :kind "guarantee" :source "judged"})

(Claim coordinator-share-from-two-readings
  "The coordinator's CPU share is the change in its utime+stime over the wall time between the previous reading and the current, as a fraction of one core; with no previous reading, or a different coordinator pid in it, the share is absent and the card says it is being measured."
  {:evidence "round" :owner host-model :reads [host-model] :kind "guarantee" :source "judged"})

(Claim host-read-cached-off-tick
  "ui-server answers every request for the Operations host card — every viewer — with the newest reading of the host held, for the volume the clutch's home lives on, and never reads it in the request: a request that finds the reading due starts its renewal in the background [request-never-waits-on-a-reading], and the card says when the reading was taken once it is old, and that the last refresh failed where it did [failed-renewal-is-told]; before the first reading it says it is being read, and where none ever succeeded that the host could not be read. The card is a live glance: the Machine page it links to is worked out from the metrology store's history, beside the sessions and the memory gate as they stood when it was, a separate reading on purpose, and never this one."
  {:evidence "round" :owner ui-server :reads [ui-server canvas.ui.surface/handle-request] :kind "guarantee" :source "judged"})

(Claim operations-home-goes-through-no-history
  "No request for the Operations home or its fragment goes through every recovery, refused session destroy or landing recorded: the session-recovery card and the notices of refused destroys and of flaky tests are shown from the reading of each held. Before its first reading the card says it is being read and a notice says nothing; a notice whose newest reading failed says it could not be read. The Session recovery page reads the recoveries on its own request, so it shows what was recorded a moment before."
  {:evidence "round" :owner ui-server :reads [ui-server canvas.ui.surface/handle-request] :kind "guarantee" :source "judged"})

(Claim operations-pages-measure-nothing
  "No request for an Operations page, its fragment or the ops panel measures the host, the memory gate, the sessions' processes or the release's standing itself: each is shown from the reading held, however old. No reading a page shows waits to sample the CPU: the gate's load is the kernel's own average, and the coordinator's share is worked out from the CPU time in two readings [coordinator-share-from-two-readings]. The Update action's own check of the release is not a page's request: it is made when a person presses it."
  {:evidence "round" :owner ui-server :reads [ui-server canvas.ui.surface/handle-request] :kind "guarantee" :source "judged"})

(Claim a-stopped-session-is-not-offered-again
  "A stop of a session made from the dashboard is never followed by the fleet card offering that session again from a reading of the fleet begun before the stop ended. While the stop runs, and after it succeeded until a reading begun later is in, the session's row says it is stopping and carries no button; a workstream's wind-down marks its sessions so once all of it has succeeded. No request waits for the later reading, and until it is in the card's figures are the held reading's, the stopped session's memory among them. A stop that failed leaves the button and says why."
  {:evidence "test" :owner ui-server :reads [ui-server canvas.ui.surface/handle-request] :kind "guarantee" :source "judged"})

(Claim host-card-opens-its-page
  "The Host card shows load (1- and 15-minute) against cores; memory used and available, and swap used when any is; the used and total of the volume ~/.nido lives on; the coordinator's CPU share; and per kind the process count and resident memory. It links to /operations/machine, the Machine page."
  {:evidence "round" :owner ui-views :reads [operations-home-cards machine-page] :kind "guarantee" :source "judged"})

(Claim coordinator-pid-from-control
  "The surface learns the coordinator's pid only from Control's coordinator-pid, which answers the pid of a live coordinator or nil; no nido.ui namespace reads the pid file."
  {:evidence "round" :owner coordinator-control :reads [coordinator-pid coordinator-control] :kind "guarantee" :source "judged"})

(Claim pid-stays-behind-control
  "No nido.ui namespace reads the coordinator's pid file; Control exposes whether the daemon is alive but not the pid file, and the pids it publishes are those in latest-landing's record and the live coordinator's, as coordinator-pid answers it."
  {:evidence "round" :owner coordinator-control :reads [coordinator-control] :kind "guarantee" :source "judged"})
