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
   empty app shell). `bb notion:*` works too wherever NOTION_TOKEN is
   exported; if it reports that variable missing, this shell is stale —
   the credential is on the machine. See
   `~/Code/nido/docs/reference/notion-access.md`.

### Commits and PR titles

brian's convention is `type(scope): message` — read
`~/Code/brian/docs/guidelines/commits.md` before the first commit. The
merge queue squashes, so the PR title becomes the commit on trunk and
follows the same convention. brian enforces it with a `commit-msg` hook;
nido's commit gate runs that hook on `jj git push` and on a titled
`gh pr create` / `gh pr edit`.

### Clojure REPL execution

The nREPL port for this session is in the briefing at the top of this
file (`- nrepl port: <N>`). That is the authoritative Clojure
environment — do NOT start a fresh JVM, Kaocha runner, or
`clojure -M:*` process to run focused tests or verify changed code.

- Eval through `clj-nrepl-eval -p <port> ...` against the briefing's
  nrepl port.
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

This session's dev environment is the app URL and ports at the top of
this file, on nido's shared Postgres. To see a change in a browser, open
that app URL. When it errors or serves old code:

1. `{{nido}} nido:session:sync` brings the runtime's
   checkout up to date with your working copy. Run it after every rebase
   too, or the JVM keeps serving the code it last synced.
2. Reload what changed. If that fails on namespaces you did not touch, run
   `{{nido}} nido:session:down :project brian <session>`, then `:up`.
3. `{{nido}} nido:session:status :project brian <session>` says what is up.

Report a visual check as not done only after these steps fail, and quote
the error they give.

### References

- `~/Code/brian/docs/reference/agent-delegation.md`
- `~/Code/brian/docs/reference/agent-ownership.md`
- `~/Code/brian/docs/reference/repl.md`
- `~/Code/brian/docs/guidelines/testing-requirements.md`
- `~/Code/nido/docs/reference/notion-access.md` (supersedes brian's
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
