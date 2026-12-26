# Notion access from an agent session

The one rule: **reach Notion through the `notion` CLI.** It is on `PATH` in
every container of nido's runtime (the runtime image installs it), it reads the
clutch's token from the environment (below), and `Bash(notion:*)` is allowlisted
in the person's Claude settings (`~/.claude/settings.json`, carried onto the
clutch's claude volume at the cutover, so every container's agent reads it), so
calls run without a permission prompt.

**Never `WebFetch` a Notion URL.** Notion serves an empty JavaScript app shell to
an unauthenticated fetch — you get a page skeleton, not the ticket, and it looks
enough like content to be believed.

## Where the credential comes from in nido's runtime

Every session and Job container nido starts carries the clutch's Notion token as
`NOTION_TOKEN` in its environment, handed by name by the core (never in an argv
or a file of the container). The core reads it from the clutch's secrets volume
(`/nido/secrets/nido-notion`), which only the core, intake, the dashboard and the
cli mount. Both readers in the container take it from there:

| reader | reads | in the runtime |
|---|---|---|
| the `notion` CLI (in the image) | `NOTION_TOKEN` | yes — it has no config file of its own here |
| a project's `bb notion:*` tasks | `NOTION_TOKEN` / `NOTION_API_TOKEN` | yes |
| nido's own Notion code (intake's sources, `nido ticket:*`) | the secrets volume | core, intake, dashboard, cli |

There is no Keychain in a container and no `~/.zshrc` that matters: the person's
dotfiles are not the agent's environment. Do not reach for `security
find-generic-password`, direnv or `notion auth login` — the token is already in
the environment, or the clutch holds none.

## If a Notion command says you have no token

    Error: not authenticated. Run 'notion auth login --with-token' or set NOTION_TOKEN
    NOTION_TOKEN or NOTION_API_TOKEN env var required

mean this process's environment carries no `NOTION_TOKEN`. Check, without
printing it: `[ -n "$NOTION_TOKEN" ] && echo set || echo unset`.

- **Unset in a container nido started** — the clutch keeps no `nido-notion`
  credential. That is the person's to fix, from the host:
  `print -r -- "$token" | nido runtime:secret:put nido-notion` (or
  `nido notion:auth:set`, which reads it from stdin the same way); check with
  `nido notion:auth:check`. A Job (a unit's turn, a check) started after that has
  it. A session's container keeps the environment it was made with — starting a
  stopped one again does not renew it — so a session made before the token was
  stored lacks it until its container is made again. Raise it to the person; do
  not work around it.
- **Set, but `unauthorized: API token is invalid`** — the stored token was
  revoked or rotated. Same fix: store the new one.
- **A shell you opened with `nido shell … -- <cmd>`** runs without the
  interactive rc, but the token is in the container's environment, so it is set
  there too.

`notion auth status` reads only the CLI's own config file and says "Not
authenticated" even when `NOTION_TOKEN` works — try a real call
(`notion api GET /v1/users/me`) instead.

The token is the user-owned PAT named "Nido" (workspace *Brian*), carried in
from the host's Keychain once, at the cutover.

## Command map

| you need | run |
|---|---|
| page body as markdown | `notion page markdown <id-or-url>` |
| page properties | `notion page props <id> --format json` |
| one property | `notion page property <id> <Prop> --format json` |
| body blocks (bounded) | `notion block list <id> --md --depth 3` |
| comments | `notion comment list <id> --all` |
| database schema | `notion db view <db-id>` |
| query rows | `notion db query <db-id-or-url> --filter 'Status=Done'` |
| resolve `BR-####` | `notion db query <task-db> --filter-json '{"property":"ID","unique_id":{"equals":5942}}' --format json` |
| create a page | `notion page create …` / `notion db add …` |
| set properties | `notion page set <id> "GitHub PR=<url>"` |
| a database's views, and one view's sorts and filter | `notion api GET "/v1/views?database_id=<db-id>"` · `notion api GET /v1/views/<view-id>` |
| append content | `notion block append <id> …` / `notion page set-markdown <id> …` |
| anything unsupported | `notion api <METHOD> <path> --body -` |

brian's Task Database is `124fca9f-403c-80d4-896f-fc857e105e35`; ticket IDs are a
`unique_id` property named `ID` with prefix `BR`, so `BR-5942` reads out of
`page props` as `.unique_id.prefix` + `-` + `.unique_id.number`.

## Gotchas

- **URL forms are not interchangeable.** `www.notion.so/...` URLs are accepted;
  `app.notion.com/p/...` URLs are rejected with `invalid_request_url`. When a URL
  fails, pass the bare 32-hex page id instead — every command takes one.
- **`unique_id` needs `--filter-json`.** The simple `--filter 'ID=5942'` form
  fails with a property-type validation error. Use the raw Notion filter JSON
  shown above.
- **Rich text caps at 2000 characters per run.** One oversized run rejects the
  *whole* request, so split long bodies into multiple runs/blocks before writing.
- **The API moved properties to data sources** (version `2025-09-03`).
  `/v1/databases/<id>` no longer returns `:properties`; read
  `/v1/data_sources/<ds-id>`, and create pages with a
  `{:type "data_source_id" :data_source_id …}` parent. This bites raw
  `notion api` calls; the CLI's own subcommands already handle it.

## Who writes to Notion

In the triage and ticket flows, **skills read and nido writes.** `/triage-bug`
and `/triage-slack` gather context with the commands above and park a verdict;
the Notion mutation happens deterministically in nido's apply path
(`bb nido:ticket:apply`, `nido.work/apply!`) — or, for `/triage-slack`'s
product-terms ticket, in `bb nido:ticket:conclude` (`nido.work/conclude!`),
which files it before anyone accepts. If you find yourself
composing a Notion write inside one of those skills, the design has drifted.

Outside those flows — `/prepare-draft-pr` stamping a PR URL onto a ticket,
`/land` writing its QA brief onto a brian ticket, an
ad-hoc lookup — writing directly with the CLI is fine.
