# The Fabric: a medium for exploring theories and keeping them true

*Draft v0.6, 2026-12-03*

---

## 1. Vision

**Understanding lives in people.** Naur argued that programming is mainly the building of a theory: the understanding that lets someone relate the program to the world, justify each part of it, and respond to change. That understanding can't be fully written down. As Polanyi put it, we know more than we can tell. It grows in people, through exploring ideas, synthesizing them and seeing them materialize. Code, specs and strategy documents are what it leaves behind, not the thing itself. The same holds well beyond software: designing a product, developing a business or shaping a sales approach is also a matter of forming an understanding of the thing being made.

**A canvas, not a container.** As AI takes over more of the making, the human place in this work doesn't shrink. It becomes clearer: people are where understanding happens. AI takes on the cruft: the drafting, the searching, the implementing. What's left for people is the part that matters, which is cultivating understanding. The workbench doesn't hold the theory. It's the medium in which people explore it, more fluidly and more deeply than was possible before.

**The fabric.** The medium has two planes:

- the **Concept plane**, where ideas are understood on their own terms: researched, explicated, compared, combined, invented;
- the **Realization plane**, where the thing being made takes shape, seen through slices, and refined towards what can be handed off.

Two axes run through both planes, and each axis has two directions:

| Axis | Direction | Question | Movement |
|---|---|---|---|
| **Purpose** (`realizes`) | up | *Why does this exist?* | **Orient** |
| | down | *How is this brought about?* | **Realize** |
| **Idea** (`instantiates`) | out | *What is this an instance of?* | **Conceptualize** |
| | in | *Where does this idea take shape?* | **Materialize** |

In the Realization plane, *down* leads from what we make to how we make it. In the Concept plane, *down* leads from an idea to its known realizations. *Out* leads to more general ideas, from our thing or from a more specific idea. *In* leads from an idea to its specializations, and from there into our thing. That last step is how a synthesis formed in the Concept plane gets materialized. Orienting is also how a theory is acquired, by a person joining the work or by an agent starting a session.

Every element can be reached from every other, and carries its rationale.

**A living theory.** A theory is only useful while it stays true, and the thing being made keeps changing. So the fabric does more than record the theory. Wherever it states claims, it also knows which of them still stand. A change in the code, or a new finding in the research, propagates to exactly the parts of the theory that relied on it, and the kind of work needed to restore them follows from why they fell. Forming the theory and keeping it alive are two distinct concerns. Each is usable on its own, and together they make a theory that knows which of its parts still hold.

**The theory hardens as it moves down.** At the top, the fabric is lenient: ideas may be half-formed and nothing is enforced. Where claims are written, a calculus decides what stands. Below the delegation boundary, definitions are produced and checked mechanically. One medium covers all three regimes, and the boundaries between them move wherever you write claims.

**Correct is not the same as right.** Liveness guarantees, rigorously, that the theory is consistent with the thing being made, relative to the claims that were written. Whether those are the right claims (purposes worth having, concepts that matter, nothing important missing) is a question of meaning, and it stays with people. Verification is the fabric's job. Validation is ours.

---

## 2. Sources

| Source | Contribution |
|---|---|
| **Naur**, *Programming as Theory Building* | The purpose of the medium: support the theory held by people. Every element carries **rationale**. Change enters through the theory, or the theory decays. |
| **Engelbart**, *Augmenting Human Intellect* | The stance: tools exist to amplify human understanding. Today that largely means automating everything around it. |
| **Polanyi**, *Personal Knowledge* | Understanding is personal and partly tacit: *we know more than we can tell*. The **operational principle**: how a mechanism achieves its purpose. Mechanisms rely on the laws of nature without being explained by them, which becomes **grounding** here. |
| **D. Jackson**, *The Essence of Software* | Concepts with **one purpose**. Composition with **synergy**. **Integrity**: composing must not break a part. |
| **Suh**, *Axiomatic Design* | **Independence**: uncoupled requirements and parameters keep change local. |
| **Carnap**, *Logical Foundations of Probability* (explication) | Concepts are refined by **explication**: from a vague *explicandum* to a precise *explicatum*, judged by similarity, exactness, fruitfulness and simplicity. |
| **Toulmin**, *The Uses of Argument* | Claim, grounds, warrant, **rebuttal**. The shape of liveness propagation. |
| **Rasmussen**, abstraction hierarchy | Direction carries meaning: **up = why** (orient), **down = how** (realize). |
| **Parnas**, *On the Criteria…* | A unit hides its internals. What crosses its boundary has to be stated. |
| **ISO/IEC/IEEE 42010** | One model, many **computed views**. Correspondences and rationale are first-class. |

