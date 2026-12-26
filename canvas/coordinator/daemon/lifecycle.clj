(ns canvas.coordinator.daemon.lifecycle
  "Self-spec: keeping the daemon running and saying so — `heartbeat`,
   `reconcile`, `restart`, `preprocess`."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.clock :as clock]
            [canvas.coordinator.record.session :as session]
            [canvas.coordinator.record.state :as state :refer [Path]]
            [canvas.coordinator.record.workstream :as ws]
            [canvas.platform.process :as process]
            [fukan.common.typing.malli]))

(Module daemon-heartbeat
  "What the daemon last said about itself, stamped with when it said it.

   One function, and the timestamp is the whole point: the state alone cannot distinguish a
   daemon that is idle from one that stopped while idle."
  (Operation write!
    "Persist the daemon's state with a fresh timestamp."
    {:signature [:=> [:catn [:state :map]] :any]
     :delegates [state/status-path clock/now-iso]}))

(Kind Landing
  "The latest landing: owed onto a commit — when, and by which landing process — or running it, in
   which daemon process and since when. Only what nothing else can tell: what an owed restart waits
   for is derived when it is asked, never stored."
  [:or
   [:map [:state [:enum :owed]] [:commit :string] [:owed-at :string] [:by-pid :int]]
   [:map [:state [:enum :running]] [:commit :string] [:owed-at :string]
         [:since :string] [:pid :int]]])
