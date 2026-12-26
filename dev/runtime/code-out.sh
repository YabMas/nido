#!/bin/sh
# What a clutch's code volume holds that no remote's main does, written out as git bundles, one per
# repository: <out>/<name>.bundle, <name> the repository's directory under the code root. The
# cutover's way back runs it (docs/reference/cutover.md, "The way back"), from the release image with the code volume
# mounted, once the clutch is down:
#   sh dev/runtime/code-out.sh <out> [<code root>]      (the root defaults to /nido/code)
#
# Every checkout and worktree under the root is read, however deep: the whole tree is walked, but for
# node_modules and what lies inside a repository's own .git and .jj (177,000 directories holding 760 of
# them take 5 s on a Mac). A directory that cannot be walked is NOT TAKEN. A jj workspace's working copy is
# snapshotted, as any jj command there would, whatever a file's size and whatever the repository's
# snapshot.auto-track; a git worktree's edits, untracked files among them, are committed on its HEAD
# through an index of this script's own, the worktree and its index untouched, an edit git was told not
# to look for (assume-unchanged, skip-worktree) with them — in a repository with no
# commit yet, as its first. Ignored files are in neither.
#
# What a remote holds is read from its main branch alone, as the volume last fetched it: any other
# branch may have been deleted there since. So a bundle needs only main's commits of the clone it is
# fetched into. It holds, as branches, less what is in that main: each local branch under its own
# name; as work-<commit>, every head of a jj repository's work and each git worktree's HEAD or edits;
# as remote/<remote>/<branch>, each branch a remote had when last fetched; and as stash-<n>, each git
# stash (`git stash apply <that branch>` puts one back). No branch of the volume's own is made or moved.
#
# No bundle ever replaces another repository's: of two whose directories flatten to one name (foo-bar and
# foo/bar), or one <out> already holds a bundle of, the later is NOT TAKEN, and says how to take it alone.
# Run again into the same <out>, the bundle a repository of that directory left there is kept, under
# <out>/earlier/<name>.<when it was put aside>.bundle: it may be of another repository, of an earlier move.
#
# Ends by counting what it read of each kind and what it did not. Exits 1 where a checkout could not
# be read, or a repository not written, naming it (NOT TAKEN), having written the rest.
set -eu
OUT=${1:?usage: code-out.sh <out> [<code root>]}
ROOT=$(cd "${2:-/nido/code}" && pwd -P)
mkdir -p "$OUT"; OUT=$(cd "$OUT" && pwd -P)
T=$(mktemp -d); trap 'rm -rf "$T"' EXIT
mkdir "$T/repos"
# the volume's checkouts belong to the clutch's user, whoever runs this
export GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0=safe.directory GIT_CONFIG_VALUE_0='*'
export GIT_AUTHOR_NAME=nido GIT_AUTHOR_EMAIL=code-out@nido.invalid GIT_COMMITTER_NAME=nido GIT_COMMITTER_EMAIL=code-out@nido.invalid
left=0; jjs=0; gits=0
not_taken() { left=$((left+1)); echo "NOT TAKEN · $1: $(tail -1 "$T/err")"; }

# repo <git dir>: the directory this run keeps for that repository (its git dir, the heads to take)
repo() {
  k=$(printf %s "$1" | cksum | tr ' ' -)
  [ -d "$T/repos/$k" ] || { mkdir "$T/repos/$k"; printf '%s\n' "$1" > "$T/repos/$k/git"; : > "$T/repos/$k/heads"; }
  echo "$T/repos/$k"
}

# mains <git dir>: the commit of each remote's main branch as last fetched — the branch its HEAD
# names, else main, else master; nothing for a remote with none of them, which then holds nothing
mains() {
  git --git-dir="$1" for-each-ref --format='%(refname)' refs/remotes | cut -d/ -f3 | sort -u | while IFS= read -r m; do
    for b in HEAD main master; do
      git --git-dir="$1" rev-parse --verify -q "refs/remotes/$m/$b^{commit}" && break
    done || true
  done
}

jjc() { w=$1; shift; jj -R "$w" --config snapshot.max-new-file-size=1099511627776 --config 'snapshot.auto-track="all()"' "$@"; }

find "$ROOT" -name node_modules -prune -o \( -name .git -o -type d -name .jj \) -print -prune > "$T/all" 2> "$T/unwalked" || true
if [ -s "$T/unwalked" ]; then
  while IFS= read -r l; do echo "$l" > "$T/err"; not_taken "what lies where it could not be searched"; done < "$T/unwalked"