Formal underpinnings are in §12.

---

## 3. Architecture

The model has three layers. Each builds on the one below it.

```
┌───────────────────────────────────────────────────────────────┐
│ 3  Liveness propagation                                       │
│    claims · discharges · evidence · rebuttals                 │
│    units & interiors · inheritance · grounding · calculus     │
├───────────────────────────────────────────────────────────────┤
│ 2  Theory building                                            │
│    Concept plane · Realization plane                      │
│    concepts · elements · groups · realizes · instantiates     │
│    framework vocabularies (Polanyi · Jackson · Carnap · Suh)  │
├───────────────────────────────────────────────────────────────┤
│ 1  fukan core                                                 │
│    facts · stratified rules · laws as denials                 │
│    content hashes · computed views                            │
└───────────────────────────────────────────────────────────────┘
```

1. **fukan core** (§3.1) ships no domain vocabulary. It evaluates a deductive presentation (facts, rules, laws) to a stratified fixed point, and computes every view from it.
2. **Theory building** (§4–5) is the fabric itself: the two planes, their elements and links, and concepts with their framework vocabularies. On its own, it's a medium for forming and exploring a theory.
3. **Liveness propagation** (§6–9) adds claims and a calculus over them. It reads the structure of layer 2 (which units, which parts, which instances) and never changes how layer 2 behaves. Claims are optional: a fabric can be partly live, partly free.

### 3.1 fukan core

Facts form the extensional database. Rules are intensional, written as stratified Datalog. Laws are **denial constraints**: queries whose answers are offenders. Artifacts are **content-addressed**, so evidence can record what it read. Every view, and every artifact derived from the fabric (a spec, a report), is computed, never authored separately (42010).

---

# Layer 2: Theory building

## 4. The Fabric

### 4.1 Two planes, two axes

```
             Concept plane                         Realization plane
                                                   (seen through slices)
      general idea                                 why
          ▲ out                                     ▲ up
          │                                         │
      idea ── down ─▶ known realization       element ── down ─▶ how
          │                                         ▲
          ▼ in                                      │ out (instantiates)
      specialized idea ─────────── in ──────────────┘
```

- **Purpose axis** (`realizes`): up = why, down = how. Runs *within* each plane.
- **Idea axis** (`instantiates`): out = more general, in = more specific. Runs within the Concept plane, and is the **only bridge** between the planes.

- The **Concept plane** is where **conceptual work** happens: understanding ideas on their own terms, independent of what is being made. Researching prior art is one form of it. Explicating, comparing, combining and inventing are others.
- The **Realization plane** holds the thing being made, always seen through a **slice**: a perspective (domain, structure, presentation, market, offering…) that decides what its elements are.
- **`instantiates`** is where they meet: an idea collapses into what it is *in our thing*, seen from a slice.

### 4.2 Elements and links

- **Elements**: concepts (in the Concept plane), realization elements (in the Realization plane), and groups.
- **Links** have identity and content. Every element and link carries informal **rationale** (Naur). Rationale can be *promoted* to claims wherever it matters (§6).
- **Anchors** point out of the fabric. At the delegation boundary they become **definitions**: content-addressed artifacts such as code, documents or designs.

| Link | Between | Shape | Direction | Content |
|---|---|---|---|---|
| `realizes(lower, upper)` | two elements of the **same** plane | many-to-many, acyclic | along = why, against = how | how the lower elements together bring about the upper (prose, or a discharge, §7.2) |
| `instantiates(s, g)` | Realization → Concept, or Concept → Concept | many-to-many, acyclic, points towards the more general | out = what is this an instance of, in = where does this idea take shape | β (binding), δ (delta) |
| `member(x, G)` | element → group | many-to-many | — | — |

