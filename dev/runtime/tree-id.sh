# Sourced by every dev/runtime script as its first act: print `tree <id>` as the run's first line, so a
# recorded run is tied to the tree it ran on (round 6, cutover I6).
#
#   . "$root/dev/runtime/tree-id.sh"; tree_line "$root"
#
# <id> is, in order:
#   - TREE_COMMIT, when the caller names it (a copy of the tree carried to another machine, rsync'd
#     without .jj — pass the workspace's commit id);
#   - else the jj commit of the working copy at `root` (jj snapshots it first, so the id is the files on disk);
#   - else `none`.
# Every line also carries `content <sha12>`: a hash of every file's path and bytes under `root`
# (.jj, .git — the directory or a worktree's .git file — .cpcache, target, .nrepl-port and node_modules left out), the same for the workspace
# and for any copy of it — so a copy's run is checkable against the workspace's even with no commit.
tree_content() {
  ( cd "$1" 2>/dev/null || exit 0
    if command -v sha256sum >/dev/null 2>&1; then h="sha256sum"; else h="shasum -a 256"; fi
    find . -type f ! -path './.jj/*' ! -path './.git/*' ! -path './.git' ! -path '*/.cpcache/*' ! -path './target/*' \
         ! -path '*/node_modules/*' ! -name .nrepl-port -print | LC_ALL=C sort | \
      while IFS= read -r f; do printf '%s\n' "$f"; $h < "$f"; done | $h | cut -c1-12 )
}
tree_line() {
  _tr_root=${1:-.}
  if [ -n "${TREE_COMMIT:-}" ]; then
    # where jj is at hand, a named commit is checked against the files on disk, never trusted: a run
    # whose files are not that commit's says so (round 8, cutover N5); on a copy without jj it cannot be
    if (cd "$_tr_root" 2>/dev/null && jj root >/dev/null 2>&1); then
      if _tr_d=$(cd "$_tr_root" && jj diff --from "$TREE_COMMIT" --to @ --summary 2>/dev/null); then
        if [ -z "$_tr_d" ]; then _tr_id="$TREE_COMMIT (TREE_COMMIT, the files on disk are its)"
        else _tr_id="$TREE_COMMIT (TREE_COMMIT — MISMATCH: the files on disk differ from it in $(printf '%s\n' "$_tr_d" | grep -c .) path(s))"; fi
      else _tr_id="$TREE_COMMIT (TREE_COMMIT — MISMATCH: jj here knows no such commit)"; fi
    else
      _tr_id="$TREE_COMMIT (TREE_COMMIT, unchecked: no jj at $_tr_root — compare the content hash)"
    fi
  elif _tr_c=$(cd "$_tr_root" 2>/dev/null && jj log -r @ --no-graph -T 'commit_id.short(12)' 2>/dev/null) && [ -n "$_tr_c" ]; then
    _tr_id="$_tr_c (jj @ at $_tr_root)"
  else
    _tr_id="none (no TREE_COMMIT, no jj at $_tr_root)"
  fi
  echo "tree $_tr_id · content $(tree_content "$_tr_root")"
}
