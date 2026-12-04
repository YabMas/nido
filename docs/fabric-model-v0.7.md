# The Fabric: a medium for exploring theories and keeping them true

*Draft v0.7, 2026-12-04. Supersedes v0.6. §14 lists what changed and why.*

---

## 1. Vision

**Understanding lives in people.** Naur argued that programming is mainly the building of a theory: the understanding that lets someone relate the program to the world, justify each part of it, and respond to change. That understanding can't be fully written down. As Polanyi put it, we know more than we can tell. It grows in people, through exploring ideas, synthesizing them and seeing them materialize. Code, specs and strategy documents are what it leaves behind, not the thing itself. The same holds well beyond software: designing a product, developing a business or shaping a sales approach is also a matter of forming an understanding of the thing being made.

**A canvas, not a container.** As AI takes over more of the making, the human place in this work doesn't shrink. It becomes clearer: people are where understanding happens. AI takes on the cruft: the drafting, the searching, the implementing. What's left for people is the part that matters, which is cultivating understanding. The workbench doesn't hold the theory. It's the medium in which people explore it, more fluidly and more deeply than was possible before.

**The fabric.** The medium is one space with three axes. Each axis is a relation with two directions, and each direction is a question and a movement:

| Axis | Relation | Direction | Question | Movement |
|---|---|---|---|---|
| **Purpose** | `realizes` | up | *Why does this exist?* | **Orient** |
| | | down | *How is this brought about?* | **Realize** |
| **Composition** | `contains` | out | *What is this part of?* | **Compose** |
| | | in | *What is this made of?* | **Decompose** |
| **Generality** | `instantiates` | out | *What is this an instance of?* | **Conceptualize** |
| | | in | *Where does this idea take shape?* | **Materialize** |

The purpose axis is a ladder of **levels**, from the domain down to the implementation. Each level is a plane in which the structures of that step are expressed. The generality axis runs from the thing being made out to generic ideas: **concepts**, which are understood on their own terms and are not about our thing at all. Every level's structures draw on concepts, so the generality axis permeates the whole ladder.

Every element can be reached from every other, and carries its rationale.

**A living theory.** A theory is only useful while it stays true, and the thing being made keeps changing. So the fabric does more than record the theory. Wherever it states claims, it also knows which of them are still wanted and which are still met. A change in the code, a new finding in the research or a withdrawn purpose propagates to exactly the parts of the theory that relied on it, and the kind of work needed to restore them follows from why they fell. Forming the theory and keeping it alive are two distinct concerns. Each is usable on its own.

**The theory hardens where precision is written.** Where nothing is claimed, the fabric is lenient: ideas may be half-formed and nothing is enforced. Where claims are written, a calculus decides what stands. A claim is a predicate, and its answer comes either from computation or from a judge. The fabric treats both the same way, and only records which it was.

**Correct is not the same as right.** Liveness guarantees, rigorously, that the theory is consistent with the thing being made, relative to the claims that were written. Whether those are the right claims is a question of meaning, and it stays with people. Verification is the fabric's job. Validation is ours.

---

## 2. Sources

| Source | Contribution |
|---|---|
| **Naur**, *Programming as Theory Building* | The purpose of the medium: support the theory held by people. Every element carries **rationale**. Change enters through the theory, or the theory decays. |
| **Engelbart**, *Augmenting Human Intellect* | The stance: tools exist to amplify human understanding. |
| **Polanyi**, *Personal Knowledge* | Understanding is personal and partly tacit. The **operational principle**. Mechanisms rely on the laws of nature without being explained by them, which becomes **grounding** here. |
| **Rasmussen**, abstraction hierarchy | Two **orthogonal** hierarchies: means and ends (**up = why, down = how**) and whole and part. They are the purpose and composition axes. |
| **D. Jackson**, *The Essence of Software* | Concepts with **one purpose**. Composition with **synergy**. **Integrity**. |
| **Suh**, *Axiomatic Design* | **Independence**: uncoupled requirements and parameters keep change local. |
| **Carnap**, explication | Concepts are refined from a vague *explicandum* to a precise *explicatum*. |
| **Toulmin**, *The Uses of Argument* | Claim, grounds, warrant, **rebuttal**. |
| **Parnas**, *On the Criteria…* | A unit hides its internals. What crosses its boundary has to be stated. |
| **Benveniste et al.**, *Contracts for System Design* | The **discipline**: assumptions and guarantees, with composition, refinement and conjunction. |
| **Doyle**, *A Truth Maintenance System* | The **mechanism**: nodes, justifications, defeaters, well-founded support. |
| **Zave & M. Jackson**, *Four Dark Corners of Requirements Engineering* | What is **required** and what is **true** are different moods. They become *wanted* and *met*. New in v0.7; see Q3. A statement is *about* phenomena; one party must satisfy it *alone*. |
| **van Lamsweerde**, goal-oriented requirements engineering (KAOS) | A goal is refined until each leaf is under the **responsibility of a single agent**. One owner per claim. |
| **ISO/IEC/IEEE 42010** | One model, many **computed views**. Correspondences and rationale are first-class. |

Further formal underpinnings are in §13.

---

## 3. Architecture

```
┌────────────────────────────────────────────────────────────────┐
│ consumers            a project's canvas · nido · the explorer   │
├────────────────────────────────────────────────────────────────┤
│ fukan.fabric         a grammar tier, beside fukan.common        │
│   liveness           verdicts · rebuttals · acceptances         │
│                      justifications · wanted · met              │
│   theory             axes · levels · bridges · concepts         │
│                      links · claims · framework vocabularies    │
├────────────────────────────────────────────────────────────────┤
│ fukan kernel         declarations · facts · rules · denials     │
│                      stable identity · content digests          │
└────────────────────────────────────────────────────────────────┘
```

**The fabric is not core.** It is a vocabulary, and it contributes only what any vocabulary may:

| Kernel form | What the fabric contributes |
|---|---|
| declaration | its sorts and relations (§4–6) |
| rule | the calculus (§9.5), as derived relations |
| denial | the well-formedness laws (§9.4) |
| fact | one producer, which reads the evidence ledger (§7.2) |

**What the fabric asks of the kernel.** Two facilities, both generic:

1. every node has a **stable identity** and a **content digest**, readable from rules;
2. a producer's fact may **refer to an authored node** by that identity.

The second and the identity half of the first exist today. Digests do not: the kernel must stamp one per node at assembly, and the code extractor must supply a digest of each function's source (§15, V2).

**Two tiers inside the fabric.** *Theory* is usable alone: it is a medium for forming and exploring a theory, with claims as written statements. *Liveness* adds verdicts and the calculus. It reads theory's structure and never changes it. A fabric can be partly live and partly free.

**Consumers.** A project authors its concepts, links, claims and justifications in its canvas. A workbench such as nido runs sessions, writes verdicts, rebuttals and acceptances to the ledger, and reads back what is due.

---

# Theory

## 4. The space

### 4.1 Three axes

An **axis** is a relation that is acyclic and has two named directions. The fabric declares three. The kernel has no notion of an axis: an axis is a relation plus an acyclicity law, and the declaration only tells the explorer and the movements which relations to follow.

