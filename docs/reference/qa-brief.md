# The QA brief on a brian ticket

The person who checks a change on staging or production reads the Notion
ticket, not the PR, and usually has never seen either. The QA brief is the
part of the ticket written for that person: what to click and what should
happen. Two skills write one — `/land` §6 when a stack lands, `/review-queue`
when it grooms the Review queue — and both hold it, and the cleanup of the page
around it, to this page.

## The reader

Someone who knows the product and nothing else. They did not see the ticket's
history, the code, the PR or the chat. The brief must be followable by them
alone.

So it names no file, function, namespace, table, endpoint, flag or PR number,
and never leans on context: no "the fix", no "as discussed", no "see the video
in the second comment". What a comment or a video shows that the reader needs,
the brief says in its own words.

## What goes in it

    QA instructions                                   ← callout, 🧪
    What changed      1–3 sentences: the problem as a user met it, and what
                      they experience now.
    Before you start  each role the steps are performed as, with the state
                      its account must be in ("As teacher: owns a course with
                      at least one published quiz"); then where (staging or
                      production), what other data must exist, any setting to
                      switch on — named as the UI names it, German label
                      beside the English one where the UI has both; and, once
                      a walk passed, which account played each role in it.
    Steps             numbered; each names its role, is one action, then
                      "Expected: …" ("As teacher: open the quiz. Expected: …").
    Also check        1–3 nearby behaviours a user relies on that the change
                      could plausibly disturb.
    Not in this change  what a reviewer might expect but will not find — so it
                      is not filed as a bug.
    Tested before landing  at landing only: what the walks of the plan
                      recorded — see "What was tested" below.

