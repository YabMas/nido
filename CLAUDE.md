# Nido

Agent orchestrator and harness for managing development sessions across projects and providers. Nido owns the workflow shell — session lifecycle, per-session services, and a session home you can `cd` into and launch whatever agent you like (claude, codex, …). Per-project domain knowledge (lane routing, REPL discipline, Datastar/statechart contracts, …) is borrowed from the target project on demand rather than re-stated here.

Built as a standalone Babashka project. CLI entry points are defined in `bb.edn` as tasks.

## Working model

Nido is the harness; the active project (e.g. brian) is the workspace. Each running session has a **session home** at `~/.nido/sessions/<project>/<session>/` containing:

- `CLAUDE.md` / `AGENTS.md` — short briefing with the worktree path and live service ports.
- `.mcp.json` — postgres MCP wired to the per-session DB.
- `worktree/` — symlink to the code (`~/Code/<project>-worktrees/<session>/`).
- `.claude/` — symlink to `worktree/.claude/` so project-local skills/agents/commands resolve from the session home.

`bb nido:session:up` brings the session up. To pick a session interactively, use the TUI (`bb nido:tui`) and press enter to land in the session-home. From there, run `claude`, `codex`, or any other agent — they pick up the briefing and MCP config from cwd, and `cd worktree` reaches the code.

How "land in the session" works depends on the terminal:

- **Warp** — enter opens a **new tab in the current window** at the session-home (`<kbd>w</kbd>` targets the worktree instead) and **leaves the TUI running**, so you orchestrate from one persistent nido tab and spin off a tab per session. Warp's URI scheme (`warp://action/new_tab?path=…`) can't run a command or set a title, so the tab lands at a bare shell; name it with the precmd hook below.
- **Every other terminal** — enter falls back to the `cd`-handoff: the TUI writes `~/.nido/.last-cd`, quits, and a tiny shell function `cd`s the parent shell there (bb is a child process and can't change its parent's cwd itself).

### A session is plain until you activate the recipe

A session a person starts is a plain agent session: no conductor, no seat instruction, nothing
owed — `nido owed` says "not activated". When the work has reached the point where nido's recipe
(intent → design → implementation → review) should take over, run
`/nido-pipeline` in the session's chat, `nido activate` from inside the session, or press
<kbd>A</kbd> on the TUI board. It appends an
`:activated` entry to the ledger, once, opens the workstream's unit in the core with that session
as its own, and prints the instruction for the session's agent: write the owed records from what
the session already understands, which converging the design then checks. From then on the
workstream's conductor in the core directs it. A trigger's fire opens its unit in the core
directly.

Both review verbs read the fabric. `bb nido:review:design` converges the Design stage;
`bb nido:review:loop` is the implementation review: it judges every design claim the change put at
stake (its code or its text moved since it left main), lets a lens look for defects — each must
name the claim it breaks or the claim the design is missing — has a fixer repair what the judge
finds broken, and names what the workstream's agent or the person owes. Judgements are recorded in
the project's fabric ledger, traced at what they read, so `bb nido:land:check` reads them back. It
asks a judge only of claims that passed on the tree being landed and that a finding alone now holds
back — a finding names a claim and no code, so another branch's review can raise one against it. Every judge launch runs under a wall clock (`:budget`, 30m by default), and a
review verb run from a workstream runs as a Job under `:wall-clock` (2h by default).

The fabric's **laws** — every law of a structure fukan's fabric tier declares, over the model a
reading holds (design, code, ledger, facts) — come back with every reading as `:laws`. They are a
reading, never a refusal: both review verbs print a "fabric laws" section (each law the change
breaks that main's base reading did not, main's in one line, and any it could not decide),
`bb nido:land:check` prints a `land:check note · …` for each law the change breaks, and a drain's
census keeps them (`:laws`) — for a design nido holds, the only law check there is. None moves an
exit code or routes anything to a judge or a fixer.

### Shell wrapper (TUI launcher + verb dispatch + cd-handoff)

```zsh
nido() {
  local f=~/.nido/.last-cd rc
  rm -f "$f"
  if (( $# == 0 )) || [[ "$1" == tui ]]; then
    (cd ~/Code/nido && command bb nido:tui "${@:2}")
  else
    # Dispatch `nido <verb> [args]` to nido's tasks from the CURRENT cwd,
    # so tasks resolve the session via session-from-cwd. --config points bb
    # at nido's bb.edn regardless of the project's own bb.edn in the worktree.
    command bb --config ~/Code/nido/bb.edn "nido:$1" "${@:2}"
  fi
  rc=$?
  [[ -s "$f" ]] && { cd "$(cat "$f")" && rm -f "$f"; }
  return $rc
}
```

Launch the TUI as `nido` (or `nido tui`) rather than `bb nido:tui`. (In Warp the wrapper is harmless — enter spawns a tab and never writes `.last-cd`, so the trailing `cd` is simply skipped.)

**Both branches are load-bearing, and `rc` with them.** `nido:tui`'s task signature is `[& _args]` — it DISCARDS its arguments — so a wrapper without the verb branch answers `nido session:link:add …` by opening the TUI and adding nothing: no error, no output, just a full-screen app where a one-line command was expected. It went unnoticed for as long as it did because bare `nido` is the overwhelming majority of uses and works either way. And without `rc`, the trailing `[[ -s "$f" ]]` is the function's last statement, so `nido <verb>` returns 1 whenever no cd was handed off — which is every verb but `session:enter`.

`nido <verb> [args]` runs `bb nido:<verb>` from your current directory — so `nido session:status`, `nido session:link:add …`, `nido review:loop …` all work from inside a project worktree, with no `cd` to the session home. `--config` makes `bb` load nido's `bb.edn` even though the worktree carries the project's own; the task then resolves which session you're in via `session-from-cwd`.

To launch an agent with nido's live-session context injected from inside a
session worktree, use `nido work`. It defaults to Claude Code. Use
`nido work :agent codex` for Codex; nido writes a managed
`AGENTS.override.md` into the worktree so Codex sees the active ports, lifecycle
rules, links, and project briefing from its normal instruction-discovery chain.

### Fail-loud `git` in jj-workspace worktrees

Session worktrees are non-colocated jj workspaces nested *inside* the colocated
source repo, so a bare `git` in a worktree finds no local `.git`, walks up, and
silently binds to the **parent source repo** — returning wrong content and
history without erroring (`git show <rev>:file` reads a blob from the wrong
repo). jj is the source of truth in these worktrees. Add this cwd-gated guard to
`~/.zshrc` so bare `git` fails loudly instead of lying; it passes through
untouched in colocated repos, plain-git worktrees, and non-repos.

It also passes through when git's root is nested *inside* the jj root — the
inverse of the worktree shape. There a nearer real `.git` shadows a jj repo in
an ancestor directory (e.g. a stray `jj git init` in `~/Code` above a plain-git
checkout), so git already binds to the right repo; without the exemption every
git call in that checkout was blocked.

```zsh
# Fail loud instead of silently binding to the PARENT source repo when a bare
# `git` runs inside a nido jj-workspace worktree. Block iff git and jj disagree
# on the repo root, unless git's root is nested inside the jj root (a nearer
# real .git — git is already right); passthrough everywhere else.
git() {
  local top jjroot
  top=$(command git rev-parse --show-toplevel 2>/dev/null)
  jjroot=$(command jj root 2>/dev/null)
  if [[ -n "$jjroot" && -n "$top" && "$top" != "$jjroot" && "$top" != "$jjroot"/* ]]; then
    print -u2 "✋ nido: bare git binds to the SOURCE repo here ($top), not this"
    print -u2 "   jj workspace ($jjroot) — it returns wrong content/history. Use jj:"
    print -u2 "   jj st | jj log | jj diff | jj show <rev>"
    print -u2 "   file at a revision:  jj file show -r <rev> <path>   (NOT git show <rev>:<path>)"
    return 1
  fi
  command git "$@"
}
```

The guard reaches agents because Claude Code's Bash tool sources a snapshot of
your zsh environment (the same mechanism that makes `nido()` visible). It never
interferes with jj (which drives its git backend in-process) or nido's own
`git worktree add` for plain-git projects (babashka `execvp` bypasses shell
functions). It activates for claude sessions started *after* you add it (the
shell snapshot is captured at session start) — restart live sessions to pick it
up. Escape hatch for a deliberate raw-git call: `command git …`.

### Tab naming (Warp)

Warp's URI can't title the tab, so a shell hook does it — by the workstream's **board title**, so a tab reads what the board reads. The coordinator's title sweep writes `~/.nido/tab-titles.tsv` (one `<dir>\t<title>` line per session home and live worktree, rewritten only when it changes); the hook re-reads it when its mtime moves and names the tab at **every** prompt by the longest `<dir>` prefixing `$PWD`. A session not on the board yet falls back to `<project>/<session>`.

Re-asserting at every prompt is what keeps the name: anything that retitled the tab meanwhile is put back. Inside a session the hook also exports the two switches that stop the retitling at its source — `WARP_DISABLE_AUTO_TITLE=true` (Warp ignores shell-set titles without it, and otherwise titles the tab by command) and `CLAUDE_CODE_DISABLE_TERMINAL_TITLE=1` (Claude Code otherwise titles the tab by its conversation, for as long as it runs, when no prompt fires). Leaving the session unsets both. Add to `~/.zshrc`:

