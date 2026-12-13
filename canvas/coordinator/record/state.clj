(ns canvas.coordinator.record.state
  "Self-spec: `nido.coordinator.record.state` — the filesystem layout the coordinator owns."
  (:require [fukan.common.vocab.code.kind :refer [Kind]]
            [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.typing.malli]))

(Kind Path
  "An absolute filesystem path the coordinator owns.

   Owned HERE because this is the module that hides how one is built. Every path in the
   coordinator is derived from the nido home by a function in this file, and no caller anywhere
   assembles one — which is what lets the whole layout move, and what lets a test point a run at
   a temp directory by redefining one root."
  :string)

;; ── the identifiers the layout is addressed by ───────────────────────────────
;; A workstream's id, a project's name and a session's name are words of nido's vocabulary
;; (`nido.domain.vocabulary`): a signature passing one names it by its attribute —
;; `[:=> [:catn [:project :project/id] [:ws-id :workstream/id]] Path]` — and no module owns a
;; Kind for it. What this module owns is the layout they address, and `Path`, which is not the
;; domain's.
;;
;; RunId stays a Kind, and here: the Factory dropped Run as a core entity (ws-20261205-0d3cbd),
;; so it is no word of the vocabulary, but the directories under `runs/` that a review loop and a
;; legacy fire still write are named by it.

(Kind RunId
  "One execution of a trigger against a workstream. The directory under `runs/` is named by it."
  :string)

(Module record-state
  "Where everything the coordinator owns lives on disk.

   Twenty-eight functions and one shape: a path, derived from the nido home. The value is not any
   one of them but that no caller anywhere builds a path itself — which is what lets the whole
   layout move, and what lets a test point a run at a temp directory by redefining one root.

   It also owns RunId, the legacy identifier the `runs/` layout is addressed by, for the reason
   set out above it."
  {:child [Path RunId]}
  (Operation nido-root
    "The nido home. Every other path here is derived from it, which is what makes a whole coordinator relocatable by moving one directory."
    {:signature [:=> [:catn ] Path]})
  (Operation coordinator-root
    "The coordinator's own subtree of the nido home."
    {:signature [:=> [:catn ] Path]})
  (Operation coordinator-dir
    "Where the coordinator's own state files live."
    {:signature [:=> [:catn ] Path]})
  (Operation queue-dir
    "The manual event source — one envelope file per queued fire."
    {:signature [:=> [:catn ] Path]})
  (Operation fired-keys-dir
    "Where a keyed envelope goes once drained; its file is the record that its key is taken, and
     is never pruned."
    {:signature [:=> [:catn] Path]})
  (Operation status-path
    "The heartbeat file: what the daemon last reported about itself."
    {:signature [:=> [:catn ] Path]})
  (Operation halted-path
    "The kill switch. Its PRESENCE is the halt; its contents say who and why."
    {:signature [:=> [:catn ] Path]})
  (Operation restart-owed-path
    "A restart owed onto a landed commit. Its PRESENCE is the debt; its contents say onto what,
     since when and which landing owed it."
    {:signature [:=> [:catn ] Path]})
  (Operation pid-path
    "The background daemon's pid file."
    {:signature [:=> [:catn ] Path]})
  (Operation log-path
    "The daemon's log."
    {:signature [:=> [:catn ] Path]})
  (Operation config-path
    "The coordinator's own configuration."
    {:signature [:=> [:catn ] Path]})
  (Operation driving-path
    "The allow-list of workstreams the driver may advance."
    {:signature [:=> [:catn ] Path]})
  (Operation breakers-path
    "Per-trigger circuit-breaker counts."
    {:signature [:=> [:catn ] Path]})
  (Operation runs-dir
    "Where every run's directory lives."
    {:signature [:=> [:catn ] Path]})
  (Operation run-dir
    "One run's directory."
    {:signature [:=> [:catn [:run-id RunId]] Path]})
  (Operation review-trees-dir
    "Where every review run's reading trees live, outside every run's directory."
    {:signature [:=> [:catn ] Path]})
  (Operation run-status-path
    "The status file a skill writes inside a run, reporting its own phase."
    {:signature [:=> [:catn [:run-id RunId]] Path]})
  (Operation run-artifacts-dir
    "Where a run's agent leaves what it produced."
    {:signature [:=> [:catn [:run-id RunId]] Path]})
  (Operation run-agent-log
    "One run's agent transcript."
    {:signature [:=> [:catn [:run-id RunId]] Path]})
  (Operation run-session-home-link
    "The link from a run to the session home it was provisioned into."
    {:signature [:=> [:catn [:run-id RunId]] Path]})
  (Operation triggers-path
    "A project's trigger configuration."
    {:signature [:=> [:catn [:project :project/id]] Path]})
  (Operation workstreams-dir
    "Where a project's workstreams live."
    {:signature [:=> [:catn [:project :project/id]] Path]})
  (Operation pre-unification-dir
    "Where a project's records lived before the workstream unification. Read-only; kept so an old record stays findable."
    {:signature [:=> [:catn [:project :project/id]] Path]})
  (Operation workstream-dir
    "One workstream's directory."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] Path]})
  (Operation append-lock-path
    "The lock serialising appends to ONE workstream — per workstream, so two unrelated ones never
     queue behind each other."
    {:signature [:=> [:catn [:project :project/id] [:ws-id :workstream/id]] Path]
     :delegates [workstream-dir]})
  (Operation session-events-path
    "One Claude Code session's event log, keyed by its claude session id."
    {:signature [:=> [:catn [:claude-session-id :string]] Path]})
  (Operation ensure-dirs!
    "Create the coordinator and runs directories if absent. Idempotent, and called on every write
     path rather than once at boot: a coordinator whose home was cleaned out mid-run repairs
     itself instead of failing on the next append."
    {:signature [:=> [:catn] :any]}))
