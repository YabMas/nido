(ns canvas.session.state
  "Self-spec: `nido.session.state` — the filesystem layout the session substrate owns."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.state :refer [Path]]
            [canvas.platform.core :as core]
            [canvas.platform.heartbeat :as heartbeat]
            [canvas.platform.io :as io]
            [canvas.platform.process :as proc]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.typing.malli]))

(Kind RegistryEntry
  "One worktree's entry in the registry, keyed by that worktree. Which kind of entry it is —
   serving, a boot placeholder, lite — is read by `entry-phase` alone: a placeholder names the
   background boot starting the session's services — its verb container, or outside the runtime its
   pid — and no container or port, and the boot's own registration replaces it whole."
  [:map [:project-dir :string] [:project-name :string] [:instance-id :session/instance-id]
        [:runtime-key {:optional true} [:maybe :string]]
        [:session-name {:optional true} [:maybe :string]]
        [:url {:optional true} [:maybe :string]]
        [:app-port {:optional true} [:maybe :int]]
        [:nrepl-port {:optional true} [:maybe :int]]
        [:pg-port {:optional true} [:maybe :int]]
        [:repl-pid {:optional true} [:maybe :int]]
        [:container {:optional true} [:maybe :string]]
        [:route {:optional true} [:maybe :map]]
        [:boot-verb {:optional true} :string]
        [:boot-pid {:optional true} :int]
        [:created-at {:optional true} :string]
        [:host-boot {:optional true} :string]])

(Module session-state
  "Where the session substrate keeps everything: per-session state, session homes, and the
   registry of live worktrees.

   Two roots rather than one, and the split is by lifetime. `state/` is per-session and dies
   with it; `sessions/` is the home an agent reads and outlives the services. A layout with one
   root would make reclaiming a session's state a question of which files to spare."
  {:child [RegistryEntry]}
  (Operation state-dir "The per-instance state root." {:signature [:=> [:catn] Path]})
  (Operation file-safe
    "An id spelled in `[A-Za-z0-9.-]` alone, every other byte written `_XX` — the one spelling of a
     lock's or a jj workspace's name built from a runtime key, distinct for distinct ids."
    {:signature [:=> [:catn [:id :string]] :string]})
  (Operation keyed-id
    "A runtime's instance id, or a session's own key, in the one spelling of a key-derived id."
    {:signature [:=> [:catn [:project-name :project/id] [:key :string]] :string]
     :delegates [core/keyed-id]})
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
  (Operation instance-state-dir "One instance's state directory."
    {:signature [:=> [:catn [:instance-id :session/instance-id]] Path] :delegates [state-dir]})
  (Operation session-state-file "One instance's own record."
    {:signature [:=> [:catn [:instance-id :session/instance-id]] Path] :delegates [instance-state-dir]})
  (Operation log-dir "An instance's logs."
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
  (Operation read-instance-worktrees
    "Every worktree an instance's state dir records a session of, from its worktree record and
     its session record's members; empty when it records none. The worktree record is written
     with the instance's record and left when that is deleted, so a down session's state dir
     still says whose it is. Never a runtime's own checkout, which its stop deletes.
     Throws where a record is there and does not read."
    {:signature [:=> [:catn [:instance-id :session/instance-id]] [:vector Path]] :delegates [instance-state-dir]})
  (Operation members
    "The worktrees on a runtime record, each to its session's name — the one reading of its
     membership; a record from before runtimes had members has the session that started it."
    {:signature [:=> [:catn [:session [:maybe :map]]] [:map-of :string [:maybe :string]]]})
  (Operation write-session!
    "Persist an instance's record, and its members' worktrees in a record of their own that outlives it."
    {:signature [:=> [:catn [:instance-id :session/instance-id] [:data :map]] :any] :delegates [session-state-file]})
  (Operation read-registry "The registry of live worktrees."
    {:signature [:=> [:catn] :map]})
  (Operation entry-phase
    "Which kind of registry entry this is: :serving for one naming its container or an app or nREPL
     port, :booting for a placeholder naming the bring-up still starting it (its verb container, or
     outside the runtime its pid), :lite for one naming an instance and neither; nil for none. The
     one reading of it every reader makes."
    {:signature [:=> [:catn [:entry [:maybe RegistryEntry]]] [:maybe [:enum :serving :booting :lite]]]})
  (Operation registered-before-boot?
    "Whether a registry entry was registered before this host boot began: one a reboot stopped,
     with no word to the registry. By the id of the boot the entry names, which no clock moves; by
     the instant the boot began where it names none. False when neither can be read."
    {:signature [:=> [:catn [:s :map]] :boolean]})
  (Operation session-live?
    "Whether the session a registry entry records is up RIGHT NOW: one naming its container while
     that container's heartbeat is fresh; one that recorded an app or nREPL port while one answers — the registry records what was started, the port says it is still
     there — and a lite session, which records none, while its entry stands and was registered in
     this host boot. The one predicate
     every reader of liveness asks, whichever level it sits at. A boot placeholder is not up."
    {:signature [:=> [:catn [:s :map]] :boolean] :delegates [entry-phase container-alive? proc/tcp-open? proc/host-boot]})
  (Operation boot-live?
    "Whether the background bring-up a boot placeholder names still runs: its verb container, read
     off the home volume, or outside the runtime its pid."
    {:signature [:=> [:catn [:entry [:maybe :map]]] :boolean]})
  (Operation container-alive?
    "Whether the container a registry entry names runs now: its heartbeat in the session's state
     directory is fresh."
    {:signature [:=> [:catn [:entry [:maybe :map]]] :boolean]
     :delegates [session-key instance-state-dir heartbeat/last-beat]})
  (Operation member
    "What the core records of a registered session as a member of its runtime's Session, or nil for
     one that is none: still coming up, from before this host boot, or naming no runtime."
    {:signature [:=> [:catn [:worktree :any] [:e [:maybe :map]]] [:maybe :map]]
     :delegates [entry-phase registered-before-boot?]})
  (Operation upsert-registry!
    "Record or update one worktree's entry.

     Every session verb mutates this one file — up, down, destroy, reclaim, the daemon adopting
     an orphan — so it is the most contended state here, and the read happens inside the lock."
    {:signature [:=> [:catn [:project-dir Path] [:entry :map]] :any]
     :delegates [io/update-edn!]})
  (Operation remove-from-registry! "Drop one worktree's entry."
    {:signature [:=> [:catn [:project-dir Path]] :any] :delegates [io/update-edn!]})
  (Operation remove-many-from-registry!
    "Drop several entries in ONE write. N locked updates would be correct too; one write is kept
     because removing a set of sessions is one decision, and a reader never catches it half-done."
    {:signature [:=> [:catn [:ks [:vector :any]]] :any] :delegates [io/update-edn!]}))