```zsh
# Name a terminal tab in a nido session by its workstream's board title — the
# coordinator writes ~/.nido/tab-titles.tsv (`<dir>\t<title>`), and the longest
# <dir> prefixing $PWD wins. Re-asserted at every prompt, so a title anything else
# set (Warp's auto-title, a CLI) is put back. Inside a session it also switches off
# the two things that retitle tabs: Warp's auto-title and Claude Code's own.
autoload -Uz add-zsh-hook
zmodload -F zsh/stat b:zstat
typeset -gA _nido_titles
typeset -g _nido_titles_mtime= _nido_tab_owned=
_nido_tab_title() {
  local f=$HOME/.nido/tab-titles.tsv m dir title best=
  if [[ -r $f ]]; then
    zstat -A m +mtime -- $f 2>/dev/null
    if [[ $m != $_nido_titles_mtime ]]; then
      _nido_titles=()
      while IFS=$'\t' read -r dir title; do _nido_titles[$dir]=$title; done < $f
      _nido_titles_mtime=$m
    fi
  fi
  for dir in ${(k)_nido_titles}; do
    [[ $PWD == $dir || $PWD == $dir/* ]] && (( ${#dir} > ${#best} )) && best=$dir
  done
  if [[ -n $best ]]; then
    title=$_nido_titles[$best]
  elif [[ $PWD == $HOME/.nido/sessions/* ]]; then
    title=${${PWD#$HOME/.nido/sessions/}%/}   # not on the board yet: <project>/<session>
  else
    # Left the session: hand the tab back to Warp.
    [[ -n $_nido_tab_owned ]] && unset WARP_DISABLE_AUTO_TITLE CLAUDE_CODE_DISABLE_TERMINAL_TITLE
    _nido_tab_owned=
    return
  fi
  export WARP_DISABLE_AUTO_TITLE=true CLAUDE_CODE_DISABLE_TERMINAL_TITLE=1
  _nido_tab_owned=1
  printf '\033]0;%s\007' "$title"
}
add-zsh-hook precmd _nido_tab_title
```

### Notion token in the agent's environment

A project's `bb notion:*` tasks read `NOTION_TOKEN`, and projects load it with
direnv from a gitignored secrets file. **direnv can never deliver it to an
agent.** It hooks interactive shells, and `claude` is launched from the session
home anyway — not from the project checkout — so the repo's `.envrc` never runs
in the shell the agent inherits from. Every `bb notion:*` call from an agent
therefore dies on `NOTION_TOKEN or NOTION_API_TOKEN env var required`, which
reads as *"you have no Notion access"* and stops the agent cold.

nido already holds the token: `bb nido:notion:auth:set` writes it to the macOS
Keychain under service `nido-notion`. Export it from there, once, in the shell
every agent inherits from. Add to `~/.zshrc`:

```zsh
# Publish nido's Notion PAT as NOTION_TOKEN so every project's `bb notion:*`
# task works in an agent session. direnv-loaded secrets never reach an agent
# (interactive-shell hook; and `claude` starts from the session home, not the
# repo), so the token has to be in the environment the agent inherits.
_nido_notion_token=$(security find-generic-password -s nido-notion -w 2>/dev/null)
[[ -n "$_nido_notion_token" ]] && export NOTION_TOKEN="$_nido_notion_token"
unset _nido_notion_token
```

**The non-empty guard is load-bearing.** `(System/getenv "NOTION_TOKEN")`
returning `""` is truthy in Clojure, so an unconditional export with no keychain
entry would shadow the `NOTION_API_TOKEN` fallback and turn a clear
missing-credential error into an opaque 401.

Two limits worth knowing:

- **It reaches sessions started after you add it** — the agent inherits the
  environment of the shell that launched it, so live sessions keep the old one.
  Same for rotating the token: new shells only.
- **It does not reach turns the core runs.** The core runs as a supervised
  service, which does not source `~/.zshrc`. That is fine today because the
  autonomous skills (`/triage-bug`, `/triage-slack`) use the `notion` CLI, which
  carries its own credential — but a turn that shells `bb notion:*` would fail.

The `notion` CLI is unaffected by all of this and stays the path agents should
reach for first; see `docs/reference/notion-access.md`.

Rules of engagement:

- **Edit code in the worktree, not in nido's source tree.** Use absolute paths or `cd worktree/` from the session home.
- **Don't start your own services.** The REPL, app server, and database are managed by nido. Connect to them; don't spin up parallel ones via project-local scripts.
- **Don't edit a target project's main checkout in place.** Work always lands in a session worktree.
- **Trust nido's MCP wiring.** The session home's `.mcp.json` points the postgres MCP at the per-session DB on the session's PG port. Don't reach for the project's static `.mcp.json`.

## Routing domain work

Nido does not redocument target-project routing. When working in a brian session, consult brian's own routing reference:

- `~/Code/brian/docs/reference/agent-delegation.md` — which subagent owns which kind of change
- `~/Code/brian/docs/reference/agent-ownership.md` — handoff rules between lanes
- `~/Code/brian/CLAUDE.md` — brian's full working-model rules (read for reference; auto-load is intentionally suppressed when cwd is nido)

Brian's domain agents and most of its skills are mirrored under `nido/.claude/` via symlink, declared in `nido/.claude/harness.edn`. Run `bb nido:harness:sync` to reconcile after brian ships harness changes — it adds new entries, prunes deletions/exclusions, and leaves any user-overridden file (real, non-symlink) untouched. Currently excluded: `dev`, `push` (brian session/workflow plumbing nido owns).

## How a project lands — `:landing`

Each project declares how its workstreams land, as `:landing` on its entry in
`~/.nido/projects.edn`, and nido dispatches on it in one place
(`nido.coordinator.lane.landing`):

| `:landing` | what landing runs |
|---|---|
| `:pr-auto` (the default, when undeclared) | `gh pr merge --auto`, or the merge queue where the repository refuses auto-merge, or a squash-merge now where the PR's repository has neither (brian's babel PRs) |
| `:pr-squash` | marks a draft ready, then `gh pr merge --squash` now (fukan) |
| `:push-main` | the change is put in the core's landing queue, which prepares, tests and pushes it to main (nido) |

Any other value is refused by name, never read as the default. The dashboard's
**Land** is the same for every project: on an activated workstream it records the
person's `:merge` grant. Where the project lands pull requests, nido then instructs
the seat to land through its one verb, `nido:workstream:pr:land`, which runs the
declared procedure. Where it pushes main, the Land itself queues the change and nobody
is told to land it (see *The landing queue*). Land queues no merge Run. Under the grant the commit gate
admits that verb only — for the workstream's own PR, or with no PR where the
project lands none; a raw `gh pr merge`, `nido:land` and `nido:ship` stay the
person's. A merge Run whose workstream landed by another route is settled on
the next daemon pass.

## Landing work — no pull requests

**Nido's own work lands by integrating with `main` locally and pushing. This
project does not use pull requests on itself.** The harness skills injected into
every session (`/stack`, `/prepare-draft-pr`, `/drive-home`) presume a PR per
layer, because they are written for the *target* projects nido manages. **Where
they and this section disagree, this section wins** — for this repo only.

**Press Land and nido lands it.** The steps below are what that does, and what to do by
hand where the queue cannot. From a session worktree, the whole landing:

```bash
jj git fetch                                  # main moves under you; other sessions land too
jj rebase -s <bottom-change-id> -d main       # replay the arc onto main's tip
jj resolve --list                             # exits 2 with "No conflicts" in the CLEAN case
bb nido:land:check                            # the design stands, and the code still obeys it
bb nido:test                                  # green BEFORE it lands — nothing gates it after
jj bookmark set main -r <top-change-id>       # fast-forward
jj git push -b main
bb nido:land:record                           # close the workstream and record the landing
(cd ~/Code/nido && jj rebase -b @ -d main@origin)  # the services run a release of the ROOT checkout
(cd ~/Code/nido && bb nido:core:upgrade)      # …and read src/ only at startup
```

The check comes before the suite because it is the cheaper refusal: `bb nido:land` runs it before it
queues for the machine's test slot, and `bb nido:test` refuses a full run in a session whose
workstream's design is not cleared to be built (a narrowed run — `:only`, `:namespaces` — is never held).

**A landing leaves the tests that start a real fukan to the nightly suite**, unless its change
touches what they exercise (review, design, the fabric ledger: `fukan-paths` in
`src/tasks/nido_land.clj`). Those test namespaces mark themselves `^:starts-fukan`, and a suite that
runs them runs them all in one shard, so it never has two fukans at once.

**The review comes first, and every landing sees to it.** `bb nido:land`,
`bb nido:workstream:pr:land` whichever way its project lands, and the queue's preparation of a change
whose revision is not fixed yet, first ask whether a review has searched the change as it is; where
none has, `bb nido:review:loop` runs before the landing takes a place in the merge lane, and the
landing stops where that does not end clear. Main moving under a reviewed change keeps its review; an
edit to the change loses it. `bb nido:land` lands the tip it started with, so where its review
repaired the change, or it was edited meanwhile, it stops and is run again. A landing given a `:rev`
runs no review: the check refuses it when none stands.

`bb nido:land` runs those steps, all but the upgrade, as one verb and refuses, naming the way
out, before pushing anything it could not show green — a rebase that conflicts is undone, not left
for you. It lands only from the **mothership** clutch (or the legacy `~/.nido` home on a machine not
yet adopted) and refuses anywhere else — see *Clutches* below. It is what the catalog's Publish runs.
It runs the same two halves as the queue and waits for the same merge lane, so a landing by hand never overlaps a queued one.

#### The landing queue

A Land on a workstream that pushes main puts its change in the core's queue, at the place the Land
was pressed. The core moves it on by itself, with no conductor or unit turn, as Jobs running
`bb nido:land:step`:

1. **Prepared**, outside the merge lane and up to three changes at once: a copy rebased onto main and
   checked. Claims that only main's move left unjudged are judged again here, once, and the check
   asks its judge again about claims a finding alone holds back.
2. **Landed**, one change at a time under the merge lane: tested, the check read again where main or
   a review moved, pushed, and recorded. No judge is asked in the lane: a main that moved so that the
   check no longer clears, or a finding made since the preparation, sends the change back to be prepared, at its own place.

