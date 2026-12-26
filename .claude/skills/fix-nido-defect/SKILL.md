---
name: fix-nido-defect
description: Repair a nido defect a clutch phoned home — a session recovery's diagnosis, or a person's report sent at their request. Fired in the mothership by the nido project's built-in :phonehome-defect trigger; reproduces the defect from what the message carries, fixes it in nido's source and works on until the fix is ready to land. Landing waits for the person's Land.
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

Read the body whole, and tell which kind it is (above). Find the cause in nido's source at the
**release the body names** and
check that it is still there on `main` — a defect `main` already fixes is closed with a note naming
the commit, since the origin clutch picks the fix up at its next `nido core:upgrade`.

## 2. Fix it

Write down the goal yourself, from the message: it needs nobody's approval. You may replace a goal
an agent of this workstream wrote (`:supersedes`, saying why) as long as the person has not approved
it. Replacing one they wrote or approved, or adding a second, is theirs to decide; ask them.

Work in this workstream's worktree. A fix carries the test that fails without it. Follow
CLAUDE.md's *Landing work — no pull requests*: one layer per commit with its brief, `bb nido:test`
(the worktree's own code: in nido's own worktree `bb nido:*` runs it, where `nido <verb>` runs the release)
green, then the implementation review until it passes and the QA it owes.

## 3. Stop at ready to land

The work ends here: **ready to land, waiting for Land**. Say so and end the turn. Landing is the
person's, for nido's own repairs as for any other work: nido offers them its Land button once the
review has passed and QA is settled, so do not ask whether to land, and do not land. For a
recovery's diagnosis, say that the origin clutch's sessions stay failed until the fix has landed
and that clutch runs it, so the person can weigh it.

Once they have pressed Land, nido lands the change itself, with no turn of yours. It starts one
only when the landing finds the change needs work, and says what. In that turn, do that work, see it
green and reviewed again, then put the change back in the landing queue from this workstream's
worktree:

```bash
nido workstream:pr:land
```

nido lands without a pull request, so the verb takes no `:pr`. Never run `nido land` yourself —
the commit gate refuses it in every turn, granted or not.

Only the mothership lands nido, and this workstream runs in it. The landing leaves an upgrade owed,
and the core puts the mothership's own services onto it by itself; the origin clutch takes the
release when its own `nido core:upgrade`
is run — say so, naming the origin clutch, in the closing note. Do not run another clutch's
upgrade.

## 4. When it cannot be fixed here

A defect that needs a person's decision parks with an ask naming the decision. One that cannot be
reproduced from what the message carries records a blocker saying what was missing — for a
recovery's diagnosis, so the recovery skill can be taught to carry it; for a person's report, so
the person can be asked for it.