In the Concept plane, `realizes` reads as a **known realization** (*progress tracking* is typically realized by *event sourcing*), and `instantiates` covers both **specialization** and **explication** (an explicatum instantiates its explicandum, and δ records what the precision added and dropped).

**δ is structured** into three parts, with claim-level meaning once claims exist (§7.3):

- **cancelled**: what is dropped from *g*;
- **preserved**: what carries over, under β;
- **lifted**: what *s* adds.

A **faithful** instance cancels and lifts nothing. A **deviation** cancels or lifts something. A **synthesis** draws on several concepts and lifts **one** new purpose. Lifting several purposes at once is **overloading**.

**Groups** are named, possibly overlapping selections. A group is a lens, until it owns claims. Then it becomes a unit, a *perspective* (§7.1).

---

## 5. Concepts

### 5.1 Definition

> **A concept is a purpose plus the claims it owns.**

- **Purpose**: what the concept is *for*. It gives the concept its identity: what makes it this concept and not a neighbouring one. Exactly one purpose per concept (Jackson's specificity, and Carnap's explicandum made explicit).
- **Claims**: the concept's content. They are the same claims the Claim vocabulary reasons about (§6): they can be evidenced, rebutted, and stand or go stale.

A concept with no claims yet is still a concept: a named purpose, open for work.

### 5.2 Frameworks as vocabularies

A framework enters the model in exactly one way: as **claim forms** (what kinds of claims a concept can make) plus **checks** (advisory queries over those claims). Every framework reduces to claims and checks over claims, so frameworks can be added, combined or dropped without changing the model.

| Framework | Claim forms | Checks |
|---|---|---|
| **Polanyi** | *operational principle*: "if X is done, Y is achieved" | — |
| **Jackson** | *state*, *action*, *operational principle* | one purpose per concept; integrity: a concept's own claims survive composition |
| **Carnap** | *definition*: what falls under the concept and what doesn't | explication criteria on `instantiates` links between explicatum and explicandum |
| **Suh** | *requirement → parameter* | independence: flag requirements coupled across concepts |
| **Toulmin** | *warrant*, *qualifier* | — (his *grounds* and *rebuttal* are part of the calculus itself, §6) |

"Mechanism" and "distinction" aren't two kinds of concept. A mechanism is a concept whose claims are mostly operational principles. A distinction is one whose claims are mostly definitions.

---

# Layer 3: Liveness propagation

## 6. Claims

| Term | Meaning |
|---|---|
| **Claim** | A falsifiable statement owned by exactly one element: a **guarantee** (what it asserts or promises) or an **assumption** (what it relies on). It has a **form** from a framework vocabulary. |
| **Discharge** | An argument that a target claim follows from premise claims. It has an owner, and it can itself be evidenced and rebutted. |
| **Evidence** | A recorded verdict on a claim, discharge, rebuttal or conformance (§7.3), with its **trace**: everything it read, and the content hash each item had then. |
| **Rebuttal** | A recorded reason why a claim, discharge or conformance may be false. A finding is a rebuttal. |
| **Acceptance** | A person's decision to accept a rebuttal or an assumption as residual risk. |

Toulmin maps directly onto these terms: *grounds* = evidence, *warrant + backing* = discharge with its premises, *rebuttal* = rebuttal.

---

## 7. How claims attach to the fabric

These rules are how layer 3 reads the structure of layer 2.

### 7.1 Units and interiors (gradual)

> **An element that owns at least one claim is a unit. Unclaimed elements below it are part of its interior.**

- The interior is reached by going down `realizes`, stopping at other units.
- Definitions anchored in a unit's interior are **held** by that unit. With many-to-many realization, a definition may be held by several units.
- Writing claims on an interior element **carves it out** as a unit of its own. From then on, the upper unit can rely on it only through its claims.

Missing claims make reasoning *pessimistic, not wrong*: a unit without claimed parts is judged as a whole, and any change in its interior activates it.