How an attempt ended is one of three outcomes, and only the outcome decides what follows:

- **landed** — main holds the commit; the unit is merged and the `:merge` grant spent.
- **needs work** — a conflict, a refused check, a refuted claim, tests red twice. It is a `:refused`
  entry in the landing's own words, the conductor is woken with it, and the queue goes on with the
  changes behind it. The unit clears it and runs `nido:workstream:pr:land`, which queues it again
  at the place it had.
- **interrupted** — the attempt died, timed out or could not reach something, so nothing was found out
  about the change. It is no refusal: it is tried again after a doubling delay, and after five in a
  row the person is asked.

Withdrawing or sending back takes a change out at any step until its push is admitted, and spends
the grant. The board's row says where a change stands, what is being done with it and why it was
put back. `bb nido:land:figures [:days 7]` prints how landings went beside the figures from before
the queue.

**Upgrade the core onto the landing.** The core daemon and the intake host run the
installed release at `<home>/core/current`, and the dashboard the one its own link
`<home>/core/dashboard` points at — the same release, but after a Surface-only
landing — so a landing they are not upgraded onto changes nothing they do. No landing runs the
upgrade: it leaves one **owed**, and the core pays every landing's at once with
`bb nido:land:upgrade`, when no change is being prepared or landed. Once the oldest has waited 45
minutes it no longer waits for a quiet queue, and goes to the newest landed commit whose data is ready.
That data is what the board is worked out from: a release that works it out differently needs it made
again, so as soon as an upgrade is owed the core has it made beside itself
(`bb nido:land:upgrade :prepare true`, no merge lane, changes land meanwhile). No upgrade goes live
without it. Where it cannot be made, tried once more unless the release's own code is the cause, the
upgrade counts as failed. By hand, `bb nido:core:upgrade` makes it first and is refused without it, as `bb nido:core:update` does
for the commit it goes onto; neither holds the upgrade lock or moves the checkout meanwhile, and where another upgrade moved the services
by then, both refuse and are to be run again;
`:without-data true` upgrades all the same, for the day the running release is the broken one, and the
board is then without rows for some minutes. The upgrade takes the merge lane, so it never overlaps a landing that is testing or pushing. It
rebases the checkout the mothership's projects registry names as the nido project's `:directory`
onto the landing it is for, not always main's newest — a rebase that conflicts is undone — and then runs
`bb nido:core:upgrade` there: a gated restart that installs the
landed commit alone, none of that checkout's own edits, as a core release, points both links at it, keeps it only once it serves,
and otherwise restores the release that ran; the intake host and the dashboard are
restarted once the new release serves, so all three end on one release. Where the services already
run a release that holds that landing, after an update by hand for example, it moves nothing and
counts the landing as paid; where only one of the core and the dashboard is past it, all go onto the
commit that one is on. Where the board's data was deleted before the upgrade began, nothing is moved and
the core has it made again, once; gone a second time, the upgrade failed. One that failed is
not tried again until a newer landing. The restart
ends every turn the core was running: the new release records each one's outcome at
start, and its conductor decides what follows. It prints one `land · core …` line saying
what was upgraded, or why the previous release still serves. It upgrades the
mothership's services alone; any other clutch takes the release when its own
`bb nido:core:upgrade` is run.

**A Surface-only landing moves the dashboard alone instead.** The gate classifies the arc
from the paths it changes, read against the bands `canvas/` declares
(`nido.design.footprint`): when every path is a Surface source file, a test
namespace whose requires reach Surface, or a `canvas/` file whose forms declare
only Modules realized in Surface (and the Kinds they hold) — never a resource, a
fixture or a test helper, since who reads those cannot be told from the ns forms,
and never a canvas file holding a Band, a Claim or anything else — the gate runs exactly the test namespaces whose requires reach `nido.ui.*`, and the
upgrade it leaves owed is the dashboard's alone, due at once, unless a landing that is not
Surface-only is still unpaid beside it. Paying it rebases the root checkout and runs
`bb nido:core:upgrade :only dashboard` there: it installs the landed tree as a new
release, points the dashboard's own link `core/dashboard` at it and restarts the
dashboard alone. The core and the intake host keep running, with their pids, on
`core/current`, and no core upgrade runs. The dashboard keeps the new release only
once it serves; otherwise its link goes back to the release it ran and it is
restarted there, and the upgrade says the dashboard was not moved. It
prints `land · dashboard moved onto <commit> · core not upgraded`. The core's
release then names an older commit than main; it loads no Surface namespace, and
the next landing that is not Surface-only upgrades all three onto one release.
`bb nido:core:status` names each service's release, and says so when the
dashboard runs another release than the core.

**Record the landing after the push.** `bb nido:land:record` closes the
workstream and appends a `:merged` naming the pushed commit and the design that
stands, so a landed workstream stops reading as owed a draft PR. It refuses,
naming why, when origin's main does not hold the worktree's tip or the newest
design no longer stands — repair the cause and run it again. A re-run completes
what an earlier run left undone and never records one landing twice.

**`main` is linear and stays that way** — it has no merge commit anywhere in its
history, and the rebase is what keeps that true. `jj git push -b main` refuses a
non-fast-forward, so a stale base surfaces as a rejected push rather than a merge
commit; fetch, rebase again, re-run the tests.

**Nothing runs CI after the push.** There is no merge queue and no required check
on this repo, so what runs before the fast-forward is the only gate there is.
Landing red means main is red for whoever fetches next.

**Never land red — and a test that passes on its rerun is not red.** A landing runs the tests that
failed, and no others, once more on the same tree. All pass: the change lands, and each is recorded
as **flaky** on the landing and listed on the Operations page with the landings it was seen on. One
that fails twice, or a run that names no failing test, is red and does not land. This is the one
exception; it is the landing's to make, never an agent's: do not push past a red test you ran
yourself because it passed another time.

**Clean up the local bookmarks.** Never push the session bookmark. Once `main`
points at the same commit, delete the `<session>--<slug>` layer bookmarks — they
are local-only, and leaving them lying around is how a later bare `jj git push`
resurrects branches nobody wanted.

## The declared design — `canvas/bands.clj`

Nido's high-level structure is a **model**, not a diagram: eight bands, each
claiming a namespace prefix, each declaring which bands it may depend on. Fukan
checks it against the extracted call graph, so the declaration and the code
cannot quietly disagree.

- **Membership is derived from the path.** A namespace's band is readable from
  its name and cannot drift from the tree, which is what the 2026-08-28
  restructure bought. Every namespace must belong to a band — an unbanded
  package is invisible to every other law, so that one is enforced too.
- **`bb nido:design:check`** answers directly (exit 1 on a violation, 2 when the
  check could not be decided — which is never read as a pass).
- **`bb nido:land:check`** refuses the landing on the same answer.
- **The implementation review** does not run it: a violation is the landing's
  to refuse and the session's to repair — "the code moves or the declaration
  does" is a decision, not a repair.
- **Every session briefing carries the declaration verbatim**, so an agent knows
  the bands before it writes a require.
- **`bb nido:design:diff`** shows what *this branch changes about* the
  declaration, rendered by fukan at both ends. A reading, not a gate — it exits
  0 whatever it finds.

Changing the declaration is a legitimate fix — but it is a design change. Say in
the commit why the rule was wrong, rather than widening it until the code fits.

Any project nido drives gets this if it has a `canvas/`: detection is by
convention, and a project without one is `:unmodelled`, never broken.

### Where fukan sits in the arc

The four readings above are not four features; they are one model consulted at
four moments, and each moment is a different question.

| moment | question | reading |
|---|---|---|
| survey (`/design` §4) | what does the project already declare, and which part governs my area? | `describe`, and the `:scope` the baseline records |
| decide | what does my change commit the declaration to? | write the `canvas/` edit, then `bb nido:design:diff` |
| build | what may this namespace reach? | the briefing's design section |
| land | does the code still stand it up? | `bb nido:design:check`, `bb nido:land:check`, the review round |

**The canvas edit is the design record's other half.** For a modelled project a
design record that moves a boundary and leaves `canvas/` alone has said the
thing in the one place nothing checks. Write the edit into the working copy,
review it with `bb nido:design:diff`, and let the code follow — the check will
say `:correspondence/operation-unrealized` until it does, which is the to-do
list rather than a failure. Quote the digest the diff prints in the approval:
a design reviewed over a working copy is carried by no revision, so nothing
else names what was approved.

**A claim lives on the element that owns it.** fukan's clauses on elements
(`doc/STACK.md` §4 in fukan) let a claim be written inside the form of the
Module, Operation, Kind or Role that owns it: the form fills its `:owner`, and
its `:reads` defaults to that owner. Nesting is notation — the same claim, the
same digest, the element's own digest untouched — but the claim's id takes the
element's namespace, so a session that moves an area's claims out of
`canvas/claims/` into their elements runs `bb nido:fabric:retrace` before its
review: it copies every ledger record about a moved claim (and about an argument
resting on one) onto the new ids, so nothing is judged again because it moved.
Areas move in as workstreams touch them, never as a sweep. A docstring carries
no weight — rewording one moves no digest and asks nothing to be judged — so
what must hold goes in a claim, never in an element's docstring.

**An invariant fukan can check beats one only a warden can.** A design record's
invariants are prose judged by an agent; a `canvas/` law is judged by a machine
on every landing. Where a claim can be written as a law, writing it there is
what makes "this design is checked" true of the design and not only of the code.

**A large design must be SCOPED, and this is not a preference.** Unscoped,
nido's own model renders to 265k characters and does not finish inside the
sixty seconds a session start will wait — not even `--format index`. Scoped to
`[(Band ?n)]` it is 12k in fourteen seconds. nido's registry entry carries that
selection; a workstream's baseline `:scope` overrides it for every session on
that workstream. A render that fails now says so in the briefing rather than
omitting the section, because a missing section reads exactly like a project
with no design at all — which is how nido went unbriefed about its own bands
without anyone noticing.

