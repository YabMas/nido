---
name: design
description: Envision what a change commits the project's design to, in one stage — affirm what the design already says about the change's scope, envision how the design meets each part of the goal, and converge it on fukan's fabric until it clears. Works the same in a project with a canvas and in one whose design nido holds. How to write claims at the right grain, the :design record, and what to do with what the converge verb hands back. Usage: /design
---

# /design

> **Harness-side skill, owned by nido.** Lives at `nido/.claude/skills/design/`
> and is injected into every spawned session's composed `.claude/skills/`.
> Sibling of `/stack`, `/spin-out` and `/phase`.

## What this is

`/stack` cuts work **vertically**, `/spin-out` **horizontally**, `/phase`
**temporally**. This skill is the frame all three cut against: it says what the
work is *for* and what it commits the system to. Run it at planning time, before
any code — a design written at ship time describes what happened.

**The failure it prevents:** a finding is only meaningful relative to an intent.
With no stated design, "this is wrong" and "this is not what we decided" are
indistinguishable, and every reviewer re-derives the design from the diff.

## 1. The design is the project's; the change edits it

There is ONE design per project, and a change edits it the way it edits code:

- **A project with a canvas** (`canvas/`, as nido and fukan have) declares its
  design there — Modules, their Operations, Kinds, Claims — checked in, and tied
  to the code by correspondence. You edit `canvas/` in your worktree.
- **A project without one** (brian) has a design **nido holds** for it, as facts:
  empty at first, it grows as workstreams land. Your change establishes the part
  it needs — the elements covering its scope, their claims, the code realizing
  each — in the `:design` field of its record, and landing folds that into the
  project's design for the next change to find.

Everything else is the same in both. A project fully on the canvas simply finds
more already there and has less to establish.

**Read the stance first.** `cat .claude/skills/design/stances/default.md` (or
`<project>.md` where a project diverges — it wins outright). Cite the stance for
*which register you are in* and whether a boundary carries its weight; cite the
checkable layer (`.claude/agents/lane-*.md`, `docs/reference/`) to call a line
wrong.

## 2. The stage: affirm → envision → converge

Before it: the **intent**, `:goal` and `:done-when` (§5). Each `:done-when` line
becomes a *part* of the goal, and the design must meet every part.

### Affirm — what the design already says about your scope

Name the namespaces the change touches and ask:

```bash
bb nido:design:affirm :scope '[nido.coordinator.lane.pipeline nido.review.envision]'
```

For each namespace it prints the design elements its code realizes and the
claims whose footprint reaches its code — what you must keep true, or change on
purpose — or **NOT COVERED**, which your design establishes. It also lists public
functions in scope the design does not account for. Read the claims it prints:
they are the survey. There is no separate survey record.

### Envision — how the design meets each part

1. **Edit the design** where the change moves it: add or amend the elements,
   operations and claims it needs (canvas: in `canvas/`; held: in the record's
   `:design` delta). In a canvas, write a claim **inside the form of the
   element that owns it** — `(Claim id "…" {…})` nested in its Module,
   Operation, Kind or Role form, with no `:owner` (the form fills it) and no
   `:reads` when it reads only its owner. An area whose claims still sit in
   `canvas/claims/<area>.clj` moves them in when a change touches it — never as
   a sweep — and the session that moves them runs `bb nido:fabric:retrace`
   before its review, so what was judged of them carries to their new ids. A
   docstring carries no weight: say what must hold in a claim, never in an
   element's docstring, and cite no claim there. Establish every NOT COVERED namespace in scope: its element,
   the operations its public functions realize, the claims its behaviour keeps.
2. **Say which element serves which part** (`:serves`) — every part served.
3. **Argue each one** (`:argue`): for an element and a part it serves, the claims
   that — held together — meet the part, and why in a sentence. The judge rules
   whether the argument holds, so an argument resting on a claim that does not
   say what the part needs fails.

Then append the record (§4) and converge.

### Converge — until it clears

```bash
bb nido:review:design
```

It reads the design, routes every open item to exactly one actor, lets the judge
answer what is routed to it, and reads again — until nothing is left for the
judge. Then it clears the design (exit 0) or tells you who owes what:

| it says | it means | you do |
|---|---|---|
| `split it` | a claim bundles several statements | rewrite it as several claims |
| `amend it` | the judge found the claim — or an argument — false | change the claim, the argument, the design, or the code it reads; or, if the risk is acceptable, see *assumptions* |
| `argue it` | a part's obligation has no argument | add the `:argue` entry |
| `place it` | no element serves a part | add the element to `:serves`, establishing it if needed |
| `declare it … or make it private` | a public function in scope realizes no element | add its operation to the design, or make it private |
| `owed by the person` (exit 3) | assumptions the design rests on await acceptance | put each to the person; on their word, `bb nido:design:accept :claim <id>` |

Edit, supersede the record if the record changed (§5), and run it again. **Only
what moved is asked again**: every judgement is traced at what it read — the
claim, the elements it reads, the code realizing them — so a body edit re-asks
the claims reading that code, a docstring or comment edit re-asks nothing, and a
claim you did not touch keeps its verdict. Small changes reconverge in one short
round.

It asks only about what **serves this change** — the claims your arguments rest
on, transitively. A claim elsewhere your code happens to break is the landing's
to find, not this stage's to ask about.

**A claim your change states is argued here, not judged true.** A claim the
change brings, or one whose statement it rewrites, is judged for its form and
argued for, but never checked against the code: the code that makes it true is
not built yet. It waits on the build, and the implementation review judges it
once it is. Only claims main's design already holds are judged against the code
as it is. Likewise `declare it … or make it private` names only the public
functions your change leaves unaccounted for — not those main already did.

**No person approves a design.** It clears when nothing is left for the judge or
for you, every part is met — or waits only on your own claims being built — and
no assumption it rests on is refuted. The one thing it waits on a person for is
an assumption: a part argued only through one they have not accepted is not met,
so it holds back the clearance, and the landing after it, until they accept it.
An unaccepted assumption no part needs holds nothing back — it stays visible
until they answer.

## 3. Claims — at the grain of the design

A claim is **one checkable statement** about the system's high-level design:
what a module's API promises, an invariant across modules, what an operation
guarantees. Not a step, not a private function's mechanics.

- **Name modules and operations, never private functions.** A claim `:reads` the
  elements it is about. A claim about one operation reads that operation, not
  its whole module: the judgement is then traced at that operation's code and the
  private functions it calls, and an edit elsewhere in the module does not ask it
  again. A claim about the module as a whole reads the module.
- **One statement.** "X and Y" is two claims; the form judge splits it back to
  you otherwise.