At landing, `/land` writes no brief of its own: it sends the workstream's
recorded QA plan — the `:qa-plan` the QA walk exercised — followed by what its
walks recorded, rendered by nido, or writes none. `bb nido:workstream:show`
prints the brief's text under `── landing QA brief ──`; `bb
nido:workstream:qa:notion` prints the same brief as the Notion block `/land`
sends. The plan's author writes the plan to this page; nobody writes the
report.

A recorded plan is walked by an agent before it lands, so every step of it,
and everything its Before you start asks for, must be something the walk can
do in the session's own running web app. No Student App runs against a
session's local backend, so no step or precondition may need the Student App —
not "keep the Student App open", not "compare with the Student App". A check
that would is left out of the plan. Naming a visual the web app draws after the
Student App ("the Student App ring") is not needing it.

## Roles and the cast

Who performs a step is part of the plan's data, not its prose. A `:product`
plan declares its **roles** — `:roles [{:id :kind :needs}]`: the plan's own id
for each, the project's name for the role (`teacher`, `student`, `school
admin`), and the state its account must be in ("a teacher on a trial that ends
in three days, who owns a course with one published quiz"). Every step names the
role it is performed as by `:role`. A plan without roles, a step without one, a
step naming a role the plan does not declare, or a role declared twice is
refused when it is recorded, naming the step or the role. A `:none` plan
declares none. Plans recorded before roles stay readable, and render as they
always did.

Each step also says which of the design's claims it exercises:
`:claims ["<claim-id>" …]`, the ids the design the plan cites gives its claims.
It is recorded, not rendered — the brief reads the same with or without it —
and it is the one record of which claim a reviewer's step was there to check.
An id the cited design does not hold is refused when the plan is recorded; a
step that exercises none of them leaves `:claims` out rather than writing
`[]`.

A walk records its **cast** — `:cast [{:role :account}]`: which account in the
walked environment played each role. A walk missing a role some step uses,
naming a role the plan does not declare, or casting a role twice is refused,
naming the role. The walker casts every role **before** it walks: an account in
the role's declared state, in the session's own app and database. When it
cannot cast one, it records no walk and asks the person, naming the role and the
state it needs. No other account stands in for a role — a teacher's step walked
as a superadmin is not the step the plan describes.

The brief lists each role and its state under Before you start, names the role
on every step, and says which account played each role in the walk that passed.

### Who owns what

- **nido owns** the plan and walk schema, the planner's and the walker's
  directions (the conductor's `:plan-qa` and `:walk-qa`), and this page.
- **Each project owns** `docs/reference/qa-roles.md` in its own tree: its
  roles and what each can do, the seed accounts for them per environment (the
  session's dev database, staging), and the helpers that make an account and its
  fixtures meet a stated state — a trial that ends tomorrow, a course with a
  published quiz. The planner names roles as it does; the walker casts from the
  accounts and helpers it names. nido reads none of it itself: the agents read it
  from the project's worktree, and a project without one is walked by accounts
  set up by hand, or the person is asked.

When grooming, `/review-queue`
draws from the change's own record: the PR's layer briefs (Claims, Verify,
Out of scope), the ticket and its comments, the design record — then translate
every item into what a user does and sees. A check with no user-visible form (a
migration, a log line, a query count) is dropped, not translated into jargon. If
nothing the change does is visible, the brief says so in one line and names what
to check still works.

Never write a step the change does not back. Only a recorded walk says what was
tested, and the report that says it is rendered from the walk, never written:
a brief nido did not render from a walk carries no `Tested before landing`.

## What was tested

A brief written at landing ends with one more section, `Tested before
landing`, rendered from the walks of the plan — the agent's run of every step
against the session's app, each result recorded with its outcome, a note and at
least one screenshot. The newest walk of the build that lands decides: a
re-walk of the same build supersedes the walks before it, so a failed walk is
cleared by a later one that passes every step, and a passing walk is undone by
a later one that does not. A brief is written only once that newest walk
passed every step, so the section reports a passing walk; what did not pass
shows only as a walk's that no longer decides — one the newest walk of the same
build superseded, or one before the last change. In order:

    Tested before landing   heading
    summary          one line: how many of the plan's steps passed, on how
                     many walks of the build that lands — "11 of 11 steps
                     passed, on 1 walk of the build that lands."
    How it was walked  each counted walk's note, verbatim — the walker's own
                     account of who it played and what it could not do. With
                     more than one walk, each line names its walk ("Walk 2: …"),
                     and a superseded walk that did not pass is followed by
                     each step it did not pass, as Earlier walks names them —
                     "Walk 1, step 6 — failed: the save stayed disabled".
    Earlier walks    only when a walk before the last change did not pass:
                     its note, then each step it did not pass, with its
                     outcome (failed, or blocked — a step the walk could not
                     carry out) and its note — "Walk 1, step 2 — failed: the
                     total read 0". A walk before the last change that passed
                     is not shown: it says nothing the newest walk does not.
    Also check line  "The Also check items were not walked." whenever the plan
                     has any — no walk carries them out.
    Step results     one numbered item per step, numbered as the step above:
                     its outcome and the newest walk's note — "2. Passed — the
                     total read 12" — with that step's screenshots.

Walks are numbered in the order they were recorded, over the walks the section
shows. Every result shown comes from the newest walk of the build that lands;
a walk recorded before a later build never counts towards the summary.

In Notion the section sits inside the callout, after Not in this change: the
heading, the summary paragraph, `How it was walked` and `Earlier walks` as bold
lines over their bulleted items, the Also check line, and `Step results` as a
**collapsed toggle** holding the numbered items, each step's screenshots
nested under its item as uploaded images. A screenshot that could not be
uploaded is replaced by a line saying so — "Screenshot <digest> could not be
uploaded: …" — and never stops the brief. The reviewer reads the instructions
first; the results are one click away.

## Is an existing brief adequate?

A ticket may already carry QA instructions — a person's, or another bot's
`QA – what to test:` block. Judge its substance against all of these:

1. **Self-contained** — followable without reading anything else on the page,
   the comments or a linked video.
2. **Product terms** — nothing from the "names no" list above.
3. **Steps with outcomes** — each action says what should happen.
4. **Current** — it describes what shipped, not a plan, and says nothing that
   the release has made false ("not released yet", "until this ships").

A brief carrying a `Tested before landing` section — one nido rendered at
landing — is judged on its instructions by the same four tests; its report is
not judged, and is kept whole whatever is done to the instructions above it.

Every ticket's brief has the one shape above, so a reviewer moving down the
queue reads the same thing in the same place. What to do with an existing one
follows from its substance and its shape:

- **In this shape, passes all four** — keep it.
- **In this shape, fails only 4** — correct it in place.
- **Any other shape, passes 1–3** — restyle it: the same steps and outcomes,
  rewritten into the sections above, with anything 4 fails dropped. Its
  substance is not re-derived; a person already worked it out.
- **Fails 1, 2 or 3** — write a new one.

A brief written or restyled when grooming carries no `Tested before landing`:
grooming has no walk to render one from, and a report is never composed.

## Follow-up actions

Something a person still owes the product's people once the change is out —
tell the customer who reported it, have sales confirm the new view is theirs,
check on production what someone asked to be checked there — is not a QA step,
and buried in the body it is not seen. It goes in its own callout pinned to the
top of the page, above the brief — the one thing on the ticket still undone is
what whoever opens it should read first:

    Follow-up                                          ← callout, 📌
    ☐ one to-do per action: what, and who if the ticket names them —
      "Tell Daniel Riniker (St. Gallen) that the fix is live"

It is written for the same reader as the brief, in the same product terms.
What belongs:

- **communication** owed to a customer, a colleague or a team about this change;
- **a confirmation** someone outside engineering still has to give;
- **a check on production** that a person asked for and nobody recorded doing,
  said as what to look at, not how.

What does not: the ticket's own bookkeeping — a wrong or empty `GitHub PR`
property, a Lifecycle or Status that reads wrong, a missing Priority. Those are
faults in how the ticket was kept, not work the product owes anyone, and they
are reported to whoever runs the tooling, never written onto the ticket. A
question for the reviewer to answer while testing belongs in the brief's steps.

Only actions still open: an unchecked to-do elsewhere on the page that passes
the above moves in here, a checked one does not. No open actions, no block.
The block is found and replaced by its first text, `Follow-up`, as the brief is,
and written the same way: noted by id, prepended with `"position": {"type":
"start"}`, the first child read back, and only then the earlier one deleted — or
the new one, if it did not land first.

## Release blocker

A change that alters user-facing product behaviour — something **learners,
teachers or school admins** will see or do differently once it reaches
production — should be reviewed before it gets there. On this board that is
said by `Priority` `0 – Release Blocker`.

Not a blocker:

- superadmin screens and internal tooling;
- a bug fix that restores behaviour users already had;
- a ticket already in production — there is no release left for it to hold.

If unsure, propose it, and say why in one sentence; the reason is what the
person approving reads.

`Priority` means two things in two phases. Before a ticket is built it ranks the
work; once it is in Review it says how much its review matters now, and
`/review-queue` re-buckets it on that basis — up or down, to any of its six
options, a Release Blocker included. `/land` only ever raises, to Release
Blocker, at the moment it lands; neither ever clears it.

**The mark reaches further than the web release.** brian-mobile's release gate
(`tool/release_blocker.dart check`) holds a mobile release while any
`0 – Release Blocker` ticket is not Done and either carries `App Domain`
`Student`, or carries no `App Domain` and belongs to the mobile release owner.
A web change marked a blocker under those conditions holds the next app release
too, until its ticket is Done. Say so beside the reason whenever it applies.

`/land` sets the mark itself when it lands the change, unless it would hold the
mobile release; `/review-queue` decides it with every other bucket, and is where
a mark `/land` held back is decided.

## How it is written to Notion

One callout block whose text starts `QA instructions`, with the sections nested
inside it. That text is how a later run finds an earlier brief to replace, so a
ticket never carries two.

A brief is written on top or not at all — where "on top" is the page's first
block, or its second directly under a `Follow-up` callout that leads the page. In
this order:

1. **Note the earlier briefs by id.** List the page's top-level blocks and keep
   the ids of every callout whose text starts `QA instructions`, plus the blocks
   of a brief in another shape that this one restyles. From here on they are
   deleted by those ids — never found again by their title, which the new brief
   now shares.
2. **Write the new one on top** — `PATCH /v1/blocks/<page>/children` with
   `"position": {"type": "start"}`, or `{"type": "after_block", "after_block":
   {"id": <follow-up-id>}}` when a `Follow-up` callout leads the page — and keep
   the id Notion returns for it.
3. **Read the first two children back.** Notion can ignore `position` and append
   at the bottom instead (`nido.notion.client/prepend-block-children!` documents
   the same caveat).
   - **The new brief is on top** → delete the ids noted in step 1. Written.
   - **It is not** → delete the new brief by the id from step 2, leave the
     earlier ones as they were, and record the write as failed: "did not land on
     top". A brief at the bottom is not a brief a reviewer reads first, and
     leaving it would also leave the ticket with two.

Keep each rich-text run under 2000 characters: one oversized run rejects the
whole request. A request nests two levels, and a landing brief nests four
(callout → `Step results` toggle → item → image): write the callout with its
children, the toggle empty, then the toggle's items with their images onto the
toggle's id Notion returns.

## Cleanup

The goal is a page whose body is the brief and nothing else: everything that
led to it is kept, collapsed, underneath. Cleanup follows a brief that is on
top; a ticket with no brief keeps its report in the body, because without one
the report is the only account of the problem on the page. These and only these:

- **Delete machine leftovers** — an empty bug-report template ("Can you
  reproduce the bug? Yes / No"), a superseded `QA instructions` callout or
  another bot's `QA – what to test:` block the brief replaces, `GitHub PR: <url>`
  paragraphs naming a PR that closed unmerged, blank paragraphs in runs,
  duplicate headings.
- **Delete stale text** — what the change has made false: "not released yet",
  a workaround "until this ships", "ready for review, stacked on PR …".
  Each deleted line is quoted in the run's report.
- **Fold the original report** into one collapsed toggle directly under the
  brief, `Original report` — what the reporter or requester wrote, its quotes,
  its screenshots and videos, in their order. It is folded whole and never
  edited: it is the record of what the reporter saw, and the brief already says
  what a reviewer needs from it.
- **Fold the engineering record** into one collapsed toggle at the bottom,
  `Engineering notes & history` — triage notes, handoffs, root-cause analyses,
  file paths, plans that have since been carried out, and a person's QA notes
  in another shape that the brief supersedes.

Nothing else is touched: comments, the title, and properties are not page body.
A toggle that already exists from an earlier run is appended to, never doubled.

**Folding is delete-and-recreate** — Notion's API has no move. **Uploaded media**
(an image, video, file or PDF whose type is `file`) is copied by uploading it
again: its URL expires within the hour, so it is read fresh just before the
copy. Some blocks cannot be folded, and stay where they are:

- **An upload that fails** — too large for the workspace, or a URL that expired
  mid-copy.
- **`child_page`, `child_database`, `synced_block`, `link_preview`** — the API
  cannot create them.
- **A block with an inline comment thread** —
  `notion api GET "/v1/comments?block_id=<block-id>"` returns any. Recreating
  the block would orphan the discussion.

The run's report names which blocks stayed put and why, so nobody is surprised
by a half-folded page.

**Fold in this order, so nothing is lost if a call fails midway:**

1. Create the toggle with copies of the blocks inside it — `Original report`
   directly after the brief
   (`"position": {"type": "after_block", "after_block": {"id": <brief-id>}}`),
   `Engineering notes & history` at the bottom. If Notion puts the report toggle
   anywhere else, say so; it is still collapsed. A request nests two levels;
   append deeper children to the returned child ids.
   An uploaded media block is copied by re-reading the block for a fresh URL,
   `notion file upload <url> --name <its name>`, and creating the copy as
   `{"type": "image", "image": {"type": "file_upload", "file_upload": {"id": <upload-id>}}}`
   (`video`, `file`, `pdf` alike). A failed upload leaves that block where it
   is; the rest still fold.
2. Read the toggle back and check every copied block is there.
3. Only then delete the originals.

Keep every deleted block id. Notion archives a deleted block rather than
destroying it, so
`notion api PATCH /v1/blocks/<id> --body '{"in_trash": false}'` restores one —
that list is the undo.
