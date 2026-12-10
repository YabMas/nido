---
name: design
description: Survey the area's current design, then state what the change commits to relative to it, both recorded in the ledger — the frame that /stack and /spin-out cut against. The four layers of design in a project, how to write a baseline and what belongs in a design record, how to tell an implementation defect from a design defect, and how to amend a design that turned out wrong. Usage: /design
---

# /design

> **Harness-side skill, owned by nido.** Lives at `nido/.claude/skills/design/`
> and is injected into every spawned session's composed `.claude/skills/`.
> Sibling of `/stack` and `/spin-out`.

## What this is

`/stack` cuts work **vertically** — same story, ordered by dependency.
`/spin-out` cuts **horizontally** — a different story altogether. `/phase` cuts
**temporally** — same story, landings separated by a deploy. **This skill is not
a fourth axis. It is the frame all three cut against.** They route work; this
says what the work is *for*.

**Invoke it before any of them, at planning time.** A design authored at ship
time is a description, not a decision — and by then the layers have already been
cut against nothing.

## 0. What is being optimised

The same thing the shipping doctrine optimises: **change landed per unit of
reviewer attention, at constant-or-rising trust.** This skill serves it from the
other end. `/spin-out` bounds how much arrives at once and `/phase` bounds how
much is at risk in one landing; a design record makes what arrives **evaluable**
— and names the strata, the levels `/stack` draws its cut from, which is layering's
own criterion rather than this one.

The failure it exists to prevent: *a finding is only meaningful relative to an
intent.* With no stated intent, "this is wrong" and "this is not what we decided"
are indistinguishable, every reviewer re-derives the design from the diff, and
they each derive a different one.

## 1. Four layers, and which one you are touching

"The design" names four things that behave differently. Confusing them is the
most common way this goes wrong.

| layer | what it is | where it lives | can a diff violate it? |
|---|---|---|---|
| **the stance** | the durable architectural convictions the project is designed under — what the system is *for* | `.claude/skills/design/stances/default.md`, or `<project>.md` where a project diverges (see below) | no — it primes reasoning, it is not a checklist |
| **the current design** | what the system actually *is* right now | the ledger, as a `:baseline` event (§4) | not violated — but it can be *falsified*, and that is a different failure from a wrong design |
| **the checkable layer** | concrete, citable rules | `.claude/agents/lane-*.md`, `docs/reference/` | **yes — this is the only one that can be cited against a line** |
| **the change design** | what *this* change commits to | the ledger, as a `:design` event | yes — by its own `:invariants` |

**Read the stance before you survey.** It ships with this skill, so it
resolves from any session:

```bash
cat .claude/skills/design/stances/default.md
```

`default.md` governs every project. It is the common one — Out of the Tar Pit as
the yardstick; Wlaschin, Parnas, Ousterhout, stratified design (Abelson & Sussman,
Normand), *How to Design Programs* and King as the means — and its convictions
about essential versus accidental state, about what a module hides, about how
levels stack and about where parsing belongs do not stop at a project boundary. Where a project genuinely diverges it adds its
own `<project>.md`, which wins outright; read that instead. **A project's own
file is a declaration that it diverges**, so adding one is a design act, not
setup — and a project with none is declaring that the common stance governs it.

Housing these here is interim. A divergent stance belongs in the repo whose
architecture it describes — nido's own rule is that per-project knowledge is
borrowed on demand, never restated in the harness. It sits here because it needs
to reach a session today, and `.claude/skills/` is what the launcher already
injects. When it moves, this path is the only thing that changes.

Two rules fall straight out of the table:

- **Cite the checkable layer, not the stance,** when you claim something is
  wrong. Asking a priming document to adjudicate a specific line produces
  confabulated specificity.
- **Cite the stance** when the question is which register you are in, whether a
  boundary is carrying its weight, whether a structure is complexity the problem
  ever asked for, or whether what the code does is intent or drift. That is what
  it is for.

## 2. The record

One `:design` event per workstream, appended to the ledger:

```clojure
{:format     :design
 :summary    "2–4 sentences: what this change makes true of the system."
 :shape      "How the claims and elements fit together — which parts exist,
              where the boundaries fall, what crosses them — naming each
              by its [id], never restating what it says."
 :model      {:elements […] :claims […]}  ; what must hold once this lands, as claims —
              ;; each with an id, what it is about and what would falsify it (§4).
              ;; A PHASED record says when each holds: :holds {"claim-id" :always | :on-completion}.
              ;; Records from before the shared model carry :invariants — read, never written.
 :standing   {:relation   :conforms          ; :conforms | :extends | :challenges
              :principles ["refs into the project's stance"]
              :note       "REQUIRED for :extends / :challenges — what, and why"}
 :baseline   {:seq      2                  ; the :baseline entry this was judged against
              :relation :within            ; :within | :extends | :revisit
              :breaks   ["load-bearing property that cannot survive"]  ; REQUIRED for :revisit
              :note     "REQUIRED for :extends / :revisit"}
 :rejected   [{:alternative "…" :why-not "…"}]  ; + :area "<element or claim id>" when the
              ;; approach was given up in a step-back on that hot area
 :strata     ["the strata this change touches, floor first"]  ; [] where none is declared
 :phases     [{:claim     "what is true of the RUNNING system once this lands"
                :habitable "what is true of it while this phase is live"
                :exit      {:kind :observation :criterion "what must be observed first"}
                :undo      {:how :revert :by "…"}}]  ; only when phased — see /phase
 :seams      [{:what "deliberate incompleteness" :visible-how "how a reader sees it"
                :closed-by :phase :phase "the phase that closes it"}]
              ;; …or :closed-by :spun-out :ref "FU-12", or :permanent :why "…"
 :open       ["design questions still unresolved"]
 :supersedes {:seq 4 :why "…"}       ; only when amending — §5
 :effort     :M}                     ; concrete; resolves a triage :squirrel
```

Required: `:format :summary :shape :model :standing :baseline :effort`. The
append validates and rejects a malformed record with an explain dump — fix and
retry, and it also refuses a `:baseline :seq` that names no baseline on this
workstream.

**What is deliberately not in it:** file lists, function names, task breakdowns,
ordering. *If it would be stale after the first commit, it is plan, not design.*
Step lists are working memory and belong in your todo state; the ledger holds
what survives the session.

### The fields that carry weight

- **The claims are the yardstick.** The review judge checks findings against
  `:model`'s claims and nothing else. Required, non-empty, and each one written
  so a reviewer could state an observation that proves it false. Review names
  them by `:id`: a reviewer's `contradicts`, a warden's quoted citation and the
  verdict's held and broken lists all carry the id, which cannot be restated
  wider the way copied wording can. **On a phased record `:holds` says *when*
  each holds** — `:always` at every phase boundary, or `:on-completion` —
  because a phase plan creates intermediate states that are wrong on purpose,
  and without the marker the judge reads the plan working as the design failing.
  It is keyed by claim id rather than written on the claim, because a claim is
  the same form in a baseline, which has no phases.
- **State a class, not its members.** A claim that lists an inventory —
  every launcher, every route, every reader of a namespace — is false the day a
  member is added, and the review loop spends a round finding each one. Write
  the class the members share instead ("every namespace that requires X"), and
  where a `canvas/` law can check the class, name that law. A member missing
  from an inventory whose class is unchanged is a derivable repair — the
  amender adds it or restates the list as its class — never a question for the
  person and never a finding that invalidates the design.
