(ns nido.coordinator.record.state
  "Filesystem paths the coordinator owns.

   Layout (per spec §Directory layout summary):
     ~/.nido/coordinator/
       config.edn
       status.edn
       halted.edn   (only when auto-halted — stage 2)
       queue/<uuid>.edn
     ~/.nido/projects/<project>/triggers.edn
     ~/.nido/runs/<run-id>/{_run-status.edn, artifacts/, agent.log, session-home}
     ~/.nido/projects/<project>/workstreams/<ws-id>/.append.lock
     ~/.nido/projects/<project>/_pre-unification/   (legacy run/ticket records archived by migration)"
  (:require [babashka.fs :as fs]
            [nido.platform.core :as core]))

(defn ^{:malli/schema [:=> [:cat] :Path]}
  nido-root []
  (core/nido-root))

;; coordinator-root is the with-redefs seam (private redirect target);
;; coordinator-dir is the public name callers use elsewhere.
(defn ^{:malli/schema [:=> [:cat] :Path]}
  coordinator-root []
  (str (fs/path (nido-root) "coordinator")))

(defn ^{:malli/schema [:=> [:cat] :Path]}
  coordinator-dir [] (coordinator-root))

(defn ^{:malli/schema [:=> [:cat] :Path]}
  queue-dir []
  (str (fs/path (coordinator-root) "queue")))

(defn ^{:malli/schema [:=> [:cat] :Path]}
  fired-keys-dir
  "Where a keyed envelope goes once drained: its file, under its key, is the record that the
   key is taken. Never pruned — a key that could be freed is a fire that could be repeated."
  []
  (str (fs/path (coordinator-root) "fired-keys")))

(defn ^{:malli/schema [:=> [:cat] :Path]}
  status-path []
  (str (fs/path (coordinator-root) "status.edn")))

(defn ^{:malli/schema [:=> [:cat] :Path]}
  halted-path []
  (str (fs/path (coordinator-root) "halted.edn")))

(defn ^{:malli/schema [:=> [:cat] :Path]}
  restart-owed-path
  "The latest landing — a restart owed onto its commit, or the commit the daemon runs. Read and
   written only through nido.coordinator.daemon.restart."
  []
  (str (fs/path (coordinator-root) "restart-owed.edn")))

(defn ^{:malli/schema [:=> [:cat] :Path]}
  pid-path []
  (str (fs/path (coordinator-root) "coordinator.pid")))

(defn ^{:malli/schema [:=> [:cat] :Path]}
  log-path []
  (str (fs/path (coordinator-root) "coordinator.log")))

(defn ^{:malli/schema [:=> [:cat] :Path]}
  config-path []
  (str (fs/path (coordinator-root) "config.edn")))

(defn ^{:malli/schema [:=> [:cat] :Path]}
  driving-path
  "The allow-list of workstreams the driver may advance. Absent = nobody."
  []
  (str (fs/path (coordinator-dir) "driving.edn")))

(defn ^{:malli/schema [:=> [:cat] :Path]}
  breakers-path []
  (str (fs/path (coordinator-root) "breakers.edn")))

(defn ^{:malli/schema [:=> [:cat] :Path]}
  runs-dir []
  (str (fs/path (nido-root) "runs")))

(defn ^{:malli/schema [:=> [:cat :RunId] :Path]}
  run-dir [run-id]
  (str (fs/path (runs-dir) run-id)))

(defn ^{:malli/schema [:=> [:cat] :Path]}
  review-trees-dir
  "Where every review run's reading trees live, beside the runs rather than in them: a judge's cwd
   is one of these trees, and nothing an earlier round wrote is in its parent."
  []
  (str (fs/path (nido-root) "review-trees")))

(defn ^{:malli/schema [:=> [:cat :RunId] :Path]}
  run-status-path [run-id]
  (str (fs/path (run-dir run-id) "_run-status.edn")))

(defn ^{:malli/schema [:=> [:cat :RunId] :Path]}
  run-artifacts-dir [run-id]
  (str (fs/path (run-dir run-id) "artifacts")))

(defn ^{:malli/schema [:=> [:cat :RunId] :Path]}
  run-agent-log [run-id]
  (str (fs/path (run-dir run-id) "agent.log")))

(defn ^{:malli/schema [:=> [:cat :RunId] :Path]}
  run-session-home-link [run-id]
  (str (fs/path (run-dir run-id) "session-home")))

(defn ^{:malli/schema [:=> [:cat :ProjectName] :Path]}
  triggers-path [project]
  (str (fs/path (nido-root) "projects" (name project) "triggers.edn")))

(defn ^{:malli/schema [:=> [:cat :ProjectName] :Path]}
  workstreams-dir [project]
  (str (fs/path (nido-root) "projects" (name project) "workstreams")))

(defn ^{:malli/schema [:=> [:cat :ProjectName :WorkstreamId] :Path]}
  workstream-dir [project ws-id]
  (str (fs/path (workstreams-dir project) ws-id)))

(defn ^{:malli/schema [:=> [:cat :ProjectName :WorkstreamId] :Path]}
  append-lock-path
  "The lock that serialises appends to one workstream. Per workstream rather than
   global: two ledgers have no sequence to contend over, and a global lock would
   queue every writer in nido behind whichever one is slowest. Here rather than
   in the ledger because it is the workstream's file to hold."
  [project ws-id]
  (str (fs/path (workstream-dir project ws-id) ".append.lock")))

(defn ^{:malli/schema [:=> [:cat :string] :Path]}
  session-events-path
  "One Claude Code session's event log, keyed by its claude session id rather than by any
   nido record: a hook knows the id before nido has filed the session anywhere."
  [claude-session-id]
  (str (fs/path (nido-root) "session-events" (str claude-session-id ".edn"))))

(defn ^{:malli/schema [:=> [:cat :ProjectName] :Path]}
  pre-unification-dir [project]
  (str (fs/path (nido-root) "projects" (name project) "_pre-unification")))

(defn ^{:malli/schema [:=> [:cat] :any]}
  ensure-dirs!
  "Create the coordinator + runs directories if absent. Idempotent."
  []
  (fs/create-dirs (coordinator-root))
  (fs/create-dirs (queue-dir))
  (fs/create-dirs (fired-keys-dir))
  (fs/create-dirs (runs-dir)))
