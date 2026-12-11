# Canvas claim owners — the judged pass (2026-12-11)

`owners.tsv` has one row for every canvas claim (1375 after this pass, rebased onto main at
fc0c1d89), one for each claim it dropped (50) and one for each claim main removed under it (107).

| column | meaning |
|---|---|
| claim | the claim's id (`canvas.claims.<file>/<name>`) |
| status | `placed` (`:owner` written, fukan's check holds), `UNOWNED` (the cross-unit residue), `dropped`, `removed` (main deleted it, or its original, while this pass was in flight: fork-merge fc0c1d89 and ac0da87a; the reason says which) |
| action | `kept` (owned in layer 1: it already read inside one module), `restated` (rewritten at module-API/invariant level for its one owner, same id), `split: main part` (keeps the original id), `split: part` (a derived id), `left: cross-unit`, `dropped: change obligation` |
| owner | the owning element |
| split-of | for a split part, the id of the claim it was split from: the **id mapping** |
| mechanical-owner | the owner the mechanical pass (31398484) gave the original claim, if any |
| class | the first judged reading: `single` / `collective-in-module` (layer 1), else `collective` / `distributive` / `reliant` |
| tag | `feature-flow`, `system-rule`, `relation`, `change-obligation` |
| reason | why it was kept, dropped or left |
| law-candidate | for a system rule whose exclusivity part ("no other module reads NIDO_HOME") a machine could check: the proposed canvas law. The prose claim keeps only what the owner's own code shows. |
| bands, foreign-reads | for the original cross-unit claims: whether every module read sat in one Band, and what was read of modules other than the proposed owner |

## The rule this pass followed

Under L9 on the pinned fukan (24d05cf9) a claim reads only inside its owner's interior: the
owner and what `contains` places in it, stopping at other units. Nothing contains a Module. So
each claim belongs to the module that **guarantees** it: a system rule ("only X does Y",
"never", "exactly one") to the module that keeps it, a bundled claim split into one claim per
owner. Each restatement names only declared elements, states a class rather than its members,
and keeps every condition, so the meaning is kept, not weakened. The judgements came from
subagents reading each claim's text, with spot checks; they are reviewable here row by row.

## The residue, and the future direction

The 13 `UNOWNED` rows (15 before fork-merge removed `unit-of-work/conclusions-derived-not-stored` and `unit-of-work/one-claim-per-claim-id`) are relations no single module keeps (a literal two modules share, a
dependency rule over a whole package, strata and the edge between them). Most of them read as
canvas laws rather than prose.

Features, i.e. one feature's behaviour across modules, are a level of their own, above the
code design. They are to be mapped with care later, never one per claim file. The likely shape
on the fabric is a Feature level between intent and design, realized by modules through
`Realizes` links, so a feature's claims pass to the modules as obligations. No `composes`
relation would be needed. One fukan change would be: the pinned fabric admits exactly one ladder
of three rungs (`:fabric/level-off-the-ladder`, `:fabric/level-ladder-short`), so a fourth
level needs that rule widened. Nothing is built for it here.