- **`:shape` names claims and elements by id; it never paraphrases them.**
  Write `[entity-graph] owns the document; [chunker-reads-the-graph] …`, not
  the clause the claim states. A clause stated twice is refuted twice whenever
  it is false, and `:shape` is never offered withdrawal, so a paraphrase drifts
  from its claim and is repaired round after round. When a finding says the
  shape disagrees with a claim, put the claim's id where the paraphrase stood.
  Do not reword the paraphrase. The design amender is held to the same rule.
- **`:rejected` is what makes a later review round decidable.** Without it,
  round three re-proposes what round zero rejected and nobody can tell whether
  that is new insight or re-litigation. With it, a finding is either *answered*
  or *the reason no longer holds*.
- **`:routes` is where the survey's health observations get answered.** The
  baseline observed them and deliberately did not route them, because routing
  needs the change (§4a). This is the other half. Four destinations:

  | The observation | Route |
  |---|---|
  | bounds what this change may leave behind | `:constrains` |
  | you are doing it, here, in this branch | `:fix-here` |
  | a different story, filed | `:spin-out` — needs a `:ref` |
  | a different story you will not do | `:declined` — needs the reason |

  **The ledger checks this is total**: every observation routed exactly once,
  none invented, and — the one that is not a judgment call — **nothing the
  survey marked `:invisibly-incomplete?` may be spun out**. That is
  `/spin-out`'s veto, enforced where it cannot depend on remembering to be
  principled. `:fix-here` needs no reason; every form of *not doing it here*
  does.

- **`:baseline` is the relation to what was already there** (§4). Not the same
  question as `:standing`: that relates the change to the *stance*, this relates
  it to the *current design*, and a change can satisfy either while breaking the
  other. `:revisit` must name what it breaks — otherwise "the design needs
  revisiting" is a feeling, and deriving it instead of feeling it is the entire
  point of surveying first.

  **What `:breaks` names, the model answers.** A baseline *claim* listed there
  and not stated in your `:model` is taken out of the design's effective model —
  saying it breaks is saying it no longer holds — so a child forked from the
  design, or a merge, never inherits it. Restate it only if something takes its
  place under that id. A baseline *element* listed there is a module or
  operation whose description moves, and only you can say what it becomes:
  state it with its new `:hides` / `:interface`, or remove it. The ledger
  refuses a design that names one by id alone, or not at all, because a child's
  baseline would describe it as it was.
- **`:strata` is the design's decomposition claim** — the levels of the code the
  change is written in or adds to, each a `:stratum` element of its model (§4). It
  states no cut: the cut dies at `/land`, so `/stack` draws it at stack time from
  these, one layer per stratum by default. The design round judges where the
  change sits among them — and that judgement can hold a design, because strata
  survive. Required, and `[]` where the change touches no declared stratum; a
  record without it was written before strata and carries `:layers` instead.
- **`:phases` is the design's *other* decomposition claim** — `/phase` realises
  it. Like `:strata` it survives the landing: a phase is a deploy. Present only when the change cannot reach
  production in one landing. Each phase claims something about the running
  system, says what is true of it while that phase is live, and names the
  observation that lets the next one start.
- **`:seams` is what makes `/spin-out`'s veto checkable.** Visibly incomplete is
  a decision; invisibly incomplete is a defect — and incompleteness nothing is
  scheduled to close is a third thing. So every seam names its closure: a
  `:phase` of this record's own plan, a `:spun-out` ref, or `:permanent` with its
  reason. The ledger refuses a seam naming a phase the plan does not contain.

## 3. The principles

A claim, a test, and the failure mode it prevents.

1. **A design is a set of claims about structure, not a plan of action.** *Test:*
   every line either states something that will be true of the system, or it does
   not belong. *Failure:* a design nobody can disagree with, because it only says
   what you are going to type.
2. **Name the invariants — they are what review has to check.** *Test:* can a
   reviewer state a concrete observation that would prove this design wrong?
   *Failure:* every finding becomes a matter of taste, and no argument resolves.
3. **Survey before you decide, and say how you stand to what you found.** *Test:*
   was every line of the baseline written before you knew the fix? *Failure:* the
   inference bends toward the change, "is" gets derived from "ought", and the
   design confirms whatever you already meant to do.
4. **Record the rejected alternatives with their reasons.** The shape of a design
   is defined as much by what it is not.
5. **Declare the relation to the stance** — conforms, extends, or challenges,
   always one of the three. *Failure:* architecture erodes with no single change
   looking wrong.
6. **The design must be smaller than the change.** *Test:* can a reader hold it
   whole while weighing a review finding? If it is as long as the diff, it is a
   plan.
7. **Boundaries before mechanisms.** Say where the boundaries are and what
   crosses them; do not name libraries or data shapes unless the boundary is
   *about* them. Data the change introduces or reshapes is always about them —
   the stance's synthesis is that the shape of the data is the design — so state
   it: the states a value may be in, what is stored flat, and where untrusted
   shape is parsed.
   *Failure:* an implementation sketch that cannot survive the first surprise in
   the code, so it is abandoned rather than amended.
8. **The strata are read off the code; the cut is read off the strata.** A
   design names the levels its change is written in, and states nothing about how
   the work will be split — `/stack` draws that later, one layer per stratum plus
   the removal of an old path, a refactor before the change, a mechanical sweep.
   *Test:* every layer's `Claims:` traces to what the record says of a stratum.
   *Failure:* a design that argues its packaging, judged on something the landing
   throws away.
9. **Visible incompleteness is a design decision; invisible incompleteness is a
   defect; incompleteness nothing will close is a wish.** A design may leave a
   seam — then say so in `:seams`, with what makes it visible *and* what closes
   it. *Test:* for every seam, name the phase, the ref, or the reason it is
   permanent. *Failure:* the system lives forever with two paths and a flag
   nobody dares remove, and no single change ever looked wrong.
10. **Amend the design when it is wrong; never quietly patch around it** (§5).
11. **The stance earns its authority by being amendable.** A constitution nobody
    can change gets routed around instead of followed. Declaring `:challenges` is
    a sign of health.

## 4. The baseline — survey before you commit

**Every workstream starts by writing down what is already there.** One
`:baseline` event, appended before the design record, describing the area as it
*is*. Then the design record declares how the change stands to it.

This exists because of a specific failure. The inference used to live inside the
design record, as `:assumes` — a field in the document that also states the
commitment, written by someone who already knew the fix. That is the one
condition under which an inference is worth nothing: you infer the design that
makes your change look right. Splitting `is` from `ought` is the whole move; the
rest of this section is how to keep them split.

### The test for what belongs in it

**Every field must be fillable without knowing the change.** If a field needs the
fix, the effort, or the intended shape to fill in, it belongs in the design
record. The schema enforces this by being closed, but the discipline is yours: a
baseline written with the fix in mind will pass validation and still be worthless.

### Scope to the design that governs, not the files you will touch

