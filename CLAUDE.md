# Nido

Agent orchestrator and harness for managing development sessions across projects and providers. Nido owns the workflow shell — session lifecycle, per-session services, and a session home you can `cd` into and launch whatever agent you like (claude, codex, …). Per-project domain knowledge (lane routing, REPL discipline, Datastar/statechart contracts, …) is borrowed from the target project on demand rather than re-stated here.

Built as a standalone Babashka project. CLI entry points are defined in `bb.edn` as tasks.

## Working model

Nido is the harness; the active project (e.g. brian) is the workspace. Everything runs in nido's
runtime (`docs/reference/runtime.md`): a session is one container,
`nido-<clutch>-<project>-<session>`, of its project's session image, with its worktree on the
clutch's code volume (`/nido/code/<project>-worktrees/<session>/`) and a **session home** at
`<home>/sessions/<project>/<session>/` on the machine volume (`/nido/machine/homes/<c>`), containing:

- `CLAUDE.md` / `AGENTS.md` — a short briefing: the worktree path, the app's URL, the REPL's host and
  port, and every `services.<name>.<export>` the project's services give the session.
- `.mcp.json` — a postgres MCP per database the project's services export for the session.
- `worktree/` — symlink to the code.
- `.claude/` — symlink to `worktree/.claude/` so project-local skills/agents/commands resolve from the session home.

`bb nido:session:up` brings the session up. Get into it with `nido shell :project <p> <session>`
(a shell in its container, at its worktree); from there run `claude`, `codex`, or `nido work` (an
agent with the live-session context injected), and reach the REPL, the database and the app by the
names the briefing gives.

From the TUI (`nido`) or the board, ↵ opens the session: in Warp the desk opens a **new tab running
`nido shell`** for it and the TUI keeps running, so you orchestrate from one persistent nido tab and
spin off a tab per session; in any other terminal the TUI quits and prints the `nido shell` command.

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

### The `nido` command

On the person's machine `nido` forwards into the clutch's cli container; the shell function that does
it is in `docs/reference/runtime.md`, *The `nido` command on the host*. There a verb has no session
cwd to resolve, so name it: `:project <p> <session>`.

**Inside the runtime** every container — the cli, a session's, a Job's — carries the same `nido`
command (`/usr/local/bin/nido`): `nido <verb> [args]` runs `nido:<verb>` from the current directory
against the release's own bb.edn (`/opt/nido/src/bb.edn`), so `nido work`, `nido activate`,
`nido owed` and the session verbs work in `nido shell` as on a host. A bare `bb nido:<verb>` there
finds no bb.edn of nido's unless the cwd is a nido checkout — where, in a session's container or a
Job's, it runs that checkout's code, which is what a nido worktree's tests and landing want. In the
cli and the clutch's other roles it does not: their image is read-only, and `bb` in a checkout stops
at `Error building classpath. … (Read-only file system)`. There every verb is `nido <verb>`, the
release's own; a checkout's own code runs in its session (`nido shell`).

### In every shell of the runtime

The image's `/etc/profile.d/nido.sh` (`resources/runtime/nido-shellrc`, also sourced from
`/etc/bash.bashrc`) sets up every interactive shell in a session or Job container:

- **Bare `git` fails loudly in a jj session worktree.** Session worktrees are non-colocated jj
  workspaces nested inside the colocated source checkout, so a bare `git` there finds no `.git`,
  walks up and silently binds to the **parent** checkout. The shell's `git` refuses whenever git's
  and jj's roots disagree (unless git's root is nested inside jj's — a nearer real `.git` is right)
  and names the jj equivalents (`jj file show -r <rev> <path>`, not `git show <rev>:<path>`).
  `command git …` is the escape hatch.
- **`NOTION_TOKEN` and `GH_TOKEN` arrive by environment.** The core reads the clutch's Notion and
  GitHub tokens from its secrets volume (`$NIDO_SECRETS`, mounted only by the core, intake, the
  dashboard and the cli) and hands each by name (`-e NOTION_TOKEN`, `-e GH_TOKEN`) to every session
  container and Job it starts; the shell reads no file. So a project's `bb notion:*` tasks, the
  `notion` CLI and `gh` — both in the image — work in an agent's shell and in a Job. Which to reach
  for first: `docs/reference/notion-access.md`.
- **`claude` and `nido work` take the account in use now.** A session container starts with the
  token of the Claude account in use then; every `claude` and `nido work` started in an interactive
  shell first asks the core for the account in use now (`nido session:claude-token`) and exports it,
  so `nido container:token:use` or a spent account reaches the next agent in a running session
  without recreating it. A command given to `nido shell … -- <cmd>` runs without the rc, on the
  token the container started with.

## Routing domain work

Nido does not redocument target-project routing. When working in a brian session, consult brian's own routing reference:

- `/nido/code/brian/docs/reference/agent-delegation.md` — which subagent owns which kind of change
- `/nido/code/brian/docs/reference/agent-ownership.md` — handoff rules between lanes
- `/nido/code/brian/CLAUDE.md` — brian's full working-model rules (read for reference; auto-load is intentionally suppressed when cwd is nido)

