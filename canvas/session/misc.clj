(ns canvas.session.misc
  "Self-spec: the smaller pieces around a session — the eval service, session-scoped commands,
   orphan reclaim, agent guidance files, and the memory bench."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [fukan.common.vocab.patterns.fulfilment :refer [Fulfilment]]
            [canvas.coordinator.record.state :refer [Path]]
            [canvas.session.service :as service]
            [canvas.session.state :as sstate]
            [canvas.session.support :as support]
            [fukan.common.typing.malli]))

(Module services-eval
  "The application service, driven over nREPL.

   Started by evaluating the project's declared start form in the session's own REPL rather than
   by spawning a process — which is why the app can be restarted without the session going down.
   The :eval service's start reserves the app port and boots the app, and its stop evaluates the
   app's stop form, only when its JVM is not declared on demand; an on-demand JVM's front calls
   start-app! and stop-app! itself, over the JVM's own filesystem socket."
  (Operation start-app! "Evaluate the service's start form and wait for it."
    {:signature [:=> [:catn [:service-def :map] [:saved-state :any] [:session-ctx :map]] :any]})
  (Operation stop-app! "Evaluate the service's stop form."
    {:signature [:=> [:catn [:service-def :map] [:saved-state :any]] :any]})
  (Operation jvm-answers?
    "Whether the nREPL an app's saved state names answers — for an app on an on-demand JVM,
     whether that JVM runs, which is when a join recovers its app rather than leaving it to the
     front."
    {:signature [:=> [:catn [:saved-state :map]] :boolean]}))

;; The eval service is one implementation of the session-service protocol, by dispatch on :eval.
;; Declared beside the supplier because the protocol must not name its implementations.
(Fulfilment eval-starts-service {:satisfier services-eval :surface service/start-service!})
(Fulfilment eval-stops-service {:satisfier services-eval :surface service/stop-service!})
(Fulfilment eval-reports-status {:satisfier services-eval :surface service/service-status})

(Module session-run
  "Running a project-declared command inside a session's worktree."
  (Operation session-context "The substitution context for a session-scoped command."
    {:signature [:=> [:catn [:project-name :project/id] [:project-dir Path] [:session-name :string]
                            [:worktree Path]] :map]})
  (Operation committed-tip
    "What a committed checkout of a worktree is made from: the git directory holding its commits,
     the commit, and the listing of changes no commit holds (nil when clean)."
    {:signature [:=> [:catn [:worktree Path]]
                 [:map [:git-dir :string] [:commit :string] [:dirty [:maybe :string]]]]})
  (Operation checkout-root
    "Where one run's committed checkout is made — under nido's home, which Docker shares by
     default, so a command may bind-mount the checkout's files."
    {:signature [:=> [:catn [:project-name :project/id] [:session-name :string]] Path]})
  (Operation with-committed-checkout*
    "Call a function with a throwaway git checkout of a worktree's committed tip, keeping the
     paths it names and removing the checkout whatever the function does. Refuses a dirty working
     copy: a command on the checkout would report on code nobody committed."
    {:signature [:=> [:catn [:project-name :project/id] [:session-name :string] [:worktree Path]
                            [:keep [:sequential :string]] [:f [:=> [:cat Path] :any]]] :any]
     :delegates [committed-tip checkout-root]})
  (Operation session-at
    "The project and session a directory is in — a session's home or its worktree, running or
     stopped — or nil."
    {:signature [:=> [:catn [:dir :string]] [:maybe [:tuple :project/id :string]]]})
  (Operation run-command-in-session!
    "Resolve a session's worktree and run a named command there, with an environment to add when
     given: the shell it starts is given an environment built from this process's own, which a
     caller holding something its command must see cannot change from inside itself. The project's
     declared test suite runs as the :test-suite Job it is, through the job port. A command that
     declares the memory its containers need starts once that is reserved."
    {:signature [:function
                 [:=> [:catn [:project-name :project/id] [:session-name :string] [:ref :any]] :any]
                 [:=> [:catn [:project-name :project/id] [:session-name :string] [:ref :any]
                             [:extra-env [:map-of :string :string]]] :any]
                 [:=> [:catn [:project-name :project/id] [:session-name :string] [:ref :any]
                             [:extra-env [:map-of :string :string]]
                             [:args [:maybe [:sequential :string]]]] :any]]
     :delegates [session-context with-committed-checkout* support/memory-bytes]}))

