(ns canvas.session.commit-gate
  "Self-spec: `nido.session.commit-gate` — the project's commit convention, held in a session."
  (:require [fukan.common.vocab.code.module :refer [Module]]
            [fukan.common.vocab.code.operation :refer [Operation]]
            [canvas.platform.clutch :as clutch]
            [canvas.session.support :refer [jobs]]
            [canvas.vocab.claim :refer [Claim]]
            [fukan.common.typing.malli]))

(Module session-commit-gate
  "Hold a session's agent to its project's own commit-message convention, by borrowing the
   project's git `commit-msg` hook rather than re-encoding its rule.

   It exists because a session worktree is a jj workspace and jj runs none of the source
   repository's git hooks, so a convention a project enforces only there is unenforced in every
   session. It hides how a shell command is read for what it would publish — the push's range,
   the PR's title — and for the acts another gate refuses on its own terms, and how the hook is found behind a jj workspace.

   FAILING OPEN IS THE CONTRACT. Anything it cannot read or run lets the command through: it is
   installed in every session of every project, and one that blocked what it could not reason
   about would be worse than none."
  (Operation publications
    "What a Bash command would publish: each `jj git push` with its targets, each titled `gh pr
     create`/`edit` with its title, the directory each runs in — and each publication the gate
     cannot read, named as such: a part decided by a substitution, a directory a `cd` left
     unknown, one run through a wrapper or a shell, a PR created with no title, a push or PR
     write made around jj. What it recognises is one list of publication verbs, which the
     installed hook's prefilter is read off too."
    {:signature [:=> [:catn [:command :string] [:cwd :string]] [:vector :map]]})
  (Operation acts
    "What a Bash command would do that a caller refuses on its own terms, beside what it would
     publish: each `gh pr` verb by name, each `gh api` write that may merge a pull request, marked when it may
     only because a word of it cannot be read, and
     each nido task it runs by name — and, as publications does, each part it cannot read, named as
     such. A push is none. What it reads is one list, which the installed hook's prefilter is read
     off too, over the text with its quotes and backslashes removed as the parse removes them."
    {:signature [:=> [:catn [:command :string] [:cwd :string]] [:vector :map]]
     :delegates [publications]})
  (Operation checks
    "What a Bash command would publish that the project's hook should judge: each `jj git push`
     with its targets, each titled `gh pr create`/`edit` with its title, and the directory each
     runs in. A part decided by a substitution contributes nothing."
    {:signature [:=> [:catn [:command :string] [:cwd :string]] [:vector :map]]
     :delegates [publications]})
  (Operation push-range
    "The described commits a `jj git push` would publish: reachable from a ref jj reports it would
     add or move when the same arguments are run with --dry-run, and from no remote ref. Nil when
     jj cannot answer."
    {:signature [:=> [:catn [:dir :string] [:args [:vector :string]]] [:maybe [:vector :map]]]})
  (Operation commit-msg-hook
    "The executable `commit-msg` hook of the git repository behind a directory — through `jj git
     root` for a jj workspace, where the repository's own configuration puts it — or nil."
    {:signature [:=> [:catn [:dir :string]] [:maybe :string]]})
  (Operation judgement
    "What the gate says of a Claude Code `PreToolUse` input: blocked, with a reason naming what was
     rejected and carrying the hook's own output; let through unjudged, with a note saying why the
     project's hook could not judge it; or nil."
    {:signature [:=> [:catn [:hook-input :map]]
                 [:maybe [:map [:blocked {:optional true} :string] [:unheld {:optional true} :string]]]]
     :delegates [checks push-range]})
  (Operation verdict
    "Why a Claude Code `PreToolUse` input must not run, or nil to let it."
    {:signature [:=> [:catn [:hook-input :map]] [:maybe :string]]
     :delegates [judgement]})
  (Operation job-refusal
    "Why a Claude Code `PreToolUse` input must not run, or nil: in a session of a project, it runs
     itself a command that project has nido run as a job with memory of its own. It names the verb
     that runs it, and fails open."
    {:signature [:=> [:catn [:hook-input :map] [:project-of [:=> [:cat :string] [:maybe :string]]]] [:maybe :string]]
     :delegates [jobs]})
  (Claim a-hook-that-cannot-judge-is-named
    "Where the repository behind a command's directory configures a hooks directory that is not there, or holds a commit-msg hook that cannot be read, run, or brought to an answer, the gate, unless the hook rejects another message of the same command, lets the command through and says to the person and the agent that it was not checked, and why; where git or jj gave no answer to whether there is such a hook, it refuses the command and says why."
    {:evidence "test" :reads [session-commit-gate judgement] :kind "guarantee" :source "judged"})
  (Claim the-projects-hook-runs-where-the-agents-commands-do
    "The gate runs the project's hook in the container the agent's own commands run in, and in none that holds the clutch's credentials."
    {:evidence "test" :reads [session-commit-gate judgement] :kind "guarantee" :source "judged"})
  (Operation with-gate
    "A Claude settings map with the gate added as a `PreToolUse` hook on Bash; every hook it
     already declares stays. The hook starts the gate on each Bash call the publication verbs, or
     the verbs acts reads, could name, its command prefixed with shell-env of the child-env of the
     clutch the writing process acts for, so the gate acts for that clutch whatever NIDO_HOME the
     agent inherited."
    {:signature [:=> [:catn [:settings :map]] :map]
     :delegates [clutch/child-env clutch/shell-env jobs]})
  (Operation settings-json
    "The gate alone as a settings document, for `--settings` on a launch that loads no
     session's local settings: every run the core starts."
    {:signature [:=> [:catn] :string]
     :delegates [with-gate]}))
