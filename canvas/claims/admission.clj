(ns canvas.claims.admission
  "The claims the memory-admission design (ws-20261127-83859e, design seq 114) commits nido to:
   memory-heavy starts — agent runs, session bring-ups, fukan readings — are admitted through one
   host-wide gate in Platform, against measured costs, and never kill what already runs.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.view.machine :as machine-view]
            [canvas.core.turn :as turn]
            [canvas.design.check :as check]
            [canvas.design.explorer :as explorer]
            [canvas.platform.admission :as admission]
            [canvas.platform.host :as host]
            [canvas.session.chat :as chat]
            [canvas.session.fleet :as fleet]
            [canvas.session.lifecycle :as lifecycle]
            [canvas.session.misc :as misc]
            [canvas.session.postgres :as postgres]
            [canvas.strata :as strata]))



(Claim admission-is-host-wide-preview-exempt
  "session-preview's dashboard process is the one heavy start declared outside the admission gate: it takes no lease."
  {:evidence "round" :owner chat/session-preview :reads [chat/session-preview chat/refresh!] :kind "guarantee" :source "judged"})

(Claim fukan-and-bringup-take-leases
  "Every fukan process design-check starts runs under a lease of its kind held for the process's duration and does not start before admission, admitted as [admit-on-observed-headroom] says against its kind's request [request-is-the-kinds-peak]. The lease is the one the core's dispatcher took for the Job, and once a process runs in the Job's Enclosure it names that Enclosure, so it is held while that Enclosure has a process [held-is-read-off-the-kernel] — through a core that stops — and a core that starts again finds it under the Job's key and admits the Job no second time."
  {:evidence "round" :owner check/design-check :reads [check/check check/elements check/fukan-argv] :kind "guarantee" :source "judged"})

(Claim fukan-and-bringup-take-leases-explorer
  "Every fukan process design-explorer starts runs under a lease of its kind held for the process's duration and does not start before admission, admitted as [admit-on-observed-headroom] says against its kind's request [request-is-the-kinds-peak]. The lease is the one the core's dispatcher took for the Job, and once a process runs in the Job's Enclosure it names that Enclosure, so it is held while that Enclosure has a process [held-is-read-off-the-kernel] — through a core that stops — and a core that starts again finds it under the Job's key and admits the Job no second time."
  {:evidence "round" :owner explorer/design-explorer :reads [explorer/start! explorer/design-explorer] :kind "guarantee" :source "judged"})

(Claim fukan-and-bringup-take-leases-lifecycle
  "Every start of a session's services or JVM a session-lifecycle verb makes, and an on-demand JVM's start on its first connection, runs under a session-start lease held for the start's duration and does not start before admission, admitted as [admit-on-observed-headroom] says against its kind's request [request-is-the-kinds-peak]."
  {:evidence "round" :owner lifecycle/session-lifecycle :reads [lifecycle/up! lifecycle/restart! lifecycle/reset!] :kind "guarantee" :source "judged"})

(Claim a-sample-counts-a-container-s-script
  "A sample of a kind's cost leaves out only the process subtrees that another live lease's allocation holds; a container's reservation (a lease naming a :pool) holds no process, so the script it names and that script's descendants stay counted in the sample of the allocation they run in."
  {:evidence "round" :owner misc/measure-costs! :reads [misc/measure-costs!] :kind "guarantee" :source "judged"})

(Claim fukan-and-bringup-take-leases-bench
  "Every fukan process and session sample the cost bench starts runs under a lease of its kind and does not start before admission, and a bench sample's measured peak covers only the job's own processes, never the admission wrapper it runs under."
  {:evidence "round" :owner misc/bench-memory :reads [misc/measure-costs! misc/run-all!] :kind "guarantee" :source "judged"})

(Claim fukan-and-bringup-take-leases-postgres
  "Every Postgres cluster start services-postgresql makes, whoever asks for it, runs under the session-start lease of the start covering it, or one with-start-admission takes, and does not start before admission."
  {:evidence "round" :owner postgres/services-postgresql :reads [postgres/pg-ctl-start! postgres/with-start-admission] :kind "guarantee" :source "judged"})

(Claim idle-sessions-offered-never-stopped
  "The dashboard's Machine page lists the gate's status and every session up and idle past a declared period, with its service scopes' current memory, as a candidate to stop."
  {:evidence "round" :owner machine-view/view-machine :reads [machine-view/model machine-view/gather] :kind "guarantee" :source "judged"})

(Claim idle-sessions-offered-never-stopped-never-stopped
  "A session-fleet stop candidate is only offered: nido never stops a session itself for being one."
  {:evidence "round" :owner fleet/session-fleet :reads [fleet/candidates fleet/candidate?] :kind "guarantee" :source "judged"})


(Claim a-command-with-memory-waits-for-it
  "A project-command that declares a :memory is started only once the machine's gate has reserved that much for its containers, held by the process that runs the command until that process ends; where the declaration is no size, or the reservation is refused, the command is not started. Waiting is no part of the command's own deadline, which is counted from its start."
  {:evidence "test" :owner misc/run-command-in-session! :reads [misc/run-command-in-session!] :kind "guarantee" :source "judged"})