- **Purpose** (`realizes(lower, upper)`). The lower element is how the upper one is brought about. It joins elements of different levels.
- **Composition** (`contains(whole, part)`). It joins elements of one level. This is the genus fukan's vocabulary already has.
- **Generality** (`instantiates(specific, general)`). It points at a concept. It joins our thing to an idea, or a more specific idea to a more general one.

Purpose and composition are different hierarchies and are easy to confuse. A module's operations are its *parts*. A module *realizes* a use case. Rasmussen keeps the two orthogonal, and so does the fabric.

### 4.2 Levels and bridges

A **level** is a position on the ladder, expressed in a vocabulary: the domain in entities and attributes, the code design in modules and operations, the implementation in namespaces and functions. An element's level follows from its sort. A concept states its level.

A level's elements have one of two origins:

- **authored** in the canvas, or
- **produced** from an *external*: code, tickets, documents. A producer reads the external and emits facts.

Origin is a property of the level. It says nothing about where the level sits: a domain declared in source is produced, and sits at the top.

A **bridge** is a declared step between two levels. It says:

- how **pairs** arise: stated one by one, or derived by a rule (for instance by matching names);
- what the step must **preserve**: for each relation of the upper level, a predicate on the lower one (§5.2), or nothing.

The declared bridges *are* the ladder. Levels are nodes, bridges are edges, and the graph they form must be acyclic. It need not be a chain: presentation and structure can both bridge to functionality.

fukan's existing `correspond` is a bridge: its lower level is produced, its pairs are derived, and everything it preserves is computed. It is one corner of the space of bridges, not a special case.

A level need not be modelled at all. Where an external has no extractable structure, an element simply **anchors** an artifact, and claims about it are decided by judged predicates that read the artifact. Modelling the bottom as a level is optional precision.

### 4.3 Concepts and the two sheets

Fixing the generality of an element gives two sheets of the same space:

- the **concept sheet**: generic ideas, researched, explicated, compared, combined, invented;
- the **realization sheet**: the thing being made.

Each sheet has the full ladder and its own composition. A concept has a level: *spaced repetition* is a domain-level idea, *event sourcing* a design-level one. Within the concept sheet, `realizes` reads as a **known realization** (*progress tracking* is typically realized by *event sourcing*).

`instantiates` is the only relation between the sheets.

```
            concept sheet                      realization sheet

  domain    Progress tracking  ◀─ instantiates ──  Mastery
                 ▲                                    ▲
                 │ realizes                           │ realizes
                 │                                    │
  design    Event sourcing     ◀─ instantiates ──  MasteryLog
```

When such a square closes, the generic argument for the known realization transfers to ours (§8.4).

### 4.4 Links

Every element and link carries informal **rationale** (Naur). A link has identity and content when it is authored. A pair derived by a bridge is a tuple and has no identity of its own.

| Link | Between | Content |
|---|---|---|
| `realizes(lower, upper)` | elements on one sheet, on bridged levels | how the lower brings about the upper |
| `contains(whole, part)` | elements on one sheet and one level | none |
| `instantiates(s, g)` | any element → a concept of the same level | **kind**, **β** (binding), **cancelled** claims |

An `instantiates` link has a **kind**: *instance* (our thing is one), *specialization* (a narrower idea), or *explication* (a precise idea replacing a vague one, Carnap).

A link is **informal** by default: it records a relationship and its rationale, and nothing follows from it. **Formalizing** a `realizes` or `instantiates` link makes it pass claims (§6.3).

A formal link passes every claim of its target that it does not **cancel**. What the source adds are simply its own claims. So:

- a **faithful** instance cancels nothing and adds nothing;
- a **deviation** cancels or adds something;
- a **synthesis** draws on several concepts and adds one new purpose.

**Groups** are named, possibly overlapping selections. In this version a group is a lens only (Q6).

---

## 5. Concepts and claims

### 5.1 Concept

> **A concept is a purpose plus the claims it owns.**

A concept has exactly one **purpose**, which gives it its identity. A concept with no claims yet is still a concept: a named purpose, open for work.

Any other element *may* state a purpose. An element with nothing above it on the purpose axis must, since its why cannot be reached by orienting.

### 5.2 Claim

> **A claim is a predicate applied to an element.**

| Aspect | Values | Meaning |
|---|---|---|
| **owner** | exactly one element | who answers for it |
| **footprint** | one or more elements | what the predicate reads |
| **kind** | guarantee · assumption | what the owner promises · what the owner relies on |
| **source** | computed · judged | how the predicate is answered |
| **form** | from a framework | what sort of statement it is |

Every predicate has the same signature: subjects in, a **verdict** (holds or fails) and a **trace** out. The source only says where the answer comes from:

- **computed**: a rule over the current model. Always fresh. Needs no record.
- **judged**: a test, a person or a language model. The answer is recorded, and is good until something in its trace changes.

A language-model judge is how a subjective property is approximated as an objective one: the judgement is cached as a fact and then propagates like any other.

A claim has a stable identity. Rewording it changes its digest, not what points at it.

**Owner and footprint are different things.** What a statement refers to may be plural. Who answers for it is singular. The footprint bounds what a verdict on the claim may read; it is never a list of co-owners. This is the position of every source consulted: a requirement is a goal under the responsibility of a single agent (van Lamsweerde); a specification is what the machine must satisfy alone (Zave & Jackson); a contract belongs to one component (Benveniste); a violated assertion blames one party (Meyer; Findler & Felleisen).

A claim with no owner is **unassigned**. It may exist while a theory is being formed, but it cannot be live.

A statement that seems to belong to several elements is one of three things:

| Kind | Shape | Where it belongs |
|---|---|---|
| **collective** | true of them together | a guarantee of the whole that contains them; later refined into guarantees of the parts (§6.4) |
| **distributive** | true of each of them | a claim of a concept each of them instantiates, giving each an obligation (§6.3) |
| **reliant** | one promises, reading the others | a guarantee of that one, with assumptions about the others (§6.2) |

A collective statement about elements that no whole contains shows that the composition answering for it has not been declared.

**One proposition, one owner, one level.** A statement holding several propositions that can fail independently is **compound**, and it is not one claim. Its shapes map onto what the model already has:

| Shape | Becomes |
|---|---|
| unrelated clauses joined by "and" | separate claims, each with its own owner |
| an argument written inline ("A does X, B does Y, so Z") | a justification: the premises are other elements' guarantees, the conclusion is the owner's |
| a contract beside how a part meets it | the contract at the upper unit; the rest inside the part (§6.1) |
| a design statement beside a fact about the implementation | the design half at its level; the other an obligation or evidence below (§6.6) |
| "nothing but X does Y" | open (Q13) |

A compound statement is tolerated while a theory is being formed, flagged like an unassigned claim, and refused once it is meant to be live.

Form is judged apart from truth. Whether a claim is one proposition, and within its project's bounds, is a verdict on its text alone, given when the text is written and carried until the text changes. A judgement of truth that is carried (§9.4 L8) is not asked again, so a form defect missed then would never be seen; a separate form verdict on every new or changed text closes that. Mechanical signs, such as several sentences or clauses joined by a conjunction, are computed and shown to that judge.

