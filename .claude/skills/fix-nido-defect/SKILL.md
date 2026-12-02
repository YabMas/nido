---
name: fix-nido-defect
description: Repair a nido defect another clutch phoned home from a session recovery. Fired in the mothership by the nido project's built-in :phonehome-defect trigger; reproduces the defect from the diagnosis the message carries, fixes it in nido's source and lands it through bb nido:land — the only clutch that may.
---

# fix-nido-defect skill

> **Harness-side skill, owned by nido.** Fired in the mothership by the nido project's built-in `:phonehome-defect` trigger, one workstream per defect another clutch's `/recover-session` phoned home. The clutch that sent it holds the cause until a release that fixes it runs there; it does not restore those sessions itself.

The event carries `{{event/origin}}` (the clutch whose session starts failed) and `{{event/body}}`:
the diagnosis that recovery recorded — the cause, the failures' error chains, the release it ran,
and the evidence it used.

## 1. Understand the defect

```bash
echo '{:phase :investigating :note "Reading the phoned-home defect"}' > _run-status.edn
```

Read the body whole. Find the cause in nido's source at the **release the diagnosis names** and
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
reproduced from what the message carries records a blocker saying what was missing, so the
recovery skill can be taught to carry it.
