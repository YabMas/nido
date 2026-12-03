---
name: fix-nido-defect
description: Repair a nido defect a clutch phoned home — a session recovery's diagnosis, or a person's report sent at their request. Fired in the mothership by the nido project's built-in :phonehome-defect trigger; reproduces the defect from what the message carries, fixes it in nido's source and lands it through bb nido:land — the only clutch that may.
---

# fix-nido-defect skill

> **Harness-side skill, owned by nido.** Fired in the mothership by the nido project's built-in `:phonehome-defect` trigger, one workstream per defect message a clutch phoned home.

The event carries `{{event/origin}}` (the clutch that sent it) and `{{event/body}}`. The body says
which of two kinds of defect message it is:

- **A recovery's diagnosis** — sent by a clutch's `/recover-session`. It names the cause, the failed
  sessions' error chains, the release the clutch ran and the evidence the recovery used. The origin
  clutch **holds** that cause: its failed sessions stay failed until it runs a release that fixes
  it, and it does not restore them itself.
- **A person's report** — its body opens *"Reported at the person's request"*, quotes the person's
  words (`The person asked: "…"`), and names the origin clutch and its release, then what the
  operator found. It was sent because the person asked, from the operator chat or their own shell.
  It **holds nothing** in the origin clutch: no session is kept failed and no recovery waits on it,
  so do not look for a held cause or failures to restore. Read the person's words for what they
  saw; the rest of the body is the operator's account of it.

## 1. Understand the defect

```bash
echo '{:phase :investigating :note "Reading the phoned-home defect"}' > _run-status.edn
```

Read the body whole, and tell which kind it is (above). Find the cause in nido's source at the
**release the body names** and
check that it is still there on `main` — a defect `main` already fixes is closed with a note naming
the commit, since the origin clutch picks the fix up at its next `bb nido:core:upgrade`.

## 2. Fix it

Work in this workstream's worktree. A fix carries the test that fails without it. Follow
CLAUDE.md's *Landing work — no pull requests*: one layer per commit with its brief, `bb nido:test`
green before it lands.

## 3. Land it

```bash
bb nido:land
```

Only the mothership lands nido, and this workstream runs in it. `nido:land` upgrades the
mothership's own services; the origin clutch takes the release when its own `nido:core:upgrade`
is run — say so, naming the origin clutch, in the closing note. Do not run another clutch's
upgrade.

## 4. When it cannot be fixed here

A defect that needs a person's decision parks with an ask naming the decision. One that cannot be
reproduced from what the message carries records a blocker saying what was missing — for a
recovery's diagnosis, so the recovery skill can be taught to carry it; for a person's report, so
the person can be asked for it.