### 5.3 Frameworks as vocabularies

A framework enters in exactly one way: as **claim forms** plus **checks** (advisory queries over those claims). Frameworks can be added, combined or dropped without changing the model.

| Framework | Claim forms | Checks |
|---|---|---|
| **Polanyi** | *operational principle*: "if X is done, Y is achieved" | none |
| **Jackson** | *state*, *action*, *operational principle* | one purpose per concept; integrity |
| **Carnap** | *definition* | explication criteria on links of kind *explication* |
| **Suh** | *requirement → parameter* | independence across concepts |
| **Toulmin** | *warrant*, *qualifier* | none |

A mechanism is a concept whose claims are mostly operational principles. A distinction is one whose claims are mostly definitions.

---

# Liveness

## 6. Contracts: how claims attach to the structure

This is the discipline, taken from assume-guarantee contracts. It says what a claim may rest on.

### 6.1 Units and interiors

> **An element that owns at least one claim is a unit. Unclaimed elements beneath it are its interior.**

"Beneath" means reached by `contains` inward, stopping at other units. An interior never crosses a level: what realizes a unit is not inside it (§6.6). Artifacts anchored in a unit's interior are **held** by it.

Writing a claim on an interior element **carves it out** as a unit. From then on, the unit above can rely on it only through its claims.

Missing claims make reasoning *pessimistic, not wrong*: a unit without claimed parts is judged as a whole, and any change in its interior touches it.

### 6.2 Assumptions are the only way out

A unit's guarantees are what it promises. Its assumptions are everything it relies on from outside itself. **A unit reaches outside its interior only through an assumption** (law L7). This is what makes propagation deterministic: what a unit depends on is written down, not inferred.

### 6.3 Refinement: a formal link passes claims

For a formal link ℓ from *s* to *t*, every claim γ of *t* that ℓ does not cancel gives *s* an **obligation** ω(ℓ, γ): owned by *s*, of the same kind as γ, reading γ under ℓ's binding.

This is one rule for both link kinds:

- down the ladder, an obligation is what the upper element demands of its realizer;
- from a concept, an obligation is what the idea commits its instance to.

A source that wants to stand independently of its target cancels the claim and states its own.

### 6.4 Composition and grounding

A unit's guarantee may follow from the guarantees of its parts. A unit's assumption may be met by a sibling's guarantee, argued at the whole that contains both. An assumption may be **grounded** in the guarantee of a concept: this is how understanding of the world enters the reasoning (Polanyi).

An assumption that nothing justifies stands only by a person's **acceptance**.

### 6.5 Conjunction

Contracts also have a third operation, conjunction: several viewpoints on one component. It is what groups-as-perspectives would be. Deferred (Q6).

### 6.6 Realms: each level answers for itself

Each level of the ladder is a **realm** with its own claims and verdicts, and the calculus runs inside it. No status in one level is computed from another level's.

- **A level is valid on its own terms.** A design is live when its claims are wanted and argued: its justifications hold within the design, and their traces read design texts only. Whether the code matches the design is no concern of the design. Zave and Jackson separate the two the same way: that the specification and what is known of the world entail the requirement (*S, K ⊢ R*) is checked without the machine; that the machine satisfies *S* is a separate question.
- **Down: obligations.** A formal `realizes` link passes the upper level's claims to the lower element as obligations (§6.3). Meeting them is evidence in the lower level, traced against the lower level's content.
- **Up: rebuttals only.** When work below finds the level above wrong (an assumption false, a contract unachievable), that finding is recorded as a rebuttal on the upper claim, assumption or justification, and reopens the upper level exactly there. An unmet obligation below never changes the upper level's status on its own.
- **The world enters as assumptions.** What a design relies on about its platform or the existing system (*K*) is an assumption of the design, grounded in a concept or judged by a **survey**, and open to rebuttal from below. A survey is evidence on the assumption itself, traced against what it read of the world. A survey that finds the assumption false is a rebuttal. Reading the code this way does not compute the design's status from the implementation's: it judges one design claim, as any judge does.
- **A level is ready when its own claims are met and none of its assumptions is rebutted.** This is nido's clearance: the design holds on its own terms, and what it assumed of the world has been looked at and not found false. It is a status of the design level alone.

Within one level, recursive design is composition: open a part, design its inside against its contract, go back up when a finding says so.

---

## 7. Verdicts

### 7.1 Records

| Term | Meaning |
|---|---|
| **Evidence** | A recorded verdict on a judged claim, an obligation, a justification or a rebuttal. It has a judge, a time and a **trace**: everything it read, with the digest each item had then. The trace always includes the subject itself. |
| **Rebuttal** | A recorded reason against something. It is aimed **at truth** ("this does not hold") or **at demand** ("this should not be required"). A failing verdict on something whose latest verdict held raises a rebuttal at truth: a regression. A failing verdict on something that never held is simply not met. |
| **Acceptance** | A person's decision to carry a rebuttal or an assumption as residual risk. It records who, when, and the digest of what was accepted. |

### 7.2 The ledger

Evidence, rebuttals and acceptances are appended to a ledger, never edited. A producer reads the ledger into facts. Because a record is valid by digests alone, it is valid on any branch whose content matches.

Computed claims never appear in the ledger. Their answer is part of the model.

---

## 8. The mechanism

This is the mechanism, taken from truth maintenance. It is independent of content: it sees only nodes and justifications.

### 8.1 Nodes and justifications

A **node** is a claim or an obligation. A **justification** argues that a target node follows from an ordered list of premise nodes. It has an owner, and it can itself be judged and rebutted.

> A node is **met** when it is unrebutted and either its own verdict holds or **some** justification for it is met.
> A justification is met when its own verdict holds, it is unrebutted, and **every** premise is met.

Support must be well-founded: nodes that justify only each other are not met.

### 8.2 Where justifications come from

Justifications are authored, or minted by rule from the structure. The mechanism does not ask which.

| Origin | Target | Premises |
|---|---|---|
| authored: **composition** | a guarantee of a unit, or an assumption of one of its parts | guarantees of its parts |
| authored: **fulfilment** | an obligation of a unit | the unit's own guarantees; how a lower level meets what the upper demands |
| authored: **grounding** | an assumption of a unit | guarantees of concepts |
| minted: **adoption** | an obligation ω(ℓ, γ) through an `instantiates` link | γ, with a verdict that the source conforms |
| minted: **permission** | an obligation ω(ℓ, α) for an assumption α | α |

An assumption about the world needs no justification: it is judged directly, and a survey is its evidence (§6.6).

Premises are always guarantees, except in permission. A unit's own assumptions are context for its arguments, never premises of them: a guarantee stands relative to its owner's assumptions.

### 8.3 Two statuses

A claim has two independent statuses, and each travels one way.

- **Wanted** travels down the ladder and into parts. An element is wanted while it is undisputed and something it realizes, or the whole it is part of, is wanted. A claim is wanted while it is undisputed and its owner is wanted. An obligation is wanted while its link is formal and undisputed and the claim it came from is wanted.
- **Met** travels out of parts and in from concepts, through justifications (§8.1), within one level. Nothing is met across levels: a lower level meets its own obligations and reaches the level above only by rebuttal (§6.6).

