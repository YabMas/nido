(ns canvas.tasks.nido-verify
  "Self-spec: `tasks.nido-verify` — `bb nido:verify`, the full verification of one commit of nido's
   main: the verb a release and the nightly scheduled job both call, and the only one that writes a
   verdict.

   Landings run a selected part of the suite; this is where the whole of it runs on purpose. It
   runs in a checkout of its own at the commit, never a live worktree, so what it judges is exactly
   the commit and nothing a session holds."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.platform.clutch :as clutch]
            [canvas.platform.jj :as jj]
            [canvas.platform.project :as project]
            [canvas.platform.test-slot :as test-slot]
            [canvas.platform.verdict :as verdict]
            [fukan.common.typing.malli]))

(Module nido-verify
  "`bb nido:verify [:rev <commit>]`: verify a commit of origin's main and record its verdict.

   HIDES the workspace the verification runs in (a jj workspace of the nido project's registered
   checkout, at the commit, in a temporary directory of its own, which the run tries to forget and
   remove and a later run tries again where it could not), the order of its steps, how it reads which tests failed (the suite report
   `bb nido:test :report` writes), and how it bisects."
  (Operation verify
    "Fetch origin in the nido project's registered checkout; resolve :rev (main@origin when not
     given) to a full commit id, refusing — exit 2, recording nothing — one that is not an ancestor
     of main@origin. Holding the machine's test slot for the whole verification, make a jj
     workspace of its own at that commit, run `bb nido:test :suite :own` there under that hold, with
     a suite report, then `bb nido:design:check` there, and record the commit's Verdict. When it is
     red and the suite named failing tests, read the newest ancestor of the commit holding a green
     verdict and, for each failing test's namespace, bisect the commits after that green commit up
     to the verified one, running only that namespace at each, in a workspace of its own, and record
     against each failing test the first commit it fails at — or why it was not bisected: no
     green ancestor is recorded, or a bisection run could not say whether the test fails. Print the verdict, and exit 0 for green, 1 for red, 2 for
     undecided."
    {:signature [:=> [:catn [:args [:* :any]]] :any]
     :delegates [jj/fetch-origin! jj/jj! project/get-project test-slot/with-slot test-slot/hold-env
                 verdict/record! verdict/verdict-of clutch/child-env]}))
