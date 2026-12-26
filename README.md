# Nido

Standalone Babashka project for managing per-worktree agent sessions from one place. Its services,
Jobs and sessions run as containers (`docs/reference/runtime.md`).

## Commands

Listed by task, or grouped with what each is for:

```bash
bb tasks
bb nido:help
```

### Bring a session up

```bash
bb nido:session:up :project brian feature-x
```

From another base than the project's main:

```bash
bb nido:session:up :project brian feature-x :base develop
```

### Check status

```bash
bb nido:session:status :project brian feature-x
```

### Bring a session down (worktree preserved)

```bash
bb nido:session:down :project brian feature-x
```

### Recovery (stops its container, then brings it up with fresh copies of the project's services)

```bash
bb nido:session:reset :project brian feature-x
```

### Destroy a session (down + remove worktree)

```bash
bb nido:session:destroy :project brian feature-x
```

### List all sessions for a project

```bash
bb nido:session:list :project brian
```

## Notes

- A project's services, commands and session settings are declared in
  `<home>/projects/<project>/session.edn`, `<home>` being the clutch's home.
- A session's files are in its session home, `<home>/sessions/<project>/<session>/`, and the registry
  of sessions in `<home>/state/sessions.edn`.