**Parts.** `x` is a part of `p` when `x` is a unit that realizes `p` (or realizes something in `p`'s interior), or when `x` is a member of group `p`.

### 7.2 `realizes` becomes an argument

When a `realizes` link is formalized, its content becomes a **composition discharge** owned by the upper unit: the upper unit's guarantee follows from its parts' guarantees. In the Concept plane, the discharge of a known realization is a **generic argument**. When our realization instantiates it faithfully, our argument can be evidenced **by pattern** (§8, method).

### 7.3 `instantiates` passes claims on (inheritance)

For `ℓ = instantiates(s, g)`, every claim γ of *g* in the **preserved** part of δ gives *s* an **inherited claim** `ι(ℓ, γ)`: owned by *s*, of the same kind, with text `β(γ)`.

- An inherited guarantee stands on its own evidence, on a discharge, **or** on the concept's support: γ stands **and** *s* **conforms** to γ (evidence on the pair `(ℓ, γ)`, reading *s*'s interior).
- An inherited assumption stands if the concept's assumption stands. An assumption the concept has grounded is grounded for its instances too. Otherwise *s* discharges, grounds or accepts it itself.
- **Cancelled** claims are not inherited. **Lifted** claims are ordinary claims of *s*.
- **Deviation** can be promoted to a claim: a *justification* claim owned by *s*, about ℓ.

### 7.4 Grounding

An assumption of a unit can be discharged by a **grounding**: a discharge whose premises are guarantees of **concepts**. This is how understanding of the world enters the reasoning (Polanyi: machines rely on the laws of nature). Concept-level reliance works the same way: *spaced repetition*'s assumption that memory decays is grounded in *forgetting*'s claim.

An assumption that is neither discharged nor grounded stands only by acceptance.

---

## 8. Formalization

### 8.1 Sorts

```
Con, Rel, Grp       concepts, realization elements, groups;  El = Con ⊎ Rel ⊎ Grp
Lnk                 instantiates links
Def                 definitions (below the delegation boundary)
Claim, Dis          claims, discharges
Ev, Rbt             evidence, rebuttals
Txt                 purposes and descriptions
Art = Def ⊎ Claim ⊎ Dis ⊎ Txt ⊎ Lnk        content-addressed artifacts
H, T                hashes; totally ordered instants
```

`ι(ℓ, γ)` denotes a derived claim (inheritance). `Claim*` = Claim ⊎ {ι(ℓ, γ)}.

### 8.2 Base relations (facts)

```
dim        : Con ⊎ Rel → {concept, realization}
realizes   ⊆ El × El                       (lower, upper)
src, tgt   : Lnk → El                      ℓ = instantiates(src ℓ, tgt ℓ)
β          : Lnk → Binding
preserved, cancelled ⊆ Lnk × Claim         parts of δ;  lifted ⊆ Lnk × Claim
member     ⊆ El × Grp
purpose    : Con → Txt                     exactly one
anchor     ⊆ Def × El
Ref        ⊆ Def × Def

owner      : Claim ⊎ Dis → El              owner(ι(ℓ,γ)) = src ℓ
kind       : Claim* → {guarantee, assumption}
form       : Claim → Form
About      ⊆ Claim × (El ⊎ Def ⊎ Claim ⊎ Lnk)
target     : Dis → Claim*                  Prem ⊆ Dis × Claim*

Subj = Claim* ⊎ Dis ⊎ Rbt ⊎ (Lnk × Claim)          subjects of evidence
subj : Ev → Subj      verdict : Ev → {holds, fails}      method : Ev → Method
trace: Ev → 𝒫(Art × H)      at : Ev ⊎ Rbt → T
aim  : Rbt → Claim* ⊎ Dis ⊎ (Lnk × Claim)
accepted ⊆ Rbt ⊎ Claim*
h    : Art → H                              current content hash
```

### 8.3 Derived structure

```
unit(u)        ⇔ ∃ κ. owner(κ) = u
inside(x, u)   ⇔ unit(u) ∧ ¬unit(x) ∧ ( realizes(x, u) ∨ ∃ y. realizes(x, y) ∧ inside(y, u) )
interior(u)    = {u} ∪ { x | inside(x, u) }
holder(d, u)   ⇔ unit(u) ∧ ∃ x ∈ interior(u). anchor(d, x)
part(x, p)     ⇔ unit(x) ∧ ( realizes(x, p) ∨ ∃ y. realizes(x, y) ∧ inside(y, p) ∨ member(x, p) )
```

