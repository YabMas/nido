(ns canvas.review.tree
  "Self-spec: `nido.review.tree` — the trees review runs read in jj workspaces of their own."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.state :refer [Path]]
            [fukan.common.typing.malli]))

(Module review-tree
  "The trees review runs produced to read in, and the working copies they read.

   A tree a run produced is a jj workspace, removed once the core holds the run's loop stream
   ended, so a tree is never removed under a run still reading it."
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
                       [:failed [:sequential [:tuple :string :string]]]]]}))