Together:

| Wanted | Met | Status | What it means |
|---|---|---|---|
| yes | yes | **live** | certified |
| yes | no | **due** | work is needed |
| no | either | **moot** | its why has moved |

Keeping the two apart keeps propagation exact. When a part breaks, the claim above it is unmet but still wanted, so sibling realizers are untouched. When a purpose is disputed, what realizes it becomes moot, and its guarantees are not thereby called false.

### 8.4 By pattern

A justification in the concept sheet is a **generic argument**. For a known realization it is a fulfilment: the lower idea meets the obligation the upper idea passes down, as §6.6 requires across levels. When our elements instantiate its target and premises faithfully, our own justification may rest on it: a minted justification whose premises are the generic justification and the relevant obligations. If the generic argument is later rebutted, ours is no longer met.

### 8.5 Blame

Among the due nodes, a **root** is one whose failure is its own: no justification for it is otherwise sound but waiting on a premise. Everything else due is a **consequence**.

- A unit is **activated** when it owns a root, or must answer an open rebuttal.
- A unit is **exposed** when it owns only consequences.
- A unit is **reoriented** when it owns something moot.

Work is at the roots. An assumption that fails because a justification's premise fell is a consequence for the unit that assumed it; the root lies with whoever owns the premise.

---

## 9. Formalization

*This section is a restatement of §4–8 and is not yet proved. P1–P7 are claims to re-derive. The core of the calculus (`met`, `wanted`, `due`) has been run in fukan's engine on a toy model (§15, V1); obligations, minted justifications and the unit statuses have not.*

### 9.1 Sorts

```
El                  elements;  Con ⊆ El  concepts
Lvl                 levels
Lnk                 authored links
Claim, Jus          claims, justifications
Art                 artifacts (external content)
Ev, Rbt, Acc        evidence, rebuttals, acceptances
J, H, T             judges; digests; totally ordered instants
```

`ω(ℓ, γ)` denotes an obligation. `Node = Claim ⊎ { ω(ℓ, γ) }`.

### 9.2 Base relations (facts)

```
level      : El → Lvl
bridge     ⊆ Lvl × Lvl                       (lower, upper), declared
contains   ⊆ El × El                         (whole, part)
realizes   ⊆ El × El                         (lower, upper); authored, or derived by a bridge
instantiates ⊆ El × Con                      (specific, general)
purpose    : El ⇀ Txt
anchor     ⊆ Art × El
refers     ⊆ (El ⊎ Art) × (El ⊎ Art)         what a vocabulary says reaches what

axis, src, tgt : Lnk → …                     axis ∈ {realizes, instantiates}
kind       : Lnk ⇀ {instance, specialization, explication}
formal     ⊆ Lnk
cancelled  ⊆ Lnk × Claim
β          : Lnk → Binding

owner      : Claim ⇀ El,  Jus → El           owner(ω(ℓ,γ)) = src ℓ;  at most one
reads      ⊆ Claim × El                      the footprint
kind       : Claim → {guarantee, assumption} kind(ω(ℓ,γ)) = kind(γ)
source     : Claim → {computed, judged}
form       : Claim → Form
target     : Jus → Node
prem       : Jus × ℕ ⇀ Node                  ordered premises

computed   : Node ⇀ {holds, fails}           answered by rules over the model
subj       : Ev → Node ⊎ Jus ⊎ Rbt ⊎ (Lnk × Claim)
verdict    : Ev → {holds, fails}     by : Ev → J
trace      : Ev → 𝒫((El ⊎ Art ⊎ Claim ⊎ Jus ⊎ Lnk) × H)
aim        : Rbt → Node ⊎ Jus ⊎ Lnk ⊎ El     against : Rbt → {truth, demand}
of         : Acc → Rbt ⊎ Node                read : Acc → H
at         : Ev ⊎ Rbt ⊎ Acc → T
h          : El ⊎ Art ⊎ Claim ⊎ Jus ⊎ Lnk → H    current digest
```

`(ℓ, γ)` as a subject of evidence is the **conformance** of `src ℓ` to γ.

### 9.3 Derived structure

```
unit(u)        ⇔ ∃ ν ∈ Node. owner(ν) = u
below(x, y)    ⇔ contains(y, x)                      never across a level
inside(x, u)   ⇔ unit(u) ∧ ¬unit(x) ∧ ( below(x, u) ∨ ∃ y. below(x, y) ∧ inside(y, u) )
interior(u)    = {u} ∪ { x | inside(x, u) }
holder(a, u)   ⇔ unit(u) ∧ ∃ x ∈ interior(u). anchor(a, x)
part(x, p)     ⇔ unit(x) ∧ ( contains(p, x) ∨ ∃ y. contains(y, x) ∧ inside(y, p) )
realizer(x, p) ⇔ unit(x) ∧ ( realizes(x, p) ∨ ∃ y. realizes(x, y) ∧ inside(y, p) )
root(e)        ⇔ purpose(e) defined ∧ ¬∃ y. realizes(e, y) ∧ ¬∃ w. contains(w, e)
```

### 9.4 Laws (denial constraints)

- **L1. Axes are acyclic.** `realizes⁺`, `contains⁺` and `instantiates⁺` are irreflexive. `bridge⁺` is irreflexive.
- **L2. The ladder.** `realizes(x, y) ⇒ bridge(level x, level y)`, and x and y are on the same sheet. `contains(w, x) ⇒ level(w) = level(x)`, same sheet. `instantiates(s, g) ⇒ level(s) = level(g)`.
- **L3. Purpose.** Every concept has exactly one purpose. Every element with nothing above it has one.
- **L4. Cancellation.** `cancelled(ℓ, γ) ⇒ owner(γ) = tgt ℓ`.
- **L5. Justification form.** For a justification `j` owned by `p`, target and premises fit one row of §8.2, and `target(j)` is not among its premises.
- **L6. Well-founded support.** The graph from each premise to its justification's target is acyclic.
- **L7. Encapsulation.** For `refers(a, b)` with `a` in `interior(u)` and `b` outside it, `u` owns an assumption about `b` or about a unit whose interior holds `b`.
- **L9. Footprint.** Every element a claim reads is in the interior of its owner, or is one its owner has an assumption about.
- **L10. Relevance.** Every guarantee below the top of a level's ladder is a premise, directly or through justifications, of an obligation the unit carries from above or of a guarantee of the unit that contains it. A guarantee that serves nothing is flagged while a theory is being formed and refused once live, as for compound claims (§5.2). Computed.
- **L11. Instantiation.** A claim whose footprint shares an element with the footprint of a concept's claim is owned by a unit that instantiates that concept, or that cancels the claim. A part that touches a concept without instantiating it is flagged while a theory is being formed and refused once live. Computed.
- **L8. Trace locality.** Evidence on a claim traces only the claim, its footprint and what the footprint's elements hold. Evidence on any node owned by `u` stays within `interior(u)`, what `u` holds, and `u`'s own claims. Evidence on an obligation or a conformance also traces its link and target claim. Evidence on a justification traces the justification and its target and premises. Evidence on a claim also traces the claims of the concepts its owner instantiates, and evidence on a justification the claims of the concepts its premises' owners instantiate: a concept a unit instantiates is part of what its claims mean, and a change to it must make them due (`fabric-w4b-design-loop.md`, addendum). Every trace contains its subject.