The blast radius is defined by the change. **The design flaw is routinely
upstream of it.** Scoping to what a diff would touch is how a survey confirms
whatever the fix already assumed — so bound it by what *governs the behaviour*,
and say where you put the boundary in `:bounded-by`. That field is required
because scoping is the first claim the record makes, and the only guard against
both failure modes: reading the whole codebase, and reading three files and
calling it a design.

### If the project declares a design, read it — and record the scope you settled on

**Skip this whole section unless the project has a `canvas/` directory.** Most do
not. A survey of an unmodelled project is complete without any of what follows,
`:scope` is omitted, and nothing downstream is missing anything — `:bounded-by`
already carries the boundary, in prose, as it always has.

For a project that IS modelled, its design is not documentation: it is a model
the code is checked against. `bb nido:design:check` exits non-zero the moment the
code stops obeying it and the landing gate refuses on that, so a baseline that
contradicts it is not a finding, it is a survey that did not look.

Start with the way in, not the whole document:

```bash
clojure -M:fukan -m fukan.cli describe --format index
```

That lists every sort the project declares, how many of each, and the selection
that fetches it. Then ask for the part that governs your area:

```bash
clojure -M:fukan -m fukan.cli describe --select '[(Band ?n)]'
clojure -M:fukan -m fukan.cli describe --select '[(Band ?n) (named ?n "Lane")]'
```

**Put the selection you settled on in `:scope`.** It is the same decision as
`:bounded-by` — that one says in prose why the boundary sits there, this one is
the query that fetches it. Prose is the claim; the selection is what lets every
later session on this workstream be briefed with the part of the design that
governs your area rather than all of it or none of it.

You are the only round that can make this call. A session told its scope up
front was told by someone who had not read the code yet; you read first and
decide after, which is the whole reason the decision lives here.

`:scope` holds a SELECTION, never prose. `:bounded-by` is the prose — it is
required, it is the claim, and it is what an unmodelled project has. Putting a
sentence in `:scope` would fail validation, and rightly: the field exists to be
run, and a scope that cannot be run is the one you already wrote above it.

**If the index itself will not finish, that is the answer, not a blocker.** A
model large enough to be worth scoping is often too large to enumerate — nido's
own takes over four minutes for the index and does not render whole at all,
while `--select '[(Band ?n)]'` answers in fourteen seconds. Go straight to the
sort you can name. Every project modelled on the shipped vocabulary has `Band`,
`Module`, `Kind` and `Operation`, so `[(Band ?n)]` is a way in that needs no
index to discover.

**Record the scope even when the render succeeded unscoped.** The selection is
not a workaround for a slow render; it is the claim about which part of the
declaration governs your area, and it is what every later session on this
workstream gets briefed with. A baseline that omits it hands the next round the
whole model or none of it, and both are worse than the part that matters.

### Then say what the change commits the DECLARATION to

For a modelled project the design record has a second half that lives in the
tree: the `canvas/` edit. A record that moves a boundary while leaving the
declaration alone has stated it in the one place nothing checks, and the next
round reads a model that still describes the system you are replacing.

Write the edit into the working copy at design time, and review it as fukan's
own words rather than as defstructure forms:

```bash
bb nido:design:diff                      # against main, scoped by this workstream's :scope
bb nido:design:diff :from <rev>          # against something else
```

It exits 0 whatever it finds — it is a reading, not a gate. The code then
follows the declaration rather than the other way round, and
`bb nido:design:check` will report `:correspondence/operation-unrealized` until
it does: that is the implementation's to-do list, not a failure.

The diff prints a digest of what it showed. **Quote it in the approval.** A
design reviewed over a working copy was never carried by a revision, so an
approval that does not name the digest is a claim about a document nobody can
produce again.

**Where a claim can be a LAW, write it as one.** A design record's invariants
are prose that a review warden judges; a `canvas/` law is judged by a machine on
every landing. Moving a claim from the first to the second is what makes "this
design is checked" true of the design itself and not only of the code.

### The record is a model

A baseline and a design state their common part in one shape, `:model`, in place
of `:modules`, `:composition`, `:load-bearing` and `:invariants` — in every
project, whether or not it declares a design. The shape is fukan's; a project
only needs a `canvas/` for the parts below that say so:

```clojure
:model {:elements [{:id "canvas.order.aggregate/aggregate" :sort :module
                    :hides "the order in which lines are summed"
                    :interface "an order's total"}
                   {:id "canvas.order.aggregate/total" :sort :operation}]
        :claims   [{:id "one-summing-path"            ; stable — never changes once written
                    :about ["canvas.order.aggregate/aggregate"]
                    :statement "the aggregate is the only thing that sums lines"
                    :falsified-by "a caller that sums an order's lines itself"
                    :evidence {:by :round}          ; | {:by :test :tests [...]} | {:by :law :law "..."}
                    :read-at ["src/order/aggregate.clj:12"]}]}
```

Everything the rest of §4 says about modules, the composition and load-bearing
properties still holds. Only where it is written moves:

- A module is an element of `:sort :module`, still defined by what it `:hides`.
  Operations, kinds and roles are elements too, and hide nothing of their own.
- A design names a module its baseline already describes by `:id` and `:sort`
  alone, and keeps that description. A module the design ADDS says what it
  `:hides` and its `:interface`, as a survey's would: a child forked from the
  design takes it into a baseline, and no baseline lists a module that hides
  nothing. The ledger refuses a design that adds one bare.
- A load-bearing property is a claim, and so is a design's invariant — one form
  in both records, which is what lets a round say which claim it confirmed and
  lets two records be combined by id.
- The composition is a claim about the elements it composes.
- `:readings` stay where they were: a module's on its element, a property's on
  its claim.

**Every claim is `:about` at least one element the model lists**, and where
those ids come from depends on the project.

**In a project with a `canvas/`, an element's `:id` is its canvas identity** —
`ns/name`, as `clojure -M:fukan -m fukan.cli elements` lists it — and its
`:sort` is the sort it is declared under. Before a round launches a judge it
resolves every subject against the declared design at the tree the judge reads,
and stops at `:subjects-undeclared`, naming each one the declaration does not
hold. A survey naming something undeclared has found a gap in the declaration or
described something that is not there; either is for you to settle, not a judge.

**In a project without one, the record gives its elements ids of its own** —
short stable slugs, like a claim's — and a `:sort` saying what each is: a
module, an operation, a data shape. Nothing is resolved against a declaration,
because there is none, and nothing is lost by it: the append already holds every
claim to the elements its own record lists. Adopting a canvas later changes
where the ids come from, not what the record is.

**A `:role` element names who plays it**, under `:plays` — the ids of the
modules, operations or kinds the same model lists. Membership is authored, never
derived, and a claim about the role binds exactly those players. In a project
with a `canvas/` they are the declared `Role`'s players, and a round stops at
`:subjects-undeclared` while the two differ.

**`:evidence` says what checks the claim**, recorded rather than inferred: a
round's judgement, named tests, or a named law. Most claims are `{:by :round}`.
Write the other two only when the tests or the law exist.

**In a project with a `canvas/`, a design's claims live on in it.** Declare each one in `canvas/` as a
`Claim`, in the same change as the design: its name is the claim's id, its
docstring the statement, and its `:reads` the elements or `Role`s the record's
`:about` names. A `Claim` is also the fabric's (`fukan.fabric.claim/Claim`), so it
says three more things:

- `:kind` — `"guarantee"` for what the design commits the area to; `"assumption"`
  for a claim that states something about the existing system the design relies on.
- `:source` — `"computed"` when `:evidence` is `"law"`, otherwise `"judged"`.
- `:owner` — the one element that answers for the claim, when there is one: give it
  when `:reads` names a single element, and when one of several plainly owns the
  claim. Leave it out rather than force one onto a claim several elements share.
  An owner must be a member of the `design` level in `canvas/levels.clj`; add it
  there when it is new, or the check refuses the claim.

```clojure
(ns canvas.order.claims
  (:require [canvas.vocab.claim :refer [Claim]]
            [canvas.order.aggregate :refer [aggregate]]))

(Claim one-summing-path
  "the aggregate is the only thing that sums lines"
  {:evidence "round" :owner aggregate :reads [aggregate] :kind "guarantee" :source "judged"})
```

`land:check` refuses a branch whose declared claims are not its design's: a
claim the design states and the declaration lacks, one declared with another
statement or other subjects, and one this branch declares that no round judged.
A claim carried unchanged from an earlier landing belongs to that design, not
yours. A project with no `canvas/` has nowhere for a claim to live on, so its
claims live in its records alone.

### The level a survey is written at

**Describe the area as a decomposition, not as an implementation.** This is the
single decision that determines whether everything downstream works, so it comes
before the field list.

The frame is *Out of the Tarpit* plus one level down. Of everything in the area,
which part does the **problem** require and which part is this **solution's**
doing? And how is it cut into modules — in Parnas's sense, where a module is
what it **hides**, not what it contains?

- **`:modules`** — one entry per module: what it `:hides` (the design decision
  nothing outside may depend on — a storage choice, a wire format, an ordering,
  an algorithm) and its `:interface` (what the rest is allowed to know). A module
  that hides nothing is a file. Two modules hiding the same decision are one
  module with a boundary drawn through it.
- **`:composition`** — how those produce the required behaviour. This is where
  the area's actual design lives: *only the aggregate can see the lines, so only
  it can sum them*. If you cannot write this sentence, you have a file list.

**Why this and not file-level truth.** A survey pitched at the implementation has
no fixed point. Ask a judge whether a description of a large subsystem is true
and it will find true things about it forever — every predicate, every query, an
unbounded supply. A decomposition is a small closed set of claims, so checking it
terminates. That is not a stylistic preference; it is the difference between a
review that converges and one that does not.

It also draws the line that keeps the passes apart: **a bug in code the survey
correctly describes is not a finding here.** That is code review's job. Confusing
the two is how a design round spends its rounds auditing SQL.

### The two lists are what do the work

- **`:load-bearing`** — not what *ought* to hold; what would break if you
  violated it. This is what makes the routing question answerable by derivation
  rather than taste:

  > behaviour that violates one of these is an **implementation** defect;
  > behaviour that honours every one of them and is still wrong indicts the
  > **design**.

  **`:id`** is a short stable slug, and it is what lets a review round mean
  anything across amendments. Health observations have carried one from the
  start so a design record can route them; a claim needs one so a *review* can
  say which claim it refuted, and so the next round can say whether that claim is
  now right or still wrong. It never changes once written, however much the
  wording does — a new id means a new claim nobody has judged.

  **`:falsified-by`** is required, and names the counterexample: the thing that,
  if it exists, makes this claim false. It replaced a required `file:line`, and
  it is the *harder* obligation — a counterexample has to be constructed, a
  coordinate only located. The old rule quietly meant only claims *with* a
  coordinate could be made, which excluded every claim about the decomposition,
  because a composition property is true of no single line.

  **A counterexample you can only find by auditing every caller is the wrong
  one.** This is the field that bounds the review round — the judge is told to
  go and look for exactly what you name — so aiming it at the implementation
  aims the whole round there. A claim about what a MODULE promises is checked by
  reading that module: *"`transform` is the only place a canonical attachment
  becomes wire shape."* A claim phrased as *"every provider converts through the
  table"* is not a decomposition claim at all — it is a conformance claim over N
  implementations, it has a counterexample for every one that deviates, and the
  round will find them one per pass, forever. Write the promise; let conformance
  be checked by the thing that checks conformance.

  **And when you find a deviation, it is a `:health` observation, not a
  qualifier on the claim.** This is the split that keeps both halves useful. The
  claim states the intent — *"`transform` hides per-provider wire encoding
  behind `attachment->wire`"*. The deviation is a finding ABOUT that intent —
  *"claude-code converts independently, and nothing detects a provider that
  stops"* — and `:axis` carries the bit you often cannot infer from the outside:
  `:implementation` if the intent is right and the code drifted, `:design` if
  the deviation is telling you the intent itself is wrong.

  Folding the exception into the claim destroys both. The claim stops saying
  what the design intends, so nobody can tell whether the design is being met;
  and the health signal disappears, so nothing reaches `:routes` to be decided
  on. Which matters, because the decision is genuinely open: the design may be
  sound and the drift tolerable, so you build against it and file a follow-up;
  or the drift may show the design cannot carry the feature, so you restructure
  here; or the design may be right and enforcing it may make your change
  markedly simpler, so you enforce it here. All three are live. None of them is
  available if the deviation has been absorbed into the sentence that was
  supposed to state the intent.

  `:evidence` is still there and now optional: where you looked, when there is
  somewhere to look.

- **Only what the tree shows is written as something a judge checks.** The
  round reads the reviewed revision and nothing else. A fact only live or host
  state can show — a census of ledger entries or workstreams, a row in the core
  store, what files exist under `~/.nido`, which deployment config a host
  carries, how a platform outside the tree behaves — is one no reading can rule
  on. Written as a claim, a `:falsified-by`, an `:evidence` path or a health
  observation, it comes back unchecked round after round until the amender moves
  it out, and the two judges split on it: one rules it out of the code, the
  other confirms it from the code half alone. Put it under `:unknowns`, or state
  it as context in `:area` or `:bounded-by` with where you observed it, and keep
  in the claim only what the code shows.

### `:readings` — the borrowed perspectives

This is where the analysis lives, and it replaced a flat `:kind` that had crushed
three unrelated questions into one enum. `essential / derived / accidental` is
not a property of design claims in general — **it is Out of the Tar Pit's verdict
about state**, and it means nothing applied to anything else.

So a claim or a module carries zero or more *readings*, each naming a **lens**: one
source's view of one subject, with a closed set of verdicts.

```clojure
{:property     "the denominator is read once per request and applied to every instant"
 :falsified-by "a caller that re-reads it per instant"
 :readings [{:lens :tarpit/control :verdict :imposed
             :because "nothing in the problem requires one read to serve every
                       instant; it is here because a per-instant read was expensive"}]}
```

The seeded lenses:

| lens | subject | verdicts | from |
|---|---|---|---|
| `:tarpit/state` | a claim about state | `:essential` `:derived` `:accidental` | *Out of the Tar Pit* |
| `:tarpit/control` | a claim about ordering | `:required` `:imposed` | *Out of the Tar Pit* |
| `:ousterhout/depth` | a module | `:deep` `:shallow` | *A Philosophy of Software Design* |