### 8.4 Laws (denial constraints)

Each law is a query whose answers are offenders. The fabric is well-formed when no law has any.

- **L1. Acyclicity.** `realizes⁺` and `instantiates⁺` are irreflexive.
- **L2. Planes.** `realizes(x, y) ⇒ dim(x) = dim(y)`. `instantiates(s, g) ⇒ dim(g) = concept`.
- **L3. Specificity.** `purpose` is a total function on concepts.
- **L4. δ is well-formed.** `preserved(ℓ, γ) ∨ cancelled(ℓ, γ) ⇒ owner(γ) = tgt ℓ`. `lifted(ℓ, κ) ⇒ owner(κ) = src ℓ`. No claim is both preserved and cancelled.
- **L5. Discharge form.** For a discharge `d` owned by `p`, one of:
  - *composition*: `target(d)` is a guarantee of `p` or an assumption of a part of `p`, and every premise is a guarantee of a part of `p` or an assumption of `p`;
  - *grounding*: `target(d)` is an assumption of `p`, and every premise is a guarantee owned by a concept other than `p`;

  and in both cases `target(d) ∉ Prem(d)`.
- **L6. Encapsulation.** For `Ref(a, b)` where some holder of `a` is not a holder of `b`, that holder owns an assumption `α` with `About(α, b)` or `About(α, u)` for a holder `u` of `b`. *A unit reaches outside itself only through what it assumes.*
- **L7. Trace locality.** Evidence on a claim owned by `u` traces only artifacts of `interior(u)`, `u`'s own claims and its purpose. Evidence on `(ℓ, γ)` traces `interior(src ℓ)`, `γ` and `ℓ`. Evidence on a discharge traces claims only.
- **L8. No circular support.** The support graph is acyclic. Its edges run from each discharge to its target, from each premise to its discharge, and from each γ to each `ι(ℓ, γ)`.

### 8.5 The calculus

All derived, never stored. Stratified Datalog.

```
valid(e)        ⇔ ∀ (a, v) ∈ trace(e). h(a) = v
latest(x, e)    ⇔ subj(e) = x ∧ valid(e) ∧ ¬∃ e'. subj(e') = x ∧ valid(e') ∧ at(e') > at(e)
holds(x)        ⇔ ∃ e. latest(x, e) ∧ verdict(e) = holds

cleared(ρ)      ⇔ ρ ∈ accepted ∨ ∃ e. latest(ρ, e) ∧ verdict(e) = fails ∧ at(e) > at(ρ)
unrebutted(x)   ⇔ ¬∃ ρ. aim(ρ) = x ∧ ¬cleared(ρ)

discharged(x)   ⇔ ∃ d. target(d) = x ∧ stands(d)
conforms(ℓ, γ)  ⇔ holds((ℓ, γ)) ∧ unrebutted((ℓ, γ))

stands(γ)       ⇔ unrebutted(γ) ∧ ( holds(γ) ∨ discharged(γ) )                 γ an own guarantee
stands(ι)       ⇔ unrebutted(ι) ∧ ( holds(ι) ∨ discharged(ι)
                                     ∨ stands(γ) ∧ conforms(ℓ, γ) )           ι = ι(ℓ, γ), a guarantee
stands(α)       ⇔ unrebutted(α) ∧ ( discharged(α) ∨ α ∈ accepted )              α an own assumption
stands(ι)       ⇔ unrebutted(ι) ∧ ( discharged(ι) ∨ ι ∈ accepted ∨ stands(γ) )  ι = ι(ℓ, γ), an assumption
stands(d)       ⇔ holds(d) ∧ unrebutted(d) ∧ ∀ π ∈ Prem(d). stands(π)

stale(x)        ⇔ ¬stands(x)

activated(u)    ⇔ ∃ x. owner(x) = u ∧ stale(x)
                ∨ ∃ ρ. ¬cleared(ρ) ∧ answerable(ρ, u)
answerable(ρ,u) ⇔ owner(aim ρ) = u ∨ ∃ ℓ, γ. aim ρ = (ℓ, γ) ∧ src ℓ = u
```