### 9.5 The calculus

All derived, never stored.

```
valid(e)        ⇔ ∀ (a, v) ∈ trace(e). h(a) = v
latest(x, e)    ⇔ subj(e) = x ∧ valid(e) ∧ ¬∃ e'. subj(e') = x ∧ valid(e') ∧ at(e') > at(e)
holds(x)        ⇔ computed(x) = holds ∨ ∃ e. latest(x, e) ∧ verdict(e) = holds

accepted(x)     ⇔ ∃ c. of(c) = x ∧ read(c) = h(x)
cleared(ρ)      ⇔ accepted(ρ) ∨ ∃ e. latest(ρ, e) ∧ verdict(e) = fails ∧ at(e) > at(ρ)
open(ρ)         ⇔ ¬cleared(ρ)
unrebutted(x)   ⇔ computed(x) ≠ fails ∧ ¬∃ ρ. aim(ρ) = x ∧ against(ρ) = truth  ∧ open(ρ)
undisputed(x)   ⇔                       ¬∃ ρ. aim(ρ) = x ∧ against(ρ) = demand ∧ open(ρ)

── wanted ─────────────────────────────────────────────────────────────────────
wanted(e)       ⇔ undisputed(e) ∧ ( root(e) ∨ e ∈ Con
                                    ∨ ∃ y. realizes(e, y) ∧ wanted(y)
                                    ∨ ∃ w. contains(w, e) ∧ wanted(w) )          e an element
wanted(γ)       ⇔ undisputed(γ) ∧ wanted(owner γ)                                γ a claim
wanted(ω(ℓ,γ))  ⇔ formal(ℓ) ∧ ¬cancelled(ℓ, γ) ∧ undisputed(ℓ) ∧ wanted(γ)

── met ────────────────────────────────────────────────────────────────────────
met(j)          ⇔ holds(j) ∧ unrebutted(j) ∧ ∀ i. met(prem(j, i))
justified(ν)    ⇔ ∃ j. target(j) = ν ∧ met(j)

met(γ)          ⇔ unrebutted(γ) ∧ ( holds(γ) ∨ justified(γ) )                    γ a guarantee
met(α)          ⇔ unrebutted(α) ∧ ( justified(α) ∨ accepted(α) )                 α an assumption
met(ω(ℓ,γ))     ⇔ unrebutted(ω) ∧ ( holds(ω) ∨ justified(ω)
                    ∨ axis(ℓ) = instantiates ∧ met(γ) ∧ holds((ℓ, γ)) )          adoption
met(ω(ℓ,α))     ⇔ unrebutted(ω) ∧ ( justified(ω) ∨ accepted(ω) ∨ met(α) )        permission

── status ─────────────────────────────────────────────────────────────────────
unassigned(γ)   ⇔ owner(γ) undefined                 never wanted, so never live or due
live(ν)         ⇔ wanted(ν) ∧ met(ν)
due(ν)          ⇔ wanted(ν) ∧ ¬met(ν)
moot(ν)         ⇔ ¬wanted(ν) ∧ ¬unassigned(ν)

waiting(ν)      ⇔ ∃ j, i. target(j) = ν ∧ holds(j) ∧ unrebutted(j) ∧ ¬met(prem(j, i))
rootcause(ν)    ⇔ due(ν) ∧ ¬waiting(ν)

activated(u)    ⇔ ∃ ν. owner(ν) = u ∧ rootcause(ν)   ∨  ∃ ρ. open(ρ) ∧ answerable(ρ, u)
exposed(u)      ⇔ ∃ ν. owner(ν) = u ∧ due(ν) ∧ ¬activated(u)
reoriented(u)   ⇔ ∃ ν. owner(ν) = u ∧ moot(ν)
answerable(ρ,u) ⇔ owner(aim ρ) = u ∨ src(aim ρ) = u ∨ aim ρ = u
```

- **Negation.** `valid`, `latest`, `cleared`, `unrebutted` and `undisputed` do not depend on `wanted` or `met`. `wanted` and `met` are each positive in themselves. `due`, `moot`, `waiting` and the unit statuses sit above both.
- **The universal in `met(j)`** is over a variable number of premises. It is written as a walk along the premise order, so that the recursion stays positive. Minted justifications have a fixed number of premises.
- **Newest valid evidence decides**, and a regression leaves a rebuttal behind, so an older passing verdict cannot quietly return when the failing one is invalidated.

### 9.6 Properties (to re-derive)

- **P1. Determinism.** For a given fact base, every status is uniquely determined.
- **P2. Locality.** If a change alters only what is inside `interior(u)`, a node not owned by `u` changes status only if a guarantee of `u` changes status. *Sketch:* by L8 no evidence outside `u` reads `u`'s interior, and by L7 nothing outside depends on it except through `u`'s claims.
- **P3. Gradual precision.** Carving a unit out of an interior, and justifying the outer unit's claims from the new unit's guarantees, never activates the outer unit for a later change that leaves those guarantees met.
- **P4. Rebuttals are not cleared by rewording.** Only acceptance, or newer evidence on the rebuttal, clears one. An acceptance lapses when what it accepted is reworded.
- **P5. Roots suffice.** If every root cause is restored without altering any claim, everything due becomes live. *This is weaker than v0.6's "exact work": a fix that alters a claim can create new work.*
- **P6. Soundness, relative to two obligations.** *Trace completeness* and *judge determinacy*. For computed claims both are trivial. For a test they hold. For a person or a language model, determinacy is a stated assumption: the verdict is a cached judgement.
- **P7. Demand does not flood.** A node that becomes unmet never makes another node unwanted, and a node that becomes unwanted never makes another node unmet.

---

## 10. Movements, sessions and change

### 10.1 Orient: acquiring the theory

Every session starts as a newcomer. **Orient** follows `realizes` upward (*why does this exist?*), `contains` outward (*what is it part of?*), `instantiates` outward (*what idea is this?*), and the claims, rationale and rebuttals along the way. That gives the session a **theory-shaped context**: the closure of a focus in the fabric, not a pile of files.

For people, orienting is also how they stay in contact with the theory while agents do the making. Reviewing a change through the fabric keeps the theory with its holders.

### 10.2 What to do, derived from why

| Cause | Movement | Session |
|---|---|---|
| A guarantee is due and nothing justifies it | **decompose** | re-argue it from its parts, or carve out a part |
| An obligation from the level above is due | **realize** | build or change the lower level until it meets the obligation |
| A rebuttal from the level below | **orient**, then **decompose** | reopen the upper level at the rebutted claim, assumption or justification |
| A justification is rebutted | **realize** | redesign how the parts or realizers bring it about |
| An obligation from a concept is due because the concept's claim fell | **conceptualize** | revisit the idea, find other prior art, or cancel and state our own |
| A conformance is no longer valid | **materialize** | realign with the idea, or record the deviation |
| An assumption has no justification and no acceptance | **conceptualize** or **compose** | ground it in a concept, or have a sibling guarantee it |
| An element is moot | **orient** | find what it now serves, or withdraw it |
| A concept's claim is rebutted | concept sheet | explicate, revise or synthesize anew |

