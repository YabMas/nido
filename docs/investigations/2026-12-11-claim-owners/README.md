# Canvas claim owners — the judged pass (2026-12-11)

`owners.tsv` has one row for each of the 1186 canvas claims.

| column | meaning |
|---|---|
| claim | the claim's id (`canvas.claims.<file>/<name>`) |
| class | `single`: reads one element. `collective-in-module`: reads several elements, all inside one Module. `collective` / `distributive` / `reliant`: reads elements of two or more units (judged) |
| owner | the owner set, or for an UNPLACED row the proposed one |
| status | `placed`: `:owner` is written and fukan's check holds. `UNPLACED`: no owner written |
| mechanical-owner | the owner the mechanical pass (31398484) gave it, if any |
| other-units | for an UNPLACED row, the units it leans on (reliant), splits into (distributive) or constrains (collective) |
| reason | why this owner. `[compound]` marks a text that states more than one thing, and `[rekind→assumption?]` one that may state a fact rather than a commitment |

## Why the cross-unit rows are unplaced

On the pinned fukan (24d05cf9), `contains` holds only from Module to Operation/Kind. Nothing
contains a Module: Bands claim namespaces by prefix and are not containers, and Strata stand
alone. `fabric-in-interior` also stops at units: an operation that owns a claim is outside its
module's interior. So under L9 a claim reading elements of two units holds only through an
`assumption` claim its owner keeps about the other unit, or by being split.

The placed rows therefore make **Modules the units**. Each claim inside one module is owned by
that module, including the 172 claims the mechanical pass gave to one of their module's
operations or kinds. `:reads` still names the operation, so judgements are still traced at the
operation's own footprint. The UNPLACED rows (633) wait on a person's call between:

1. canvas assumptions, one per owner and foreign unit, which comes to about 665;
2. splitting each claim into per-unit statements;
3. a change in fukan to what an interior is.

The judged class and owner proposals came from a reading of each claim's text. They are
proposals, not verified placements.
