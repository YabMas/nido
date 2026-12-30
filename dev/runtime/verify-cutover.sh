#!/bin/sh
# the run's first line names the tree it runs on (dev/runtime/tree-id.sh; TREE_ROOT, else SRC, else this script's checkout, else $PWD)
_tr=${TREE_ROOT:-${SRC:-$(cd "$(dirname "$0")/../.." 2>/dev/null && pwd)}}; [ -f "$_tr/dev/runtime/tree-id.sh" ] || _tr=$PWD
if [ -f "$_tr/dev/runtime/tree-id.sh" ]; then . "$_tr/dev/runtime/tree-id.sh"; tree_line "$_tr"; else echo "tree unknown (no dev/runtime/tree-id.sh under $_tr)"; fi
# The cutover rehearsed: docs/reference/cutover.md's recipe ("The cutover — a home into nido's runtime"), its
# `# cutover` blocks read from docs/reference/cutover.md and run AS WRITTEN, in order, on a FULL COPY of a clutch's
# home, with the recipe's names pointing at throwaway things. Each step's effect is then checked.
#
#   sh dev/runtime/copy-home.sh ~/.nido/homes/mothership $SCRATCH/copy/mothership   # never the live home
#   SCRATCH=… sh dev/runtime/verify-cutover.sh $SCRATCH/copy/mothership
#
# The copy is whole (copy-home.sh), so the export and the import meet the home's real size, and
# SCRATCH (default /tmp/nido-build-c) must lie on the copy's filesystem: the copy is moved, not
# copied, into the scratch machine directory. On a Mac /tmp and ~/.nido share APFS; on the devbox
# put both under ~/.nido (XFS), e.g. SCRATCH=~/.nido/nido-build-c — only ~/.nido/homes is refused.
#
# The names the recipe reads, set here for the rehearsal:
#   c      the copy's clutch (mothership or brian — its directory's name, so its declarations are
#          cutover/<c>)                 n      the runtime clutch, $C (default build-c): every
#   container, volume and network nido-$C-*, its volumes named by NIDO_RUNTIME_VOLUMES
#   M      a scratch machine directory registering only the copy, band [PORT PORT+9]
#   N      a scratch copy of this working tree (the recipe's checkout of the landed commit)
#   X      the export          AGENT  a scratch home with a small ~/.claude, ~/.codex, ~/.claude.json
#   CODE   the clutch's real checkouts (CODE_SRC, default ~/Code), read only — the import copies
#          them onto the scratch code volume, as the recipe does — built by the recipe's own rules
#          and checked against the CODE the recipe's names block writes for this clutch
#   B      the mothership's brian checkout: step 1's shallow clone, from CODE_SRC/brian (BRIAN)
#   R      the release image of this working tree, by content id, as step 2 builds and writes it (IMAGE
#          to use another, by a tag or an id: step 2 is then not run)
# Steps run: 1 (brian, on the mothership), 2 (the image, and its name: MATCH, and NO MATCH for a checkout
# with a changed file — that release is not built, it is the one built with another NIDO_RELEASE in one
# layer more, the name the build would have given it), 1b preflight (as written, and again with the person's
# real ~/.claude and ~/.codex for the real numbers), 3 retire, 4 export, 5 credentials, 7 import,
# 9 (brian) template, 10 pin, brian's nido:design:check (devbox), H4 (the desk, on a Mac, into a
# scratch LaunchAgents directory), 12 revive. Not run: 1's nido clone (the landed commit does not
# exist yet: N is this working tree, as the one commit of a repository of its own), 6 (another machine),
# 14 (the copy's intake stays halted: it must fire nothing), H1–H3 and H5 (the person's machine). The
# last lines name every `# cutover` block a run left out, with why and the script that runs it; one with no reason fails the run.
#
# Before the export it writes into the copy what the rehearsal checks after the import: stand-in
# credentials (the copy carries none, and the host's are never read for a copy), and two command
# Jobs in its core log (dev/runtime/seed-carried-jobs.clj) — one the old core never started, one
# whose Attempt ended on the host with its exit written. With CLAUDE_CODE_OAUTH_TOKEN (env only) a
# conversation is made as the old machine kept it and resumed after the import from its relocated
# directory. brian's template is seeded as the recipe says, from BRIAN_DUMP where it is set, else the
# newest ~/backup/*.dump (the real staging dump: the restore meets its real size too). KEEP=1 leaves
# everything up. PORT (default 18870), C (default build-c).
# Round 8 (decision 4): on a brian copy, after the import, the real GitHub token — `gh auth token`
# here, or fd 3 with TOKEN_FD3=1:
#   gh auth token | ssh devbox 'cd <tree> && sh -c "exec 3<&0 </dev/null; TOKEN_FD3=1 SCRATCH=… exec sh dev/runtime/verify-cutover.sh <copy>"'
# (the fd is moved inside `sh`: a login shell that is zsh, as the devbox's is, reads `3<&0 </dev/null`
# with its MULTIOS and leaves fd 3 empty — measured 2026-12-22)
# — is piped into the scratch clutch's secrets volume by its cli, and nowhere else; the volume goes
# at teardown. Step 9, brian's liveness reading and its revive then run for real, and a refused
# private fetch is a FAIL. With no token at hand they read PENDING, saying so. Decision 6: at the
# end the way back is taken as docs/reference/cutover.md writes it (r9 decisions 5 and 7): down, no volume removed;
# the code and the records out, an unpushed commit and an uncommitted edit seeded for it among them;
# its removal, no volume of the clutch left; and step 7 on the old export must be refused. Not run:
# the host's services, shell and desk put back (the person's machine).
# Round 6 adds: off a Mac the preflight measures D, the data root H2 makes (DATA_ROOT, default
# ~/.nido/docker — only measured), names what H2 copies there, and refuses without :data-root
# (decision 6); step 10 pins exactly PIN — the Mac's ~/Code/fukan-pin commit, or FUKAN_PIN where the
# machine has no pin (the devbox: pass the Mac's) — checks the commit the pin sits on, keeps it when
# run again and refuses a commit no repository holds without moving it (decision 7); step 12 seeds
# a conversation of the revived casualty last heard before the move and checks revive offers it
# back, never "taken up again" (decision 5).
set -eu
cd "$(dirname "$0")/../.."
{ # read whole before any of it runs
WS=$(pwd -P)
COPY=${1:?usage: verify-cutover.sh <copied home>}
COPY=$(cd "$COPY" && pwd -P)
case "$COPY" in "$HOME/.nido"|"$HOME/.nido/homes"|"$HOME/.nido/homes/"*) echo "verify-cutover: $COPY is a live home — copy it first (dev/runtime/copy-home.sh)" >&2; exit 2;; esac
[ -f "$COPY/core/murmur.db" ] || { echo "verify-cutover: $COPY holds no core/murmur.db" >&2; exit 2; }
[ -f "$COPY/copied-from.edn" ] || { echo "verify-cutover: $COPY is no copy-home.sh copy (no copied-from.edn)" >&2; exit 2; }
ORIG=$(basename "$COPY")
C=${C:-build-c}
PORT=${PORT:-18870}
P=nido-$C
T=${SCRATCH:-/tmp/nido-build-c}/cutover-$ORIG
CODE_SRC=${CODE_SRC:-$HOME/Code}
pass=0; fail=0; pend=0
ok()  { pass=$((pass+1)); echo "  PASS  $*"; }
bad() { fail=$((fail+1)); echo "  FAIL  $*"; }
pending() { pend=$((pend+1)); echo "  PENDING  $*"; }
# HOLD=<extended regex>: before a step whose title it matches the run waits, everything up, until
# $T.go is there — for what a person looks at by hand (the run's own checks go on after it)
step() { STEP="$*"; echo; echo "== $*"
  if [ -n "${HOLD:-}" ] && printf %s "$STEP" | grep -qE "$HOLD"; then
    echo "  HELD before this step since $(date +%T): touch $T.go to go on"
    until [ -e "$T.go" ]; do sleep 2; done
    rm -f "$T.go"; echo "  went on at $(date +%T)"
  fi; }
cli() { docker exec -i $P-cli nido "$@" 2>&1 | grep -v "nido launcher"; }
probe() { docker exec $P-cli bb --config /opt/nido/src/bb.edn /opt/nido/src/dev/runtime/probe.clj "$@" 2>&1 | grep -v "nido launcher"; }
. dev/runtime/cutover-block.sh  # cutover_block
# -e as it stands: on until the import is in, off from there (GOON), where every check reports
strict() { [ -n "${GOON:-}" ] || set -e; }
# run block <id> in this shell (its names set here), its output kept in $T/<id>.out
run_block() {
  b=$(cutover_block "$1"); echo "$1" >> "$T/blocks.run"
  [ -n "$b" ] || { bad "docs/reference/cutover.md has no block # cutover $1"; return 1; }
  echo "  \$ $(printf %s "$b" | head -c 400)" | sed 's/^/  /'
  set +e; eval "$b" > "$T/step.out" 2>&1; e=$?; strict
  sed 's/^/  | /' "$T/step.out" | grep -v -e "nido launcher" -e Downloading | tail -${TAIL:-25}
  return $e
}

# What is this run's, by exact name or by a label of exactly $C — never by a prefix, which another
# rehearsal's (C=$C-2) shares. The gates and the signer carry no clutch label; the volumes carry none.
# An inspect of a name the runtime does not hold prints an EMPTY LINE and exits 1 (Docker 29): that it is
# there is told by the exit, and that it is not by the runtime's own words, never by what was printed.
gone() { # <container|volume> <name>: the runtime said it holds none; one that could not be asked is not gone
  _g=$(docker "$1" inspect "$2" 2>&1 >/dev/null) && return 1; printf %s "$_g" | grep -qi "no such $1"
}
none_left() { _l=$(docker ps -aq --filter "label=nido.clutch=$n") && [ -z "$_l" ]; }  # the runtime listed, and none
own_containers() { # their ids
  docker ps -aq --no-trunc --filter "label=nido.clutch=$C"
  for r in gate ci-gate signer; do for x in "$P-$r" "$P-$r-prev"; do
    _i=$(docker container inspect -f '{{.Id}}' "$x" 2>/dev/null) && echo "$_i" || true; done; done
}
own_volumes() { # the names of those that are there; one that could not be read counts as there
  for v in machine code claude cache ctl secrets signer signer-key; do echo "$P-$v"; done | cat - "$T.volumes" 2>/dev/null \
    | sort -u | while read -r v; do gone volume "$v" || echo "$v"; done
}
clear_clutch() {
  for i in $(own_containers | sort -u); do docker rm -f "$i" >/dev/null 2>&1 || true; done
  for v in $(own_volumes); do docker volume rm -f "$v" >/dev/null 2>&1 || true; done
  for i in $(docker network ls -q --filter "label=nido.clutch=$C") "$P" "$P-api" "$P-ci"; do docker network rm "$i" >/dev/null 2>&1 || true; done
}
cleanup() {
  if [ "${KEEP:-}" = 1 ]; then
    echo "KEEP=1: $P-* and $T left in place"
    if [ -z "${REALGH:-}" ]; then echo "  no real GitHub token was put on $P-secrets: it holds stand-ins alone"
    elif ! docker volume inspect "$P-secrets" > /dev/null 2>&1 && docker info > /dev/null 2>&1; then echo "  $P-secrets is gone, and the real GitHub token with it"
    elif printf %s "stand-in-kept" | docker exec -i $P-cli bb --config /opt/nido/src/bb.edn nido:runtime:secret:put nido-github > /dev/null 2>&1; then echo "  the real GitHub token on $P-secrets is put back to a stand-in"
    # the cli may be down: the volume itself, through a container of its own
    elif docker run --rm -u 0 -v "$P-secrets:/s" --entrypoint rm "$R" -f /s/nido-github > /dev/null 2>&1; then echo "  the real GitHub token is removed from $P-secrets"
    else echo "  WARNING: THE REAL GITHUB TOKEN IS STILL ON VOLUME $P-secrets — neither replacing nor removing it worked. Remove it: docker run --rm -u 0 -v $P-secrets:/s --entrypoint rm $R -f /s/nido-github" >&2; fi
    return
  fi
  clear_clutch
  if [ -z "${IMAGE:-}" ]; then
    # the session, census and pinned images built on this release (NIDO_RELEASE=$HEAD), then the release
    for i in $(docker images --format '{{.Repository}}:{{.Tag}}' | grep -e '^nido-session-' -e '^nido-census:' -e '^nido-pin:'); do
      docker image inspect -f '{{range .Config.Env}}{{println .}}{{end}}' "$i" 2>/dev/null | grep -qx "NIDO_RELEASE=${HEAD:-none}" \
        && docker image rm -f "$i" >/dev/null 2>&1 || true
    done
    docker image rm "nido-build-$C-changed" >/dev/null 2>&1 || true
    [ -n "${HEAD:-}" ] && docker image rm -f "nido:$HEAD" >/dev/null 2>&1 || true
    # the anchor image:build put on the runtime image it built (an untag: its nido-runtime tag stays)
    [ -n "${bid:-}" ] && docker image rm "nido-pin:${bid#sha256:}" >/dev/null 2>&1 || true
  fi
  rm -rf "$T" "$T.volumes" "$T.go" "$T.cut"
}
trap 'e=$?; [ -n "${DONE:-}" ] || { echo; echo "  FAIL  died (exit $e) at the step: ${STEP:-before the first}"; }; cleanup' EXIT
# the data volumes of the services this clutch's declarations name, by the names the runtime gives them
mkdir -p "$(dirname "$T")"
bb --config bb.edn -e "(require 'nido.platform.runtime 'babashka.fs 'clojure.edn)
  (run! println (nido.platform.runtime/data-volumes \"$C\" (into {} (for [f (babashka.fs/glob \"cutover/$ORIG\" \"*/session.edn\")]
    [(str (babashka.fs/file-name (babashka.fs/parent f))) (clojure.edn/read-string (slurp (str f)))]))))" > "$T.volumes"