fi
grep '/\.jj$' "$T/all" > "$T/jj" || true
grep '/\.git$' "$T/all" > "$T/git" || true
while IFS= read -r d; do
  w=$(dirname "$d")
  # a workspace whose commit another one rewrote is stale: brought up to date first, its edits kept
  if ! jjc "$w" status > /dev/null 2> "$T/err"; then
    { jjc "$w" workspace update-stale && jjc "$w" status; } > /dev/null 2> "$T/err" || { not_taken "$w"; continue; }
  fi
  g=$(jjc "$w" --ignore-working-copy git root 2> "$T/err") && g=$(cd "$g" && pwd -P) || { not_taken "$w"; continue; }
  r=$(repo "$g"); echo "$w" >> "$r/jj"; jjs=$((jjs+1))
done < "$T/jj"
# read once every workspace is snapshotted: one repository's heads are all of its workspaces'. A
# remote's own branches are left to refs/remotes, below
for r in "$T"/repos/*; do
  [ -f "$r/jj" ] || continue
  w=$(head -1 "$r/jj")
  jjc "$w" --ignore-working-copy log --no-graph -r 'heads(remote_bookmarks().. ~ (empty() & description(exact:"")))' \
    -T 'commit_id ++ "\n"' >> "$r/heads" 2> "$T/err" || not_taken "$w"
done

# unflagged <worktree>: a copy of its index, in $T/index, by which git looks at every tracked file, as
# nido.session.lifecycle/git-status-unflagged does. A skip-worktree file not on disk stays skipped only
# where the sparse checkout's patterns leave it out; any other was deleted. Lines hold names as git
# quotes them, which it reads back.
unflagged() {
  rm -f "$T/index"; i=$(git -C "$1" rev-parse --path-format=absolute --git-path index) || return 1
  [ -f "$i" ] || return 0
  # its time with it, by which git knows that a file may have been written in the instant the index was,
  # and compares its bytes: under a later one it would take an edit of the same length for no edit
  cp -p "$i" "$T/index" || return 1
  ix() { GIT_INDEX_FILE="$T/index" git -c core.fsmonitor=false -c core.ignoreStat=false -C "$w" "$@"; }
  ix ls-files -v > "$T/flags" || return 1
  sed -n 's/^[a-z] //p' "$T/flags" > "$T/assumed"; sed -n 's/^[Ss] //p' "$T/flags" > "$T/skipped"
  [ ! -s "$T/assumed" ] || ix update-index --no-assume-unchanged --stdin < "$T/assumed" || return 1
  [ -s "$T/skipped" ] || return 0
  ix update-index --no-skip-worktree --stdin < "$T/skipped" || return 1
  [ "$(git -C "$1" config --type=bool --get core.sparseCheckout)" = true ] || return 0
  ix ls-files --deleted > "$T/gone" || return 1
  grep -xF -f "$T/skipped" "$T/gone" > "$T/absent" || return 0
  git -C "$1" sparse-checkout check-rules < "$T/absent" > "$T/ruled" || return 1
  grep -vxF -f "$T/ruled" "$T/absent" > "$T/out" || return 0
  ix update-index --skip-worktree --stdin < "$T/out"
}

while IFS= read -r d; do
  w=$(dirname "$d")
  [ -d "$w/.jj" ] && continue
  g=$(git -C "$w" rev-parse --path-format=absolute --git-common-dir 2> "$T/err") && g=$(cd "$g" && pwd -P) || { not_taken "$w"; continue; }
  if ! h=$(git -C "$w" rev-parse --verify -q HEAD); then
    # no commit yet: HEAD names a branch nothing holds. What is there is taken as a first commit; a
    # HEAD that does not read for another reason is not that
    b=$(git -C "$w" symbolic-ref -q HEAD 2> "$T/err") && [ ! -e "$g/$b" ] && ! grep -q " $b\$" "$g/packed-refs" 2> /dev/null \
      || { echo "its HEAD names no commit that can be read" > "$T/err"; not_taken "$w"; continue; }
    h=
  fi
  unflagged "$w" 2> "$T/err" || { not_taken "$w"; continue; }
  # what a submodule holds is read there, as a checkout of its own
  dirty=$(GIT_INDEX_FILE="$T/index" git -c core.fsmonitor=false -C "$w" status --porcelain --untracked-files=normal --ignore-submodules=dirty 2> "$T/err") \
    || { not_taken "$w"; continue; }
  if [ -n "$dirty" ]; then
    h=$({ GIT_INDEX_FILE="$T/index" git -C "$w" add -A && t=$(GIT_INDEX_FILE="$T/index" git -C "$w" write-tree) \
          && git -C "$w" commit-tree "$t" ${h:+-p "$h"} -m "uncommitted edits of $w"; } 2> "$T/err") || { not_taken "$w"; continue; }
  fi
  r=$(repo "$g"); [ -z "$h" ] || echo "$h" >> "$r/heads"; gits=$((gits+1))
done < "$T/git"

for r in "$T"/repos/*; do
  [ -d "$r" ] || continue
  g=$(cat "$r/git")
  name=${g#"$ROOT"/}
  case "$name" in .git|.jj/repo/store/git) name=$(basename "$ROOT");; esac   # ROOT is itself the repository
  name=${name%/.jj/repo/store/git}; name=${name%/.git}; name=$(printf %s "$name" | tr / -)
  # a repository of this script's own that borrows the volume's objects, so no ref is made there
  b=$r/bare.git
  git init -q --bare "$b"
  echo "$g/objects" > "$b/objects/info/alternates"
  if [ -f "$g/shallow" ]; then cp "$g/shallow" "$b/shallow"; fi
  mains "$g" > "$r/mains" 2> "$T/err" || { not_taken "$g"; continue; }
  : > "$r/stashes"
  if git --git-dir="$g" rev-parse --verify -q refs/stash > /dev/null; then
    git --git-dir="$g" log -g --format=%H refs/stash > "$r/stashes" 2> "$T/err" || { not_taken "$g"; continue; }
  fi
  { git --git-dir="$g" for-each-ref --format='update %(refname) %(objectname)' refs/heads
    # a remote's HEAD is another name for one of its branches
    git --git-dir="$g" for-each-ref --format='%(refname) %(objectname)' refs/remotes | grep -v '^refs/remotes/[^/]*/HEAD ' \
      | sed 's|^refs/remotes/|update refs/heads/remote/|' || true
    sort -u "$r/heads" | while IFS= read -r h; do echo "update refs/heads/work-$(printf %.12s "$h") $h"; done
    n=0; while IFS= read -r h; do echo "update refs/heads/stash-$n $h"; n=$((n+1)); done < "$r/stashes"
  } | git --git-dir="$b" update-ref --stdin 2> "$T/err" || { not_taken "$g"; continue; }
  # shellcheck disable=SC2046  # commit ids, one word each
  n=$(git --git-dir="$b" rev-list --count --branches --not $(cat "$r/mains") 2> "$T/err") || { not_taken "$g"; continue; }
  # what an earlier run left of a repository in this directory is put aside, never written over
  aside() {
    [ -e "$OUT/$name.bundle" ] && grep -qxF "$name	$g" "$OUT/.repositories" 2> /dev/null || return 0
    mkdir -p "$OUT/earlier" || return 1
    at=$(date -u +%Y-%m-%dT%H%M%SZ); k=; while [ -e "$OUT/earlier/$name.$at$k.bundle" ]; do k=-$((${k#-}+1)); done
    mv "$OUT/$name.bundle" "$OUT/earlier/$name.$at$k.bundle" && echo "$name · the bundle an earlier run left is kept → $OUT/earlier/$name.$at$k.bundle"
  }
  if [ "$n" = 0 ]; then
    aside 2> "$T/err" || { not_taken "$g"; continue; }
    echo "$name · nothing its remotes' main does not hold"; continue
  fi
  # one name, one repository: foo-bar and foo/bar flatten to one, and so do Foo and foo on some disks.
  # One there from an earlier run, of the same directory, is put aside once the new one is whole
  d=${g%/.jj/repo/store/git}; d=${d%/.git}
  if [ -e "$OUT/$name.bundle" ] && ! grep -qxF "$name	$g" "$OUT/.repositories" 2> /dev/null; then
    echo "$OUT/$name.bundle is another repository's, which it would replace; take this one alone, into a directory of its own: code-out.sh <another out> $d" > "$T/err"
    not_taken "$g"; continue
  fi
  # shellcheck disable=SC2046
  git --git-dir="$b" bundle create -q "$OUT/.$name.new" --branches --not $(cat "$r/mains") 2> "$T/err" || { rm -f "$OUT/.$name.new"; not_taken "$g"; continue; }
  grep -qxF "$name	$g" "$OUT/.repositories" 2> /dev/null || printf '%s\t%s\n' "$name" "$g" >> "$OUT/.repositories"
  aside 2> "$T/err" || { rm -f "$OUT/.$name.new"; not_taken "$g"; continue; }
  mv "$OUT/.$name.new" "$OUT/$name.bundle"
  echo "$name · $n commit(s) no remote's main holds → $OUT/$name.bundle"
  others=$(git --git-dir="$b" bundle list-heads "$OUT/$name.bundle" | grep -c ' refs/heads/remote/' || true)
  [ "$others" = 0 ] || echo "    $others branch(es) a remote had when last fetched, under remote/"
  git --git-dir="$b" bundle list-heads "$OUT/$name.bundle" | grep -v ' refs/heads/remote/' | while read -r h ref; do
    t=$(git --git-dir="$b" log -1 --format=%s "$h")
    echo "    ${ref#refs/heads/}  $(git --git-dir="$b" log -1 --format=%cs "$h")  ${t:-(no description)}"
  done
done
echo "code-out: read $jjs jj workspace(s) and $gits git checkout(s), $left not taken"
[ $left = 0 ] || { echo "code-out: what is NOT TAKEN above is only on the code volume: read it there before that volume is removed" >&2; exit 1; }
