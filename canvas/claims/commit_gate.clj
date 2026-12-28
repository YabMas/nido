(ns canvas.claims.commit-gate
  "The claims the commit-gate design commits nido to, declared where they live on.

   Each Claim's name is the claim's id, its docstring the statement, and its :reads the elements
   it is about — the same three the design record states, which the landing check compares."
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.session.commit-gate :refer [session-commit-gate verdict checks push-range commit-msg-hook
                                                with-gate settings-json job-refusal]]
            [canvas.session.briefing :refer [session-launcher session-briefing read-project-briefing]]
            [canvas.tasks.nido-commit-gate :refer [refusal]]
            [canvas.tasks.nido-work :refer [nido-work]]
            [canvas.coordinator.agent :refer [launch!]]
            [canvas.core.executor-claude :refer [executor-claude]]
            [canvas.core.release :refer [core-release]]
            [canvas.review.implementation]))

(Claim rejected-push-is-blocked
  "For a `jj git push` the gate runs the project's executable commit-msg hook over every described commit the push would publish — as jj reports it for the same arguments with --dry-run: reachable from a ref it would add or move and from no remote ref, whatever selected those refs — and a non-zero exit blocks the command with a reason carrying the hook's own output."
  {:evidence "test" :owner session-commit-gate :reads [verdict push-range commit-msg-hook] :kind "guarantee" :source "judged"})

(Claim hook-found-in-either-worktree
  "The hook the gate runs is the executable commit-msg hook git would run for the repository behind the command's directory — the repository `jj git root` names in a jj workspace, the worktree's own repository in a plain-git worktree — a relative core.hooksPath read from the top of the working tree the command runs in, and none that a setting made for one command names."
  {:evidence "round" :owner commit-msg-hook :reads [commit-msg-hook] :kind "guarantee" :source "judged"})

(Claim rule-is-borrowed
  "The gate holds no commit convention of its own: whether a message passes is exactly the project's hook's exit status."
  {:evidence "round" :owner session-commit-gate :reads [session-commit-gate] :kind "guarantee" :source "judged"})

(Claim no-hook-no-change
  "Where git and jj answer that the repository behind the command's directory has no executable commit-msg hook, the gate lets every command through. That is not known while either gives no answer: what [gate-fails-open] then refuses is a push or a PR title, in a project without a hook too."
  {:evidence "test" :owner session-commit-gate :reads [commit-msg-hook verdict] :kind "guarantee" :source "judged"})

(Claim gate-fails-open
  "As a check of commit messages the gate fails open, but for one question: a part of a command it cannot read (a substitution, an unknown directory), a hook that cannot answer within its timeout, a jj that cannot say within it what a push would publish, and any throw each let the command through. The one question is whether the project has a commit-msg hook. Where git or jj gives no answer to it, since it cannot be started, runs out of time or fails with anything but word that there is none, a push or a PR title the gate would judge is refused, naming why, and is judged anew when the command is run again."
  {:evidence "round" :owner session-commit-gate :reads [verdict checks] :kind "guarantee" :source "judged"})

(Claim unanswered-gate-admits-no-persons-act
  "In a turn the core runs, a person's act runs only on an answer that admits it: refusal answers within a bound well short of the one the host puts on the hook, past which the host would let the command run, and refuses the act when the core has not said by then what is granted."
  {:evidence "test" :owner refusal :reads [refusal] :kind "guarantee" :source "judged"})

(Claim a-turn-writes-its-own-goal
  "In a unit's or the conductor's turn, refusal admits nido:workstream:entry:add of an :intent that names the turn's own workstream, with no grant and without asking the core. One naming another workstream or none, one whose kind, workstream or project the gate cannot read, and an :intent through any other generic append are refused, whatever is granted."
  {:evidence "test" :owner refusal :reads [refusal] :kind "guarantee" :source "judged"})

(Claim a-drains-claim-is-approved-by-the-persons-answer
  "In a turn the core runs, whatever is granted, `nido drain:claim`, `bb nido:drain:claim` or `bb --config <path> nido:drain:claim` with its options, written out as a command of its own, is refused by refusal, but for this one case: the turn is the conductor's of the drain that :project and :drain name, :design is the claim that waits on the person there, and an ask the person answered on that drain has as its whole answer, or as the choice of one of its questions, `Approve claim #<that claim's seq>`. A command of its own is as [raw-merge-never-granted] has it. An act written any other way is outside this promise: the gate stops an agent's slip, it is no wall against one that hides an act."
  {:evidence "test" :owner refusal :reads [refusal] :kind "guarantee" :source "judged"})