- **Claims stand relative to their assumptions.** A guarantee doesn't require its owner's assumptions to stand. Meeting them is the business of whoever discharges or grounds them. An assumption that fails activates the discharging unit, not the unit that relied on it.
- **Newest valid evidence decides.** Re-judging is always possible. An older verdict doesn't survive a newer contrary one.
- **Independent support survives prior art.** An inherited guarantee with its own evidence (`holds(ι)`) keeps standing when the concept's claim is rebutted. An inherited assumption with its own grounding does too. A rebuttal in research activates exactly the instances that relied on the concept *alone*.
- **Method "by pattern".** Evidence on a composition discharge may cite a generic discharge in the Concept plane. Its trace then contains that discharge and the conformances of the target and premises. The calculus is unchanged.

Stratification: negation applies only to `valid`, `latest`, `cleared` and `unrebutted`, none of which depends on `stands`. The recursion through `stands` is well-founded by L8.

### 8.6 Properties

- **P1. Determinism.** For a given fact base, `stands`, `stale` and `activated` are uniquely determined (a stratified program has a unique perfect model).
- **P2. Locality (early cutoff).** If a change alters only artifacts in `interior(u)`, then any `x` not owned by `u` changes status only if some guarantee of `u` changes status. *Sketch:* by L7, no evidence outside `u` reads `u`'s interior. Others depend on `u` only through premises, inheritance or grounding, all of which are claims of `u`.
- **P3. Gradual precision.** Carving a unit `x` out of `interior(u)`, and discharging `u`'s claims from `x`'s guarantees, never activates `u` for a later change inside `x` that leaves `x`'s guarantees standing. Before the carve-out, every such change activated `u`. *Writing claims buys locality.*
- **P4. Rebuttals are not cleared by rewording.** Only acceptance, or newer evidence on the rebuttal itself, clears it. An inadequate design stays activated until the inadequacy is answered.
- **P5. Exact work.** The set of units that must be revisited for everything to stand again is exactly `activated`. Every claim outside it is certified.
- **P6. Soundness, relative to two obligations.** *Trace completeness* (a trace contains everything the producer read) and *producer determinacy* (the same reads would give the same verdict). The first is met mechanically: the harness records reads, and L6 makes static closure local. The second holds for tests, proofs and checks. For review it is a stated assumption: review evidence is a cached judgement.
- **P7. Propagation along the idea axis.** A rebuttal on a concept claim γ activates exactly the units that have a stale claim whose support passes through γ: via inheritance without independent evidence, via grounding, or via a discharge citing γ.

---

## 9. Movements, sessions and change

### 9.0 Orient: acquiring the theory

Every session starts as a newcomer: a person joining the work, or an agent with no memory of the last session. **Orient** is the up movement. From a focus element, it follows `realizes` upward (*why does this exist?*), `instantiates` outward (*what idea is this?*), and the claims, rationale and rebuttals along the way. That gives the session a **theory-shaped context**: the closure of the focus in the fabric, not a pile of files.

For people, orienting is also how they stay in contact with the theory while agents do the making. Reviewing a change **through the fabric** (what purpose, what idea, what it brings about) keeps the theory with its holders. Reviewing only diffs lets it drift away.

### 9.1 What to do, derived from why

`activated` says *where* work is needed. The cause says *which movement* restores it:

| Cause of activation | Movement | Session |
|---|---|---|
| A guarantee is stale and its discharge is stale or missing | **down** | realize / refine: re-realize, re-argue, carve out a part |
| A rebuttal is aimed at a discharge ("the design is inadequate") | **down** | redesign the composition at that unit |
| An inherited claim is stale because the concept's claim fell | **out** | conceptualize: revisit the idea, find other prior art, or add independent evidence |
| A conformance is stale (our instance moved away from the concept) | **in** | materialize: realign with the idea, or record the deviation (cancel or lift) with a justification |
| An assumption has no discharge, grounding or acceptance | **out** | conceptualize: find or form the concept claims that ground it |
| A claim of a concept is rebutted | **out / in** (Concept plane) | explicate, revise, or synthesize anew |

