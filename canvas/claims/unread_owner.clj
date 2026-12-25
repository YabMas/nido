(ns canvas.claims.unread-owner
  "The claims that a verb which acts on the workstream its directory belongs to never takes one it
   could not read for none, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.tasks.nido-design :as nido-design]
            [canvas.tasks.nido-envision :as nido-envision]
            [canvas.tasks.nido-owed :as nido-owed]))

(Claim a-review-job-is-not-skipped-for-an-unread-owner
  "Run in no Job, as-review-job runs a review verb in its own process only where the core answers that no workstream owns the directory. When which one does cannot be read, it neither runs the verb nor opens a Job: it exits 1, saying why it could not be read and to run it again once the core answers."
  {:evidence "test" :owner nido-envision/as-review-job :reads [nido-envision/as-review-job] :kind "guarantee" :source "judged"})

(Claim a-review-knows-whose-change-it-reviews
  "review-cmd starts no review when which workstream owns the worktree cannot be read, since its :review would be recorded nowhere: it exits 1, saying why it could not be read and to run it again once the core answers. A worktree the core answers that no workstream owns is reviewed, and its review recorded on none."
  {:evidence "test" :owner nido-envision/review-cmd :reads [nido-envision/review-cmd] :kind "guarantee" :source "judged"})

(Claim an-acceptance-goes-to-the-project-only-where-no-workstream-owns-it
  "accept-cmd records an acceptance on the project only where the core answers that no workstream owns the directory. When which one does cannot be read, it records nothing and exits 1, saying why it could not be read and to run it again once the core answers."
  {:evidence "test" :owner nido-envision/accept-cmd :reads [nido-envision/accept-cmd] :kind "guarantee" :source "judged"})

(Claim a-retrace-passes-over-no-ledger-it-could-not-name
  "When the change moved a claim and which workstream owns the directory cannot be read, retrace carries no record and answers 2, saying why it could not be read and to run it again once the core answers: that workstream's own ledger would otherwise be passed over in silence."
  {:evidence "test" :owner nido-design/retrace :reads [nido-design/retrace] :kind "guarantee" :source "judged"})

(Claim an-unread-owner-is-not-nothing-owed
  "Asked of a directory, owed-cmd* says that no workstream is there only where the core answers so. When which one owns the directory cannot be read, it prints on stderr why, and to run it again once the core answers, prints nothing on stdout and answers :unread, on which owed-cmd exits 1; whatever it does read, owed-cmd exits 0."
  {:evidence "test" :owner nido-owed/nido-owed :reads [nido-owed/nido-owed] :kind "guarantee" :source "judged"})
