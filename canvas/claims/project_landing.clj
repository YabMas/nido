(ns canvas.claims.project-landing
  "The claims the project-landing design commits nido to: each project declares how it lands, one
   Land gate grants the landing for every project, and a granted seat lands only through the one
   verb that runs the declared procedure.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.lane.landing :refer [land! names-pr?]]
            [canvas.coordinator.work :refer [coordinator-work core-resolve!]]
            [canvas.core.api :refer [core-api]]
            [canvas.core.domain :refer [core-domain]]
            [canvas.platform.project :refer [platform-project landing]]
            [canvas.tasks.nido-workstream :refer [pr-land*]]))

(Claim landing-declared-per-project
  "landing answers the procedure a project's registry entry declares under :landing — :pr-auto, :pr-squash or :push-main — and :pr-auto for an entry that declares none; any other value it answers as {:error :undeclared-landing :value v}, never as the default."
  {:evidence "test" :owner landing :reads [landing] :kind "guarantee" :source "judged"})

(Claim landing-declared-per-project-claude-md-states-it
  "CLAUDE.md's landing section states the three :landing values and the default."
  {:evidence "test" :owner platform-project :reads [landing platform-project] :kind "guarantee" :source "judged"})

(Claim one-place-chooses-the-procedure
  "land! chooses the landing procedure by the project's landing alone — :pr-auto puts the PR on auto-merge or its merge queue, or squash-merges it now where its repository has neither but allows a squash merge, :pr-squash squash-merges it after marking a draft ready, :push-main runs bb nido:land in the workstream's worktree — and names-pr? tells a caller only whether that landing names a PR."
  {:evidence "test" :owner canvas.coordinator.lane.landing/lane-landing :reads [land! names-pr?] :kind "guarantee" :source "judged"})

(Claim one-place-chooses-the-procedure-pr-land
  "pr-land* lands only through lane-landing's land!, after the own-PR check where names-pr? answers true."
  {:evidence "test" :owner pr-land* :reads [pr-land*] :kind "guarantee" :source "judged"})

(Claim pr-land-holds-the-finished-commit
  "Before a landing that names a PR writes anything, pr-land* reads the finished commit of the session's working copy, a jj workspace or a git worktree, and hands it to the landing as the commit the PR must hold; a finished commit that cannot be read, or several side by side, lands no PR, and a working copy holding none beyond origin's main hands none."
  {:evidence "test" :owner pr-land* :reads [pr-land*] :kind "guarantee" :source "judged"})

(Claim a-pr-lacking-the-commit-named-lands-nothing
  "Handed a commit the PR must hold, land! refuses a PR whose head does not contain it, and one it cannot tell of, before it asks GitHub to change anything; handed none, it checks none."
  {:evidence "test" :owner land! :reads [land!] :kind "guarantee" :source "judged"})

(Claim land-gate-grants-never-ships
  "The gate's own Land control — the one a :landing card offers, apart from any ask — is offered only while the workstream's activity names :landing [landing-is-a-card-not-a-question], at position :release-candidate or :published, or at a refused landing no Land of the person's is held for, and never at :slice-cleared, whose slice lands by its drain. It sends the person's grant of :merge as one keyed core command through core-api [person-acts-by-command]; at a refused landing it first appends one ledger entry, a :landing :renewed that renews it, as Try again does, and it appends no other. It lands nothing itself and enqueues no :ship envelope, so a click on it writes no :ship-submitted and creates no merge run. An open ask's Land is that ask's option, not this control [land-answers-the-escalation]."
  {:evidence "round" :owner coordinator-work :reads [coordinator-work core-resolve!] :kind "guarantee" :source "judged"})

(Claim land-answers-the-escalation
  "On a workstream whose core state holds an open unit, an open operator ask that asks one question offers its option carrying :grants [:merge] as a Land action of the ask's own, labelled Land whatever the project and apart from the gate's own Land control [land-gate-grants-never-ships], and choosing it answers that ask by that option in one core command, so the one click grants the landing and answers the ask; an ask that asks several questions offers no Land and is answered whole by one core command carrying the grants of the options picked."
  {:evidence "round" :owner coordinator-work :reads [canvas.coordinator.work/gate-actions core-resolve!] :kind "guarantee" :source "judged"})