- **State a class, not its members.** A claim that lists an inventory — every
  launcher, every route, every reader of a namespace — is false the day a member
  is added. Write the class the members share ("every namespace that requires
  X"), and where a `canvas/` law can check the class, write that law instead.
- **Contracts are declarations, not claims.** What an operation takes and
  returns is its signature in the design; correspondence checks it against the
  code on every landing. Spend claims on behaviour.
- **Guarantee or assumption.** A guarantee is something the design makes true
  and the judge checks. An **assumption** is something it relies on and cannot
  check — a person accepts it. A risk you choose to carry is an assumption, and
  accepting it is the person's act.
- **Owner.** Every claim has an owner — the element it belongs to. A claim with
  none is outside the design.

## 4. The record

One `:design` entry, appended to the ledger:

```clojure
{:format     :design
 :envisioned true
 :intent     {:seq 3}                       ; the intent it meets
 :summary    "2–4 sentences: what this change makes true of the system"
 :scope      ["ns.one" "ns.two"]            ; the namespaces it touches
 :serves     {"canvas.x.y/elem" [1 2]}      ; element → the Done-when parts (1-based) it serves
 :establishes {"canvas.x.y/holder" [1]}     ; optional: the element holding a generic the change
                                            ; states, linked with no obligation — its instances are
                                            ; owed, and no argument is (a drain's claim)
 :argue      [{:element "canvas.x.y/elem" :part 1
               :premises ["canvas.claims.x/the-claim"]   ; claim ids that, held together, meet the part
               :because  "why they are enough, in a sentence"}]
 ;; only in a project whose design nido holds — the change's delta to it, by bare name:
 :design     {:elements {"store" {:doc "The run store." :code "app.store"
                                  :children ["store-runs"]}
                         "store-runs" {:doc "runs: the runs kept." :code "app.store/runs"}}
              :claims   {"runs-ids" {:doc "runs never returns a run without an id."
                                     :owner "store" :reads ["store-runs"]}}
              ;; a role names the elements that play it; a generic states one claim of every
              ;; element its :select chooses — fukan makes one instance per element, owned by it
              ;; a role may instead DESCRIBE its players (:derive, a selection binding ?n over the
              ;; design and the code); its players are both. Describe, never list, what the code
              ;; already says: "every namespace whose code reaches app.store by any path"
              :roles    {"readers" {:doc "Elements that read the run store." :plays ["store-runs"]}
                         "store-reachers"
                         {:doc "Namespaces whose code reaches app.store, by any path."
                          :derive [(is ?n :fukan.common.extraction.clojure.module/Ns)
                                   (contains ?n ?f) (calls+ ?f ?g) (contains ?d ?g)
                                   [?d :entity/name ?dn] [(clojure.string/starts-with? ?dn "app.store")]]}}
              :generics {"reads-by-id" {:doc "The reader looks runs up by id, never by scan."
                                        :owner "store"
                                        :select [(plays ?r ?n) [?r :entity/id "design:readers"]]}}}
 :rejected   [{:alternative "…" :why-not "…"}]   ; optional
 :open       ["…"]                               ; optional
 :supersedes {:seq 4 :why "…"}                   ; when it replaces an earlier design
 :effort     :M}                                 ; optional
```

Element and claim ids: in a canvas, the canvas identity (`canvas.ns/name`); in a
held design, the bare names its `:design` declares. A generic's `:select` is read by
fukan, so it names a held role or element by its design identity, `design:<name>`. A
generic's instances are never written: fukan makes one per element its selection
chooses, `<generic>@<element>`, each owned by its element.

**A role says WHO, all at once — never progress.** Players a description finds are
code nodes (namespaces, functions) or declared elements, never invented ones: don't
declare a Region or an element per namespace just to name it a player; describe the
set (`:derive`). Keep the description STABLE under the fix the claim asks for: a
player must not leave the role because it was fixed. "Reaches the store by any path"
keeps a namespace routed through the door; "holds a connection itself" is the
violation itself, and every fix would unbind its player — the reading flags that as
`:unbound`, and a drain cannot exit while one stands. A role never grows "as the
drain reaches it": batches are the schedule.

**Every reading reads the whole source.** A held design names its code, but the
Design stage, a drain's census and the implementation review all extract the
project's source roots whole (`ev/tip-src`): a function's fingerprint holds the
calls it makes, so a reading of less would fingerprint the same unchanged code
differently and no verdict would carry between them — and a role's `:derive` finds
players wherever a call path starts. Naming an element's `:code` says what realizes
it, not what is read.

```bash
cat > /tmp/design.edn <<'EDN'
…
EDN
bb nido:workstream:entry:add :kind design :file /tmp/design.edn
```

**What is not in it:** file lists, step lists, ordering. If it would be stale
after the first commit, it is plan, not design.

## 5. The intent, and amending

**The intent comes first,** before you have decided anything:

```clojure
{:format    :intent
 :goal      "what this is for — one or two sentences"
 :done-when ["each a falsifiable condition — each becomes a part the design must meet"]}
```

On a workstream that already states a goal, say how the new one stands to it:
`:supersedes {:seq <n> :why "…"}` or `:independent true`. If the description
cannot carry a falsifiable `:done-when`, do not invent one: halt on a `:blocker`
naming what you need, and record the answer with
`bb nido:workstream:blocker:answer :answer "<their words>"`. In a turn nido runs, ask through
nido's ask tool instead: nido records the answer, and the commit gate refuses that verb.

**A design is immutable once written.** When it turns out wrong — the converge
verb refuted it, review found it wrong, the goal moved — append a new one with
`:supersedes {:seq <n> :why "…"}` and converge again. A goal amended after a
design was written owes a design under the new goal; the intent append says so.

## 6. Noticing mid-work

When you notice, while building, that the design is wrong or incomplete, capture
the line and keep going; sweep it into a superseding design before you ship. Code
that moves the design with the record left behind describes a system that no
longer exists — and the landing check will say so.

## Common mistakes

- **A claim about a private function.** It is the operation's business; claim
  what the operation guarantees.
- **A claim that reads a whole module when it is about one operation** — every
  edit to the module then asks it again.
- **Two statements in one claim.** Split.
- **Claiming a signature.** Declare it; correspondence checks it.
- **An argument that names claims not about the part.** The judge fails it.
- **A part nothing serves.** Every `:done-when` line needs an element.
- **Establishing the whole codebase.** Establish the scope's namespaces — the
  next change establishes the next.
- **Accepting an assumption on the person's behalf.** Only their word.
- **Editing a written design** instead of superseding it.
