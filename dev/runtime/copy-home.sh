#!/bin/sh
# the run's first line names the tree it runs on (dev/runtime/tree-id.sh; TREE_ROOT, else SRC, else this script's checkout, else $PWD)
_tr=${TREE_ROOT:-${SRC:-$(cd "$(dirname "$0")/../.." 2>/dev/null && pwd)}}; [ -f "$_tr/dev/runtime/tree-id.sh" ] || _tr=$PWD
if [ -f "$_tr/dev/runtime/tree-id.sh" ]; then . "$_tr/dev/runtime/tree-id.sh"; tree_line "$_tr"; else echo "tree unknown (no dev/runtime/tree-id.sh under $_tr)"; fi
# Copy a live clutch home WHOLE for a cutover rehearsal (dev/runtime/verify-cutover.sh), reading it
# only — so the rehearsal's export and import meet the home's real size (docs/reference/cutover.md).
# Every file the export reads is copied: launch/, runs/, snapshots/, metrology/ and the rest. Left
# out is only what the export never reads (its dropped Postgres clusters and per-session state, but
# state/sessions.edn, which it carries; a host's release directories; what the readings' engine
# keeps, which a core makes again from its log) and what would make the copy
# read as running (a live process's heartbeat or socket). The copy is a clone where the filesystem
# can make one — APFS (`cp -c`) on a Mac, a reflink (`cp --reflink`) on XFS or btrfs — so it costs
# no disk; put <dest> on the same filesystem as the live home for that. The core's log and control
# store are copied with sqlite's online backup, so a copy taken while the clutch runs is consistent.
#   sh dev/runtime/copy-home.sh ~/.nido/homes/mothership /some/dir/mothership
set -eu
src=${1:?usage: copy-home.sh <live-home> <dest>}
dst=${2:?usage: copy-home.sh <live-home> <dest>}
[ -f "$src/core/murmur.db" ] || { echo "copy-home: $src holds no core/murmur.db — not a clutch home on its log" >&2; exit 1; }
[ -e "$dst" ] && { echo "copy-home: $dst exists — name a new directory" >&2; exit 1; }
mkdir -p "$dst"
src=$(cd "$src" && pwd -P)
if [ "$(uname)" = Darwin ]; then clone() { cp -cRp "$1" "$2"; }; else clone() { cp -a --reflink=auto "$1" "$2"; }; fi
# what the export never reads (its dropped clusters and state), and what reads as running
for e in "$src"/* "$src"/.[!.]*; do
  [ -e "$e" ] || continue
  b=$(basename "$e")
  case "$b" in state|shared|templates|test-pg|core|secrets|tab-titles.tsv|tui.log) continue;; esac
  clone "$e" "$dst/" 2>>"$dst.copy-errors" || true
done
mkdir -p "$dst/state" "$dst/core"
[ -f "$src/state/sessions.edn" ] && cp "$src/state/sessions.edn" "$dst/state/"
for e in "$src"/core/*; do
  [ -e "$e" ] || continue
  case "$(basename "$e")" in releases|current|previous|core.db*|murmur.db*|control.db*|*.sock|*.log|*.lock*|readings|readings-next|derivation.edn) continue;; esac
  clone "$e" "$dst/core/" 2>>"$dst.copy-errors" || true
done
for db in murmur control; do
  [ -f "$src/core/$db.db" ] || continue
  # python's online backup takes the whole file in one read: the core goes on writing (its log is in WAL),
  # and the copy is one moment of it. The sqlite3 CLI's .backup reads 100 pages at a time and starts over
  # at every commit of another process, so beside a busy core it may never end
  if command -v python3 >/dev/null; then
    python3 -c 'import sqlite3,sys; s=sqlite3.connect("file:"+sys.argv[1]+"?mode=ro",uri=True); d=sqlite3.connect(sys.argv[2]); s.backup(d); d.close(); s.close()' \
      "$src/core/$db.db" "$dst/core/$db.db"
  else sqlite3 -readonly "$src/core/$db.db" ".backup '$dst/core/$db.db'"
  fi
done
# blobs are written once, before the log names them: copied again after the backup, the copy holds
# every blob its log names, the ones written while the first pass ran included
[ -d "$src/core/blobs" ] && rsync -a "$src/core/blobs/" "$dst/core/blobs/"
# no live process's heartbeat or socket: the copy reads as stopped
rm -f "$dst/coordinator/status.edn"
find "$dst" -type s -delete 2>/dev/null || true
# what cp could not copy (a socket, a file that vanished while it ran) is named, never fatal
if [ -s "$dst.copy-errors" ]; then echo "copy-home: $(wc -l < "$dst.copy-errors" | tr -d ' ') path(s) not copied (sockets, vanished files): $dst.copy-errors" >&2; fi
# what the copy is a copy of: its records name that home, and the cutover's host steps treat it as a
# rehearsal (tasks.nido-clutch/copied-from) — no service of the original stopped, no host credential read
printf '{:home "%s" :machine "%s"}\n' "$src" "$(dirname "$(dirname "$src")")" > "$dst/copied-from.edn"
echo "copy-home: $(du -sh "$dst" | cut -f1) (logical) at $dst, a copy of $src"