**What counts as a module's interface**: what is *depended on from outside* — Parnas's "what others may assume" — not what the namespace makes public. A var published and called by nobody outside is a visibility choice, not interface. The review loop's judges and amenders judge an `:interface` by the same four rules (`interface-rule` in `nido.review.record`), so write it to them: it is ruled on the **accuracy** of what it states; one stated **by category** is refuted only by an outside member the category does not describe; a missing member refutes a list only **within the record's declared scope**, or where the omission falsifies a load-bearing reading; and a var only **tests** reach is test coupling, not a member.
| `:parnas/dependency` | a claim about a dependency | `:on-interface` `:on-secret` `:cyclic` | *On the Criteria…* (Parnas) |
| `:stratified/level` | a stratum — owed for every one listed | `:sound` `:mixed` `:bypassed` `:wide` `:not-a-level` | *Lisp: A Language for Stratified Design* (Abelson & Sussman); *Grokking Simplicity* (Normand) |

Three rules the ledger enforces:

- **A verdict must come from its own lens's vocabulary.** `:accidental` means
  something precise in Out of the Tar Pit's view of state and nothing at all in
  Ousterhout's view of a module.
- **A lens only reads the subject it is about.** Module depth says nothing about
  a claim; state says nothing about a module.
- **`:because` is required.** A verdict without a reason is a label, and labels
  are what reading through a perspective is meant to replace.

**A reading is itself refutable**, which is the point of borrowing a closed
vocabulary rather than writing prose. State read as `:essential` is refuted by a
derivation that computes it. An ordering read as `:required` is refuted by
showing the two things commute. A module read as `:deep` is refuted by an
interface that costs about what it hides. A dependency read as `:on-interface` is
refuted by a caller reaching past it.

**The set is extendable, and deliberately small to start.** A lens nobody uses is
noise in every prompt. `nido.coordinator.report/lenses` is the registry; adding a
perspective is adding an entry, and the schema, the prompts and the weakening
detector all derive from it.

- **`:extension-points`** — where the design already admits change, and how. The
  same question asked of a feature: one that lands on an existing point
  `:extends` the design; one that needs a point which is not there is asking the
  core to move, which is `:revisit`.

One bit, derived rather than judged, and **the same bit for a bug and a
feature**. That symmetry is the point — it is what makes this a way of working
rather than a bug-triage nicety.

### Strata — the levels the area is written in

A survey says which levels its bound reaches, in `:strata`, floor first: in a
project with a `canvas/`, the declared `Stratum`s that hold the area's modules
(`[(Stratum ?n)]` lists them); elsewhere, levels the record names with ids of its
own. `[]` where none is declared says so — it is not an omission. Each is a
`:stratum` element of the model whose `:interface` says what the level provides.

**Every stratum listed is read through `:stratified/level`, and the reading is
owed, not offered.** It is the one place a survey is obliged to LOOK for
structural tension rather than record what it ran into — and it stays bounded,
because the obligation is one reading per stratum, not an audit. A verdict other
than `:sound` — `:mixed`, `:bypassed`, `:wide`, `:not-a-level` — is a tension,
and the record is refused until a health observation names that stratum under
`:about`. That is what turns seeing a structural problem into DECIDING it: the
design has to route every health observation, so each tension ends as fixed
here, spun out with a ref, or declined with a reason — never silently kept.

**`:not-a-level` is the reading the others assume away.** A stratum is a level
only if something resting on it is written in its vocabulary, or it is the one
level the program is written at. A feature split off that top level, a helper
everything calls, an output sink, a cut made only to break a cycle — each can sit
in a dependency graph exactly where a level would, and each reads `:sound` to a
question that starts from the graph. Ask what the strata above it are written
in; if the answer is "nothing of this", the declaration is wrong, not the code.

The design round closes the other half. Its `stratified` check asks where the
change sits among these levels, whether every stratum it declares or restates is
a level at all, and — its FIT question — whether a levelling the judge can state
concretely would make THIS change markedly simpler. A design answers FIT by
adopting it, rejecting it with a reason (`:rejected`), or deferring it with a ref
(`:seams`). It asks for a decision about restructuring, never for the
restructuring — which is how a change neither snowballs into a refactor nor
accepts today's levels by default. The level judges ask the same first question
of every stratum they read, so a stratum declared badly is questioned each time
a design touches it, not only on the day it was declared.

Its `data-shaped` check asks the stance's synthesis of the data the change
introduces or reshapes: does a value in motion admit only the states the goal
allows, does state at rest stay flat and constrained, is there one named place
where untrusted shape becomes trusted, and is what can be derived derived rather
than stored. It is advisory while new — recorded and read, never holding a
design — and `bb nido:review:figures` is where what it finds is read.

### Health — and why it is still an `is`

`:load-bearing` says what holds. `:health` says whether what holds is *sound* —
and it is the field most likely to smuggle an `ought` past you, so it has two
rules.

**It is what the survey ran into, not what an audit went looking for.** Go
looking and you will always find something, and you will have written a code
review of the whole module before the ticket starts. Bounded by the same
`:bounded-by` as everything else here.

**Split it by axis, because the halves fail differently:**

- `:axis :implementation` — a strong design shakily executed. Debt. No threat to
  what you are about to build, and the most routable class there is.
- `:axis :design` — a weak design cleanly executed. **The dangerous one**: it
  looks healthy, everything downstream inherits it, and it is what should turn
  your `:relation` from `:within` into `:revisit`.

Collapsing them gives you *"this area is a bit messy"*. Keeping them apart gives
you *"the boundary is in the wrong place, and the code honouring it is why
nobody noticed"* — the same derivation this record already uses for routing a
defect, applied to the area.

Set `:invisibly-incomplete?` when a reader would take the inconsistency for
intent — a half-applied invariant, a migration that stopped, a rule with silent
exceptions. That is the class `/spin-out`'s veto turns on, and it is an is-claim
about the code, true whoever is building whatever, which is why it can be stated
here without the record crossing into routing.

### The baseline never routes

You will notice, while surveying, that some of what you found should be fixed
and some of it should not be fixed *by this change*. **Do not write that down
here.** Which of them are in scope depends on what you are about to build, and a
survey by someone who already knows the change is the one thing this record
exists to prevent.

Noticing is free; deciding is batched — the same split §6 uses for mid-work
noticings. Give each observation an `:id`, and the design record that cites this
baseline is what routes it (§4a). The schema enforces the boundary: `:health` is
a closed map with no destination field in it.

### Never confuse *is* with *ought*

Reading code tells you what is there, including the accidents, the half-finished
migrations, and the patterns that were never decided, only copied. The stance is
what separates them, and its sharpest form is the essential/accidental question:
what here did the problem require, and what did our solution introduce? The most
valuable sentence a survey produces is often:

> the current design here is X; per the stance, X is drift rather than intent

That goes in `:drift`. Deriving *ought* from a majority vote of *is* — "most
schemas here are open, so open must be the convention" — is the failure this rule
names.

### Survey theatre is the failure mode

A fluent, generic baseline inferred from three files will read well and be worth
nothing. `:read` is required and non-empty; so is an honest `:unknowns`. **An
empty `:unknowns` is a smell, not a clean bill of health** — a survey that found
nothing it could not determine usually did not look. Same signal as the design
buffer that sweeps to nothing (§6), and the same signal as an empty `:health` on
an area anyone has worked in.

