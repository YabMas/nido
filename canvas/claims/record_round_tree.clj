(ns canvas.claims.record-round-tree
  "The claims the record-round-tree design commits nido to: a record round given no tree reads the
   one its record is about, not whatever the session worktree holds.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the modules
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.tasks.nido-review :refer [nido-review claiming]]))

(Claim round-names-its-tree
  "A round reading anything but the worktree as it stands prints the commit it reads before it takes the claim. Its claim target is the record :seq with the reading in place of a directory — the worktree it reads in place, or the fork point with the names of the directories laid over it — so a round of one kind given no tree joins one already running at the same :seq and the same reading, rather than being refused as other work."
  {:evidence "round" :owner nido-review :reads [nido-review claiming canvas.tasks.nido-review/join-or-refuse!] :kind "guarantee" :source "judged"})
