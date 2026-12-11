(ns canvas.review.tree
  "Self-spec: `nido.review.tree` — the trees the retired record rounds read in jj workspaces of
   their own, removed once their run has ended."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.coordinator.record.state :refer [Path]]
            [fukan.common.typing.malli]))

(Module review-tree
  "The trees the retired record review rounds produced to read in.

   A tree a run produced is a jj workspace, removed once the core holds the run's loop stream
   ended, so a tree is never removed under a run still reading it."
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