### It stays in the ledger

Per workstream, and **never written into the codebase**. A checked-in current
design rots and then lies, which is worse than one that is absent, because it is
citable. The cost is real and accepted: the same area gets re-surveyed by every
workstream that touches it. Baselines accumulate in ledgers, and a written
current design can be harvested from them later if it is ever wanted — that is a
different decision, not this one.

**The one exception is a claim.** In a modelled project a design's claims are
declared in `canvas/` as it lands, and that is not the checked-in current design
this warns against. A `Claim` is a node fukan keeps well-formed — its `:about`
can only name declared modules, operations, kinds and roles, and fukan refuses
anything else — and `land:check` holds it to the claims a round judged, so it
cannot quietly drift from what was decided. What
rots is prose nothing reads against the code, and the survey's area, shape,
health and unknowns stay in the ledger.

### Correcting a survey: replace, never append

**When you correct a claim, re-state it so it is simply true. Do not keep the
sentence that was wrong and hang an exception off it.**

This rule lives in the amender's own prompt, where it was written after being
measured: over six rounds on one baseline the composition went from 405
characters to 4091 and the shape from 271 to 2671, because every correction was
appended as a qualifier to the sentence that was wrong. Each appended clause was
then the next round's finding — the same field refuted three rounds running, for
three *different* reasons, each about something the previous amendment had added.

It is repeated here because the amender is not always what does the correcting.
When the loop's amend step fails — or you are amending by hand, which is the
common case after a `falsified` verdict you want to answer yourself — the rule
does not reach you, and a hand-amended record grows exactly the same way. One
run amended by hand nine times: composition 856 → 2326 characters, the record
16.1KB → 25.4KB, monotonic, not one field ever shrinking. It never converged.

A record that grows every round cannot converge, and not because anyone is
sloppy: every clause you add is another statement the next round has to check,
so a correction made by appending replaces one finding with several. **If a
claim needs a page of qualification to stay true, it was the wrong claim** — say
the simpler true thing instead, even if it says less, and put the exception
where exceptions go (`:health`, above).

Expect a corrected record to be about the size of the one it replaces. If yours
is materially bigger, you appended.

### When a survey turns out to be wrong

Two different things say so, at two different moments, and they are not
interchangeable.

**The design round, before anything is built.** Nothing verifies a survey before
its design: you write the survey, then the design. `bb nido:review:design` shows
its judge the survey claims the design **rests on** — its *premises*, derived
rather than listed: every claim the design carries unchanged (neither broken nor
restated) that is about an element the design's own model names, or that the
design cites by id in brackets — and asks for a ruling on each against the code.
A confirmed premise is recorded on the clearance; a refuted one makes the round
a `:resurvey`, which re-surveys **exactly that claim** and then amends the design
against the corrected survey. Survey claims the design neither rests on nor
breaks are never checked, because no decision depends on them. §7 has the
mechanics.

`bb nido:review:baseline` still runs, on demand — when you want a survey judged
whole for its own sake — and no stage of the arc and no gate waits on it.

**The code review's classification, after.** A `:review` verdict can classify a
finding as `:baseline` — the implementation ran into something the survey said
was not so. **That is not the design being wrong.** The design may be sound on a
bad premise, and the remedy is to re-survey, not to supersede. Getting these two
confused is how a sound design gets thrown away.

The second one is expensive precisely because it arrives late, which is the
argument for a design that names what it rests on: a claim the design names an
element of, or cites, is checked before the build; one it never touches is
never checked, and a survey wrong about it costs nothing until a design rests
on it.

## 5. Amending a design

A design record is **mutable across the workstream and immutable once written**.
When review shows the design itself was wrong (`:invalidated`), you do not edit
the old entry — you append a new one carrying `:supersedes {:seq <n> :why "…"}`.

The superseded record stays in the ledger. That is the point: the failure mode is
a design that stayed "true" only because nobody updated it, and the second worst
is one that was quietly rewritten so the reasoning that failed is unrecoverable.

**Amendments that each fix a distinct defect are the process working.**
Amendments that contradict each other are not: a field widened in one and left
narrow in the next means you are patching the record rather than re-thinking it,
and those contradictions are yours, not the reviewer's. When that starts, rewrite
the record whole and supersede once rather than appending another patch.

### A unit that grows: fork it, then merge it back

When work in flight turns out to need a second unit — same area, a claim the
current design does not make — do not append a second design to the workstream.
Every reader takes a workstream's newest design, so the new one would replace
the unit you are in. Fork it:

```bash
bb nido:workstream:fork :project <p> :ws-id <parent> :goal "…" :done-when '["…"]'
```

The parent's newest design has to stand — cleared or granted — and it and its
baseline must be written in the shared model. The child is a new workstream
holding its own goal, a `:fork` entry naming the parent's baseline and design,
and a baseline DERIVED from those two: the parent design laid over the parent
baseline, by id, less every claim the design declares broken. Design against
that baseline instead of surveying again; the child's design round checks the
claims its design rests on. Nothing is written on the parent.

The rounds find their workstream through the core turn they run in, and the
turn you forked from works on the parent. Hand the child to the core, which
provisions its session and runs its turns:

```bash
bb nido:activate :project <p> :ws <child>
```

Design the child like any unit. A design states only what it changes: an id it
leaves out is carried unchanged, and taking one out is said under
`:model :removed` — or, for a claim, by listing it under `:baseline :breaks`.

To bring it home:

```bash
bb nido:workstream:merge :project <p> :ws-id <child>                     # conflicts, or what the merged design carries
bb nido:workstream:merge :project <p> :ws-id <child> :file merged.edn    # append it
```

The merge combines the fork's base, the parent's current design and the child's
design by id, and names every conflict: an element or claim both sides changed
differently, a claim kept about something the combination dropped, a claim
stated against a subject only the other side restated, and a law the
declaration breaks. Settle each on whichever side is wrong and run it again —
nothing is appended while one stands. `merged.edn` holds only what you author:
summary, shape, standing, the relation to the baseline, routes, effort. The
model, the citations and the supersession come from the merge, and the ledger
refuses a `:merges` design whose model is not the combination. The merged
design is then decided like any other, and its round re-checks only what neither
unit settled: a claim confirmed on either ledger, at text, subject declarations
and subject code that have not moved since, is shown outside the round's checks.

## 6. Noticing mid-work

The record is written at hour zero. The most valuable design thoughts arrive at
hour three, from inside the code — *this boundary is in the wrong place*, *these
two things are the same thing*, *the record assumed something that isn't true*.
They arrive as interruptions, and evaluating one properly means stopping the
work, so in practice they get dropped.

`/spin-out` §1 already solved this shape for work that might leave the branch:
**noticing is free, deciding is batched.** Same move here — append one line and
carry on:

```bash
echo "- <what you noticed> (<file:line>)" \
  >> ~/.nido/sessions/<project>/<session>/design-notes.md
```

The session home, **not** the worktree: the buffer must not be able to ride along
in a commit. A separate file from `spin-outs.md` because the two route
differently — a spin-out asks *where does this work go*, a design noticing asks
*is what we said still true*.

Sweep it before you ship, and route every line:

