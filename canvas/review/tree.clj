(ns canvas.review.tree
  "Self-spec: `nido.review.tree` — the revision a survey describes, and the trees review runs
   read in jj workspaces of their own."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.state :refer [Path WorkstreamId]]
            [canvas.platform.project :refer [ProjectName]]
            [fukan.common.typing.malli]))

(Module review-tree
  "The revision a survey says it describes, and the trees review runs produced to read in.

   A baseline names the revision it was surveyed against (`:surveyed-at`), stamped as it is
   appended. A tree a run produced is a jj workspace, removed once the core holds the run's loop
   stream ended, so a tree is never removed under a run still reading it."
  (Operation heal-stale!
    "Heal a working copy jj refuses as stale, only when the files on disk are both the tree it was
     checked out from and the tree it would move to, so the heal changes and records nothing; else
     leave it and say what a person must run. Nil when the copy is not stale."
    {:signature [:=> [:catn [:dir Path]] [:maybe [:map [:healed :boolean] [:line :string]]]]})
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
