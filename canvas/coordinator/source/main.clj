(ns canvas.coordinator.source.main
  "Self-spec: `nido.coordinator.source.main` — a source plugin.

   Watches a project's main where it lives, on its remote, so that every landing procedure — a
   pull request merged by any route, a push to main — is one event. What a moved main means to a
   workstream is the Lane's."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.source.core :as source]
            [fukan.common.typing.malli]))

(Module source-main
  "The `:main` source: one instance per project the clutch holds with a checkout directory, needing
   no forge configuration and no landing declaration. It delivers one event per pass that reads
   origin's main naming a commit other than its cursor, identified by project, commit and the time
   of that pass.

   HIDES how the remote main is read — a read-only listing of the ref against the checkout's
   origin, whatever the VCS or forge, changing nothing in the checkout — the cadence, and the
   persisted tip each pass compares against."
  (Operation pass
    "One pass over the instance's prior state: read the commit origin's main names; with no cursor
     record it and deliver nothing; with a cursor that differs, deliver one main-moved event and
     advance the cursor only once the delivery is accepted. Answers {:result :state} for the poller."
    {:signature [:=> [:catn [:source-config :map] [:prior :map] [:deliver :any]] :map]})
  (Operation tip
    "The commit origin's main of a project was last seen at, or nil while no pass has read it."
    {:signature [:=> [:catn [:project :project/id]] [:maybe :string]]})
  (Operation start-instance!
    "Start one configured instance on its deliver function: a poller of its own runs `pass`."
    {:signature [:=> [:catn [:source-config :map] [:deliver :any]] :map]
     :delegates [pass source/poller]})
  (Operation register!
    "Register this plugin with the source registry, at load time."
    {:signature [:=> [:catn] :any]
     :delegates [source/register-source! start-instance!]}))
