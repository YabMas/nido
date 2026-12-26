## Project: brian

### Routing (delegate before editing)

- `src/main/brian/ui/*.clj`, `hc/compile`, `data-signals`, `@get`/`@post`,
  `patch-elements!`, chassis HTML → `datastar-dev`
- `rt/process-event!`, statechart working memory reads, chart-state
  response selection, statechart EDN → `statechart-dev`
- `deftest`, fixtures, test refactors → `test-dev`

If a handler matches both Datastar and statechart bullets (e.g. calls
`rt/process-event!` and emits `patch-elements!`), `statechart-dev` leads.

If a task spans domains, delegate to the primary owner. The primary
owner decides if peer handoff is needed (typically: a contract change
between the domains, like statechart ops producing signals the Datastar
side must consume). Sequential work where each agent owns a complete
slice does not require coordination.

When you don't know existing patterns or the file you're about to edit,
run `Agent` with `subagent_type=Explore` first.

### Core rules

1. Server is the single source of truth — rendering, state, and
   validation all live on the server. The client captures interaction
   intent; it does not mirror authoritative state.
2. Verify code in the REPL before calling it done (see REPL section
   below).
3. For bug fixes, start with a failing test.
4. Browser tooling only after REPL/tests, and only for visual or
   interaction checks.
5. Before querying Postgres tables, inspect `information_schema.columns`.
6. Reach Notion through the `notion` CLI, never WebFetch (it returns an
   empty app shell). Both it and `bb notion:*` read NOTION_TOKEN, which
   nido hands every session and Job container; if it is missing, the
   clutch holds no Notion token — raise it to the person. See
   `/opt/nido/src/docs/reference/notion-access.md`.

### Commits and PR titles

brian's convention is `type(scope): message` — read
`docs/guidelines/commits.md` in the worktree before the first commit. The
merge queue squashes, so the PR title becomes the commit on trunk and
follows the same convention. brian enforces it with a `commit-msg` hook;
nido's commit gate runs that hook on `jj git push` and on a titled
`gh pr create` / `gh pr edit`.

### Clojure REPL execution

This session's nREPL is the `- nrepl: <host>:<port>` line of the briefing
at the top of this file. That is the authoritative Clojure
environment — do NOT start a fresh JVM, Kaocha runner, or
`clojure -M:*` process to run focused tests or verify changed code.

- Eval through `clj-nrepl-eval --host <host> -p <port> '<form>'`, with
  that line's host and port. Give the host every time, also where brian's
  own docs leave it out: without one the command asks the container it runs
  in, and a unit's turn runs in another container than the REPL.
- Reload changed namespaces with `:reload` before evaluation. Never
  `:reload-all` (breaks Pathom3 protocol identity).
- If a reload/test failure smells like stale state (unrelated
  namespaces failing, errors that don't match the diff), bring the
  session down and back up with `{{nido}} nido:session:down :project brian
  <session>` then `{{nido}} nido:session:up :project brian <session>`, and
  retry. Do not fall back to host-local Clojure.

### The dev environment is this session's, not brian's lab

brian's own CLAUDE.md describes a different dev environment: per-worktree
docker containers (`brian-wt-*`) reached at `https://<branch>.lab.dev`,
managed with `bb agent:env:ensure`, `bb agent:worktree:restart` and
`bb worktree:*`, against a shared `brian-postgres-1` container. **None of
that applies in a nido session**: nido does not run brian's docker compose
stack, so there is no `brian-postgres-1` on a nido host. Its absence is
never why the app is unavailable. Do not run those tasks: each one starts a
container that dies on the missing database.

This session's dev environment is the app URL at the top of this file,
served from this session's own container, which runs out of your working
copy. To see a change in a browser, open that app URL. When it errors or
serves old code:

1. Reload what changed. If that fails on namespaces you did not touch, run
   `{{nido}} nido:session:down :project brian <session>`, then `:up`.
2. `{{nido}} nido:session:status :project brian <session>` says what is up.

Report a visual check as not done only after these steps fail, and quote
the error they give.

### References

In the worktree:

- `docs/reference/agent-delegation.md`
- `docs/reference/agent-ownership.md`
- `docs/reference/repl.md`
- `docs/guidelines/testing-requirements.md`

nido's own:

- `/opt/nido/src/docs/reference/notion-access.md` (supersedes brian's
  `docs/reference/notion-context.md` for agent sessions)

## Review lanes for stacked layers

A lane does not decide where a layer splits — `/stack`'s level test does. It
decides who reviews the layer once it is cut:

| lane | owns |
|---|---|
| `lane-db-deploy` | Flyway migrations, schema-touching code, env config |
| `lane-malli` | schemas, validators, transformers, registry |
| `lane-authz` | routes, middleware, `authz/check` call sites |
| `lane-datastar` | `hc/compile`, signals, `patch-elements!`, chassis HTML |
| `lane-missionary` | `m/sp`, `m/ap`, supervision, backpressure |
| `lane-statechart` | charts, `rt/process-event!`, working memory |

A data-definition layer of migrations usually goes to `lane-db-deploy`; a UI
level composed from the domain usually goes to `lane-datastar`. Name the lane in
each layer's review brief so per-layer review can dispatch the right specialist.
