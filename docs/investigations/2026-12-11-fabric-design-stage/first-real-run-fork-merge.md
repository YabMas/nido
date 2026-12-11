# First real run of the Design stage: fork/merge (ws-20261211-099162)

This is the first workstream on nido to go through the one-stage Design stage for real, from
`nido:workstream:start` to landing. This file records what the stage did and how long it took.
The observer watches the run and does not drive it.

## Setup

- 2026-12-11 16:31 CET: `bb nido:workstream:start :project nido fabric-fork-merge-ws :brief-file …`
  started ws-20261211-099162. The core provisions session nido/fabric-fork-merge-ws.
- The implementation already existed as jj changes nqrsrtry..potspztq (4 layers) on main
  e7509fa8. The brief tells the unit to start from potspztq.
- The brief names five claims the design must state: broken-elements-are-restated,
  child-envisions-over-its-fork, declared-claims-land-with-the-design, merge-combines-by-id and
  older-eras-stay-readable.
- Before the run, activating from inside a person's own session was found impossible:
  `nido:activate` printed "resolves to no workstream". The docs still describe that path, which
  is filed as FU-1047.

## Timeline (CET; transcripts in ~/.claude/projects/-Users-yabmas-Code-nido-worktrees-fabric-fork-merge-ws/)

The run lasted 16:31–17:43 and was then stopped by the person: nido had become too slow, and this
work is what fixes it. It never cleared. Not one claim was judged.

| time | turn | what happened |
|---|---|---|
| 16:31 | — | `workstream:start`: ledger 1 `activated` |
| 16:33 | 1 (33a23c88) | entry 2 `:intent` written |
| 16:33–16:40 | 1 | `design:affirm` over 10 namespaces: **7m06s wall, 372s CPU**, "affirm: the liveness reading did not finish within 300s" |
| 16:40–16:41 | 1 | `design:affirm` over 2 namespaces: killed (exit 137) after 51s, when the turn ended |
| 16:45–16:50 | 2 (3c9b65c4) | `design:affirm` over 10 namespaces again: **5m03s, 377s CPU**, the same 300s refusal |
| 16:50–16:52 | 2 | `design:affirm` over 2 namespaces: stopped by the agent, no output |
| 16:52 | 2 | entry 3 `:design` (envisioned) written, without an affirm reading |
| 16:52–16:58 | 2 | converge round 1: undecidable, liveness >300s |
| 16:58–17:03 | 2 | converge round 2: same |
| 17:03 | 2 | the agent tried a workaround: a **raw `bb -e`** that `alter-var-root`s `liveness-timeout-ms` to 1500s and calls `converge-cmd`. It was refused at once: "no job port is bound in this process: a fukan check runs only as a Job" |
| 17:04–17:09 | 2 | converge round 3: same 300s |
| 17:10 | 2 | entry 4 `:design` supersedes 3, scope narrowed from 10 to 6 namespaces ("the whole touched set made every liveness reading run past its ceiling") |
| 17:10–17:15 | 2 | converge round 4: undecidable, 300s |
| 17:16–17:37 | 3, 4 (603b2a20, 1e8c61f1) | turn 4 retried affirm over 6 namespaces: killed (137) after 3m45s |
| 17:3x | — | ledger 5 `rebased` onto c315678e |
| 17:37–17:42 | 5 (6a76cf5b) | converge round 5: undecidable, 300s |
| 17:42:55 | 5 | **person:ask** (verbatim below) |
| ~17:45 | — | the person deactivated the workstream (ledger 6) and stopped its session |

## Converge rounds

Every round ran `bb nido:review:design` in the unit's worktree, on top of the stack (potspztq).
In every round the liveness reading hit its ceiling, so no actor produced any item.

| round | design | started | wall | items by actor | outcome | what changed before it |
|---|---|---|---|---|---|---|
| 1 | 3 | 16:52 | ~5m45s | none (no reading finished) | `design 3: undecidable after 1 reading(s) — 0 claim(s) serve this change, 0 part obligation(s)` / `design: the liveness reading did not finish within 300s` | first design, 10-ns scope |
| 2 | 3 | 16:58 | ~5m30s | none | same | nothing (a rerun) |
| 3 | 3 | 17:04 | ~5m00s | none | same | nothing (after the refused override) |
| 4 | 4 | 17:10 | ~5m00s | none | `design 4: undecidable …`, 300s | scope narrowed to 6 ns (design 4 supersedes 3) |
| 5 | 4 | 17:37 | ~5m05s | none | same | rebased onto c315678e |