clear_clutch
rm -rf "$T" "$T.go" "$T.cut"; mkdir -p "$T"

# ── the recipe's names, for the rehearsal ──────────────────────────────────────────────────────
c=$ORIG
n=$C
M=$T/machine
N=$T/nido-cutover
X=$T/export
AGENT=$T/agent
U=$(dirname "$CODE_SRC")   # the live clutch's person's home directory, which the copy's records name
SM=$M
# where the runtime's Docker data will live (decision 6): the Mac's is OrbStack's disk; off a Mac the
# real H2 target, which the preflight only measures (df) — DATA_ROOT overrides
D=${DATA_ROOT:-$( [ "$(uname)" = Darwin ] && echo "$HOME" || echo "$HOME/.nido/docker")}
B=$T/brian-main
# the fukan commit the mothership's pin holds (decision 7): read on the Mac, FUKAN_PIN on a machine
# with no pin (the devbox: pass the Mac's)
PIN=${FUKAN_PIN:-$(jj -R "$HOME/Code/fukan-pin" log -r @- --no-graph -T commit_id 2>/dev/null || true)}
[ -n "$PIN" ] || echo "  | no fukan pin read here (no ~/Code/fukan-pin, no FUKAN_PIN): step 10 will say so — pass FUKAN_PIN=<the Mac pin's commit>"
BRIAN=file://$CODE_SRC/brian
DUMP=${BRIAN_DUMP:-}
export NIDO_RUNTIME_VOLUMES="machine=$P-machine,code=$P-code,claude=$P-claude,cache=$P-cache,ctl=$P-ctl,secrets=$P-secrets"
R=$([ -z "${IMAGE:-}" ] || docker image inspect -f '{{.Id}}' "$IMAGE")
H=$M/homes/$c
LIVE=$(sed -n 's/.*:home "\([^"]*\)".*/\1/p' "$COPY/copied-from.edn")

step "the copy, as the old machine holds it: $c (a copy of $LIVE), $(du -sh "$COPY" | cut -f1)"
if ! command -v sqlite3 >/dev/null; then
  sqlite3() { python3 -c 'import sqlite3,sys; c=sqlite3.connect(sys.argv[1],uri=True); [print(r[0]) for r in c.execute(sys.argv[2])]' "$@"; }
fi
sqlite3 "file:$COPY/core/murmur.db?immutable=1" "select row from murmur_change where rel='ws-identity' and op='assert'" \
  | grep -o ':ws "[^"]*"' | sed 's/:ws "//; s/"$//' | sort -u > $T/known
sqlite3 "file:$COPY/core/murmur.db?immutable=1" "select row from murmur_change where rel='ws-lifecycle' and op='assert' and (row like '%:how :closed%' or row like '%:how :dropped%' or row like '%:how :discarded%')" \
  | grep -o ':ws "[^"]*"' | sed 's/:ws "//; s/"$//' | sort -u > $T/closed
comm -23 $T/known $T/closed | grep -v '^work:' > $T/open || true
echo "  | $(wc -l < $T/known | tr -d ' ') workstreams known, $(wc -l < $T/open | tr -d ' ') open"
[ -s $T/open ] && ok "the copy's log holds open workstreams" || bad "the copy holds no open workstream to look for"
mkdir -p $M/homes
mv "$COPY" "$H"
# the copy's registry entry, alone in a scratch machine directory; a devbox clutch's remote mothership kept
MS_REG=$(sed -n 's/^{:mothership \({[^}]*}\).*/\1/p' "$(dirname "$(dirname "$LIVE")")/clutches.edn" 2>/dev/null || true)
echo "{:mothership ${MS_REG:-\"$c\"} :clutches [{:name \"$c\" :band [$PORT $((PORT+9))]}] :sources {}}" > $M/clutches.edn
# what the old machine wrote beside its homes: its fukan readings log
mkdir -p $M/fukan-gate/readings
OM=$(dirname "$(dirname "$LIVE")")
cp "$OM"/fukan-gate/readings/*.edn $M/fukan-gate/readings/ 2>/dev/null || echo '{:at 0 :project "rehearsal" :verb :check}' > $M/fukan-gate/readings/2026-01-01.edn

step "the rehearsal's stand-ins, written into the copy before anything runs"
STANDIN="stand-in-$(date +%s)"
mkdir -p $H/secrets && chmod 700 $H/secrets
for s in nido-notion nido-slack nido-slack-app nido-github claude-token-rehearsal; do printf %s "$STANDIN-$s" > $H/secrets/$s; chmod 600 $H/secrets/$s; done
printf %s "Rehearsal <rehearsal@nido.invalid>" > $H/secrets/nido-committer; chmod 600 $H/secrets/nido-committer
# an ssh key as OpenSSH writes one, its last newline with it: a throwaway, read back in the runtime
# after the import, where OpenSSH refuses one that came without
ssh-keygen -q -t ed25519 -N '' -C rehearsal -f "$T/ssh-key" && cp "$T/ssh-key" $H/secrets/nido-ssh-key && chmod 600 $H/secrets/nido-ssh-key
# Every credential the copy carries is a stand-in, the GitHub token too: no secret of the person's is
# ever written to disk by a rehearsal (round 7, cutover N3). What needs a real token — a private git
# dependency fetched during a session's bring-up — is read as PENDING below, by its own cause alone.
ok "stand-in credentials in the copy's secrets/, nido-github included — no real token of any kind: a carried agent turn cannot run, a private fetch cannot authenticate"
# a check whose failure is a private git fetch refused for the stand-in token is PENDING, by that cause
# alone (its text names the refusal); any other failure of the same check is a FAIL
AUTH_REFUSED='Authentication failed|Invalid username or token|could not read Username|terminal prompts disabled|Repository not found|Unable to clone git@github.com'
# what jj says of a store or a workspace copied while something wrote it
MID_WRITE='Failed to load table segment|Failed to read index|Failed to read operation heads|no head operation|Object [0-9a-f]+ of type [a-z]+ not found'
bad_auth() { txt=$1; shift
  if [ -z "${REALGH:-}" ] && printf '%s' "$txt" | grep -q -E "$AUTH_REFUSED"; then AUTHLESS=1; pending "(a private fetch needs a real GitHub token, and none was available here to put on the scratch clutch's secrets volume) $*"
  else bad "$*"; fi; }
# The real GitHub token, where brian's own steps need it (r8 decision 4): read from gh — or from fd 3,
# TOKEN_FD3=1, the token the person's machine piped in over ssh — and piped straight into the scratch
# clutch's secrets volume by its cli (`runtime:secret:put`, which reads stdin): never a file of the
# copy, an argv, an env file or a log. The volume is removed at teardown; under KEEP=1 the secret is
# put back to a stand-in first.
gh_token() { if [ "${TOKEN_FD3:-}" = 1 ]; then cat <&3; else gh auth token 2>/dev/null; fi; }
# the projects the copy registers, and where the old machine kept them
bb -e "(doseq [[p e] (sort (clojure.edn/read-string (slurp \"$H/projects.edn\")))] (println p (:directory e)))" > $T/projects
cat $T/projects | sed 's/^/  | project /'
FIRST_P=$(head -1 $T/projects | cut -d' ' -f1); FIRST_D=$(head -1 $T/projects | cut -d' ' -f2)
OLD_HOST=$(hostname)
step "two command Jobs written into the copy's log, as the old core left them (seed-carried-jobs.clj)"

step "the scratch checkout N, the release image R"
mkdir -p $N
rsync -a --exclude .jj --exclude .git --exclude .cpcache --exclude node_modules "$WS/" "$N/"
# the landed commit's checkout is a clone; this one is a repository of its own, its tree one commit
ngit() { git -C "$N" -c user.name=rehearsal -c user.email=rehearsal@nido.invalid -c commit.gpgsign=false -c core.hooksPath=/dev/null "$@"; }
ngit init -q -b main && ngit add -A && ngit commit -q -m "the rehearsed tree"
HEAD=$(ngit rev-parse --short=12 HEAD)
[ -z "$(ngit status --short)" ] && ok "N holds the working tree as one commit, $HEAD, with nothing changed" || bad "N differs from its own commit: $(ngit status --short | head -3)"
if [ -z "${IMAGE:-}" ]; then
  step "2 · image"
  t0=$(date +%s); R=
  TAIL=4 run_block "2 · image" || true
  # the runtime image under it, whose anchor goes at the end
  bid=$(sed -n 's/^built nido-runtime:.* as \(sha256:[0-9a-f]*\)$/\1/p' $T/step.out | tail -1)
  case "$R" in sha256:*) true;; *) false;; esac && [ "$R" = "$(docker image inspect -f '{{.Id}}' "nido:$HEAD")" ] && ok "nido:$HEAD built, its id in $X-image, from N in $(( $(date +%s) - t0 ))s" || { bad "no nido:$HEAD, or no id of it: '$R'"; exit 1; }
  step "2 · name"
  run_block "2 · name" || true
  grep -qx "MATCH $HEAD" $T/step.out && ok "the release is named after the checkout's commit" || bad "the name of a release built from the checkout as it is: $(tail -1 $T/step.out)"
  step "2 · name, of a release built from a checkout with a changed file (not built: the one above, given in one layer the name the build would give it)"
  cp -p "$N/bb.edn" "$T/bb.edn.kept"; echo ";; changed" >> "$N/bb.edn"
  changed=$(cd "$N" && bb -e "(require 'nido.platform.launch 'tasks.nido-container) (nido.platform.launch/desk-unenclosed!)
    (println (str \"named:\" (#'tasks.nido-container/commit-of \"$N\")))" 2>/dev/null | sed -n 's/^named://p')
  case "$changed" in "$HEAD"-d*) ok "the build would name it $changed";; *) bad "the build would name it '$changed', not $HEAD-d…";; esac
  BUILT=$R
  if [ -z "$changed" ]; then echo "  NOT REACHED  the name check of a changed checkout's release: no name for it"
  elif printf 'FROM nido-pin:%s\nENV NIDO_RELEASE=%s\n' "${BUILT#sha256:}" "$changed" | DOCKER_BUILDKIT=0 docker build -q -t "nido-build-$C-changed" - > $T/changed.out 2>&1; then
    R=$(docker image inspect -f '{{.Id}}' "nido-build-$C-changed")
    run_block "2 · name" || true
    grep -qxF "NO MATCH: the release is named '$changed', the checkout's commit is '$HEAD'" $T/step.out && ok "NO MATCH, with both names" || bad "the name of a release of a changed checkout: $(tail -1 $T/step.out)"
  else bad "the renamed release was not made: $(tail -1 $T/changed.out)"; fi
  R=$BUILT; docker image rm "nido-build-$C-changed" >/dev/null 2>&1 || true
  cp -p "$T/bb.edn.kept" "$N/bb.edn"; [ -z "$(ngit status --short)" ] && ok "the file put back, the checkout is its commit again" || bad "N still differs from its commit"
fi
SEED=$(docker run --rm -u "$(id -u):$(id -g)" -e HOME=/tmp -v "$M:$M" -e NIDO_MACHINE="$M" -e NIDO_HOME="$H" -w /opt/nido/src "$R" \
  clojure -J--enable-native-access=ALL-UNNAMED -M dev/runtime/seed-carried-jobs.clj "$H" "$FIRST_P" "$FIRST_D" "$OLD_HOST" 2>&1 | tail -1)
echo "  | $SEED"
case "$SEED" in *":pending "*":ended "*) ok "a never-started and a host-ended command Job are in the copy's log, naming $FIRST_D";; *) bad "seeding the copy's log: $SEED";; esac
PEND=$(printf %s "$SEED" | sed 's/.*:pending "\([^"]*\)".*/\1/'); ENDED=$(printf %s "$SEED" | sed 's/.*:ended "\([^"]*\)".*/\1/')