### Which fukan answers — the pin

A design check runs fukan through the host's `:fukan` alias, so which fukan
answers is whatever that alias resolves to. Every check result carries it as
`:fukan` and `bb nido:design:check` prints it: the root, the commit its jj
working copy sits on, whether that copy holds edits, and whether the root is
fukan's registered checkout (`:working-copy true`). nido reads it and never
moves it.

Pointed at fukan's own checkout, every check follows whatever is being worked
on there — an uncommitted fukan edit turns checks everywhere undecidable or
violated. So on the mothership the alias points at a jj workspace of fukan kept
for the pin, which nobody works in:

```bash
# once: a workspace of fukan at its main, outside fukan's worktrees
(cd ~/Code/fukan && jj workspace add --name nido-pin -r main ~/Code/fukan-pin)
# and in ~/.clojure/deps.edn:
#   :fukan {:extra-deps {fukan/fukan {:local/root "<home>/Code/fukan-pin"}} …}
```

**Advancing the pin** is a person's act, on purpose — after fukan lands
something a check should see:

```bash
(cd ~/Code/fukan && jj git fetch)
(cd ~/Code/fukan-pin && jj new main)   # the pin now sits on fukan's newest main
bb nido:design:check                   # prints the fukan it ran against
```

**What the readings cost** is logged, not guessed. Every heavy reading — check, elements, domain,
liveness — appends a line to the machine's readings log (`<machine>/fukan-gate/readings/`, 120
days): the project, verb and fukan commit, whether a remembered reading answered it, and for one
fukan ran its wall clock, admission wait and the phases and queries its `--stats` reported.
`bb nido:design:readings [:days 7]` summarizes it per project, verb, scope and fukan commit,
including the time spent outside fukan's own phases (the Job's admission, the JVM's start), and
calls out a reading whose newest fukan is markedly slower than the one before. Read it a few days
after advancing the pin. fukan's own count gate (its `bench` check, required on its main) catches
a change in what a reading costs fukan; this log catches what it costs here.

A check that prints `fukan's registered checkout, not a pin` is running
against the working copy; another machine's alias stays wherever its person
left it.

### What still applies, and what doesn't

**The decomposition doctrine is unaffected; only its destination changes.**
`/design` still writes the baseline and the design record to the ledger,
`/stack` still says how to cut layers, `/spin-out` still routes what leaves the
branch, and `/phase` still decides whether the change can arrive in one landing.
A layer is simply a **commit** here rather than a PR — same one-sentence title
with no "and", same `Layer:` trailer, same Claims / Verify / Lane / Out of scope
brief in the commit message. The brief is worth *more* in this mode, not less:
it is the only artifact a later reader gets, since there is no PR conversation
to reconstruct the reasoning from.

**What does not apply:** `/prepare-draft-pr`, `/drive-home`, and every `gh stack`
recipe in `/stack` §4 and §6.

**The PRs in this repo's history are not counter-examples.** Most of them are
throwaway probes (`probe stack alpha/beta/gamma/delta/epsilon`, `chore(probe):
layer one`) opened to work out `gh stack link`'s behaviour for the `/stack`
skill. Nido *builds* the PR machinery; the projects it manages are what consume
it.

## The declared domain — `nido.domain`

The **Domain** band holds nido's domain in Lexicon's words, all literal data, one namespace per
noun under `src/nido/domain/`: World, Project, Workstream, UnitOfWork, Session, Job (with its Call),
OperatorAsk, Grant, Landing, Watch, ReviewClaim and InboxItem. Each file holds the entity's schema (its
lifecycles, its references and their multiplicities) and its behaviour beside it: queries,
requirements, actions, consequences, obligations, invariants and scenarios. `actors.clj` declares
who acts (the person, the conductor, control, a job), what each sees (Lexicon views) and what each
promises (`:assumes`). `model.clj` assembles the domain, with the input values and the clock. It
requires Lexicon alone, and no band depends on it; the core keeps its own state shape.

The core is held to it by verdict's generative property, `nido.domain.model-test`. verdict draws
actions from the declarations alone and enacts each as the core command it names (`:enacts`, read
by the adapter in `test/nido/domain/projection.clj`). For every step it checks that
`nido.core.domain/step` admits it exactly when its requirements hold, refusing it for the reason
the first failing one names; that the world it leaves is the declared one; that every declared
invariant holds and agrees with `d/violations`; and that the state is the fold of its events.
Every scenario is replayed the same way. 150 cases run under bb in `bb nido:test`, and a 400-case
run asserts what the draws reach (every action, case and edge). The draws need no weights: verdict
looks for steps that reach what a run has not. `test-jvm/nido/domain/model_jvm_test.clj` runs 2000
more under `clojure -M:core-test`, and draws over the landing queue's own actions alone, whose paths
are too deep for the draws over every action to reach.

A failure is a declaration bug (fix the declaration) or a core bug. Neither is fixed silently: an
unfixed one is listed in the test's `known-findings` with its shrunk trace. Commands no action
enacts are listed, with why, in `nido.domain.model/left-out`, and a test fails on any command the
core decides that is neither.

Lexicon and verdict are git deps on github.com/YabMas/lexicon (verdict under `verdict/`),
pinned to one sha in both `deps.edn` and `bb.edn`; move the two pins together.

## Closing a work arc

**End every work arc by rebasing the root `~/Code/nido` checkout onto local `main`** — `jj rebase -d main` (or `jj rebase -r @ -d main@origin` to carry uncommitted working-copy changes forward). Work lands from session worktrees, which share the store but not the root workspace's working copy, so the root checkout stays wherever it was and silently drifts behind `main` as arcs land elsewhere.

This is load-bearing because the **session launcher injects nido's native harness artifacts by listing the on-disk `~/Code/nido/.claude/` subdirectories** (`nido-native-entries` → `fs/list-dir`, at runtime — it reads the working tree, not git). Two subdirectories are injected: `skills/` (each native directory) and `agents/` (each native file). A stale root checkout that predates a newly-merged one therefore starves **every** session of it: it is committed, pushed, and in main's tree, yet missing from disk, so it's never composed in. The same hazard applies to any launcher input read from the working tree.

Symptom & fix: a shipped harness skill or reviewer "missing" from sessions → check `ls ~/Code/nido/.claude/skills/<name>` or `ls ~/Code/nido/.claude/agents/<name>.md` (on disk, not `jj file list`). Present in main's tree but absent on disk ⇒ stale checkout ⇒ rebase as above, then re-`session:up` the live sessions (or restart the in-session agent) so the launcher recomposes them.

**A nido-owned agent reaches every project nido drives, and a project's own `.claude/agents` is therefore not the whole roster its sessions can dispatch.** Same rule as skills: a native entry wins a name clash with the project's. Put an agent here only when it is genuinely harness-wide — a project's reviewer belongs in that project's tree.

## Session lifecycle

All session verbs take `:project <project>` plus a positional `<session>` (any order).

- `bb nido:session:up :project <p> <session>` — create the worktree if missing, start PG + JVM + app, write the session home. Idempotent. Prints the session-home path on success.
- `bb nido:session:enter :project <p> <session>` — write the session-home path to `~/.nido/.last-cd` and exit. Pair with the `nido` shell function (see "Shell wrapper" above) to actually `cd` your shell there. Refuses if the session is down. Pass `:cd worktree` to land in the worktree (the actual code) instead — useful when you want to edit / git-grep without the extra `cd worktree`. The TUI exposes the same opt-in on a workstream's detail screen, on its session rows: <kbd>↵</kbd> for session-home/chat, <kbd>w</kbd> for worktree, plus <kbd>u</kbd>/<kbd>d</kbd>/<kbd>x</kbd> for up/down/destroy (and the board's <kbd>↵</kbd>/<kbd>o</kbd> opens a workstream's session-home directly) — but in Warp the TUI spawns a new tab in place rather than quitting to this `cd`-handoff (see "How land in the session works" above). The CLI verb always uses the `.last-cd` handoff.
- `bb nido:session:down :project <p> <session>` — stop the session; worktree + on-disk state preserved.
- `bb nido:session:reset :project <p> <session>` — nuclear recovery. Down → drop PGDATA → re-clone from the current template → up. The "I'm wedged, fix it" button.
- `bb nido:session:destroy :project <p> <session>` — down + remove the worktree.
- `bb nido:session:status` / `nido:session:list` — read-only.
- `bb nido:session:revive` — after a host shutdown, bring back the sessions that were up: newest agent activity first, admitted under the fleet's memory budget (the rest are listed as resumable), each one's latest conversation reopened in a Warp tab in the cwd it ran in, as `claude --resume <id> --dangerously-skip-permissions` (outside Warp it prints the commands). `:dry-run true` prints the plan and changes nothing; `:only [<session> …]` picks; `:all true` ignores the budget; `:dismiss [<session> …]` stops offering one. A worktree with unresolved conflicts gets its conversation back but no services; a conversation already running is left where it is.

### After a host reboot

The daemon cannot tell a reboot from a crash by the registry alone, so it asks: every registry entry registered before the current host boot (`kern.boottime`) is held in a casualty record at `~/.nido/casualties/<boot>.edn` — by the intake host, the first time it reads the registry after the boot — outside the per-instance state root, so no reclaim deletes it. The reclaim also keeps any state dir whose recorded worktree still exists (`worktree.edn`, written beside `session.edn` and left by a down), so neither a reboot nor a graceful down costs a `:clone`/`:isolated` session its PGDATA. The daemon starts nothing itself: it announces — the first banner reads "N things need your attention — M sessions to revive", and the Operations page shows a notice with the command (the needs-you list is for workstreams that owe you a move, and a casualty asks none). Run `nido session:revive` from a terminal.