| The noticing is | Destination |
|---|---|
| a fact about the area the baseline got wrong or missed | **append a new `:baseline`**, and cite it from the amended design record |
| a question the record can't answer yet | `:open` — amend the record |
| incompleteness you are choosing to leave | `:seams` — amend, and say what makes it visible and what closes it |
| the change cannot safely arrive in one deploy | `:phases` — amend, and read `/phase` |
| the shape you committed to cannot hold | **supersede** the record (§5) |
| a different story altogether | `/spin-out` — file it, with a ref |
| true, and not worth acting on | decline it in the layer's brief, with the reason |

Nothing is lost and nothing is smuggled — the same discipline the shipping
doctrine applies to work, applied to what you learned about the design while
doing it.

**A buffer that sweeps to nothing is itself a signal.** Zero design noticings
across a substantial change usually means the record was written once and never
looked at again — which is exactly how a design stays "true" (principle 10).

## 7. Mechanics

**Three** appends, in order — intent, baseline, design. Write the EDN to a temp
file each time; a typed report does not survive a shell argument at any useful
size. The ledger key is the `BR-####` (or the slack `:id` for a Slack-sourced
workstream); for a workstream with no ticket key, use
`bb nido:workstream:entry:add :ws-id <id>` with the same `:kind` / `:file` pair.

**First the intent**, before you have surveyed anything:

```bash
cat > /tmp/intent.edn <<'EDN'
{:format    :intent
 :goal      "what this is for — one or two sentences"
 :done-when ["what would make it done — each one falsifiable"]
 :context   "optional: why now, what prompted it"}
EDN
```

**On a workstream that already states a goal**, say how the new one stands to
it: `:supersedes {:seq <n> :why "…"}` amends that goal, and `:independent true`
opens a second unit of its own (a fork, §5, is usually the better home for
one). The append refuses an intent saying neither, naming the goal it
most likely meant. An amendment of a goal something was already built on owes
a baseline under it, its review, and a design citing both — each superseding
its own kind — and the append prints that chain as soon as the intent lands.

Skip it only when the intent is already written down: a triaged ticket's
`:triage` entry states the goal, and the design may cite that entry instead.
Nothing else is citable — a design cannot say it is *for* a review or a blocker.

**When the first message IS the description**, and nothing else — a workstream
started from the dashboard's intent bar arrives that way — the intent is not
already written down and there is no ticket to read. Write it from what you were
given, and hold yourself to the same `:done-when` bar as any other: each one
falsifiable.

If the description cannot carry that bar, **do not invent the missing half**. A
goal you guessed is worse than no goal, because everything downstream is judged
against it and nobody can tell it was a guess. Halt on a `:blocker` naming what
you would need — a `:blocker` entry puts the workstream at a gate a person owes,
and it stays there until an answer naming that blocker is recorded: a gate
button writes one, and an answer given to you in chat is recorded with
`bb nido:workstream:blocker:answer :answer "<their words>"` before you go on.
Nothing else clears it — carrying on with work does not. That round trip costs a few
minutes; a survey and a design built on an invented goal cost the whole
workstream, and the review loop will not catch it, because a design can serve a
wrong goal perfectly.

The test is the one `:done-when` already states: can you write a condition whose
failure you could observe? If yes, write the intent and carry on. If every
condition you can think of is "the person is happy with it", ask.

**A goal authored after the design is a goal the design satisfies.** That is the
same contamination §4 exists to prevent for the current-design inference, which
is why this is a separate record written first rather than a field on the design.
`:done-when` is what makes it falsifiable, and an unfalsifiable goal cannot tell
an over-serving design from a right-sized one.

**Then the baseline**, before you have decided anything:

```bash
cat > /tmp/baseline.edn <<'EDN'
{:format       :baseline
 :area         "…"
 :bounded-by   "why the boundary sits there"
 ;; ONLY for a project with a canvas/ — omit the key entirely otherwise, which is
 ;; the usual case. A selection, never prose: :bounded-by above is the prose.
 :scope        [(Band ?n) (named ?n "Lane")]
 :shape        "…"
 :model        {:elements [{:id "…" :sort :module  ; canvas identity, or an id of the record's own
                            :hides "the decision nothing outside may depend on"
                            :interface "what the rest may know"}]
                :claims   [{:id "short-stable-slug" ; never changes once written
                            :about ["…"]             ; ids of elements this model lists
                            :statement "…"           ; the composition is one of these too
                            :falsified-by "the counterexample that would make this false"
                            :evidence {:by :round}
                            :readings [{:lens :tarpit/state :verdict :derived :because "…"}]
                            :read-at ["src/…:41"]  ; optional — where you looked
                            :drift "…"}]}
 :extension-points [{:at "…" :how "…"}]
 :health       [{:id "short-slug" :axis :design :observation "…"
                 :evidence ["src/…:88"] :invisibly-incomplete? false}]
 :governing    ["refs into the stance"]
 :drift        ["…"]
 :read         ["src/…"]
 :unknowns     ["…"]
 :strata       ["…"]}          ; the strata the bound reaches, floor first; [] where none is declared
EDN
bb nido:ticket:append :project brian :br <BR-####> :kind baseline \
  :session <session> :run-id <run-id> :file /tmp/baseline.edn
```

Its element ids are canvas identities in a project with a `canvas/` and ids of
the record's own in one without (§4).

**Nothing verifies it before the design.** The survey is checked on demand,
inside the design rounds, and only where the design rests on it: write the
design next, citing the survey's seq. Its round derives the design's *premises*
— the survey claims it carries unchanged that are about an element its model
names, or that it cites by id in brackets — shows the judge those and the
claims the design breaks (as context), and has it rule each premise
`confirmed`, `refuted` or `unchecked` against the code. A refuted premise
re-surveys just that claim, and the design is amended against the corrected
survey. The landing waits on premises those rounds confirmed: `bb nido:land:check`
refuses an unconfirmed one by name, with `bb nido:review:design` as the way out.
A premise a round rules `unchecked` — out of the code's reach, a measurement, a
production record or a past revision — is owed by no later round; `land:check`
names it to whoever lands, so keep such figures out of a claim the code can check.

So name what you rest on. A claim you depend on and never name an element of
is a premise nobody checks; cite it — `[its-id]` in the shape or a claim — and
the round checks it.

`bb nido:review:baseline` remains, to judge a survey whole on demand — whether
the four derivations can be made against it, and every claim true. No stage of
the arc and no gate waits on it.

**Then the design**, declaring how the change stands to the survey:

```bash
cat > /tmp/design.edn <<'EDN'
{:format     :design
 :summary    "…"
 :shape      "…"
 :model      {:elements […] :claims […]}
 :standing   {:relation :conforms}
 :baseline   {:seq 2 :relation :within}
 :intent     {:seq 1}
 :routes     [{:health-id "short-slug" :to :spin-out
               :why "…" :ref "FU-##"}]
 :strata     []                ; the strata this change touches, floor first
 :effort     :M}
EDN
bb nido:ticket:append :project brian :br <BR-####> :kind design \
  :session <session> :run-id <run-id> :file /tmp/design.edn
```

A phased design adds `:holds` beside its `:model`. In a project with a
`canvas/`, its claims are declared in `canvas/` in the same change (§4).