step "the person's agent files, as the old machine kept them (a small stand-in of ~/.claude, ~/.codex, ~/.claude.json)"
mkdir -p $AGENT/.claude/skills/rehearsal $AGENT/.claude/projects $AGENT/.codex/sessions
echo "# the person's own CLAUDE.md (rehearsal)" > $AGENT/.claude/CLAUDE.md
printf -- '---\nname: rehearsal\n---\nrehearsal skill\n' > $AGENT/.claude/skills/rehearsal/SKILL.md
mkdir -p $AGENT/.claude/hooks; printf '#!/bin/sh\necho hooked\n' > $AGENT/.claude/hooks/rehearsal.sh; chmod +x $AGENT/.claude/hooks/rehearsal.sh
# a hook named by the person's own home directory, as Claude Code writes one: it must name the runtime's
printf '{"hooks":{"Stop":[{"hooks":[{"type":"command","command":"%s/.claude/hooks/rehearsal.sh"}]}]}}\n' "$U" > $AGENT/.claude/settings.json
echo 'model = "rehearsal"' > $AGENT/.codex/config.toml
echo '{"claudeAiOauth":"stand-in"}' > $AGENT/.claude/.credentials.json
echo '{"stand-in":true}' > $AGENT/.codex/auth.json
echo '{}' > $AGENT/.codex/sessions/rehearsal.jsonl
mkdir -p $AGENT/.claude/jobs; echo '{}' > $AGENT/.claude/jobs/rehearsal.json
printf '{"projects":{"%s":{"hasTrustDialogAccepted":true}}}\n' "$FIRST_D" > $AGENT/.claude.json
SID=""
if [ -n "${CLAUDE_CODE_OAUTH_TOKEN:-}" ]; then
  SID=$(python3 -c 'import uuid; print(uuid.uuid4())')
  mkdir -p $T/agent-run/h $T/agent-run/r
  docker run --rm -u "$(id -u):$(id -g)" -e CLAUDE_CODE_OAUTH_TOKEN -e HOME=/h --mount type=bind,src=$T/agent-run/h,dst=/h \
    --mount type=bind,src=$T/agent-run/r,dst=/r -w /r --entrypoint claude $R \
    -p --session-id $SID "Remember the word heliotrope; I will ask for it later. Reply with just: ok" > $T/agent.out 2>&1 || true
  ran=$(ls $T/agent-run/h/.claude/projects 2>/dev/null | head -1)
  was=$(printf %s "$LIVE/sessions/rehearse" | sed 's/[^A-Za-z0-9]/-/g')
  if [ -n "$ran" ]; then mv "$T/agent-run/h/.claude/projects/$ran" "$AGENT/.claude/projects/$was"; ok "a conversation kept as the old machine kept it ($SID)"
  else bad "no conversation made: $(tail -3 $T/agent.out)"; SID=""; fi
else
  echo "  | no CLAUDE_CODE_OAUTH_TOKEN: a parked conversation's resume is not rehearsed"
fi