**Materialize** is also started deliberately: when a synthesis formed in the concept sheet is ready to land.

### 10.3 Flags: advice for the unclaimed part

Where no claims are written, nothing is due. The workbench still reports **flags**:

- **novel**: an element that instantiates nothing;
- **drift**: a deviation with no rationale;
- **scatter / tangle**: many realizers for one element / one realizer serving many;
- **unbounded**: an artifact held by no unit;
- **unbridged**: a level with elements nothing realizes, where a bridge is declared;
- **framework checks** (§5.3).

**Due is an obligation. A flag is advice.** Writing claims turns advice into obligations.

### 10.4 Change sets

A **change set** adds, alters or withdraws elements, links, claims, justifications and artifacts.

- It is **complete** when nothing it touched is due and every rebuttal it raised is cleared.
- Two change sets **interfere** when one writes what the other's evidence read, or both write the same thing.

**Change enters as purpose.** A new demand starts as an element placed up and out before it is realized downward. A change set that adds artifacts anchored to nothing, or elements with no why and no idea, is flagged **unplaced**. Unplaced change works, but it erodes the theory: Naur's decay, made visible when it happens.

Sessions produce change sets, evidence with traces, and rebuttals. *Who* acts stays outside the model, except that a verdict names its judge and an acceptance its person.

### 10.5 The design loop

Design proceeds inside one level, one focus area at a time. You work on a unit's inside against its contract, open a part once the unit is promising, and go back up when a finding says so (§6.6). A first run of this loop (`fabric-w4-levels-authoring.md`) showed five rules it needs, a second run (`fabric-w4b-design-loop.md`) refined them, and replaying that run under per-claim carry added the last. They are rules of the process, not of the calculus.

- **A contract stays a contract.** A part's contract states what the part guarantees and assumes, never how it meets them. A justification at a level cites contracts only. Detail that a level's argument needs from inside a part shows the cut is wrong, or that the detail belongs to a concept. A project sets a bound on contract size. A contract over the bound is flagged, like a compound claim.
- **A level is sound when no blocking finding is open.** A finding is either **blocking** (a claim does not follow, an assumption is false, a contract cannot be met) or **refining** (it would be clearer, tighter or more complete). Refining findings are recorded and left to the author. A fresh reviewer always finds something, so "nothing found" is never the stopping rule. Severity is a property of the finding, not of the reader. A reviewer sees the verdicts already recorded on the claims it judges, and must give a reason to raise a matter's severity.
- **An inconsistency between parts is a missing contract claim.** Two parts that must agree do so through a contract or a concept. When a review finds their insides at odds, the finding is on the level above: a claim is missing there.
- **A survey is done once.** A check of an assumption against the world is evidence on that assumption, with a trace (§6.6). Later rounds reuse it until its trace moves, and are never asked to read the code again. A survey reads only what the assumption is about, so its trace is narrow. It is keyed on what the assumption means, not on its wording: a rewording that a judge rules equivalent keeps the survey.
- **Standing concerns are concepts.** What a project must get right everywhere is declared once as concepts with claims, and a part that touches it instantiates the concept. Examples: who may see a person's identity, how fresh a read must be, what a failed read shows. Each instance receives the concept's claims as obligations (§6.3). This is what puts the concern into every review that should ask about it, at every level.
- **Find before you declare.** Before a part is opened, the concepts already declared in the level are searched for ones its contract touches, and so are the concepts the existing system realizes. A part instantiates an existing concept rather than restating it. A concept found in the existing system is an assumption about the world, not a settled truth: it is surveyed and can be rebutted, and the existing system's defects come with it otherwise. A cross-part argument, such as several parts counting the same people, is carried once by the concept, not argued again at the level above.
- **One whole reading before a level is ready.** Carrying verdicts (§9.4 L8) means a review judges only what changed. That is most of the saving, and it has a residual: a fresh reader sometimes finds a fault in text nobody changed, and a focus area cannot see an inconsistency between parts' insides. So before a level is declared ready, one reviewer reads the whole of it once, with the recorded verdicts beside it. What it finds is handled like any other finding. This is nido's two-readings rule applied to design. In the replay of the second run, 2 of 33 blocking findings needed such a reading, and the flat review found five inconsistencies between parts that no focus area contained.

---

# Putting it together

## 11. Example

The domain is an educational platform, with three levels: *domain*, *design*, *implementation* (produced from code), bridged in that order.

**Concept sheet.**
- *Forgetting* (domain). Guarantee *f₁*: "memory decays unless retrieved", judged, with a literature review as evidence.
- *Spaced repetition* (domain). Guarantee *s₁*: "reviewing at increasing intervals keeps recall high". Assumption *s₂*: "memory decays unless retrieved", **grounded** in *f₁*.
- *Progress tracking* (domain). Guarantee *p₁*: "the estimate reflects demonstrated performance".
- *Event sourcing* (design), a known realization of *Progress tracking*, with a generic justification of *p₁* from its own guarantee "state is a fold over an append-only log".

**Realization sheet.**
- `Mastery` (domain), purpose "estimate durable mastery". It formally instantiates *Spaced repetition* and *Progress tracking*. It owns *m₁*: "mastery decays and is re-earned through attempts". It carries the obligations ω(*s₁*), ω(*s₂*) and ω(*p₁*). It is a synthesis: one added purpose.
- `MasteryLog` and `MasteryProjection` (design) realize `Mastery`. They start unclaimed, so they are in its interior, and so is the code the bridge pairs them with.

**Scenario 1: an implementation change.** Someone changes the projection's code. The evidence that the code meets the obligations `MasteryProjection`'s design passes down read that code, so it is no longer valid, and those obligations are due. The projection's implementation is activated: a **realize** session. Nothing above it moves: neither the design nor `Mastery` depends on the code's status. Within the implementation it is pessimistic, because the whole unit is re-judged.

**Scenario 2: carving out.** In the implementation, the log's code gets the computed guarantee *l₁*: "events are append-only and ordered". The projection code's obligation is now justified from *l₁* and a guarantee of its own. A later change inside the log's code that keeps *l₁* holding no longer re-judges the projection (P3). In the design, because `MasteryLog` instantiates *Event sourcing*, its obligation from *p₁* is met by that concept's generic argument (§8.4).

**Scenario 2b: a discovery below.** While building the log, the implementer finds that the event store cannot order appends across shards. That is recorded as a rebuttal on the design's assumption "the store orders appends". The design is reopened exactly there: `MasteryLog`'s design unit is activated, and the session goes back up to it. Code being unfinished never did this; the rebuttal did.

**Scenario 3: a rebuttal in research.** A study finds that decay depends strongly on material type. It is recorded as a rebuttal at truth on *f₁*. Then *f₁* is unmet, so the grounding of *s₂* is unmet, so *s₂* is due. That is a consequence for *Spaced repetition*; the root is *f₁*, and *Forgetting* is activated. In `Mastery`, ω(*s₂*) is unmet too, so `Mastery` is exposed, with a **conceptualize** movement on offer. *s₁* still stands, since a guarantee stands relative to its owner's assumptions, so ω(*s₁*) is untouched.