**Materialize** is also started deliberately, without any activation: when a synthesis formed in the Concept plane is ready to land in the thing being made. It creates an element that instantiates the idea, with its β and δ, which is then realized downward.

### 9.2 Flags: advice for the unclaimed part

Where no claims are written, nothing is activated. The workbench still reports **flags**:

- **novel**: an element that instantiates nothing;
- **drift**: a deviation with no rationale and no standing justification claim;
- **scatter / tangle**: many realizers for one element / one realizer serving many;
- **unbounded**: a definition held by no unit;
- **framework checks**: e.g. two purposes on one concept, coupling (Suh), explication criteria (Carnap).

**Activation is an obligation. A flag is advice.** Writing claims turns advice into obligations.

### 9.3 Change sets

A **change set** Δ is a set of operations on facts: add, alter or withdraw elements, links, claims, discharges and definitions.

- Δ is **complete** when every claim and discharge it touched stands again, and every rebuttal it raised is cleared.
- Δ is **landed** when it is complete and merged.
- Two change sets **interfere** exactly when their activated sets intersect. Disjoint change sets can proceed and land independently.

**Change enters as purpose.** A new demand starts as an element with a purpose, placed up (what it serves) and out (what ideas it draws on), before it is realized downward. A change set that skips this step is flagged:

- **unplaced**: Δ adds definitions anchored to no element, or elements with no `realizes` upward and no `instantiates` outward.

Unplaced change works, but it erodes the theory. This is Naur's decay, made visible at the moment it happens.

Sessions (human or agent) produce change sets, evidence with traces, and rebuttals. The steward, *who* acts, stays outside the model.

---

# Putting it together

## 10. Example

The domain is an educational platform.

**Concept plane.**
- *Forgetting*: purpose "explain loss of learned material". Guarantee *f₁*: "memory decays unless retrieved" (form: definition + claim), evidenced by a literature review.
- *Spaced repetition*: purpose "retain material with minimal review". Guarantee *s₁* (operational principle): "reviewing at increasing intervals keeps recall high". Assumption *s₂*: "memory decays unless retrieved", **grounded** in *f₁*.
- *Progress tracking*: guarantee *p₁*: "the estimate reflects demonstrated performance". Known realization: *Event sourcing*, with a generic composition discharge.

**Realization plane.**
- `Mastery` instantiates *Spaced repetition* and *Progress tracking*. δ: the fixed review schedule is cancelled, and *m₁*: "mastery decays and is re-earned through attempts" is lifted. It's a synthesis: one lifted purpose, "estimate durable mastery". It inherits ι(*s₁*), ι(*s₂*) and ι(*p₁*).
- `MasteryLog` and `MasteryProjection` realize `Mastery`. They start **unclaimed**, so they are in `Mastery`'s interior.

**Scenario 1: an implementation change.** Someone changes `MasteryProjection`'s code. The evidence on *m₁* and on the conformances of `Mastery` traced that code, so it is now invalid. `Mastery` is activated: a **down** session. That's pessimistic, because the whole unit is re-judged.

**Scenario 2: carving out.** `MasteryLog` gets the guarantee *l₁*: "events are append-only and ordered". *m₁* is now discharged from *l₁* plus a claim on `MasteryProjection`. A later internal change to the log that keeps *l₁* standing no longer activates `Mastery` (P3).

**Scenario 3: a rebuttal in research.** A study finds that decay depends strongly on material type. It is recorded as a rebuttal on *f₁*. Then *f₁* is stale, so *s₂* (grounded in it) is stale, and *Spaced repetition* is activated. Its guarantee *s₁* still stands, because guarantees stand relative to their assumptions, so ι(*s₁*) in `Mastery` is untouched. But the inherited assumption ι(*s₂*) is now stale, so `Mastery` is activated with an **out** cause: revisit the idea. The outcome may be an explication of *Forgetting* that distinguishes material types, grounding ι(*s₂*) in different concept claims (for example retention data from the platform itself, recorded as a claim), or a person accepting the assumption as residual risk.

