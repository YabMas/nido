---
name: triage-bug
description: Triage a bug-report ticket (Notion ticket or Slack-channel message). Investigates the brian codebase, drafts a structured report, halts for human review in the session chat, and applies the human-confirmed verdict — to Notion for Notion tickets, or to the nido ledger only for Slack-sourced reports.
---

# triage-bug skill

> **Harness-side skill, owned by nido.** It lives at `nido/.claude/skills/triage-bug/` and is injected as a native harness skill into every spawned session's composed `.claude/skills/` (see `nido.session.launcher/compose-claude-dir!`), so claude resolves `/triage-bug` independent of the target project's checked-out branch. (Previously it lived in brian's `.claude/`, which coupled it to whatever branch was checked out — when that branch changed, the skill silently disappeared and triage runs no-op'd.)
>
> **Triage state + the full report live in the nido ticket record**, not in Notion. Each ticket gets a per-ticket record at `$NIDO_HOME/projects/brian/tickets/BR-####/` (`meta.edn` + `entries/*.edn`), managed via `nido ticket:*`. On `apply` Notion always receives Ball Holder + App Domain (additive) routing properties; for a deep/actionable-bug route it additionally receives the human-confirmed structured properties (Type/Effort/Status), the **enriched title**, and an **enriched-description callout prepended above the reporter's original body** (the original is preserved intact, never overwritten). Comments are never written, and there is no longer a `🤖 Triaged` Notion comment.

## When this fires

