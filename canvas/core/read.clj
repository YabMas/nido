(ns canvas.core.read
  "Self-spec: `nido.core.read`, the core's read side."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]
            [canvas.core.api :as api]
            [canvas.core.feed :as feed]
            [canvas.core.store :as store]))

(Module core-read
  "The read side of the core: every read and the change feed, served in the core's process on a
   socket of its own, so no read runs on the writer's thread or waits behind a command. It reads
   the snapshot the writer last published, without the writer's lock, and publishes each commit's
   changes to its feed; it never writes.

   HIDES how many reads run at once, and how a read sees what a command wrote: the writer
   publishes before it answers, and a read naming that position waits for it under a deadline."
  (Operation serve!
    "Serve a store's reads and feed on a socket, and hand whoever follows a derived relation to what
     keeps it; answers how to publish a commit's changes to its subscribers and how to stop."
    {:signature [:=> [:catn [:opts :map]] :map]
     :delegates [store/position feed/create feed/publish! feed/session api/serve! api/close!]}))