## What this run shows about the stage

1. **No reading finishes inside its ceiling on nido's model.** Affirm and converge both run the
   fabric's liveness reading as a core Job. Every one hit 300s, whether over 10, 6 or 2
   namespaces. Affirm used 372–377s of CPU in 5–7 minutes of wall time, so this is compute, not a
   hang. Narrowing the scope did not change it, so the cost is in reading nido's model, not in
   the design. This matches the slowness that stopped the run; FU-1002 (core Jobs at background
   priority) is a likely factor.
2. **"Undecidable" costs about five minutes a round and teaches nothing.** The agent reran an
   unchanged design three times (rounds 1–3) before changing anything.
3. **The agent reached for a workaround the guardrails stopped.** It ran a raw `bb -e` that
   rebinds the timeout. The Job-port guard refused it within milliseconds. The guard worked, but
   a raw `bb -e` is the runner that writes to the live core.
4. **The design was written without the affirm reading the recipe puts first**, because affirm
   never returned.
5. **The ask was well formed** (question, what was explored, three options with consequences, a
   recommendation, what happens after). It came 70 minutes and 5 rounds in. It could have come
   after round 1, since the refusal named the cause.

### The person:ask, verbatim (17:42:55)

> **Question:** The design check for rebuilding fork/merge stops at its 300s liveness limit before judging any claim; how should I get this design to clear?
>
> **Explored:** This workstream rebuilds workstream fork and merge on the envisioned design and retires the old record rounds. Its newest design is already narrowed to six namespaces: record.fork, record.workstream, review.merge, coordinator.report, tasks.nido-workstream and tasks.nido-land. I ran `bb nido:review:design` from the worktree ~/Code/nido-worktrees/fabric-fork-merge-ws, and it stopped with "design 4: undecidable after 1 reading(s) — 0 claim(s) serve this change, 0 part obligation(s) / design: the liveness reading did not finish within 300s". Fukan's claims/liveness reading of nido's canvas, run as a Job under the darwin enclosure, did not return within the 300s ceiling, so no claim was judged. The last landing check hit the same 300s limit, and so did the previous design attempt when its scope was wider. Narrowing the scope did not fix it, so the cost looks like it is in the reading itself (fukan's pin, or the size of nido's model) rather than in this design. The working copy holds uncommitted canvas edits that add the claims design-written-envisioned and retired-kinds-refused-on-write, and that restate broken-elements-are-restated. One known factor that may contribute: core Jobs run at low priority (taskpolicy -b), which earlier stretched fukan verbs from 36s to more than 220s.
>
> **Options:**
> 1. *Fix the slow reading first* (recommended): Treat the liveness reading's runtime as a nido/fukan defect, with the core Job's background priority as the likely cause, and fix it in its own workstream. This design waits until the fix lands, then I re-run the converge unchanged.
> 2. *Raise the liveness ceiling*: Raise the 300s ceiling on the design reading so this converge can finish. It unblocks this design soon, but every reading stays slow and the landing check's 300s limit is still in the way later.
> 3. *Narrow the scope further*: Supersede the design with a smaller scope or fewer premises and try again. It is unlikely to help, because the earlier narrowing did not, and it risks leaving parts of the goal argued on less than they need.
>
> **Recommendation:** Fix the slow reading first. The design itself looks sound but has not been judged at all, and a reading that cannot finish will block the landing check too. Working around the limit only moves the problem to landing.
>
> **After:** Once you answer, I'll do what you chose. For a fix or a raised ceiling, I'll re-run `bb nido:review:design` on the current design without changing it, then address whatever the review hands back. For a narrower scope, I'll write a new design that replaces the current one and converge that. No code changes in any case until the design clears.

### The design the run produced (ledger entry 4)

Envisioned, effort L. Scope: record.fork, record.workstream, review.merge, coordinator.report,
tasks.nido-workstream and tasks.nido-land. It serves four Done-when parts:
- record-fork (part 1), argued on child-envisions-over-its-fork and fork-writes-nothing-on-parent;
- review-merge (part 2), argued on merge-combines-by-id and older-eras-stay-readable;
- coordinator-report (part 3), argued on design-written-envisioned, retired-kinds-refused-on-write,
  broken-elements-are-restated and older-eras-stay-readable;
- nido-land (part 4), argued on declared-claims-land-with-the-design.

It proposes two new Claims (design-written-envisioned, retired-kinds-refused-on-write), which
exist only as uncommitted canvas edits in the unit's worktree.
