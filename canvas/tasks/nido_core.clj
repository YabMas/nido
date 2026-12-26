(ns canvas.tasks.nido-core
  "Self-spec: `tasks.nido-core` — the bb task entry points for the core's release and its
   containers.

   A COMPOSITION ROOT for the `nido:core:*` verbs. nido runs in its runtime alone: a clutch is
   containers brought up by `bb nido:runtime:up`, a release is an image, and the one verb here that
   changes anything, the upgrade, moves the clutch onto another image through the runtime's own
   upgrade. The verbs a host's service manager once ran — install, start, stop, update — refuse,
   naming the runtime."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.core.release :as release]
            [canvas.platform.enclosure :as enclosure]
            [canvas.platform.runtime :as runtime]
            [canvas.tasks.nido-container :as nido-container]
            [fukan.common.typing.malli]))

(Module nido-core
  "Bb task entry points for the core's release and its containers."
  (Operation install
    "`bb nido:core:install`: refused — the clutch is containers on nido's runtime, brought up by
     `bb nido:runtime:up`."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation start
    "`bb nido:core:start`: refused, as install is."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation stop
    "`bb nido:core:stop`: refused, as install is."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation update
    "`bb nido:core:update`: refused — a release is an image; the checkout is brought onto main and
     upgraded from there."
    {:signature [:=> [:catn [:args [:* :any]]] :any]})
  (Operation upgrade
    "`bb nido:core:upgrade`: in nido's runtime, one gated upgrade of the clutch this process runs in
     onto the release image built from a clean export of what the clutch follows in the origin store
     on the control volume — nido's main on the mothership, the newest release tag elsewhere — (or a
     :commit main holds), never a checkout, or one named by its content id with :image, run in an
     upgrade container of its own and followed to its verdict line; with :only dashboard, the
     dashboard alone; exits 1 unless the new release is live. Never the gates. Refused outside the
     runtime."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [enclosure/runtime? nido-container/follow-upgrade]})
  (Operation status
    "`bb nido:core:status`: in nido's runtime, which release runs and the release tag it records
     (or that it records none), and whether the core answers on its sockets. Refused outside the
     runtime."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [enclosure/runtime? release/paths release/serving? release/release-tag runtime/names]}))