step "the clutch's code, as CODE names it: its real checkouts under $CODE_SRC, read only"
# each project's checkout, its worktrees directory where it is one outside the checkout, fukan (every
# design reading runs it), brian (B, step 1's clone) where nido's harness borrows from /nido/code/brian
bb -e "
(require '[tasks.nido-retire :as r] '[babashka.fs :as fs] '[clojure.edn :as edn])
(let [h \"$H\" reg (edn/read-string (slurp (str h \"/projects.edn\")))
      ps (for [[p e] reg :let [p (name p) d (str (:directory e))
                              s (try (edn/read-string (slurp (str h \"/projects/\" p \"/session.edn\"))) (catch Exception _ nil))
                              w (r/worktrees-of p d (:worktrees-dir s))]]
           {:d d :w w :p p})
      code (into (sorted-map)
                 (concat (for [{:keys [d]} ps] [(str (fs/file-name d)) d])
                         (for [{:keys [d w]} ps :when (and (fs/directory? w) (not (.startsWith (str w) (str d \"/\"))))]
                           [(str (fs/file-name w)) w])
                         [[\"fukan\" \"$CODE_SRC/fukan\"]]
                         (when (some #(= \"nido\" (:p %)) ps) [[\"brian\" \"$B\"]])))]
  (print (pr-str code)))" > $T/code.edn
CODE=$(cat $T/code.edn)
echo "  | CODE=$CODE"
# the recipe's own CODE for this clutch (its names block; brian's is the commented devbox line)
names=$(awk '/^\*\*The names\*\*/ { on = 1 } on && /^```sh/ { inb = 1; next } inb && /^```/ { exit } inb { print }' docs/reference/cutover.md)
if [ "$c" = brian ]; then rc=$(printf '%s\n' "$names" | sed -n 's/^# the devbox: CODE=/CODE=/p'); else rc=$(printf '%s\n' "$names" | grep '^CODE='); fi
RCODE=$(B=$B HOME=$(dirname "$CODE_SRC") sh -c "$rc; printf %s \"\$CODE\"")
keys() { bb -e "(print (clojure.string/join \" \" (sort (keys (clojure.edn/read-string (slurp *in*))))))"; }
ours=$(printf %s "$CODE" | keys); theirs=$(printf %s "$RCODE" | keys)
[ "$ours" = "$theirs" ] && ok "the recipe's CODE for $c names exactly what the clutch needs: $ours" \
  || bad "the recipe's CODE for $c names [$theirs], the clutch needs [$ours]"

if [ "$c" = mothership ]; then
  step "1 · brian · mothership"
  if run_block "1 · brian · mothership"; then
    [ -f "$B/.claude/harness.edn" ] || [ -d "$B/.claude/agents" ] && ok "brian's main, shallow, at B for nido's harness: $(tail -1 $T/step.out)" || bad "no brian checkout at B"
  else bad "the brian clone failed"; fi
fi

step "1b · preflight (as written)"
if TAIL=40 run_block "1b · preflight"; then ok "the preflight passes: $(grep -o 'preflight ok.*' $T/step.out)"
elif grep -q 'REFUSED · the move writes .* free — free .* more$' $T/step.out; then
  # it measured everything and it does not fit: the guard working, and the person's to clear before
  # the cutover (the recipe's step 1b says how to free room on the volume it measures) — never the
  # rehearsal's failure
  pending "the preflight refuses for space alone, measured: $(grep -o 'REFUSED.*' $T/step.out | head -1) — free it before the cutover (step 1b)"
else bad "the preflight refused: $(grep -e REFUSED -e MISSING $T/step.out | head -3)"; fi
grep -q "free at" $T/step.out && ok "it shows what the move writes against what is free: $(grep -e 'to write into' -e 'free at' $T/step.out | tr -s ' ' | tr '\n' ';')" || bad "the preflight printed no numbers"
# round 7, cutover I1: on the containerd image store H2 copies Docker's volumes and containers alone —
# images and build cache stay in containerd's store on / — so they are all the row counts
if [ "$(uname)" = Linux ] && docker info -f '{{json .DriverStatus}}' 2>/dev/null | grep -q 'io.containerd.snapshotter'; then
  grep -q "its volumes and containers (images and build cache stay in containerd's store on /)" $T/step.out \
    && ok "on the containerd store the preflight counts what H2 copies, no images or build cache: $(grep "H2 moves onto" $T/step.out | tr -s ' ' | head -c 200)" \
    || bad "the preflight's Docker row is not H2's copy on the containerd store: $(grep 'H2 moves onto' $T/step.out | head -1)"
  # the bytes, not the label (r8 cutover N6): the row's GiB against Local Volumes + Containers read here
  rowg=$(grep "H2 moves onto" $T/step.out | head -1 | awk '{print $1}')
  dfg=$(docker system df --format '{{.Type}}	{{.Size}}' | awk -F'\t' '
    $1=="Local Volumes" || $1=="Containers" { v=$2; u=v; sub(/[0-9.]+/,"",u); n=v+0
      m=(u=="kB")?1e3:(u=="MB")?1e6:(u=="GB")?1e9:(u=="TB")?1e12:1; b+=n*m }
    END { printf "%.1f", b/1073741824 }')
  awk -v a="$rowg" -v b="$dfg" 'BEGIN { d=a-b; if (d<0) d=-d; exit (a!="" && d<=0.5) ? 0 : 1 }' \
    && ok "its bytes are H2's copy: the row's $rowg GiB against docker system df's volumes and containers, $dfg GiB" \
    || bad "the preflight's Docker row reads $rowg GiB, docker system df's volumes and containers $dfg GiB"
fi
# decision 8: the home is measured (openrsync's total on a Mac, GNU's elsewhere), never left out
hb=$(grep "the home .*less its history" $T/step.out | awk '{print $1}')
case "$hb" in ""|"?") bad "the preflight did not measure the home: '$(grep 'the home ' $T/step.out | head -1)'";;
  *) ok "the preflight measured the home: $hb ($(rsync --version 2>&1 | head -1 | head -c 60))";; esac
if [ "$(uname)" != Darwin ]; then
  grep -q "free at $D" $T/step.out && ok "the free space is measured where the runtime's data will live ($D), not Docker's data root being left" \
    || bad "the preflight measured elsewhere: $(grep 'free at' $T/step.out | tr -s ' ')"
  grep -q "Docker's data root .* which H2 moves onto" $T/step.out && ok "what H2 copies onto it is a row: $(grep "Docker's data root" $T/step.out | tr -s ' ' | head -1)" \
    || echo "  | Docker's data root already lies on $D's filesystem: no copy to count"
  (cd "$N" && bb nido:runtime:preflight :clutch "$c" :machine "$M" :code "$CODE" :agent "$AGENT") > $T/preflight-nodr.out 2>&1 \
    && bad "with no :data-root the preflight passed" \
    || { grep -q "could not read what is free" $T/preflight-nodr.out && ok "with no :data-root the preflight refuses: nothing is known to fit" || bad "no :data-root refused for another reason: $(grep REFUSED $T/preflight-nodr.out)"; }
fi
step "1b · preflight with the person's real ~/.claude and ~/.codex (the real numbers; reads only)"
(cd "$N" && bb nido:runtime:preflight :clutch "$c" :machine "$M" :code "$CODE" :agent "$HOME" :data-root "$D") > $T/preflight-real.out 2>&1 || true
sed 's/^/  | /' $T/preflight-real.out | grep -v launcher | tail -30

# an Attempt that ended long before (its logs stay on the host as history) — the copy's own, if it
# holds one; else one written now with an exit dated a week back
OLDA=$(cd "$H" && find launch/jobs -path '*/attempt-*/exit' -mtime +2 2>/dev/null | while read -r e; do d=$(dirname "$e"); [ -s "$d/out" ] && { echo "$d"; break; }; done || true)
if [ -z "$OLDA" ]; then
  OLDA="launch/jobs/rehearsal%2Fold-1/attempt-1"; mkdir -p "$H/$OLDA"
  echo '{"type":"result","result":"rehearsal: an old output"}' > "$H/$OLDA/out"; echo 0 > "$H/$OLDA/exit"; touch -t 202601010000 "$H/$OLDA/exit"
fi
OLDJOB=$(basename "$(dirname "$OLDA")" | python3 -c 'import sys,urllib.parse; print(urllib.parse.unquote_plus(sys.stdin.read().strip()))')
echo "  | an old Attempt whose logs stay on the host: $OLDA ($(wc -c < "$H/$OLDA/out" | tr -d ' ') bytes of out)"

step "3 · retire"
if run_block "3 · retire"; then
  grep -q ":copy-of" $H/retired-host.edn && ok "retired: a copy, no service of $LIVE touched, retired-host.edn recorded" || bad "retired-host.edn: $(cat $H/retired-host.edn 2>/dev/null)"
else bad "retire exited non-zero"; fi

step "4 · export"
if run_block "4 · export"; then
  [ ! -e $X/home ] && [ -f $X/sessions.edn ] && [ -f $X/manifest.edn ] && [ -f $X/home-filter.txt ] \
    && ok "exported $(du -sh $X | cut -f1) — no copy of the home ($(du -sh "$H" | cut -f1)): the manifest names it, the filter, the sessions registry" || bad "export: $(ls $X)"
  fh=$(bb -e "(print (:from-home (clojure.edn/read-string (slurp \"$X/manifest.edn\"))))")
  [ "$fh" = "$H" ] && ok "the manifest names where the home lies: $H" || bad "manifest's :from-home: $fh"
  grep -q "left on this host as history\|history stays on this host" $T/step.out && ok "$(grep -o 'export · the home.s history.*' $T/step.out | head -c 240)" || bad "export said nothing of the history"
  grep -q ":rehearsal true" $X/manifest.edn && ok "the manifest marks a rehearsal's export" || bad "manifest not marked a rehearsal's"
  grep -q "\"$LIVE\"" $X/manifest.edn && ok "the manifest names the live home the copy's records name" || bad "manifest's source: $(grep -o ':source {[^}]*}' $X/manifest.edn)"
else bad "export failed"; exit 1; fi

step "5 · credentials"
if run_block "5 · credentials"; then
  grep -q "a rehearsal's export: nothing of the host is read" $T/step.out && ok "a rehearsal's export read nothing of the host" || bad "credentials step read the host"
  grep -q "claude-token-rehearsal" $X/manifest.edn && grep -q "nido-github" $X/manifest.edn && grep -q "nido-committer" $X/manifest.edn && ok "the manifest names the credentials the import stores" || bad "manifest :secrets"
else bad "credentials step exited non-zero"; fi

step "7 · import · $c, refused before anything is made or copied"
# what a clutch already there holds: a home no import moved in, on the volumes this import would use
docker run --rm --label "nido.clutch=$C" -u 0 -v "$P-machine:/v/machine" --entrypoint sh "$R" -c "mkdir -p /v/machine/homes/$n && echo mine > /v/machine/homes/$n/kept" >/dev/null 2>&1
e=0; TAIL=6 run_block "7 · import · $c" || e=$?
[ $e != 0 ] && grep -q "holds a home of $n that no import moved in" $T/step.out && ! grep -q "runtime:import · copying" $T/step.out \
  && ok "a clutch's home already there refuses the import, nothing copied" || bad "an import over a home already there: exit $e · $(tail -1 $T/step.out)"
[ "$(docker run --rm -v "$P-machine:/v/machine:ro" --entrypoint cat "$R" "/v/machine/homes/$n/kept" 2>/dev/null)" = mine ] && ok "and that home is as it was" || bad "the home already there was changed"
docker volume rm -f "$P-machine" >/dev/null 2>&1 || true
# another import of the clutch running: its claim, held by a container that runs
hold=$(docker run -d --label "nido.clutch=$C" --entrypoint sleep "$R" 600)
docker create --name "$P-importing" --network none --label "nido.clutch=$C" --label nido.role=import-claim --label "nido.import.holder=$hold" --label "nido.import.by=/another /its/export" --entrypoint true "$R" >/dev/null
e=0; TAIL=4 run_block "7 · import · $c" || e=$?
[ $e != 0 ] && grep -q "another import of $n runs, in the container another, of the export /its/export" $T/step.out && ok "a second import beside one that runs is refused, its holder named" || bad "two imports at once: exit $e · $(tail -1 $T/step.out)"
docker rm -f "$hold" >/dev/null   # its claim stays, as one cut off leaves it: the import below takes it over
RCODE_KEPT=$CODE
# a worktrees directory under a name its paths would not be found under
CODE=$(printf %s "$RCODE_KEPT" | bb -e "(let [m (clojure.edn/read-string (slurp *in*)) k (first (filter #(.endsWith ^String % \"-worktrees\") (sort (keys m)))) [k v] (if k [k (m k)] [(first (sort (keys m))) (m (first (sort (keys m))))])] (print (pr-str (-> m (dissoc k) (assoc \"astray\" v)))))")
e=0; TAIL=6 run_block "7 · import · $c" || e=$?
[ $e != 0 ] && grep -q "nothing was copied" $T/step.out && ! grep -q "runtime:import · copying" $T/step.out \
  && ok "a CODE that copies a directory where its paths would not follow is refused, nothing copied: $(grep -o 'REFUSED.*' $T/step.out | head -c 200)" || bad "a CODE astray: exit $e · $(tail -1 $T/step.out)"
CODE=$RCODE_KEPT
gone volume "$P-code" && ok "and no code volume was made" || bad "the refused imports made the code volume, or it could not be asked for"

step "7 · import · $c"
t0=$(date +%s)
# the copy is taken of a live host, whose sessions go on writing: one caught mid-write is refused, and
# taken again as the refusal says — what the run made out first — where the real cutover has no writer
# An import a person cut off (touch $T.cut, then docker kill its holder) is run again as the recipe says:
# as it is where it still copied; with what it made taken out first where the home had moved in and was not
# yet registered. The run is the same one: what was cut is not counted as a try
cuts=0
for try in 1 2 3; do
  while :; do
    e=0; TAIL=40 run_block "7 · import · $c" || e=$?
    [ $e != 0 ] && [ -e "$T.cut" ] || break
    rm -f "$T.cut"; cuts=$((cuts+1)); cp $T/step.out "$T/cut-$cuts.out"
    if grep -q "from here a run again resumes" $T/step.out; then echo "  | cut $cuts: after the registration — run again, it must resume"
    elif grep -q "import · $c moved to\|import · $n moved to" $T/step.out; then
      echo "  | cut $cuts: moved in, not registered — taken out, then run again"
      run_block_down=$(docker run --rm -v /var/run/docker.sock:/var/run/docker.sock -e NIDO_RUNTIME_VOLUMES "$R" bb --config /opt/nido/src/bb.edn nido:runtime:down :clutch "$n" :volumes true 2>&1) || bad "taking out what the cut import made: $(printf %s "$run_block_down" | tail -1)"
    else
      echo "  | cut $cuts: while it copied — run again as it is"
      i=0; while docker ps --filter "label=nido.clutch=$n" --format '{{.Label "nido.role"}}' | grep -qE '^(copy-in|import|import-home|import-check|import-agent-dirs)$'; do
        [ $i = 0 ] && { e=0; TAIL=2 run_block "7 · import · $c" || e=$?
          [ $e != 0 ] && grep -q "which still writes" $T/step.out && ok "beside the copier the cut import left, a run again is refused" || bad "a run again beside a copier still at work: exit $e · $(tail -1 $T/step.out)"; }
        i=$((i+1)); [ $i -gt 360 ] && { bad "the copier a cut import left still runs after half an hour"; break; }; sleep 5; done
    fi
  done
  [ $e != 0 ] && [ $try != 3 ] && grep -q '^NOT READ · ' $T/step.out || break
  echo "  | a repository was caught mid-write (try $try): $(grep -c '^NOT READ · ' $T/step.out) not read — taken out and copied again"
  docker run --rm -v /var/run/docker.sock:/var/run/docker.sock -e NIDO_RUNTIME_VOLUMES "$R" bb --config /opt/nido/src/bb.edn nido:runtime:down :clutch "$n" :volumes true > /dev/null 2>&1 || true
done
[ $cuts = 0 ] || { [ $e = 0 ] && ok "cut off $cuts time(s) and run again, the import ended well"; }
if [ $e = 0 ]; then ok "imported in $(( $(date +%s) - t0 ))s"; else bad "import failed"; exit 1; fi
GOON=1; set +e  # from here every check reports, and the run goes on to the teardown
grep -q "^serving:  *yes" $T/step.out && ok "the block ends with the core serving, which the import waited for" || bad "the block says: $(grep '^serving' $T/step.out)"
# every repository the copied directories hold is read: counted here, on the side they came from, as the
# import counts them there — a store of jj's, or a .git no jj store stands beside
want=$(bb -e "(run! println (vals (clojure.edn/read-string (slurp \"$T/code.edn\"))))" | while read -r d; do
  find "$d" -maxdepth 3 -name node_modules -prune -o \( -path '*/.jj/repo' -o -name .git \) -type d -print -prune
done | while read -r m; do case $m in (*/.jj/repo) echo 1;; (*) [ -d "${m%/.git}/.jj/repo" ] || echo 1;; esac; done | wc -l | tr -d ' ')
got=$(sed -n 's/.*runtime:import · \([0-9]*\) copied repositories read.*/\1/p' $T/step.out | tail -1)
[ "${got:-0}" -gt 0 ] && [ "$got" = "$want" ] && ok "$got copied repositories read, every one the copied directories hold" || bad "the import read ${got:-no} repositories, the directories it copied hold $want"
cp $T/step.out $T/import.out
# what the import brought up runs the release by its content id, as an upgrade's containers do: a tag
# may be moved by the next build, and the housekeeping keeps what a container's image id names
RID=$R
own_containers | sort -u | while read -r id; do
  i=$(docker inspect --type container -f '{{.Name}} {{.Config.Image}} {{.Image}}' "$id" 2>/dev/null) && echo "$i" && continue
  gone container "$id" || echo "$id unread"   # one that ended since the listing is no container of the clutch's now
done > $T/images.out
sed 's/^/  | /' $T/images.out
off=$(awk -v r="$RID" '$2 != r || $3 != r { print $1 " (" $2 ")" }' $T/images.out | tr '\n' ' ')
# the gates and the signer carry no clutch label (they are found by name): all seven are read
for r in core intake dashboard cli gate ci-gate signer; do grep -q "^/$P-$r " $T/images.out || off="$off no $P-$r"; done
[ -s $T/images.out ] && [ -z "$off" ] && case "$RID" in sha256:*) true;; *) false;; esac \
  && ok "every one of the $(wc -l < $T/images.out | tr -d ' ') containers the import brought up runs $R by its content id: $(echo "$RID" | cut -c1-19)" \
  || bad "containers of the import not on $RID: ${off:-none found}"
st=$(grep -n "stored the clutch's credentials" $T/import.out | head -1 | cut -d: -f1)
up=$(grep -n "^ *$P-core: " $T/import.out | head -1 | cut -d: -f1)
[ -n "$st" ] && ok "credentials stored (line $st of the import) — before the clutch came up${up:+ (line $up)}" || bad "no credentials stored by the import"
[ -n "$st" ] && [ -n "$up" ] && [ "$st" -lt "$up" ] && ok "stored before its core started (line $up)" || bad "credentials not stored before the core started (stored: ${st:-none}, core: ${up:-none})"
grep -q "settled by the move" $T/import.out && ok "$(grep -o '[0-9]* carried start failure(s) settled by the move' $T/import.out | head -1)" || bad "carried failures not settled"
cli coordinator:status > $T/coord.out 2>&1 || true
grep -q "^Halted: " $T/coord.out && ok "intake halted: the copy's triggers fire nothing" || bad "intake not halted: $(head -5 $T/coord.out)"
[ "$(docker exec $P-cli nido-keep get claude-token-rehearsal 2>/dev/null)" = "$STANDIN-claude-token-rehearsal" ] \
  && ok "the Claude account is the stand-in on the secrets volume" || bad "claude-token-rehearsal not on /nido/secrets"

step "7b · signing key"
if TAIL=6 run_block "7b · signing key"; then
  grep -q "^ssh-ed25519 " $T/step.out && ok "the clutch's public signing key is printed, and its signer signs" || bad "no public key printed"
else bad "the signing key step exited non-zero"; fi
mh=/nido/machine/homes/$n
gone container "$P-importing" && ok "the claim an import cut off left was taken over, and let go" || bad "the import left its claim $P-importing, or it could not be asked for"
for d in $(cut -d' ' -f2 $T/projects); do docker exec $P-cli find /nido/code -name node_modules -prune -o -type l \( -lname "$d" -o -lname "$d/*" \) -print; done > $T/old-links 2>/dev/null || true
# one inside a working copy is left and named, unless it is a session's worktree nothing tracks
docker exec -i $P-cli sh -c 'while read -r l; do d=${l%/*}; while [ "$d" != /nido/code ] && [ ! -e "$d/.git" ] && [ ! -e "$d/.jj" ]; do d=${d%/*}; done; [ "$d" != /nido/code ] || echo "$l"; done' < $T/old-links > $T/astray-links || echo "the links could not be looked at" > $T/astray-links
own=$(($(wc -l < $T/old-links) - $(wc -l < $T/astray-links)))
[ "$own" = 0 ] || { grep -q "link(s) inside .* left as they are" $T/import.out && ok "$own link(s) inside working copies left as the repositories have them, and named" || bad "$own link(s) inside working copies lead to the old place, and the import named none"; }
[ -s $T/astray-links ] && bad "links on the code volume still lead to the old place: $(head -3 $T/astray-links | tr '\n' ' ')" || ok "no link outside a working copy leads to a checkout's old place ($(docker exec $P-cli find /nido/code -maxdepth 3 -type l -lname '/nido/code/*' | wc -l | tr -d ' ') lead to one here)"
[ "$(docker exec $P-cli sh -c "nido-keep get nido-ssh-key | ssh-keygen -y -P '' -f /dev/stdin" 2>/dev/null | cut -d' ' -f1,2)" = "$(cut -d' ' -f1,2 "$T/ssh-key.pub")" ] \
  && ok "the ssh key arrived as it was: OpenSSH reads it in the runtime" || bad "OpenSSH does not read nido-ssh-key as nido-keep hands it out: $(docker exec $P-cli sh -c "nido-keep get nido-ssh-key | ssh-keygen -y -P '' -f /dev/stdin" 2>&1 | head -1)"
hc=$(docker exec $P-cli bb -e '(print (get-in (cheshire.core/parse-string (slurp "/nido/user/.claude/settings.json")) ["hooks" "Stop" 0 "hooks" 0 "command"]))' 2>/dev/null || true)
hk="$hc $(docker exec $P-cli sh -c "$hc" 2>&1 || true) "
[ "$hk" = "/nido/user/.claude/hooks/rehearsal.sh hooked " ] && ok "a hook named by the person's home directory runs at the runtime's" || bad "the person's hook in the runtime: $hk"
for d in $(cut -d' ' -f2 $T/projects); do
  w=$(docker exec $P-cli sh -c "test -s $mh/projects.edn || { echo 'no projects.edn'; exit; }; grep -qE '$d(/|\"|$)' $mh/projects.edn && echo named || echo nowhere" 2>&1 || true)
  [ "$w" = nowhere ] && ok "projects.edn names $d nowhere" || bad "projects.edn, asked for $d: $w"
done
docker exec $P-cli sh -c "grep -q claude-token /nido/machine/homes/$n/claude-accounts.edn 2>/dev/null || grep -q rehearsal $mh/claude-accounts.edn" \
  && ok "the account is listed (claude-accounts.edn)" || bad "claude-accounts.edn: $(docker exec $P-cli cat $mh/claude-accounts.edn 2>&1)"
docker exec $P-cli sh -c "test ! -e /nido/user/.claude/.credentials.json && test ! -e /nido/user/.codex/auth.json && test -f /nido/user/.claude/skills/rehearsal/SKILL.md && test -f /nido/user/.claude/CLAUDE.md && test -f /nido/user/.codex/config.toml" \
  && ok "the person's own setup carried (CLAUDE.md, skills, settings; Codex's config), never .credentials.json or auth.json" || bad "agent files on the claude volume"
docker exec $P-cli sh -c "test ! -e /nido/user/.codex/sessions/rehearsal.jsonl && test ! -e /nido/history/codex && test ! -e /nido/history/claude" \
  && ok "Codex's sessions stay on the host, and no ~/.claude or ~/.codex is mounted (decision 5)" || bad "Codex's sessions carried, or an agent directory mounted as history"
cj=$(docker exec $P-cli sh -c 'cat $HOME/.claude.json 2>/dev/null' || true)
case "$cj" in *"/nido/code/"*) ok "~/.claude.json reached the container's own HOME, its paths relocated: $(printf %s "$cj" | head -c 120)";; *) bad "~/.claude.json in the container: $(printf %s "$cj" | head -c 200)";; esac
for p in $(cut -d' ' -f1 $T/projects); do
  [ -d "cutover/$c/$p" ] || continue
  docker exec $P-cli sh -c "cmp -s $mh/projects/$p/session.edn /opt/nido/src/cutover/$c/$p/session.edn" \
    && ok "$p's session.edn is the runtime's declaration" || bad "$p's session.edn was not installed"
done
if [ -d "cutover/$c/playwright-mcp" ]; then
  docker exec $P-cli sh -c "test -f /nido/machine/playwright-mcp/chrome.json && grep -q /nido/machine/playwright-mcp/chrome.json $mh/projects.edn" \
    && ok "the playwright MCP configs are on the machine volume, and $c's projects.edn names them there" || bad "playwright MCP configs"
fi

step "the history: left on the host, exactly its log trees mounted read-only, read through the launcher"
OLDR=${OLDA#launch/jobs/}
hl=$(docker exec $P-cli sh -c 'ls /nido/history' 2>&1 | tr '\n' ' ')
case "$hl" in "jobs runs "|"jobs ") ok "the cli mounts exactly the history trees: $hl";; *) bad "the history in the cli: '$hl' (want jobs runs)";; esac
# each asked so that the container answers in words: an exec that fails says none of them
w=$(docker exec $P-cli sh -c 'test -d /nido/history/jobs || { echo absent; exit; }; touch /nido/history/jobs/.rehearsal-write 2>/dev/null && echo writable || echo readonly' 2>&1 || true)
[ "$w" = readonly ] && ok "the history is read-only" || bad "the history mount reads: $w"
w=$(docker exec $P-cli sh -c 'n=$(find /nido/history -maxdepth 6 | wc -l); c=$(find /nido/history -maxdepth 6 \( -name .credentials.json -o -name auth.json \) | wc -l); echo "$((n)) read, $((c)) credential file(s)"' 2>&1 || true)
case "$w" in "0 read"*|"1 read"*) bad "the history was not read: $w";; *" read, 0 credential file(s)") ok "no credential file under /nido/history: $w";; *) bad "a credential file is reachable under /nido/history: $w";; esac
docker exec $P-cli test -s "/nido/history/jobs/$OLDR/out" && ok "the old Attempt's out is there: /nido/history/jobs/$OLDR/out" || bad "the old Attempt's out is not in the history mount"
w=$(docker exec $P-cli sh -c "test -d '$mh/$OLDA' || { echo 'no record'; exit; }; test -e '$mh/$OLDA/out' && echo copied || echo left" 2>&1 || true)
[ "$w" = left ] && ok "the old Attempt's out was not copied into the runtime" || bad "the old Attempt's out in the runtime: $w"
docker exec $P-cli test -f "$mh/$OLDA/exit" && ok "its record (exit) was carried" || bad "the old Attempt's record was not carried"
kr=$(docker exec $P-cli bb --config /opt/nido/src/bb.edn -e "(require 'nido.platform.launch) (print (count (str (:stdout (nido.platform.launch/kept-record \"$OLDJOB\" 1)))))" 2>/dev/null | tail -1)
[ "${kr:-0}" -gt 0 ] 2>/dev/null && ok "the launcher reads its out from the history ($kr chars): the dashboard's turn transcript" || bad "kept-record read no out from the history: '$kr'"
hm=0; for r in core intake dashboard; do
  docker inspect -f '{{range .Mounts}}{{.Source}}={{.Destination}}:{{.RW}} {{end}}' $P-$r | grep -q "$H/launch/jobs=/nido/history/jobs:false" || { hm=1; bad "$P-$r does not mount $H/launch/jobs read-only"; }
  docker inspect -f '{{range .Mounts}}{{.Source}} {{end}}' $P-$r | tr ' ' '\n' | grep -qx "$H" && { hm=1; bad "$P-$r mounts the whole old home"; }
done
[ $hm = 0 ] && ok "core, intake and dashboard mount exactly the old home's launch/jobs read-only, never the whole home"
docker inspect -f '{{index .Config.Labels "nido.history"}}' $P-core | grep -q "jobs=$H/launch/jobs" && ok "the core carries it in its labels, so an upgrade keeps it" || bad "nido.history label: $(docker inspect -f '{{index .Config.Labels "nido.history"}}' $P-core)"
docker exec $P-cli sh -c "test ! -e /nido/user/.claude/jobs" && ok "Claude Code's background jobs stay on the host" || bad "~/.claude/jobs was carried"

step "the clutch serves its workstreams"
i=0; until cli core:status 2>/dev/null | grep -q "serving:  yes"; do i=$((i+1)); [ $i -gt 100 ] && break; sleep 3; done
cli core:status | grep -q "serving:  yes" && ok "the core serves" || bad "the core does not serve"
i=0; until [ "$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:$PORT/ || true)" = 200 ]; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 3; done
code=$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:$PORT/ || true)
[ "$code" = 200 ] && ok "the dashboard answers on $PORT" || bad "dashboard answered $code"
: > $T/listed
for p in $(cut -d/ -f1 $T/open | sort -u); do cli workstream:list :project $p :all true >> $T/listed || true; done
missing=0
while read -r w; do grep -q "${w#*/}" $T/listed || { missing=$((missing+1)); echo "  | not on the board: $w"; }; done < $T/open
[ $missing = 0 ] && ok "every open workstream ($(wc -l < $T/open | tr -d ' ')) is on the board" \
  || bad "$missing of $(wc -l < $T/open | tr -d ' ') open workstreams are not on the board"

step "the carried command Jobs: the never-started one runs in its relocated directory; the host-ended one keeps its exit"
NEWD=$(docker exec $P-cli sh -c "bb -e '(print (:directory (get (clojure.edn/read-string (slurp \"$mh/projects.edn\")) \"$FIRST_P\")))'" 2>/dev/null)
[ -n "$NEWD" ] || { NEWD="(unread)"; bad "projects.edn in the runtime names no directory of $FIRST_P"; }
i=0; while :; do
  pj=$(probe job "${PEND%/*}" "${PEND##*/}"); ej=$(probe job "${ENDED%/*}" "${ENDED##*/}")
  case "$pj$ej" in *":status :completed"*":status :completed"*) break;; esac
  i=$((i+1)); [ $i -gt 60 ] && break; sleep 5
done
echo "  | pending: $pj"; echo "  | ended:   $ej"
case "$pj" in *":status :completed"*"$NEWD"*) ok "the Job the old core never started ran after the import, in $NEWD";; *) bad "the never-started Job: $pj";; esac
case "$pj" in *"$FIRST_D\""*) [ "$FIRST_D" != "$NEWD" ] && bad "it ran in the old machine's directory";; esac
case "$ej" in *":status :completed"*) case "$ej" in *launcher-gone*) bad "the host-ended Attempt was read as gone with its launcher";; *) ok "the host-ended Attempt's outcome is the exit it wrote (completed, adopted), not launcher-gone";; esac;; *) bad "the host-ended Job: $ej";; esac

