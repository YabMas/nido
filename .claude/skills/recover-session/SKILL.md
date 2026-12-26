---
name: recover-session
description: Recover sessions that failed to start. Fired by every clutch's built-in :session-recovery trigger, once per cause of the clutch's kept start failures. Diagnoses the cause as a nido defect, a project defect or a one-off; phones a nido defect home to the mothership, opens a PR for a project defect, remediates a one-off; then restores every failed session it can and what was waiting on it. Fully autonomous; parks only when restoring would destroy shared or uncommitted state.
---

# /recover-session

> **Harness-side skill, owned by nido.** Fired by the `:session-recovery`
> trigger every clutch's intake host declares for itself (`:source {:type
> :session-failure}`), filed under the project of the cause's earliest failure.
> Recovery repairs state and runtime in place; it never changes nido's source.

One or more session starts failed with the same cause. nido kept each failure —
the error chain, the tails of the services' logs, what was being started and on
whose behalf — and fired you. Your job, in order: find out **why**, repair it,
and **bring every one of those sessions back**. Nobody is watching; the safety
comes from the verbs below refusing what you must not do, and from the rules
you do not relax.

## The rules that are not yours to relax

1. **Diagnose before you act.** `nido recovery:restore` refuses for a run
   that has recorded no `:session-diagnosis`, and a recovery run that ends
   without one is failed whatever it reports.
2. **You never push, and you never change nido's source.** A defect in nido's
   source is the mothership's to fix: you phone it home (§5) and leave the
   sessions it failed failed. `jj git push` is not yours to run.
3. **You never land in a target project.** A defect in brian (or any project
   nido drives) ends in a ready-for-review PR in that project. Merging it —
   locally, with `gh pr merge`, or with `nido ship` — is not yours.
4. **Destroy only what belongs to the failed session.** You may clear a failed
   session's own container, its own copies of its project's services
   (`nido session:reset`), or recreate its own worktree when `jj st` there
   shows no changes. You may NOT refresh or advance a project service (its data
   or template is every session's), touch another session, or
   discard uncommitted work anywhere. If restoring needs any of that, **park**
   (§6). The core holds you to the first half: it lets this run `reset`,
   `down` and `destroy` exactly the sessions the payload's `Sessions:` names
   (every session the cause failed to start) and their probes (§3), and
   refuses any other session but an `up`.
5. **Paths.** Your cwd is a nido worktree. Write the status file and artifacts
   to the absolute paths your instructions name — a relative `_run-status.edn`
   or `artifacts/` lands in the worktree and gets committed.
6. **Never `git`.** jj workspaces nest inside colocated repos; bare `git` binds
   to the parent. `jj st`, `jj log`, `jj diff`, `jj file show -r <rev> <path>`.

## 1. Say you have started

Your instructions name this run's status file and artifacts directory. Write
`{:phase :investigating :note "Reading the kept failures"}` to the status file.
This run has no workstream: what it does is recorded on the run itself, by
`nido run:record` and the recovery verbs, which find the run from the turn
they are called in. `<project>` below is the project this run was fired under —
`{{event/project}}` in the payload, the project of the cause's earliest owed
failure. The clutch has one built-in recovery trigger, and one source runs it
over the kept failures of every project the clutch registers. A cause may
therefore cover failures of more than one project. Read each failure's own
project from `nido recovery:failures`, and don't assume they all share
`<project>`.

## 2. Read the evidence

The payload names the cause and every failure it covers. Read them whole:

```bash
nido recovery:failures :cause <cause>
```

Each failure shows what was started (`:verb`, `:session`, `:project`, `:opts`),
on whose behalf (`:origin` — a person, a Run, a reply resuming a parked Run, or a unit
the core provisioned, `{:kind :unit :ws :unit}`),
the exception chain outermost first (the innermost cause is usually the real
one), and the log tails captured at the moment it failed. The instance's own
logs may already be gone — a failed Run is torn down at once — which is why the
record carries them.

The same listing shows earlier recoveries of this cause — runs, and workstreams
from before runs — and what they concluded. Read those before deciding: a cause that was "a one-off" three
times is not a one-off.

## 3. Find the cause

Go to the code that threw — nido's source for the session substrate
(`src/nido/session/**`), the project's own config and code for what nido ran
on its behalf. Then look at the environment as it is **now**, not as it was:

- `nido session:status :project <p> <session>` — is it already up again?
- `nido session:containers :project <p> <session>` — the state of the session's
  container, its project's service containers and any verb container working
  on it, as the core reads them (you reach no Docker yourself);
  `nido session:containers :project <p>` lists every one of the project's. The
  services' logs are under `<state>/logs/`.
- `jj log` in the project repo — did main move under the session?

When the failure is not obvious, reproduce it with a probe session you own and
destroy afterwards: `nido session:up :project <p> <failed-session>-probe-<n> :wait true`
(`<n>` letters and digits), then `nido session:destroy :project <p>
<failed-session>-probe-<n>`. The core counts a session named so as this run's
own; a probe named any other way can be brought up but not destroyed, and
leaks its container and its service copies.

Classify, by what would have to change for it never to happen again:

| verdict | the cause is | the fix lives in |
|---|---|---|
| `:nido-defect` | nido does the wrong thing in a state a working system reaches — a race, a wrong ordering, an unhandled case | nido's code, landed on main |
| `:project-defect` | the project's code or build is broken — a migration that cannot apply, a dependency that does not resolve | the project's repo, as a PR |
| `:one-off` | an environment state that clears or can be cleared — a stale pid, a port an orphan holds, a network timeout, two starts racing for a resource once | nothing in code; remediation |

If it is both — a project defect nido handles badly — pick the one whose fix
makes the session start, and file the other (§8).

## 4. Record the diagnosis

```bash
cat > <run-artifacts-dir>/diagnosis.edn <<'EDN'
{:failures ["<failure-id>" …]           ; every failure the payload named
 :verdict  :nido-defect                 ; | :project-defect | :one-off
 :cause    "what went wrong, in a sentence a person reads cold"
 :evidence ["the log line, file:line or observation it rests on" …]
 :remedy   "what you are about to do about it"}
EDN
nido run:record :project <project> :kind session-diagnosis :file <run-artifacts-dir>/diagnosis.edn
```

A recovery run that ends without recording one is failed whatever its status
file says, and its cause is fired again after a delay.

## 5. Repair, by class

### A nido defect

The fix is not yours to write: nido's source is changed only in the mothership,
which holds the nido project. Record the diagnosis with `:verdict :nido-defect`
(§4), then phone the defect home:

```bash
nido phonehome :kind defect :body "$(cat <run-artifacts-dir>/defect.md)"
```

`nido:phonehome` acts for your recovery run — the run your turn runs in (its
`NIDO_CORE_WORK`); it takes no run option and refuses outside a turn. It records a `:session-phoned-home` on the run first —
your cause's owed failures, the release your clutch runs and the defect with the
id it is sent under — and sends nothing unless that is written; if the send is
cut off after it, the clutch's intake host sends it again from that record. Do
not record a `:release` yourself, and do not treat the diagnosis as the
hand-off: only that record holds the cause.

`defect.md` leads with what failed, for whom, and why — the failure ids, the
innermost error, the file:line it rests on — so the mothership's fix-nido-defect
session can act on it cold. Then **do not restore** those sessions: they stay
failed until a release fixes it. The recovery source holds the cause while your
clutch runs that release, so it is phoned home once per release, not on every
delay. Finish (§7) saying the defect was phoned home.

### A project defect

Fix it in a jj workspace of the project's repo — not a nido session, whose
start may be the thing that is broken:

```bash
cd <project-dir> && jj git fetch
jj workspace add ../<project>-recover-<slug> -r main@origin
```

Run the project's own focused tests, push a branch, and open a **ready** PR
(`gh pr create -R <owner/repo>`) whose body leads with the failed starts it
answers. Record it: write `{:url "<url>" :title "…"}` to
`<run-artifacts-dir>/pr.edn` and `nido run:record :project <project> :kind
pr-opened :file <run-artifacts-dir>/pr.edn`. Forget the jj workspace when done.

Then find a way the failed sessions can start without the fix merged, within
rule 4 — typically `nido session:reset`, which gives a session fresh copies of its project's
services. If there is none, park (§6) naming the PR.

### A one-off

Remediate within rule 4 and say in the diagnosis what you cleared. Nothing to
change in code.

## 6. Restore

```bash
nido recovery:restore
```

It covers every still-owed failure of this cause, starts each session a person
was working in, here in its own process, withdraws a start that was made for a
Run or a reply's turn (the core ended that turn failed; nothing is left to
continue), and records one outcome per failure on this run. A failure recorded
restored or withdrawn is settled; it says whether anything of the cause is still
owed.

A `not-restored` outcome names the new failure its attempt left. Read it (§2):
either your repair was incomplete — repair and restore again — or restoring
needs something rule 4 forbids. Then **park**:

```bash
cat > <run-artifacts-dir>/blocker.edn <<'EDN'
{:summary "what failed, what you found, what you did"
 :needs   "the one thing a person must decide, as one question ending in ?"
 :recommendation "<the answer your reasoning supports, and why — omit unless you genuinely hold one>"
 :after   "<what happens once the person answers: what runs next, what waits>"
 :options [{:label "…" :summary "…" :consequence "…" :recommended? true}
           {:label "…" :summary "…"}]}
EDN
nido run:record :project <project> :kind blocker :file <run-artifacts-dir>/blocker.edn
```

then write `{:phase :complete :note "parked: …"}` to the status path and stop.
A run has no one to wait for: it ends there, the Operations page shows the
cause as needing a person, with your blocker, and the cause is fired again only
after the paced delay — a later recovery reads your blocker in §2.

## 7. Finish

Write `{:phase :complete :note "<verdict> · <what you did> · <n> restored"}`.
Nothing else settles a failure: only a restore's recorded outcome does.

## 8. File what you did not fix

A second defect, the other half of a both-sided cause, a brake that should have
caught it:

```bash
nido followup:add :project nido :title "…" :kind bug-found-not-caused \
  :reason "…" :decay compounding :cold-start cheap :effort S
```
