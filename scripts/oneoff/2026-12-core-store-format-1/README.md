# One-off: convert the core store to format 1

## What it does

Commit f865d366 ("Run nido as clutches, each from a home of its own") changed how the
core store (`<home>/core/core.db`) keeps work-record entries. They used to be raw text. Now
they are written through `nido.core.store/enc`: EDN, with every path under the home written
relative to it. The store's `PRAGMA user_version` records which format it is in, `0` for the old
one and `1` for the new one (`nido.core.store/format-version`).

That release first did this conversion inside `store/open`, in one transaction, before the core
bound its socket. On the real store (2.9 GB, 31,796 entries, 446 MB of entry text) the
conversion takes about 18 minutes on one thread. Nearly all of that is CPU in `enc`, which
re-reads and re-prints every serialized body. That ran past the 180s an upgrade gives a new
release to bind, so the upgrade was refused and rolled back. The store stayed at format 0.

`open` no longer converts. It refuses a store at format 0 and points here. `convert.clj` does the
conversion once, outside the core:

- It encodes each batch of entries (500 by default) in parallel, then writes the batch and a
  cursor (`oneoff_format_1_cursor`) in one transaction. On a 32-core machine the whole store
  converts in about 80s.
- An interruption loses at most the batch in flight. Running it again resumes after the cursor.
  The WAL stays small (about 20 MB) because each transaction is short.
- When no entries are left, it drops the cursor table and sets `user_version = 1` in one
  transaction, then checkpoints the WAL. Running it on a store already at format 1 does nothing.
- It refuses to run if anything answers on `<home>/core/core.sock`. While it runs it holds the
  store with `locking_mode=EXCLUSIVE`, so a core started in the meantime cannot open it.

Only the `entries` table changes. Every other column was already written through `enc` by that
release, or reads correctly either way. The other steps `open` runs (`backfill-summaries!`,
`backfill-records!`, `bound-legacy-streams!`) take under a second together on the real store, so
they stay in `open`.

Rollback is unchanged. If an upgrade onto a format-1 release is refused, `release/upgrade!` runs
that release's `nido.core.store/decode-store!`, which converts every entry back to its raw text.
On a copy of the real store, every converted entry decoded back to exactly its original text.

## How to run it

From `~/Code/nido`, once the code change has landed and the root checkout is on main:

```bash
cd ~/Code/nido && bb nido:core:stop \
  && clojure -M scripts/oneoff/2026-12-core-store-format-1/convert.clj \
  && bb nido:core:upgrade
```

1. `bb nido:core:stop` stops the core. It is the store's only writer, so the job must never run
   while it holds the store. The intake host and the dashboard can keep running.
2. `convert.clj` converts the current clutch's store (`nido.core.release/paths`). You can pass a
   store path as the first argument. `:batch <n>` sets the batch size. `:home <dir>` sets the
   home to encode under; use it only for a trial on a copy, so the copy encodes the way the real
   store would.
3. `bb nido:core:upgrade` starts the core on a release of main. Check the result with
   `bb nido:core:status`.

If step 2 is interrupted, run it again before anything else. **Do not start the core between the
steps.** A release from before f865d366 would read half-converted entries as raw text, and a
release from after it refuses the store until the conversion finishes.

Landing the change runs a core upgrade by itself. While the store is still at format 0, that
upgrade is refused and rolled back. This is expected and does no harm.

To try it on a copy first:

```bash
mkdir -p /some/scratch/core
# take the copy with SQLite's VACUUM INTO (or sqlite3's .backup); it is safe while the core runs
clojure -M scripts/oneoff/2026-12-core-store-format-1/convert.clj /some/scratch/core/core.db :home ~/.nido
```

## When to delete this folder

Delete it once the core has been running on format 1 for a while and nobody wants a rollback to
a release older than commit f865d366. Until then it is the only way to bring a format-0 store
forward again, for example after such a rollback.