On the mothership `/nido/code/brian` is a checkout of brian's `main` the cutover made for nido
(step 1 of `docs/reference/cutover.md`), which nobody works in; on brian's clutch it is brian's own checkout, and
in a brian session its worktree holds the same files.

Brian's domain agents and most of its skills are mirrored under `nido/.claude/` via symlink, declared in `nido/.claude/harness.edn`, whose `:from` is `/nido/code/brian/.claude` — every link points there, so it resolves in every container of the mothership. Run `bb nido:harness:sync` to reconcile after brian ships harness changes (bring `/nido/code/brian` onto brian's newest `main` first — a fetch with credentials that reach brian's GitHub repository) — it adds new entries, prunes deletions/exclusions, and leaves any user-overridden file (real, non-symlink) untouched. Currently excluded: `dev`, `push`, `triage-bug`, `continue-ticket` (brian session/workflow plumbing nido owns). On a host checkout of nido the links dangle: nido runs only in its runtime.

## How a project lands — `:landing`

Each project declares how its workstreams land, as `:landing` on its entry in
the clutch's `<home>/projects.edn`, and nido dispatches on it in one place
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
project lands none; a raw `gh pr merge` and `nido:land` stay the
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
nido core:upgrade                             # from the cli or the host's `nido`: builds nido's main, fetched
```

The check comes before the suite because it is the cheaper refusal: `bb nido:land` runs it before it
queues for the machine's test slot, and `bb nido:test` refuses a full run in a session whose
workstream's design is not cleared to be built (a narrowed run — `:only`, `:namespaces` — is never held).

**A landing leaves the tests that start a real fukan to the nightly suite**, unless its change
touches what they exercise (review, design, the fabric ledger: `fukan-paths` in
`src/tasks/nido_land.clj`). Those test namespaces mark themselves `^:starts-fukan`, and a suite that
runs them runs them all in one shard, so it never has two fukans at once.

**No unit test may ask Docker.** `bb nido:test` puts a `docker` of its own first on every child's PATH; it
records the call and fails, and the run is red and names the call even where the test passed over it.
Stub the call, or put a fake `docker` first on the PATH the test hands its process.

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
for you. It lands only from the **mothership** clutch and refuses anywhere else — in nido's runtime a home no
`clutches.edn` registers is no mothership either; see *Clutches* below. It is what the catalog's Publish runs.
It runs the same two halves as the queue and waits for the same merge lane, so a landing by hand never overlaps a queued one.

#### The landing queue

A Land on a workstream that pushes main puts its change in the core's queue, at the place the Land
was pressed. The core moves it on by itself, with no conductor or unit turn, as Jobs running
`bb nido:land:step`, each in a container of its own on the release the core runs. A preparation
that waits for memory stands aside, so preparations never keep a landing from it:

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

**Upgrade the core onto the landing.** The core, the intake host, the dashboard and the cli all run the
clutch's release image, so a landing they are not upgraded onto changes nothing they do. No landing runs
the upgrade: it leaves one **owed**, and the core pays every landing's at once with `bb nido:land:upgrade`,
when no change is being prepared or landed; once the oldest has waited 45 minutes it no longer waits for a
quiet queue, and goes to the newest landed commit whose data is ready. That data is what the board is worked
out from: as soon as an upgrade is owed, the core has the landing's release built and its data made beside
itself (`bb nido:land:upgrade :prepare true`, no merge lane, changes land meanwhile), and no upgrade goes live
without it. Where the release's own code cannot make it, the upgrade counts as failed. The core starts it in
a verb container of its own, which outlives the core it replaces and tells the next one how it went; it
takes the merge lane, so it never overlaps a landing that is testing or pushing. One that failed is not
tried again until a newer landing. One that did not start, or was cut off before its verdict, stays owed and
is tried again after a growing wait, while landings go on; a landing in between joins it and neither the
count nor the wait starts over. After five such tries in a row it has failed, with the last one's reason
(`:max-interruptions` and `:backoff` under `:landing` in `nido.core.policy`, as a landing's own). A failed
upgrade stands on the Operations page as **Failed upgrade**, with why, and in one desktop notification,
until a release that holds the landing serves. An upgrade you run yourself meanwhile is awaited and counts
as no try: once it has ended, what is still owed is looked at again, and a landing the release then serving
holds is paid by it.

The release is built from the landed commit, out of nido's main as the core's containers fetch it
themselves, never from a checkout, and the upgrader replaces the clutch's containers onto it: kept only once
it serves and goes on from that data, else the release that ran is put back. Where the services already hold
the landing nothing moves and it counts as paid. Data deleted before the upgrade began is made again, once.
A Surface-only landing's release moves the dashboard alone; where it differs from the running core's anywhere
else, the whole clutch is upgraded onto it instead, once its data is made. By hand, `bb nido:core:upgrade` makes the data first and is refused without it;
`:without-data true` upgrades all the same, for the day the running release is the broken one, and the board
is then without rows for some minutes. A turn the core was running survives it. It prints one `land · core …` line
saying what was upgraded, or why the previous release still serves. Any other clutch follows release tags, so
it takes a landing only once `bb nido:release` cuts a tag that holds it, at its own `nido core:upgrade`. The
gates are never an upgrade's or a landing's. How it is built and who may ask for it:
`docs/reference/runtime.md`, *How a landing's upgrade is built*.

**Before you land nido outside its runtime** — the change that carries the runtime included — read
`docs/reference/cutover.md`: its *Landing nido outside the runtime*, and *The sitting* at its start. Land with
`bb nido:land` in the worktree, never the host's `nido land` and never the Land button. After the push neither
rebase `~/Code/nido` nor run `core:upgrade` on the host, and land no other nido change from it until the
mothership's host services are retired.

**A Surface-only landing moves the dashboard alone instead.** The gate classifies the arc
from the paths it changes, read against the bands `canvas/` declares
(`nido.design.footprint`): when every path is a Surface source file, a test
namespace whose requires reach Surface, or a `canvas/` file whose forms declare
only Modules realized in Surface (and the Kinds they hold) — never a resource, a
fixture or a test helper, since who reads those cannot be told from the ns forms,
and never a canvas file holding a Band, a Claim or anything else — the gate runs exactly the test namespaces whose requires reach `nido.ui.*`, and the
upgrade it leaves owed is the dashboard's alone, due at once, unless a landing that is not Surface-only is
still unpaid beside it. Paying it, the core's upgrader builds the release of the landed commit, reads for
itself whether everything outside the dashboard is what the release the core runs holds — its reading alone
decides; one that differs has the whole clutch's upgrade owed instead, naming what does — and moves the dashboard's container alone
onto it (`nido.platform.runtime/upgrade-dashboard!`). The core, intake and the cli are never stopped
and keep their release. The dashboard keeps the new release only once it serves; otherwise the
dashboard it ran is put back (it was recorded set aside before it stopped, so a move cut off is put
back by the same recovery as any upgrade), and the upgrade says the dashboard was not moved. It
prints `land · dashboard moved onto <commit> · core not upgraded`. The core's release then
names an older commit than main; it loads no Surface namespace, and the next landing that is not
Surface-only upgrades every role onto one release. `bb nido:core:upgrade :only dashboard` does the
same by hand, and is refused where the release differs; `bb nido:core:status` names each role's release, and says so when the dashboard runs
another than the core. A bring-up (`nido:runtime:up`) starts a missing dashboard on its own release.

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

A design check runs fukan through the `:fukan` alias, so which fukan
answers is whatever that alias resolves to. In nido's runtime the release image bakes the alias to
`/nido/code/fukan-pin` on the clutch's code volume, so the pin is that directory there. Every check result carries it as
`:fukan` and `bb nido:design:check` prints it: the root, the commit its jj
working copy sits on, whether that copy holds edits, and whether the root is
fukan's registered checkout (`:working-copy true`). nido reads it and never
moves it.

Pointed at fukan's own checkout, every check follows whatever is being worked
on there — an uncommitted fukan edit turns checks everywhere undecidable or
violated. So on the mothership the alias points at a jj workspace of fukan kept
for the pin, which nobody works in:

```bash
# once, in a shell of the clutch (`nido shell`, or the cli): a workspace of fukan at its main,
# outside fukan's worktrees, where the release image's :fukan alias looks for it
(cd /nido/code/fukan && jj workspace add --name nido-pin -r main /nido/code/fukan-pin)
```

**Advancing the pin** is a person's act, on purpose — after fukan lands
something a check should see:

```bash
(cd /nido/code/fukan && jj git fetch)
(cd /nido/code/fukan-pin && jj new main)   # the pin now sits on fukan's newest main
(cd /nido/code/nido && nido design:check)  # in a project's checkout: prints the fukan it ran against
```

Run the check from a registered project's checkout or worktree (in `nido shell`, or the cli with a
`cd`): from anywhere else — the cli's own `/opt/nido/src` — it answers "belongs to no registered
project — nothing to check" and names no fukan.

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

**A landing reaches sessions once the clutch runs it.** The session launcher injects nido's native
harness artifacts by listing the on-disk `.claude/` subdirectories of nido's source
(`nido-native-entries` → `fs/list-dir`, at runtime): in nido's runtime that is the release image's
copy, `/opt/nido/src/.claude/`, never a checkout. Two subdirectories are injected: `skills/` (each
native directory) and `agents/` (each native file). A skill or reviewer that is committed, pushed and
in main's tree is therefore missing from every session until the clutch is upgraded onto a release
that holds it — the upgrade a landing leaves owed does that for the mothership; any other clutch takes it at its own
`nido core:upgrade` once a release tag holds it (`docs/reference/runtime.md`, *What a clutch upgrades onto*). An upgrade builds the release from a clean export of nido's main as the upgrader
fetches it from the URL the release carries, never from a checkout on the code volume (`/nido/code/nido`
included): what a checkout holds but main does not never reaches a release.

Symptom & fix: a shipped harness skill or reviewer "missing" from sessions → `nido core:status`
names the release that runs; `ls /opt/nido/src/.claude/skills/<name>` in the cli says whether it holds
it. Not there ⇒ upgrade (`nido core:upgrade`), then re-`session:up` the live sessions (or restart the
in-session agent) so the launcher recomposes them.

**A nido-owned agent reaches every project nido drives, and a project's own `.claude/agents` is therefore not the whole roster its sessions can dispatch.** Same rule as skills: a native entry wins a name clash with the project's. Put an agent here only when it is genuinely harness-wide — a project's reviewer belongs in that project's tree.

## Session lifecycle

All session verbs take `:project <project>` plus a positional `<session>` (any order). A person's
verb in the cli is run by the core, which reaches the runtime.

- `bb nido:session:up :project <p> <session>` — make the worktree on the code volume where missing,
  bring the project's services up and make the session its copies, render its config, build its
  session image where missing, start its container (made where missing, and made again where the
  stopped one no longer matches its image, credentials or memory cap), run `:setup` inside a
  container just made, await its services, register it and write its session home. Idempotent.
  By default (`:wait false`) it returns once the worktree, the home and a registry placeholder exist; the bring-up
  continues as a detached `bb nido:session:up :wait true` in the calling container, logging to
  `<state>/logs/up.log`, and a failure there is kept like any other start failure.
- `bb nido:session:shell :project <p> <session>` — where the session's shell is; the host's
  `nido shell` runs `docker exec -it` into it.
- `bb nido:session:down :project <p> <session>` — stop the container; it, the worktree and the
  session's copies are kept.
- `bb nido:session:reset :project <p> <session>` — the "I'm wedged, fix it" button: stop the
  container, release the session's copies of its project's services, and bring it up with fresh ones.
- `bb nido:session:destroy :project <p> <session>` — remove the container, release the session's
  copies, remove the worktree, its home and its state.
- `bb nido:session:status` / `nido:session:list` — read-only.
- `bb nido:session:revive` — after a reboot, start the session containers that were up: newest
  agent activity first, admitted under the fleet's memory budget (the rest are listed as
  resumable), each one's latest conversation reopened in a tab the person's desk opens into its
  container, running `nido work :resume <id>` there; the command is always printed too, for a
  person whose desk is not running. Every start is admitted by the host as any session start is.
  `:dry-run true` prints the plan and
  changes nothing; `:only [<session> …]` picks; `:all true` ignores the budget; `:dismiss
  [<session> …]` stops offering one. A worktree with unresolved conflicts gets no
  services; its conversation runs in its container, so revive prints how to bring it up and reopen it; a conversation already running is left where it is.

### After a reboot

The runtime restarts a clutch's own containers (core, intake, dashboard, cli, both gates
and the signer — restarted unless stopped) and its project services; a session container is created `--restart no`
— the runtime never restarts it — so after a reboot it is a stopped container for `nido
session:revive`. The intake host holds every registry entry registered before the current boot
(the runtime's `/proc/stat` btime) in a casualty record at `<home>/casualties/<boot>.edn`, outside the
per-instance state root, so no reclaim deletes it. The daemon starts nothing itself: it announces —
the first banner reads "N things need your attention — M sessions to revive", and the Operations
page shows a notice with the command. Run `nido session:revive`.

A Docker daemon restart (or an OrbStack restart on the Mac) stops every session container too and
leaves the host boot as it was, so no boot's record names them. The intake host records those
apart: an entry naming a container the runtime holds stopped — stopped after the entry was
registered, and at least two minutes ago, longer than a `down` takes between stopping a container
and removing its entry — is held in a record of that stop, `<home>/casualties/stopped-<minute>.edn`,
one per minute of stops, so one daemon restart is one record. Revive offers those as it offers a
reboot's. A reboot stops the containers before the boot, so it can hold a session in both records;
it is offered once, and one revive or `:dismiss` settles it in both. A session whose entry still
names a stopped container is down, not up: its `up` is a start like any other, admitted by the host.

There is no `restart` task — use `down` then `up` (or just `up`, which is idempotent on a running
session). The dashboard's restart button is an internal UI-only path.

Sessions stay up until explicitly stopped. There is no automatic idle-suspension — bring a session
`down` yourself when you're done with it. The exception is a session the core provisioned for a
unit: the core brings it up before the unit's first turn, stops it when the unit is held, and
destroys it when the workstream closes.

Debug escape hatch: `bb nido:session:status` / `bb nido:session:list` stay scan-based and
model-independent — they work even when the workstream model is wedged.

### A turn whose agent exits

The core starts every turn and watches its process, so a turn whose agent exits is an outcome the
core records and hands to the workstream's conductor, which decides what follows. A turn that was
running when the core stopped — a restart, an upgrade, a crash — keeps running in its own Job
container, and the core that starts takes it back (`adopt!`) and records its outcome when it ends. Only
an Attempt that ran inside the stopped core's own process (none does in the runtime) or a run directory
a core before the factory design left is ended, recorded failed (its launcher gone), and handed to the
conductor.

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
idle: in its container, any process that is no declared service of it (a shell, a remote editor's
server, an agent), nor something nido itself is asking in there, such as a health check (a setup step at
work does count), and a connection to its nREPL; an open dashboard chat of it; and in any other
container of the clutch, a Job's or the cli's, a process standing in the worktree or the session home.
The core reads this inside each container (`nido.platform.occupancy`), and never takes what it could not
read for nobody: such a try has failed, and counts as one (below). A session found occupied is looked at
again every five minutes, for as long as it is; it counts as no failure and wakes nobody. Once a rebase
has been held back for an hour, for this or any other reason, the workstream's row on the board says since
when and why. Another jj workspace standing on the arc is held to the same rule. Uncommitted edits are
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

Every session start that throws — `session:up`, the TUI or dashboard, a reply re-hydrating a parked session, a Run's spawn — is kept under `<home>/failures/` with its error chain, its service logs and on whose behalf it ran. `bb nido:recovery:failures` shows them. Within seconds the intake host records each one in the core, on its project's recovery journal (`:start-failure`, without the logs), which is what the dashboard reads. The process whose start failed may not reach the core, so the one watching what is kept records it.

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

`session:up` writes `<home>/sessions/<project>/<session>/` with the agent-discoverable files
described in **Working model**, from the services the session's up recorded
(`<state>/services.edn`). Everything is regenerated each `up` (idempotent) and removed on
`session:destroy`.

## Reclaim / cleanup

`bb nido:reclaim` lists per-session state dirs under `<home>/state/` that have no matching registry
entry; re-run with `:force? true` to delete. The coordinator daemon also reclaims orphans
automatically: once per hour (and on the first tick after startup) it deletes untracked state dirs
older than a 1h grace window — a session's state dir exists for its whole bring-up *before* its
registry entry is written, so a freshly-untracked dir may be a live bring-up, not garbage. Tuned via
`:reclaim-interval-ms` / `:reclaim-min-age-ms` in `nido.boot.intake/defaults`. The manual
`bb nido:reclaim :force? true` has no grace window — only run it when no session is mid-bring-up.

The intake host also deletes, hourly, what a fukan check printed once it has been finished for a day (`launch/jobs/…/out`); the rest of its record stays. Tuned via `:outputs-interval-ms` / `:outputs-keep-ms` in `nido.boot.intake/defaults`.

## Coordination: the core

One daemon, the **core**, is the single writer of coordination state. Each
workstream it holds has a conductor, and each piece of work on it is a **unit**
with its own session, which the core provisions before the unit's first turn. A
turn is an agent run the core starts and watches; an agent asks the person
through the core, and the ask halts its turn until it is answered. Nothing runs
while idle: a conductor turn is woken only by something in its inbox. Work
records — the ledger — stay in the workstream files; the core keeps its own
state in its log, `<home>/core/murmur.db` (with `control.db` and `blobs/` beside it).

A clutch runs as seven long-lived containers on nido's runtime, each run from its image's content id
(`docs/reference/runtime.md`, *A clutch as containers*, has the full list with their networks):

- **core**: the daemon, on the socket `<home>/core/core.sock`.
- **intake**: the triggers and sources. Each arrival becomes
  core commands — a spawning fire opens a unit whose first turn is the trigger's
  skill; a queue-mode fire waits at `:incoming` until a person promotes it.
- **dashboard**: `bb nido:ui`, published on the host at `127.0.0.1:<port>`. It renders the core's
  feed, and its answer, withdraw and hold actions are core commands.
- **cli**: where a person's verbs run (`nido <verb>` on the host forwards into it).
- **gate**: nido's Docker gate, the only way the core, intake, the upgrader and a verb's container reach
  the runtime; only the core and the upgrader act on the clutch's own containers through it, or
  create one that mounts the secrets volume, the control volume (a verb's container its `images/`
  alone) or the cutover's history (each root exactly, never a path below it).
- **ci-gate**: the same gate in CI mode, which sessions and CI Jobs reach.
- **signer**: an ssh-agent holding the clutch's signing key, which signs every commit made in the
  clutch (`docs/reference/runtime.md`, *Who signs*); on no network.

The upgrader (`nido-<c>-upgrade`) and every Job and session container come and go; none of them is
one of the seven.

```
bb nido:runtime:up / down   # bring the clutch's containers up / remove them (from the host's runtime)
bb nido:core:status         # which release runs, whether it answers on its socket, whether the signer signs
bb nido:core:upgrade        # gated replacement onto nido's main's release image (or :image sha256:<id>); restores the previous one if it does not serve
bb nido:core:upgrade :only dashboard   # move the dashboard alone; refused where that release differs from the core's outside the dashboard
bb nido:runtime:gates:replace  # from the runtime's HOST only: the gates and the signer onto a release of a checkout you name
bb nido:runtime:signer:key  # from the runtime's HOST only: the public half of the clutch's signing key
bb nido:coordinator:status  # the intake host's heartbeat, halt and breaker state
bb nido:halt / bb nido:coordinator:resume   # stop / restart intake
```

`bb nido:core:install|start|stop` refuse, naming `bb nido:runtime:up`: the runtime's restart policy
is what keeps the services running.

**A container reads its release once at start**, so editing code changes nothing it does until it
is upgraded. `bb nido:core:upgrade` builds the release image of nido's main from a clean export
(or takes `:image sha256:<id>`) and replaces the clutch's containers onto it (`docs/reference/runtime.md`, *Upgrade by image*), which
is what the upgrade a landing leaves owed does for the mothership.

### Clutches

A **clutch** is a named nido instance with its own home and a disjoint port band. In nido's
runtime every clutch of the machine shares one **machine volume**, `nido-machine`, mounted at
`/nido/machine` in every container of every clutch: the homes are `/nido/machine/homes/<name>`, and
`/nido/machine/clutches.edn` lists them (`nido clutch:list`), with the mothership, the remotes and
which clutch owns each Slack source. The machine-wide admission gate and test slot live there too,
so two clutches on one machine admit against each other. The gate is one directory per gate
protocol version (`admission/gate-v2`): releases that declare different versions
(`nido.platform.admission/gate-protocol`) do not see each other's starts. `bb nido:runtime:up` registers a clutch in
that list where it is not (the first registered is the mothership), so every role resolves its
clutch and none reads as a legacy home. `NIDO_HOME` names a
clutch's home, and a session home's hooks and briefing commands carry it, so
they run against their own clutch whatever the agent's environment holds. The
first clutch registered is the **mothership**: it holds the nido project and lands
nido. (`bb nido:clutch:adopt` is the host-era verb that turned a legacy `~/.nido` into the
mothership; in the runtime `runtime:up` registers it.) `bb nido:clutch:split :name <c> :projects [...]`,
which moved a project group into a new clutch, refuses for a clutch whose core is on its Murmur log —
every clutch in the runtime — before it changes anything. Other clutches reach the mothership only through **phonehome**
(`bb nido:phonehome`): a recovery's nido defects, and a nido defect a person reports
with their words under `:asked` from outside every turn. A clutch still on a
release from before the improvement sweep was retired may phone home a daily
report; the mothership acknowledges it and drops it unread. Each Slack source has exactly one owning clutch; an intake
host never starts a source another clutch owns.

**A mothership on another machine.** The mothership may run on a different
machine than the other clutches. That machine's `clutches.edn` lists it as usual,
plus `:remotes [{:host <ssh host> :machine <machine directory there> [:volume <its machine volume>]}]`,
the machines whose clutches phone it home — `:volume` where that machine runs nido's runtime, whose
machine directory is a volume: the fetch then runs in a short container there holding it. Each of those machines lists no local
mothership. Instead it has `:mothership {:host … :home …}`, so `:mothership?` is
false for every clutch there. The checks that ask "is this the mothership"
(landing nido, registering the nido project) refuse there
as they do in any other clutch. Phonehome stays a local write: a clutch whose
mothership is remote spools into its own `<home>/phonehome/outbox/`. The
mothership's intake fetches every remote's outboxes over ssh on each pass
(`ssh -o BatchMode=yes <host>`, so the mothership's machine must reach the
others without a prompt; the reverse is never needed). In the runtime the intake container's HOME
is a tmpfs of its own with no `~/.ssh`, so the ssh setup is the clutch's credentials, read from its
secrets volume: `nido-ssh-config` (the only config read — where a host alias such as `devbox`
resolves to an address the runtime reaches), `nido-ssh-key` (the only identity) and
`nido-ssh-known-hosts` (learned on first contact where absent). Step H5 in
`docs/reference/cutover.md` stores them. The image runs `ssh` under nss_wrapper (`resources/runtime/nido-nss`) for a
uid its `/etc/passwd` does not name — the Mac's 501 — since OpenSSH refuses one with no entry. It publishes each message
into its inbox, skipping an id already in `inbox/` or `received/`, and only then
deletes it from the outbox.

**Test runs with memory of their own.** A CI Job, and a session's own command, starts its
containers through the CI gate, so no Enclosure of nido's holds them. A project's `session.edn` declares such a run as a project-command with
the most its containers use together, measured once:

```clojure
:project-commands
{:unit-tests {:cwd "{{session.worktree}}" :cmd "bb ci:unit" :memory "8g"}}
```

`nido run unit-tests -- --focus some.ns-test`, from anywhere in the session, waits until the machine has
room for all of it, saying so on stderr, then runs the command with those arguments and holds the room
until it ends. A command that runs as a CI Job asks once: its `:memory` is that Job's request. The size
is reserved, not enforced: Docker stops only what the project's own scripts give a limit. In a session's
Claude, and in every turn the core runs, the commit gate refuses the bare `bb ci:unit` and names the verb;
a script file that runs it is not seen, and a Codex has no such gate. The hook is written with the
declarations of that moment, so after adding one upgrade the core and `up` the sessions.
`bb nido:admission:status` lists what is held and what waits.

**Where an out-of-memory kill lands.** The runtime's kernel enforces every cap, on the Mac (OrbStack's
VM) as on Linux. Every Job — a core Attempt, a fukan check, a test suite — runs in a container of its
own with a hard `--memory` cap (12G by default), a `--pids-limit`, `--oom-score-adj 900` and, where the
runtime offers it, the cgroup parent `nido-jobs.slice`, so a runaway Job dies alone. A session's
container runs at `--oom-score-adj 200` under `nido-sessions.slice`. The clutch's own containers carry
no cap.

### Working inside nido's runtime

- **You run in a container.** `localhost` is that container alone. Your session's REPL, its project's
  services and its app are reached by the names, ports and exports the briefing gives — a service of the
  project is `<name>.<project>` on the clutch's network — never by `docker exec` and never by starting
  another of your own. A turn's Job runs in the session's image on the same network and uses the same names.
- **What lasts is on a volume**: the worktree, the session's home and state, its copies of the project's
  services, the agents' conversations. Anything else written in the container, `/tmp` included, goes when
  it is made again.
- **Docker is not yours.** A Job reaches no Docker; a session and a CI Job reach the CI gate alone, which
  manages only the `ci-*` containers, networks and volumes they made. A client the gate refuses is
  answered by name: do not look for another way to the runtime. What needs a container of nido's asks the
  core, through nido's own verbs.
- **Every commit is signed by the clutch's signer.** With the signer down `jj` and `git commit` fail,
  naming it; `nido-sign --check` says whether it signs. Never turn signing off to get past it. A CI Job has
  no signer, by design.
- **Credentials come by environment.** Never put one in an argv or a file. A session gets a changed GitHub
  or Notion token, committer or memory cap with its next container: a `down` and an `up`.
- **A Job has a hard memory cap** and is killed alone when it passes it.
- **Not yours to do**: replacing a gate or the signer, bringing a clutch up or down, a cutover's step. Those
  are the person's, from the runtime's host.

**nido does not come back ten minutes after an upgrade.** The dashboard does not answer or stands still, or
`nido core:status` says the core does not serve. On the runtime's host, once `docker ps --filter
name=nido-<c>-upgrade` lists nothing and `docker ps -a --filter name=nido-<c>-core-prev` lists the old core:

```bash
docker rm -f nido-<c>-core
```

Remove nothing else. Within five minutes intake puts the old core back and starts it, and that core recovers
the rest of the upgrade. If no core is back after five minutes, run `bb nido:runtime:up`. While the upgrader
still runs, wait for it: it puts back what does not serve itself.

Two documents hold the rest:

- `docs/reference/runtime.md` — read it before you change or repair how nido runs its containers: volumes,
  networks, gates, listeners, service declarations, upgrades, accounts, credentials, signing.
- `docs/reference/cutover.md` — read it before landing the change that carries the runtime, and before any
  step that moves a clutch into the runtime or back to its host.

### Measuring the machine — Metrology

Metrology and admission read one Linux path: the runtime's cgroup v2 tree, mounted read-only into the
core and intake containers at `/nido/host-cgroup`, and the runtime's `/proc` (on the Mac that is
OrbStack's VM, the machine nido runs on). A unit is a container, recorded under its name: a Job's
container is named by its Enclosure id (`nido-ctr-<nonce>`, labelled `nido.enclosure`/`nido.attempt`;
its Job's AccountingRow says whose it was), a session's `nido-<c>-<p>-<s>`, and the clutch's own
`nido-<c>-<role>`. `nido.platform.enclosure/owner-of` reads a class and Owner back from an id where
the id names one, and `nido.platform.process/scope-owner` still reads the scopes older releases
placed from the history metrology holds.

The intake host runs the **collector** on threads of its own, beside its loop and outside the halt:
a `:fast` pass (the host and every container of the clutch, found in the cgroup tree by its id) every
15 s, `:jvm` every 60 s, `:dirs` every hour. It appends to the store at `<home>/metrology/` — raw
points kept 48 h, 1-minute buckets 14 d, 1-hour buckets 400 d, plain TSV — and records each unit's
appearance and vanishing from the `:fast` passes. OrbStack's VM has no PSI, so `:host` memory
pressure is absent there.

```
bb nido:metrology:show                                        # every unit held now, its last values
bb nido:metrology:show :unit host :metric :host/load1          # last, p50, p95, max over 1h, and the tier
bb nido:metrology:show :unit <container> :metric :unit/mem-bytes :window 6h
```

Metrology measures named units and knows nothing of work; joining a unit's series to its run or
workstream is a reader's job.

**Admission** decides in the runtime on the same readings: a start waits until the host's memory
and its pressure leave room for the kind's peak; the session fleet's memory budget admits session
starts and revives. Its log and census are on the machine volume (`<machine>/admission/{log,census}`,
shared by every clutch of the runtime), and each
admission records the container that took it, so a lease whose container no longer runs is read as
released. Starts are admitted by class (a person's, a unit's, the background's), then by arrival. The
first in line, waiting on work that will end, holds the rest back; one that only running sessions keep
out keeps its place and lets the starts that fit go ahead, and the board and `nido admission:status` name those
sessions: bring one down to let it in. A start larger than the host could give with nothing else running is refused at
once, with the figures. A kind of start with no measured cost asks for its whole memory cap, and is said to be unmeasured.

### Where tokens and wall clock went — Spend

The collector also runs an **:agents** pass every 60 s, in one clutch per machine (the first its
clutch registry lists): it reads Claude Code's transcripts (subagents'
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

Triggers live at `<home>/projects/<project>/triggers.edn`; envelopes hit
`<home>/coordinator/queue/` (`<home>` is the clutch's home, `/nido/machine/homes/<c>` in the runtime).

**Autonomous sources (Stage 5):**

```
bb nido:notion:auth:set                # store Notion Personal Access Token (PAT) in the clutch's file backend
bb nido:notion:auth:check              # confirm token presence
bb nido:slack:auth:set                 # store Slack bot token (xoxb-) in the clutch's file backend
bb nido:slack:auth:check               # confirm token presence
bb nido:coordinator:source:list        # one row per source-instance on disk
bb nido:coordinator:source:reset :type notion-view :database <id> :view <name> :poll <dur>
                                       # clear an open breaker
