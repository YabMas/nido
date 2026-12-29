#!/bin/sh
# the run's first line names the tree it runs on (dev/runtime/tree-id.sh; TREE_ROOT, else SRC, else this script's checkout, else $PWD)
_tr=${TREE_ROOT:-${SRC:-$(cd "$(dirname "$0")/../.." 2>/dev/null && pwd)}}; [ -f "$_tr/dev/runtime/tree-id.sh" ] || _tr=$PWD
if [ -f "$_tr/dev/runtime/tree-id.sh" ]; then . "$_tr/dev/runtime/tree-id.sh"; tree_line "$_tr"; else echo "tree unknown (no dev/runtime/tree-id.sh under $_tr)"; fi
# Two blocks of the cutover's recipe (docs/reference/cutover.md) that its rehearsal, verify-cutover.sh,
# cannot run: `# cutover 1 · checkout`, the clone of the landed commit, and `# cutover 6 · another
# machine`, what a clutch moved to another machine is brought there by. Each is run as written, in zsh
# where there is one (a person's shell on a Mac), against stand-ins, which every step names:
#   GitHub          a bare repository made here of this checkout's files, which git is told to go to
#                   for the address the block names. That GitHub lets the person in is not shown.
#   the source      a small made-up home below the scratch directory, reached by an `ssh` that runs
#                   what it is given on this machine. A real connection, a second machine's own rsync
#                   and a real home's size are not shown.
# No Docker, no network, nothing of the person's: HOME is a scratch directory.
#
#   sh dev/runtime/verify-cutover-blocks.sh
set -eu
cd "$_tr"
{ # read whole before any of it runs
. dev/runtime/cutover-block.sh
T=$(cd "$(mktemp -d)" && pwd -P)
trap 'e=$?; [ -n "${DONE:-}" ] || { echo; echo "  FAIL  died (exit $e) at the step: ${STEP:-before the first}"; }; rm -rf "$T"' EXIT
trap 'exit 130' INT TERM
pass=0; fail=0
ok()  { pass=$((pass+1)); echo "  PASS  $*"; }
bad() { fail=$((fail+1)); echo "  FAIL  $*"; }
step() { STEP="$*"; echo; echo "== $*"; }
if command -v zsh >/dev/null 2>&1; then SHELL_OF="zsh -f"; else SHELL_OF=sh; fi
# run block <id> in a shell of its own with <NAME=value…> set, what it printed kept in $T/out
run_block() {
  cutover_block "$1" > "$T/block"; id=$1; shift
  [ -s "$T/block" ] || { bad "docs/reference/cutover.md has no block # cutover $id"; return 1; }
  e=0; env -i PATH="$T/bin:$PATH" GIT_CONFIG_NOSYSTEM=1 "$@" $SHELL_OF "$T/block" > "$T/out" 2>&1 < /dev/null || e=$?
  sed 's/^/  | /' "$T/out" | tail -12; return $e; }
same() { [ "$(cat "$1" 2>/dev/null)" = "$2" ]; }
mkdir -p "$T/bin" "$T/home"
# nothing leaves this machine: every ssh is this one, which knows one host
cat > "$T/bin/ssh" <<'SH'
#!/bin/sh
while [ $# -gt 0 ]; do case "$1" in -l|-o|-p|-i) shift 2;; -*) shift;; *) break;; esac; done
[ "${1:-}" = the-source ] || { echo "stand-in ssh: no host ${1:-}" >&2; exit 255; }
shift; exec sh -c "$*"
SH
chmod +x "$T/bin/ssh"

step "1 · checkout, with a bare repository of this checkout's files standing in for GitHub ($SHELL_OF)"
g() { git -c user.name=verify -c user.email=verify@nido.invalid -c commit.gpgsign=false -c core.hooksPath=/dev/null "$@"; }
mkdir "$T/tree"; tar -cf - --exclude ./.git --exclude ./.jj --exclude .cpcache --exclude node_modules . | tar -xf - -C "$T/tree"
g -C "$T/tree" init -q -b main; g -C "$T/tree" add -A; g -C "$T/tree" commit -q -m "The landed commit"
g clone -q --bare "$T/tree" "$T/origin.git"; tip=$(git -C "$T/origin.git" rev-parse main)
addr=$(cutover_block "1 · checkout" | sed -n 's/.*git clone -q \([^ ]*\) .*/\1/p')
N="$T/home/nido cutover"
if run_block "1 · checkout" HOME="$T/home" N="$N" GIT_CONFIG_COUNT=1 GIT_CONFIG_KEY_0="url.$T/origin.git.insteadOf" GIT_CONFIG_VALUE_0="$addr"; then ok "the clone of $addr is made"; else bad "the block exited non-zero"; fi
[ "$(git -C "$N" rev-parse HEAD 2>/dev/null)" = "$tip" ] && grep -q "^$(git -C "$N" rev-parse --short HEAD) The landed commit\$" "$T/out" && ok "it is main's newest commit, and the block shows it" || bad "the checkout is at '$(git -C "$N" rev-parse HEAD 2>/dev/null)', not $tip"
[ "$(git -C "$N" config remote.origin.url 2>/dev/null)" = "$addr" ] && [ -z "$(git -C "$N" status --short 2>&1)" ] && [ -f "$N/bb.edn" ] && ok "its origin is the address the block names, and nothing in it differs from its commit" || bad "its origin or its files: $(git -C "$N" config remote.origin.url 2>/dev/null) $(git -C "$N" status --short 2>&1 | head -2)"
if run_block "1 · checkout" HOME="$T/home" N="$T/home/none"; then bad "with GitHub out of reach the block says nothing of it"; else [ ! -e "$T/home/none" ] && ok "where GitHub cannot be reached it fails, and leaves no checkout" || bad "a failed clone left $T/home/none"; fi

step "6 · another machine, the source a made-up home on this one behind a stand-in ssh ($SHELL_OF)"
U=$T/source/p; H=$U/.nido/homes/brian
put() { mkdir -p "$(dirname "$1")"; printf '%s\n' "$2" > "$1"; }
# what is carried
put "$H/projects.edn" '{}'; put "$H/core/murmur.db" log; put "$H/projects/brian/with a space.edn" ws
put "$H/state/top.edn" top; put "$H/secrets/nido-github" stand-in; put "$H/projects/brian/state/deep/kept" deep; put "$H/projects/brian/templates/kept" t
put "$H/retired-host.edn" '{:retired "a stand-in"}'
put "$U/.nido/clutches.edn" '{:clutches [{:name "brian" :band [8800 8809]}]}'; put "$U/.nido/fukan-gate/readings/2027.edn" reading
put "$U/.claude/CLAUDE.md" mine; put "$U/.claude/projects/p/a.jsonl" talk; put "$U/.codex/config.toml" conf; put "$U/.claude.json" '{}'
put "$U/dotfiles/skill.md" linked; mkdir -p "$U/.claude/skills"; ln -s "$U/dotfiles/skill.md" "$U/.claude/skills/skill.md"
# what stays
put "$H/state/inst/pg-data/f" x; put "$H/templates/f" x; put "$H/shared/f" x; put "$H/test-pg/f" x; put "$H/core/releases/r/f" x; put "$H/core/core.sock" x
put "$U/.claude/.credentials.json" x; put "$U/.codex/auth.json" x; put "$U/.codex/sessions/s.jsonl" x; put "$U/.nido/homes/mothership/projects.edn" other
G=$T/home/target; mkdir -p "$G"; M=$G/nido-cutover-brian-from; MH=$M/homes/brian; A=$M/person
six() { run_block "6 · another machine" HOME="$G" c=brian S=the-source SU="$U" "$@"; }
if six; then ok "the block goes through"; else bad "the block exited non-zero"; fi
grep -q ':retired "a stand-in"' "$T/out" && tail -1 "$T/out" | grep -qx 1 && ok "it ends with the retire's record, and the registry naming the clutch" || bad "its last lines: $(tail -2 "$T/out" | tr '\n' ' ')"
miss=; for f in projects.edn core/murmur.db "projects/brian/with a space.edn" state/top.edn secrets/nido-github projects/brian/state/deep/kept projects/brian/templates/kept retired-host.edn; do cmp -s "$H/$f" "$MH/$f" || miss="$miss $f;"; done
[ -z "$miss" ] && ok "the home came over, a name with a space in it too, and directories called state or templates further down" || bad "of the home these did not come:$miss"
left=; for f in state/inst templates shared test-pg core/releases core/core.sock; do [ -e "$MH/$f" ] && left="$left $f"; done; [ -e "$M/homes/mothership" ] && left="$left another-clutch"
[ -z "$left" ] && ok "its cluster data, releases and sockets stayed, and the other clutch" || bad "these came over and are not to:$left"
same "$M/fukan-gate/readings/2027.edn" reading && same "$A/.claude/CLAUDE.md" mine && same "$A/.claude/projects/p/a.jsonl" talk && same "$A/.codex/config.toml" conf && [ -f "$A/.claude.json" ] && ok "so did the readings log and the person's agent files" || bad "the readings log or the agent files: $(cd "$M" && find person fukan-gate -type f 2>/dev/null | tr '\n' ' ')"
[ ! -L "$A/.claude/skills/skill.md" ] && same "$A/.claude/skills/skill.md" linked && ok "a link out of ~/.claude came as the file it leads to" || bad "the linked skill: $(ls -l "$A/.claude/skills" 2>&1 | tail -1)"
[ ! -e "$A/.claude/.credentials.json" ] && [ ! -e "$A/.codex/auth.json" ] && [ ! -e "$A/.codex/sessions" ] && ok "no login of the agents came, nor codex's sessions" || bad "a login or codex's sessions came over"
ln -s "$U/gone" "$U/.claude/skills/gone.md"
if six; then grep -q "READ what rsync names above" "$T/out" && ok "a link that leads nowhere is named, and the block goes on to its end" || echo "  | this rsync says nothing of a link that leads nowhere"; else bad "a link that leads nowhere stops the block"; fi
G=$T/home/unretired; mkdir -p "$G"; rm "$H/retired-host.edn"
if six; then bad "a source not retired goes through"; else ok "without the source's retire it fails"; fi
G=$T/home/unnamed; mkdir -p "$G"
if run_block "6 · another machine" HOME="$G" c=brian SU="$U"; then bad "with no source named it goes through"; else [ -z "$(ls -A "$G")" ] && ok "with no source named it stops before it writes anything" || bad "with no source named it wrote $(ls -A "$G")"; fi

DONE=1; echo; echo "verify-cutover-blocks: $(uname -s) $(uname -m), $SHELL_OF, $(rsync --version 2>&1 | head -1): $pass passed, $fail failed — against stand-ins for GitHub, ssh and the source's home"
[ "$fail" = 0 ]
exit $?
}
