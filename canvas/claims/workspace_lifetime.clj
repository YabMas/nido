(ns canvas.claims.workspace-lifetime
  "The claims the workspace-lifetime design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the modules
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.review.tree :refer [review-tree reap-ended!]]
            [canvas.session.misc :refer [session-reclaim forget-dangling-workspaces!]]))

(Claim live-run-tree-is-kept
  "reap-ended! leaves registered and on disk the tree of every run it cannot show is over: one whose loop the core does not hold as ended, one whose review claim still stands, and every one when the core cannot answer."
  {:evidence "round" :owner reap-ended! :reads [reap-ended!] :kind "guarantee" :source "judged"})

(Claim forgetting-keeps-what-was-written
  "forget-dangling-workspaces! never forgets the default workspace or a workspace whose directory, as it looked, exists or cannot be told to be gone, as under a volume that is not mounted — one that cannot be told is said — nor drops the git worktree behind one, looked for again right before git is told to, a directory made there again between that look and git's own act alone excepted, and issues no abandon: a forgotten workspace's working-copy commit is left to jj's forget, which drops an empty, undescribed one and keeps a non-empty one as a visible head."
  {:evidence "round" :owner forget-dangling-workspaces! :reads [forget-dangling-workspaces!] :kind "guarantee" :source "judged"})