**Scenario 4: a purpose is withdrawn.** The product drops durable mastery in favour of course completion. A rebuttal at demand is recorded on `Mastery`. `Mastery` is no longer wanted, so neither are `MasteryLog` and `MasteryProjection`, which realize nothing else, nor their claims. All three units are reoriented. Nothing is called false: *l₁* still holds of the code. The concepts those elements instantiate, *Event sourcing* among them, are where the **conceptualize** movement points when deciding what the design should become.

---

## 12. Generality, and how it lands

The model has no software-specific parts. Levels, bridges and externals change by domain:

| Theory of… | Levels | Externals | Typical judges |
|---|---|---|---|
| a software system | domain · functionality · design · implementation | code | rules, tests, review |
| a product | users & jobs · capabilities · experience | specs, designs, tickets | studies, metrics |
| a business | market · offering · operations · finances | plans, contracts | data, interviews |
| a sales approach | segments · propositions · motions | playbooks, decks | win/loss records |

Outside software, more predicates are judged and fewer levels are modelled, so traces are coarser and reasoning more pessimistic. The model stays sound, and P3 says where to invest in precision.

**In fukan today.**

| Fabric | Already present |
|---|---|
| `contains` | the `contains` genus in `fukan.common.vocab.grouping` |
| a bridge | `correspond`, with its components per sort |
| a derived `realizes` pair | `corresponds` |
| a preserved relation, computed | a realization-map entry and its `realized-*` rule |
| a produced level | the `code` and `domain` producers |
| a computed claim, universally stated | a law |
| digest of an authored element | the `elements` verb |

fukan's current `plane` label says which producer a node came from. In this document's terms it marks a produced level's origin.

**In nido today.** nido's ledger already holds claims about elements, evidence by round, test or law, verdicts, retractions, and a standing derived on every read. It is a specific instance of the liveness tier. A load-bearing property is a claim; an invalidating verdict is a rebuttal on a justification; a superseded premise is a trace that no longer matches. nido would keep its sessions, rounds and records, write to the fabric's ledger, and read `due` and `activated` back.

nido's claims name the elements they are about, with no owner: of 889, 598 name more than one. Each of those is collective, distributive or reliant (§5.2), and moving to the fabric means saying which, after splitting the compound ones: 27 of a sample of 60 were several claims in one.

---

## 13. Formal underpinnings

- **Deductive databases.** Facts, stratified rules, denial constraints, perfect-model semantics (Apt, Blair & Walker; Przymusinski). This is fukan's kernel.
- **Truth maintenance.** `met` is a justification-based TMS (Doyle). The set of leaves a node finally rests on is its environment (de Kleer); it is a reading, not part of the calculus.
- **Assume-guarantee contracts** (Benveniste et al.). Composition is the `contains` axis; refinement is a formal link on either other axis; conjunction is deferred.
- **Requirements and the world** (Zave & M. Jackson). Optative and indicative statements; here, `wanted` and `met`.
- **Build systems** (Mokhov, Mitchell & Peyton Jones). `valid` is a verifying trace; P2 and P3 are early cutoff.
- **Gradual typing** (Siek & Taha; Wadler & Findler on blame). Precision where written; §8.5 assigns blame.
- **Eliminative argumentation and assurance cases** (Bloomfield & Rushby; Kelly). Claims stand when every doubt is refuted or accepted. Argument patterns are generic justifications.
- **Explication** (Carnap). A kind of `instantiates` link.
- **Belief revision** (Alchourrón, Gärdenfors & Makinson), with Quine's web of belief as the counterpoint. The model never chooses what to give up; it reports what fell and who must answer. Its locality is a deliberate bet against holism.

---

## 14. Changes from v0.6

| v0.6 | v0.7 | Why |
|---|---|---|
| Two planes, two axes | One space, three axes; two sheets and many levels | `realizes` was carrying both means-ends and whole-part |
| Slices, informal | Levels, with declared bridges | slices had no formal counterpart |
| Liveness is a layer of fukan core | The fabric is a grammar tier; the kernel adds identity and digests only | the kernel ships no vocabulary |
| A claim is a statement with evidence | A claim is a predicate with a marked source | one signature for computed and judged answers |
| Discharge, in two forms | Justification; forms are laws about premises | the mechanism is content-independent |
| δ: cancelled, preserved, lifted | cancelled only; preserved is the default; lifted is "own claims" | less to author; a concept's new claim reaches its instances |
| Inheritance along `instantiates` | Obligations along any formal link | one rule for both link kinds |
| Links always pass claims | Only formal links do | linking loosely must be free |
| One status, `stands` | Two statuses, `wanted` and `met` | demand and truth travel in opposite directions |
| An owner's assumption may be a premise | Never | a guarantee stands relative to its assumptions |
| `activated` = owns something stale | activated, exposed, reoriented, by root cause | v0.6's prose and formula disagreed |
| "By pattern" is an evidence method | A minted justification | a trace records content, not status |
| A failing verdict is only a verdict | A regression raises a rebuttal; a never-held claim is just not met | an older pass could return; an unbuilt claim is not refuted |
| `realizes` extends interiors; realizers can justify upper claims | Each level is a realm; down by obligations, up by rebuttals only | a design is valid on its own terms; implementation truth must not flow into it |
| Acceptance is a bare mark | It records who, when and what was read | it must lapse when the claim is reworded |
| Groups may own claims | Groups are lenses | deferred with conjunction |
| `owner` and `About` both present, unrelated | One owner; a footprint that bounds the trace; an unassigned status | responsibility is singular in every source consulted; reference is plural |
| A claim is a statement | One proposition, one owner, one level; compounds flagged while drafting, refused when live | 27 of 60 sampled nido claims were several claims in one |
| The world enters as assumptions, grounded in a survey | A survey is evidence on the assumption; a level is ready when its claims are met and no assumption is rebutted | nido's clearance waits on premises checked against code, and must not become a cross-level computation |
| A guarantee may serve nothing | L10 Relevance | nido's goal-served check also asks whether a claim serves any part of the intent; the model could not say it |
| No design process | §10.5: contracts bounded, blocking vs refining findings, surveys reused, standing concerns as concepts, find before declare | the first levels-authoring run did not converge, re-read the code every round, and missed concerns nobody asked about |
| A verdict's trace holds what it read | It also holds the concepts its owner, or its premises' owners, instantiate; L11 Instantiation; form judged apart from truth; one whole reading before ready | replaying per-claim carry on the second design-loop run: 7 of the 9 blocking findings carry would have lost need one of these, and the other 2 need the whole reading |
| P5 exact work; interference by activated sets | P5 roots suffice; interference by reads and writes | the originals overclaimed |

---

## 15. Open questions and verification

**Being verified now.**