```

A trigger with `:source {:type :notion-view :database "..." :view "..." :poll "5m"}` polls the database every 5 minutes and emits one event per row that newly enters the view. The first poll seeds the snapshot and emits nothing. Status shows per-source health under a `Sources:` section; breakers open after 3 consecutive failures (or immediately on 401).

A trigger with `:source {:type :slack-channel :channel "C..."}` hears a Slack channel's top-level messages as message events of the daemon's one Socket Mode connection (below) and delivers one event per new message, identified by channel and `ts`. It reads channel history only to catch up — when it starts and whenever the connection opens again — from its persisted `ts` cursor; with no cursor it starts at the present and does not replay channel history. Each new message auto-fires a triage session; the verdict stays in nido's ledger (no Slack/Notion writeback). The bot token needs `channels:history` (public) or `groups:history` (private) scope, the bot must be a channel member, and the app must subscribe the bot to `message.channels` / `message.groups`.

**Every source is push-shaped.** The intake host starts each configured source instance on `deliver!` and stops it; it never calls into one on a timer. A platform that cannot push to the daemon (Notion, GitHub — their webhooks need a public URL) is polled by a poller inside its adapter, which owns the cadence, a persisted cursor and the one half-open breaker. `deliver!` admits each event once per (source-config, event id), so a redelivery, a reconnect or push beside poll fires a trigger at most once; a malformed event is kept under `<home>/coordinator/quarantine/`.

**Owl-gated Slack thread intake (`:slack-events`).** A person drops an `:owl:` on any message — top-level or a reply — in any channel, public or private, that the bot has been **added to by hand** (it never joins anything itself). That starts one `triage-slack` session for the whole **thread**: it reads the transcript (root first, every reply, each under its author's display name) and concludes one or more tickets, each a bug or an improvement, or a doubt about the thread. Each ticket gets a workstream of its own, is filed at *Needs verification* and linked in the thread, and waits at its own gate (Apply starts its drive; Dismiss closes it); the thread's workstream closes once it has handed them on. A doubt is posted in the thread and parks on the thread's workstream, where Reply overrides it. A thread nido already has a workstream for is never triaged again.

The source is **push**, not a poll: the daemon holds one Slack **Socket Mode** connection, shared by every Slack instance, acks an envelope only once its event is durably queued, reconnects with backoff, and opens its breaker on an auth refusal. Reactions made while the connection is down are not recovered — `bb nido:coordinator:status` shows "not connected … since …" under Sources. Trigger, in `<home>/projects/brian/triggers.edn` (`:enabled? false` hears the source and fires nothing — flip it to switch the intake on):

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

Slack app setup: turn on **Socket Mode** and make an app-level token with `connections:write` (store it with `bb nido:slack:app-auth:set`, check with `bb nido:slack:app-auth:check`); subscribe the bot to the **`reaction_added`** event (and `message.channels` / `message.groups` for a `:slack-channel` trigger); bot scopes `reactions:read`, `channels:history`, `groups:history`, `users:read`, `chat:write` (plus `reactions:write` for the 👀 pickup ack). Then `nido core:upgrade` to restart the intake host onto it.

**Working with triggers/runs:**

```
bb nido:trigger:fire :project brian <name> :<key> <value>
bb nido:runs:list / bb nido:runs:show <id>
```

Or in the TUI: the spine board lists workstreams by stage — `↵`/`o` opens a workstream's session, `i` inspects its sessions (autonomous runs show on the autonomy axis), `n` starts a new one-off, `p`/`P` promote (default / pick-a-stage), `d` marks done, `tab` cycles the origin filter, and `s` opens the ops overlay (halt / clear breaker / fire / pickup).

### Classification-facet sub-queues

The TUI board can slice an origin (Notion) into composable sub-queues by durable
ticket classifiers. Add `:facets ["App Domain" "Type"]` to a project's
`<home>/projects/<project>/notion-views.edn`; the board then shows two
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
anything else is a first fire. A closed or deactivated owner settles it. Retry state lives under `<home>/coordinator/retry/`. A skill may register a
settled? predicate reading nido's own records; `:triage-bug` does (a standing verdict, or a ticket
status past investigating).

**Safety brakes:** per-trigger circuit breaker (`:limits.max-failures`, default 3) and the kill switch (`bb nido:halt` + `bb nido:coordinator:resume`), which stops intake. On the TUI, `s` opens the ops overlay: `h` halts, `c` clears a breaker, `f` fires a trigger.

**Restart recovery:** the core keeps every turn and attempt in its store, so a core that starts again takes back the turns still running in their own Job containers and records each one's outcome when it ends (any other is ended and recorded failed for its conductor to act on), and makes again any session bring-up a kill interrupted.

Full design: `docs/superpowers/specs/2026-05-13-nido-coordination-layer-design.md`. Skill conventions: `docs/skill-conventions-for-triggers.md`.

Cron / GitHub sources remain future work.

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

Specialist agents live in `.claude/agents/`. Most domain agents are borrowed from brian via symlink into `/nido/code/brian/.claude/` (*Routing domain work*, above) — `datastar-dev` points at brian's, and `dev-rules.md` is symlinked too so its `@.claude/dev-rules.md` import resolves correctly. Native nido agents (`architect`, `lane-comments`) live alongside the symlinks.

When a task falls inside an agent's domain, delegate to it via the `Agent` tool rather than doing the work directly — it carries domain rules and tooling the main agent does not.
