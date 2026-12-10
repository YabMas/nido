(ns canvas.claims.judged-tree
  "The claims the judged-tree design (workstream ws-20261130-f84a87) commits nido to: a record
   round reads the tree its record says it describes, and a declaration a design run amends is
   what the next run reads.

   Each Claim's name is the claim's id, its docstring the statement, and its :about the elements
   it is about — the three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.record.fork :refer [fork!]]
            [canvas.coordinator.report :refer [coordinator-report]]
            [canvas.review.record :refer [review-record]]
            [canvas.review.tree :refer [reading review-tree surveyed-at with-reading!]]
            [canvas.tasks.nido-review :refer [baseline-cmd* design-cmd*]]
            [canvas.tasks.nido-ticket :refer [append-cmd]]
            [canvas.tasks.nido-workstream :refer [entry-add*]]))

(Claim baseline-names-its-tree
  "Every baseline entry-add* or the ticket append verb appends carries :surveyed-at, a commit id: the one its author wrote, else surveyed-at of the directory the verb ran in when that directory lies inside the worktree of one of the workstream's sessions; where neither names one, the verb refuses the append. Every baseline derived from another — fork!'s derived baseline, and the appends that stamp :amended-by (the baseline round's own and nido:review:amend:append) — is appended with its :surveyed-at removed, so its ledger entry carries none, whatever its source held. A baseline names the :surveyed-at it carries or, carrying none, the one the baseline its :supersedes cites names."
  {:about [coordinator-report entry-add* append-cmd surveyed-at review-record fork!] :evidence "round" :reads [coordinator-report entry-add* append-cmd surveyed-at review-record fork!] :kind "guarantee" :source "judged"})

(Claim baseline-round-reads-its-survey
  "Given no :code-cwd, every judge and amender a baseline round launches over a baseline naming :surveyed-at reads a tree whose content is that commit's, reading the worktree in place only when its @ holds that commit's tree. Over a baseline naming none it reads the fork point of the worktree's @ with main, and before it launches anything it prints a warning that the record names no surveyed revision, so it is judged at main's fork point."
  {:about [review-tree reading baseline-cmd*] :evidence "round" :reads [review-tree reading baseline-cmd*] :kind "guarantee" :source "judged"})

(Claim design-round-reads-its-baselines-tree
  "Given no :code-cwd, every judge and amender a design round launches reads the tree of the :surveyed-at its cited baseline names (the fork point when it names none) with the worktree's spec dirs in place of that tree's. The round reads the worktree in place when @ differs from that tree only inside those dirs."
  {:about [review-tree reading design-cmd*] :evidence "round" :reads [review-tree reading design-cmd*] :kind "guarantee" :source "judged"})

(Claim unproducible-tree-refuses
  "Given no :code-cwd, a round launches no judge when its record names a revision with-reading! cannot produce, or when reading answers a refusal because its record names none and jj can read no fork point of the worktree's @ with main: it ends before its first round naming what it could not read and jj's refusal, and never reads another tree in its place. A plain-git checkout, where jj can do neither, is refused the same way, and its refusal says jj cannot produce the tree and that the operator should pass :code-cwd."
  {:about [reading with-reading! baseline-cmd* design-cmd*] :evidence "round" :reads [reading with-reading! baseline-cmd* design-cmd*] :kind "guarantee" :source "judged"})

(Claim kept-declaration-reaches-the-worktree
  "When a design run reads a produced tree and appends an amendment, every spec-dir path the amender wrote and the round kept is written to the session worktree before the round ends, so the next run's overlay carries it."
  {:about [review-record review-tree] :evidence "round" :reads [review-record review-tree] :kind "guarantee" :source "judged"})

(Claim moved-declaration-not-overwritten
  "A kept spec-dir path the session worktree no longer holds as the run laid it over, or as the run last wrote it there, is not overwritten: the round appends no amendment, puts the amender's writes back, and stops with a status naming those paths."
  {:about [review-record] :evidence "round" :owner review-record :reads [review-record] :kind "guarantee" :source "judged"})
