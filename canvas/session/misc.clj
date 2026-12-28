(ns canvas.session.misc
  "Self-spec: the smaller pieces around a session — session-scoped commands,
   orphan reclaim, agent guidance files, and the memory bench."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.state :refer [Path]]
            [canvas.session.lifecycle :as lifecycle]
            [canvas.session.state :as sstate]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.typing.malli]))

(Module session-run
  "Running a project-declared command inside a session's worktree."
  (Claim no-project-command-runs-beside-the-credentials
    "In a container that holds the clutch's credentials, the cli's, a command a project declares is not started, nor a checkout made for it: it is refused, naming the session to run it in. The project's declared test suite and its CI are asked for there all the same, since each runs as a Job, in a container of its own that mounts no credentials."
    {:evidence "test" :reads [session-run run-command-in-session!] :kind "guarantee" :source "judged"})
  (Operation session-context "The substitution context for a session-scoped command."
    {:signature [:=> [:catn [:project-name :project/id] [:project-dir Path] [:session-name :string]
                            [:worktree Path]] :map]})
  (Operation committed-tip
    "What a committed checkout of a worktree is made from: the git directory holding its commits,
     the commit, and the listing of changes no commit holds (nil when clean)."
    {:signature [:=> [:catn [:worktree Path]]
                 [:map [:git-dir :string] [:commit :string] [:dirty [:maybe :string]]]]})
  (Operation checkout-root
    "Where one run's committed checkout of a worktree is made — in nido's runtime, in the
     temporary directory the clutch's CI gate gives the asker working there on the code volume,
     the one place besides that worktree the gate binds from; on a host, under nido's home, which
     Docker shares by default — so a command may bind-mount the checkout's files."
    {:signature [:=> [:catn [:project-name :project/id] [:session-name :string] [:worktree Path]] Path]})
  (Operation with-committed-checkout*
    "Call a function with a throwaway git checkout of a worktree's committed tip, keeping the
     paths it names and removing the checkout whatever the function does. Refuses a dirty working
     copy: a command on the checkout would report on code nobody committed."
    {:signature [:=> [:catn [:project-name :project/id] [:session-name :string] [:worktree Path]
                            [:keep [:sequential :string]] [:f [:=> [:cat Path] :any]]] :any]
     :delegates [committed-tip checkout-root]})
  (Operation ci-job
    "The argv and runner options a CI command (declared `:ci-gate true`) runs with as its Job: in
     the session's worktree — so in the session's image, with that worktree as the CI gate's scope —
     opened with :ci caps naming the project's command, by whose declaration the core caps its
     containers, changing into the command's own directory as it starts. Pure."
    {:signature [:=> [:catn [:command [:tuple :project/id :any]] [:worktree Path] [:argv [:sequential :string]] [:opts :map]]
                 [:tuple [:sequential :string] :map]]})
  (Operation session-at
    "The project and session a directory is in — a session's home or its worktree, running or
     stopped — or nil."
    {:signature [:=> [:catn [:dir :string]] [:maybe [:tuple :project/id :string]]]})
  (Operation run-command-in-session!
    "Resolve a session's worktree and run a named command there, with an environment to add when
     given: the shell it starts is given an environment built from this process's own, which a
     caller holding something its command must see cannot change from inside itself. The project's
     declared test suite runs as the :test-suite Job it is, through the job port, and its CI as a
     CI Job of that type (`ci-job`). A command that declares the memory its containers need, a test suite
     too but not the CI, starts once that is reserved."
    {:signature [:function
                 [:=> [:catn [:project-name :project/id] [:session-name :string] [:ref :any]] :any]
                 [:=> [:catn [:project-name :project/id] [:session-name :string] [:ref :any]
                             [:extra-env [:map-of :string :string]]] :any]
                 [:=> [:catn [:project-name :project/id] [:session-name :string] [:ref :any]
                             [:extra-env [:map-of :string :string]]
                             [:args [:maybe [:sequential :string]]]] :any]]
     :delegates [session-context with-committed-checkout* ci-job]}))

