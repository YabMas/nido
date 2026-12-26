(ns canvas.session.provisioning
  "Self-spec: `nido.session.engine` — a project's session configuration and where a session
   runs."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.state :refer [Path]]
            [canvas.session.state :as sstate :refer []]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.typing.malli]))

(Module session-engine
  "A project's session configuration and the registry's reading of where a session runs: the
   project's session.edn, the instance id and runtime key a worktree's session is on, and the
   profile a session was made with. Bringing a session's services up and down is
   session-container's, in nido's runtime."
  (Operation source-project-root
    "The source checkout a worktree is a workspace of, or nil where it is none."
    {:signature [:=> [:catn [:project-dir Path]] [:maybe Path]]})
  (Operation session-edn-path "Where a project's session configuration lives."
    {:signature [:=> [:catn [:project-name :project/id]] Path]})
  (Operation read-session-edn "A project's session configuration, or nil when it has none."
    {:signature [:=> [:catn [:project-name :project/id]] [:maybe :map]] :delegates [session-edn-path]})
  (Operation load-session-edn
    "A project's session configuration, or a refusal naming where to create one. The hard read,
     for anything that boots or mutates a session."
    {:signature [:=> [:catn [:project-name :project/id]] :map] :delegates [session-edn-path]})
  (Operation resolve-project-name "A directory's registered project name, falling back to its leaf."
    {:signature [:=> [:catn [:project-dir Path]] :project/id]})
  (Operation resolve-instance-id
    "The instance id of the runtime a worktree's session is on: the one recorded when it came up,
     else the project name for the project's own checkout — nil for a worktree with no session up,
     whose runtime is never guessed from its path."
    {:signature [:=> [:catn [:project-dir Path]] [:maybe :session/instance-id]]})
  (Operation instance-id-for-key
    "The instance id of a project's runtime keyed by the caller's key. The key is taken whole;
     nothing here derives one from a path."
    {:signature [:=> [:catn [:project-name :project/id] [:runtime-key :string]] :session/instance-id]
     :delegates [sstate/keyed-id]})
  (Operation runtime-key-of "The runtime key a worktree's session came up under, or nil when none is up there."
    {:signature [:=> [:catn [:project-dir Path]] [:maybe :string]]})
  (Operation runtime-instance-id
    "The instance id a worktree's session comes up on for a runtime key: the project name for the
     project's own checkout, else the key's. Refuses a worktree given no key."
    {:signature [:=> [:catn [:project-dir Path] [:project-name :project/id] [:runtime-key [:maybe :string]]] :session/instance-id]
     :delegates [instance-id-for-key]})
  (Operation write-profile-for-session!
    "Persist the profile a session was brought up with, under the session's own key: sessions
     sharing a runtime each created their working copy their own way."
    {:signature [:=> [:catn [:project-name :project/id] [:session-name :string] [:profile :any]] :any]
     :delegates [sstate/session-profile-path]})
  (Operation read-profile-for-session
    "The profile a session was brought up with. Persisted rather than re-resolved, so a session
     keeps the shape it was started with even if the project's profiles change under it."
    {:signature [:=> [:catn [:project-name :project/id] [:session-name :string]] [:maybe :any]]
     :delegates [sstate/read-session-profile]}))