The nido coordinator fires this skill when a triage trigger matches — from a Notion view or the Slack bug channel. The live Notion trigger is `:triage-new` — `Status = Needs verification` Notion view (see `$NIDO_HOME/projects/brian/triggers.edn` for the current set; don't assume other trigger names are wired up).

The envelope payload for a **Notion** run (per nido's normalised Notion event) includes:
- `:page-id` — Notion page id
- `:url` — Notion page URL
- `:title` — page title
- `:trigger-name` — `:triage-new`
- Other Notion properties flattened (e.g. `:type`, `:status`, `:priority`)

The envelope payload for a **Slack** run includes `:adapter :slack-message`, `:id` (e.g. `slack-C123-1718000000.000123`), `:url` (Slack permalink), `:title` (truncated text), and `:text` (the full message). It has **no `:page-id`** — see "Source adapter" below.

The session is a **lite session**: the worktree at `./worktree` is a symlink to brian's checkout on the clutch's code volume, `/nido/code/brian` (read-only intent). No database, no REPL, no app server. Notion access is via the `notion` CLI (on `PATH`; it reads the `NOTION_TOKEN` nido hands every container).

The Run record lives at `./run-link/` (symlink to `$NIDO_HOME/coordinator/runs/<run-id>/`).

## Source adapter (Notion vs Slack)

This skill triages reports from two sources. Branch on the payload's `:adapter`:

- **Notion ticket** (`:adapter` absent / the payload carries a `:page-id`) — the original path. The **ticket key** is the `BR-####` resolved from the Notion page. On `apply`, the verdict is written back to Notion.
- **Slack message** (`:adapter :slack-message`) — a bug posted in the Slack bug channel. The payload carries `:id` (e.g. `slack-C123-1718000000.000123`), `:url` (Slack permalink), `:title`, and `:text` (full message). There is **no `:page-id`** and **no Notion ticket**. The **ticket key** is the payload `:id`.

The **ticket key** is what goes in every `nido ticket:*` call's `:br` argument below — `BR-####` for a Notion run, the payload `:id` for a Slack run. (`nido ticket:*` accepts any string as `:br`, so the slack id works as the ledger key directly.)

**Global rule for Slack runs — ledger-only, never touch Notion.** When `:adapter` is `:slack-message`, skip EVERY Notion interaction:

- **Step 1.2 / 1.3:** do NOT fetch the Notion page or block-children. The brief IS the payload — investigate from `:text` (the report body) and `:url` (the Slack permalink). Open the record with the slack `:id` as `:br` and **omit `:page`** (there is no page-id):
  ```bash
  nido ticket:open :project brian :br <slack-id> :url <url> :title "<title>" :opened-by <trigger-name>
  ```
- **Report (Step 1.6 / Step 2):** there is no Notion owner to route to, so the report EDN's `:routing` field is `:routing nil` (see the schema in Step 2).
- **Step 4 (apply):** skip the optimistic concurrency check and the `nido ticket:apply` call (that's the Notion-run path, and it's what performs the Notion write). The verdict is already captured in the nido record (Step 1.6) — just `nido ticket:complete :project brian :br <slack-id>`. There is no Notion mutation — the nido record is the audit trail.
- **Step 5 (dismiss):** dismiss is a Slack-only, nido-ledger action (Notion runs never dismiss) — just `nido ticket:dismiss … :br <slack-id>`. No Notion write.

Everything else is **identical** for both sources: the codebase investigation, the report format (§3 "Proposed Notion writes" is simply omitted for Slack — there are none), the HITL halt at `:awaiting-input`, the `nido ticket:*` ledger writes, and the verb grammar. Wherever a step below says "fetch the page", "BR-####", or names a Notion-write command, a Slack run uses the payload brief, the slack `:id`, or skips the call, respectively.

## Routing (Notion runs)

The triage of a Notion report is a **routing decision**: get it to the right owner.
Set the Notion **Ball Holder** (people, replace) and **App Domain** (multi_select,
additive) accordingly. The owner AND the bug determination together decide how deep
this triage goes (see Depth below) — owner alone is not enough.

| Report is about… | Ball Holder | App Domain | Depth |
|---|---|---|---|
| Student environment / mobile app | Ataberk Koroglu | `Student` | shallow |
| Auth (backend), external integrations (Canvas, Entra, …), large architecture / design-pattern concerns | Eric Dvorsak | `Backend` | shallow |
| Teacher environment | Jaap Maaskant | `Teacher` | deep if `:determination :bug`, else shallow |
| General backend (not Eric's specialty) | Jaap Maaskant | `Backend` | deep if `:determination :bug`, else shallow |
| Doesn't clearly fit Student / Teacher / Backend | Jaap Maaskant | `Misc` | shallow |

Jaap's depth is **conditional**, not fixed: deep only when the report is an actionable
bug (`:determination :bug`); a not-a-bug / needs-info / can't-verify report routed to
Jaap is always shallow, same as an Ataberk/Eric route. See Depth below.

**The Backend split is the one real judgment.** Authentication / login / SSO / Entra /
Canvas / any external-system integration / large architectural or design-pattern
concern → **Eric**. Any other backend work → **Jaap**. When you genuinely can't tell
which side of the split a report falls on, route to **Jaap** and say so in chat.

**A report that doesn't clearly fit Student / Teacher / Backend** uses App Domain
`"Misc"` and routes to **Jaap** (the default owner), shallow.

**Every report gets an owner, routed by area — not by determination.** A report you
read as not-a-bug / noise / needs-info is NOT dismissed — route it exactly like a bug
report would be, by AREA: Student → **Ataberk**, the Eric-split list
(auth/login/SSO/Entra/Canvas/external-integration/large-architecture) → **Eric**,
Teacher / general Backend → **Jaap**. `:determination` never changes the owner, only
the depth (see Depth below). **Jaap is the default owner only when the report has no
clear specialist area** — it isn't clearly Student and isn't clearly Eric's
auth/integration/architecture domain — which is where a vague/noise/"Misc" report
lands. Either way this is always a **shallow** route: set Ball Holder + App Domain
only, keep the status at "Needs verification", and let the owner disposition it in
Notion. There is no ownerless outcome and no `dismiss` for Notion tickets.

The report's `:routing` field carries the semantic owner keyword — `:ataberk`,
`:eric`, or `:jaap` — plus `:app-domain` and `:depth`. nido owns the owner→user-id
mapping at apply time (Step 4) — the skill only ever needs the keyword.

### Depth: shallow vs deep

Depth is gated on the **determination**, not purely on the owner:

- **Deep applies ONLY to an actionable bug routed to Jaap** — `:determination :bug`
  AND owner Jaap (Teacher, or general Backend not in Eric's specialty). The full
  triage: investigate the codebase, propose 1–3 directions with effort (or
  `:squirrel`), enrich the title and prepend the enriched-description callout, and
  transition **Status "Needs verification" → "Not started"**. Emit the populated
  `:questions` (one per independent defect, each with its directions),
  `:notion-writes` (as today), and `:routing {… :depth :deep}`.
- **A not-a-bug / needs-info / can't-verify report is shallow, regardless of owner** —
  including one routed to Jaap. Shallow also covers every Ataberk/Eric route
  unconditionally. Set Ball Holder + App Domain and **nothing else**. No solution
  directions, no effort, no enriched title/description, and **no theories you can't
  verify from the codebase**. Notion **Status stays "Needs verification"** — the owner
  picks it up from there (Jaap dispositions his own not-a-bug/needs-info reports in
  Notion). You may read the report and take a light look to *confirm the area*, but do
  not root-cause. Emit `:questions []` and `:notion-writes nil`; set
  `:routing {… :depth :shallow}`.

A not-a-bug / needs-info report is **never** deep and **never** transitions Notion
Status away from "Needs verification" — that transition happens only for a confirmed,
actionable bug.

Either way, HITL is unchanged: propose, halt at `:awaiting-input`, and wait for the
human to `apply`. Shallow routes still pass the human — every routing is acked.

### The design reading

The deepdive tells you what the code *does*. The report has to say what that means
for the design — one bit, and it routes everything downstream:

> Is this an **implementation defect** — the design is right and the code doesn't
> honour it — or a **design defect** — the code faithfully implements a design that
> is wrong?

**This reading is provisional, and downstream knows it.** The impl session
affirms what the design says about the area before it commits to anything
(`/design` §2); what that design says is what settles the question. Your
job is to give that survey a head start — the `:trail` and `:violated` that say
where to look — not to pre-empt it. Being overturned is a normal outcome, and a
frame confidently wrong is worse than `:unknown`.

An implementation defect is a fix. A design defect is a decision, and sizing a
decision before it is made is exactly what `:squirrel` exists for.

**Read the stance first** — `cat .claude/skills/design/stances/default.md`. It is what
makes the question answerable at all: which register the data is in, whether a
boundary is carrying its weight, whether what you are reading is intent or drift. It
primes the reading. It is never something you cite against a line of code.

**The two citations are not interchangeable.** `:governing` names the stance that
frames the area. `:violated` names concrete rules from the **checkable** layer — a
review lane (`.claude/agents/lane-*.md`) or `docs/reference/` — each with the
`file:line` that breaks it. That layer is the only one a diff can actually violate.
A bug that breaks a stated rule is a categorically better finding than one that
merely looks wrong: higher-confidence, and the rule names its own blast radius.

**Don't manufacture a frame you didn't earn.** A shallow route doesn't root-cause,
so it emits `{:defect-layer :unknown}` and nothing else. `:unknown` is also the
honest answer on a deep route where you genuinely can't tell — say why in `:note`.
Guessing here is worse than declining: the implementer reads this bit to decide
whether they are fixing something or deciding something.

## Lifecycle: ticket status

**One terminal outcome for a Notion report: `apply` (route it).** Every new report is
triaged to an owner (see Routing) — there is no `dismiss` for Notion tickets. `dismiss`
survives only for **Slack** runs (ledger-only, off the nido radar); a Notion run never
uses it. On `apply` the nido record is marked `:triaged`, which takes the ticket off
nido's Intake radar even though a shallow route leaves the Notion status at "Needs
verification".

Triage state is keyed by `BR-####` (or the Slack id), and you never set it. nido derives it from this run and the ticket's workstream ledger — the reports you append, a person's acceptance, a dismissal — and the coordinator's pre-spawn gate reads that. Terminal completion goes through `nido ticket:apply` (Notion run — writes Notion and records the acceptance) or `nido ticket:complete` (Slack run, ledger-only) — or `nido ticket:dismiss` (off-radar, Slack-only).

| Status | Holds while | Means |
|---|---|---|
| `:investigating` | this run is open and no accepted verdict stands | Reading the report (Notion page or Slack brief), walking codebase, drafting report |
| `:awaiting-input` | the triage report you appended waits for a person | Draft written + appended to the record. Awaiting human reply in chat. |
| `:triaged` | a person accepted it — `nido ticket:apply` (Notion run) or `nido ticket:complete` (Slack run) | Verdict applied — Notion written by `nido ticket:apply` (Notion run); ledger-only, no Notion (Slack run). Run done. |

`:dismissed` (`nido ticket:dismiss …`) remains a status, but it's **Slack-only** — off-radar, nido-only, no Notion write. A Notion run never reaches it.

## Step 1 — Investigate (autonomous)

> **Notion access — `notion` CLI (Bash), read-only.** Reads: `notion page props <id> ID
> --format json` (→ `BR-\(.unique_id.number)`); `notion page view <id> --format json` (→
> `.page.last_edited_time`, `.page.properties`); `notion block list <id> --md --depth 3`
> (body); `notion comment list <id> --all`. The skill never writes Notion itself — on
> `apply`, the single write path is `nido ticket:apply` (Notion run, nido performs
> the write) or `nido ticket:complete` (Slack run, ledger-only, no Notion); see
> Step 4.

1. Read the envelope payload to get `:page-id`, `:url`, `:title`, `:trigger-name`. The payload is in the first user message you receive at session start.
2. **Resolve the ticket key and open the record (first recorded action).** **(Notion run; a Slack run skips this fetch — see "Source adapter" above, open the record with the slack `:id`.)** Fetch the ID property with `notion page props <page-id> ID --format json` — a Notion `unique_id` property with prefix `BR` — and read `.unique_id.prefix` + "-" + `.unique_id.number` (e.g. `BR-5236`) to get the `BR-####`. This is the key for every later `nido ticket:*` call. Then open the nido record as your first recorded action:

   ```bash
   nido ticket:open :project brian :br <BR-####> :page <page-id> :url <url> :title "<title>" :opened-by <trigger-name> :edited <last_edited_time>
   ```

   `open` creates/refreshes the record and sets status `:investigating`. The `:edited` value is stored as `:notion-last-edited-at` in `meta.edn` for future change-detection. (There is no dedup step here — nido's coordinator pre-spawn gate already reads this record and won't spawn a Run for a ticket that's already triaged/dismissed or has a live session.)
3. Capture `last_edited_time` for optimistic concurrency at apply time via `notion page view <page-id> --format json` → `.page.last_edited_time`. Fetch the body blocks with `notion block list <page-id> --md --depth 3` (description text). **(Notion run only — a Slack run has no page; the description body is the payload `:text`, and there is no concurrency check.)**

### Pre-staged artifacts (videos)

Before grepping the worktree, **read `./run-link/preprocess/manifest.edn` and
`./run-link/preprocess/transcripts.md`**. The coordinator has already walked
the Notion page and transcribed any embedded videos (Loom share/embed URLs
and Notion-uploaded screen captures). The manifest lists each video with
its source kind, transcript source (Loom official captions vs. local
whisper), and full-VTT path; the digest gives a one-paragraph preview per
video.

- If the user's bug report leans on a video (Loom screen-share, repro
  recording), the relevant content is in those VTTs — quote timestamps
  in your triage report (e.g. `at 0:42 the modal closes`).
- If a video shows `:status :failed` in the manifest, note the reason
  in your report's Investigation Trail and proceed without it. Do not
  retry transcription from inside the skill — that's the coordinator's
  job and a one-off retry won't change anything.
- If `./run-link/preprocess/manifest.edn` doesn't exist, the
  preprocessor wasn't run for this Run — proceed without transcripts.

> **The preprocessor is currently dormant.** No Run gets a `manifest.edn`
> today, so the no-manifest path above is the norm — proceed straight to
> the codebase investigation. Keep the transcript-reading guidance: it
> reactivates automatically the moment the coordinator starts staging
> manifests again.

4. Investigate the brian codebase at `./worktree` (READ-ONLY — do not edit files). Strategy:
   - Heuristic grep for module/feature names from the title and description body.
   - Read 2–5 relevant files, ~500 lines total cap. Don't go deeper than needed.
   - Stop early when the area is obvious.
   - If the report mentions a stack trace or specific error message, grep for it verbatim first.
5. Determine, for the report:
   - Is this actually a bug? (vs feature request, vs duplicate, vs noise — `:determination`)
   - If a bug: what part of the system is affected? what's the likely root cause?
   - **Is the defect at the implementation layer or the design layer?** See "The design reading" above — this is `:design-frame`, and it is what tells the next session whether it is fixing something or deciding something.
   - Which independent defects does the ticket carry? Each is one question. For each: 1–3 candidate fixes (its directions), T-shirt effort per direction, or `:squirrel` where the size genuinely waits on the design.
6. Compose the report EDN (schema in Step 2 below) to a temp `.edn` file, then append it to the nido record as a `triage` entry:

   ```bash
   nido ticket:append :project brian :br <BR-####> :kind triage :session <session-id> :run-id <run-id> :file <temp.edn>
   ```

   (Derive `<session-id>` from the cwd / session name and `<run-id>` from the `./run-link/` symlink — it points at `$NIDO_HOME/coordinator/runs/<run-id>/`.)

   The append **validates** the EDN against nido's `TriageReport` schema and **rejects** a malformed report (non-zero exit + an explain dump) — fix and retry until it's accepted. Also print it into chat via `nido ticket:report` (Step 2).
7. Exit — the appended report is what waits for the user (`:awaiting-input`). The user will open the session (`nido shell :project brian <session>`, or from the board), read the report in chat, and reply.

## Step 2 — Report schema (EDN)

Compose the report as an EDN map and write it to a temp `.edn` file, then append it
via `nido ticket:append … :kind triage :file <temp.edn>` (Step 1.6). The append
**validates** it against nido's `TriageReport` schema and **rejects** a malformed
report (non-zero exit + an explain dump) — fix and retry until it's accepted.

```clojure
{:format        :triage-report
 :ticket-key    "BR-####"            ; the slack :id for a Slack run
 :determination :bug                 ; :bug | :not-a-bug | :needs-info
 :title         "concise enriched title, no BR-#### prefix, no trailing punctuation"
 :summary       "2–6 sentences, self-contained — assumes the reader hasn't seen the original."
 :confidence    {:level :high        ; :high | :medium | :low
                 :reason "one line"}
 :routing       {:owner :jaap        ; :ataberk | :eric | :jaap
                 :app-domain "Teacher" ; "Student" | "Teacher" | "Backend" | "Misc"
                 :depth :deep}         ; :deep ONLY for :determination :bug routed to Jaap; :shallow otherwise (Ataberk/Eric always, or any not-a-bug/needs-info report)
 :design-frame  {:defect-layer :design    ; :implementation | :design | :unknown
                 :governing    ["stance that frames this area"]      ; optional
                 :violated     [{:rule "the rule this breaks"        ; optional
                                 :source "docs/reference/malli.md"   ; lane or reference doc
                                 :evidence "src/order/calc.clj:88"}]
                 :note         "why, or why you can't tell"}         ; optional
 :questions     [{:question       "one sentence ending in ?, about ONE defect"
                  :context        "what the person needs to answer it: the defect, where it lives"
                  :recommendation "which fix you would build, and why — omit unless you genuinely hold one"
                  :after          "what happens once it is answered"
                  :directions     [{:label "short NAME for the fix — never a letter"
                                    :shape "1 sentence"
                                    :effort :M    ; :XS :S :M :L :XL — or :squirrel to defer sizing
                                    :confidence {:level :medium :reason "one line"}}]}]  ; 1–6 per question
 :notion-writes {:type "bug"          ; nil for a Slack run (no Notion writes)
                 :effort :M     ; :XS :S :M :L :XL :squirrel ; nil for a Slack run
                 :status-transition ["Needs verification" "Not started"]  ; omit/nil if no transition
                 :title "enriched title (= :title above, or unchanged when identical to original)"
                 :description-prepend "the enriched callout body prepended above the reporter's original"}
 :defer-note    "why sizing was deferred — REQUIRED when any effort is :squirrel, else omit"
 :trail         [{:ref "file:line or transcript ref" :note "what I learned"}]}
```

Notes:
- **`:routing` is required for a Notion run** (nil only for Slack). A **shallow** route
  (Ataberk/Eric always, or a not-a-bug/needs-info report even when routed to Jaap)
  emits `:questions []` and `:notion-writes nil` — routing is the whole outcome. A
  **deep** route (Jaap, and only for `:determination :bug`) populates `:questions` and
  `:notion-writes` as below. See Routing / Depth above.
- `:notion-writes` is **nil for Slack runs** — there are no Notion writes.
- There is **no dismiss-recommendation field**. If the report isn't worth pursuing, say so in chat and `dismiss` — don't encode it in the report (Slack runs only; a Notion report is always routed, never dismissed).
- **`:design-frame` is optional but expected on a deep route.** A shallow route emits `{:defect-layer :unknown}`; omit the key entirely only when you did no investigation at all. Pre-spine reports have no frame, which is why the schema still accepts its absence.
- **`:squirrel` is the joker** — use it for the report's `:effort` when sizing genuinely depends on an unmade decision, which in practice means `:defect-layer :design`. When you use it, set `:defer-note` explaining why; `/continue-ticket` resolves it into a concrete effort when it authors the design record — sizing follows from the design, not the other way round.
- **A direction may defer its own size** with `:squirrel`, and doing so does not make it unpickable. A human picks a branch at the gate to settle the DIRECTION; the size is downstream, and a branch whose size genuinely waits on the design is still an answer — the choice is recorded and `/continue-ticket` sizes it when it writes the design record. Don't manufacture a size you can't defend to keep a branch offerable.
- **One question per independent defect.** A question's directions are alternatives to EACH OTHER — fixes of the same defect, of which one is built; a question may carry a single "do this" direction. Two independent fixes are two questions, because one pick across them drops one. The gate shows the questions one at a time in one card; the person chooses a fix per question (or leaves it open) and accepts once. The Notion Effort becomes the largest of the chosen fixes.
- **`:recommendation` only when it is genuine.** Give one when you genuinely hold a view on which fix is right, never as filler — a question with no recommendation is honest, one with an invented one misleads.
- **At most 6 directions per question**, the same cap a blocker's `:options` carries. In practice 1–3; seven branches is a conversation, not a question with an answer.
- **`:label` is a short NAME for the fix, never a letter.** The gate shows each direction as a button — its name in bold, then its shape, then its effort — and a label of `"A"` says nothing about what taking the fix commits you to.
- A report written with one flat `:directions` list is refused; reports stored before still read as one question.
- After appending, print the report into chat with `nido ticket:report :project brian :br <key>` (renders the stored report as markdown) so the user sees it when they open the session.

## Step 3 — Confirmation (chat, liberal parsing)

When the session resumes (the user replied), the latest user message contains the verdict. Parse liberally — phrasing variants ("apply it", "looks good, ship", "yes apply") all resolve to one of the verbs below.

| Reply | Effect |
|---|---|
| `apply` | Execute §3 verbatim |
| `apply: <override>` | Apply with overrides, e.g. `apply: effort=L, title="..."` |
| `dismiss` | *(Slack runs only)* Execute §5 — take the ticket off the radar (nido-only). A Notion run has no `dismiss` — every report is routed. |
| `redo: <correction>` | Re-run Step 1 + Step 2 with the correction in mind; new draft, re-halt at `:awaiting-input` |
| `cancel` | Abort and exit. Leave Notion untouched and do NOT accept the report — it stays waiting for the person, who can apply or (Slack) dismiss it later |

**For non-trivial overrides** (e.g. apply with a different effort or new title), confirm back to the user before executing:

> "→ applying with effort=L, ok? (y/n)"

If they say no, treat as redo or cancel.

**Unparseable input** — ask for clarification. Don't guess. Use the verb table above to suggest what they can say.

> **In a turn nido runs, accepting is not yours to carry out.** Its commit gate refuses `bb nido:ticket:apply`, `bb nido:ticket:complete` and `bb nido:ticket:dismiss` there, whatever the reply said, because each is the person's own act on the report. Their answer in the conversation carries nothing out by itself: a button on this workstream's page in nido's dashboard does. So when they have answered, say which one to press, say that nothing happens until they do, and end the turn:
>
> - `apply`: **Apply**, or **Accept** when the report asks questions, with their choice made on each. **Defer decision** accepts it with the questions left open.
> - `apply: <override>`: first append a new report that carries the override (Step 1.6), because the button applies the newest report as it is written. Then **Apply** or **Accept**.
> - `dismiss`: **Dismiss**.
> - `redo` and `cancel` need no button: carry them out as Steps 6 and 7 say.
>
> When one of these verbs is refused, do not ask for the verdict again and do not write to Notion yourself. Steps 4 and 5 are for a session the person runs.

## Step 4 — Apply (the only Notion-write step)

> **Slack run:** this entire step is Notion-only. For a Slack run, `apply` does NOT touch Notion — the verdict already lives in the nido record (Step 1.6). Skip the concurrency check and the `nido ticket:apply` call below; instead run `nido ticket:complete :project brian :br <slack-id>` directly. There is no Notion mutation. See "Source adapter".

### Optimistic concurrency check first

**(Notion run only — skip for a Slack run.)** Re-fetch via `notion page view <page-id> --format json` → `.page.last_edited_time`. Compare it against the value captured in Step 1. If they differ — a human touched the ticket while we were reviewing — post a warning in chat:

> "⚠️ Ticket was edited externally during review (was: `<old>`, now: `<new>`). Re-read and reconfirm before I apply?"

Wait for re-confirmation in chat before proceeding.

### If concurrency check passes (or user reconfirms):

On `apply`, nido executes the verdict from your typed report — you do not write Notion
directly:

    nido ticket:apply :project brian :br <BR-####>

nido reads the latest `:triage-report` from the ledger and writes Notion itself: Ball
Holder (from `:routing :owner`) + App Domain (additive), and for a deep report the
Type/Effort/Status ("Needs verification" → "Not started")/Task-result title plus the
enriched-description callout (prepended, idempotently). It prints `apply <BR> -> applied`
on success; on `apply <BR> -> notion-failed` (or a non-zero exit) the ticket is left
parked — surface the error and retry. This is the ONLY apply path; there is no separate
`notion page set` / `notion api PATCH` / `notion block delete` step anymore.

## Step 5 — Dismiss

**Slack runs only.** A Notion report is never dismissed — it is always routed to an owner (see Routing). For a Notion run this step does not apply.

Dismiss takes the ticket **off the triage radar** and is **nido-only** — it writes **nothing** to Notion. The Notion ticket stays on the team's board untouched; it's simply no longer in nido's triage queue and auto-re-triage skips it. (If a ticket should also change state in Notion — e.g. marked *Not Done* or deleted as spam — that's a human action in Notion, not triage's job.)

```bash
nido ticket:dismiss :project brian :br <BR-####>
```

(For a Slack run, pass the slack `:id` as `:br`.) No `notion` write. The run is done.

## Step 6 — Redo

If the user replied `redo: <correction>`:

1. Read the correction text. Treat it as guidance for the next investigation pass — e.g. "look at the AI dialogue module instead", "check this specific file".
2. Re-run Step 1 and Step 2 — fetch fresh page state, re-investigate with the correction in mind, write a fresh report and append it to the record (`nido ticket:append … :kind triage …`).
3. Exit. The newest report is what waits for the user, who replies again.

There's no hard limit on redo cycles, but the per-Run wall-clock budget (15m) caps the total. If the budget runs out before the user confirms, the run dies and its newest report stays on the ticket waiting for a person — who can still apply or dismiss it from the gate. Nothing applies it on its own, and the ticket is not re-triaged behind their back.

## Step 7 — Cancel

If the user replied `cancel`:

1. Post a one-line acknowledgement to chat.
2. Exit. Do NOT accept the report (no `nido ticket:complete`) and do NOT write anything to Notion. The report stays on the ticket waiting for the person: nothing applies it, and the gate keeps offering it.

## Note on safety: no coordinator dry-run

Triage triggers deliberately do NOT use `:dry-run? true`. The coordinator's dry-run path (used by other triggers like `:smoke-notion`) short-circuits the Run BEFORE the session is spawned — the skill would never get to run, which is the opposite of what we want for validation.

The real safety mechanism for triage is the HITL halt at `:awaiting-input` (Step 1.7 + Step 3): the agent ALWAYS pauses for a chat verdict before any Notion write. No Notion mutation happens until you respond with `apply`. If you say `cancel`, `dismiss`, or `redo`, the apply branch never runs (and `dismiss` is nido-only — it never touches Notion either).

Treat this as a hard contract: the skill itself never runs a Notion-write `notion` command (`page set`, `api PATCH`, `block delete`) — not in Step 1, not in Step 4, not anywhere. The skill's own `notion` CLI use is read-only investigation (page props/view, block list, comment list). On `apply` for a Notion run, the only action is `nido ticket:apply :project brian :br <BR-####>` — nido performs all Notion writes (Ball Holder + App Domain always; Type/Effort/Status/Title and the enriched callout on a deep route). For a Slack run, `apply` is `nido ticket:complete` — ledger-only, no Notion. Never overwrite the reporter's original body, and never write comments — that contract now lives in nido's apply implementation, not the skill.

## Resume behaviour

When the session is resumed after `:awaiting-input` (via `claude --resume`), the latest user message is your verdict. You'll typically see:

1. The original first message (the trigger payload, with the page-id etc.)
2. The full history of your own investigation + the report you wrote
3. The user's reply at the end

If you need to confirm the ticket's status or re-read what you proposed, run `nido ticket:show :project brian :br <BR-####>` (or print the report with `nido ticket:report :project brian :br <BR-####>`).

Then parse the user's reply (Step 3 grammar) and execute the matching branch.