There is no `restart` task — use `down` then `up` (or just `up`, since it's idempotent on a running session and a no-op there). The dashboard's restart button still exists; it's an internal UI-only path.

Sessions stay up until explicitly stopped. There is no automatic idle-suspension — bring a session `down` yourself when you're done with it.

The exception is a session the core provisioned for a unit. The core brings it up before the unit's first turn, stops it when the unit is held, and destroys it when the workstream closes.

Debug escape hatch: `bb nido:session:status` / `bb nido:session:list` stay scan-based and model-independent — they work even when the workstream model is wedged.

### A turn whose agent exits

The core starts every turn and watches its process, so a turn whose agent exits is an outcome the
core records and hands to the workstream's conductor, which decides what follows. A turn that was
running when the core stopped — a restart, an upgrade, a crash — is not taken back: the core that
starts ends it, records its outcome (failed, its launcher gone) and hands that to the conductor too.

A turn that has given its final answer ends even when its agent does not exit. `claude -p` stays
alive while a background task it started still runs (a `tail -F` watcher left over after the
report), so the Claude executor's Stop hook asks the model, once per such task, to stop it or say
it is waiting for it. The core ends any run that has read as at rest at a final answer, held by no
task the agent said it waits for, for two minutes — whatever is still written to its output —
killing it and what it started, and records the outcome its output carries. A run that exits on
its own is not cleaned up after: what outlives it was detached on purpose (a session's services). A run the core ended whose process still will not exit reads **stuck**
(⚠ on the dashboard), never "agent working"; its outcome is recorded once the process goes.

### A unit follows its project's main

When a project's main moves, the core itself brings each open unit that owes a rebase onto the newest
main it has noted, as a command Job (`bb nido:rebase:step`, run from the core's release). No agent
runs and no check or test does; the `:rebased` entry it records says the core made it and that nothing
was checked, so a break main and the change cause together shows at the landing or at the next turn
that runs the tests. Nobody is woken by the move or by a clean rebase. The unit's next turn is told its
base moved, from which commit to which.

It moves files only while nothing is at work in the unit: no admitted turn, no question waiting on the
person about it, no hold, and nobody in the session. **Anything open in the session counts**, however
idle: a terminal, an editor or an agent whose process sits in the worktree or the session home, or a
connection to its nREPL. What nido runs there itself (the session's services) does not. A graphical
editor with no process in the worktree is not seen. A session found occupied is looked at again every
five minutes. Another jj workspace standing on the arc is held to the same rule. Uncommitted edits are
kept through the rebase, its undo and its failure, and nothing is pushed.

A rebase that conflicts is put back, and the conductor is woken once for that main with the conflicted
paths, to have the unit's agent make it (`bb nido:workstream:rebase`). One that fails is tried again
after a growing wait and handed over the same way after six failures in a row; a newer main starts
over. The bounds are `:rebase` in `nido.core.policy`.

```
bb nido:rebase:figures :project nido                        # the last 7 days
bb nido:rebase:figures :project nido :days 14 :to 2027-01-10   # any past window
```

prints the conductor turns a moved main alone woke, the delay from a main move to its rebase, and the
share of owed rebases an agent was needed for, read from the core's log.

### Failed starts recover themselves

Every session start that throws — `session:up`, the TUI or dashboard, a reply re-hydrating a parked session, a Run's spawn — is kept under `~/.nido/failures/` with its error chain, its service logs and on whose behalf it ran. `bb nido:recovery:failures` shows them. Within seconds the intake host records each one in the core, on its project's recovery journal (`:start-failure`, without the logs), which is what the dashboard reads. The process whose start failed may not reach the core, so the one watching what is kept records it.

Recovery is part of every clutch: its intake host builds in a `:session-recovery` trigger for each project it holds (no `triggers.edn` entry; one a project declares on the `:session-failure` source is ignored), and one start-failures source runs over the kept failures of all of the clutch's projects. It fires `/recover-session` once per cause, filed under the project of the cause's earliest owed failure. The recovery diagnoses the cause, then repairs it: a project defect becomes a PR, and a one-off gets session-private remediation. It then restores every failed session and whatever that session's failure interrupted, with `bb nido:recovery:restore`. A recovery parks only when restoring would destroy shared or uncommitted state. A cause whose recoveries fail is retried after a doubling delay, up to `:ceiling`. Closing its recovery workstream is how a person stops it.

A recovery never lands nido's source. A **nido defect** is recorded on the diagnosis with the release the clutch runs and phoned home to the mothership (`bb nido:phonehome :kind defect :body …`, run in the recovery run's own turn), where a `fix-nido-defect` workstream fixes and lands it. The failed sessions it names stay failed, and the cause is held — fired again only once a different release runs. A person can phone a nido defect home without a recovery, too: `bb nido:phonehome :kind defect :asked "<their words>" :body …`, run outside every turn the core runs — the operator chat or their own shell. It is sent behind a header saying it was reported at the person's request, quoting their words and naming the origin clutch and its release, under an id derived from those, so sending it twice sends it once; it records nothing and holds no cause. Any other turn — a conductor's, a unit's — is refused, and its agent raises the defect to the person instead; `:asked` is refused in every turn.

The built-in trigger is today's, declared in code:

```clojure
{:name                :session-recovery
 :source              {:type :session-failure :poll "2m" :ceiling "24h"}
 :skill               :recover-session
 :session-profile     :full
 :session-name-prefix "recover-"
 :payload             "Cause {{event/cause}}: {{event/count}} session start(s) failed, first {{event/project}}/{{event/session}} — {{event/message}}\n\nFailures: {{event/failures}}\n\nRead them with `bb nido:recovery:failures :cause {{event/cause}}`."
 :limits              {:budget "4h" :max-failures 3}
 :max-in-flight       2}
```

`:max-failures` is inert for this trigger: a recovery charges no breaker, because a breaker counts a trigger and one stubborn cause would stop every other.

## Launcher artifacts

`session:up` populates `~/.nido/sessions/<project>/<session>/` with the agent-discoverable files described in **Working model**. Everything is regenerated each `up` (idempotent) and removed on `session:destroy`. If you run `session:enter` against a downed session, it will refuse — bring it `up` first.

## PostgreSQL topology

The `:postgresql` service runs in one of three **modes** (`:mode` on the service def; resolved by `nido.session.services.postgresql/resolve-pg-mode`):

- **`:shared`** (default for brian) — every session connects to ONE long-lived running cluster per project at `~/.nido/shared/<project>/pg-data/`. No per-session PGDATA, so sessions don't each cost a 27 GB clone that diverges over time. Sessions share schema and data; each still runs Flyway on app boot (idempotent against the already-migrated shared schema).
- **`:clone` / `:isolated`** — the legacy behavior: a private cluster under `~/.nido/state/<instance-id>/pg-data/`, APFS-cloned from the template at `session:up`, torn down on `session:down`. Use when a session must mutate data destructively without affecting others. `:clone-from-template true` (no `:mode`) is a back-compat alias for `:clone`.

Three cluster roles:

- **Template cluster** — long-lived APFS clone source at `~/.nido/templates/<project>/pg-data/`. Initialized with `bb nido:template:pg:init :project <name>`; refreshed from a dump with `bb nido:template:pg:refresh`. Must always be stopped when not actively being refreshed — both clone paths (shared seed + per-session) need a clean `postmaster.pid` absence. `bb nido:template:pg:stop` clears a stale pid (kill fallback included). A refresh keeps a pre-refresh snapshot at `pg-data.refresh-bak`; if the refresh process is killed, that snapshot is the only good copy. Sessions then refuse to clone the half-built template, and `bb nido:template:pg:rollback` restores it (the next refresh also restores it first).
- **Shared cluster** — the running per-project cluster sessions use in `:shared` mode. Seeded once by APFS-cloning the (stopped) template, then left running across sessions. Manage with `bb nido:shared:pg:{up,status,down,reset,destroy} :project <name>`. `reset` re-clones from the current template (recovery after a divergent migration lands on the shared DB, or to pick up a `template:pg:refresh`).
- **Per-session cluster** — only exists for `:clone`/`:isolated` sessions, as above.

**Per-session escape hatch.** A session on the shared cluster can opt into a private clone for destructive work:

- `bb nido:session:isolate :project <p> <session>` — sets a per-session `:isolated` override (persisted at `~/.nido/state/<instance-id>/pg-mode-override.edn`) and restarts the session against its own clone.
- `bb nido:session:share :project <p> <session>` — clears the override, drops the private PGDATA, and restarts against the shared cluster.

**A shared session never serves a branch migration.** Every refresh of a shared-mode runtime's
checkout — a cold `session:up`, a join, `session:sync` — first compares the members' merged tree
with `main@origin` under `resources/db/migrations`, and a migration it adds or changes refuses the
refresh before the checkout is written (`:refused :migration-on-shared-db`): an up starts neither
Postgres nor the JVM, a join records nothing and stops nothing, a sync throws to whoever ran it.
A member leaving only warns. The refusal names the files and the way out — `isolate` the session,
take the migration out, or land it on main first. Identical or deleted migrations pass;
`:isolated`/`:clone` runtimes are never compared. Not covered: a runtime run straight out of a
plain-git worktree (it has no checkout to refuse), and a runtime already serving a branch
migration, which is checked at its next start, join or sync.

`bb nido:session:reset` refuses on a shared-mode session (it would reset the DB for everyone) — use `bb nido:shared:pg:reset` for the shared cluster, or `isolate` the session first. After a `template:pg:refresh`, `:clone`/`:isolated` sessions still hold their original clone — `reset` them to re-clone; for the shared cluster run `bb nido:shared:pg:reset`. APFS clones are essentially free, so this is fast.

### session.edn shape

The `:postgresql` service is a flat config map; the same fields apply to every session:

```clojure
{:services
 [{:type :postgresql
   :name :pg
   :db-name "brian"
   :db-user "user"
   :db-password "password"
   :schema "brian"
   :extensions ["vector"]
   :port-range [5500 7500]
   :mode :shared            ; :shared (default) | :clone | :isolated
   :max-connections 1000    ; :shared — the shared cluster's limit (default 200)
   :reserved-connections 20 ; :shared — slots for nido's owner psql and operators (default 10)
   :session-connections 45  ; :shared — REQUIRED: the most one runtime may open
   :sleeping-connections 12 ; :shared — optional: the most one may open while its :on-demand JVM is not running
   :clone-from-template true ; used only by :clone/:isolated mode
   :baseline {...}}]}        ; first-init seed; ignored in :shared mode
```

### The shared cluster's connection budget

nido owns how many connections the shared cluster allows. When it starts the
cluster (seed, `session:up`, `shared:pg:up`/`reset`) it writes `:max-connections`
into `pg-data/nido-shared.conf`, which the cluster's `postgresql.conf` includes
last. It **never restarts a running cluster** to apply a changed limit: the new
value takes effect at the next start (`bb nido:shared:pg:down` then `up` — which
drops every attached session's connections, so it's the operator's call).

Every shared-mode session start is **admitted** before the cluster is readied
and before any later service (the JVM) launches: the claims of every runtime on
the cluster (starting ones included; an up runtime with no claim counts at the
declared share), plus this session's `:session-connections`, plus
`:reserved-connections`, must fit the limit the cluster *started with*. A start
that doesn't fit is refused with an error naming those figures and kept under
`~/.nido/failures/` like any failed start. A shared-mode definition with no
positive-integer `:session-connections` is refused outright. Claims live in
`~/.nido/shared/<project>/claims.edn` and are released when nido stops the
runtime; `bb nido:shared:pg:status` lists them.

A project may also declare `:sleeping-connections` (a non-negative integer, at most
`:session-connections`). A runtime with an `:on-demand` JVM is then admitted at that share, its
front asks for the full share before it starts the JVM, and lowers the claim again once no JVM
runs. A wake that doesn't fit fails at once: the call is dropped, `bb nido:session:status` and
`bb nido:session:cold-starts` name the budget as the cause, and nothing is kept under
`~/.nido/failures/`, so no recovery fires. Undeclared, every runtime counts at its full share.
A runtime already up when the key is added keeps its full claim until it is restarted.

### local.edn keys (brian)

Mirror of keys in brian's `config/defaults.edn`. These are the keys nido writes through:

- `:org.httpkit.server/config` — HTTP bind port (per-session app port)
- `:postgres/config` — legacy HikariCP pool (`:jdbcUrl`, `:username`, `:password`)
- `:pg2/config` — pg2 direct (`:host`, `:port`, `:database`, `:user`, `:password`)
- `:com.fulcrologic.rad.database-adapters.sql/databases` — Fulcro RAD SQL adapter (Hikari with string keys + `:flyway/migrate?`)

### Port ranges

- App ports: 3100–5100 (deterministic hash of project-dir)
- Per-session PG ports: 5500–7500 (separate deterministic hash)
- Template PG port: fixed in `session.edn :templates :pg :port` (5499 for brian)

## JVM tuning from nido

The `:process` service accepts a `:command-template` (vector of tokens) that nido renders after context substitution. JVM heap, aliases, and extra opts flow from `session.edn :defaults :jvm`, with CLI overrides:

```clojure
:defaults {:jvm {:heap-max "2g"
                 :aliases [:dev :rad-dev :cider/nrepl]
                 :extra-opts []}}
```

```
bb nido:session:up :project brian foo :jvm-heap-max 1500m
bb nido:session:up :project brian foo :jvm-aliases [dev cider/nrepl]
```

These produce `-J-Xmx...` and `-M:a:b:c` on the `clojure` command line without any change to brian. The UI session list surfaces live RSS for the repl JVM and the PG process next to the port columns.

## Reclaim / cleanup

`bb nido:reclaim` lists per-instance state dirs under `~/.nido/state/` that have no matching registry entry; re-run with `:force? true` to delete. Useful after destroying sessions whose PGDATA was left behind (kill -9, host crash, manual rm).

The coordinator daemon also reclaims orphans automatically: once per hour (and on the first tick after startup) it deletes untracked state dirs older than a 1h grace window. The grace window is load-bearing — a session's state dir (PGDATA clone) exists for the whole boot *before* its registry entry is written, so a freshly-untracked dir may be a live boot in flight, not garbage. Tuned via `:reclaim-interval-ms` / `:reclaim-min-age-ms` in `nido.coordinator.core/defaults`. The manual `bb nido:reclaim :force? true` has no grace window (deletes all orphans now) — only run it when no session is mid-boot.

The intake host also deletes, hourly, what a fukan check printed once it has been finished for a day (`launch/jobs/…/out`); the rest of its record stays. Tuned via `:outputs-interval-ms` / `:outputs-keep-ms` in `nido.boot.intake/defaults`.

## Project-specific: brian-next

- `development/start` accepts `{:datastar-port N}` which threads through mount/args as `:datastar/port`
- `brian.server/server` reads `(:datastar/port (mount/args))` to bind the HTTP server
- The nido start form tries `(development/start {:datastar-port PORT})` first, with an ArityException fallback for older brian codebases

## Coordination: the core

One daemon, the **core**, is the single writer of coordination state. Each
workstream it holds has a conductor, and each piece of work on it is a **unit**
with its own session, which the core provisions before the unit's first turn. A
turn is an agent run the core starts and watches; an agent asks the person
through the core, and the ask halts its turn until it is answered. Nothing runs
while idle: a conductor turn is woken only by something in its inbox. Work
records — the ledger — stay in the workstream files; the core keeps its own
state in its log, `<home>/core/murmur.db` (with `control.db` and `blobs/` beside it).

Three supervised services per clutch (launchd on macOS, systemd `--user` on
Linux), named `nido-<clutch>-<role>` / `dev.nido.<clutch>.<role>` — the legacy
home keeps `nido-<role>` / `dev.nido.<role>`. All three run a clutch's
installed *release*, a copy of the checkout under `<home>/core/releases/`: the
core and the intake host the one `<home>/core/current` points at, the dashboard
the one its own link `<home>/core/dashboard` points at — the same release, but
after a Surface-only landing, which moves the dashboard alone:

- **core**: the daemon, on the socket `<home>/core/core.sock`.
- **intake**: the triggers and sources. Each arrival becomes
  core commands — a spawning fire opens a unit whose first turn is the trigger's
  skill; a queue-mode fire waits at `:incoming` until a person promotes it.
- **dashboard**: `bb nido:ui` on the first port of the clutch's band
  (`http://localhost:8800` in the legacy home). It renders the core's feed, and
  its answer, withdraw and hold actions are core commands.

```
bb nido:core:install        # install this checkout as a release and the services, and start them
bb nido:core:status         # which release each service runs, and whether the core answers on its socket
bb nido:core:upgrade        # gated restart onto this checkout as it is now; restores the previous release if it does not serve
bb nido:core:upgrade :only dashboard   # move the dashboard alone onto this checkout; put back if it does not serve
bb nido:core:start / stop   # the core's service
bb nido:coordinator:status  # the intake host's heartbeat, halt and breaker state
bb nido:halt / bb nido:coordinator:resume   # stop / restart intake
```

`bb nido:intake:run` and `bb nido:ui` run the intake host and the dashboard in
the foreground for development; the dashboard binds its clutch's dashboard port,
so do not run both it and the service.

**A service reads its release once at start**, so editing code changes nothing it
does until it is upgraded. `bb nido:core:upgrade` installs the checkout it is run
in as a release, as it stood when you gave the command, uncommitted edits included, and
restarts the current clutch's three services onto it. An edit made while it runs is not in it.
The upgrade a landing leaves owed does the same for the mothership with the landed commit
alone, as `bb nido:core:update` does with the commit it goes onto: edits of your own in the
checkout do not go live with either. Run the upgrade by hand for that.

### Clutches

A **clutch** is a named nido instance with its own home, `~/.nido/homes/<name>`, and a
disjoint port band. The homes live inside the machine directory, never beside it, so
they share its filesystem: where `~/.nido` is a volume of its own (an XFS volume for
cheap cluster clones), adopt and split move a home by renaming its files, and every
cluster a home clones stays on that volume. `~/.nido/clutches.edn` lists them (`bb nido:clutch:list`); a
machine without it runs the legacy `~/.nido` home as today. `NIDO_HOME` names a
clutch's home, and a session home's hooks and briefing commands carry it, so
they run against their own clutch whatever the agent's environment holds. The
first clutch registered is the **mothership**: it holds the nido project and lands
nido. `bb nido:clutch:adopt` turns the legacy
home into the mothership; `bb nido:clutch:split :name <c> :projects [...]` moves
a project group, with its workstreams, runs, casualties and credentials, into a
new clutch. Other clutches reach the mothership only through **phonehome**
(`bb nido:phonehome`): a recovery's nido defects, and a nido defect a person reports
with their words under `:asked` from outside every turn. A clutch still on a
release from before the improvement sweep was retired may phone home a daily
report; the mothership acknowledges it and drops it unread. Each Slack source has exactly one owning clutch; an intake
host never starts a source another clutch owns.

**A mothership on another machine.** The mothership may run on a different
machine than the other clutches. That machine's `clutches.edn` lists it as usual,
plus `:remotes [{:host <ssh host> :machine <machine directory there>}]`, the
machines whose clutches phone it home. Each of those machines lists no local
mothership. Instead it has `:mothership {:host … :home …}`, so `:mothership?` is
false for every clutch there. The checks that ask "is this the mothership"
(landing nido, registering the nido project) refuse there
as they do in any other clutch. Phonehome stays a local write: a clutch whose
mothership is remote spools into its own `<home>/phonehome/outbox/`. The
mothership's intake fetches every remote's outboxes over ssh on each pass
(`ssh -o BatchMode=yes <host>`, so the mothership's machine must reach the
others without a prompt; the reverse is never needed). It publishes each message
into its inbox, skipping an id already in `inbox/` or `received/`, and only then
deletes it from the outbox.

Carry a clutch to another machine in three steps:

```
# on the source, acting for the clutch, with its services stopped
NIDO_HOME=~/.nido/homes/<c> bb nido:clutch:export :to <dir>
rsync -a <source>:<dir>/ <dir>/                 # on the target
bb nido:clutch:import :from <dir> [:remote-host <ssh host of the source>]
# once the target serves, on the source
bb nido:clutch:moved-away :name <c> [:host <ssh host of the target> :home <its home there>]
```

Export copies the home without what is machine-local (session homes, releases,
the socket, pid/lock files, checkouts, cluster data, the desk's record of where
the person sits). It writes the credentials and a manifest beside the copy, then
uninstalls the clutch's services at the source, so no boot or login starts one
there again; `bb nido:core:install` puts them back if the move is called off. The
home at the source stays as it was. Import moves the home in and rewrites every path
it names under the source's home or a project's checkout or worktrees, in files
and core-store rows, to this machine's (`clutch/relocator`). It then registers
the clutch, stores the credentials in this machine's backend and installs the
services. `moved-away` removes the clutch's units and its entry at the source and
keeps its name under `:departed`. The rehomer therefore still reads that home as
one the remaining clutches' records can have come from. The home itself stays on
disk until a person removes it. Conversation transcripts (`~/.claude/projects/`)
live outside every home and do not move.

**Test runs with memory of their own.** A container is the Docker daemon's child, so no Enclosure holds
it and no cap of nido's reaches it: a project's test containers share the cgroup the daemon places
them in (`cgroup-parent` in `/etc/docker/daemon.json`) and that cgroup's limit. So a project's
`session.edn` declares such a run as a project-command with the most its containers use together,
measured once:

```clojure
:project-commands
{:unit-tests {:cwd "{{session.worktree}}" :cmd "bb ci:unit" :memory "8g"}}
```

`nido run unit-tests -- --focus some.ns-test`, from anywhere in the session, waits until that share has
room for all of it, saying so on stderr, then runs the command with those arguments and holds the room
until it ends. The size is reserved, not enforced: Docker stops only what the project's own scripts give
a limit. In a session's Claude, and in every turn the core runs, the commit gate refuses the bare
`bb ci:unit` and names the verb; a script file that runs it is not seen, and a Codex has no such gate. The
hook is written with the declarations of that moment, so after adding one restart the core and `up` the
sessions. `bb nido:admission:status` lists what is held and what waits.

**Where an out-of-memory kill lands (Linux).** Three placements, ranked. The core's unit
carries `OOMPolicy=continue` (a kernel OOM kill of a child — a Chrome renderer, a leftover shell
— no longer stops the core), `OOMScoreAdjust=100` and `MemoryLow=8G`; the intake's and the
dashboard's carry `OOMPolicy=continue`. Placement is the Enclosure's, by its class alone
(`nido.platform.enclosure`, its systemd driver): each session service, and each Postgres cluster
`pg_ctl` starts, runs in a `:session` Enclosure of its own under `nido-sessions.slice` at rank 200
with no cap. Every Job — a core Attempt, a fukan check, a test suite — runs in a `:job` Enclosure
of its own under `nido-jobs.slice` at rank 900 with a hard cap (12G by default, 8G for a fukan
verb, no swap, `OOMPolicy=kill`), and the slice caps all jobs together at 48G, so a runaway job
dies alone. A JVM started in a `:job` Enclosure sizes its default heap to 30% of the default 12G
cap, so two fit in one job, and to ¾ of any other cap.
The systemd driver encloses only where, at the launcher's first Enclosure, a probe scope with
every `:job` property runs `true` within 10s; the launcher logs one line naming the driver it
chose. On macOS the darwin driver encloses by watchdog, and none of this is kernel-enforced.
`bb nido:core:install` and `bb nido:core:upgrade` both rewrite the three unit files; the core's
next start takes whatever a stop left in its cgroup that no running run or live session claims.

**The core's memory floor** is the one setting the host can refuse: `memory.low` is 0 on
`user.slice` and below it, so `MemoryLow=8G` protects nothing until it is granted once.
`bb nido:core:status` prints `floor:` saying what the core holds now, derived as the kernel
derives it down every ancestor. Every ancestor must grant it, `memory_recursiveprot` or not: under
it a cgroup that grants none passes on only a share of what is above it, split with its siblings
by usage — and `app.slice` sits beside `nido.slice`, which holds the sessions and the jobs. Root
grants the top three, once:

```bash
for u in user.slice user-$(id -u).slice; do
  sudo mkdir -p /etc/systemd/system/$u.d
  printf '[Slice]\nMemoryLow=8G\n' | sudo tee /etc/systemd/system/$u.d/50-nido-memory-floor.conf
done
sudo mkdir -p /etc/systemd/system/user@$(id -u).service.d
printf '[Service]\nMemoryLow=8G\n' | sudo tee /etc/systemd/system/user@$(id -u).service.d/50-nido-memory-floor.conf
sudo systemctl daemon-reload
```

and the user grants `app.slice`, unprivileged:

```bash
mkdir -p ~/.config/systemd/user/app.slice.d
printf '[Slice]\nMemoryLow=8G\n' > ~/.config/systemd/user/app.slice.d/50-nido-memory-floor.conf
systemctl --user daemon-reload
```

### Measuring the machine — Metrology

Every Enclosure's id is the unit name its usage is recorded under. The systemd driver names each
for its class and Owner — `nido-jobs-<kind>:<id>_<nonce>.slice`, `nido-sessions-…`,
`nido-operator-…`, every byte outside `[A-Za-z0-9_.:]` written `\xNN`, the owner cut at 120
characters — and `nido.platform.enclosure/owner-of` reads the class and Owner back from the id
alone (`:truncated` where it was cut). A darwin Enclosure's id is a nonce; its Job's AccountingRow
says whose it was. Scopes an older release placed (`nido-run-…`, `nido-service-…`, `nido-pg-…`)
are still read through `nido.platform.process/scope-owner` from the history metrology holds.

The intake host runs the **collector** on threads of its own, beside its loop and outside the halt:
a `:fast` pass (host and every unit under `nido-jobs.slice`, `nido-sessions.slice` and nido's
services) every 15 s, `:jvm` every 60 s, `:pg` every 5 min, `:dirs` every hour. It appends to the
store at `~/.nido/metrology/` — raw points kept 48 h, 1-minute buckets 14 d, 1-hour buckets 400 d,
plain TSV — and records each unit's appearance and vanishing from the `:fast` passes.

```
bb nido:metrology:show                                        # every unit held now, its last values
bb nido:metrology:show :unit host :metric :host/load1          # last, p50, p95, max over 1h, and the tier
bb nido:metrology:show :unit <scope> :metric :unit/mem-bytes :window 6h
```

Metrology measures named units and knows nothing of work; joining a unit's series to its run or
workstream is a reader's job, through `scope-owner`.

**Per-unit I/O needs the io controller delegated.** Without it a unit's I/O is summed from its live
members' `/proc/<pid>/io` and every such point carries `:partial true` (what exited members did is
not counted), and `:host/io-controller` reads 0. Delegating it is a one-time root step:

```bash
sudo mkdir -p /etc/systemd/system/user@.service.d
printf '[Service]\nDelegate=cpu cpuset io memory pids\n' | \
  sudo tee /etc/systemd/system/user@.service.d/50-nido-io-delegate.conf
sudo systemctl daemon-reload
```

then restart the user manager: log out of every session and back in — or, where lingering keeps
the manager running, reboot. Every scope is placed with `IOAccounting=yes`, so once `io` is listed
in `nido.slice`'s `cgroup.controllers` each unit's I/O is read from its own `io.stat`.

### Where tokens and wall clock went — Spend

The collector also runs an **:agents** pass every 60 s, in one clutch per machine (the first its
clutch registry lists, or the legacy home): it reads Claude Code's transcripts (subagents'
included) and Codex's rollouts into per-conversation cumulative token counters — input, output,
cache-read, cache-write, by model — and busy milliseconds, under units `agent/<provider>/<id>`,
each message counted once by its id. The providers delete their logs (Claude after 30 days); the
store keeps the series 400 days. Spend before the first :agents pass is in no figure, and every
figure says so rather than reading 0. Every Claude call nido launches keeps its transcript, review
judges included, so review-loop spend is counted from the same logs as everything else.

`nido.coordinator.view.spend` joins those series to nido's records — a core turn's conversation,
a review loop's `:agent-launch` records, a person's session by its directory, the operator chat —
and `bb nido:spend:show` and the dashboard's **Spend** page (Operations → Spend) render the one
model: tokens per workstream, stage, role, turn and conversation; wall clock split into working,
waiting on a person and neither; repeated or wasted spend; daily totals and comparisons.

```
bb nido:spend:show                         # the last day
bb nido:spend:show :days 7 :ws ws-…        # one workstream over a week
bb nido:spend:show :compare ws-a,ws-b      # two workstreams side by side
```

Triggers live at `~/.nido/projects/<project>/triggers.edn`; envelopes hit
`~/.nido/coordinator/queue/`.

**Autonomous sources (Stage 5):**

```
bb nido:notion:auth:set                # store Notion Personal Access Token (PAT) in macOS Keychain
bb nido:notion:auth:check              # confirm token presence
bb nido:slack:auth:set                 # store Slack bot token (xoxb-) in macOS Keychain
bb nido:slack:auth:check               # confirm token presence
bb nido:coordinator:source:list        # one row per source-instance on disk
bb nido:coordinator:source:reset :type notion-view :database <id> :view <name> :poll <dur>
                                       # clear an open breaker
```

A trigger with `:source {:type :notion-view :database "..." :view "..." :poll "5m"}` polls the database every 5 minutes and emits one event per row that newly enters the view. The first poll seeds the snapshot and emits nothing. Status shows per-source health under a `Sources:` section; breakers open after 3 consecutive failures (or immediately on 401).

A trigger with `:source {:type :slack-channel :channel "C..."}` hears a Slack channel's top-level messages as message events of the daemon's one Socket Mode connection (below) and delivers one event per new message, identified by channel and `ts`. It reads channel history only to catch up — when it starts and whenever the connection opens again — from its persisted `ts` cursor; with no cursor it starts at the present and does not replay channel history. Each new message auto-fires a triage session; the verdict stays in nido's ledger (no Slack/Notion writeback). The bot token needs `channels:history` (public) or `groups:history` (private) scope, the bot must be a channel member, and the app must subscribe the bot to `message.channels` / `message.groups`.

**Every source is push-shaped.** The intake host starts each configured source instance on `deliver!` and stops it; it never calls into one on a timer. A platform that cannot push to the daemon (Notion, GitHub — their webhooks need a public URL) is polled by a poller inside its adapter, which owns the cadence, a persisted cursor and the one half-open breaker. `deliver!` admits each event once per (source-config, event id), so a redelivery, a reconnect or push beside poll fires a trigger at most once; a malformed event is kept under `~/.nido/coordinator/quarantine/`.

**Owl-gated Slack thread intake (`:slack-events`).** A person drops an `:owl:` on any message — top-level or a reply — in any channel, public or private, that the bot has been **added to by hand** (it never joins anything itself). That starts one `triage-slack` session for the whole **thread**: it reads the transcript (root first, every reply, each under its author's display name) and concludes one or more tickets, each a bug or an improvement, or a doubt about the thread. Each ticket gets a workstream of its own, is filed at *Needs verification* and linked in the thread, and waits at its own gate (Apply starts its drive; Dismiss closes it); the thread's workstream closes once it has handed them on. A doubt is posted in the thread and parks on the thread's workstream, where Reply overrides it. A thread nido already has a workstream for is never triaged again.

The source is **push**, not a poll: the daemon holds one Slack **Socket Mode** connection, shared by every Slack instance, acks an envelope only once its event is durably queued, reconnects with backoff, and opens its breaker on an auth refusal. Reactions made while the connection is down are not recovered — `bb nido:coordinator:status` shows "not connected … since …" under Sources. Trigger, in `~/.nido/projects/brian/triggers.edn` (`:enabled? false` hears the source and fires nothing — flip it to switch the intake on):

```clojure
{:name            :triage-slack-threads
 :source          {:type :slack-events :emoji "owl" :poll "30s"}
 :intake          :spawn
 :skill           :triage-slack
 :session-profile :full
 :enabled?        false
 :max-in-flight   2
 :payload         "Triage Slack thread: {{event/title}}\n\n{{event/text}}\n\n{{event/url}}"
 :payload-key     :id
 :limits          {:budget "8h" :max-failures 3}}
```

Slack app setup: turn on **Socket Mode** and make an app-level token with `connections:write` (store it with `bb nido:slack:app-auth:set`, check with `bb nido:slack:app-auth:check`); subscribe the bot to the **`reaction_added`** event (and `message.channels` / `message.groups` for a `:slack-channel` trigger); bot scopes `reactions:read`, `channels:history`, `groups:history`, `users:read`, `chat:write` (plus `reactions:write` for the 👀 pickup ack). Then `bb nido:core:upgrade` to restart the intake host onto it.

**Working with triggers/runs:**

```
bb nido:trigger:fire :project brian <name> :<key> <value>
bb nido:runs:list / bb nido:runs:show <id>
```

Or in the TUI: the spine board lists workstreams by stage — `↵`/`o` opens a workstream's session, `i` inspects its sessions (autonomous runs show on the autonomy axis), `n` starts a new one-off, `p`/`P` promote (default / pick-a-stage), `d` marks done, `tab` cycles the origin filter, and `s` opens the ops overlay (halt / clear breaker / fire / pickup).

### Classification-facet sub-queues

The TUI board can slice an origin (Notion) into composable sub-queues by durable
ticket classifiers. Add `:facets ["App Domain" "Type"]` to a project's
`~/.nido/projects/<project>/notion-views.edn`; the board then shows two
AND-composed selectors (`[`/`]` cycle App Domain, `{`/`}` cycle Type). Facets are
stored on each workstream — stamped at creation, refreshed when a triage verdict
is applied (`nido:ticket:complete`), and re-syncable on demand with
`bb nido:facets:refresh :project <p> [:ws <id>]`. They are a pure organizational
lens; the stage spine is unchanged.

### What the board shows

The board shows only workstreams nido holds, and reads only nido's own state: no
Notion page facts, no rows for tickets no workstream covers, no Notion status or
priority. Whatever nido makes of an outside system reaches it as a core command
(a merge seen, a fire, a closure), so intake and the dashboard meet only through
the core. Notion is consulted on demand (pickup, a ticket's own verbs); a trigger
that declares a `:notion-view` source still polls its view.

A ticket's status still reaches the workstream that tracks it. For every project
that declares Notion views (`notion-views.edn`) or has `notion-sync` on, intake runs the `:notion-pages`
adapter over the pages linked to its open workstreams (every 10m) and records each
status a person sets on that workstream (`notion-sync/on-page-status!`). The
pipeline reads Done, Not Done and Review as the person having settled it, so the
row leaves the Active band. Acting on a status (closing, dropping, re-staging)
still needs the project's `notion-sync.edn`.

**Retrying a failed reaction (`:retry`).** Intake admits each event once, so a reaction that
failed — a triage whose turn failed and left no verdict — is never re-fired by its source. A
trigger opts its reactions into the retry rule (`nido.coordinator.lane.reaction-retry`) with
`:retry true`, or `{:attempts 5 :backoff "5m" :ceiling "2h"}` (the defaults): a reaction idle and
unsettled is attempted again on its own unit (or as a new run), the delay doubling to the
ceiling, through the trigger's breaker and the halt but not the triage gate. Past the cap a
:blocker on its owner workstream asks the person — **Try again** renews the attempt budget,
**Let it be** stops it. Every attempt runs under its record's next ordinal, never reset, so a
renewed attempt never reuses a key the core already committed. Dispatch sorts an opted-in fire
before any first-fire guard: a repeat starts nothing; a newer change to an item whose retry is
pending or exhausted takes that retry over — its unit and owner — and is attempted once the unit
is idle and unsettled, the older retry's unanswered question answered by nido on the next pass;
anything else is a first fire. A closed or deactivated owner settles it. Retry state lives under `~/.nido/coordinator/retry/`. A skill may register a
settled? predicate reading nido's own records; `:triage-bug` does (a standing verdict, or a ticket
status past investigating).

**Safety brakes:** per-trigger circuit breaker (`:limits.max-failures`, default 3) and the kill switch (`bb nido:halt` + `bb nido:coordinator:resume`), which stops intake. On the TUI, `s` opens the ops overlay: `h` halts, `c` clears a breaker, `f` fires a trigger.

**Restart recovery:** the core keeps every turn and attempt in its store, so a core that starts again ends the turns that were running, recording each one's outcome for its conductor to act on, and makes again any session bring-up a kill interrupted.

Full design: `docs/superpowers/specs/2026-05-13-nido-coordination-layer-design.md`. Skill conventions: `docs/skill-conventions-for-triggers.md`.

Stage 4 added launchd auto-start at login; Stage 5 added the Notion source; cron / GitHub remain future work.

## Dashboard UI — house components only

**All web-dashboard UI is built from house-style, purpose-made components and
never from ad-hoc markup or inline styling.** This holds for every kind of
component, not only form fields.

- **Where the set lives:** `src/nido/ui/components/control.clj`
  (`nido.ui.components.control`) — buttons, link buttons, quiet and icon
  buttons, choice cards, text inputs, textareas, selects, labelled fields, form
  sections, the meter, hidden and file inputs. It is the only namespace that
  writes a `button`, `input`, `textarea`, `select` or `meter` element. Pages and
  blocks call its functions and own only layout; a `:class` handed to a control
  is a layout hook, never a restyle.
- **No inline style** in the markup nido's server writes (the hiccup under
  `src/nido/ui`), custom properties included. A value the page's own script
  measures from the live layout at runtime (the chat log's `--chat-tail`) is
  outside the ban.
- **Adding a component:** one public function in the namespace that owns its
  kind, its one rule beside the others there, and a scene in
  `nido.ui.catalog.scenes` so `/_catalog` shows it.
- **The check:** `nido.ui.controls-test`, run by `bb nido:test`, fails on a
  control literal outside the set, any inline style, a `<style>` other than the
  assembled stylesheet, a rule elsewhere restyling a control, and an unstyled or
  classless control.

The full rule, with what it is drawn from, is §9 of
`docs/reference/ui-principles.md`.

## Delegation

Specialist agents live in `.claude/agents/`. Most domain agents are borrowed from brian via symlink — `datastar-dev` points at brian's, and `dev-rules.md` is symlinked too so its `@.claude/dev-rules.md` import resolves correctly. Native nido agents (currently just `architect`) live alongside the symlinks.

When a task falls inside an agent's domain, delegate to it via the `Agent` tool rather than doing the work directly — it carries domain rules and tooling the main agent does not.
