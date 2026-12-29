(ns canvas.core.turn
  "Self-spec: `nido.core.turn`, the core's Attempt executor (the factory design,
   ws-20261205-0d3cbd). Its claims are in canvas.claims.factory."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.platform.launch :as launch]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.typing.malli]))

(Module core-turn
  "The Attempt executor: it executes the Attempt of a Job the dispatcher admitted — agent or
   command — through platform-launch, starting it with start-attempt! and awaiting its one
   Outcome with await-outcome!, and reports one outcome with its executor state. Placement, the
   Enclosure, the run directory and every reading of it (kept-record), and the start-to-close and
   heartbeat watch are platform-launch's;
   admission is the dispatcher's, so nothing here waits for memory or counts a deadline.

   HIDES which provider runs an agent Attempt and how its conversation is continued, the argv a
   :command Attempt runs, and how each
   Attempt's output is parsed to its JobType's output schema: output that does not parse is the
   outcome failed."
  (Claim an-unanswered-start-holds-its-unit
    "core-turn starts no Job of a unit while an earlier Attempt of that unit may still run, a cancelled Job's included, which bars no admission; the conductor's own Jobs hold each other the same way. Held is every Attempt of a Job that is no client's which core-turn started or took back, until it is confirmed over: one it awaits, until it exited, or, where it was ended or exited having asked, until its Enclosure is confirmed to hold no process; and one whose start platform-launch answered :may-run, or whose start or await threw once a start was made, until end-unanswered! confirms that nothing of it runs or will. No outcome of an Attempt that is not confirmed over is recorded. It is asked again every reaper :retry-ms, away from the thread that starts Attempts, reported :record-stuck once when the first try does not confirm it, and the core's log then names its Enclosure and the reason, and again when the reason changes. Once it is confirmed over, the unit's next Job waits for no commit but the one that records its outcome, and for none where its Job was cancelled. A core started meanwhile reads from the Attempt's record and run directory that its start was never answered for and holds it the same way before it records the Attempt failed; one whose container is read to run is awaited as any other, and while that reading does not answer it is neither ended nor failed. One taken back after its Job was cancelled is ended at once. The one start not held is one whose whole run directory is gone when a core starts: nothing says it was not answered, so it is failed as any Attempt whose Launcher is gone, once the runtime's listing does not name its container or that container is confirmed ended. The outcome recorded of an Attempt that was held because its start was not answered, or its start or await threw, says its actions are unknown, except a landing step's, which the queue tries again; an Attempt that threw before any start was made fails at once and says no such thing."
    {:evidence "test" :reads [core-turn] :kind "guarantee" :source "judged"})
  (Operation parse-outcome
    "An executor's report as the Attempt's outcome, its output parsed to its JobType's output
     schema; anything else is failed."
    {:signature [:=> [:catn [:report :any]] :map]})
  (Operation start
    "Start an executor that starts the Attempts committed state says the dispatcher started, after
     the commit, each through platform-launch, and submits each one's outcome."
    {:signature [:=> [:catn [:opts :map]] :map]
     :delegates [launch/start-attempt! launch/await-outcome! launch/kept-record launch/still-held launch/end-unanswered! launch/start-open? launch/held-for]})
  (Operation launcher-gone-outcome
    "The outcome of a Job's Attempt whose Launcher went before its end was seen: failed, its actions
     unknown but for a landing step's."
    {:signature [:=> [:catn [:job :map]] :map]})
  (Operation changed!
    "Hand the executor a commit's changes without blocking."
    {:signature [:=> [:catn [:runner :map] [:changes [:sequential :map]]] :nil]})
  (Operation classify-exhaustion
    "A finished Attempt's outcome as resource-exhausted when it failed and the host refused it a
     process or thread — its whole stderr says so, or the forks refused it say so, each as
     kept-record reads them back. A launch the host refuses is that Attempt's outcome, classified
     the same way."
    {:signature [:=> [:catn [:outcome :map] [:err [:maybe :string]] [:refused [:maybe :int]]
                         [:now :int]] :map]})
  (Operation adopt!
    "Take back a Job whose recorded Attempt runs apart — detached in a Job's container — and whose
     Launcher no longer runs (a core that stopped while it ran, an opener that died): await it to
     its end, submit its outcome, and let go of its container once that is recorded. True where
     this process now awaits it; false where its Attempt is no such one, or is an explorer's,
     which ends with the process that started it, for the reaper to end and fail. One
     whose start was never answered for is held until nothing of it is left, then failed."
    {:signature [:=> [:catn [:runner :map] [:ws :string] [:job :map]] :boolean]
     :delegates [launch/apart-attempt? launch/unanswered? launch/end-unanswered! launch/await-outcome! launch/still-held launch/release! launch/held-for]}
    (Claim a-client-attempt-taken-back-is-over-only-once-its-enclosure-is-empty
      "The Outcome of a client Job's Attempt that core-turn took back, its opener gone, and that was ended rather than exited is recorded only once its Enclosure is confirmed to hold no process; an answer that did not come confirms nothing. Until then it is asked again every reaper :retry-ms and reported :record-stuck once when the first try does not confirm it."
      {:evidence "test" :kind "guarantee" :source "judged"}))
  (Operation stop!
    "Stop executing; a Job whose Attempt this process launched is ended by the reaper once this
     process no longer runs."
    {:signature [:=> [:catn [:runner :map]] :nil]}))