One rebuttal in research, and exactly the parts of the theory that relied on it are flagged. No more, no less.

---

## 11. Generality

The model has no software-specific parts. Only the slices, and what counts as a definition, change by domain:

| Theory of… | Realization slices | Definitions (below the boundary) | Typical evidence |
|---|---|---|---|
| a software system | domain · functionality · structure · presentation | code | tests, proofs, checks, review |
| a product | users & jobs · capabilities · experience · business model | specs, designs | usability studies, metrics |
| a business | market · offering · operations · finances | plans, contracts, pricing | data, interviews, results |
| a sales approach | segments · value propositions · motions · materials | playbooks, decks | win/loss records, call reviews |

Outside software, traces are coarser (documents rather than definitions), so reasoning is more pessimistic. The model stays sound, and P3 says where to invest in precision.

Synergy is what strategy looks like in this model: a strong business theory is a set of concepts, unique to that business, with high synergy between them, which are composition discharges that only stand together.

---

## 12. Formal underpinnings

- **Deductive databases.** Facts as the extensional database, §8.5 as intensional rules, laws as denial constraints, stratified negation and perfect-model semantics (Apt, Blair & Walker; Przymusinski). This is fukan's core.
- **Truth maintenance.** `stands` is a justification-based TMS (Doyle). Traces with hashes make ATMS environments concrete (de Kleer).
- **Assume-guarantee contracts** (Benveniste et al.). Guarantees relative to assumptions, composition, discharge. L8 excludes circular reasoning.
- **Build systems** (Mokhov, Mitchell & Peyton Jones). `valid` is a verifying trace, and P2/P3 are early cutoff.
- **Gradual typing** (Siek & Taha; Wadler & Findler on blame). Precision grows where it is written down, with explicit boundaries.
- **Eliminative argumentation and assurance cases** (Bloomfield & Rushby, Assurance 2.0; Kelly). Claims stand when every doubt is refuted or accepted. Argument patterns become generic discharges.
- **Toulmin.** The shape of argument: claim, grounds, warrant, rebuttal.
- **Modularity** (Parnas; Baldwin & Clark; Suh). Units hide decisions. Stated claims are design rules.
- **Explication** (Carnap). Refinement within the Concept plane.
- **Belief revision** (Alchourrón, Gärdenfors & Makinson), with **Quine's web of belief** as the counterpoint. The model's locality is a deliberate bet against holism, made explicit by writing claims.

---

## 13. Open questions

- **Q1. Claim formality.** Free text, templated, or partly checkable? β applied to claim texts needs at least templates.
- **Q2. Framework checks.** Which checks stay advisory and which may a project promote to laws?
- **Q3. Purpose of realization elements.** Concepts have exactly one purpose. Realization elements get their purpose from what they realize (up) and what they instantiate (out). Is a stated purpose ever needed there?
- **Q4. Groups vs realization as parts.** When a unit is both a member of a perspective and a realizer of another unit, do the two discharge routes ever conflict?
- **Q5. Granularity of hashing.** Per definition or per block, per claim or per element.
- **Q6. Names.** *Unit* is a working term. Reintroduce *charge*, or a word like *brief*, if "element as owner of claims" proves too awkward in practice.

---

## References

- Naur, P. (1985). *Programming as Theory Building.*
- Engelbart, D. (1962). *Augmenting Human Intellect: A Conceptual Framework.*
- Polanyi, M. (1958). *Personal Knowledge.* Polanyi, M. (1966). *The Tacit Dimension.*
- Jackson, D. (2021). *The Essence of Software.*
- Suh, N. P. (1990). *The Principles of Design.* (Axiomatic Design)
- Carnap, R. (1950). *Logical Foundations of Probability*, ch. 1 (explication).
- Toulmin, S. (1958). *The Uses of Argument.*
- Rasmussen, J. (1985). *The Role of Hierarchical Knowledge Representation in Decisionmaking and System Management.*
- Parnas, D. (1972). *On the Criteria To Be Used in Decomposing Systems into Modules.*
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