Derive `<session>` from cwd and `<run-id>` from the `./run-link/` symlink target.

**Then decide against it:**

```bash
bb nido:review:design      # given all of it, should we execute on this?
```

This one loops too, and it can conclude the PREMISE was wrong rather than the
commitment — in which case it re-runs the survey and re-states the design
against the corrected one. Everything derivable is derived, so what reaches you
at the end is only the judgement that could not be.

**No person approves a design.** It is built once a decision round proceeds on
it, and the round writes the clearance itself. A round that stops for a person
(`:asked`, `:disputed`, `:underivable`) is parked as a `:blocker`; the person
answers that blocker — on the gate, or in chat as

```bash
bb nido:workstream:blocker:answer :project <p> :ws-id <id> \
  :answer "what the person said, in their words"
```

— and the next round reads the answer before it judges again. Answering never
lets the design proceed by itself. When the answer changes the design or its
goal, write the amendment instead. Its `:supersedes :why` states the question as
the person was shown it, what they accepted by answering, and their answer in
their words; `:supersedes :answers [{:seq <n>}]` names the entry of each ask it
answers. What the answer changes decides which record it amends:

- **What the work is for, or when it is done** — a `:done-when` relaxed, an
  exception made to one, the goal narrowed — supersedes the **intent**. Adopted
  into the design alone, it leaves the intent saying the opposite, and a judge
  holds the intent as the person's word and the design as its author's: it asks
  which one governs, every round and every run after, however plainly the
  design's `:why` quotes them. The intent append prints the baseline and design
  the amended goal now owes; the new design cites the new intent, and carries a
  go-ahead already given as `:granted` (below), because an answer never reaches
  across a changed premise.
- **How the design meets an unchanged intent** — supersedes the **design**.

A round pairs a record you write with the asks its `:answers` names, and stops
posing those. Without `:answers`, a design closes an ask only when it changed
something the ask is about, so a record you write to repair a finding leaves the
person's question open — give it no `:answers`. The same written by the loop's
amender answers nothing.

When you amend after the person already accepted a cost or a `:revisit` in chat,
carry it in the amendment as `:supersedes {:seq <n> :why "…" :granted "…"}`, in
their words. A round reads it as the person's reply — only on a record you
wrote, never on the amender's.

A claim whose evidence is a run the build, its tests or the landing gate makes —
reading the code cannot show it — needs no acceptance and no `:open` entry: the
judge rules it owed, and a design claim that keeps coming back unchecked is never
handed to the amender. Write it as the commitment it is.

Add `:seq <n>` to the baseline loop when the workstream holds more than one
survey and you mean a particular one; the default is the newest, which is the
wrong one whenever a narrow follow-up was written beside a broad survey.

Read back what is there with `bb nido:workstream:show :project <p> :ref <ref>`.

## Common mistakes

- **Writing the design at ship time** — by then the layers are cut and the
  record is a description of what happened. Author it at planning time.
- **Listing steps.** The schema rejects `:steps`, and that is deliberate.
- **Naming no invariants, or naming unfalsifiable ones** ("the code is clean").
  The judge has nothing to check and every finding becomes taste.
- **`:conforms` by default, without looking.** An undeclared `:extends` is how
  the next change contradicts a commitment it never knew existed.
- **Citing the stance to condemn a line of code.** The stance frames; the lanes
  and `docs/reference/` check. Cite the layer that can actually be violated.
- **Surveying the whole codebase.** Scope to the design that governs the
  behaviour, and say where you bounded it (§4).
- **Surveying three files and calling it a design.** The other half of the same
  mistake, and the more common one. `:read` and `:unknowns` are what a reader
  checks it by.
- **Writing the baseline after you know the fix.** It will validate and be worth
  nothing. Every field has to be fillable without knowing the change (§4).
- **`:load-bearing` full of things that ought to hold.** The question is what
  breaks if you violate it, and `:falsified-by` is what keeps the answer honest.
- **A claim quantified over implementations rather than stating a promise** —
  "every provider does X" has a counterexample per provider and aims the whole
  round at the code (§4).
- **Correcting by appending an exception** instead of re-stating the claim. The
  record grows, every added clause is the next round's finding, and it cannot
  converge (§4).
- **Folding a deviation into the claim** instead of recording it as `:health`
  with an `:axis`. It hides whether the design is being met AND loses the
  observation that `:routes` was supposed to decide on.
- **A survey that lists files instead of modules.** If `:composition` cannot be
  written as a sentence about how the modules produce the behaviour, the area has
  not been understood yet — and every judgement made against that record will be
  made about the implementation instead.
- **Readings that restate the property.** "the total is derived" read as
  `:tarpit/state :derived` adds nothing. A reading earns its place when it says
  something the property does not — most often about *necessity*, which is the
  question the property text usually skips.
- **Dropping a reading to quiet a round.** Losing one loses analysis whatever the
  prose still says, and the amend rounds measure it. Changing a verdict is fine
  and often right; removing the perspective is not.
- **Reporting a code defect as a survey finding.** Real, and not this pass's
  business. File it; do not let it become a round.
- **An empty `:unknowns`.** A survey that could determine everything usually did
  not look (§4).
- **Reading a `:baseline` finding as a wrong design.** The premise was wrong;
  re-survey. Superseding a sound design over it throws away the wrong thing (§4).
- **Codifying drift as intent** — "this is how it is done here" derived from a
  majority vote of what is there. Say it is drift, in `:drift`.
- **Editing a design that turned out wrong** instead of superseding it (§5).
- **Deciding at the moment of noticing** — that is the interrupt §6 exists to
  prevent. Capture the line; sweep at ship time.
- **Sweeping a design noticing into the code and not the record** — the fix
  lands, the record still describes a system that no longer exists.
- **Keeping the buffer in the worktree**, where it can ride along in a commit.
- **A phase plan with plain-string invariants** — refused on write, because
  without `:holds` the verdict pass judges the middle of a migration against the
  end of it (`/phase` §6).
- **A seam with no closure named** — "visible" was only ever half the obligation;
  the other half is what will close it, and `:permanent` is a real answer that
  has to carry its reason (principle 9).
- **Cutting a phase where a layer belongs.** If nobody is ever on the
  intermediate state, it is a layer — the merge dissolves the boundary anyway
  (`/phase` §2).
- **Naming a model element in prose in a modelled project.** Its id is its canvas
  identity; a round resolves every subject before it launches a judge, and stops
  on one the declaration does not hold (§4).
- **A design claim the canvas does not declare, or declares differently.**
  `land:check` refuses both. Declare it with the design, or supersede the design
  so it states what the declaration does (§4).
- **A design longer than its diff.** It is a plan; cut it back to claims.
- **Stating a cut in the design.** The write contract refuses `:layers`: the cut
  dies at `/land`, and a design is judged on what survives. Name the strata;
  `/stack` draws the layers from them.
- **A stratum read as `:sound` because nobody looked.** The reading is a claim a
  round refutes like any other — by a module written in another's vocabulary, a
  caller reaching past the level, or an interface wider than anything above uses.
- **Reading FIT as a demand to restructure.** It asks for a decision. A reasoned
  `:rejected` entry settles it, and a restructure you choose is a refactor-before-
  change layer, not a rewrite of the story.
