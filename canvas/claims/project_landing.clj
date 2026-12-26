(ns canvas.claims.project-landing
  "The claims the project-landing design commits nido to: each project declares how it lands, one
   Land gate grants the landing for every project, and a granted seat lands only through the one
   verb that runs the declared procedure.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.coordinator.lane.landing :refer [land! names-pr?]]
            [canvas.coordinator.reading.card]
            [canvas.coordinator.work :refer [coordinator-work core-resolve! person-says!]]
            [canvas.core.api :refer [core-api]]
            [canvas.core.domain :refer [core-domain]]
            [canvas.platform.project :refer [platform-project landing]]
            [canvas.tasks.nido-workstream :refer [blocker-answer* pr-land* tell*]]))

(Claim landing-declared-per-project
  "landing answers the procedure a project's registry entry declares under :landing — :pr-auto, :pr-squash or :push-main — and :pr-auto for an entry that declares none; any other value it answers as {:error :undeclared-landing :value v}, never as the default."
  {:evidence "test" :owner landing :reads [landing] :kind "guarantee" :source "judged"})

(Claim landing-declared-per-project-claude-md-states-it
  "CLAUDE.md's landing section states the three :landing values and the default."
  {:evidence "test" :owner platform-project :reads [landing platform-project] :kind "guarantee" :source "judged"})

(Claim one-place-chooses-the-procedure
  "land! chooses the landing procedure by the landing the workstream's recipe is bound to alone: :pr-auto puts the PR on auto-merge or its merge queue, or squash-merges it now where its repository has neither but allows a squash merge, :pr-squash squash-merges it after marking a draft ready, :push-main puts the change in the core's landing queue."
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
  "The gate's own Land control — the one a :landing card offers — is offered only while the workstream's activity names :landing [landing-is-a-card-not-a-question], at position :release-candidate, or at a refused landing no Land of the person's is held for and whose implementation review passed, never at :published, whose review has not passed, and never at :slice-cleared, whose slice lands by its drain. It sends the person's grant of :merge as one keyed core command through core-api [person-acts-by-command]; at a refused landing it first appends one ledger entry, a :landing :renewed that renews it, as Try again does, and it appends no other. It lands nothing itself and enqueues no :ship envelope, so a click on it writes no :ship-submitted and creates no merge run. No question offers a Land beside it [answering-never-grants-the-landing]."
  {:evidence "round" :owner coordinator-work :reads [coordinator-work core-resolve!] :kind "guarantee" :source "judged"})

(Claim answering-never-grants-the-landing
  "Answering a question on a gate gives no :merge grant, whatever :grants the option chosen carries: core-resolve! resolving an option, several answers or a reply sends the core no :give-grant of :merge. The gate's Land controls are where a gate grants a landing [land-gate-grants-never-ships]."
  {:evidence "test" :owner core-resolve! :reads [core-resolve!] :kind "guarantee" :source "judged"})

(Claim answering-never-grants-the-landing-offered
  "gate-actions offers a question's options as answers, none of them labelled Land, whatever :grants an option carries."
  {:evidence "test" :owner canvas.coordinator.reading.card/gate-actions :reads [canvas.coordinator.reading.card/gate-actions] :kind "guarantee" :source "judged"})

(Claim answering-never-grants-the-landing-blocker-answer
  "blocker-answer* refuses a :grants that names :merge, saying the landing is given with the Land button, and then records no answer and sends the core nothing."
  {:evidence "test" :owner blocker-answer* :reads [blocker-answer*] :kind "guarantee" :source "judged"})

(Claim words-never-grant-the-landing
  "tell*, which passes on what the person said in a chat, refuses a :grants that names :merge, saying the landing is given with the Land button, and then passes nothing on."
  {:evidence "test" :owner tell* :reads [tell*] :kind "guarantee" :source "judged"})

(Claim landing-granted-in-two-places
  "coordinator-work sends the core a :give-grant of :merge in two places only. One is core-resolve!'s Land, the person's press of the button, given only once the implementation review passed [land-gate-grants-never-ships]. The other is the grant lane-drain asks for to land a drain's slice, given by the person's Land slice or by nido on a drain the person made autonomous, only over a slice lane-pipeline's slice-held admits. So neither is given while anything on the workstream has not settled: its review, its QA, a finding, a question. person-says! gives every other grant it is handed and never :merge, which it answers among :refused."
  {:evidence "test" :owner coordinator-work :reads [coordinator-work core-resolve! person-says!] :kind "guarantee" :source "judged"})
