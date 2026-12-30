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
            [canvas.session.fleet :as fleet]
            [canvas.session.lifecycle :as lifecycle]
            [canvas.session.misc :as misc]
            [canvas.strata :as strata]))



(Claim fukan-and-bringup-take-leases
  "Every fukan process design-check starts runs under a lease of its kind held for the process's duration and does not start before admission, admitted as [admit-on-observed-headroom] says against its kind's request [request-is-the-kinds-peak]. The lease is the one the core's dispatcher took for the Job, and once a process runs in the Job's Enclosure it names that Enclosure, so it is held while that Enclosure has a process [held-is-read-off-the-kernel] — through a core that stops — and a core that starts again finds it under the Job's key and admits the Job no second time."
  {:evidence "round" :owner check/design-check :reads [check/check check/elements check/fukan-argv] :kind "guarantee" :source "judged"})

(Claim fukan-and-bringup-take-leases-explorer
  "Every fukan process design-explorer starts runs under a lease of the explorer kind, whose request is what an explorer is measured to use — a fukan process that stays up, not a check that peaks and ends — held for the process's duration and does not start before admission, admitted as [admit-on-observed-headroom] says against its kind's request [request-is-the-kinds-peak]. The lease is the one the core's dispatcher took for the Job, and once a process runs in the Job's Enclosure it names that Enclosure, so it is held while that Enclosure has a process [held-is-read-off-the-kernel] — through a core that stops — and a core that starts again finds it under the Job's key and admits the Job no second time."
  {:evidence "round" :owner explorer/design-explorer :reads [explorer/start! explorer/design-explorer] :kind "guarantee" :source "judged"})

(Claim fukan-and-bringup-take-leases-lifecycle
  "In nido's runtime every bring-up of a session's container and its services a session-lifecycle verb makes runs, in the verb container that makes it, under a session-start lease held for the start's duration and does not start before admission — save of a session that runs already, by its heartbeat, which is briefed again in place, and a service of its found stopped started again there, under none —, admitted as [admit-on-observed-headroom] says against its kind's request [request-is-the-kinds-peak]. What the bring-up needs that another start's admission may hold back — its briefing's rendered design, a service of its project that has yet to be built — is had before that lease is asked for, so a start waits for admission holding none [no-hold-and-wait]."
  {:evidence "round" :owner lifecycle/session-lifecycle :reads [lifecycle/up! lifecycle/restart! lifecycle/reset!] :kind "guarantee" :source "judged"})

(Claim a-sample-counts-a-container-s-script
  "A sample of a kind's cost leaves out no process of the allocation the kind's work runs in: a container's reservation (a lease naming a :pool) holds no process, so the script it names and that script's descendants stay counted in the sample of the allocation they run in. A Job's allocation is its one container. A session's start has two, whose memory peaks its sample adds: the session's container, and the verb container that makes the bring-up, where the bring-up's script and that script's descendants run; a sample that cannot read either is no measurement. What runs in any other container — a Job the start opens, which has a lease of its own, or a service the project's sessions share — is not in it."
  {:evidence "round" :owner misc/measure-costs! :reads [misc/measure-costs!] :kind "guarantee" :source "judged"})

(Claim fukan-and-bringup-take-leases-bench
  "Every sample the cost bench starts runs as a Job of its kind, but a session's start, which runs as every bring-up does; none starts before admission, and a sample's measured peak is the memory of its Job's container alone, or, for a session's start, of the session's container and of the verb container that brings it up, added [a-sample-counts-a-container-s-script]."
  {:evidence "round" :owner misc/measure-costs! :reads [misc/measure-costs!] :kind "guarantee" :source "judged"})

(Claim idle-sessions-offered-never-stopped
  "The dashboard's Machine page lists the gate's status and, as candidates to stop, every session that is up and for which no Claude Code or Codex conversation begun in or below its worktree or its session home has written for a declared period, or ever, with its Enclosures' current memory. One written within the period that does not say where it began is held to be of every session it may be of. Where a directory either agent keeps its conversations in, or the memory of any session's container, could not be read it says so and offers none. It stops none itself."
  {:evidence "round" :owner machine-view/view-machine :reads [machine-view/model machine-view/gather] :kind "guarantee" :source "judged"})

(Claim idle-sessions-offered-never-stopped-never-stopped
  "A session whose own container's memory was not read is no session-fleet stop candidate, and neither is any where a directory Claude Code or Codex keeps its conversations in cannot be listed with the times of its files, or where a conversation written within the declared period may be the session's and does not say where it began. One last written before that is no activity, whosever it is. A candidate is only offered: nido never stops a session itself for being one."
  {:evidence "round" :owner fleet/session-fleet :reads [fleet/candidates fleet/candidate?] :kind "guarantee" :source "judged"})


(Claim a-command-with-memory-waits-for-it
  "A project-command that declares a :memory is started only once the machine's gate has reserved that much for its containers, held by the process that runs the command until that process ends; where the declaration is no size, or the reservation is refused, the command is not started. Waiting is no part of the command's own deadline, which is counted from its start."
  {:evidence "test" :owner misc/run-command-in-session! :reads [misc/run-command-in-session!] :kind "guarantee" :source "judged"})
