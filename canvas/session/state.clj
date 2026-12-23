(ns canvas.session.state
  "Self-spec: `nido.session.state` — the filesystem layout the session substrate owns."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.state :refer [Path]]
            [canvas.platform.io :as io]
            [canvas.platform.process :as proc]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.typing.malli]))

(Kind RegistryEntry
  "One worktree's entry in the registry, keyed by that worktree. Which kind of entry it is —
   serving, a boot placeholder, lite — is read by `entry-phase` alone: a placeholder names the pid
   of the background boot starting the session's services and no port, and the boot's own
   registration replaces it whole."
  [:map [:project-dir :string] [:project-name :string] [:instance-id :session/instance-id]
        [:runtime-key {:optional true} [:maybe :string]]
        [:session-name {:optional true} [:maybe :string]]
        [:url {:optional true} [:maybe :string]]
        [:app-port {:optional true} [:maybe :int]]
        [:nrepl-port {:optional true} [:maybe :int]]
        [:pg-port {:optional true} [:maybe :int]]
        [:repl-pid {:optional true} [:maybe :int]]
        [:boot-pid {:optional true} :int]
        [:created-at {:optional true} :string]])

(Module session-state
  "Where the session substrate keeps everything: instance state, session homes, templates, the
   shared cluster, and the registry of live worktrees.

   FOUR roots rather than one, and the split is by lifetime. `state/` is per-instance and dies
   with it; `sessions/` is the home an agent reads and outlives the services; `templates/` is
   per-project and shared across every session; `shared/` is one cluster many sessions attach to.
   A layout with one root would make reclaiming an instance a question of which files to spare."
  {:child [RegistryEntry]}
  (Operation state-dir "The per-instance state root." {:signature [:=> [:catn] Path]})
  (Operation file-safe
    "An id spelled in `[A-Za-z0-9.-]` alone, every other byte written `_XX` — the one spelling of a
     lock's or a jj workspace's name built from a runtime key, distinct for distinct ids."
    {:signature [:=> [:catn [:id :string]] :string]})
  (Operation keyed-id
    "`<project>--<key>`, with `/` written `~` so the id is one path segment, and a `%` or `~`
     already in the key escaped first so distinct keys keep distinct ids — the one spelling of a
     key-derived id: a runtime's instance id, and a session's own key."
    {:signature [:=> [:catn [:project-name :project/id] [:key :string]] :string]})
  (Operation session-key "One session's key, whatever runtime it is on: what its links are kept under."
    {:signature [:=> [:catn [:project-name :project/id] [:session-name :string]] :string]
     :delegates [keyed-id]})
  (Operation session-profile-path
    "Where the profile one session was brought up with is kept: under its own key, never its
     runtime's, because sessions sharing a runtime may each have created their working copy
     differently. Outside every instance's state directory, so neither a shared runtime nor
     reclaim replaces it."
    {:signature [:=> [:catn [:project-name :project/id] [:session-name :string]] Path]
     :delegates [session-key]})
  (Operation read-session-profile
    "The profile one session was brought up with, or nil — read where `session-profile-path` keeps
     it, else where a session that predates it had its runtime to itself — the state directory
     keyed by its worktree's leaf, the last segment of its name — copied to its own place on that
     first read so it outlives the runtime it left."
    {:signature [:=> [:catn [:project-name :project/id] [:session-name :string]] [:maybe :any]]
     :delegates [session-profile-path instance-state-dir]})
  (Operation chat-runtime
    "The runtime a session last moved to with its chat running, and the session's name, or nil:
     what a down ends the chat on when that move's start failed and left no registry entry."
    {:signature [:=> [:catn [:project-dir Path]] [:maybe :map]]})
  (Operation note-chat-runtime! "Note the runtime a session moves to with its chat running."
    {:signature [:=> [:catn [:project-dir Path] [:instance-id :session/instance-id]
                  [:session-name [:maybe :string]]] :any]
     :delegates [io/update-edn!]})
  (Operation forget-chat-runtime! "Forget it: the session's chat has ended."
    {:signature [:=> [:catn [:project-dir Path]] :any] :delegates [chat-runtime io/update-edn!]})
  (Operation instance-state-dir "One instance's state directory."
    {:signature [:=> [:catn [:instance-id :session/instance-id]] Path] :delegates [state-dir]})
  (Operation session-state-file "One instance's own record."
    {:signature [:=> [:catn [:instance-id :session/instance-id]] Path] :delegates [instance-state-dir]})
  (Operation log-dir "An instance's logs."
    {:signature [:=> [:catn [:instance-id :session/instance-id]] Path] :delegates [instance-state-dir]})
  (Operation log-file "One service's log within an instance."
    {:signature [:=> [:catn [:instance-id :session/instance-id] [:service-name :any]] Path] :delegates [log-dir]})
  (Operation pid-file
    "One process service's pid within an instance, written at spawn — before session.edn exists
     to name it, so a boot killed half-way still leaves its detached process on record."
    {:signature [:=> [:catn [:instance-id :session/instance-id] [:service-name :any]] Path]
     :delegates [instance-state-dir]})
  (Operation pid-files
    "Every pid file an instance holds. One left after its session was stopped names a process the
     stop could not show was gone."
    {:signature [:=> [:catn [:instance-id :session/instance-id]] [:vector Path]] :delegates [instance-state-dir]})
  (Operation front-config-file
    "What the front of an on-demand :process service is told at its start. Its presence is what
     keeps the front running: the service's stop removes it."
    {:signature [:=> [:catn [:instance-id :session/instance-id] [:service-name :any]] Path]
     :delegates [instance-state-dir]})
  (Operation repl-socket-path
    "The filesystem socket an on-demand JVM's nREPL listens on — under the instance's state, or
     the temp dir when that path is too long for a socket address. It has no TCP port, so nothing
     but its front and nido's own app start reach it."
    {:signature [:=> [:catn [:instance-id :session/instance-id] [:service-name :any]] Path]
     :delegates [instance-state-dir]})
  (Operation pg-data-dir "An instance's own Postgres data directory."
    {:signature [:=> [:catn [:instance-id :session/instance-id]] Path] :delegates [instance-state-dir]})
  (Operation sessions-root "The session-home root."
    {:signature [:=> [:catn] Path]})
  (Operation casualties-dir
    "Where the record of sessions that died with the host is kept — under the nido home, never
     under the per-instance state root, so reclaiming an instance cannot delete it."
    {:signature [:=> [:catn] Path]})
  (Operation session-home-dir
    "A session's home — where its briefing, its MCP config and its agent files live. Keyed by
     project and session NAME rather than instance id, because the home outlives the services."
    {:signature [:=> [:catn [:project-name :project/id] [:session-name :string]] Path]
     :delegates [sessions-root]})
  (Operation templates-dir "The template root." {:signature [:=> [:catn] Path]})
  (Operation project-template-dir "A project's template directory."
    {:signature [:=> [:catn [:project-name :project/id]] Path] :delegates [templates-dir]})
  (Operation template-pg-data-dir "A project template's Postgres data directory."
    {:signature [:=> [:catn [:project-name :project/id]] Path] :delegates [project-template-dir]})
  (Operation refresh-snapshot-dir "Where a template refresh keeps its pre-refresh snapshot. Present
     outside a running refresh only when one was killed, and then it is the known-good template."
    {:signature [:=> [:catn [:data-dir Path]] Path]})
  (Operation template-meta-file "A project template's metadata."
    {:signature [:=> [:catn [:project-name :project/id]] Path] :delegates [project-template-dir]})
  (Operation template-log-file "A project template's log."
    {:signature [:=> [:catn [:project-name :project/id]] Path] :delegates [project-template-dir]})
  (Operation read-template-meta "A project template's metadata, or nil."
    {:signature [:=> [:catn [:project-name :project/id]] [:maybe :map]] :delegates [template-meta-file]})
  (Operation write-template-meta! "Persist a project template's metadata."
    {:signature [:=> [:catn [:project-name :project/id] [:data :map]] :any] :delegates [template-meta-file]})
  (Operation shared-dir "The shared-cluster root." {:signature [:=> [:catn] Path]})
  (Operation project-shared-dir "A project's shared-cluster directory."
    {:signature [:=> [:catn [:project-name :project/id]] Path] :delegates [shared-dir]})
  (Operation shared-pg-data-dir "The shared cluster's data directory."
    {:signature [:=> [:catn [:project-name :project/id]] Path] :delegates [project-shared-dir]})
  (Operation shared-log-file "The shared cluster's log."
    {:signature [:=> [:catn [:project-name :project/id]] Path] :delegates [project-shared-dir]})
  (Operation shared-meta-file "The shared cluster's metadata."
    {:signature [:=> [:catn [:project-name :project/id]] Path] :delegates [project-shared-dir]})
  (Operation shared-lock-file
    "The lock guarding shared-cluster CREATION — two sessions coming up at once would otherwise
     both find no cluster and both build one."
    {:signature [:=> [:catn [:project-name :project/id]] Path] :delegates [project-shared-dir]})
  (Operation shared-claims-file "The connection claims runtimes hold on the shared cluster."
    {:signature [:=> [:catn [:project-name :project/id]] Path] :delegates [project-shared-dir]})
  (Operation read-shared-meta "The shared cluster's metadata, or nil."
    {:signature [:=> [:catn [:project-name :project/id]] [:maybe :map]] :delegates [shared-meta-file]})
  (Operation write-shared-meta! "Persist the shared cluster's metadata."
    {:signature [:=> [:catn [:project-name :project/id] [:data :map]] :any] :delegates [shared-meta-file]})
  (Operation pg-mode-override-file "A session's Postgres-mode override file."
    {:signature [:=> [:catn [:instance-id :session/instance-id]] Path] :delegates [instance-state-dir]})
  (Operation read-pg-mode-override "A session's Postgres-mode override, or nil."
    {:signature [:=> [:catn [:instance-id :session/instance-id]] [:maybe :map]] :delegates [pg-mode-override-file]})
  (Operation write-pg-mode-override! "Set a session's Postgres mode."
    {:signature [:=> [:catn [:instance-id :session/instance-id] [:mode :keyword]] :any] :delegates [pg-mode-override-file]})
  (Operation clear-pg-mode-override! "Drop a session's Postgres-mode override."
    {:signature [:=> [:catn [:instance-id :session/instance-id]] :any] :delegates [pg-mode-override-file]})
  (Operation read-instance-worktrees
    "Every worktree an instance's state dir records a session of, from its worktree record and
     its session record's members; empty when it records none. The worktree record is written
     with the instance's record and left when that is deleted, so a down session's state dir
     still says whose it is. Never a runtime's own checkout, which its stop deletes."
    {:signature [:=> [:catn [:instance-id :session/instance-id]] [:vector Path]] :delegates [instance-state-dir]})
  (Operation read-session "One instance's record, or nil."
    {:signature [:=> [:catn [:instance-id :session/instance-id]] [:maybe :map]] :delegates [session-state-file]})
  (Operation members
    "The worktrees on a runtime record, each to its session's name — the one reading of its
     membership; a record from before runtimes had members has the session that started it."
    {:signature [:=> [:catn [:session [:maybe :map]]] [:map-of :string [:maybe :string]]]})
  (Operation write-session!
    "Persist an instance's record, and its members' worktrees in a record of their own that outlives it."
    {:signature [:=> [:catn [:instance-id :session/instance-id] [:data :map]] :any] :delegates [session-state-file]})
  (Operation update-session!
    "Replace an instance's record with a function of it as it is now, read and written under the
     record's file lock, so a write another process made meanwhile (an on-demand front's) is not
     lost. A nil result writes nothing; answers the record written."
    {:signature [:=> [:catn [:instance-id :session/instance-id] [:f [:=> [:cat [:maybe :map]] [:maybe :map]]]]
                 [:maybe :map]]
     :delegates [session-state-file]})
  (Operation delete-session!
    "Drop an instance's record; its worktree record stays, written from the record first when
     there was none."
    {:signature [:=> [:catn [:instance-id :session/instance-id]] :any] :delegates [session-state-file]})
  (Operation read-registry "The registry of live worktrees."
    {:signature [:=> [:catn] :map]})
  (Operation entry-phase
    "Which kind of registry entry this is: :serving once it recorded an app or nREPL port,
     :booting for a placeholder naming a background boot and no port, :lite for one naming an
     instance and no port; nil for none. The one reading of it every reader makes."
    {:signature [:=> [:catn [:entry [:maybe RegistryEntry]]] [:maybe [:enum :serving :booting :lite]]]})
  (Operation registered-before-boot?
    "Whether a registry entry was registered before this host boot began: one a reboot stopped,
     with no word to the registry. False when either instant cannot be read."
    {:signature [:=> [:catn [:s :map]] :boolean]})
  (Operation session-live?
    "Whether the session a registry entry records is up RIGHT NOW: one that recorded an app or nREPL
     port while one answers — the registry records what was started, the port says it is still
     there — and a lite session, which records none, while its entry stands and was registered in
     this host boot. The one predicate
     every reader of liveness asks, whichever level it sits at. A boot placeholder is not up."
    {:signature [:=> [:catn [:s :map]] :boolean] :delegates [entry-phase proc/tcp-open? proc/host-boot]})
  (Operation upsert-registry!
    "Record or update one worktree's entry.

     Every session verb mutates this one file — up, down, destroy, reclaim, the daemon adopting
     an orphan — so it is the most contended state here, and the read happens inside the lock."
    {:signature [:=> [:catn [:project-dir Path] [:entry :map]] :any]
     :delegates [io/update-edn!]})
  (Operation update-registry-entry!
    "Replace one worktree's entry with a function of it as it is now, inside the registry's lock —
     for an entry some of whose fields another process writes meanwhile."
    {:signature [:=> [:catn [:project-dir Path] [:f [:=> [:cat [:maybe :map]] :map]]] :any]
     :delegates [io/update-edn!]})
  (Operation update-runtime-entries!
    "Apply a function to every entry of a session on one runtime, in one locked write — the
     sessions sharing a runtime each carry its facts, an on-demand JVM's pid among them."
    {:signature [:=> [:catn [:instance-id :session/instance-id] [:f [:=> [:cat :map] :map]]] :any]
     :delegates [io/update-edn!]})
  (Operation remove-from-registry! "Drop one worktree's entry."
    {:signature [:=> [:catn [:project-dir Path]] :any] :delegates [io/update-edn!]})
  (Operation remove-many-from-registry!
    "Drop several entries in ONE write. N locked updates would be correct too; one write is kept
     because removing a set of sessions is one decision, and a reader never catches it half-done."
    {:signature [:=> [:catn [:ks [:vector :any]]] :any] :delegates [io/update-edn!]})
  (Claim front-ports-are-the-sessions
    "For an on-demand runtime, the registry entries name the front's nREPL and app ports, allocated before the runtime starts and stable for its life whether or not the JVM runs, so session-live? reads the session as up while the front answers."
    {:evidence "round" :reads [RegistryEntry session-live?] :kind "guarantee" :source "judged"})
  (Claim fleet-counts-running-jvm
    "An on-demand runtime's registry entries carry the JVM's pid while it runs and none while it does not."
    {:evidence "round" :reads [RegistryEntry update-runtime-entries!] :kind "guarantee" :source "judged"}))
