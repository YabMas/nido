(ns canvas.platform.heartbeat
  "Self-spec: `nido.platform.heartbeat` — a session container's heartbeat, as any container of the
   clutch reads it."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.state :refer [Path]]
            [canvas.platform.core :as core]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.typing.malli]))

(Module platform-heartbeat
  "The file a session's container touches while it runs, and how its last touch is read: without the
   runtime, by every band that asks whether a session runs.

   HIDES the file's name, and how a heartbeat that stopped is told from one that cannot be read."
  (Claim a-missing-heartbeat-is-silent-and-an-unreadable-one-is-not
    "beats answers nil for a session whose heartbeat file is not there while others can be read, leaves out one whose file's time cannot be read for any other reason, answering for the others, and throws, answering for none, where the home's state directory holds no directory at all, whatever files lie there."
    {:evidence "test" :reads [platform-heartbeat beats last-beat] :kind "guarantee" :source "judged"})
  (Operation file "The heartbeat of a session, by its state directory."
    {:signature [:=> [:catn [:state-dir Path]] Path]})
  (Operation last-beat "When a session last touched its heartbeat, or nil where there is none. Throws where the file system answers anything else."
    {:signature [:=> [:catn [:state-dir Path]] [:maybe :int]] :delegates [file]})
  (Operation beats "The last heartbeat of each session asked for, by its project and name."
    {:signature [:=> [:catn [:home Path] [:sessions [:sequential [:tuple :string :string]]]]
                 [:map-of [:tuple :string :string] [:maybe :int]]]
     :delegates [last-beat core/keyed-id]}))