(Module session-reclaim
  "Reclaiming the state directories of instances nobody is using.

   AGE-GUARDED, and the guard is load-bearing rather than cautious: a session's state directory
   exists for the whole of its boot BEFORE its registry entry is written, so a freshly-untracked
   directory may be a live boot in flight rather than garbage. The grace window is what tells
   them apart.

   WORKTREE-GUARDED as well: a dir whose recorded worktree still exists belongs to a session that
   is down, not gone — a graceful down and a host boot both clear the registry entry and leave the
   dir — so it is kept. The worktree is read from the instance's worktree record, which a start writes and a
   down leaves, or — for a dir written before that record existed — from the :project-dir of the
   session.edn still in it. Only a dir whose worktrees are all known to be gone, or that names
   none, is garbage.

   It also forgets the jj registrations whose directories are gone. Deleting a directory is
   every remover's business and forgetting its workspace is meant to go with it, but reclaim
   deletes runtime checkouts with their state dirs and other paths delete theirs without the
   forget — so the sweep asks the one question that covers all of them: does a registered
   workspace still have a directory."
  (Claim only-what-is-known-gone-is-reclaimed
    "A state dir is taken for garbage by its worktrees only where each one it records was looked for and is not there: the directory it lay in was read and does not hold it. Where that directory denies reading or is itself not there, as under a volume that is not mounted, or where the dir's record of its worktrees does not read, the dir is kept, with its container and its copies of its project's services. One whose record of the session does not read, or that records copies of services and not whose they are, is kept too, once a reclaim comes to delete it. Each kept so is said, by the sweep and by the reclaim a person runs, and looked at again at every reclaim; one that is kept because a worktree of its is there is kept without a word."
    {:evidence "test" :reads [reclaim-orphans! reclaim!] :kind "guarantee" :source "judged"})
  (Claim an-orphan-is-reclaimed-under-its-sessions-lock
    "What a state dir holds is released by a reclaim, and the dir deleted, only under the lifecycle lock of the session it records, or of the dir's own id where it records none, and only where, asked again under that lock, no registry entry names it or that session, on whatever runtime, and its worktrees are still known to be gone. So a session brought up again while other dirs were being reclaimed keeps its container, its copies and its state, and one whose session a verb is at work on is kept for the next reclaim."
    {:evidence "test" :reads [reclaim-orphans! reclaim!] :kind "guarantee" :source "judged"})
  (Operation reclaim-orphans!
    "Remove orphaned instance state older than the grace window, sparing any with a recorded
     worktree not known to be gone, and return what it removed."
    {:signature [:=> [:catn [:opts :map]] :map]
     :delegates [sstate/state-dir sstate/read-registry sstate/read-instance-worktrees lifecycle/holding-session!]})
  (Operation reclaim!
    "List orphaned state directories, or delete the ones whose recorded worktrees are all known to be gone."
    {:signature [:=> [:catn [:opts [:* :any]]] :any]
     :delegates [sstate/read-instance-worktrees lifecycle/holding-session!]})
  (Operation forget-dangling-workspaces!
    "Forget every non-default workspace a repo lists whose directory is known to be gone, keeping its
     working-copy commit, and drop the git worktrees known to be gone behind them in a
     colocated repo, each looked for again right before. Nil when jj will not list or forget them."
    {:signature [:=> [:catn [:repo-dir Path]] [:maybe [:sequential :string]]]})
  (Operation forget-dangling-everywhere!
    "forget-dangling-workspaces! over every registered project whose directory is a jj repo, by
     project name."
    {:signature [:=> [:catn] [:map-of :string [:maybe [:sequential :string]]]]
     :delegates [forget-dangling-workspaces!]}))

(Module bench-memory
  "Measuring what each job kind the admission gate admits actually costs in memory, once per kind,
   for its cost table.

   Exists because the gate's admission is only as good as its costs, which should be measured
   rather than assumed.

   HIDES how a job's memory is measured: the peak memory of the Job's container, sampled across
   its run as the Job nido starts it; for a session start, the session container's own memory
   peak at the end of a fresh session's bring-up, which the container writes beside its
   heartbeat. Every cost sample runs as a Job of its kind, admitted as any, as the kind's first
   measurement while it has no cost."
  (Operation measure-costs!
    "Measure each admitted job kind's peak and write the admission cost table, every entry with
     the measurement it came from."
    {:signature [:=> [:catn [:opts :map]] :map]}))