if [ "$c" = brian ]; then
  step "brian's GitHub token, onto the scratch clutch's secrets volume alone, by pipe (r8 decision 4)"
  if gh_token | docker exec -i $P-cli bb --config /opt/nido/src/bb.edn nido:runtime:secret:put nido-github 2>&1 | grep -v launcher | grep -q "Stored nido-github"; then
    REALGH=1; ok "the real nido-github is on the scratch clutch's secrets volume (piped; no file, argv or env file)"
    docker exec $P-cli sh -c 'nido-keep get nido-github >/dev/null && test ! -e "$NIDO_HOME/secrets/nido-github"' \
      && ok "on the secrets volume, not the home" || bad "nido-github is not on the secrets volume alone"
  else
    pending "no GitHub token here (gh is not logged in, and none came on fd 3): brian's private fetches cannot be rehearsed"
  fi
fi
if [ "$c" = brian ]; then
  step "9 · services · brian"
  t0=$(date +%s)
  if TAIL=12 run_block "9 · services · brian"; then
    grep -q "^t|t" $T/step.out && ok "brian's PG18 templates seeded by the :refresh in $(( $(date +%s) - t0 ))s" || bad "flyway history: $(tail -2 $T/step.out)"
  else bad_auth "$(cat $T/step.out)" "brian's :refresh failed: $(grep -m1 -E "$AUTH_REFUSED|failed" $T/step.out | head -c 200)"; fi
