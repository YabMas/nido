(ns canvas.review.tree
  "Self-spec: `nido.review.tree` — which tree a record round reads when its caller names none,
   and producing it."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.state :refer [Path WorkstreamId]]
            [canvas.platform.project :refer [ProjectName]]
            [fukan.common.typing.malli]))

(Module review-tree
  "The tree a record is judged against, chosen by the revision the record says it describes
   rather than by what the session worktree happens to hold.

   A baseline names the revision it was surveyed against (`:surveyed-at`), so a baseline round
   reads that revision — the area before the change for a first survey, the workstream's own
   build for a survey written after it. A design adds its declaration to the tree its cited
   baseline describes and no code, so it is read at that revision with the worktree's spec dirs
   laid over it. A record that names no revision (written before records named one, or derived
   at a fork) is read at the fork point of the worktree's @ with main, and the round says so. A
   named revision that cannot be produced, or a fork point that cannot be read for a record
   naming none, is a refusal, never a fallback to another tree.

   Where the worktree already is that tree it is read in place and nothing is produced. Otherwise
   the tree is a jj workspace added for the round and removed once its run has ended, so the
   stages that read jj at the tree — its identity, the amender's guard — read it as they read a
   worktree."
  (Operation reading
    "Where a round of a kind reads when it is given no tree: the worktree, or a revision with the
     directories of the worktree to lay over it. Reads jj and writes nothing."
    {:signature [:=> [:catn [:kind [:enum :baseline :design]] [:project [:maybe ProjectName]]
                            [:worktree Path] [:surveyed-at [:maybe :string]]] :map]})
  (Operation line
    "What a round says about its tree before it launches anything, or nil when it reads the
     worktree as it is."
    {:signature [:=> [:catn [:reading :map]] [:maybe :string]]})
  (Operation stamp
    "Which revision a round reading a tree in a directory judges, as a judgement records it: the
     fork point, or the working-copy commit of a tree read as it stands. Reads jj, or git, and
     never throws."
    {:signature [:=> [:catn [:reading :map] [:dir Path]] :map]})
  (Operation heal-stale!
    "Heal a working copy jj refuses as stale, only when the files on disk are both the tree it was
     checked out from and the tree it would move to, so the heal changes and records nothing; else
     leave it and say what a person must run. Nil when the copy is not stale."
    {:signature [:=> [:catn [:dir Path]] [:maybe [:map [:healed :boolean] [:line :string]]]]})
  (Operation with-reading!
    "Call a function with the directory a reading names, producing it first when it names a
     revision. A loop's tree is left for the reaper, which removes it once the run it was read
     for has ended; a caller that is no loop's run asks for it to be removed when the function
     returns or throws."
    {:signature [:=> [:catn [:worktree Path] [:reading :map] [:ws-name :string] [:dir Path]
                            [:f [:=> [:cat Path] :any]]
                            [:opts [:? [:map [:remove? {:optional true} :boolean]]]]] :any]})
  (Operation resurvey-tree
    "Where a baseline re-survey run inside a design review has its reading tree produced: under
     that review's trees directory, since the tree is read for that review's run."
    {:signature [:=> [:catn [:trees Path] [:nested-id :string]] Path]})
  (Operation remove-reading!
    "Remove a tree a reading left behind — the repo's workspace of the given name — from the repo,
     run in any working copy of it, and off the disk; throws when jj will not, keeping the
     directory."
    {:signature [:=> [:catn [:worktree Path] [:ws-name :string] [:dir Path]] :any]})
  (Operation reap-ended!
    "Remove the produced tree of every run under a trees directory — its own, and each re-survey's
     read for it — once the core holds the run's loop stream ended and no unexpired claim names
     the run: the one removal a loop's reading tree has. A running stream, or none, is left
     whatever its age; a tree jj no longer lists has its working-copy commit abandoned before it
     is deleted."
    {:signature [:=> [:catn [:trees-dir Path]]
                 [:map [:reaped [:sequential :string]]
                       [:failed [:sequential [:tuple :string :string]]]]]})
  (Operation surveyed-at
    "The revision a survey written in a directory describes: the commit its working copy is at,
     uncommitted edits included (jj's @, or git's HEAD in a plain git checkout), or nil when
     neither will say."
    {:signature [:=> [:catn [:dir Path]] [:maybe :string]]})
  (Operation stamp-survey
    "A baseline's EDN naming the revision it surveys: as written when it names one or supersedes
     another baseline (whose revision its :supersedes chain names), else the working-copy commit of
     the session worktree it was appended from, when that worktree is a session of the workstream;
     throws when neither names one."
    {:signature [:=> [:catn [:project ProjectName] [:ws-id WorkstreamId] [:cwd Path] [:body :string]]
                 :string]}))