(Claim a-background-run-lands-nothing
  "In a background run's turn, which no person's Land can reach, refusal refuses every landing it reads in the command: nido:workstream:pr:land, nido:land, nido:ship and a gh merge."
  {:evidence "test" :owner refusal :reads [refusal] :kind "guarantee" :source "judged"})

(Claim a-written-start-of-a-review-apply-is-refused
  "In a turn the core runs, whatever is granted, starting the run that writes a review-queue plan to the project's tickets, written out as a command of its own in one of these forms, is refused by refusal: `nido trigger:fire` or `nido trigger:held:fire`, or `nido:trigger:fire` or `nido:trigger:held:fire` run by `bb` or by `bb --config <path>`, with review-queue-apply written out as the trigger. A trigger that stands in a variable is outside this promise. A command of its own is as [raw-merge-never-granted] has it. An act written any other way is outside this promise: the gate stops an agent's slip, it is no wall against one that hides an act."
  {:evidence "test" :owner refusal :reads [refusal] :kind "guarantee" :source "judged"})

(Claim gate-that-cannot-run-blocks-a-core-turn
  "The installed hook blocks the command it was started for when the gate itself could not run in a turn the core runs; in a person's session it lets the command through."
  {:evidence "test" :owner with-gate :reads [with-gate] :kind "guarantee" :source "judged"})

(Claim titles-judged-like-commits
  "A `gh pr create` or `gh pr edit` with a literal title is judged by the same hook as a commit description — the one git itself would run there, a relative core.hooksPath read from the top of the working tree — whatever the project's merge strategy."
  {:evidence "test" :owner session-commit-gate :reads [checks verdict] :kind "guarantee" :source "judged"})

(Claim gate-reaches-every-claude-launch
  "Every claude a person starts in a nido session carries the gate: the launch baseline written into a session home or worktree holds it in that directory's settings.local.json, from which a claude started there loads it. A claude the core starts loads no such file: its turns carry the gate by [core-serves-only-with-the-gate] and [runs-carry-the-hooks-given], the review's fixer by [fixer-is-gated]. A codex a person starts in a session carries no gate."
  {:evidence "round" :owner session-launcher :reads [canvas.session.briefing/ensure-worktree-baseline! canvas.session.briefing/write-artifacts!] :kind "guarantee" :source "judged"})

(Claim core-serves-only-with-the-gate
  "The core reads the commit gate's hooks from nido's own verb once at its start and gives them to the executor its runs are launched with; a core that cannot read them does not serve, and logs that as why."
  {:evidence "test" :owner core-release :reads [canvas.core.release/run! canvas.core.release/commit-gate-hooks] :kind "guarantee" :source "judged"})

(Claim runs-carry-the-hooks-given
  "Every claude run, resumed or not, is launched with the hooks its executor was given in the settings written for that run, and a one-shot call with an open shell with the hooks its caller gave it."
  {:evidence "test" :owner executor-claude :reads [canvas.core.executor-claude/executor canvas.core.executor-claude/call-argv] :kind "guarantee" :source "judged"})

(Claim fixer-is-gated
  "The review's fixer, whose shell is open, is launched with the commit gate."
  {:evidence "test" :owner canvas.review.implementation/fix! :reads [canvas.review.implementation/fix!] :kind "guarantee" :source "judged"})

(Claim briefing-defers-subject-form
  "The description doctrine in every briefing defers the subject's form to the project's convention, giving its own form only for a project that states none; brian's project briefing names docs/guidelines/commits.md."
  {:evidence "round" :owner session-launcher :reads [session-briefing read-project-briefing] :kind "guarantee" :source "judged"})

(Claim a-job-command-is-not-run-directly
  "In a session of a project, a Bash command that spells out a project-command that project declares a :memory for, whose :cmd is plain words, is refused by job-refusal, naming the `nido:run` that runs it in its place, and the installed hook, which knows the commands declared when it was written (a core reads its hooks as it starts, a session as it comes up), starts the gate for it. Spelled out means its words as written, with whatever arguments after them: as a command of its own, after `cd <dir> &&`, behind variable assignments, `time`, `nice` or `timeout`, or as the line of a `bash -c`. Any other form is outside this promise, as is one a script file runs, a session whose worktree is a link to the project's own checkout, and an agent whose host runs no such hook: the gate stops an agent's slip, it is no wall. `grep`, `echo`, `cat` with a heredoc, and `nido:run` itself are not refused for naming it."
  {:evidence "test" :owner session-commit-gate :reads [job-refusal with-gate] :kind "guarantee" :source "judged"})