(Module session-reclaim
  "Reclaiming the state directories of instances nobody is using.

   AGE-GUARDED, and the guard is load-bearing rather than cautious: a session's state directory
   exists for the whole of its boot BEFORE its registry entry is written, so a freshly-untracked
   directory may be a live boot in flight rather than garbage. The grace window is what tells
   them apart.

   WORKTREE-GUARDED as well: a dir whose recorded worktree still exists belongs to a session that
   is down, not gone — a graceful down and a host boot both clear the registry entry and leave the
   dir — so it is kept, with the PGDATA and PG-mode override a :clone or :isolated session was
   promised. The worktree is read from the instance's worktree record, which a start writes and a
   down leaves, or — for a dir written before that record existed — from the :project-dir of the
   session.edn still in it. Only a dir whose worktree is gone, or that names none, is garbage.

   PROCESS-GUARDED too, past the window: a directory whose recorded pid still runs is kept,
   whatever its age. A boot killed before it registered leaves exactly that — a detached JVM whose
   pid the directory alone holds — and deleting the directory would leave the JVM running with
   nothing in nido able to see it. Kept directories are returned so the sweep can say so.

   It also forgets the jj registrations whose directories are gone. Deleting a directory is
   every remover's business and forgetting its workspace is meant to go with it, but reclaim
   deletes runtime checkouts with their state dirs and other paths delete theirs without the
   forget — so the sweep asks the one question that covers all of them: does a registered
   workspace still have a directory."
  (Operation reclaim-orphans!
    "Remove orphaned instance state older than the grace window, sparing any with a recorded
     worktree that still exists or whose recorded process still runs — and return the latter, since
     nothing else records them."
    {:signature [:=> [:catn [:opts :map]] :map]
     :delegates [sstate/state-dir sstate/read-registry sstate/read-instance-worktrees]})
  (Operation reclaim!
    "List orphaned state directories, or delete the ones no running process holds and whose
     recorded worktrees are all gone."
    {:signature [:=> [:catn [:opts [:* :any]]] :any]
     :delegates [sstate/read-instance-worktrees]})
  (Operation forget-dangling-workspaces!
    "Forget every non-default workspace a repo lists whose directory is gone, keeping its
     working-copy commit, and prune the git worktrees behind them in a colocated repo. Nil when
     jj will not list or forget them."
    {:signature [:=> [:catn [:repo-dir Path]] [:maybe [:sequential :string]]]})
  (Operation forget-dangling-everywhere!
    "forget-dangling-workspaces! over every registered project whose directory is a jj repo, by
     project name."
    {:signature [:=> [:catn] [:map-of :string [:maybe [:sequential :string]]]]
     :delegates [forget-dangling-workspaces!]}))

(Module bench-memory
  "Measuring what nido's work actually costs in memory: a session, lever by lever, and each job
   kind the admission gate admits, once per kind, for its cost table.

   Exists because the fleet's budget arithmetic is only as good as its estimate of a typical
   session, and the gate's admission only as good as its costs, and both should be measured
   rather than assumed.

   HIDES how a job's memory is measured: the peak resident size of its whole process tree,
   sampled across its run — never the admission wrapper a sample runs under — per lever for a
   session and once per kind for the cost table. Every cost sample runs under a lease of its
   kind, as the kind's first measurement while it has no cost."
  (Operation snapshot "A process's memory, broken down."
    {:signature [:=> [:catn [:pid :any]] :map]})
  (Operation run-all! "Run every lever for a project and write the per-lever results."
    {:signature [:=> [:catn [:project-name :project/id] [:opts [:* :any]]] :any]
     :delegates [snapshot]})
  (Operation measure-costs!
    "Measure each admitted job kind's peak and write the admission cost table, every entry with
     the measurement it came from."
    {:signature [:=> [:catn [:opts :map]] :map]}))