fi
step "10 · pin"
got=   # the commit the pin sits on, once read
[ -n "$PIN" ] || bad "no PIN to pin (no ~/Code/fukan-pin here: pass FUKAN_PIN=<the Mac pin's commit>)"
if run_block "10 · pin"; then
  got=$(docker exec $P-cli jj -R /nido/code/fukan-pin log -r @- --no-graph -T commit_id 2>/dev/null)
  case "$got" in "$PIN"*) ok "the fukan pin sits on the mothership pin's commit: $got (asked $PIN)";;
    *) bad "the fukan pin sits on '$got', not the mothership pin's $PIN";; esac
  grep -q "fukan pinned at $got" $T/step.out && ok "step 10 said what it pinned: $(grep 'fukan pinned at' $T/step.out)" || bad "step 10 named no pinned commit"
else bad "the fukan pin failed: $(grep -e REFUSED $T/step.out | head -2)"; fi
# run again, it stays on the commit (and makes no second workspace)
if run_block "10 · pin"; then
  again=$(docker exec $P-cli jj -R /nido/code/fukan-pin log -r @- --no-graph -T commit_id 2>/dev/null)
  [ -n "$again" ] && [ "$again" = "$got" ] && ok "step 10 run again keeps the pin on $again" || bad "step 10 run again moved the pin from '$got' to '$again'"
else bad "step 10 run again failed: $(tail -2 $T/step.out)"; fi
# a PIN no repository holds is refused, never pinned at what the copy carried
PIN_KEPT=$PIN; PIN=fedcba9876543210fedcba9876543210fedcba98   # no repository's (all-zero would be jj's root commit)
e=0; run_block "10 · pin" > /dev/null 2>&1 || e=$?; PIN=$PIN_KEPT
if [ $e = 0 ]; then bad "a PIN origin does not hold was pinned"
else grep -q "fukan pin REFUSED" $T/step.out && ok "a commit neither the copy nor origin holds is refused: $(grep -o 'fukan pin REFUSED[^"]*' $T/step.out | head -1 | head -c 120)" || bad "an unknown PIN failed without naming why: $(tail -2 $T/step.out)"
  now=$(docker exec $P-cli jj -R /nido/code/fukan-pin log -r @- --no-graph -T commit_id 2>/dev/null)
  [ -n "$now" ] && [ "$now" = "$got" ] && ok "and the pin did not move" || bad "the refused PIN moved the pin from '$got' to '$now'"; fi
if [ "$c" = brian ]; then
  step "brian's design check through the clutch's fukan (decision 9)"
  t0=$(date +%s)
  docker exec -i $P-cli nido design:check :cwd /nido/code/brian > $T/design.out 2>&1 && e=0 || e=$?
  sed 's/^/  | /' $T/design.out | grep -v launcher | tail -12
  # 0: holds, 1: a violation — both a reading fukan made; 2: undecidable (fukan did not answer)
  # (a docker exec or a bb that failed exits 1 too: the verb's own answer is asked for)
  grep -q -E "design:check (ok|REFUSED) · " $T/design.out || e="$e, no answer of the verb's"
  case $e in 0|1) ok "brian's nido:design:check answered in $(( $(date +%s) - t0 ))s (exit $e: $(grep -o 'design:check.*' $T/design.out | head -1 | head -c 120))";;
    *) bad "brian's design:check could not be decided (exit $e)";; esac
  # brian has no canvas, so its check reads nothing: the readings that matter are the fabric's — a
  # liveness reading, as converging a design runs it, here over one source file and an empty
  # ledger, run as a Job of the clutch through whatever :fukan alias resolves for brian
  docker exec $P-cli sh -c 'echo > /nido/code/.rehearsal-ledger.edn' || bad "the empty ledger the reading is given could not be written"
  t0=$(date +%s)
  # the first reading on an empty cache volume fetches fukan and brian's classpath, and can end
  # unanswered (timed out, or the fetch's output where the reading was due): read again once, on the
  # cache the first filled
  for try in 1 2; do
    lv=$(docker exec $P-cli bb --config /opt/nido/src/bb.edn -e '(eval (:init (:tasks (read-string (slurp "/opt/nido/src/bb.edn"))))) (require (quote nido.design.check)) (let [r (nido.design.check/liveness "brian" "/nido/code/brian" {:ledger ["/nido/code/.rehearsal-ledger.edn"] :facts {} :src ["src/main/brian/server.clj"]})] (prn (update (select-keys r [:status :fukan :cause :error]) :error #(some-> % str (subs 0 (min 300 (count (str %))))))))' 2>&1 | tail -1)
    case "$lv" in *":status :undecidable"*) echo "  | reading $try: $lv (a cold cache: fukan and brian's classpath fetched) — read again";; *) break;; esac
  done
  docker exec $P-cli rm -f /nido/code/.rehearsal-ledger.edn
  case "$lv" in *":status :read"*) ok "a brian fabric (liveness) reading answers in the runtime in $(( $(date +%s) - t0 ))s: $lv";;
    *) bad_auth "$lv" "brian's liveness reading: $lv";; esac
fi
if [ "$c" = mothership ]; then
  docker exec $P-cli sh -c 'test -f /nido/code/brian/.claude/harness.edn || test -d /nido/code/brian/.claude/agents' \
    && ok "brian's checkout is on the code volume at /nido/code/brian" || bad "no /nido/code/brian"
  # the links of the tree being landed (N — the copied ~/Code/nido is the host's checkout, at the
  # main before this landing), each looked up in the runtime
  dang=""; nl=0
  for l in $(cd "$N/.claude" && find agents skills . -maxdepth 1 -type l); do
    t=$(readlink "$N/.claude/$l"); nl=$((nl+1))
    docker exec $P-cli test -e "$t" || dang="$dang $l"
  done
  [ -z "$dang" ] && [ $nl -gt 0 ] && ok "every one of the $nl brian links of nido's harness resolves in the runtime" || bad "dangling harness links ($nl links):$(echo $dang | head -c 300)"
  if [ "$(uname)" = Darwin ]; then
    step "H4 · the desk (into a scratch LaunchAgents directory)"
    (cd "$N" && bb nido:desk:install :clutch "$n" :dir "$T/la") > $T/desk.out 2>&1 && e=0 || e=$?
    sed 's/^/  | /' $T/desk.out | grep -v launcher | tail -6
    [ $e = 0 ] && plutil -lint "$T/la/dev.nido.desk.$n.plist" >/dev/null && grep -q "nido-$n-cli" "$T/la/dev.nido.desk.$n.plist" \
      && ok "the desk's plist names nido-$n-cli and lints" || bad "desk:install"
  fi
fi

step "12 · revive — one casualty given its worktree on the code volume (the rehearsal's code is a clone), then the recipe's revive"
# the clutch's main project first, then the others: a casualty on an open workstream a person
# works in, which is what revive offers (the live home's sessions decide which there are)
: > $T/revivable.out
for proj in $( { [ "$c" = brian ] && echo brian; [ "$c" = mothership ] && echo nido; cut -d' ' -f1 $T/projects; } | awk '!seen[$0]++'); do
  probe revivable $proj > $T/revivable.out || true
  [ -s $T/revivable.out ] && break
done
sed 's/^/  | revivable: /' $T/revivable.out | head -8
set -- $(awk '$1 == $2 { print; exit }' $T/revivable.out)
s=${1:-}; wd=${3:-}
if [ -n "$s" ] && [ "$c" = brian ] && [ -n "${AUTHLESS:-}" ]; then
  # brian's sessions start on brian's classpath, which holds private git deps; the stand-in token
  # cannot fetch them (refused above), so a revived session's REPL would restart until its health wait
  # ends — no reading of the cutover's own. The mothership's rehearsal rehearses revive's bring-up
  # and its offer of a conversation back (decision 5); here neither is rehearsed
  pending "revive of brian/$s is not rehearsed: brian's private deps need a real GitHub token, and none was available here (the mothership's rehearsal revives nido/landing-queue, whose deps are public — not a brian session)"
elif [ -z "$s" ]; then
  echo "  | the copy holds no casualty on an open workstream a person works in: revive has nothing to offer"
  if TAIL=10 run_block "12 · revive"; then
    grep -q "Nothing to revive" $T/step.out && ok "revive ran and offered nothing, as the copy's sessions say (bringing a session back NOT exercised by this copy)" \
      || pending "revive ran, and did not say there was nothing to revive, where no casualty to offer was found: read its lines above"
  else bad "revive exited non-zero with nothing to offer"; fi