- **V1. The universal in a stratified engine.** *Verified 2026-12-04 on a toy calculus (claims, justifications, evidence, rebuttals) written as `defrelation`s and read by laws.*
  - **The walk works.** `met` written as a walk over ordered premises compiles, stratifies and gives the expected answers on thirteen cases, including alternative justifications, a zero-premise justification, cleared and accepted rebuttals, and a two-claim cycle (neither is met). On synthetic graphs it matched an independent fixpoint. `wanted` in the opposite direction and `due` above both are accepted.
  - **The direct form is refused, loudly.** "No premise is unmet" is rejected as unstratifiable, and a law reading it makes the whole check undecidable. So the walk is required, not a preference.
  - **Two encoding constraints.** fukan's datalog has no arithmetic, so "the next premise" needs either a registered successor predicate or a helper relation ("nothing in between"). A negation whose variable is only compared, never bound, is refused; "no later evidence" must go through a named helper.
  - **Cost grows with the depth of support.** A graph of 2,000 claims and 2,000 justifications with shallow support evaluates in 1 to 2 s. A single chain 1,000 justifications deep takes 8 s for `met` and 28 s for `due`; at 2,000 deep `met` alone takes 35 s, and `due` would approach the 120 s budget of a law. The cause of the quadratic growth is not diagnosed. Every query recomputes the whole fixed point.
  - *Not tested:* obligations as pairs, the minted justifications of §8.2, and the unit statuses of §9.5.
- **V2. Identity, digests, producer references.** *Verified 2026-12-04 by running a throwaway vocabulary and producer through fukan's real plug-point.*
  - **Identity exists.** Every node carries a stored `:entity/id` that a rule reads by direct access. On fukan's own model all 1,184 nodes have one and all are distinct, and ids were identical across two JVM runs. An authored id is the declaring namespace plus the var symbol, so renaming the symbol or moving the file changes it.
  - **Producer references work.** A produced fact can target an authored node, or carry its id as a string and be joined in a rule. The string join is the better encoding for evidence: a record whose subject is gone simply fails to join, and a law finds it as an orphan.
  - **Digests do not exist in the model.** The only digest is computed in the CLI. The smallest change is to compute one at assembly from the instance value (sort, name, doc, scalars, slot targets by id) and store it outside the `val/` attributes. Computing it from the rendered form instead costs about 6 ms per node and roughly doubles fukan's own build.
  - **Code has no body digest.** The extractor stores no source text, location or hash for a function or namespace. A function's digest would today move with its name, flags and calls, not its body. Hashing the source slice is an extractor change.
  - **Two silent failures to close.** A reference to a missing id builds without error, and two roots with the same id merge into one node.
  - *Not tested:* a trace as nested (id, digest) pairs under one evidence node, and cost at the scale of a large codebase.

**Open.**

- **Q1. Claim formality.** A judged predicate is prose. β applied to prose is only a glossary. Is that enough, or do claims need templates?
- **Q2. Framework checks.** Which stay advisory and which may a project promote to laws?
- **Q3. Two statuses.** `wanted` and `met` come from outside the original sources. The alternative is one status and a special rule against flooding. Is the split worth its weight?
- **Q4. Concept levels.** L2 requires an instance and its concept to share a level. Is that a law or a flag? A concept's level is stated for now; inferring it from instances may be enough later.
- **Q5. Obligations do not nest.** A formal link passes its target's own claims, not the obligations its target carries. An element restates what it demands of its realizers. Is that the right grain?
- **Q6. Groups and conjunction.** When do perspectives own claims, and how do they combine with the unit above?
- **Q7. Laws as claims.** A fukan law is a computed claim stated of every model, with no owner. Should project laws become owned claims, so that a violation is blamed on a unit?
- **Q8. Derived pairs.** A bridge's derived pair has no identity. Computed predicates need none. Is anchoring an artifact always enough for judged ones, or do some bridges need authored links?
- **Q9. Where the ledger lives,** and whether the concept sheet is shared across projects.
- **Q10. Granularity of digests.** Per artifact or per block; per claim or per element.
- **Q12. Sound, not yet true.** *Resolved 2026-12-05 by §6.6.* Design review's "owed" ruling mixed two realms. Soundness is the design's own status: its claims argued within the design. "Not yet true" is an obligation due in the implementation. Neither is computed from the other.
- **Q13. Door claims.** "Nothing but X does Y" obliges everything not named. Is it a guarantee of the whole system, which must then be a declared element, or an assumption of X about its environment?
- **Q14. Every part of W does P** is both collective and distributive. Proposed tie-break: it is the whole's guarantee, refined onto its parts.
- **Q15. Compound statements.** *Decided 2026-12-05 (§5.2).* Flagged while a theory is being formed, refused once live, as for unassigned claims. Nearly half of the multi-element claims sampled in nido's canvas are compound, so migration splits before it assigns owners. Door clauses remain with Q13.
- **Q11. Names.** *Unit*, *sheet*, *due*, *moot* and *reoriented* are working terms.

---

## References

- Naur, P. (1985). *Programming as Theory Building.*
- Engelbart, D. (1962). *Augmenting Human Intellect: A Conceptual Framework.*
- Polanyi, M. (1958). *Personal Knowledge.* Polanyi, M. (1966). *The Tacit Dimension.*
- Jackson, D. (2021). *The Essence of Software.*
- Suh, N. P. (1990). *The Principles of Design.*
- Carnap, R. (1950). *Logical Foundations of Probability*, ch. 1.
- Toulmin, S. (1958). *The Uses of Argument.*
- Rasmussen, J. (1985). *The Role of Hierarchical Knowledge Representation in Decisionmaking and System Management.*
- Parnas, D. (1972). *On the Criteria To Be Used in Decomposing Systems into Modules.*
- Zave, P. & Jackson, M. (1997). *Four Dark Corners of Requirements Engineering.*
- van Lamsweerde, A. (2009). *Requirements Engineering: From System Goals to UML Models to Software Specifications.* Letier, E. & van Lamsweerde, A. (2002). *Agent-Based Tactics for Goal-Oriented Requirements Elaboration.*
- Meyer, B. (1992). *Applying "Design by Contract".* Findler, R. & Felleisen, M. (2002). *Contracts for Higher-Order Functions.*
- ISO/IEC/IEEE 42010:2022. *Architecture description.*
- Apt, K., Blair, H. & Walker, A. (1988). *Towards a Theory of Declarative Knowledge.*
- Doyle, J. (1979). *A Truth Maintenance System.* de Kleer, J. (1986). *An Assumption-based TMS.*
- Benveniste, A. et al. (2018). *Contracts for System Design.*
- Mokhov, A., Mitchell, N. & Peyton Jones, S. (2020). *Build Systems à la Carte: Theory and Practice.*
- Siek, J. & Taha, W. (2006). *Gradual Typing for Functional Languages.* Wadler, P. & Findler, R. (2009). *Well-Typed Programs Can't Be Blamed.*
- Bloomfield, R. & Rushby, J. (2020). *Assurance 2.0: A Manifesto.* Kelly, T. (1998). *Arguing Safety.*
- Baldwin, C. & Clark, K. (2000). *Design Rules, Vol. 1.*
- Alchourrón, C., Gärdenfors, P. & Makinson, D. (1985). *On the Logic of Theory Change.*
- Quine, W. V. O. (1951). *Two Dogmas of Empiricism.*
