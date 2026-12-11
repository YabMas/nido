(ns canvas.core.read
  "Self-spec: `nido.core.read`, the core's read model."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]
            [canvas.core.api :as api]
            [canvas.core.feed :as feed]
            [canvas.core.store :as store]))

(Module core-read
  "The read model: every read and the change feed, served on a socket of its own by a process of
   its own, so no read runs in the process that writes. It holds the store read-only and follows
   the log the core appends, publishing what each transaction changed; it never writes.

   HIDES how a read sees what a command wrote: a read naming the position the command was answered
   with waits until the read model holds it, under a deadline past which it is answered behind."
  (Operation start
    "Open the store read-only and serve its reads on a socket, following the log; answers how to
     stop it."
    {:signature [:=> [:catn [:opts :map]] :map]
     :delegates [store/open-reader store/catch-up! store/position store/close
                 feed/create feed/publish! feed/session api/serve! api/close!]}))
