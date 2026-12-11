# Converge log: ws-20261211-e2cd8c (fabric-claim-owners-ws)

Watched, not driven. Each round is read from `bb nido:workstream:list`, the ledger and the converge outcomes.

| time (local) | position | items judge / designer / person | wall time | notes |
|---|---|---|---|---|
| 16:35 | started | – | – | workstream:start, brief = the two layers myxukxpw..qzztpwws |
| 16:46 | conductor deciding | – (no converge reading) | – | row read by the 10-min poll |
| later | closed by team-lead | – | – | user's change of plan: no core workstream; this work lands directly |

## What the workstream produced before it was closed

Ledger of ws-20261211-e2cd8c (`bb nido:workstream:show`), stage `done`, title "Canvas claims owned by guaranteeing Modules":

1. activated — Pipeline activated
2. rebased onto ac0da87af6ba
3. intent — "Every claim in nido's canvas is owned by its lowest guaranteeing element — the Module that keeps it —…"
4. design — "Modules are the units that own nido's canvas claims. A claim whose reads sit in one Module is owned by that M…"
5. blocker — "How should the liveness reading be allowed to finish so design 4 can be converged?"
6. rebased onto c315678e43ee
7. rebased onto f4bf2a10aeee

No converge reading was produced: no item was routed to the judge, the designer or the person.

### The blocker (entry 5), verbatim evidence

- `bb nido:review:design` returned "design 4: undecidable after 1 reading(s) — the liveness reading did not finish within 300s" (exit 1). No claim was judged.
- The reading covers the whole canvas, about 1478 Claims after the two canvas commits (rebased there as 4c483ad1, 24a5f718), plus src/, the ledger and the facts.
- This was the fourth attempt to end on the budget: two readings of the previous job were each cancelled at 300s, at about 3-4 GB of memory, and a third ended only because its job died.
- The ceiling is `liveness-timeout-ms` in src/nido/design/check.clj, whose docstring expects ~20s warm / ~40s cold; this reading is at least 7x slower. `:budget` does not cover it.
- Options offered to the person: A measure first (recommended), B raise the ceiling, C narrow the reading to the claims a design rests on.

This matches what I saw by hand: `fukan.cli liveness --spec-dirs canvas` with `--src src` timed out at 300s; without `--src` it finished.

### Other observations

- Writing this log inside qzztpwws rewrote its commit (a01bb575 → ab4f455b → a58cf56b, tree restored to a01bb575's). The log now lives in its own child change.
- Full suite on the final stack (before the fork-merge rebase): 7136 tests, 30947 assertions, 0 failures, 0 errors, wall 241.6s.