else
  cd_=$(dirname "$wd"); case "$cd_" in *-worktrees) cd_=${cd_%-worktrees};; */.worktrees) cd_=$(dirname "$cd_");; esac
  if docker exec $P-cli test -d "$wd"; then ok "the worktree of $proj/$s was carried with CODE: $wd"
  else docker exec $P-cli sh -c "mkdir -p $(dirname "$wd") && git -C $cd_ worktree add -q --detach $wd HEAD" \
    && ok "the worktree of $proj/$s made at $wd (not in CODE)" || bad "worktree for $s"; fi
  # decision 5: a conversation of this session last heard from before the move (a second before the
  # cutover casualty record's :began-at, the export, and after any kernel boot) is offered back —
  # never read as "taken up again since the session was lost", as a kernel-boot comparison read it.
  # A second before the move makes it the worktree's newest conversation unless one of the copied
  # home's own was heard in that second; revive reopens the newest, so the check below pins the
  # seeded one and accepts another only when it is that newer one (r7-sessions N2).
  CONV=$(docker exec $P-cli bb -e "(let [f (first (filter #(re-find #\"/cutover-\" (str %)) (babashka.fs/list-dir \"$mh/casualties\")))
                                         b (:began-at (:boot (clojure.edn/read-string (slurp (str f)))))
                                         t (str (.minusSeconds (java.time.Instant/parse b) 1))
                                         id (str (random-uuid))]
                                     (babashka.fs/create-dirs \"$mh/session-events\")
                                     (spit (str \"$mh/session-events/\" id \".edn\") (str (pr-str {:at t :event :session-start :cwd \"$wd\"}) \"\n\"))
                                     (print id))" 2>/dev/null | tail -1)
  [ -n "$CONV" ] && echo "  | seeded conversation $CONV of $proj/$s, last heard a second before the move" || bad "could not seed a conversation for $proj/$s"
  t0=$(date +%s)
  if TAIL=30 run_block "12 · revive"; then ok "revive ran in $(( $(date +%s) - t0 ))s"; else bad "revive exited non-zero"; fi
  if grep -q "jj could not say whether the worktree is conflicted" $T/step.out; then
    # what jj itself says, run as revive's probe runs it (tasks.nido-session/conflicts-of)
    echo "  | revive could not read $wd's conflicts; jj there says:"
    docker exec -u "$(id -u):$(id -g)" $P-cli sh -c "cd $wd && jj --ignore-working-copy log --no-graph -r '@ & conflicts()' -T change_id; echo exit=\$?" > $T/jjdiag.out 2>&1
    sed 's/^/  |   /' $T/jjdiag.out | tail -6
    if grep -q -E "$MID_WRITE" $T/jjdiag.out; then
      # the rehearsal copies the clutch's checkouts from the live host while its sessions still write
      # them (rsync's exit 24, files vanished, is accepted), and caught this repo's store mid-write:
      # its index names a segment the copy does not hold. The real cutover copies after step 3 has
      # ended every writer, so what follows of bringing it up is no reading of the cutover's own
      pending "$proj/$s's copied jj store was caught mid-write by the copy of the live host (jj: $(grep -m1 -o -E "Failed to load table segment|no head operation|Object [0-9a-f]+ of type [a-z]+ not found|Failed to read [a-z ]+" $T/jjdiag.out)) — bringing $proj/$s up is not rehearsed by this copy"
      LIVECOPY=$s
    fi
  fi
  if [ -n "$CONV" ]; then
    if grep -q "$s: conversation taken up again since the session was lost" $T/step.out; then
      bad "revive read $CONV, last heard before the move, as taken up again since"
    elif grep -q "$s: asked the desk for a tab" $T/step.out; then
      ok "revive does not read a conversation from before the move as taken up again"
    else bad "revive said nothing of $proj/$s's conversation"; fi
    OFFERED=$(grep -o "$s: asked the desk for a tab .*nido work :resume [0-9a-f-]*" $T/step.out | head -1 | sed 's/.*nido work :resume //')
    if [ "$OFFERED" = "$CONV" ]; then
      ok "revive offers $proj/$s's seeded conversation back: $(grep -o "$s: asked the desk for a tab.*" $T/step.out | head -1 | head -c 160)"
    elif [ -n "$OFFERED" ]; then
      # another conversation was offered: right only when it is a newer one of this worktree's, heard
      # after the seeded one and before the move
      NEWER=$(docker exec $P-cli bb -e "(let [ev (fn [id] (try (map clojure.edn/read-string (remove clojure.string/blank? (clojure.string/split-lines (slurp (str \"$mh/session-events/\" id \".edn\"))))) (catch Exception _ nil)))
                                              last-at (fn [id] (some->> (ev id) (keep :at) (map #(java.time.Instant/parse (str %))) seq (reduce #(if (.isAfter %2 %1) %2 %1))))
                                              a (last-at \"$OFFERED\") b (last-at \"$CONV\")]
                                          (print (boolean (and a b (.isAfter a b)))))" 2>/dev/null | tail -1)
      [ "$NEWER" = true ] \
        && ok "revive offers $proj/$s's newest conversation back ($OFFERED, heard after the seeded $CONV)" \
        || bad "revive offered $OFFERED, not the seeded $CONV nor a newer one of $wd"
    else
      bad "revive offered no resume of $CONV: $(grep "    $s:" $T/step.out | head -2)"
    fi
  fi
  # the session the copy caught mid-write alone: its bring-up is no reading of the cutover's own; any
  # other session (the memory budget's first up, below) keeps its own PASS/FAIL (round 7, cutover N2)
  bad_up() { if [ -n "${LIVECOPY:-}" ] && [ "$s" = "$LIVECOPY" ]; then pending "(the live copy above) $*";
             elif [ -z "${REALGH:-}" ] && grep -q -E "$AUTH_REFUSED" $T/step.out 2>/dev/null; then
               pending "(a private fetch needs a real GitHub token, and none was available here to put on the scratch clutch's secrets volume) $*";
             else bad "$*"; fi; }
  if grep -q "could not be brought up" $T/step.out; then
    # as the recipe says: a first boot on the empty cache volume can outlast its health wait; the
    # session is still owed, and the step run again brings it up
    echo "  | the first boot did not come up in time: step 12 run again, as the recipe says"
    TAIL=30 run_block "12 · revive" || true
  fi
  if grep -q "resumable *$proj/$s .*over the memory budget" $T/step.out; then
    # revive admits the newest work first under the fleet's memory budget and names the rest
    # resumable, each with the way to bring it back: check the first it brought up instead
    up1=$(grep -o "Session $proj/[^ ]* is up" $T/step.out | head -1 | sed "s|Session $proj/||; s| is up||")
    ok "revive left $proj/$s resumable over the memory budget, naming its :only ($(grep -c 'resumable .*over the memory budget' $T/step.out) so named), and brought up the newest first"
    [ -n "$up1" ] && s=$up1
  fi
  if grep -q "Session $proj/$s is up" $T/step.out; then ok "revive brought up $proj/$s"
  else bad_up "revive did not bring up $proj/$s: $(grep -m1 'could not be brought up' $T/step.out)"; fi
  sid=$(docker ps --filter "label=nido.clutch=$C" --format '{{.Names}}' | grep "^$P-$proj-$s" | grep -v -e "-pg\$" -e "document-service" | head -1)
  [ -n "$sid" ] && ok "$proj/$s runs as $sid" || bad_up "no session container for $proj/$s"
  if [ "$proj" = brian ]; then
    i=0; until b=$(curl -s -o $T/app.html -w '%{http_code}' -H "Host: $s.brian.localhost:$PORT" http://127.0.0.1:$PORT/); case "$b" in 2*|3*) true;; *) false;; esac; do i=$((i+1)); [ $i -gt 120 ] && break; sleep 10; done
    case "$b" in 2*|3*) ok "brian's app answers $b through $s.brian.localhost:$PORT";; *) bad_up "brian's app answered $b: $(head -c 200 $T/app.html)";; esac
  else
    grep -q "repl: healthy on $sid:" $T/step.out && ok "nido/$s's nREPL is healthy in $sid ($(grep -o 'repl: healthy on [^ ]* in [0-9]* ms' $T/step.out | head -1))" \
      || bad_up "nido/$s's nREPL was not reported healthy"
  fi
fi

step "7 again · a run of the import after it moved the home in resumes (decision 10)"
t0=$(date +%s)
if TAIL=12 run_block "7 · import · $c"; then
  grep -q "resuming after the move" $T/step.out && ok "the import run again resumed after the move in $(( $(date +%s) - t0 ))s, copying nothing again" \
    || bad "the import run again did not say it resumed"
  grep -q "runtime:import · copying\|runtime:import · streaming" $T/step.out && bad "the resumed import copied or streamed again" || ok "nothing copied or streamed again"
else bad "the import run again failed: $(grep -i refused $T/step.out | head -2)"; fi
i=0; until cli core:status 2>/dev/null | grep -q "serving:  yes"; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 3; done
cli core:status | grep -q "serving:  yes" && ok "the core serves after the resumed import" || bad "the core does not serve after the resumed import"

step "history:drop · the clutch stops reading its history (decision 6)"
dropb=$(awk '/^```sh$/ { inb = 1; b = ""; next } inb && /^```/ { inb = 0; if (b ~ /nido:runtime:history:drop/) { print b; exit } ; next } inb { b = b $0 "\n" }' docs/reference/cutover.md | sed 's/ *#.*$//')
[ -n "$dropb" ] || bad "docs/reference/cutover.md has no history:drop block"
echo "  \$ $dropb" | head -2
set +e; eval "$(printf '%s' "$dropb" | sed 's/:clutch "\$n"/:clutch "$n" :names [runs]/')" > $T/drop.out 2>&1; e=$?; strict
sed 's/^/  | /' $T/drop.out | tail -8
[ $e = 0 ] && grep -q "no longer reads runs" $T/drop.out && ok "dropped runs" || bad "history:drop :names [runs] failed (exit $e)"
hl=$(docker exec $P-cli sh -c 'ls /nido/history' 2>&1 | tr '\n' ' ')
case "$hl" in "jobs ") ok "the cli reads jobs alone now: $hl";; *) bad "after dropping runs the history is '$hl'";; esac
lb=$(docker inspect -f '{{index .Config.Labels "nido.history"}}' $P-core 2>&1 || true)
case "$lb" in *runs=*) bad "the core's label still names runs";; *jobs=*) ok "the core's label names runs no more, so an upgrade does not bring it back";; *) bad "the core's label after the drop: '$lb'";; esac
i=0; until cli core:status 2>/dev/null | grep -q "serving:  yes"; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 3; done
cli core:status | grep -q "serving:  yes" && ok "the core serves again on what it reads" || bad "the core does not serve after the drop"
set +e; eval "$dropb" > $T/drop.out 2>&1; e=$?; strict
sed 's/^/  | /' $T/drop.out | tail -4
w=$(docker exec $P-cli sh -c 'test -e /nido/history && echo there || echo gone' 2>&1 || true)
[ $e = 0 ] && grep -q "runtime:history:drop ok" $T/drop.out && [ "$w" = gone ] && ok "all of it dropped: nothing of the old home is mounted" || bad "after dropping all of it (exit $e) /nido/history reads: $w"
kr=$(docker exec $P-cli bb --config /opt/nido/src/bb.edn -e "(require 'nido.platform.launch) (print (count (str (:stdout (nido.platform.launch/kept-record \"$OLDJOB\" 1)))))" 2>/dev/null | tail -1)
[ "$kr" = 0 ] && ok "the old Attempt's out reads as absent, not an error" || bad "kept-record after the drop: '$kr'"

