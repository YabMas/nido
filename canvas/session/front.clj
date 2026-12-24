(ns canvas.session.front
  "Self-spec: `nido.session.front` — the process that holds an on-demand runtime's ports."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.session.failure :as failure]
            [canvas.session.lifecycle :as lifecycle]
            [canvas.session.postgres :as postgres]
            [canvas.session.state :as sstate]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.typing.malli]))

(Module session-front
  "One detached process per on-demand runtime: it holds the session's nREPL and app ports, starts
   the JVM on a client's first byte and stops it when idle. It hides whether a JVM runs, and it is
   the one place that knows, so what a runtime is charged for its JVM moves here."
  (Operation main "Run the front of one runtime's on-demand service until the runtime goes."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [lifecycle/with-runtime-lock failure/record! sstate/read-session
                 postgres/ready-shared-for-app! postgres/admit-awake! postgres/lower-asleep!]})
  (Claim full-share-before-the-jvm
    "The front spawns a JVM only after services-postgresql's admit-awake! has returned for its runtime in that same start."
    {:evidence "round" :kind "guarantee" :source "judged"})
  (Claim lowered-once-the-jvm-is-gone
    "Whenever the front settles that no JVM process of its runtime runs, after a stop, a failed or refused start, or a JVM that exited on its own, it calls lower-asleep! for the runtime."
    {:evidence "round" :kind "guarantee" :source "judged"})
  (Claim never-lowered-while-a-jvm-runs
    "The front never calls lower-asleep! while the JVM process it spawned still runs, whether or not that JVM answers."
    {:evidence "round" :kind "guarantee" :source "judged"})
  (Claim refused-wake-drops-its-callers
    "A start refused on the connection budget closes the connections waiting on it without waiting for room."
    {:evidence "round" :kind "guarantee" :source "judged"})
  (Claim refused-wake-is-in-the-cold-start-log
    "A start refused on the connection budget is recorded in the project's cold-start log as failed, with the refusal's message as its cause."
    {:evidence "round" :kind "guarantee" :source "judged"})
  (Claim refused-wake-is-no-kept-failure
    "A start refused on the connection budget is not kept through session-failure."
    {:evidence "round" :kind "guarantee" :source "judged"})
  (Claim lazy-failures-kept
    "An on-demand start that throws anything but a connection-budget refusal is kept through session-failure like a failed lifecycle start, with an origin naming the on-demand trigger."
    {:evidence "round" :kind "guarantee" :source "judged"})
  (Claim failed-start-closes-its-connections
    "An on-demand start that throws closes the connections it was holding."
    {:evidence "round" :kind "guarantee" :source "judged"}))
