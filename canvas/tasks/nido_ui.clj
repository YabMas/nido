(ns canvas.tasks.nido-ui
  "Self-spec: `tasks.nido-ui` — a bb task entry point.

   A COMPOSITION ROOT for one CLI verb: parse the arguments, call the domain, print, exit. It
   reaches widely and declares that it does, which is why Tasks is its own band rather than part
   of Surface — holding a hundred of these to a facade would push forwarding functions into the
   work plane and make it shallow."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.platform.admission :as admission]
            [canvas.platform.clutch :as clutch]
            [canvas.ui.surface :as surface]
            [canvas.platform.runtime :as runtime]
            [fukan.common.typing.malli]))

(Module nido-ui
  "CLI entry point for the nido dashboard."
  (Operation start
    "Start the current clutch's dashboard on its band's first port. Usage:
     bb nido:ui. A process platform-clutch's current refuses starts no dashboard. Only on a machine
     not yet adopted, where current answers the legacy home, does it bind 8800. It takes no :port:
     one given is refused, but for a session's preview, started with :port and :owner, which binds
     the port the clutch's port ledger holds for that owner. The clutch's own dashboard takes the
     admission census of its container, and ends the previews nobody uses; a
     preview does neither."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [clutch/current surface/start! admission/watch-census!]})
  (Operation open
    "Print the address that hands a browser the clutch's dashboard key, so it may act there: run
     where the control volume is mounted (`nido ui:open` from the host, in the clutch's cli);
     refused elsewhere."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [runtime/ui-key]}))