if [ -n "$SID" ]; then
  step "the conversation resumes from its relocated directory"
  out=$(docker exec -i -e CLAUDE_CODE_OAUTH_TOKEN $P-cli sh -c "d=$mh/sessions/nido/rehearse; mkdir -p \$d && cd \$d && claude -p --resume $SID 'What word did I ask you to remember? Answer with the word alone.'" 2>&1 || true)
  case "$out" in
    *[Hh]eliotrope*) ok "claude --resume recalls it";;
    *"hit your"*limit*) pending "the account's usage limit refused the resume: $(echo "$out" | tail -1)";;
    *) bad "resume answered: $(echo "$out" | tail -2)";;
  esac
fi

step "the way back as written: down, every volume kept (r9 decision 5)"
# what only the runtime holds by now: a commit no remote has and an edit no command has seen, each in
# a checkout of this script's own on the code volume
WBDIR=/nido/code/wayback
docker exec $P-cli sh -c "set -e; export GIT_AUTHOR_NAME=r GIT_AUTHOR_EMAIL=r@r GIT_COMMITTER_NAME=r GIT_COMMITTER_EMAIL=r@r
  git init -q $WBDIR; cd $WBDIR; echo one > committed; git add committed; git commit -qm 'an unpushed commit'; echo two > edited" > $T/wbseed.out 2>&1 \
  && ok "an unpushed commit and an uncommitted edit are on the code volume alone" || bad "seeding the way back's checkout: $(tail -1 $T/wbseed.out)"
# a repository with no commit yet, and two whose directories flatten to one bundle's name
docker exec $P-cli sh -c "set -e; export GIT_AUTHOR_NAME=r GIT_AUTHOR_EMAIL=r@r GIT_COMMITTER_NAME=r GIT_COMMITTER_EMAIL=r@r
  git init -q /nido/code/wbnew; echo fresh > /nido/code/wbnew/first
  for d in wb-twin wb/twin; do mkdir -p /nido/code/\$d; cd /nido/code/\$d; git init -q; echo \$d > who; git add who; git commit -qm twin; done" > $T/wbseed2.out 2>&1 \
  && ok "a repository with no commit, and two of one bundle's name, are on the code volume alone" || bad "seeding them: $(tail -1 $T/wbseed2.out)"
# an edit git was told not to look for, and a session's worktree six directories deep
docker exec $P-cli sh -c "set -e; export GIT_AUTHOR_NAME=r GIT_AUTHOR_EMAIL=r@r GIT_COMMITTER_NAME=r GIT_COMMITTER_EMAIL=r@r
  git init -q /nido/code/wbdeep; cd /nido/code/wbdeep; echo one > conf; git add conf; git commit -qm one; mkdir -p ../wbdeep-worktrees/feat/a/b/c
  git worktree add -q ../wbdeep-worktrees/feat/a/b/c/s1 -b s1; echo late > ../wbdeep-worktrees/feat/a/b/c/s1/deep; git update-index --assume-unchanged conf; echo hidden > conf" > $T/wbseed3.out 2>&1 \
  && ok "an edit hidden by a git flag, and a deep worktree's, are on the code volume alone" || bad "seeding them: $(tail -1 $T/wbseed3.out)"
# read before anything goes: this clutch's volumes, the declared services' data among them
own_volumes | sort > $T/vols.before
sed 's/^/  | volume /' $T/vols.before
e=0; run_block "back · down" || e=$?
[ $e = 0 ] && none_left && ok "the way back took the clutch down" || bad "the way back's down exited $e, or left containers (or they could not be listed)"
[ -s $T/vols.before ] && docker info > /dev/null 2>&1 && own_volumes | sort | cmp -s - $T/vols.before && ok "and removed none of its volumes" || bad "volumes changed: $(own_volumes | sort | comm -3 - $T/vols.before | tr '\n' ' ')"
grep -q '^sha256:' "$X-back/image" 2>/dev/null && ok "it noted the release image it ran: $(cut -c1-19 "$X-back/image")" || bad "no image noted in $X-back/image"

step "the way back · the code and the records out"
e=0; TAIL=40 run_block "back · code" || e=$?
# every one not taken, whole: run_block shows the tail alone. The closing note names the word too, and
# is no checkout.
grep '^NOT TAKEN · ' $T/step.out > $T/not-taken || true
sed 's/^/  | /' $T/not-taken
read_=$(sed -n 's/^code-out: read \([0-9]*\) jj workspace(s).*/\1/p' $T/step.out)
[ "${read_:-0}" -gt 0 ] && ok "$(grep '^code-out: read ' $T/step.out)" || bad "the code out read no jj workspace: $(tail -1 $T/step.out)"
# the second of the two twins is not written over the first: named, with how to take it alone
grep "is another repository's, which it would replace" $T/not-taken > $T/twin || true
if [ "$(wc -l < $T/twin | tr -d ' ')" = 1 ] && grep -q '/wb[-/]twin' $T/twin; then
  ok "of two repositories of one bundle's name the second is named, not written over the first"; grep -vxF "$(cat $T/twin)" $T/not-taken > $T/not-taken.rest || true; mv $T/not-taken.rest $T/not-taken
else bad "the two of one bundle's name: $(cat $T/twin)"; fi
# the copy is of a live host, whose sessions write their checkouts while it is taken: one caught so is
# no reading of the cutover's own. That is told by what jj says of it, and any other cause fails.
grep -v -E "$MID_WRITE" $T/not-taken > $T/not-taken.other || true
if [ $e != 1 ]; then bad "the code out exited $e, one repository not taken"
elif [ ! -s $T/not-taken ] && [ "${read_:-0}" = 0 ]; then bad "no checkout on the code volume was read"
elif [ ! -s $T/not-taken ]; then ok "every other checkout on the code volume was read"
elif [ -s $T/not-taken.other ]; then
  bad "$(wc -l < $T/not-taken.other | tr -d ' ') checkout(s) not taken for a cause that is not the live copy's: $(sed 's/^[^:]*: //' $T/not-taken.other | sort | uniq -c | sort -rn | head -3 | tr -s ' ' | tr '\n' ';')"
else pending "$(wc -l < $T/not-taken | tr -d ' ') checkout(s) of the live copy were caught mid-write, each named above"; fi
git init -q --bare $T/wb.git && git --git-dir=$T/wb.git fetch -q "$X-back/wayback.bundle" '+refs/heads/*:refs/heads/from-runtime/*' 2>/dev/null || true
wb=$(for r in $(git --git-dir=$T/wb.git for-each-ref --format='%(refname)' 2>/dev/null); do git --git-dir=$T/wb.git ls-tree -r --name-only $r; done | sort -u | tr '\n' ' ')
[ "$wb" = "committed edited " ] && ok "the unpushed commit and the uncommitted edit came out in wayback.bundle" || bad "wayback.bundle holds '$wb'"
git init -q --bare $T/wn.git && git --git-dir=$T/wn.git fetch -q "$X-back/wbnew.bundle" '+refs/heads/*:refs/heads/x/*' 2>/dev/null || true
wn=$(for r in $(git --git-dir=$T/wn.git for-each-ref --format='%(refname)' 2>/dev/null); do git --git-dir=$T/wn.git ls-tree -r --name-only $r; done | tr '\n' ' ')
[ "$wn" = "first " ] && ok "the repository with no commit came out with its file" || bad "wbnew.bundle holds '$wn'"
git init -q --bare $T/wd.git && git --git-dir=$T/wd.git fetch -q "$X-back/wbdeep.bundle" '+refs/heads/*:refs/heads/x/*' 2>/dev/null || true
wd=$(for r in $(git --git-dir=$T/wd.git for-each-ref --format='%(refname)' 2>/dev/null); do git --git-dir=$T/wd.git show $r:conf 2>/dev/null; git --git-dir=$T/wd.git show $r:deep 2>/dev/null || true; done | sort -u | tr '\n' ' ')
[ "$wd" = "hidden late one " ] && ok "the hidden edit and the deep worktree's came out" || bad "wbdeep.bundle holds '$wd'"
echo "back · records" >> "$T/blocks.run"
recb=$(cutover_block "back · records" | sed "s/nido-machine:/$P-machine:/")   # the rehearsal's machine volume
e=0; eval "$recb" > $T/records.out 2>&1 || e=$?
[ $e = 0 ] && [ -n "$(ls -A "$X-back/projects" 2>/dev/null)" ] && ok "the home's records came out: $(ls "$X-back/projects" | tr '\n' ' ')" || bad "the records out exited $e: $(tail -1 $T/records.out)"

step "the way back · the removal: every volume of the clutch gone (r9 decision 7), then step 7 on the old export refused"
# the old export kept aside: a person who kept one and runs step 7 again must be refused
cp -Rp "$X" "$X.kept"
e=0; run_block "back · remove" || e=$?
grep ": left" $T/step.out | sed 's/^/  | /' || true
[ $e = 0 ] && [ ! -e "$X" ] && ok "the clutch's volumes and the old export removed" || bad "the removal exited $e"
# in a real clutch nido-machine, nido-claude and nido-cache stay; the rehearsal's are named for its
# clutch alone (NIDO_RUNTIME_VOLUMES), so here the removal takes every one
own_volumes | sort > $T/vols.after
sed 's/^/  | left: /' $T/vols.after
[ -s $T/vols.before ] && [ ! -s $T/vols.after ] && ok "no volume of the clutch is left, of the $(wc -l < $T/vols.before | tr -d ' ') it had" \
  || bad "volumes left, of the $(wc -l < $T/vols.before | tr -d ' ') it had: $(tr '\n' ' ' < $T/vols.after)"
mv "$X.kept" "$X"
e=0; TAIL=6 run_block "7 · import · $c" || e=$?
[ $e != 0 ] && grep -q "records its home as moved in, but the runtime's machine volume holds no home" $T/step.out \
  && grep -q "then step 3 again" $T/step.out \
  && ok "step 7 on the old export is refused, naming a retire and a fresh export as the way out" \
  || bad "step 7 on the old export after the way back: exit $e · $(grep -v 'nido launcher' $T/step.out | tail -2 | tr '\n' ' ')"
none_left && ok "and nothing of the clutch was brought up again" \
  || bad "the refused import left containers, or they could not be listed: $(docker ps -a --filter label=nido.clutch=$n --format '{{.Names}}' | tr '\n' ' ')"

# every `# cutover` block of the recipe this run did not run, with why
echo
sed -n 's/^ *# cutover //p' docs/reference/cutover.md > $T/blocks.all
while IFS= read -r id; do
  grep -qxF "$id" "$T/blocks.run" && continue
  case "$id" in
    "1 · checkout") why="the rehearsal's checkout is this working tree, whose commit has not landed; verify-cutover-blocks.sh runs it";;
    "2 · image"|"2 · name") why=; [ -n "${IMAGE:-}" ] && why="IMAGE names a release built elsewhere";;
    "6 · another machine") why="the rehearsal has one machine; verify-cutover-blocks.sh runs it";;
    "1 · brian · mothership"|"7 · import · mothership"|"7 · import · brian"|"9 · services · brian") case "$id" in *" · $c") why=;; *) why="it is the other clutch's: this is $c; a rehearsal on a copy of that one runs it";; esac;;
    "14 · resume") why="the copy's intake stays halted: it must fire nothing; verify-verbs.sh, part cli, runs it";;
    *) why=;;
  esac
  if [ -n "$why" ]; then echo "  NOT RUN  # cutover $id: $why"
  else bad "# cutover $id was not run, and no reason for that is written here"; fi
done < $T/blocks.all
echo
DONE=1; echo "verify-cutover ($c → $n): $pass passed, $fail failed, $pend pending"
[ $fail = 0 ]
exit
}
