#!/bin/sh
# the run's first line names the tree it runs on (dev/runtime/tree-id.sh; TREE_ROOT, else SRC, else this script's checkout, else $PWD)
_tr=${TREE_ROOT:-${SRC:-$(cd "$(dirname "$0")/../.." 2>/dev/null && pwd)}}; [ -f "$_tr/dev/runtime/tree-id.sh" ] || _tr=$PWD
if [ -f "$_tr/dev/runtime/tree-id.sh" ]; then . "$_tr/dev/runtime/tree-id.sh"; tree_line "$_tr"; else echo "tree unknown (no dev/runtime/tree-id.sh under $_tr)"; fi
. "$_tr/dev/runtime/images.sh"  # image_build, image_failed
. "$_tr/dev/runtime/presence.sh"  # which sessions are up, as the core records it
. "$_tr/dev/runtime/builder.sh"  # builder_agrees
. "$_tr/dev/runtime/turn-account.sh"  # the Claude account a turn runs under, made-up accounts and a stand-in
. "$_tr/dev/runtime/hold.sh"  # hold: a brian that did not come up, repaired in the same run
# nido's sessions in its runtime, verified on one machine, in a throwaway clutch whose containers,
# volumes, networks and images are all named nido-<CLUTCH>* (CLUTCH, default build-l; or
# nido-session-demo*, its session image):
#   a small git project declares a Postgres service (a per-session database cloned from a template,
#   owned by a role of its own without CREATEROLE), a :session process (a bb nREPL), an :eval service
#   (an HTTP app started on that nREPL), :config and a session image of its own; session up from the
#   cli — which reaches no runtime, so through the core — clones its database, renders its config and
#   brings its services up healthy; a second session's migration is invisible to the first; the app
#   answers through the dashboard's <session>.<project>.localhost routing from the host — a reverse
#   proxy: a redirect the app builds from its Host names the session's URL, Via/Date and a WebSocket
#   handshake's subprotocol reach it; a recovery-like run's Job resets the session its payload names,
#   brings a probe of it up and destroys it, and is refused on another; `nido shell`
#   runs a command in the session's container; a unit-turn-like Job in the session's worktree runs in
#   the session's image and reaches its nREPL and app by name; down stops the container and keeps it;
#   destroy releases the database and removes the container and the worktree; every session verb
#   runs in a verb container, none left running; a session starts from the dashboard's container; a
#   provision that fails halfway is undone and the next up provisions again; a core restart during a
#   background bring-up leaves it to finish; a :refresh step runs
#   as a Job in the session image; the briefing gives the REPL's host and every export, and the
#   postgres MCP the session's own database; the clutch's GitHub token, carried in from the host's
#   `gh auth token` on stdin, lets a Job and a session read a private repository by its ssh URL,
#   with git and with jj; the project's Postgres runs by the content id its tag first resolved to,
#   and a later retag changes nothing; a jj project's session up leaves `jj st` clean though nido
#   wrote .claude/settings.local.json into it; a release that fails part-way stays owed, refuses the
#   next provision while it still fails and is paid by the one after; a destroy asked while an up is
#   queued in admission waits behind it and stays done; a session container stopped with no word to
#   nido (a daemon restart) is held as a casualty, and its up (what revive runs) takes host admission;
#   a session image is built told its TARGETARCH (the runtime's arch); the briefing's own REPL command,
#   read from the rendered file, answers in the session's shell and in a unit-turn-like Job; the census
#   loads the dashboard's pages and a browser loads pages of a session's app, each checked by its status
#   and what it shows; a push the project's own commit-msg hook rejects is refused by the gate Claude
#   Code runs, and nothing reaches the remote; a credential stored while sessions run is named with
#   them, reaches a session at its next down and up, and is written by no session hook; a session's
#   preview opens under a host name on the dashboard's published port; nothing is left behind.
#   Before any of it and before the GitHub token, with two MADE-UP Claude accounts and a stand-in for
#   claude: a turn and an agent call run under the account they name, a refused account is spent and the
#   next turn takes the other, over a core restart too; both accounts are gone before the token comes.
#   TURN_ACCOUNT_ONLY=1 runs that alone, on no token of anybody's.
# With BRIAN=<checkout> (a brian checkout, read only) it then brings brian up for real from the cutover
# declaration in CUTOVER (default this checkout's cutover/brian/brian) with an empty template —
# Flyway builds the schema at the app's boot — its document-service built from DOCSVC (a
# document-service checkout, read only; default ~/Code/document-service) at the pinned commit: its
# REPL up and its app answering through the routing — a redirect of its own naming the session's
# URL — its node built for the runtime's arch, its private git deps fetched inside the runtime through the clutch's GitHub token, its
# Playwright MCP answering in b1's container in each browser, and `nido test` from a unit-turn-like
# Job running its Checks job as a CI Job through the CI gate (CI_FROM_SESSION=1: `nido run` from b1).
# With BRIAN_PATCH=<file> that patch of brian is applied to b1's checkout first, and brian's stack-lock
# suite must then pass in a container of its own, its launcher killed leaving none.
# FULL_CI=1 (with BRIAN) then runs the whole `bb ci`, eight jobs, from b1: it needs a builder that
# refuses the host's network (cutover H1) and a machine with room for brian's stacks.
# COSTS_OUT=<file> (with BRIAN) then measures the :session-start cost by COST_SAMPLES fresh brian
# sessions (default 2), says the two containers' parts of each sample, and writes the table there.
# D6_HOLD=<dir> (with BRIAN) holds the run where brian does not come up, so that its declaration can be repaired
# and tried again on the same clutch, for an hour in all (dev/runtime/hold.sh).
# Run from the checkout: sh dev/runtime/verify-sessions.sh   (KEEP=1 leaves everything up)
# The GitHub token is the host's `gh auth token`; over ssh, pipe it in on fd 3 instead:
#   gh auth token | ssh <host> 'cd <copy> && TOKEN_FD3=1 sh -c "exec 3<&0 </dev/null; exec sh dev/runtime/verify-sessions.sh"'
#   (the redirections inside `sh -c`: a remote login shell that is zsh reads `3<&0 </dev/null` on its own
#   command line as MULTIOS and leaves fd 3 empty)
# (CLUTCH names the throwaway clutch, default build-l.)
set -eu
cd "$(dirname "$0")/../.."
{ # read whole before any of it runs
C=${C:-${CLUTCH:-build-l}}
P=nido-$C
UIDGID="$(id -u):$(id -g)"
PORT=${PORT:-18897}
R1=nido:${C}1
VOLS="machine=$P-machine,code=$P-code,claude=$P-claude,cache=$P-cache"
# the zone the clutch runs in: one no host of ours is in, without summer time, so what reads it is seen to
ZONE=Asia/Tokyo; ZSAYS="JST +0900"
T=$(mktemp -d)
pass=0; pend=0; fail=0
ok()  { pass=$((pass+1)); echo "  PASS  $*"; }
bad() { fail=$((fail+1)); echo "  FAIL  $*"; }
pending() { pend=$((pend+1)); echo "  PENDING  $*"; }
# a suite this script runs, kept whole, red or green, past the scratch it ran in: $LOGS
LOGS=${LOGS:-${TMPDIR:-/tmp}/nido-build-logs}
keep() { # <name> <file>
  mkdir -p "$LOGS" && cp "$2" "$LOGS/$1.log" && echo "  | the whole output: $LOGS/$1.log"; }
step() { STEP="$*"; echo; echo "== $*"; }

nido() { v=$1; shift; docker exec -i "nido-$C-cli" bb --config /opt/nido/src/bb.edn "nido:$v" "$@"; }
forget_account() { nido container:token:remove "$1"; }  # turn-account.sh's made-up ones
in_cli() { docker exec -i "nido-$C-cli" sh -c "$1"; }
# `nido shell` as people run it: the very `nido` function docs/reference/runtime.md asks them to install (zsh)
sed -n '/^nido() {/,/^}/p' docs/reference/runtime.md > $T/nido-fn.zsh
nido_shell() { NIDO_RUNTIME_CLUTCH=$C zsh -c '. "$0"; nido shell "$@"' $T/nido-fn.zsh "$@"; }
# the runtime's raw socket: only ever beside an image named by its content id (round 11, decision 1)
idof() { docker image inspect -f '{{.Id}}' "$1"; }
boot() { img=$(idof "$1"); shift; docker run --rm -v /var/run/docker.sock:/var/run/docker.sock "$img" bb --config /opt/nido/src/bb.edn "$@"; }
probe() { c=$1; shift; docker exec $c bb --config /opt/nido/src/bb.edn /opt/nido/src/dev/runtime/probe.clj "$@" 2>&1 | grep -v "nido launcher"; }
status() { nido core:status 2>&1 | grep -v "nido launcher"; }
psql_pg() { docker exec $P-demo-pg psql -U user -d postgres -tAc "$1"; }
# a session's database id: one name to one id (decision 8), `<name>_<8 hex of its SHA-256>`
sid() { printf '%s_%s' "$1" "$(printf '%s' "$1" | shasum -a 256 2>/dev/null | cut -c1-8 || printf '%s' "$1" | sha256sum | cut -c1-8)"; }
running() { r=$(docker inspect -f '{{.State.Running}}' "$1" 2>/dev/null) && echo "$r" || echo missing; }

clear_clutch() {
  ids=$(docker ps -aq --filter label=nido.clutch=$C); [ -n "$ids" ] && docker rm -f $ids >/dev/null 2>&1 || true
  # what carries no label of the clutch's goes by its exact name: a prefix is a longer clutch's too
  for x in gate ci-gate signer gate-prev ci-gate-prev signer-prev locker; do docker rm -f -v "$P-$x" >/dev/null 2>&1 || true; done
  for v in machine code claude cache ctl secrets signer signer-key demo-pg-data brian-pg-data brian-document-service-data; do docker volume rm -f $P-$v >/dev/null 2>&1 || true; done
  docker network rm $P $P-api $P-ci >/dev/null 2>&1 || true
}
# each release goes with its anchor, nido-pin:<id> (nido.platform.runtime/pin-image), which every
# container and session-image build of it names it by
drop_releases() {
  PINS=""
  for r in $R1 nido:${C}2; do
    id=$(docker image inspect -f '{{.Id}}' $r 2>/dev/null) || continue
    PINS="$PINS nido-pin:${id#sha256:}"; docker image rm "nido-pin:${id#sha256:}" >/dev/null 2>&1 || true
  done
  docker image rm $R1 nido:${C}2 $P-toolchain:latest >/dev/null 2>&1 || true
}
# the session and census images built FROM this run's releases (they inherit its NIDO_RELEASE),
# and the anchors nido pinned them by (nido-pin:<id>), by tag — never another clutch's, which may be
# building beside this one
built_images() {
  docker images --format '{{.Repository}}:{{.Tag}}' | grep -E '^nido-(session-[a-z0-9-]+|census|pin):' | while read -r i; do
    case "$(docker image inspect -f '{{range .Config.Env}}{{println .}}{{end}}' "$i" 2>/dev/null)" in
      *"NIDO_RELEASE=${C}1"*|*"NIDO_RELEASE=${C}2"*) echo "$i";;
    esac
  done
}
drop_built_images() { for i in $(built_images); do docker image rm "$i" >/dev/null 2>&1 || true; done; }
# the run's own tag of its Postgres image, and the nido-ref record nido made of it
drop_pg_tag() {
  docker image rm "nido-ref:$(printf '%s' "$P-pgimg:18" | (shasum -a 256 2>/dev/null || sha256sum) | cut -c1-12)" >/dev/null 2>&1 || true
  docker image rm $P-pgimg:18 >/dev/null 2>&1 || true
}
cleanup() {
  [ "${KEEP:-}" = 1 ] && { echo "KEEP=1: left up"; return; }
  clear_clutch
  drop_releases
  drop_built_images
  drop_pg_tag
  rm -rf "$T"
}
trap 'e=$?; [ -n "${DONE:-}" ] || { echo; echo "  FAIL  died (exit $e) at the step: ${STEP:-before the first}"; }; cleanup' EXIT

step "images ($(uname -m)): the toolchain and this checkout's release"
t0=$(date +%s)
image_build --label nido.build=$P -t $P-toolchain:latest resources/runtime || { image_failed "the toolchain"; exit 1; }
image_build --label nido.build=$P -f resources/runtime/release.Dockerfile --build-arg BASE=$P-toolchain:latest \
  --build-arg COMMIT=${C}1 -t $R1 . || { image_failed $R1; exit 1; }
ok "$R1 built in $(( $(date +%s) - t0 ))s"

step "a throwaway clutch"
clear_clutch
boot $R1 nido:runtime:up :clutch $C :user $UIDGID :port $PORT :volumes $VOLS :zone $ZONE > $T/up.out 2>&1 || true
i=0; until status | grep -q "serving:  yes"; do i=$((i+1)); [ $i -gt 100 ] && break; sleep 3; done
status | grep -q "serving:  yes" && ok "the core serves" || { bad "the core does not serve: $(cat $T/up.out)"; exit 1; }
set +e  # from here every check reports, and the run goes on to the teardown
# the fukan pin every clutch holds on its code volume (the release's :fukan alias names it)
FUKAN=${FUKAN_SRC:-$( [ -d "$HOME/Code/fukan-pin" ] && echo "$HOME/Code/fukan-pin" || echo "$HOME/Code/fukan")}
COPYFILE_DISABLE=1 tar -C "$FUKAN" --exclude ./.jj --exclude ./.git --exclude ./.cpcache -cf - . | in_cli 'mkdir -p /nido/code/fukan-pin && tar -C /nido/code/fukan-pin -xf - 2>/dev/null'
in_cli 'test -f /nido/code/fukan-pin/deps.edn' && ok "the clutch holds the fukan pin" || bad "no fukan pin on the code volume"

# before the GitHub token, so no made-up account is ever beside a person's credential
[ "${BRIAN_ONLY:-}" = 1 ] || turn_account_steps
[ -z "$ACCT_LEFT" ] || { echo "  a made-up account may be left in the clutch: ended here, no person's token was read"; exit 1; }
# TURN_ACCOUNT_ONLY=1: only that, so no credential of a person's is read or needed; the clutch goes
if [ "${TURN_ACCOUNT_ONLY:-}" = 1 ]; then DONE=1; echo; echo "$(uname -n) $(uname -m): $pass passed, $fail failed, $pend pending; only the made-up accounts' steps were run"; [ "$fail" = 0 ]; exit; fi

step "the clutch's GitHub token, carried in from the host on stdin"
# never printed, never in an argv: gh writes it to the pipe, the cli reads it from stdin
# TOKEN_FD3=1: it is read from fd 3 instead — over ssh, the token the person's own machine piped in
gh_token() { if [ "${TOKEN_FD3:-}" = 1 ]; then cat <&3; else gh auth token 2>/dev/null; fi; }
if gh_token | nido runtime:secret:put nido-github 2>&1 | grep -v launcher | grep -q "Stored nido-github"; then
  ok "nido-github stored in the clutch's file backend"
else
  bad "the GitHub token was not stored (is gh logged in here?)"
fi
in_cli 'nido-keep get nido-github >/dev/null && test ! -e "$NIDO_HOME/secrets/nido-github"' && ok "on the secrets volume, not the home" || bad "nido-github is not on the secrets volume: $(in_cli 'nido-keep list; ls -l $NIDO_HOME/secrets 2>&1')"

# BRIAN_ONLY=1 (with BRIAN): only the clutch and brian, for a re-run of brian alone
if [ "${BRIAN_ONLY:-}" != 1 ]; then
step "a small git project with declared services"
in_cli 'set -e; g="git -c user.name=nido -c user.email=nido@localhost"
  git init -q --bare -b main /nido/code/demo-origin.git
  mkdir -p /nido/code/demo && cd /nido/code/demo && git init -q -b main
  # what its bring-up writes is no work of a session: a destroy refuses a git worktree with new files not ignored
  printf "%s\n" local.edn .nrepl-port .setup-ran .refreshed .verify-go > .gitignore
  echo "demo project" > README && $g add README .gitignore && $g commit -qm init
  git remote add origin /nido/code/demo-origin.git && git push -q origin main && git fetch -q origin'
in_cli 'mkdir -p $NIDO_HOME/projects/demo && cat > $NIDO_HOME/projects/demo/session.Dockerfile' <<'DOCKERFILE'
ARG BASE
FROM ${BASE}
ARG TARGETARCH
RUN echo demo-session-image > /etc/nido-demo-marker && echo "arch=$TARGETARCH" > /etc/nido-demo-arch
DOCKERFILE
# the demo's Postgres under a tag of this run's own, so the run can retag it and show nido runs the
# content the tag first named (r4-core 6), never what the tag names later
docker tag pgvector/pgvector:0.8.7-pg18 $P-pgimg:18 2>/dev/null || { docker pull -q pgvector/pgvector:0.8.7-pg18 >/dev/null && docker tag pgvector/pgvector:0.8.7-pg18 $P-pgimg:18; }
PGIMG_ID=$(docker image inspect -f '{{.Id}}' $P-pgimg:18)
sed "s|__PGIMG__|$P-pgimg:18|" <<'EDN' | in_cli 'cat > $NIDO_HOME/projects/demo/session.edn'
{:image {:dockerfile "session.Dockerfile"}
 :services
 [{:name :pg :scope :project
   :image "__PGIMG__"
   :env {"POSTGRES_USER" "user" "POSTGRES_PASSWORD" "password" "POSTGRES_DB" "demo_template"}
   :command ["postgres" "-c" "file_copy_method=clone"]
   :data "/var/lib/postgresql" :memory "1g" :port 5432
   :health {:exec ["pg_isready" "-h" "127.0.0.1" "-U" "user" "-d" "demo_template"]}
   :refresh ["echo \"refreshed by $NIDO_ENCLOSURE $(cat /etc/nido-demo-marker) host={{service.host}}\" > .refreshed"]
   :init [["psql" "-U" "user" "-d" "demo_template" "-v" "ON_ERROR_STOP=1" "-c"
           "DO $$BEGIN IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname='demo_owner') THEN CREATE ROLE demo_owner NOLOGIN; END IF; END$$; CREATE TABLE IF NOT EXISTS items(id int); ALTER TABLE items OWNER TO demo_owner"]]
   :session {:provision [["psql" "-U" "user" "-d" "postgres" "-v" "ON_ERROR_STOP=1" "-c"
                          "DO $$BEGIN IF NOT EXISTS (SELECT FROM pg_roles WHERE rolname='{{session.id}}') THEN CREATE ROLE \"{{session.id}}\" LOGIN PASSWORD 'password' NOSUPERUSER NOCREATEDB NOCREATEROLE; END IF; END$$"]
                         ["psql" "-U" "user" "-d" "postgres" "-v" "ON_ERROR_STOP=1" "-c"
                          "CREATE DATABASE \"{{session.id}}\" TEMPLATE demo_template STRATEGY FILE_COPY OWNER \"{{session.id}}\""]
                         ["psql" "-U" "user" "-d" "{{session.id}}" "-v" "ON_ERROR_STOP=1" "-c"
                          "REASSIGN OWNED BY demo_owner TO \"{{session.id}}\""]
                         ["psql" "-U" "user" "-d" "postgres" "-v" "ON_ERROR_STOP=1" "-c"
                          "REVOKE CONNECT, TEMPORARY ON DATABASE \"{{session.id}}\" FROM PUBLIC"]]
             :release [["psql" "-U" "user" "-d" "postgres" "-c" "DROP DATABASE IF EXISTS \"{{session.id}}\" WITH (FORCE)"]
                       ["psql" "-U" "user" "-d" "postgres" "-c" "DROP ROLE IF EXISTS \"{{session.id}}\""]]
             :exports {:host "{{service.host}}" :port "5432" :db "{{session.id}}" :user "{{session.id}}"}}}
  {:name :repl :scope :session :port 1667
   :command "bb nrepl-server 0.0.0.0:1667"}
  {:name :app :scope :session :port 8080 :route true
   :eval {:repl :repl
          :form "(do (require '[org.httpkit.server :as h]) (defonce srv (h/run-server (fn [r] (case (:uri r) \"/go\" {:status 302 :headers {\"Location\" (str \"http://\" (get-in r [:headers \"host\"]) \"/landed\")}} \"/hdr\" {:status 200 :body (pr-str (into (sorted-map) (select-keys (:headers r) [\"host\" \"via\" \"date\" \"upgrade\" \"sec-websocket-protocol\"])))} {:status 200 :body (str \"demo app {{session.name}} db={{services.pg.db}} \" (slurp \"README\"))})) {:ip \"0.0.0.0\" :port 8080})) :started)"}
   :health {:http "/"}}]
 :setup [{:name "marker" :command "echo setup ran in $(hostname) > .setup-ran; case $PWD in */s5) i=0; until [ -e .verify-go ] || [ $i -gt 1500 ]; do i=$((i+1)); sleep 1; done;; esac"}]
 :config {"local.edn" {:db {:host "{{services.pg.host}}" :port "{{services.pg.port}}" :name "{{services.pg.db}}" :user "{{services.pg.user}}"}
                       :app {:port "{{services.app.port}}" :host "{{services.app.host}}"}}}}
EDN
nido project:add demo /nido/code/demo 2>&1 | grep -v launcher | sed 's/^/  | /' || true

S1=$(sid s1); S2=$(sid s2)
printf 'Verify Sessions <verify@nido.invalid>' | nido runtime:secret:put nido-committer 2>&1 | grep -q "Stored nido-committer" && ok "the clutch's committer is stored" || bad "nido-committer was not stored"

step "session up s1 from the cli (through the core, in a verb container)"
t0=$(date +%s)
nido session:up :project demo s1 :wait true > $T/s1.out 2>&1 && e=0 || e=$?
grep -v launcher $T/s1.out | grep -v '^ *[0-9]*: ' | sed 's/^/  | /' | tail -40
[ "$e" = 0 ] && ok "session:up s1 exited 0 in $(( $(date +%s) - t0 ))s" || bad "session:up s1 exited $e"
[ "$(running $P-demo-pg)" = true ] && ok "$P-demo-pg runs, as pg.demo on the clutch's network" || bad "$P-demo-pg: $(running $P-demo-pg)"
[ "$(running $P-demo-s1)" = true ] && ok "$P-demo-s1 runs" || bad "$P-demo-s1: $(running $P-demo-s1)"
img=$(docker inspect -f '{{.Config.Image}}' $P-demo-s1 2>/dev/null || true)
# run by its content (decision 2): the session image pinned, never by a tag a CI build could move
case "$img" in nido-session-demo@sha256:*|sha256:*) ok "s1 runs the project's session image ($img)";; *) bad "s1 image: $img";; esac
# round 4: built by the classic builder FROM the release's id, and run by the id the build
# reported, recorded on the control volume — no tag (BuildKit's /grpc can name any) is read back
stag=$(docker images --format '{{.Repository}}:{{.Tag}}' | grep '^nido-session-demo:' | head -1)
sf=$(printf '%s' "$stag" | (shasum -a 256 2>/dev/null || sha256sum) | cut -c1-32)
[ -n "$stag" ] && in_cli "test \"\$(cat /nido/ctl/images/$sf)\" = '$img'" \
  && ok "the session image's id is recorded on the control volume ($stag)" || bad "no control-volume record of $stag = $img"
# r5-sessions I2: the classic builder sets no TARGETARCH; nido passes the base image's own arch
DARCH=$(docker version -f '{{.Server.Arch}}' 2>/dev/null)
sa=$(docker exec $P-demo-s1 cat /etc/nido-demo-arch 2>&1)
[ "$sa" = "arch=$DARCH" ] && ok "the session image was built told its TARGETARCH ($sa, the daemon's $DARCH)" || bad "session image TARGETARCH: '$sa', daemon $DARCH"
docker inspect -f '{{range .Mounts}}{{.Destination}} {{end}}' $P-demo-s1 | grep -q '/nido/ctl' \
  && bad "s1 mounts the control volume" || ok "s1 mounts nothing of the control volume"
[ "$(psql_pg "select count(*) from pg_database where datname='$S1'")" = 1 ] && ok "s1's database ($S1) was cloned from the template" || bad "no database s1"
cfg=$(in_cli 'cat /nido/code/demo-worktrees/s1/local.edn' 2>&1)
case "$cfg" in *'"pg.demo"'*"\"$S1\""*'"s1.demo"'*) ok "local.edn rendered, the app's host its network alias: $(echo "$cfg" | tail -1)";; *) bad "local.edn: $cfg";; esac
in_cli 'test -f /nido/code/demo-worktrees/s1/.setup-ran' && ok "setup ran in the session's container: $(in_cli 'cat /nido/code/demo-worktrees/s1/.setup-ran')" || bad "setup did not run"
r=$(psql_pg "select rolcreaterole, rolsuper from pg_roles where rolname='$S1'")
[ "$r" = "f|f" ] && ok "s1's role is no superuser and cannot create roles" || bad "s1 role: $r"
own=$(psql_pg "select pg_get_userbyid(datdba) from pg_database where datname='$S1'")
[ "$own" = "$S1" ] && ok "s1's database is owned by its role" || bad "s1 owner: $own"
in_cli 'test -f $NIDO_HOME/sessions/demo/s1/CLAUDE.md' && ok "s1's session home is written" || bad "no session home"
br=$(in_cli 'cat $NIDO_HOME/sessions/demo/s1/CLAUDE.md' 2>&1)
case "$br" in *"- nrepl: s1.demo:1667"*) ok "the briefing gives the REPL's host (its network alias, a DNS name whatever the container name's length) and port";; *) bad "no REPL host in the briefing: $(echo "$br" | grep -i nrepl | head -3)";; esac
case "$br" in *"- services.pg.host: pg.demo"*"- services.pg.port: 5432"*) ok "and every export of the project's services";; *) bad "exports: $(echo "$br" | grep services. | head -5)";; esac
case "$br" in *"- app: http://s1.demo.localhost:$PORT"*) ok "and the app's URL through the dashboard";; *) bad "app url: $(echo "$br" | grep 'app:' | head -2)";; esac
mcp=$(in_cli 'cat $NIDO_HOME/sessions/demo/s1/.mcp.json' 2>&1)
case "$mcp" in *"postgresql://$S1@pg.demo:5432/$S1"*) ok "the postgres MCP is the session's own database, by its exports";; *) bad ".mcp.json: $mcp";; esac

m=$(docker inspect -f '{{range .Mounts}}{{.Name}} {{end}}' $P-demo-s1)
case "$m" in *$P-ctl*|*$P-secrets*) bad "s1 mounts the control socket or the secrets: $m";; *) ok "s1 mounts neither the control socket nor the secrets";; esac
docker exec $P-demo-s1 sh -c 'test ! -e /nido/ctl/ctl.sock && test ! -e /nido/secrets && test ! -e "$NIDO_HOME/secrets/nido-github"' \
  && ok "s1 can reach neither ctl.sock nor any secret file" || bad "s1 reaches them: $(docker exec $P-demo-s1 sh -c 'ls -l /nido/ctl /nido/secrets $NIDO_HOME/secrets 2>&1')"
r=$(docker exec $P-demo-s1 bb --config /opt/nido/src/bb.edn -e "(require '[nido.core.client :as c]) (prn (c/runtime! :upgrade {:id \"x\" :image \"$R1\"}))" 2>&1 | grep -v launcher | tail -1)
case "$r" in *":refused "*"control socket alone"*|*":refused "*"only for a container its token names"*) ok "an upgrade asked from s1 is refused: $(echo "$r" | cut -c1-160)";; *) bad "s1 asked for an upgrade: $r";; esac
docker exec $P-demo-s1 sh -c 'test -r /nido/host-cgroup/cgroup.controllers && ! touch /nido/host-cgroup/x 2>/dev/null' \
  && ok "s1 reads the runtime's cgroup tree at /nido/host-cgroup, read-only" || bad "s1: /nido/host-cgroup not read-only readable"
in_cli 'for f in $NIDO_HOME/state/*/memory-peak; do test -s "$f" && exit 0; done; exit 1' && ok "s1's container writes its memory peak beside its heartbeat" || bad "no memory-peak beside s1's heartbeat"
docker exec $P-demo-s1 sh -c 'test -n "$NIDO_GITHUB_TOKEN"' && ok "s1 got the GitHub credential by env" || bad "s1 has no NIDO_GITHUB_TOKEN"
docker inspect -f '{{join .Config.Cmd " "}} {{join .Config.Entrypoint " "}}' $P-demo-s1 | grep -q 'gh[op]_' && bad "a token in s1's argv" || ok "no token in s1's argv"

pimg=$(docker inspect -f '{{.Config.Image}}' $P-demo-pg 2>/dev/null)
[ "$pimg" = "$PGIMG_ID" ] && ok "the project's pg service runs by the content id its tag resolved to ($pimg)" || bad "pg runs $pimg, not $PGIMG_ID"
rec=$(docker image inspect -f '{{.Id}}' "nido-ref:$(printf '%s' "$P-pgimg:18" | (shasum -a 256 2>/dev/null || sha256sum) | cut -c1-12)" 2>/dev/null)
[ "$rec" = "$PGIMG_ID" ] && ok "recorded under nido-ref:<sha12 of the reference>, a name CI may not tag" || bad "no nido-ref record: $rec"
rk="nido-ref:$(printf '%s' "$P-pgimg:18" | (shasum -a 256 2>/dev/null || sha256sum) | cut -c1-12)"
rf=$(printf '%s' "$rk" | (shasum -a 256 2>/dev/null || sha256sum) | cut -c1-32)
in_cli "test \"\$(cat /nido/ctl/images/$rf)\" = '$PGIMG_ID'" \
  && ok "and its content id recorded on the control volume, which no Job, session or CI mounts" || bad "no control-volume record for $rk"

step "a commit made in a session carries the clutch's name, and its signature"
r=$(docker exec -w /nido/code/demo-worktrees/s1 $P-demo-s1 sh -c 'git rev-parse HEAD > /tmp/verify-head; echo x > verify-name.txt; git add verify-name.txt; git commit -q --no-verify -m name >/dev/null 2>/tmp/verify-name.err || head -2 /tmp/verify-name.err; git log -1 --format="%an <%ae>|%cn <%ce>|%G?|%s"; git reset -q --hard $(cat /tmp/verify-head)' 2>&1 | tail -1)
case "$r" in "Verify Sessions <verify@nido.invalid>|Verify Sessions <verify@nido.invalid>|"*"|name") ok "author and committer: $r";; *) bad "author and committer in s1: $r";; esac
case "$r" in *"|G|name") ok "and its signature verifies good";; *) bad "the signature in s1 (G is good, N none): $r";; esac

step "session up s2, and s1's migration is invisible to it"
nido session:up :project demo s2 :wait true > $T/s2.out 2>&1 && ok "session:up s2 exited 0" || bad "session:up s2: $(tail -5 $T/s2.out)"
docker exec -e PGPASSWORD=password $P-demo-pg psql -h 127.0.0.1 -U $S1 -d $S1 -qc "ALTER TABLE items ADD COLUMN migrated_in_s1 text" \
  && ok "s1's role migrates its own database" || bad "s1's role could not migrate"
col() { psql_pg "select count(*) from information_schema.columns where table_name='items' and column_name='migrated_in_s1'" 2>/dev/null; }
c1=$(docker exec $P-demo-pg psql -U user -d $S1 -tAc "select count(*) from information_schema.columns where table_name='items' and column_name='migrated_in_s1'")
c2=$(docker exec $P-demo-pg psql -U user -d $S2 -tAc "select count(*) from information_schema.columns where table_name='items' and column_name='migrated_in_s1'")
ct=$(docker exec $P-demo-pg psql -U user -d demo_template -tAc "select count(*) from information_schema.columns where table_name='items' and column_name='migrated_in_s1'")
[ "$c1/$c2/$ct" = "1/0/0" ] && ok "the column is in s1 alone (s1/s2/template: $c1/$c2/$ct)" || bad "s1/s2/template: $c1/$c2/$ct"
r=$(docker exec -e PGPASSWORD=password $P-demo-pg psql -h 127.0.0.1 -U $S1 -d $S1 -qc "CREATE ROLE sneaky" 2>&1) \
  && bad "s1's role created a role" || case "$r" in *"permission denied to create role"*) ok "s1's role is refused CREATE ROLE";; *) bad "s1's CREATE ROLE was not refused, but failed: $r";; esac
r=$(docker exec -e PGPASSWORD=password $P-demo-pg psql -h 127.0.0.1 -U $S1 -d $S2 -qc "select 1" 2>&1) \
  && bad "s1's role reached s2's database" || case "$r" in *"permission denied for database"*) ok "s1's role cannot connect to s2's database";; *) bad "s1's role was not refused s2's database, but failed: $r";; esac
nido session:up :project demo s1 :wait true > $T/s1b.out 2>&1 && ok "up s1 again is idempotent" || bad "up s1 again: $(tail -5 $T/s1b.out)"
[ "$(psql_pg "select count(*) from pg_database where datname in ('$S1','$S2')")" = 2 ] && ok "and makes no second copy" || bad "databases after a second up"

step "the app through the dashboard's routing, from the host"
a1=$(curl -s -H "Host: s1.demo.localhost:$PORT" http://127.0.0.1:$PORT/ || true)
a2=$(curl -s -H "Host: s2.demo.localhost:$PORT" http://127.0.0.1:$PORT/ || true)
case "$a1" in "demo app s1 db=$S1 demo project"*) ok "s1.demo.localhost:$PORT → $a1";; *) bad "s1 app: $a1";; esac
case "$a2" in "demo app s2 db=$S2"*) ok "s2.demo.localhost:$PORT → $a2";; *) bad "s2 app: $a2";; esac
n=$(curl -s -o /dev/null -w '%{http_code}' -H "Host: nope.demo.localhost:$PORT" http://127.0.0.1:$PORT/ || true)
[ "$n" = 404 ] && ok "a host naming no session answers 404" || bad "unknown session answered $n"
d=$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:$PORT/ || true)
[ "$d" = 200 ] && ok "the dashboard itself still answers 200" || bad "dashboard answered $d"
[ -z "$(docker port $P-demo-s1 2>/dev/null)" ] && ok "the session publishes no port" || bad "s1 publishes $(docker port $P-demo-s1)"

step "the routing is a reverse proxy: the browser's Host, every header, a WebSocket handshake reach the app"
# as a browser asks: s1.demo.localhost resolves to the loopback, the dashboard's published port
U="http://s1.demo.localhost:$PORT"; RS="--resolve s1.demo.localhost:$PORT:127.0.0.1"
loc=$(curl -s -o /dev/null -w '%{redirect_url}' $RS "$U/go" || true)
[ "$loc" = "$U/landed" ] && ok "a redirect the app builds from its Host names the session's URL: $loc" || bad "redirect Location: $loc (wanted $U/landed)"
h=$(curl -s $RS -H 'Via: 1.1 some-proxy' -H 'Date: Tue, 15 Nov 1994 08:12:31 GMT' "$U/hdr" || true)
case "$h" in *'"via" "1.1 some-proxy"'*'"host" "s1.demo.localhost:'$PORT'"'*|*'"host" "s1.demo.localhost:'$PORT'"'*'"via" "1.1 some-proxy"'*) ok "Via and Date (names the JDK's client refuses) pass, and the app reads the browser's Host: $h";; *) bad "restricted headers / Host: $h";; esac
w=$(curl -s $RS -H 'Connection: Upgrade' -H 'Upgrade: websocket' -H 'Sec-WebSocket-Version: 13' \
     -H 'Sec-WebSocket-Key: dGhlIHNhbXBsZSBub25jZQ==' -H 'Sec-WebSocket-Protocol: vite-hmr' "$U/hdr" || true)
case "$w" in *'"sec-websocket-protocol" "vite-hmr"'*) ok "a WebSocket handshake reaches the app with its subprotocol: $w";; *) bad "WebSocket handshake headers: $w";; esac

step "nido shell into s1's container (a command through it)"
sh_out=$(nido_shell :project demo s1 -- sh -c 'echo "$(hostname) $(pwd) $(id -u):$(id -g)"; head -c 60 local.edn; echo' 2>&1 || true)
echo "$sh_out" | sed 's/^/  | /'
case "$sh_out" in *"$P-demo-s1 /nido/code/demo-worktrees/s1 $UIDGID"*) ok "a shell in s1's container, at its worktree, as the clutch's user";; *) bad "shell: $sh_out";; esac

rc=$(nido_shell :project demo s1 -- bash -ic 'type -t git; d=$(mktemp -d) && mkdir -p $d/p && cd $d && git init -q . && cd p && jj git init --no-colocate >/dev/null 2>&1 && git status 2>&1 | head -1; rm -rf $d' 2>/dev/null || true)
echo "$rc" | sed 's/^/  | /'
case "$rc" in function*"bare git binds to the SOURCE repo"*) ok "an interactive shell has nido's git guard, and bare git in a nested jj workspace refuses";; *) bad "shell rc: $rc";; esac

# r3-sessions N1: revive reopens a conversation as `nido shell … -- bash -lc '… nido work :resume …'`;
# that login shell's `nido` and `claude` are the shellrc's, which ask the core for the token in use now
lw=$(nido_shell :project demo s1 -- bash -lc 'type -t nido; type -t claude; cd /tmp && pwd' 2>&1 | tr '\n' ' ')
case "$lw" in "function function /tmp "*) ok "a revived conversation's login shell runs the shellrc's nido and claude (a fresh token each start)";; *) bad "login shell in s1: $lw";; esac

step "inside a session: its runtime reads go to the core (the CI gate is CI's alone), and admission leaves others' records"
d=$(nido_shell :project demo s1 -- bb --config /opt/nido/src/bb.edn -e "(require 'nido.platform.enclosure.container) (println :delegated (nido.platform.enclosure.container/delegated?))" 2>&1 | grep -v launcher)
case "$d" in *":delegated true"*) ok "s1 asks the core for every runtime read (DOCKER_HOST is the CI gate)";; *) bad "s1 delegated?: $d";; esac
# a description whose lock file is missing — what an older release left — can be told gone by nobody:
# s1's reading (admission/status), which deletes every one it judges ended, keeps it and names it
# (the gate's directory is named for the protocol version the release declares: admission/gate-dir)
gate=$(in_cli 'ls -d /nido/machine/admission/gate-v*' | tail -1)
now=$(date +%s)000; held=${gate:?no gate directory in the machine volume}/0-$now-9.edn
in_cli "cat > $held" <<EDN
{:key "verify/no-lock", :arrival $now, :request-bytes 1, :state :admitted, :holder-start nil, :host "$P-core", :id "0-$now-9", :class :person, :kind :light, :holder 1, :admitted-at $now, :cpu 0, :nested-in nil}
EDN
r=$(nido_shell :project demo s1 -- bb --config /opt/nido/src/bb.edn -e "(require 'nido.platform.admission) (println :untested (:untested (nido.platform.admission/status)))" 2>&1 | grep -v launcher | tail -1)
in_cli "test -f $held" && ok "admission read from s1 left a description it cannot test alone" || bad "admission from s1 deleted a description it cannot test ($r)"
case "$r" in *"0-$now-9"*) ok "and names it: $r";; *) bad "the untestable description is not named: $r";; esac
in_cli "rm -f $held"

step "a compose stack of brian's shape, run from s1 through the CI gate: ipc: host with a shm_size, a service's network, docker cp both ways"
swt=$(docker inspect -f '{{.Config.WorkingDir}}' $P-demo-s1)
docker exec -i -w "$swt" $P-demo-s1 sh -c 'mkdir -p .ci-shape/out && cat > .ci-shape/compose.yml' <<YML
services:
  postgres:
    image: $R1
    container_name: ci-shape-$C-pg
    command: ["python3", "-m", "http.server", "5432", "--bind", "127.0.0.1"]
    init: true
    ipc: host
    shm_size: 256m
    healthcheck: {test: ["CMD", "python3", "-c", "import socket; socket.create_connection(('127.0.0.1', 5432))"], interval: 1s, retries: 30}
  playwright:
    image: $R1
    container_name: ci-shape-$C-pw
    network_mode: "service:postgres"
    depends_on: {postgres: {condition: service_healthy}}
    command: ["sh", "-c", "python3 -c \"import urllib.request as u; print(u.urlopen('http://127.0.0.1:5432/').status)\" > /tmp/report && sleep 300"]
YML
r=$(docker exec -w "$swt" $P-demo-s1 sh -c "docker compose -p ci-shape-$C -f .ci-shape/compose.yml up -d 2>&1" || true)
r=$(docker inspect -f '{{.HostConfig.IpcMode}} {{.HostConfig.ShmSize}}' ci-shape-$C-pg 2>&1 || true); [ "$r" = "private 268435456" ] && ok "ipc: host came up as an ipc namespace of its own, of 256 MB" || bad "ipc: $r"
i=0; r=""; while [ $i -lt 20 ]; do
  r=$(docker exec -w "$swt" $P-demo-s1 sh -c "docker cp ci-shape-$C-pw:/tmp/report .ci-shape/out/report && cat .ci-shape/out/report" 2>&1 || true)
  case "$r" in *200*) break;; esac; sleep 1; i=$((i+1)); done
case "$r" in *200*) ok "a service on another's network read it at 127.0.0.1, and its report was copied out";; *) bad "report: $r";; esac
r=$(docker exec -w "$swt" $P-demo-s1 sh -c "docker cp .ci-shape ci-shape-$C-pw:/tmp/in && docker exec ci-shape-$C-pw cat /tmp/in/out/report" 2>&1 || true)
case "$r" in *200*) ok "and a directory was copied in";; *) bad "copy in: $r";; esac
docker exec -w "$swt" $P-demo-s1 sh -c "docker compose -p ci-shape-$C -f .ci-shape/compose.yml down -v; rm -rf .ci-shape" >/dev/null 2>&1 || true
[ -z "$(docker ps -aq --filter name=^/ci-shape-$C)$(docker network ls -q --filter name=^ci-shape-$C)" ] && ok "compose down removed it" || bad "the compose stack is still there"

step "a start's life is told across containers with no runtime asked: a cancelled waiter, a killed holder (r9 decision 1)"
# H, admitted in s1, leaves about 1 GiB; W, in the cli, asks 2 GiB and waits behind it; B, in s2 —
# a session, which reaches no runtime — asks 256 MiB, which fits, and waits its turn behind W.
# W interrupted, B is admitted while H still holds. Then D, in s2 too, asks 2 GiB and waits; H
# killed with SIGKILL, D is admitted. s1, s2 and the cli run on throughout.
cat > $T/peer.clj <<'CLJ'
(require '[nido.platform.admission :as a] '[nido.platform.host :as h])
(let [[ask] *command-line-args*
      MiB   (* 1024 1024)
      avail (get-in (h/read-host {:path "/nido/user"}) [:memory :available-bytes])
      cap   (if (= "fill" ask) (- avail (#'a/headroom) (* 1024 MiB)) (* MiB (parse-long ask)))]
  (println "pid" (.pid (java.lang.ProcessHandle/current)) "· asks" (quot cap MiB) "MiB of" (quot avail MiB))
  (flush)
  (println "entered" (a/enter! :verify-peer {:owner {:kind :verb :id "verify-peer"} :class :person :cap-bytes (max 1 cap)
                                             :on-wait #(do (println "waits" %) (flush))}))
  (flush)
  (Thread/sleep 600000)
  (System/exit 0))
CLJ
peer_start() { # container, name, what it asks
  docker exec -i $1 sh -c 'cat > /tmp/peer.clj' < $T/peer.clj   # no docker cp: the cli's image is read-only
  docker exec $1 sh -c "rm -f /tmp/peer-$2.out"
  docker exec -d $1 sh -c "exec bb --config /opt/nido/src/bb.edn /tmp/peer.clj $3 > /tmp/peer-$2.out 2>&1"
}
peer_says() { # container, name, a word its output holds within 60s
  i=0; until docker exec $1 grep -q "^$3" /tmp/peer-$2.out 2>/dev/null; do i=$((i+1)); [ $i -gt 30 ] && return 1; sleep 2; done
}
peer_out() { docker exec $1 cat /tmp/peer-$2.out 2>&1 | tr '\n' ' ' | cut -c1-300; }
peer_end() { # container, name, signal: the pid it printed, and no other
  pp=$(docker exec $1 sed -n 's/^pid \([0-9]*\).*/\1/p' /tmp/peer-$2.out 2>/dev/null | tr -d '\r')
  [ -n "$pp" ] && docker exec $1 kill -$3 $pp 2>/dev/null; true
}
s1c=$P-demo-s1; s2c=$P-demo-s2; clic=nido-$C-cli
peer_start $s1c H fill
if peer_says $s1c H "entered :admitted"; then
  ok "H is admitted in s1: $(peer_out $s1c H)"
  peer_start $clic W 2048
  peer_says $clic W waits && ok "W waits in the cli behind H" || bad "W does not wait: $(peer_out $clic W)"
  peer_start $s2c B 256
  peer_says $s2c B waits && ok "B waits in s2 behind W" || bad "B does not wait behind W: $(peer_out $s2c B)"
  peer_end $clic W INT
  peer_says $s2c B "entered :admitted" && ok "W cancelled, B is admitted: a reader that reaches no runtime told the waiter gone" \
    || bad "B still waits behind the cancelled W: $(peer_out $s2c B)"
  peer_end $s2c B KILL
  peer_start $s2c D 2048
  peer_says $s2c D waits && ok "D waits in s2: s1's holder reads as living from s2" || bad "D does not wait for H: $(peer_out $s2c D)"
  peer_end $s1c H KILL
  peer_says $s2c D "entered :admitted" && ok "H killed, D is admitted: s2 told s1's holder gone" || bad "D still waits for the killed H: $(peer_out $s2c D)"
else
  bad "H was not admitted in s1: $(peer_out $s1c H)"
fi
peer_end $s1c H KILL; peer_end $clic W KILL; peer_end $s2c B KILL; peer_end $s2c D KILL
r=$(nido_shell :project demo s2 -- bb --config /opt/nido/src/bb.edn -e "(require 'nido.platform.admission) (let [s (nido.platform.admission/status)] (println :peers (count (filter (comp #{:verify-peer} :kind) (concat (:leases s) (:waiters s))))))" 2>&1 | grep -v launcher | tail -1)
[ "$r" = ":peers 0" ] && ok "and none of them holds or waits once ended" || bad "ended peers still read as starts: $r"
for x in $s1c $s2c $clic; do docker exec $x sh -c 'rm -f /tmp/peer*' 2>/dev/null || true; done

step "a session verb on another session, asked from a session over core.sock, is refused"
xo=$(nido_shell :project demo s1 -- nido session:destroy :project demo s2 2>&1 | grep -v launcher | grep -o "session demo/s2 is neither this container's own[^.]*" | head -1)
[ "$(running $P-demo-s2)" = true ] && ok "s2 still runs after s1 asked to destroy it: $(echo "$xo" | tail -1 | cut -c1-200)" || bad "s1 destroyed s2: $xo"
case "$xo" in *neither*) ok "the core refused it: $xo";; *) bad "no refusal: $xo";; esac
uo=$(nido_shell :project demo s1 -- nido session:up :project demo s1 :wait true 2>&1 | grep -v launcher | tail -3)
case "$uo" in *"Session ready: demo/s1"*) ok "s1's own up, asked from s1 over core.sock, ran";; *) bad "s1's own up from s1: $uo";; esac

step "a chat's agent runs in a container of its own, reached by its key alone"
# asked for as the dashboard asks: on the control socket. No word is sent to a model: the agent is
# started and greeted, never prompted
cat > $T/chat.clj <<'CLJ'
(require '[nido.core.client :as c] '[clojure.string :as str])
(import '[java.net Socket InetSocketAddress])
(let [[what & more] *command-line-args*
      home (System/getenv "NIDO_HOME")
      ;; the operator's chat, or the one VSESSION names: a UI chat's agent, working in VDIR
      req  (if-let [s (System/getenv "VSESSION")]
             {:chat (System/getenv "VCHAT") :role :ui :session s :dir (System/getenv "VDIR")}
             {:chat (or (System/getenv "VCHAT") "verify") :role :operator :dir (str home "/operator")})
      ;; the relay of a container just started: asked again until it takes the connection, as long as
      ;; nido's own client gives it (nido.acp.client/reach-ms); how many it took is said on stderr
      end  (+ (System/currentTimeMillis) 60000)
      open (fn [host]
             (loop [n 1]
               (let [s (Socket.)
                     e (try (.connect s (InetSocketAddress. ^String host 7341) 5000) nil (catch Exception e (.close s) e))]
                 (cond (nil? e) (do (when (> n 1) (binding [*out* *err*] (println "connected at try" n))) s)
                       (> (System/currentTimeMillis) end) (throw e)
                       :else (do (Thread/sleep 250) (recur (inc n)))))))
      ;; connected, its one answer is waited for: another connection would not be the fresh one
      say  (fn [host line]
             (when-not host (throw (ex-info "the core named no container" {})))
             (with-open [s (doto ^Socket (open host) (.setSoTimeout 60000))]
               (.write (.getOutputStream s) (.getBytes (str line "\n"))) (.flush (.getOutputStream s))
               (try (or (.readLine (java.io.BufferedReader. (java.io.InputStreamReader. (.getInputStream s)))) "closed")
                    (catch java.net.SocketTimeoutException _ "silent"))))
      greet (fn [r] (if (:host r)
                      (say (:host r) (str "{\"nido-relay\":1,\"key\":\"" (:key r) "\"}"))
                      (str "nobody: the core answered " (pr-str (dissoc r :key)))))]
  (case what
    "ask"   (do (.mkdirs (java.io.File. (str home "/operator")))
                (let [r (c/runtime! :chat req)] (println "answer" (pr-str (cond-> (dissoc r :key) (:key r) (assoc :keyed true))))))
    "greet" (println "greeted" (greet (c/runtime! :chat req)))
    "argv"  (let [r (c/runtime! :chat req)] (println "in-argv" (str/includes? (slurp *in*) (:key r))))
    "bad"   (println "unkeyed" (say (first more) "{\"nido-relay\":1,\"key\":\"0000\"}"))
    "end"   (println "ended" (pr-str (c/runtime! :chat (assoc req :end? true))))))
CLJ
for c in nido-$C-dashboard $P-demo-s1; do docker exec -i $c sh -c 'cat > /tmp/chat.clj' < $T/chat.clj; done
CHE=""  # what names another chat than the operator's: -e VCHAT=… [-e VSESSION=… -e VDIR=…]
# its answer; where it gave none, bb's error (its Type: and Message: lines), or all it said, as "no answer: …"
chat() { c=$1; shift; docker exec -i $CHE $c bb --config /opt/nido/src/bb.edn /tmp/chat.clj "$@" > $T/chat.out 2>&1 || true
  grep -E '^(answer|greeted|in-argv|unkeyed|ended) ' $T/chat.out | tail -1 | grep . && return 0
  why=$(grep -E '^(Type|Message):' $T/chat.out | tr -s ' ' | tr '\n' ' '); echo "no answer: ${why:-$(grep -v launcher $T/chat.out | tail -3 | tr '\n' ' ')}" | cut -c1-400; }
r=$(chat $P-demo-s1 ask); case "$r" in *:key*|*:host*) bad "a session was answered a chat's agent: $r";; "answer {:refused "*"control socket alone"*|"answer {:refused "*"only for a container its token names"*) ok "a session that asks for one is refused: $(echo "$r" | cut -c1-160)";; *) bad "a session that asks for one was not answered: $r";; esac
r=$(chat nido-$C-dashboard ask); CHC=$(echo "$r" | sed -n 's/.*:host "\([^"]*\)".*/\1/p')
case "$CHC" in nido-$C-chat-*) ok "the dashboard is given one: $CHC";; *) bad "no chat container: $r"; CHC=none;; esac
if [ "$CHC" != none ]; then
  docker exec $CHC sh -c 'test ! -e /nido/secrets && test ! -e /nido/ctl && test -z "$DOCKER_HOST$NIDO_SECRETS$NIDO_CTL_SOCKET" && test -d /nido/code' \
    && ok "it holds no secret, no control volume and no gate" || bad "the chat's container mounts or names what it must not"
  case "$(docker inspect -f '{{range .Mounts}}{{.Name}} {{end}}' $CHC)" in *$P-ctl*|*$P-secrets*) bad "its mounts";; *) ok "nor does the runtime list one";; esac
  r=$(chat $P-demo-s1 bad $CHC); [ "$r" = "unkeyed closed" ] && ok "a connection with a wrong key is closed, answered nothing" || bad "an unkeyed connection: $r"
  r=$(chat nido-$C-dashboard greet); case "$r" in *'"fresh":true'*) ok "the keyed one is greeted: $r";; *) bad "the keyed connection: $r";; esac
  av=$(docker inspect -f '{{json .Args}} {{json .Path}} {{json .Config.Labels}}' $CHC); r=$(printf '%s\n' "$av" | chat nido-$C-dashboard argv); [ -n "$av" ] && [ "$r" = "in-argv false" ] && ok "its key is in no argv and no label" || bad "the key: $r"
  o=$(docker exec $CHC sh -c 'nido session:up :project demo s2 :wait true' 2>&1 | grep -v launcher | tail -3)
  case "$o" in *"Session ready: demo/s2"*) ok "the operator's chat may run a session verb on any session of the clutch";; *) bad "a session verb from the operator's chat: $o";; esac
  o=$(docker exec $CHC bb --config /opt/nido/src/bb.edn -e "(require '[nido.core.client :as c]) (prn (c/runtime! :upgrade {:id \"x\" :image \"$R1\"}))" 2>&1 | grep -v launcher | tail -1)
  case "$o" in *":refused "*"control socket alone"*|*":refused "*"only for a container its token names"*) ok "and no upgrade: $(echo "$o" | cut -c1-160)";; *) bad "an upgrade from the operator's chat: $o";; esac
  # the greeting's connection is gone and no turn runs: the relay ends within a minute
  for i in $(seq 90); do [ "$(running $CHC)" = true ] || break; sleep 1; done
  [ "$(running $CHC)" = false ] && ok "nobody connected, its relay ended by itself after ${i}s" || bad "the abandoned chat container is $(running $CHC)"
  # what is left of it is an ended container, which the next chat's start removes (and the core's hourly
  # pass, not waited for here): gone, not merely not running
  CHE="-e VCHAT=verify-next"; r=$(chat nido-$C-dashboard ask)
  case "$r $(running $CHC)" in *":host \"nido-$C-chat-"*" missing") ok "and the start of another chat removed it: gone";; *) bad "another chat asked for: $r; the ended chat container is $(running $CHC)";; esac
  r=$(chat nido-$C-dashboard end); case "$r" in *":ended true"*) :;; *) bad "the second chat's end: $r";; esac; CHE=""
  ra=$(chat nido-$C-dashboard ask); r=$(chat nido-$C-dashboard end)
  case "$ra|$r" in *":host \"$CHC\""*"|"*":ended true"*) [ "$(running $CHC)" = missing ] && ok "asked to end, it is removed" || bad "ended, yet $CHC is $(running $CHC)";; *) bad "its start again and its end: $ra | $r";; esac
fi

step "a recovery-like run: its Job acts on the sessions its UnitOfWork names and their probes, and on no other"
# a run fired with :sessions in its payload, as the start-failures source fires /recover-session; a
# command trigger, so its one Job runs the verbs itself (no agent): reset the named session, bring a
# probe of it up and destroy it, then try to stop a session it does not name
in_cli 'cat > $NIDO_HOME/projects/demo/triggers.edn' <<'EDN'
{:triggers
 [{:name :recover-like :source {:type :manual} :limits {:budget "40m"}
  :command ["sh" "-c" "o=/nido/code/.recover-like.out; { nido session:reset :project demo s2; echo reset-exit=$?; nido session:up :project demo s2-probe-1; echo probe-up-exit=$?; nido session:destroy :project demo s2-probe-1; echo probe-destroy-exit=$?; nido session:down :project demo s1; echo other-down-exit=$?; } > $o.tmp 2>&1; mv $o.tmp $o"]}]}
EDN
in_cli 'rm -f /nido/code/.recover-like.out'
nido trigger:fire :project demo recover-like :sessions demo/s2 2>&1 | grep -v launcher | sed 's/^/  | /' | tail -3
i=0; until in_cli 'test -f /nido/code/.recover-like.out' 2>/dev/null; do i=$((i+1)); [ $i -gt 150 ] && break; sleep 4; done
rl=$(in_cli 'cat /nido/code/.recover-like.out' 2>&1)
echo "$rl" | grep -E 'exit=|neither|Session ready|rror' | cut -c1-220 | sed 's/^/  | /'
case "$rl" in *"reset-exit=0"*) ok "the run's Job reset demo/s2, which its payload names";; *) bad "reset of a named session: $(echo "$rl" | tail -5)";; esac
case "$rl" in *"probe-up-exit=0"*"probe-destroy-exit=0"*) ok "it brought a probe s2-probe-1 up and destroyed it";; *) bad "probe: $(echo "$rl" | grep exit=)";; esac
case "$rl" in *"session demo/s1 is neither"*"other-down-exit=1"*) ok "its down of demo/s1, which it does not name, was refused";; *) bad "a session it does not name: $(echo "$rl" | grep -E 'neither|other-down')";; esac
[ "$(running $P-demo-s1)" = true ] && ok "s1 still runs" || bad "s1: $(running $P-demo-s1)"
[ "$(running $P-demo-s2)" = true ] && ok "s2 runs again after its reset" || bad "s2 after reset: $(running $P-demo-s2)"
[ -z "$(docker ps -aq --filter name=^/$P-demo-s2-probe-1\$)" ] && ok "the probe left no container" || bad "probe container left: $(docker ps -a --filter name=^/$P-demo-s2-probe-1\$ --format '{{.Names}} {{.Status}}')"
[ "$(psql_pg "select count(*) from pg_database where datname='$(sid s2-probe-1)'")" = 0 ] && ok "nor its database" || bad "the probe's database is left"
cs=$(probe $P-cli reach /nido/code/demo "nido session:containers :project demo s2")
case "$cs" in *"$P-demo-s2  running"*"nido.session=demo/s2"*) ok "nido session:containers, from a Job, reads s2's container: $(echo "$cs" | grep "$P-demo-s2 " | cut -c1-120)";; *) bad "session:containers from a Job: $(echo "$cs" | cut -c1-400)";; esac

step "a unit-turn-like Job in s1's worktree: its session's image, and its nREPL and app by name"
out=$(probe $P-cli reach /nido/code/demo-worktrees/s1 \
  "cat /etc/nido-demo-marker; curl -s http://$P-demo-s1:8080/; echo; bb -e '(println :nrepl (with-open [s (java.net.Socket. \"$P-demo-s1\" 1667)] (.isConnected s)))'")
echo "$out" | sed 's/^/  | /'
case "$out" in *":exit 0"*) ok "the Job exited 0";; *) bad "the Job: $out";; esac
case "$out" in *"demo-session-image"*) ok "it ran in the session's image";; *) bad "not in the session image";; esac
case "$out" in *"demo app s1"*) ok "it reached s1's app by name";; *) bad "app not reached";; esac
case "$out" in *":nrepl true"*) ok "it reached s1's nREPL by name";; *) bad "nREPL not reached";; esac
case "$out" in *"job-host: $P-demo-s1"*) bad "the Job ran in the session's container";; *) ok "it ran in a container of its own, no exec";; esac

step "the clutch's zone, $ZONE, reaches its core, a Job, a session and a Job in the session's image"
# the date a program prints, never TZ alone: with no file for the zone it would read UTC under that name
z=$(docker exec $P-core date '+%Z %z'); [ "$z" = "$ZSAYS" ] && ok "the core's clock reads $z" || bad "the core's clock reads $z, not $ZSAYS"
z=$(docker exec $P-demo-s1 date '+%Z %z'); [ "$z" = "$ZSAYS" ] && ok "s1's reads $z" || bad "s1's clock reads $z, not $ZSAYS"
for d in /nido/code/demo /nido/code/demo-worktrees/s1; do
  z=$(probe $P-cli reach $d "date '+zone: %Z %z'; bb -e '(println :java (str (java.time.ZoneId/systemDefault)))'")
  case "$z" in *"zone: $ZSAYS"*) ok "a Job's in $d reads $ZSAYS";; *) bad "a Job's clock in $d: $(echo "$z" | tr '\n' ' ' | cut -c1-300)";; esac
  case "$z" in *":java $ZONE"*) ok "and so does Java's there";; *) bad "Java's zone in a Job in $d: $(echo "$z" | tr '\n' ' ' | cut -c1-300)";; esac
done

step "the briefing's own REPL command, read from the rendered file, in s1's shell and in a unit-turn-like Job"
# every `clj-nrepl-eval …` the briefing gives, its <form> filled in; the Job is in a container of its own,
# where the REPL is on no loopback
rc=$(in_cli 'grep -oh "clj-nrepl-eval --host [^\`]*" $NIDO_HOME/sessions/demo/s1/CLAUDE.md' 2>/dev/null | tr -d '\r' | sort -u)
case "$rc" in *"<form>"*) ok "the briefing gives: $rc";; *) bad "no REPL command with a host in s1's briefing: $rc";; esac
rf=$(echo "$rc" | head -1 | sed 's/<form>/(* 6 (+ 3 4))/')
if [ -n "$rf" ]; then
  a=$(docker exec -w /nido/code/demo-worktrees/s1 $P-demo-s1 sh -c "$rf" 2>&1) && e=0 || e=$?
  case "$e $a" in "0 "*"=> 42"*) ok "in s1's shell it answers 42";; *) bad "in s1's shell: exit $e $(echo "$a" | tr '\n' ' ' | cut -c1-300)";; esac
  a=$(probe $P-cli reach /nido/code/demo-worktrees/s1 "$rf")
  case "$a" in *"job-host: $P-demo-s1"*) bad "the Job ran in the session's container";; *"=> 42"*":exit 0"*|*":exit 0"*"=> 42"*) ok "in a unit-turn-like Job, a container of its own, it answers 42";; *) bad "in a unit-turn-like Job: $(echo "$a" | cut -c1-400)";; esac
fi

step "a :refresh step runs as a Job in the project's session image"
nido service:refresh :project demo pg > $T/rf.out 2>&1 && ok "service:refresh exited 0" || bad "service:refresh: $(grep -v launcher $T/rf.out | tail -5)"
rf=$(in_cli 'cat /nido/code/demo/.refreshed' 2>&1)
case "$rf" in "refreshed by nido-ctr-"*" demo-session-image host=pg.demo") ok "in a Job's container of the session image: $rf";; *) bad "refresh ran: $rf";; esac
[ -z "$(docker ps -aq --filter label=nido.role=refresh)" ] && ok "no container ran outside the Job model" || bad "a nido.role=refresh container exists"

step "a private GitHub repository, by its ssh URL, from a Job and from a session"
out=$(probe $P-cli reach /nido/code/demo-worktrees/s1 "git ls-remote git@github.com:brian-study/babel.git HEAD >/dev/null && echo private-read-ok")
case "$out" in *private-read-ok*":exit 0"*|*":exit 0"*private-read-ok*) ok "a Job read brian-study/babel with git";; *) bad "git in a Job: $out";; esac
jo=$(nido_shell :project demo s1 -- sh -c 'd=$(mktemp -d) && cd $d && jj git init . >/dev/null 2>&1 && jj git remote add origin git@github.com:brian-study/babel.git && jj git fetch 2>&1 | tail -2 && jj log --no-graph -r "latest(remote_bookmarks())" -T "commit_id.short(12)" 2>&1; rm -rf $d' 2>&1)
case "$jo" in *[0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f][0-9a-f]) ok "jj git fetch in s1's container read it: $(echo "$jo" | tail -1)";; *) bad "jj in the session: $jo";; esac
# decision 2: a session gets its credentials by env at its start, never the file; the cli, which
# mounts the secrets, reads them from there and holds none in its environment
case "$(in_cli 'env' 2>&1)" in *gho_*|*ghp_*) bad "the cli holds the GitHub token in its environment";; *NIDO_HOME=*) ok "the cli holds no token in its environment";; *) bad "the cli's environment was not read";; esac
case "$(docker inspect -f '{{json .Config.Cmd}} {{json .Config.Entrypoint}} {{json .Args}}' $P-demo-s1)" in *gho_*|*ghp_*) bad "a token in s1's argv";; ?*) ok "s1's argv holds no token (it has it by env alone)";; *) bad "s1's argv was not read";; esac

step "the census, as a Job in its own image, built FROM the release on demand (the release has no browser)"
r=$(docker run --rm $R1 sh -c 'for b in agent-browser chromium google-chrome; do command -v $b; done; echo looked' 2>/dev/null)
[ "$r" = looked ] && ok "the release image carries no browser" || bad "a browser in the release image, or it was not looked at: $r"
t0=$(date +%s)
nido census :project demo :loads 3 > $T/census.out 2>&1 && e=0 || e=$?
census_rows() { grep -E ' (ok|failed|timed-out|no-instance|not-measured) ' "$1" || true; }
census_rows $T/census.out | cut -c1-200 | sed 's/^/  | /'
[ "$e" = 0 ] && ok "nido census ran in $(( $(date +%s) - t0 ))s" || bad "nido census exited $e: $(grep -v launcher $T/census.out | tail -3)"
# a page is ok only where a browser finished loading it and it was answered 200
census_rows $T/census.out | grep -qE '^ +/ +[0-9]+ms +ok ' && ok "the board (/) loaded in a browser" || bad "the board did not load: $(census_rows $T/census.out | grep -E '^ +/ ' | cut -c1-200)"
n=$(census_rows $T/census.out | grep -cE 'ms +ok '); m=$(census_rows $T/census.out | grep -cE ' (failed|timed-out) ')
[ "$n" -gt 1 ] && [ "$m" = 0 ] && ok "$n of the dashboard's pages loaded, none failed" || bad "census pages: $n loaded, $m failed"
nm=$(census_rows $T/census.out | grep -E ' (no-instance|not-measured) ' | awk '{print $1}' | tr '\n' ' ')
[ -z "$nm" ] || pending "pages this clutch has nothing to show on, or the census had no time for, not loaded: $nm"
# round 4: the census image is built by the classic builder FROM the release's id and named only by
# its anchor (nido-pin:<id>) — its id recorded on the control volume, no tag a build could move
census_images() {
  docker images --format '{{.Repository}}:{{.Tag}}' | grep '^nido-pin:' | while read -r i; do
    case "$(docker image inspect -f '{{range .Config.Env}}{{println .}}{{end}}' "$i" 2>/dev/null)" in
      *PLAYWRIGHT_BROWSERS_PATH=*NIDO_RELEASE=${C}[12]*|*NIDO_RELEASE=${C}[12]*PLAYWRIGHT_BROWSERS_PATH=*) echo "$i";;
    esac
  done
}
ci=$(census_images | head -1)
case "$ci" in nido-pin:*) ok "its image $ci was built through the gate, named by its anchor";; *) bad "no census image (nido-pin anchor of a browser image of this release)";; esac
[ -n "$ci" ] && docker image ls --format '{{.Repository}}' | grep -q '^nido-census$' && bad "a nido-census tag exists: the census is named by its id only" || true
[ -n "$ci" ] && in_cli "grep -rlx 'sha256:${ci#nido-pin:}' /nido/ctl/images >/dev/null" \
  && ok "its content id is recorded on the control volume" || bad "the census image's id is not recorded on the control volume"
[ -n "$ci" ] \
  && [ -n "$(docker run --rm "$ci" sh -c 'command -v agent-browser && command -v chromium')" ] && ok "and carries agent-browser and a browser" || bad "the census image has no browser"
grep -q "census · building its image" $T/census.out && ok "the census asked the core for its image and waited for its build" || bad "the census did not build its image on demand"
nido census :project demo :loads 3 > $T/census2.out 2>&1 && ! grep -q "building its image" $T/census2.out \
  && ok "a second census reuses the image" || bad "the second census: $(grep -v launcher $T/census2.out | tail -3)"
[ "$(census_images | wc -l | tr -d ' ')" = 1 ] && ok "one census image, however often it ran" || bad "census images: $(census_images | tr '\n' ' ')"
nido census :project demo :loads 3 :port 1 > $T/census3.out 2>&1 && bad "a census of a port nothing answers on exited 0" \
  || { grep -q "census FAILED" $T/census3.out && ok "a census no page of which loads exits non-zero, saying so" || bad "the census of a dead port: $(grep -v launcher $T/census3.out | tail -3)"; }

step "pages of s1's app, loaded in a browser on the clutch's network: each one's status and what it shows"
# page <url> <text its body holds>: the browser of the census's image, in a container of its own
page() {
  r=$(docker run --rm -u $UIDGID -e HOME=/tmp --network $P "$ci" sh -c 'b="agent-browser --session v --args --no-sandbox"; $b open "$0" >/dev/null 2>/tmp/e || { cat /tmp/e; exit 1; }
    $b eval "JSON.stringify([performance.getEntriesByType(\"navigation\")[0].responseStatus, location.href, document.body.innerText])"' "$1" 2>&1) && e=0 || e=$?
  r=$(printf '%s' "$r" | tr '\n' ' ')
  case "$e $r" in "0 "*"[200,"*"$2"*) ok "$1 → 200, showing \"$2\"";; *) bad "$1 (exit $e): $(printf '%s' "$r" | cut -c1-300)";; esac
}
if [ -n "$ci" ]; then
  page "http://s1.demo:8080/" "demo app s1 db=$S1 demo project"
  page "http://s1.demo:8080/go" "s1.demo:8080/landed"   # the redirect the app builds, followed
else
  bad "no census image, so no browser to load s1's pages in"
fi

step "a later tag of the service's image name (a CI build's) changes nothing nido runs"
docker tag $R1 $P-pgimg:18
docker rm -f $P-demo-pg >/dev/null
nido session:up :project demo s1 :wait true > $T/s1r.out 2>&1 && ok "up s1 made the pg service again" || bad "up s1 after the pg container went: $(grep -v launcher $T/s1r.out | tail -5)"
pimg=$(docker inspect -f '{{.Config.Image}}' $P-demo-pg 2>/dev/null)
[ "$pimg" = "$PGIMG_ID" ] && ok "it runs the recorded content ($pimg), not what $P-pgimg:18 names now" || bad "pg runs $pimg after the retag (recorded $PGIMG_ID)"
docker tag "$PGIMG_ID" $P-pgimg:18

step "down s2 stops its container and keeps it; destroy releases and removes"
# a chat of its own runs in it first, as the UI specialist's does: started and greeted, never prompted
wt1=$(docker inspect -f '{{.Config.WorkingDir}}' $P-demo-s1 2>/dev/null); wt2=$(docker inspect -f '{{.Config.WorkingDir}}' $P-demo-s2 2>/dev/null)
docker exec -i nido-$C-dashboard sh -c 'cat > /tmp/chat.clj' < $T/chat.clj   # the dashboard may have been made anew since
CHE="-e VCHAT=verify-s2 -e VSESSION=demo/s2 -e VDIR=$wt1"; r=$(chat nido-$C-dashboard ask)
case "$r" in *"is not session demo/s2's worktree"*) ok "a chat of s2 is given no other session's worktree";; *) bad "a chat of s2 in s1's worktree: $r";; esac
CHE="-e VCHAT=verify-s2 -e VSESSION=demo/s2 -e VDIR=$wt2"; r=$(chat nido-$C-dashboard ask)
SCH=$(echo "$r" | sed -n 's/.*:host "\([^"]*\)".*/\1/p'); r=$(chat nido-$C-dashboard greet); CHE=""
case "$SCH $r" in nido-$C-chat-*'"fresh":true'*) ok "s2's own chat runs, in $SCH, and greets";; *) bad "s2's own chat: ${SCH:-no container} $r";; esac
[ "$(docker inspect -f '{{.State.Running}} {{index .Config.Labels "nido.session"}} {{.Config.WorkingDir}}' "${SCH:-none}" 2>/dev/null)" = "true demo/s2 $wt2" ] \
  && ok "it says whose it is, and works in s2's worktree" || bad "the chat's container: $(docker inspect -f '{{json .Config.Labels}} {{.Config.WorkingDir}}' "${SCH:-none}" 2>&1 | tail -1)"
nido session:down :project demo s2 > $T/d2.out 2>&1 && ok "session:down s2 exited 0" || bad "down s2: $(tail -5 $T/d2.out)"
[ -n "$SCH" ] && [ "$(running "$SCH")" = missing ] && ok "the down ended its chat: $SCH is gone" || bad "s2 is down and its chat's container is ${SCH:+$(running "$SCH")}"
[ "$(running $P-demo-s2)" = false ] && ok "$P-demo-s2 stopped, kept" || bad "s2 after down: $(running $P-demo-s2)"
[ "$(psql_pg "select count(*) from pg_database where datname='$S2'")" = 1 ] && ok "s2's database kept across down" || bad "s2's database gone at down"
nido session:up :project demo s2 :wait true > $T/s2c.out 2>&1 && [ "$(running $P-demo-s2)" = true ] && ok "up s2 again starts the kept container" || bad "up s2 again: $(tail -5 $T/s2c.out)"
a2=$(curl -s -H "Host: s2.demo.localhost:$PORT" http://127.0.0.1:$PORT/ || true)
case "$a2" in "demo app s2"*) ok "and its app (re-evaluated) answers again";; *) bad "s2 app after restart: $a2";; esac

step "a credential stored while sessions run: they are named, and a down and an up takes it; no session hook writes it"
# a value of this run's own, no real token: neither session was made with a Notion token
NV="verify-notion-$C-$$"
has_nv() { docker exec $P-demo-$1 sh -c 'test "${NOTION_TOKEN:-}" = "$0"' "$NV"; }
id2=$(docker inspect -f '{{.Id}}' $P-demo-s2 2>/dev/null)
so=$(printf '%s' "$NV" | nido runtime:secret:put nido-notion 2>&1 | grep -v launcher)
case "$so" in *demo/s1*demo/s2*) ok "the verb that stores it names the sessions still on the old one: $(echo "$so" | tail -1 | cut -c1-220)";; *) bad "secret:put names no running session: $so";; esac
case "$so" in *"$NV"*) bad "the verb printed the credential";; *) ok "and prints nothing of the credential";; esac
nido session:up :project demo s1 :wait true > $T/s1n.out 2>&1 && e=0 || e=$?
if has_nv s1; then bad "an up of running s1 replaced its container"
elif [ "$e" = 0 ] && [ "$(running $P-demo-s1)" = true ]; then ok "an up of running s1 leaves it as it is"
else bad "up of running s1 exited $e, its container running: $(running $P-demo-s1): $(grep -v launcher $T/s1n.out | tail -4)"; fi
in_cli 'rm -f /nido/code/demo-worktrees/s2/.setup-ran; echo kept > /nido/code/demo-worktrees/s2/.verify-kept'
nido session:down :project demo s2 > $T/d2n.out 2>&1
nido session:up :project demo s2 :wait true > $T/s2n.out 2>&1 && ok "s2 down and up" || bad "up s2: $(grep -v launcher $T/s2n.out | tail -5)"
[ "$(docker inspect -f '{{.Id}}' $P-demo-s2 2>/dev/null)" != "$id2" ] && ok "s2's container was made again" || bad "s2 kept the container made before the credential"
has_nv s2 && ok "and has the credential stored since" || bad "s2 does not have the new credential"
in_cli 'test -f /nido/code/demo-worktrees/s2/.setup-ran && test -f /nido/code/demo-worktrees/s2/.verify-kept' && ok "its setup ran again, its worktree as it was" || bad "s2's setup or worktree after it was made again"
[ "$(psql_pg "select count(*) from pg_database where datname='$S2'")" = 1 ] && ok "and its database is the one it had" || bad "s2's database after it was made again"
a2=$(curl -s -H "Host: s2.demo.localhost:$PORT" http://127.0.0.1:$PORT/ || true)
case "$a2" in "demo app s2"*) ok "its app answers";; *) bad "s2's app after it was made again: $a2";; esac
case "$(docker inspect -f '{{json .Config.Labels}} {{json .Args}}' $P-demo-s2)$(in_cli 'cat $NIDO_HOME/state/*/made-with.edn $NIDO_HOME/credential-changes/* 2>/dev/null')" in
  *"$NV"*) bad "the credential is in s2's labels, argv or what nido records of when it changed";; *'"nido.session"'*':credentials-at'*) ok "no label, argv or record of nido's holds the credential";; *) bad "s2's labels, or nido's record of what it was made with, were not read";; esac
# a hook may run in the dashboard's container and in the cli: both mount the secrets, both
# hand the claude volume every session and Job mounts
for c in dashboard cli; do
  hk=$(docker exec -i nido-$C-$c sh -c 'f=$HOME/.claude/verify-env-$$; : > "$f"; echo "{}" | CLAUDE_ENV_FILE="$f" bb --config /opt/nido/src/bb.edn nido:session:hook SessionStart >/dev/null 2>&1; echo "ran=$?"; cat "$f"; rm -f "$f"' 2>&1)
  case "$hk" in *"$NV"*) bad "$c: a session's start wrote the Notion token to its env file";; *ran=0*) ok "$c: a session's start writes no credential to its env file";; *) bad "$c: the session hook did not run: $(echo "$hk" | cut -c1-200)";; esac
done
docker run --rm --mount type=volume,src=$P-claude,dst=/c,readonly $R1 sh -c 'grep -rqF "$0" /c; echo "grep=$?"' "$NV" > $T/grepc.out 2>&1
grep -q '^grep=1$' $T/grepc.out && ok "nothing on the claude volume holds it" || bad "the claude volume holds the Notion token, or was not read: $(cat $T/grepc.out | tail -2)"

# s2 holds a file no commit has, .verify-kept
nido session:destroy :project demo s2 > $T/x-s2w.out 2>&1 && bad "s2 was destroyed with uncommitted work in its worktree" || ok "a destroy of s2, whose worktree holds a new file, is refused"
grep -q "^Message: *Refusing to destroy session s2: .* would take work with it — 1 uncommitted file: ?? .verify-kept. Commit or discard it" $T/x-s2w.out && ok "naming that file and nothing nido wrote there" || bad "the refusal: $(grep '^Message' $T/x-s2w.out | cut -c1-400)"
[ "$(running $P-demo-s2)/$(psql_pg "select count(*) from pg_database where datname='$S2'")" = false/1 ] && in_cli 'test -f /nido/code/demo-worktrees/s2/.verify-kept' && ok "s2 is stopped, and its container, database and worktree are kept" || bad "after the refusal: container $(running $P-demo-s2)"
in_cli 'rm -f /nido/code/demo-worktrees/s2/.verify-kept'
for s in s1 s2; do
  nido session:destroy :project demo $s > $T/x-$s.out 2>&1 && ok "session:destroy $s exited 0" || bad "destroy $s: $(tail -5 $T/x-$s.out)"
  [ "$(running $P-demo-$s)" = missing ] && ok "$P-demo-$s removed" || bad "$P-demo-$s: $(running $P-demo-$s)"
  [ "$(psql_pg "select count(*) from pg_database where datname='$(sid $s)'")/$(psql_pg "select count(*) from pg_roles where rolname='$(sid $s)'")" = 0/0 ] \
    && ok "$s's database and role released" || bad "$s's database or role kept"
  in_cli "test ! -e /nido/code/demo-worktrees/$s" && ok "$s's worktree removed" || bad "$s's worktree kept"
done
[ "$(running $P-demo-pg)" = true ] && ok "the project's pg service runs on for the next session" || bad "pg after destroys: $(running $P-demo-pg)"

step "a verb container: no session verb ran in the core; each left nothing behind"
[ -z "$(docker ps -aq --filter label=nido.clutch=$C --filter label=nido.role=verb --filter status=running)" ] \
  && ok "no verb container runs once its verb has answered" || bad "verb containers still run: $(docker ps --filter label=nido.role=verb --format '{{.Names}}' | tr '\n' ' ')"
in_cli 'ls $NIDO_HOME/runtime/verbs/*/exit >/dev/null 2>&1' && ok "each verb wrote its exit on the home volume" || bad "no verb exit written"

step "a session started from the dashboard's path (the dashboard container reaches no runtime)"
docker exec -i "nido-$C-dashboard" bb --config /opt/nido/src/bb.edn nido:session:up :project demo s3 :wait true > $T/s3.out 2>&1 \
  && ok "up s3 from the dashboard's container exited 0" || bad "up s3 from the dashboard: $(grep -v launcher $T/s3.out | tail -5)"
a3=$(curl -s -H "Host: s3.demo.localhost:$PORT" http://127.0.0.1:$PORT/ || true)
case "$a3" in "demo app s3 db=$(sid s3)"*) ok "and s3's app answers through the routing";; *) bad "s3 app: $a3";; esac
nido session:destroy :project demo s3 > $T/x-s3.out 2>&1 && ok "s3 destroyed" || bad "destroy s3: $(tail -5 $T/x-s3.out)"

step "a provision that fails halfway is undone, and the next up provisions again"
S4=$(sid s4)
# the start failure it keeps would fire the clutch's built-in recovery (an agent turn): intake halted
nido halt >/dev/null 2>&1 || true
psql_pg "CREATE DATABASE \"$S4\"" >/dev/null   # the second provision step will collide with it
nido session:up :project demo s4 :wait true > $T/s4.out 2>&1 && bad "up s4 succeeded over a colliding database" || ok "up s4 failed at its second provision step"
[ "$(psql_pg "select count(*) from pg_roles where rolname='$S4'")/$(psql_pg "select count(*) from pg_database where datname='$S4'")" = 0/0 ] \
  && ok "the failed provision released what its steps made (role and database gone)" || bad "a half-made copy was left"
nido session:up :project demo s4 :wait true > $T/s4b.out 2>&1 && ok "the next up of s4 provisions and starts it" || bad "up s4 again: $(grep -v launcher $T/s4b.out | tail -5)"
[ "$(psql_pg "select count(*) from pg_database where datname='$S4'")" = 1 ] && ok "s4's database made once" || bad "s4's database"
nido session:destroy :project demo s4 > $T/x-s4.out 2>&1 && ok "s4 destroyed" || bad "destroy s4: $(tail -5 $T/x-s4.out)"
in_cli 'rm -rf $NIDO_HOME/failures' ; nido coordinator:resume >/dev/null 2>&1 || true

step "what nido writes into a worktree stays out of the change (a jj project; decision 10)"
in_cli 'set -e; g="git -c user.name=nido -c user.email=nido@localhost"
  git init -q --bare -b main /nido/code/jjdemo-origin.git
  mkdir -p /nido/code/jjdemo && cd /nido/code/jjdemo && git init -q -b main
  mkdir -p hooks/git && printf "#!/bin/sh\necho verify-hook-refused\nexit 1\n" > hooks/git/commit-msg
  echo "jj demo" > README && $g add README hooks && $g commit -qm init
  git remote add origin /nido/code/jjdemo-origin.git && git push -q origin main && git fetch -q origin
  jj git init --colocate >/dev/null 2>&1 || jj git init --colocate . >/dev/null 2>&1
  test -d .jj
  mkdir -p $NIDO_HOME/projects/jjdemo && cat > $NIDO_HOME/projects/jjdemo/session.edn' <<'EDN'
{:services []
 :setup [{:name "git-hooks" :required? true
          :command "h=$(cd \"$(jj git root)\" && pwd)/hooks && mkdir -p \"$h\" && install -m 755 hooks/git/commit-msg \"$h/commit-msg\""}]}
EDN
nido project:add jjdemo /nido/code/jjdemo 2>&1 | grep -v launcher | sed 's/^/  | /' || true
nido session:up :project jjdemo j1 :wait true > $T/j1.out 2>&1 && ok "session:up jjdemo/j1 exited 0" || bad "up j1: $(grep -v launcher $T/j1.out | grep -v -E '^[a-z][a-z.-]+(/[^ ]+)? +- ' | tail -6)"
jwt=$(docker inspect -f '{{.Config.WorkingDir}}' $P-jjdemo-j1 2>/dev/null)
js=$(docker exec -w "$jwt" $P-jjdemo-j1 sh -c 'test -f .claude/settings.local.json && test -d .jj && jj st' 2>&1)
case "$js" in *"The working copy has no changes."*) ok "j1's worktree ($jwt) holds nido's .claude/settings.local.json and \`jj st\` there is clean";; *) bad "jj st in j1: $js";; esac
jl=$(docker exec -w "$jwt" $P-jjdemo-j1 jj file list 2>&1)
case "$jl" in *settings.local.json*) bad "jj tracks nido's settings file: $jl";; *README*) ok "and jj tracks none of it";; *) bad "jj file list in j1: $jl";; esac
# r7-sessions I1: a person's config moved aside a second time is <path>.nido-backup.<n>; jj ignores
# every name write-config! can leave there (the image's /etc/nido/gitignore: *.nido-backup*)
jb=$(docker exec -w "$jwt" $P-jjdemo-j1 sh -c 'for f in local.edn.nido-backup local.edn.nido-backup.2 x.env.nido-backup.3; do echo mine > "$f"; done; jj st; jj file list' 2>&1)
case "$jb" in *nido-backup*) bad "jj snapshots a numbered backup: $jb";; *"The working copy has no changes."*) ok "jj ignores <path>.nido-backup and <path>.nido-backup.<n> in a session worktree";; *) bad "jj st with backups in j1: $jb";; esac

step "a push the project's own commit-msg hook rejects is refused, by the gate Claude Code runs in the session"
# the hook command nido wrote into j1's settings, given what Claude Code gives it; the push is run, as
# Claude Code would run it, only where that answers other than 2
cat > $T/gated.sh <<'SH'
set -u
g=$(jq -r '.hooks.PreToolUse[].hooks[].command | select(test("nido:commit:gate"))' .claude/settings.local.json | head -1)
[ -n "$g" ] || { echo "no gate in the session's settings"; exit 9; }
jq -n --arg c "$1" --arg d "$PWD" '{hook_event_name: "PreToolUse", tool_name: "Bash", cwd: $d, tool_input: {command: $c}}' | sh -c "$g"
e=$?; echo "gate=$e"
[ $e = 2 ] || { sh -c "$1"; echo "push=$?"; }
SH
docker cp $T/gated.sh $P-jjdemo-j1:/tmp/gated.sh >/dev/null
docker exec -w "$jwt" $P-jjdemo-j1 sh -c 'echo change > changed && JJ_USER=verify JJ_EMAIL=verify@nido.invalid jj commit -m "a message the hook rejects" && jj bookmark create -r @- verify-gate' > $T/jc.out 2>&1 \
  && ok "j1 holds a commit to push" || bad "the commit in j1: $(tail -4 $T/jc.out)"
gp='jj git push --allow-new -b verify-gate'
docker exec "$P-jjdemo-j1" sh -c 'jj git push --help | grep -q allow-new' 2>/dev/null || gp='jj git push -b verify-gate'
go=$(docker exec -w "$jwt" $P-jjdemo-j1 sh /tmp/gated.sh "$gp" 2>&1)
case "$go" in *verify-hook-refused*"gate=2"*) ok "the gate refused the push with the hook's own words";; *) bad "the gate let it by: $(echo "$go" | tail -5)";; esac
refs() { in_cli 'git -C /nido/code/jjdemo-origin.git for-each-ref --format="%(refname:short)" refs/heads' | tr '\n' ' '; }
case "$(refs)" in *verify-gate*) bad "the refused push reached the remote";; *main*) ok "and nothing reached the remote";; *) bad "the remote's branches could not be read: $(refs)";; esac
# the same push with a hook that accepts goes through, so what stopped it was the hook
docker exec -w "$jwt" $P-jjdemo-j1 sh -c 'printf "#!/bin/sh\nexit 0\n" > "$(cd "$(jj git root)" && pwd)/hooks/commit-msg"'
go=$(docker exec -w "$jwt" $P-jjdemo-j1 sh /tmp/gated.sh "$gp" 2>&1)
case "$go $(refs)" in *"gate=0"*"push=0"*verify-gate*) ok "with a hook that accepts it, the same push goes through";; *) bad "the push under an accepting hook: $(echo "$go" | tail -5) · $(refs)";; esac
nido session:destroy :project jjdemo j1 > $T/xj1.out 2>&1 && ok "j1 destroyed" || bad "destroy j1: $(grep -v launcher $T/xj1.out | tail -5)"

step "a session's preview, opened from its chat, under a host name on the dashboard's published port"
# a UI chat of the nido project, as its records hold one (this clutch lands no nido, so its panel offers
# none to start), over a worktree whose dashboard answers one path of its own: a git worktree of a
# project's checkout, so the session's own verbs end it
PV=c-verify-preview
in_cli "set -e; mkdir -p /nido/code/nido /nido/code/nido-worktrees \$NIDO_HOME/projects/nido
  cp -R /opt/nido/src/src /opt/nido/src/resources /opt/nido/src/libraries /opt/nido/src/bb.edn /nido/code/nido/
  echo '{:services []}' > \$NIDO_HOME/projects/nido/session.edn
  cat >> /nido/code/nido/src/nido/ui/server.clj <<'CLJ'

(let [h handle-request] (defn handle-request [r] (case (:uri r) \"/_verify\" {:status 200 :body \"the session's own code\"} \"/_holds\" {:status 200 :body (pr-str {:held (filterv (fn [p] (.exists (java.io.File. (str p)))) [\"/nido/secrets\" \"/nido/ctl\"]) :told (filterv (fn [k] (System/getenv k)) [\"NIDO_SECRETS\" \"NIDO_CTL_SOCKET\"])})} (h r))))
CLJ
  cd /nido/code/nido && git init -q -b main && git add -A && git -c user.name=nido -c user.email=nido@localhost commit -qm init
  git worktree add -q -b $PV /nido/code/nido-worktrees/$PV
  cp \$NIDO_HOME/projects.edn /tmp/projects.before
  bb --config /opt/nido/src/bb.edn -e '(let [f (str (System/getenv \"NIDO_HOME\") \"/projects.edn\")] (spit f (pr-str (assoc (clojure.edn/read-string (slurp f)) \"nido\" {:directory \"/nido/code/nido\"}))))'
  bb --config /opt/nido/src/bb.edn -e '(require (quote nido.ui.side-chat)) ((resolve (quote nido.ui.side-chat/append!)) \"$PV\" :started nil {:role :ui})'" > $T/pv.out 2>&1 \
  || bad "the preview's chat and worktree: $(grep -v launcher $T/pv.out | tail -4)"
for how in "GET" "POST"; do
  pl=$(curl -s -m 60 -X $how -o $T/pv.body -w '%{http_code}' "http://localhost:$PORT/_chat/c/$PV/preview" || true)
  case "$how $pl" in "GET 404"|"POST 403") ok "without the key a $how starts no preview ($pl)";; *) bad "an unkeyed $how of the preview answered $pl: $(head -c 300 $T/pv.body 2>/dev/null)";; esac
done
[ "$(in_cli "ls \$NIDO_HOME/previews 2>/dev/null | grep -c $PV")" = 0 ] && ok "and none runs" || bad "an unkeyed request started a preview"
KEY=$(nido ui:open 2>&1 | grep -v launcher | tail -1 | sed -n 's/.*key=\([0-9a-f]*\).*/\1/p')
[ -n "$KEY" ] || bad "nido ui:open gave no key"
ask_pv() { printf 'header = "x-nido-key: %s"\n' "$KEY" | curl -s -m 90 -K - -X POST -o $T/pv.body -w '%{http_code}' "http://localhost:$PORT/_chat/c/$PV/preview" || true; }
# one that waits for memory answers 502 saying so and starts by itself: asked again, for 5 minutes
open_pv() {
  _w=0
  while :; do
    _pl=$(ask_pv)
    [ "$_pl" = 502 ] && grep -q 'waits for memory' $T/pv.body && [ $_w -lt 60 ] || break
    _w=$((_w+1)); sleep 5
  done
  echo "$_pl"
}
# empty where there is no record, whatever sed exits with: what reads it says FAIL
pv_enc() { in_cli "sed -n 's/.*:enclosure \"\([^\"]*\)\".*/\1/p' \$NIDO_HOME/previews/nido--$PV.edn 2>/dev/null" || true; }
# the preview as nido's own records have it: its leases, its record and the ports it holds
pv_held() { in_cli "bb --config /opt/nido/src/bb.edn -e '(require (quote nido.boot.launcher) (quote nido.platform.admission)) (nido.boot.launcher/bind!) (println :leases (count (filter (comp #{:preview} :kind) (:leases (nido.platform.admission/status)))) :waits (count (filter (comp #{:preview} :kind) (:waiters (nido.platform.admission/status)))) :record (if (.exists (java.io.File. (str (System/getenv \"NIDO_HOME\") \"/previews/nido--$PV.edn\"))) 1 0) :ports (count (filter #{\"preview:nido/$PV\"} (vals (try (clojure.edn/read-string (slurp (str (System/getenv \"NIDO_HOME\") \"/state/ports.edn\"))) (catch Exception _ {}))))))'" 2>&1 | grep '^:leases' | tail -1; }
pv_gone() { # container, by what
  [ "$(running "$1")" = missing ] && ok "$2 ended the preview: its container is gone" || bad "after $2 the preview's container is $(running "$1")"
  h=$(pv_held); [ "$h" = ":leases 0 :waits 0 :record 0 :ports 0" ] && ok "with its lease, its record and its port" || bad "$2 left of the preview: $h"
}
pl=$(open_pv)
case "$pl $(cat $T/pv.body 2>/dev/null)" in "200 http://$PV.nido.preview.localhost:$PORT/"*) ok "with it the chat's preview is at $(cat $T/pv.body)";; *) bad "the preview answered $pl: $(head -c 300 $T/pv.body 2>/dev/null)";; esac
PVE=$(pv_enc)
case "$PVE" in nido-ctr-*) ok "it runs in a container of its own, $PVE";; *) bad "the preview's record names no container: $PVE";; esac
h=$(pv_held); [ "$h" = ":leases 1 :waits 0 :record 1 :ports 1" ] && ok "admitted: it holds one lease of its kind, a record and a port" || bad "the running preview holds: $h"
PR="--resolve $PV.nido.preview.localhost:$PORT:127.0.0.1"
b=$(curl -s -m 60 $PR "http://$PV.nido.preview.localhost:$PORT/_verify" || true)
[ "$b" = "the session's own code" ] && ok "a browser of the host reads the session's own code there" || bad "the preview's page: $(echo "$b" | head -c 300)"
b=$(curl -s -m 60 -o $T/pv.html -w '%{http_code}' $PR "http://$PV.nido.preview.localhost:$PORT/" || true)
[ "$b" = 200 ] && grep -qi '<html' $T/pv.html && grep -qi '</html>' $T/pv.html && ok "and the whole board" || bad "the preview's board answered $b: $(head -c 200 $T/pv.html)"
n=$(curl -s -o /dev/null -w '%{http_code}' -H "Host: nope.nido.preview.localhost:$PORT" http://127.0.0.1:$PORT/ || true)
[ "$n" = 404 ] && ok "a preview that does not run answers 404" || bad "an unknown preview answered $n"
b=$(curl -s -m 60 $PR "http://$PV.nido.preview.localhost:$PORT/_holds" || true)
[ "$b" = "{:held [], :told []}" ] && ok "from inside it, neither /nido/secrets nor /nido/ctl is there, nor named" || bad "the preview's process holds: $(echo "$b" | head -c 300)"
docker exec "$PVE" sh -c 'test ! -e /nido/secrets && test ! -e /nido/ctl && test -d /nido/code' && ok "nor in its container" || bad "the preview's container mounts the secrets or the control volume"
docker rm -f nido-$C-dashboard >/dev/null
boot $R1 nido:runtime:up :clutch $C :user $UIDGID :port $PORT :volumes $VOLS > $T/pvup.out 2>&1 || true
for i in $(seq 60); do curl -sf -m 2 -o /dev/null "http://localhost:$PORT/" && break; sleep 1; done
b=$(curl -s -m 60 $PR "http://$PV.nido.preview.localhost:$PORT/_verify" || true)
[ "$b" = "the session's own code" ] && ok "a dashboard made anew still joins to it" || bad "after the dashboard was replaced the preview answered: $(echo "$b" | head -c 300)"
# its end: the session's own verbs end it, each in a verb container that did not start it
nido session:down :project nido $PV > $T/pvdown.out 2>&1 && ok "session:down exited 0" || bad "down of the preview's session: $(grep -v launcher $T/pvdown.out | tail -4)"
pv_gone "$PVE" "the session's down"
pl=$(open_pv); case "$pl $(cat $T/pv.body)" in "502 "*"is down. Bring it up first"*) ok "and none starts while the session is down";; *) bad "a preview of a session that is down answered $pl: $(head -c 300 $T/pv.body)";; esac
nido session:up :project nido $PV :wait true > $T/pvup2.out 2>&1 && ok "the session is up again" || bad "up of the preview's session: $(grep -v launcher $T/pvup2.out | tail -4)"
pl=$(open_pv); PVE2=$(pv_enc)
case "$pl $PVE2" in "200 nido-ctr-"*) [ "$PVE2" != "$PVE" ] && ok "and its preview starts again, in $PVE2" || bad "the preview is still $PVE";; *) bad "after an up the preview answered $pl: $(head -c 300 $T/pv.body)";; esac
nido session:destroy :project nido $PV > $T/pvx.out 2>&1 && ok "session:destroy exited 0" || bad "destroy of the preview's session: $(grep -v launcher $T/pvx.out | tail -4)"
pv_gone "${PVE2:-none}" "the session's destroy"
in_cli "test ! -e /nido/code/nido-worktrees/$PV" && [ "$(running $P-nido-$PV)" = missing ] && ok "its worktree and its container are gone too" || bad "the destroy left the worktree or $P-nido-$PV ($(running $P-nido-$PV))"
pl=$(open_pv); case "$pl" in 200|000|403|"") false;; esac && [ -z "$(pv_enc)" ] && ok "and none starts of it any more ($pl)" || bad "a preview of a destroyed session answered $pl"
in_cli 'cp /tmp/projects.before $NIDO_HOME/projects.edn; rm -rf $NIDO_HOME/side-chats/'$PV' $NIDO_HOME/projects/nido /nido/code/nido /nido/code/nido-worktrees'
for e in "$PVE" "${PVE2:-}"; do case "$e" in nido-ctr-*) docker rm -f "$e" >/dev/null 2>&1 || true;; esac; done   # the containers nido recorded
in_cli "rm -f \$NIDO_HOME/previews/nido--$PV.edn"

step "a CI run killed half way leaves nothing: no container, network, volume or checkout"
# the demo's CI, declared for this step alone: it makes one of each through the CI gate and then hangs
nido session:up :project demo ci1 :wait true > $T/ci1.out 2>&1 || bad "up ci1: $(grep -v launcher $T/ci1.out | tail -4)"
in_cli 'cp $NIDO_HOME/projects/demo/session.edn /tmp/demo.before
bb -e "$(cat)"' <<'CLJ' || bad "the demo's CI was not declared"
(let [f (str (System/getenv "NIDO_HOME") "/projects/demo/session.edn")]
  (spit f (pr-str (assoc-in (clojure.edn/read-string (slurp f)) [:project-commands :hang]
                            {:ci-gate true :cap "2g" :timeout-ms 1800000 :checkout :committed :cwd "{{session.checkout}}"
                             :cmd "set -e; docker network create ci-hang-net; docker volume create ci-hang-vol; docker run -d --name ci-hang --network ci-hang-net -v ci-hang-vol:/v \"$NIDO_CI_IMAGE\" sleep 1500; echo hanging; sleep 1500"}))))
CLJ
cwt=$(docker inspect -f '{{.Config.WorkingDir}}' $P-demo-ci1 2>/dev/null) || cwt=/nido/code/ci1-is-not-up
ctmp=/nido/code/.ci-tmp/$(echo "${cwt#/nido/code/}" | sed 's/_/__/g; s,/,_-,g')
docker exec -w "$cwt" $P-demo-ci1 sh -c 'git add -A && git -c user.name=verify -c user.email=verify@nido.invalid commit -q --no-verify -m "verify: what ci1 changed"' >/dev/null 2>&1 || true
own="label=nido-ci.owner=$C:$cwt"
ci_left() { echo "containers $(docker ps -aq --filter "$own" | wc -l | tr -d ' ') networks $(docker network ls -q --filter "$own" | wc -l | tr -d ' ') volumes $(docker volume ls -q --filter "$own" | wc -l | tr -d ' ') checkouts $(in_cli "ls $ctmp/run-checkouts 2>/dev/null | wc -l" | tr -d ' ')"; }
# the pid it printed, and no other: `nido` and its bb are one process, by exec
docker exec -d -w "$cwt" $P-demo-ci1 sh -c 'echo $$ > /tmp/hang.pid; exec nido run :project demo ci1 hang > /tmp/hang.out 2>&1'
for i in $(seq 90); do [ "$(ci_left)" = "containers 1 networks 1 volumes 1 checkouts 1" ] && break; sleep 2; done
made=$(ci_left); [ "$made" = "containers 1 networks 1 volumes 1 checkouts 1" ] && ok "half way, the run holds one of each" || bad "the run made: $made · $(docker exec $P-demo-ci1 tail -5 /tmp/hang.out 2>&1 | tr '\n' ' ')"
# its Job's container is on the CI gate's network, working in ci1's worktree; no other CI runs here
hj=""; for x in $(docker ps -q --filter network=$P-ci --filter name=^/nido-ctr-); do [ "$(docker inspect -f '{{.Config.WorkingDir}}' $x)" = "$cwt" ] && hj="$hj $x"; done
[ "$(echo $hj | wc -w | tr -d ' ')" = 1 ] || bad "its Job's container is not one: '$hj'"
docker exec $P-demo-ci1 sh -c 'kill -9 "$(cat /tmp/hang.pid)"' || bad "the run could not be killed"
for x in $hj; do docker kill $x >/dev/null 2>&1 || true; done
# the checkout is seen as nobody's once its run's lock has gone unrenewed for 45 s; the core looks again after a wait that grows
for i in $(seq 60); do [ "$(ci_left)" = "containers 0 networks 0 volumes 0 checkouts 0" ] && break; sleep 5; done
[ "$(ci_left)" = "containers 0 networks 0 volumes 0 checkouts 0" ] && ok "killed, nothing of it is left after about $(( i * 5 ))s" || bad "five minutes after the kill: $(ci_left)"
in_cli "mkdir -p $ctmp/logs-kept && echo kept > $ctmp/logs-kept/log && cp /tmp/demo.before \$NIDO_HOME/projects/demo/session.edn"
nido session:destroy :project demo ci1 > $T/ci1x.out 2>&1 || bad "destroy ci1: $(grep -v launcher $T/ci1x.out | tail -4)"
in_cli "test ! -e $ctmp" && ok "and the session's destroy removes the logs its CI kept" || bad "left after the destroy: $(in_cli "find $ctmp | head -5" | tr '\n' ' ')"

step "a release that fails part-way stays owed, and the next provision pays it first (r4-sessions I2)"
S6=$(sid s6)
nido halt >/dev/null 2>&1 || true
nido session:up :project demo s6 :wait true > $T/s6.out 2>&1 && ok "up s6" || bad "up s6: $(grep -v launcher $T/s6.out | tail -5)"
psql_pg "CREATE DATABASE \"extra_$S6\" OWNER \"$S6\"" >/dev/null   # what a killed test JVM leaves: DROP ROLE now fails
nido session:destroy :project demo s6 > $T/x6.out 2>&1 && ok "destroy s6 completes though its release failed (not wedged)" || bad "destroy s6: $(grep -v launcher $T/x6.out | tail -5)"
grep -q "release is owed" $T/x6.out && ok "and says the release is owed" || bad "no word of the owed release: $(grep -v launcher $T/x6.out | tail -5)"
in_cli "test -f \$NIDO_HOME/runtime/owed-releases/$C/demo/pg--$S6.edn" && ok "the release is recorded owed" || bad "no owed release recorded for s6"
nido session:up :project demo s6 :wait true > $T/s6b.out 2>&1 && bad "up s6 provisioned over its unpaid release" || ok "the next up refuses while the owed release still fails"
grep -q "owed and failed again" $T/s6b.out && ok "naming it: $(grep -o '[^:]*owed and failed again[^.]*' $T/s6b.out | head -1 | cut -c1-140)" || bad "up s6's refusal: $(grep -v launcher $T/s6b.out | tail -3)"
psql_pg "DROP DATABASE \"extra_$S6\"" >/dev/null
nido session:up :project demo s6 :wait true > $T/s6c.out 2>&1 && ok "once what it tripped on is gone, up s6 pays the release and provisions" || bad "up s6 after the fix: $(grep -v launcher $T/s6c.out | tail -5)"
in_cli "test ! -e \$NIDO_HOME/runtime/owed-releases/$C/demo/pg--$S6.edn" && ok "the owed release is paid" || bad "s6's release still owed"
[ "$(psql_pg "select count(*) from pg_database where datname='$S6'")" = 1 ] && ok "s6's database made once" || bad "s6's database"
nido session:destroy :project demo s6 > $T/x6b.out 2>&1
[ "$(psql_pg "select count(*) from pg_database where datname='$S6'")/$(psql_pg "select count(*) from pg_roles where rolname='$S6'")" = 0/0 ] && ok "s6 destroyed, its copy released" || bad "s6's copy kept"
in_cli 'rm -rf $NIDO_HOME/failures'; nido coordinator:resume >/dev/null 2>&1 || true

step "a release whose client is ended while its command runs on: it is told by the runtime, and nothing is made over it"
S7=$(sid s7o); OWED=\$NIDO_HOME/runtime/owed-releases/$C/demo/pg--$S7.edn
nido halt >/dev/null 2>&1 || true
nido session:up :project demo s7o :wait true > $T/s7.out 2>&1 && ok "up s7o" || bad "up s7o: $(grep -v launcher $T/s7.out | tail -5)"
psql_pg "CREATE DATABASE \"extra_$S7\" OWNER \"$S7\"" >/dev/null
nido session:destroy :project demo s7o > $T/x7.out 2>&1
in_cli "test -f $OWED" && ok "s7o's DROP ROLE is owed" || bad "no owed release of s7o: $(grep -v launcher $T/x7.out | tail -5)"
psql_pg "DROP DATABASE \"extra_$S7\"" >/dev/null
# an open transaction on the role, from a container of its own: DROP ROLE waits for it. psql sits idle in
# it, so the transaction ends with the container
docker run -d --name $P-locker --network $P --memory 128m -e PGPASSWORD=password $P-pgimg:18 sh -c "{ echo 'BEGIN;'; echo 'COMMENT ON ROLE \"$S7\" IS NULL;'; sleep 900; } | psql -h $P-demo-pg -U user -d postgres" >/dev/null
i=0; until docker logs $P-locker 2>&1 | grep -q COMMENT || [ $i -ge 30 ]; do i=$((i+1)); sleep 1; done
[ $i -lt 30 ] || bad "nothing holds s7o's role: $(docker logs $P-locker 2>&1 | tail -2)"
waits() { psql_pg "select count(*) from pg_stat_activity where query like 'DROP ROLE%$S7%' and wait_event_type='Lock'"; }
execs() { docker exec "$P-$1" docker inspect --type container -f '{{json .ExecIDs}}' $P-demo-pg 2>&1; }
nido session:up :project demo s7n :wait true > $T/s7n.out 2>&1 && ok "another session comes up though that release does not end" || bad "up s7n: $(grep -v launcher $T/s7n.out | tail -5)"
[ "$(waits)" = 1 ] && ok "its client gone, the DROP ROLE runs on in the service's container" || bad "DROP ROLE under way: $(waits)"
in_cli "test -f $OWED.running" && ok "and is recorded as one that may still run" || bad "no record of the command that runs on"
# what nido reads that from, through the clutch's gate and past it
g=$(execs core); d=$(docker inspect --type container -f '{{json .ExecIDs}}' $P-demo-pg)
case "$g" in '["'*) [ "$g" = "$d" ] && ok "the gate passes the runtime's ExecIDs on as they are: $(echo "$g" | cut -c1-24)..." || bad "ExecIDs through the gate $g, past it $d";; *) bad "ExecIDs through the gate: $g";; esac
nido session:up :project demo s7o :wait true > $T/s7b.out 2>&1 && bad "up s7o was made over a release that still runs" || ok "s7o's own up refuses meanwhile"
grep -q "was not seen to end and may still run" $T/s7b.out && ok "naming it: $(grep -o 'a command run on that copy[^(]*' $T/s7b.out | head -1 | cut -c1-200)" || bad "up s7o's refusal: $(grep -v launcher $T/s7b.out | tail -3)"
[ "$(waits)" = 1 ] && ok "and no second one was started beside it" || bad "DROP ROLE under way: $(waits)"
docker rm -f -v $P-locker >/dev/null   # with the volume its image declares
i=0; until [ "$(waits)" = 0 ] || [ $i -ge 30 ]; do i=$((i+1)); sleep 1; done
[ "$(psql_pg "select count(*) from pg_roles where rolname='$S7'")" = 0 ] && ok "let go, it ends by itself, its work done" || bad "s7o's role is still there"
nido session:up :project demo s7o :wait true > $T/s7c.out 2>&1 && ok "then up s7o pays the release and provisions" || bad "up s7o after it ended: $(grep -v launcher $T/s7c.out | tail -5)"
in_cli "test ! -e $OWED && test ! -e $OWED.running" && ok "neither record is left" || bad "a record of s7o's release is left"
[ "$(psql_pg "select count(*) from pg_database where datname='$S7'")/$(psql_pg "select count(*) from pg_roles where rolname='$S7'")" = 1/1 ] && ok "s7o's copy is there, made after the release ended" || bad "s7o's copy"
for s in s7o s7n; do nido session:destroy :project demo $s > $T/x7-$s.out 2>&1 || bad "destroy $s: $(grep -v launcher $T/x7-$s.out | tail -3)"; done
in_cli 'rm -rf $NIDO_HOME/failures'; nido coordinator:resume >/dev/null 2>&1 || true

step "an up queued in admission holds the session: a destroy asked meanwhile waits, and is not undone (r4-sessions I1)"
S7=$(sid s7)
# A holder that leaves less than s7's start needs, so s7 must queue (r8-sessions I2). Admission
# takes a start's request from its measured cost table first (`admit*`), a cap only for a kind the
# table lacks: the holder enters as such a kind, so its cap is what it holds. It is sized from s7's
# own request — what a :session-start asks, the table's peak or the Job cap — so what it leaves,
# the headroom and half that request, is short of the request plus the headroom s7 needs. Were
# other leases to owe more than that half, the holder itself waits, and s7 queues behind it; the
# holder ends after 150s either way, so s7's up goes on.
cat > $T/hold.clj <<'CLJ'
(require '[nido.platform.admission :as a] '[nido.platform.host :as h])
;; The holder goes after 150s whatever it holds or waits for: its lock goes with it, and s7's up
;; goes on. (That a gone holder holds nothing is the next step's to check, on holders of its own.)
(future (Thread/sleep 150000) (System/exit 0))
(let [avail (get-in (h/read-host {:path "/nido/user"}) [:memory :available-bytes])
      s7req (or (:peak-bytes (get ((deref #'a/*read-cost-table*)) :session-start)) ((deref #'a/job-cap-bytes)))
      head  (#'a/headroom)
      cap   (max (* 256 1024 1024) (- avail head (quot s7req 2)))]
  (println "s7 requests" s7req "· headroom" head "· holder cap" cap "of" avail "· leaves" (- avail cap))
  (flush)
  (println "holder" (a/enter! :verify-holder {:owner {:kind :verb :id "verify-holder"} :cap-bytes cap}))
  (flush)
  @(promise))
CLJ
docker exec -i nido-$C-cli sh -c 'cat > /tmp/hold.clj' < $T/hold.clj   # no docker cp: its image is read-only
docker exec -d nido-$C-cli sh -c 'bb --config /opt/nido/src/bb.edn /tmp/hold.clj > /tmp/hold.out 2>&1'
i=0; until in_cli 'grep -q "^holder" /tmp/hold.out' 2>/dev/null; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 2; done
in_cli 'cat /tmp/hold.out' | sed 's/^/  | /'
nido session:up :project demo s7 :wait false > $T/s7.out 2>&1 && ok "up s7 in the background answered" || bad "up s7: $(grep -v launcher $T/s7.out | tail -3)"
st=$(nido session:status :project demo s7 2>&1)
case "$st" in *"coming up in the background"*) ok "while it waits, s7 reads as coming up, not down";; *) bad "s7's status while queued: $(echo "$st" | grep services)";; esac
nido session:destroy :project demo s7 > $T/x7.out 2>&1 &
dpid=$!
i=0; until queued=$(in_cli 'grep -l "waiting to bring s7 up" $NIDO_HOME/runtime/verbs/*/out 2>/dev/null | head -1' | tr -d '\r'); [ -n "$queued" ]; do i=$((i+1)); [ $i -gt 30 ] && break; sleep 2; done
upd=${queued%/out}
[ -n "$queued" ] && in_cli "test ! -e '$upd/exit'" && ok "s7's up has not ended while the destroy is asked" || bad "s7's up had ended before the destroy could wait for it: ${upd:-no up queued}"
wait $dpid; de=$?
# read the moment the destroy answers: the up's verb writes its exit as it ends
upx=$([ -n "$queued" ] && in_cli "cat '$upd/exit' 2>/dev/null" | tr -d '\r\n ' || true)
[ "$de" = 0 ] && ok "the destroy, asked while s7 was queued, ended 0" || bad "destroy s7: $(grep -v launcher $T/x7.out | tail -5)"
i=0; while [ $i -lt 60 ] && [ -n "$(docker ps -q --filter label=nido.clutch=$C --filter label=nido.role=verb)" ]; do sleep 3; i=$((i+1)); done
if [ -n "$queued" ]; then
  ok "s7's up waited in admission (its verb said so)"
  [ "$upx" = 0 ] && ok "the destroy waited: when it ended, s7's up had already ended, and succeeded" \
    || bad "when the destroy ended, s7's up had $([ -z "$upx" ] && echo "not ended" || echo "failed ($upx)"): $(in_cli "tail -3 '$queued'" 2>&1 | tr '\n' ' ')"
  [ "$(running $P-demo-s7)" = missing ] && ok "s7 stays destroyed: no container" || bad "s7 came back: $(running $P-demo-s7)"
  in_cli "test ! -e /nido/code/demo-worktrees/s7" && ok "nor its worktree" || bad "s7's worktree came back"
  [ "$(psql_pg "select count(*) from pg_database where datname='$S7'")" = 0 ] && ok "nor its database" || bad "s7's database came back"
else
  bad "s7's up did not queue in admission behind the holder sized from its own request: $(in_cli 'cat /tmp/hold.out' 2>&1 | tr '\n' ' ')"
  [ "$(running $P-demo-s7)" = missing ] && ok "s7 destroyed after its up" || bad "s7 after up+destroy: $(running $P-demo-s7)"
fi
in_cli 'rm -f /tmp/hold.clj /tmp/hold.out'

step "the lease of a cli process that exited, or was killed, holds no session start (r8, found by worker S)"
# A verb admitted in the cli leaves its description in the machine's gate, and beside it the lock its
# process holds, which the kernel lets go when that process ends, however it ends. A reader in another
# container (a session start's verb container) cannot read the cli's processes, and the cli runs on:
# it tells the holder gone by the lock. Each case: a holder sized as s7's, admitted, then gone; the
# up after it must not wait behind it.
cat > $T/hold2.clj <<'CLJ'
(require '[nido.platform.admission :as a] '[nido.platform.host :as h])
;; Sized to leave the headroom and a quarter of what a session start asks: admitted while the
;; machine's free memory does not fall by three quarters of a start meanwhile, and — were its lease
;; held — an up after it queues. It prints its pid before it waits, so the shell can end a holder
;; that is not admitted, and what it waits for.
(let [mode  (first *command-line-args*)
      avail (get-in (h/read-host {:path "/nido/user"}) [:memory :available-bytes])
      s7req (or (:peak-bytes (get ((deref #'a/*read-cost-table*)) :session-start)) ((deref #'a/job-cap-bytes)))
      cap   (max (* 256 1024 1024) (- avail (#'a/headroom) (quot (* 3 s7req) 4)))]
  (println "pid" (.pid (java.lang.ProcessHandle/current)) "· cap" cap "of" avail)
  (flush)
  (println "holder" (a/enter! :verify-holder {:owner {:kind :verb :id "verify-holder"} :cap-bytes cap
                                              :on-wait #(do (println "waits" %) (flush))}))
  (println "desc" (str ((deref #'a/*root*)) "/" @@#'a/entered ".edn"))
  (flush)
  (Thread/sleep (if (= "exit" mode) 15000 600000))
  (System/exit 0))
CLJ
docker exec -i nido-$C-cli sh -c 'cat > /tmp/hold2.clj' < $T/hold2.clj   # no docker cp: its image is read-only
# s7's holder first goes (it ends 150s after it started): a second holder would wait behind it
i=0; while [ -n "$(in_cli 'ps -o pid,args | grep "[h]old\.clj"')" ]; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 3; done
for mode in exit kill; do
  ln=l-$mode; hpid=; desc=
  for try in 1 2 3 4; do
    in_cli 'rm -f /tmp/hold2.out'
    docker exec -d nido-$C-cli sh -c "bb --config /opt/nido/src/bb.edn /tmp/hold2.clj $mode > /tmp/hold2.out 2>&1"
    i=0; until in_cli 'grep -q "^desc " /tmp/hold2.out' 2>/dev/null; do i=$((i+1)); [ $i -gt 30 ] && break; sleep 2; done
    hpid=$(in_cli 'sed -n "s/^pid \([0-9]*\).*/\1/p" /tmp/hold2.out' | tr -d '\r')
    desc=$(in_cli 'sed -n "s/^desc //p" /tmp/hold2.out' | tr -d '\r')
    [ -n "$desc" ] && break
    echo "  (try $try: the holder was not admitted in 60s — ended, sized again: $(in_cli 'cat /tmp/hold2.out' | tr '\n' ' ' | cut -c1-300))"
    [ -n "$hpid" ] && in_cli "kill -9 $hpid 2>/dev/null; true"   # the pid it printed
    sleep 3
  done
  if [ -z "$hpid" ] || [ -z "$desc" ] || ! in_cli "test -f '$desc'"; then
    bad "$mode: the holder was not admitted with its description in the gate: $(in_cli 'cat /tmp/hold2.out' 2>&1 | tr '\n' ' ' | cut -c1-300)"
    [ -n "$hpid" ] && in_cli "kill -9 $hpid 2>/dev/null; true"; continue
  fi
  ok "$mode: the holder (pid $hpid in the cli) is admitted, its description in the gate"
  [ $mode = kill ] && in_cli "kill -9 $hpid"   # the pid the holder printed
  i=0; while in_cli "kill -0 $hpid 2>/dev/null"; do i=$((i+1)); [ $i -gt 30 ] && break; sleep 2; done
  in_cli "! kill -0 $hpid 2>/dev/null" && ok "$mode: the holder is gone" || bad "$mode: the holder still runs after 60s"
  nido session:up :project demo $ln :wait true > $T/$ln.out 2>&1 &
  upid=$!
  i=0; while kill -0 $upid 2>/dev/null; do i=$((i+1)); [ $i -gt 100 ] && break; sleep 3; done
  if kill -0 $upid 2>/dev/null; then
    bad "$mode: the up of $ln still runs after 300s: $(in_cli "grep -h 'waiting to bring $ln up' \$NIDO_HOME/runtime/verbs/*/out 2>/dev/null | tail -1")"
    in_cli "rm -f '$desc'"; wait $upid
  else
    wait $upid && ok "$mode: up $ln completed" || bad "$mode: up $ln: $(grep -v launcher $T/$ln.out | tail -4)"
  fi
  w=$(in_cli "grep -h 'waiting to bring $ln up' \$NIDO_HOME/runtime/verbs/*/out 2>/dev/null | grep verify-holder | head -1")
  [ -z "$w" ] && ok "$mode: $ln's start did not wait behind the gone holder" || bad "$mode: $ln's start waited behind the gone holder: $w"
  # nothing in the cli reads the gate here: the description was read gone from another container —
  # the up's verb container, or the core
  in_cli "test ! -e '$desc'" && ok "$mode: and its description is gone from the gate" || bad "$mode: the gone holder's description is still in the gate"
  in_cli "test ! -e '${desc%.edn}.lock'" && ok "$mode: and its lock file" || bad "$mode: its lock file is still in the gate"
  nido session:destroy :project demo $ln > $T/x-$ln.out 2>&1 || bad "destroy $ln: $(grep -v launcher $T/x-$ln.out | tail -3)"
done
in_cli 'rm -f /tmp/hold2.clj /tmp/hold2.out'

step "a session the runtime stopped with no word to nido (a daemon restart) is a casualty, offered to revive (r4-sessions I8)"
nido session:up :project demo s8 :wait true > $T/s8.out 2>&1 && ok "up s8" || bad "up s8: $(grep -v launcher $T/s8.out | tail -5)"
docker stop -t 5 $P-demo-s8 >/dev/null   # what a dockerd restart does to it: nido is told nothing
CD=$(in_cli 'bb --config /opt/nido/src/bb.edn -e "(require (quote nido.session.state)) (println (str (nido.session.state/casualties-dir)))"' 2>/dev/null | grep -v launcher | tail -1)
i=0; until in_cli "grep -l 'demo/s8\|demo--s8\|:session-name \"s8\"' $CD/stopped-*.edn >/dev/null 2>&1"; do i=$((i+1)); [ $i -gt 80 ] && break; sleep 3; done
[ $i -le 80 ] && ok "intake held s8 in a casualty record of its stop ($(in_cli "ls $CD" | tr '\n' ' '))" || bad "no casualty record for s8 in $CD: $(in_cli "ls $CD; cat $CD/*.edn" 2>&1 | head -5)"
# revive offers the casualties of workstreams a person works in (s8 is a bare session, on none):
# what it reads is the unsettled record, which holds s8
un=$(in_cli 'bb --config /opt/nido/src/bb.edn -e "(require (quote nido.session.casualties)) (prn (map :instance-id (:casualties (nido.session.casualties/unsettled))))"' 2>&1 | grep -v launcher | tail -1)
case "$un" in *s8*) ok "s8 is an unsettled casualty, owed a revive: $un";; *) bad "s8 is not owed a revive: $un";; esac
# r5-sessions I1: its entry still names its (stopped) container, yet it is down — the up that
# brings it back (what revive runs) is a session start like any other, admitted by the host
adm() { in_cli 'cat /nido/machine/admission/log/* 2>/dev/null | grep -c ":kind :session-start"' 2>/dev/null || echo 0; }
a0=$(adm)
nido session:up :project demo s8 :wait true > $T/rv8.out 2>&1
a1=$(adm)
[ "$a1" -gt "$a0" ] && ok "the up of s8 (its entry naming a stopped container) took host admission ($a0 -> $a1 session starts)" \
  || bad "the up of a stopped session took no admission ($a0 -> $a1)"
[ "$(running $P-demo-s8)" = true ] && ok "an up (what revive runs) brings it back" || bad "s8 after up: $(running $P-demo-s8) — $(grep -v launcher $T/rv8.out | tail -4)"
un=$(in_cli 'bb --config /opt/nido/src/bb.edn -e "(require (quote nido.session.casualties)) (prn (map :instance-id (:casualties (nido.session.casualties/unsettled))))"' 2>&1 | grep -v launcher | tail -1)
case "$un" in *s8*) bad "s8 still owed after it came back: $un";; "("*) ok "and it is owed nothing once registered again";; *) bad "what is owed was not read: $un";; esac
nido session:destroy :project demo s8 > $T/x8.out 2>&1 && ok "s8 destroyed" || bad "destroy s8: $(grep -v launcher $T/x8.out | tail -5)"

step "two sessions of one workstream: two containers on one runtime, whose down the last one stopped commits"
# the runtime, and what the core holds of its Session: whether a down of it was committed and when,
# how many chat Enclosures it records, and the sessions it carries
rt_of() { in_cli "bb --config /opt/nido/src/bb.edn -e '(require (quote nido.session.state)) (println (or (some (fn [e] (when (= [\"demo\" \"$1\"] [(:project-name e) (:session-name e)]) (:instance-id e))) (vals (nido.session.state/read-registry))) :none))'" 2>&1 | grep -v launcher | tail -1; }
rt_says() { in_cli "bb --config /opt/nido/src/bb.edn -e '(require (quote [nido.core.client :as c])) (let [r (c/state (c/session-key \"demo\" \"$1\")) s (:state r)] (println (if s (str \"down=\" (or (:down-at s) \"none\") \" chats=\" (count (:chat-enclosures s)) \" carries=\" (vec (sort (keys (:members s))))) (pr-str r))))'" 2>&1 | grep -v launcher | tail -1; }
down_at() { rt_says "$1" | sed -n 's/^down=\([^ ]*\) .*/\1/p'; }
# the sessions still held as lost
lost() { in_cli 'bb --config /opt/nido/src/bb.edn -e "(require (quote nido.session.casualties)) (println (vec (sort (map (comp str :session) (:casualties (nido.session.casualties/unsettled))))))"' 2>&1 | grep -v launcher | tail -1; }
# a person's `nido work` in session <s>, in a login shell as theirs is. What it starts is a stand-in for
# claude, which answers nobody and runs until it is ended: no word is sent to a model
work_in() { # <s>
  docker exec -i $P-demo-$1 sh -c 'rm -f /tmp/standin.pid; cat > /tmp/standin && chmod +x /tmp/standin' <<'SH'
#!/bin/sh
echo $$ > /tmp/standin.pid
exec sleep 7200
SH
  docker exec -d -w /nido/code/demo-worktrees/$1 $P-demo-$1 bash -lc 'nido work :claude-bin /tmp/standin > /tmp/work.out 2>&1'
  _i=0; until works "$1"; do _i=$((_i+1)); [ $_i -gt 60 ] && break; sleep 2; done
  works "$1" && ok "a person's nido work runs in $1" || bad "nido work in $1: $(docker exec $P-demo-$1 tail -5 /tmp/work.out 2>&1 | tr '\n' ' ' | cut -c1-400)"; }
works() { docker exec $P-demo-$1 sh -c 'p=$(cat /tmp/standin.pid 2>/dev/null) && kill -0 "$p"' 2>/dev/null; }
# the core ends a downed Session's chats on a pass of its own, so what survives is looked at for <n>s
works_on() { # <s> <n>
  _t=0; while [ $_t -lt $2 ]; do works "$1" || return 1; sleep 5; _t=$((_t+5)); done; }
K2=rt-two
for s in ta tb; do nido session:up :project demo $s :runtime-key $K2 :wait true > $T/$s.out 2>&1 && ok "up $s on the runtime $K2" || bad "up $s: $(grep -v launcher $T/$s.out | tail -5)"; done
RT=$(rt_of ta)
[ "$RT" != :none ] && [ "$RT" = "$(rt_of tb)" ] && [ "$(running $P-demo-ta)/$(running $P-demo-tb)" = true/true ] && ok "both are on $RT, a container each" || bad "ta is on $RT, tb on $(rt_of tb); $(running $P-demo-ta)/$(running $P-demo-tb)"
[ "$(psql_pg "select count(*) from pg_database where datname in ('$(sid ta)','$(sid tb)')")" = 2 ] && ok "and each has a database of its own" || bad "their databases: $(psql_pg "select datname from pg_database" | tr '\n' ' ')"
i=0; until case "$(rt_says $RT)" in *'carries=["ta" "tb"]'*) true;; *) false;; esac; do i=$((i+1)); [ $i -gt 40 ] && break; sleep 3; done
r=$(rt_says $RT); case "$r" in "down=none "*'carries=["ta" "tb"]') ok "the core's one Session carries both, and no down of it was committed";; *) bad "the core's Session $RT: $r";; esac
work_in tb
r=$(rt_says $RT); case "$r" in *" chats=1 "*) ok "and it is recorded on that Session";; *) bad "the chat on the Session: $r";; esac

# <what ended ta> <ta's container after it>: tb and its chat go on, and no down was committed
beside() {
  [ "$(running $P-demo-ta)" = "$2" ] && ok "$1: ta's container is $2" || bad "$1: ta's container is $(running $P-demo-ta), not $2"
  works_on tb 90 && [ "$(running $P-demo-tb)" = true ] && ok "tb runs on, and so does the person's chat in it, 90s later" || bad "after $1 of ta, tb is $(running $P-demo-tb) and the chat in it is gone"
  [ "$(down_at $RT)" = none ] && ok "and no down of the runtime was committed" || bad "a down of $RT was committed: $(rt_says $RT)"; }
nido session:down :project demo ta > $T/ta-d.out 2>&1 && ok "down ta exited 0" || bad "down ta: $(grep -v launcher $T/ta-d.out | tail -4)"
beside "the down" false
nido session:up :project demo ta :runtime-key $K2 :wait true > $T/ta-u.out 2>&1 && [ "$(rt_of ta)" = "$RT" ] && ok "ta is up on $RT again" || bad "up ta again, on $(rt_of ta): $(grep -v launcher $T/ta-u.out | tail -4)"
# a restart is asked for by the dashboard alone, so by the call it makes, which names the runtime; and
# both without, as a caller that knows none
for key in named unnamed; do
[ $key = named ] && { ro=":runtime-key \"$K2\""; set -- :runtime-key $K2; } || { ro=; set --; }
in_cli "bb --config /opt/nido/src/bb.edn -e '(require (quote nido.boot.launcher) (quote [nido.session.lifecycle :as l])) (nido.boot.launcher/bind!) (alter-var-root (requiring-resolve (quote nido.session.service-job/*port*)) (constantly (delay ((requiring-resolve (quote nido.boot.jobs/port)))))) (l/restart! \"ta\" {:project \"demo\" $ro}) (println :restarted)'" > $T/ta-s.out 2>&1
grep -q '^:restarted' $T/ta-s.out && ok "restart ta answered, its runtime $key" || bad "restart ta, its runtime $key: $(grep -v launcher $T/ta-s.out | tail -4)"
i=0; until [ "$(running $P-demo-ta)" = true ]; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 3; done
beside "the restart ($key)" true
[ "$(rt_of ta)" = "$RT" ] && ok "and ta is on $RT still" || bad "after its restart ($key) ta is on $(rt_of ta)"
nido session:reset :project demo ta "$@" > $T/ta-r.out 2>&1 && ok "reset ta exited 0, its runtime $key" || bad "reset ta, its runtime $key: $(grep -v launcher $T/ta-r.out | tail -4)"
i=0; until [ "$(running $P-demo-ta)" = true ]; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 3; done
beside "the reset ($key)" true
[ "$(rt_of ta)" = "$RT" ] && ok "and ta is on $RT still" || bad "after its reset ($key) ta is on $(rt_of ta)"
done
nido session:destroy :project demo ta > $T/ta-x.out 2>&1 && ok "destroy ta exited 0" || bad "destroy ta: $(grep -v launcher $T/ta-x.out | tail -4)"
beside "the destroy" missing
in_cli 'test ! -e /nido/code/demo-worktrees/ta' && ok "ta's worktree is gone" || bad "ta's worktree is left"
nido session:down :project demo tb > $T/tb-d.out 2>&1 && ok "down tb, the last one, exited 0" || bad "down tb: $(grep -v launcher $T/tb-d.out | tail -4)"
d=$(down_at $RT); case "$d" in ""|none) bad "the last one's down was not committed: $(rt_says $RT)";; *) ok "and the runtime's down is committed with it";; esac
nido session:destroy :project demo tb > $T/tb-x.out 2>&1 && ok "tb destroyed" || bad "destroy tb: $(grep -v launcher $T/tb-x.out | tail -4)"

step "a workstream's own session and a person's beside it: both lost and held apart, and the ended one's removed alone"
# the unit's turn needs a Claude account, which this clutch holds none of: it fails and says nothing here
nido workstream:start :project demo wu :brief "A rehearsal: read README and stop." > $T/wu.out 2>&1
WS=$(grep -o 'ws-[0-9]*-[0-9a-f]*' $T/wu.out | head -1)
i=0; until [ "$(running $P-demo-wu)" = true ] && [ "$(rt_of wu)" != :none ]; do i=$((i+1)); [ $i -gt 100 ] && break; sleep 3; done
RT=$(rt_of wu)
if [ -z "$WS" ] || [ "$(running $P-demo-wu)" != true ]; then bad "workstream:start: $(grep -v launcher $T/wu.out | tail -4) — wu is $(running $P-demo-wu)"
else ok "the core brought $WS's own session wu up, on $RT"
nido session:up :project demo wp :runtime-key $WS :wait true > $T/wp.out 2>&1 && [ "$(rt_of wp)" = "$RT" ] && ok "a person's session wp is up beside it, on $RT" || bad "up wp, on $(rt_of wp): $(grep -v launcher $T/wp.out | tail -4)"
docker stop -t 5 $P-demo-wu $P-demo-wp >/dev/null   # both at once, nido told nothing, as a daemon's restart does
i=0; until case "$(lost)" in *wp*wu*) true;; *) false;; esac; do i=$((i+1)); [ $i -gt 80 ] && break; sleep 3; done
case "$(lost)" in *wp*wu*) ok "each is held as lost by itself: $(lost)";; *) bad "held as lost: $(lost), not both";; esac
nido session:revive :dry-run true > $T/rv.out 2>&1; grep -v launcher $T/rv.out | tail -4 | cut -c1-200 | sed 's/^/  | /'
[ "$(grep -v launcher $T/rv.out | grep -cw 'wu\|wp')" = 1 ] && grep -v launcher $T/rv.out | grep -qw wu && ok "revive offers the workstream once, by its own session" || bad "revive's plan does not name wu alone"
nido session:up :project demo wp :runtime-key $WS :wait true > $T/wp2.out 2>&1 || bad "up wp after its loss: $(grep -v launcher $T/wp2.out | tail -4)"
case "$(lost)" in *wp*) bad "wp is up, and still held as lost: $(lost)";; *wu*) ok "wp back up settles wp alone: wu is still held as lost";; *) bad "wp back up settled wu too: $(lost)";; esac
nido session:revive :dry-run true > $T/rv2.out 2>&1; grep -v launcher $T/rv2.out | grep -qw wu && ok "and revive still offers it" || bad "revive no longer offers wu: $(grep -v launcher $T/rv2.out | tail -3)"
nido session:up :project demo wu :wait true > $T/wu2.out 2>&1 && [ "$(rt_of wu)" = "$RT" ] && ok "wu is up again, on $RT" || bad "up wu, on $(rt_of wu): $(grep -v launcher $T/wu2.out | tail -4)"
case "$(lost)" in *wu*|*wp*) bad "still held as lost: $(lost)";; "["*) ok "and neither is held as lost any more";; *) bad "what is held as lost was not read: $(lost)";; esac
work_in wp
i=0; until case "$(rt_says $RT)" in *'"wp"'*) true;; *) false;; esac; do i=$((i+1)); [ $i -gt 40 ] && break; sleep 3; done
d0=$(down_at $RT)
nido workstream:close :project demo :ws-id $WS :outcome dropped > $T/wclose.out 2>&1 && ok "the workstream is closed" || bad "close $WS: $(grep -v launcher $T/wclose.out | tail -4)"
i=0; until [ "$(running $P-demo-wu)" = missing ] && in_cli 'test ! -e /nido/code/demo-worktrees/wu'; do i=$((i+1)); [ $i -gt 120 ] && break; sleep 5; done
[ $i -le 120 ] && ok "its own session is removed, container and worktree, while the person's is up" || bad "wu was not removed in 10 minutes: $(running $P-demo-wu); $(rt_says $RT)"
works_on wp 90 && [ "$(running $P-demo-wp)" = true ] && ok "the person's session runs on, and their chat in it, 90s later" || bad "wp is $(running $P-demo-wp), and the chat in it is gone"
[ -n "$d0" ] && [ "$(down_at $RT)" = "$d0" ] && ok "and no down of the runtime was committed by the removal" || bad "a down of $RT was committed: $(rt_says $RT), before it $d0"
nido session:down :project demo wp > $T/wp-d.out 2>&1; d1=$(down_at $RT)
case "$d1" in ""|none|"$d0") bad "the person's down, the last, was not committed: $(rt_says $RT), before it $d0; $(grep -v launcher $T/wp-d.out | tail -3)";; *) ok "the person's down, the last, commits the runtime's";; esac
nido session:destroy :project demo wp > $T/wp-x.out 2>&1 && ok "wp destroyed" || bad "destroy wp: $(grep -v launcher $T/wp-x.out | tail -4)"
fi

presence_steps

step "a core upgrade during a bring-up: the bring-up runs on in its verb container"
presence_before_upgrade
nido session:up :project demo s5 :wait false > $T/s5.out 2>&1 && ok "up s5 in the background answered at once" || bad "up s5 :wait false: $(tail -5 $T/s5.out)"
i=0; until vc=$(docker ps --filter label=nido.clutch=$C --filter label=nido.role=verb --format '{{.Names}}' | head -1); [ -n "$vc" ]; do i=$((i+1)); [ $i -gt 20 ] && break; sleep 1; done
[ -n "$vc" ] && ok "its verb container $vc runs" || bad "no verb container for s5"
# s5's setup waits for a file, so its bring-up is under way however long the upgrade takes before it stops the core
i=0; until in_cli 'test -e /nido/code/demo-worktrees/s5/.setup-ran' 2>/dev/null; do i=$((i+1)); [ $i -gt 100 ] && break; sleep 3; done
[ $i -le 100 ] && ok "and is in s5's setup, which waits" || bad "s5's setup was not reached in five minutes"
# a second release of this checkout (its layers cached), upgraded onto by its content id (decision 5)
if ! image_build --label nido.build=$P -f resources/runtime/release.Dockerfile --build-arg BASE=$P-toolchain:latest \
  --build-arg COMMIT=${C}2 -t nido:${C}2 .; then image_failed "nido:${C}2, the release to upgrade onto"; echo "  NOT REACHED  a core upgrade during a bring-up"
else
ID2=$(docker image inspect -f '{{.Id}}' nido:${C}2)
nido core:upgrade :image "$ID2" > $T/up-s5.out 2>&1
grep -q "core upgraded: release ${C}2 is live" $T/up-s5.out && ok "the core upgraded to nido:${C}2 meanwhile" || bad "core upgrade during the bring-up: $(grep -v launcher $T/up-s5.out | tail -5)"
# the upgrade replaces the cli last, after it has answered the cli that asked: wait for that
i=0; until [ "$(docker inspect -f '{{.State.Running}} {{.Image}}' nido-$C-cli 2>/dev/null)" = "true $ID2" ]; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 2; done
[ "$(running $vc)" = true ] && ok "the core replaced, the verb container that brings s5 up runs on" || bad "the verb container did not outlive the upgrade: $(docker inspect -f '{{.State.Status}} {{.State.ExitCode}}' $vc 2>&1)"
fi
in_cli 'touch /nido/code/demo-worktrees/s5/.verify-go'
i=0; while [ $i -lt 120 ] && [ "$(curl -s -H "Host: s5.demo.localhost:$PORT" http://127.0.0.1:$PORT/ | head -c 13)" != "demo app s5 d" ]; do sleep 5; i=$((i+1)); done
[ $i -lt 120 ] && ok "s5 came up anyway, its app answering" || bad "s5 never came up after the core restart"
nido session:destroy :project demo s5 > $T/x-s5.out 2>&1 && ok "s5 destroyed" || bad "destroy s5: $(grep -v Downloading $T/x-s5.out | tail -8)"
[ -n "${ID2:-}" ] && presence_after_upgrade
presence_done
fi  # BRIAN_ONLY

brian_steps() {
  # a failed brian start would fire the clutch's built-in recovery (an agent turn): intake halted
  nido halt >/dev/null 2>&1 || true
  CUT=${CUTOVER:-$PWD/cutover/brian/brian}
  DOCSVC=${DOCSVC:-$HOME/Code/document-service}
  step "brian for real: $BRIAN cloned into the code volume, $CUT's declaration, an empty template"
  t0=$(date +%s)
  # read only: the checkout is mounted read-only and cloned from
  docker run --rm -u $UIDGID -v "$BRIAN:/src:ro" --mount type=volume,src=$P-code,dst=/nido/code $R1 sh -c \
    'git clone -q --no-hardlinks /src /nido/code/brian && cd /nido/code/brian && git remote set-url origin /nido/code/brian && git fetch -q origin && git branch -q -f main origin/main 2>/dev/null; git log -1 --format="  | cloned at %h %s"'
  docker run --rm -u $UIDGID -v "$DOCSVC:/src:ro" --mount type=volume,src=$P-code,dst=/nido/code $R1 sh -c \
    'git clone -q --no-hardlinks /src /nido/code/document-service'
  # its Maven jars and git deps — brian-study's private ones among them — are fetched inside the
  # runtime, by the session's own up, through the clutch's GitHub token: nothing of the host's
  # caches is copied in.
  in_cli 'mkdir -p $NIDO_HOME/projects/brian'
  declare_brian() { for f in "$1"/*; do in_cli "cat > /nido/machine/homes/$C/projects/brian/$(basename "$f")" < "$f"; done; }
  declare_brian "$CUT"
  nido project:add brian /nido/code/brian 2>&1 | grep -v launcher | sed 's/^/  | /' || true
  # as the cutover's import does (runtime:import :declarations): the clutch's projects-entries.edn
  # merged key by key over brian's registry entry (its :test-command, its :mcp-servers), and the
  # declared playwright MCP configs placed on the machine volume
  CUTD=$(dirname "$CUT")
  in_cli 'cat > /tmp/projects-entries.edn' < "$CUTD/projects-entries.edn"
  in_cli "bb -e '(let [f (str (System/getenv \"NIDO_HOME\") \"/projects.edn\") r (clojure.edn/read-string (slurp f)) e (get (clojure.edn/read-string (slurp \"/tmp/projects-entries.edn\")) \"brian\") k (some #(when (= \"brian\" (name %)) %) (keys r))] (spit f (pr-str (update r k merge e))))'"
  in_cli 'mkdir -p /nido/machine/playwright-mcp'
  for f in "$CUTD"/playwright-mcp/*.json; do in_cli "cat > /nido/machine/playwright-mcp/$(basename "$f")" < "$f"; done
  in_cli 'grep -o ":test-command {:project-command :ci}" $NIDO_HOME/projects.edn' >/dev/null && ok "brian's entry declares its CI as its :test-command" || bad "projects.edn: $(in_cli 'cat $NIDO_HOME/projects.edn' | head -c 400)"
  # its templates seeded from brian's own baseline (the declaration's :refresh), as nido's host
  # :baseline seeded an empty one
  brian_templates() {
    nido service:refresh :project brian pg > $T/br.out 2>&1 && { ok "brian's pg templates seeded by its :refresh steps"; return 0; }
    why="brian's pg refresh: $(grep -v launcher $T/br.out | tail -8)"; bad "$why"; return 1; }
  brian_up() {
    nido session:up :project brian b1 :wait true > $T/b1.out 2>&1 && e=0 || e=$?
    grep '^\[nido\]' $T/b1.out | cut -c1-400 | sed 's/^/  | /'
    grep -E '^(Message|Data):' $T/b1.out | cut -c1-1500 | sed 's/^/  | /'
    [ "$e" = 0 ] && { ok "brian b1 up in $(( $(date +%s) - t0 ))s"; return 0; }
    bad "brian b1 up exited $e"
    why="brian b1 did not come up (exit $e): $(sed -n 's/^Message: *//p' $T/b1.out | head -1)"
    [ -z "${D6_HOLD:-}" ] || in_cli 'tail -n 60 $NIDO_HOME/state/*/logs/repl.log' 2>&1 | cut -c1-400 | sed 's/^/  | repl.log /'
    return 1; }
  seeded=  # templates seeded once are not seeded again: a later try is of the up
  while :; do
    HELD=; [ -n "$seeded" ] || { brian_templates && seeded=1; } || hold "$why" "$CUT"
    case "$HELD" in ''|go-on) HELD=; brian_up || hold "$why" "$CUT";; esac
    case "$HELD" in again) ;; end) return 0;; *) break;; esac
    step "brian once more, by the declaration in $D6_HOLD/declaration"
    t0=$(date +%s); declare_brian "$D6_HOLD/declaration"
    # a running container is never replaced by an up, on whatever image or declaration
    nido session:down :project brian b1 2>&1 | grep -v launcher | tail -3 | cut -c1-300 | sed 's/^/  | down: /'
  done
  # r5-sessions I2: brian's session.Dockerfile picks node's tarball by TARGETARCH
  # brian's node 24 is the first on PATH, nido's own (22) kept under /opt/nido for nido's tools
  r=$(docker exec $P-brian-b1 sh -c 'node --version; npm --version; command -v node; command -v codex; /opt/nido/tools/node/bin/node --version; codex --version' 2>&1 | tr '\n' ' ')
  case "$r" in "v24."*" /usr/local/bin/node /opt/nido/bin/codex v22."*" codex"*) ok "b1's node and npm are brian's own, and nido's codex runs on nido's: $r";; *) bad "b1's node: $r";; esac
  na=$(docker exec $P-brian-b1 node -p process.arch 2>&1); want=x64; [ "$(docker version -f '{{.Server.Arch}}')" = arm64 ] && want=arm64
  [ "$na" = "$want" ] && ok "brian's session image runs node for the runtime's arch ($na)" || bad "brian's node is $na, the runtime wants $want"
  docker exec $P-brian-b1 sh -c 'tail -5 $NIDO_HOME/state/*/logs/repl.log' 2>/dev/null | sed 's/^/  | repl.log /'
  b=$(curl -s -o $T/b1.html -w '%{http_code}' -H "Host: b1.brian.localhost:$PORT" http://127.0.0.1:$PORT/ || true)
  case "$b" in 2*|3*) ok "brian's app answers $b through b1.brian.localhost:$PORT";; *) bad "brian app answered $b: $(head -c 300 $T/b1.html)";; esac
  # r3-sessions B1: a redirect brian builds (its absolute-redirects middleware, from the Host it reads)
  # must name the session's URL the browser asked by, never the container's name
  loc=""; for pth in / /login /dev/tasks /settings /app /home; do
    l=$(curl -s -o /dev/null -D - --resolve b1.brian.localhost:$PORT:127.0.0.1 "http://b1.brian.localhost:$PORT$pth" 2>/dev/null | tr -d '\r' | sed -n 's/^[Ll]ocation: //p' | head -1)
    case "$l" in http://*) loc="$pth -> $l"; break;; esac
  done
  case "$loc" in *"-> http://b1.brian.localhost:$PORT/"*) ok "brian's own redirect names the session's URL: $loc";;
                 "") bad "none of brian's paths tried answered a redirect to read";;
                 *) bad "brian's redirect Location: $loc";; esac

  step "pages of brian's app, each by its status and what it shows"
  for pth in /login; do
    b=$(curl -s -L -o $T/bp.html -w '%{http_code}' --resolve b1.brian.localhost:$PORT:127.0.0.1 "http://b1.brian.localhost:$PORT$pth" || true)
    if [ "$b" = 200 ] && grep -qi '</html>' $T/bp.html && grep -qi '<form\|<button\|<input' $T/bp.html; then
      ok "$pth → 200, a whole page with something to sign in with: $(tr '\n' ' ' < $T/bp.html | sed -n 's/.*<title[^>]*>\([^<]*\).*/\1/p' | cut -c1-80)"
    else bad "$pth answered $b: $(head -c 300 $T/bp.html)"; fi
  done

  step "brian's REPL command, as b1's briefing gives it, in b1's shell and in a unit-turn-like Job"
  rc=$(in_cli 'grep -oh "clj-nrepl-eval --host [^\`]*" $NIDO_HOME/sessions/brian/b1/CLAUDE.md' 2>/dev/null | tr -d '\r' | grep -v '<host>' | head -1 | sed 's/<form>/(* 6 (+ 3 4))/')
  bwt=$(docker inspect -f '{{.Config.WorkingDir}}' $P-brian-b1)
  a=$(docker exec -w "$bwt" $P-brian-b1 sh -c "${rc:-false}" 2>&1 || true)
  case "$a" in *"=> 42"*) ok "in b1's shell: $rc";; *) bad "in b1's shell ($rc): $(echo "$a" | cut -c1-300)";; esac
  a=$(probe $P-cli reach "$bwt" "${rc:-false}")
  case "$a" in *"=> 42"*) ok "and in a unit-turn-like Job";; *) bad "in a unit-turn-like Job: $(echo "$a" | cut -c1-300)";; esac

  step "brian's own commit-msg hook, installed in b1's repository by its setup"
  h=$(docker exec -w "$bwt" $P-brian-b1 sh -c 'cmp hooks/git/commit-msg "$(git rev-parse --git-path hooks)/commit-msg" && echo same' 2>&1)
  [ "$h" = same ] && ok "b1's repository holds the hook its checkout carries" || bad "brian's commit-msg hook in b1: $h"

  step "brian's Playwright MCP, as b1's .mcp.json starts it in b1's container: initialize, and a page in each browser"
  mj=$(in_cli 'cat $NIDO_HOME/sessions/brian/b1/.mcp.json' 2>&1)
  case "$mj" in *'/nido/machine/playwright-mcp/chrome.json'*'/nido/machine/playwright-mcp/firefox.json'*'/nido/machine/playwright-mcp/webkit.json'*|*'/nido/machine/playwright-mcp/chrome.json'*'/nido/machine/playwright-mcp/webkit.json'*'/nido/machine/playwright-mcp/firefox.json'*|*'/nido/machine/playwright-mcp/'*) ok "b1's .mcp.json names the configs on the machine volume";; *) bad "b1's .mcp.json: $(echo "$mj" | head -c 300)";; esac
  cat > $T/mcp.in <<'JSON'
{"jsonrpc":"2.0","id":1,"method":"initialize","params":{"protocolVersion":"2025-06-18","capabilities":{},"clientInfo":{"name":"nido-verify","version":"1"}}}
{"jsonrpc":"2.0","method":"notifications/initialized"}
{"jsonrpc":"2.0","id":2,"method":"tools/call","params":{"name":"browser_navigate","arguments":{"url":"data:text/html,<title>nido-verify-page</title><p>hello</p>"}}}
JSON
  for b in chrome firefox webkit; do
    mo=$( { cat $T/mcp.in; sleep ${MCP_WAIT:-45}; } | docker exec -i $P-brian-b1 timeout 120 playwright-mcp --config /nido/machine/playwright-mcp/$b.json 2>$T/mcp-$b.err)
    case "$mo" in *'"serverInfo":'*'"id":1}'*) ok "$b: the MCP server answered initialize ($(echo "$mo" | grep -o '"serverInfo":{[^}]*}' | head -1))";; *) bad "$b: no initialize answer: $(echo "$mo" | head -c 300) $(tail -c 300 $T/mcp-$b.err)";; esac
    case "$mo" in *'Page Title: nido-verify-page'*'"id":2}'*) ok "$b: it opened a page in its browser (its title read back)";; *) bad "$b: browser_navigate: $(echo "$mo" | grep '"id":2' | head -c 400) $(tail -c 300 $T/mcp-$b.err)";; esac
  done
  [ "$(docker exec $P-brian-pg psql -U user -d postgres -tAc "select count(*) from pg_database where datname in ('$(sid b1)','$(sid b1)_test')")" = 2 ] \
    && ok "b1 and b1_test cloned in the one pg service" || bad "brian databases"
  step "a provision while someone is connected to brian's template names who"
  docker exec -d $P-brian-pg psql -U user -d brian -c "select pg_sleep(90)" >/dev/null 2>&1
  i=0; until docker exec $P-brian-pg psql -U user -d postgres -tAc "select count(*) from pg_stat_activity where datname='brian' and query like '%pg_sleep%'" 2>/dev/null | grep -q '^[1-9]'; do i=$((i+1)); [ $i -gt 30 ] && break; sleep 1; done
  nido session:up :project brian b3 :wait true > $T/b3.out 2>&1 && e=0 || e=$?
  [ "$e" != 0 ] && grep -q "connected to the template brian" $T/b3.out \
    && ok "b3's up refused, naming the connection: $(grep -A1 'connected to the template brian' $T/b3.out | tail -1 | cut -c1-160)" \
    || bad "b3 up with the template in use: exit $e $(grep -v launcher $T/b3.out | tail -4)"
  docker exec $P-brian-pg psql -U user -d postgres -tAc "select pg_terminate_backend(pid) from pg_stat_activity where datname='brian'" >/dev/null 2>&1 || true
  nido session:destroy :project brian b3 > $T/b3x.out 2>&1 || true
  step "brian's Checks job (ci/checks.sh, /local-ci light) run by \`nido test\` from a unit-turn-like Job, as a CI Job through the clutch's CI gate"
  builder_agrees $P-ci-gate || true  # sets BUILDER: what this machine's builder says, asked here
  t0=$(date +%s)
  # b1 not up has no worktree: what follows is asked of a directory that is not there, and fails. An
  # empty name would be the asking Job's HOME, where `nido test` is nido's own whole suite.
  wt=$(docker inspect -f '{{.Config.WorkingDir}}' $P-brian-b1 2>/dev/null) || wt=
  [ -n "$wt" ] || { bad "b1 is not up: no worktree to run brian's Checks job in"; wt=/nido/code/b1-is-not-up; }
  # :ci-light runs on a checkout of the committed tip and refuses a dirty working copy; brian's app
  # rewrites a tracked file at boot (resources/email/template.html), so b1's edits are committed first
  # — on b1's own throwaway branch, as a person would before /local-ci
  # (past brian's own hooks, which b1's setup installed: the message is this script's, not brian's)
  if [ -n "${BRIAN_PATCH:-}" ]; then
    docker exec -i -w "$wt" $P-brian-b1 git apply - < "$BRIAN_PATCH" && ok "b1's checkout carries $(basename "$BRIAN_PATCH")" || bad "$BRIAN_PATCH does not apply to b1's checkout"
  fi
  dirty=$(docker exec -w "$wt" $P-brian-b1 git status --porcelain 2>/dev/null | head -5 | tr '\n' ' ')
  [ -n "$dirty" ] && echo "  | b1's working copy before the Checks job: $dirty"
  docker exec -w "$wt" $P-brian-b1 sh -c 'git add -A && git -c user.name=verify -c user.email=verify@nido.invalid commit -q --no-verify -m "verify: what b1 changed" || true' >/dev/null 2>&1
  if [ -n "${BRIAN_PATCH:-}" ]; then
    r=$(docker exec -w "$wt" $P-brian-b1 sh -c 'mkdir -p "$TMPDIR"; bb ci:stack-lock:test 2>&1; echo "exit $?"' || true)
    case "$r" in *"isolation route docker"*"0 failures, 0 errors"*"exit 0"*) ok "brian's stack-lock suite, in a container of its own through the CI gate: $(echo "$r" | grep '^Ran')";; *) bad "stack-lock: $(echo "$r" | tail -15)";; esac
    r=$(docker exec -w "$wt" $P-brian-b1 sh -c 'NIDO_CI_IMAGE=sha256:0000000000000000000000000000000000000000000000000000000000000000 bb ci:stack-lock:test 2>&1; echo "exit $?"' || true)
    case "$r" in *"nothing was verified"*"exit 2"*) ok "an image that is not there: exit 2, nothing verified, no other route";; *) bad "a missing image: $(echo "$r" | tail -5)";; esac
    r=$(docker exec -w "$wt" $P-brian-b1 bb -e "(require '[clojure.test :as t] 'tasks.pid-namespace-test-runner-test) (let [v (resolve 'tasks.pid-namespace-test-runner-test/the-container-route-runs-a-suite-and-leaves-no-container-test)] (t/test-vars [v]) (println (str \"tested\" \"=\" (boolean (:test (meta v)))))) (println (some-> t/*report-counters* deref))" 2>&1 || true)
    case "$r" in *FAIL*|*ERROR*|*skipped*) bad "the container route's own test: $(echo "$r" | tail -20)";; *tested=true*) ok "and brian's own test of it: a read-only checkout, and a launcher that dies leaves no container";; *) bad "the container route's own test: $(echo "$r" | tail -20)";; esac
  fi
  if [ "${CI_FROM_SESSION:-}" = 1 ]; then
    docker exec -w "$wt" $P-brian-b1 nido run :project brian b1 ci-light > $T/ci.out 2>&1 && e=0 || e=$?
  else
    # r3-sessions B2 / decision 9: `nido test` from a unit-turn-like Job working in b1's worktree (a
    # Job of its own, no CI gate), its :test-command the Checks job here (:ci-light, as /local-ci
    # light; the cutover declares :ci, the full run): the suite runs as a CI Job of its own — the
    # session's image, the CI gate as its Docker
    in_cli "bb -e '(let [f (str (System/getenv \"NIDO_HOME\") \"/projects.edn\") r (clojure.edn/read-string (slurp f)) k (some #(when (= \"brian\" (name %)) %) (keys r))] (spit f (pr-str (assoc-in r [k :test-command] {:project-command :ci-light}))))'"
    jo=$(probe $P-cli reach-for "$wt" 5400 "echo outer-docker-host=\${DOCKER_HOST:-none}; cd $wt && nido test > /nido/code/.nido-test.out 2>&1; echo nido-test-exit=\$?")
    echo "$jo" | grep -oE 'job-host: [^ \\]*|outer-docker-host=[^ \\]*|nido-test-exit=[0-9]*|:exit [0-9-]*' | sed 's/^/  | job /'
    in_cli 'cat /nido/code/.nido-test.out' > $T/ci.out 2>&1
    e=$(echo "$jo" | sed -n 's/.*nido-test-exit=\([0-9]*\).*/\1/p' | head -1); e=${e:-99}
    case "$jo" in *"outer-docker-host=none"*) ok "the unit-turn-like Job itself reaches no Docker (not a CI Job)";; *) bad "the outer Job's DOCKER_HOST: $(echo "$jo" | grep -o 'outer-docker-host=[^ \\]*')";; esac
    grep -q "nido test slot: held for" $T/ci.out && ok "nido test held the machine's test slot" || bad "no slot line: $(head -5 $T/ci.out)"
    # the suite's own Job: a container of the session's image, opened with :ci caps (the CI gate's
    # network, the gate as its DOCKER_HOST) — never run inside the Job that asked for it
    cj=$(in_cli 'for f in $(find $NIDO_HOME/launch/jobs -path "*test-suite*" -name spec.edn 2>/dev/null); do cat "$f"; echo; done')
    case "$cj" in *":driver :container"*":ci true"*|*":ci true"*":driver :container"*) ok "nido test's suite ran as a CI Job: a container of its own, opened with :ci caps";; *) bad "no CI Job for the suite: $(echo "$cj" | head -c 400)";; esac
  fi
  keep sessions-ci $T/ci.out
  tail -15 $T/ci.out | cut -c1-300 | sed 's/^/  | ci /'
  # A check brian's own job fails without nido (KNOWN_CI_FAILURES, comma-separated names, each
  # reproduced in a brian-ci-checks image brian's local-ci built outside the gate) is reported
  # pending; any other failure, or a job that never reached its summary, fails.
  ran=$(sed 's/\x1b\[[0-9;]*m//g' $T/ci.out | sed -n 's/^Completed \([0-9]*\) checks.*/\1/p' | tail -1)
  failed=$(sed 's/\x1b\[[0-9;]*m//g' $T/ci.out | sed -n '/checks failed:$/,$p' | sed -n 's/^  • //p')
  # Without BRIAN_PATCH ci:stack-lock:test is known everywhere: Docker's default security settings
  # refuse bwrap's PID namespace on any Docker host. The CI gate is not loosened for it. The nine
  # after it run from `bb check` inside brian-ci-checks, whose image has no bubblewrap, with or
  # without the patch (read from ci/Dockerfile.ci; GitHub runs them on the runner host).
  # "Format Task Tests" and "JS Tests" are brian's own too, where the job gets past stack-lock (the
  # devbox): both run inside brian-ci-checks, which "deliberately has no .git" (ci/checks.sh), and
  # each calls git — agent:format's `git diff --cached`, collect-smoke-tests' `git rev-parse
  # --show-toplevel`. Reproduced 2026-12-19 on the devbox with brian's own brian-ci-checks image
  # run straight on its Docker, no gate: `bb format:test` 3 failures, `bb js:test` 1 (brian cb5b1dae).
  nobwrap='PID Namespace Runner Tests\nLLM Usage Transfer Tests\nResearch Export Client Tests\nDeploy Lock Tests\nEnv Ensure Recovery Tests\nStale Test-Stack Sweep Tests\nDev Container Child bb Tests\nSuite Launcher Signal Tests\nDev Container Entrypoint Tests'
  { [ -n "${BRIAN_PATCH:-}" ] || echo ci:stack-lock:test; printf "$nobwrap\nFormat Task Tests\nJS Tests\n%s\n" "${KNOWN_CI_FAILURES:-}" | tr ',' '\n'; } > $T/ci-known
  unknown=$(echo "$failed" | grep -v '^$' | grep -vxF -f $T/ci-known || true)
  # A check that ends the job before its summary (ci:stack-lock:test) is named by the prefix of the
  # job's last line; it is pending only when it is a known one.
  stopped=$(sed 's/\x1b\[[0-9;]*m//g' $T/ci.out | grep . | tail -1 | sed -n 's/^\([a-z0-9:-]*\): .*/\1/p')
  # …or by a known check saying it never started, wherever in the output (the job may print on
  # after it — the Mac's ends on a dependency checkout): brian's stack-lock test without bwrap
  [ -z "$ran" ] && sed 's/\x1b\[[0-9;]*m//g' $T/ci.out | grep -q '^ci:stack-lock:test: .*never started' && stopped=ci:stack-lock:test
  # brian's live ownership test (since its #7249) fails for nido's gate alone: its containers carry names, and
  # mount directories, that are no CI run's. The gate stays as it is; brian's test is to change, and until it has
  # this ends the job once the stack-lock test passes. It prints no name of its own: read from its report.
  [ -z "$ran" ] && sed 's/\x1b\[[0-9;]*m//g' $T/ci.out | sed -n '/^Testing tasks.container.ownership-live-test/,$p' \
    | grep -qE '^([1-9][0-9]* failures|0 failures, [1-9][0-9]* errors)' && stopped=container:ownership:test
  if [ "$e" = 0 ]; then ok "ci/checks.sh passed through the CI gate in $(( $(date +%s) - t0 ))s"
  elif [ -n "$ran" ] && [ -n "$failed" ] && [ -z "$unknown" ]; then
    ok "brian's Checks job ran its $ran checks through the CI gate in $(( $(date +%s) - t0 ))s"
    echo "$failed" > $T/ci-failed
    while read -r c; do pending "brian's check \"$c\" fails outside nido too (brian's own)"; done < $T/ci-failed
  elif [ -z "$ran" ] && [ -n "$stopped" ] && grep -qxF "$stopped" $T/ci-known; then
    ok "brian's Checks job ran through the CI gate in $(( $(date +%s) - t0 ))s, up to $stopped"
    pending "brian's check \"$stopped\" stops the job outside nido too (brian's own)"
  elif [ -z "$ran" ] && [ "$stopped" = container:ownership:test ] && sed -n '/^Testing tasks.container.ownership-live-test/,$p' $T/ci.out | grep -q "nido gate: "; then
    ok "brian's Checks job ran through the CI gate in $(( $(date +%s) - t0 ))s, up to $stopped"
    pending "brian's check \"$stopped\" is refused by the CI gate, and stops the job, until brian's test names its containers ci-* and keeps its trees under TMPDIR"
  elif [ -z "$ran" ] && grep -q -E "ERROR: failed to build: .*(container buildx_buildkit_default is not one the gate acts on|passed to CI only where the runtime's builder refuses)" $T/ci.out \
       && [ "$BUILDER" = allowed ]; then
    # the CI gate refuses BuildKit's /grpc and /session on a builder that allows network-host. buildx
    # (v0.39, docker driver) then falls back to a docker-container builder for node "default" and
    # inspects buildx_buildkit_default — what it prints is the gate refusing THAT probe (reproduced
    # on the devbox 2026-12-22 through a proxy refusing only /grpc and /session). The cause is H1 not
    # applied; what the build does once it is is UNPROVEN here — pending, never a pass
    pending "brian's Checks job stopped building its image at the CI gate: the gate refused BuildKit (/grpc) on a builder that allows network-host (cutover H1 not applied here), and buildx's fallback probe of buildx_buildkit_default is what it printed — the build is unproven until H1 is applied: $(sed 's/\x1b\[[0-9;]*m//g' $T/ci.out | grep -E '^ERROR' | tail -1 | cut -c1-200)"
  elif [ "$BUILDER" = allowed ] && grep -q "passed to CI only where the runtime's builder refuses the host's network" $T/ci.out; then
    # the runtime's builder still lets a build use the host's network, so the CI gate passes no
    # BuildKit session (design §7) — the person's H1 of the cutover, which this script never applies
    pending "brian's Checks job stopped at building its image: this machine's builder allows network-host (cutover H1 not applied here), so the CI gate refuses BuildKit — $(grep -o "BuildKit's [^ ]* is passed to CI only where[^(]*" $T/ci.out | head -1)"
  else bad "ci/checks.sh exited $e${unknown:+ — failing: $(echo $unknown)}${stopped:+ — stopped at $stopped} $(sed 's/\x1b\[[0-9;]*m//g' $T/ci.out | grep -E '^ERROR' | tail -1 | cut -c1-200)"; fi
  docker exec $P-brian-b1 sh -c 'echo $DOCKER_HOST' | grep -q "$P-ci-gate" && ok "b1's Docker is the CI gate" || bad "b1 DOCKER_HOST: $(docker exec $P-brian-b1 sh -c 'echo $DOCKER_HOST')"
  r=$(docker exec $P-brian-b1 docker ps --format '{{.Names}}' 2>&1) && e=0 || e=$?
  [ "$e" = 0 ] || bad "docker ps through the CI gate exited $e: $(echo "$r" | tail -1 | cut -c1-200)"
  [ "$e" = 0 ] && case "$r" in *"$P-core"*|*"$P-demo"*|*"$P-brian-"*) bad "the CI gate shows nido's containers: $r";; *) ok "the CI gate shows none of nido's containers";; esac
  r=$(docker exec $P-brian-b1 docker run --rm -v $P-secrets:/s alpine ls /s 2>&1 || true)
  # refused by the gate, naming the volume: a pull that failed, or a gate that is down, proves nothing
  case "$r" in *nido-github*) bad "CI mounted the secrets volume";; *"$P-secrets"*"is not one of the CI's"*) ok "CI cannot mount the clutch's secrets volume";; *) bad "CI's mount of the secrets volume was not refused by the gate: $(echo "$r" | tail -1 | cut -c1-200)";; esac
  r=$(docker exec $P-brian-b1 docker run --rm --label nido.clutch=$C alpine true 2>&1 || true)
  case "$r" in *"carries no label nido.clutch"*) ok "CI cannot carry a nido.* label";; *) bad "a ci container labelled nido.clutch: $r";; esac
  # this clutch's CI alone (the CI gate labels each ci-* it creates nido-ci.owner=<clutch>:<worktree>):
  # the runtime may hold other CI — a host's own — beside it
  cil=$(docker ps -a --filter label=nido-ci.owner --format '{{.Names}} {{.Label "nido-ci.owner"}}' | grep " $C:" | cut -d' ' -f1 | tr '\n' ' ')
  [ -z "$cil" ] && ok "the Checks job left no ci-* container of this clutch's" || bad "ci containers left: $cil"
  if [ "${FULL_CI:-}" = 1 ]; then
    step "brian's whole bb ci, unedited but for BRIAN_PATCH, from b1 through the CI gate: every job by name"
    if [ "$BUILDER" = allowed ]; then
      pending "brian's whole bb ci is not run: this machine's builder allows network-host (cutover H1 not applied here), so the CI gate refuses the BuildKit its images are built with"
    else
    t0=$(date +%s)
    # every container of its CI as it ends, by its own exit code: 137 is a kill, and one the kernel
    # made for the whole runtime's want of memory raises no oom event of the container's
    docker events --filter type=container --filter label=nido-ci.owner --filter event=die --filter event=oom \
      --format '{{.Time}} {{.Action}} {{index .Actor.Attributes "exitCode"}} {{index .Actor.Attributes "name"}} {{index .Actor.Attributes "nido-ci.owner"}}' > $T/ci-ends 2>&1 & evp=$!
    # the memory cap each of its containers runs under, as the runtime holds it
    ( while sleep 5; do docker ps -q --filter label=nido-ci.owner | xargs docker inspect -f '{{.HostConfig.Memory}} {{.Name}} {{index .Config.Labels "nido-ci.owner"}}'; done >> $T/ci-caps 2>/dev/null ) & capp=$!
    docker exec -w "$wt" $P-brian-b1 nido run :project brian b1 ci > $T/full.out 2>&1 && e=0 || e=$?
    kill $evp $capp 2>/dev/null || true; wait $evp $capp 2>/dev/null || true
    small=$(sed 's/\x1b\[[0-9;]*m//g' $T/full.out | grep -o 'a start of kind .* declares .* it can never start here.*' | head -1)
    if [ "$e" != 0 ] && [ -n "$small" ]; then
      keep sessions-ci-full $T/full.out
      # right only where the figures add up: the 20 GiB brian declares (one part: no more fit), the
      # 4 GiB admission keeps and what the clutch's always-on containers take, against the runtime's total
      set -- $(echo "$small" | grep -oE '[0-9]+ MiB' | cut -d' ' -f1)
      tot=$(( $(docker info -f '{{.MemTotal}}') / 1048576 ))
      if [ "$#" = 5 ] && [ "$1" = 20480 ] && [ "$2" = 4096 ] && [ "$3" -gt 0 ] && [ "$5" -lt "$4" ] && [ $(( $5 - tot )) -le 64 ] && [ $(( tot - $5 )) -le 64 ]; then
        pending "brian's whole bb ci was NOT RUN: this runtime is too small for it — $small"
      else bad "brian's bb ci was refused with figures that do not add up (this runtime has $tot MiB): $small"; fi
    else
    # brian declares :cap "20g", and the core never lowers it
    most=21474836480
    top=$(grep " $C:/" $T/ci-caps | sort -rnu | head -1 | cut -d' ' -f1)
    if [ "${top:-0}" = "$most" ]; then ok "the CI gate held its containers to the cap brian declares, $most bytes"
    else bad "its containers' largest memory cap was ${top:-unread}, not $most: $(grep " $C:/" $T/ci-caps | sort -rnu | head -3 | tr '\n' ' ')"; fi
    keep sessions-ci-full $T/full.out
    grep " $C:/" $T/ci-ends > $T/ci-ends.mine || true; keep sessions-ci-ends $T/ci-ends.mine
    echo "  | its containers: $(grep -c ' die ' $T/ci-ends.mine || true) ended, $(grep -c ' die 137 ' $T/ci-ends.mine || true) killed, $(grep -c ' oom ' $T/ci-ends.mine || true) at their own memory cap"
    grep -E ' die [1-9]' $T/ci-ends.mine | awk '{print "  |   exit " $3 "  " $4}' | sort | uniq -c | sort -rn | head -20 || true
    # how many jobs it was told to run at once: computed again here, from the cores and the memory the
    # runtime itself says it has, and the free memory nido read at that moment, which its line gives
    ao=$(grep -o 'NIDO_AT_ONCE=.*' $T/full.out | head -1); echo "  | $ao"
    echo "$ao" | awk -v cpus="$(docker info -f '{{.NCPU}}')" -v tot="$(docker info -f '{{.MemTotal}}')" '
      function num(re,  s) { if (!match($0, re)) return -1; s = substr($0, RSTART, RLENGTH); gsub(/[^0-9.]/, " ", s); split(s, f, " "); return f[1] + 0 }
      function count(room,  n, c) { n = room < 20 ? 1 : 1 + int((room - 20) / 9); c = int(cpus / 3); if (c < n) n = c; return n < 1 ? 1 : n }
      { told = num("NIDO_AT_ONCE=[0-9]+"); free = num("[0-9.]+ GiB of it free"); own = num("[0-9.]+ GiB the clutch"); said = num("[0-9.]+ GiB less"); held = num("less [0-9.]+ GiB held")
        gib = tot / 1073741824; room = gib - 4 - own; if (free < room) room = free
        lo = count(room - 0.1); hi = count(room + 0.1)   # its figures are rounded to a tenth
        printf "told %d, computed %d%s: %d cores, %.1f GiB less 4 and %.1f of the clutch, %.1f free\n", told, lo, (hi == lo ? "" : " to " hi), cpus, gib, own, free
        exit !(told >= lo && told <= hi && own > 0 && free >= 0 && held == 4 && said - gib < 0.1 && gib - said < 0.1) }' > $T/at-once \
      && ok "NIDO_AT_ONCE is the number this machine works out to: $(cat $T/at-once)" || bad "NIDO_AT_ONCE: $(cat $T/at-once) · ${ao:-no line said it}"
    # brian's own record of the run, a log a job, which it names as it starts. A file that shows a
    # GitHub token is left out
    art=$(sed 's/\x1b\[[0-9;]*m//g' $T/full.out | sed -n 's/^Run artifacts: *//p' | head -1 | tr -d '\r')
    rm -rf "$LOGS/sessions-ci-artifacts"; mkdir -p "$LOGS/sessions-ci-artifacts"
    if [ -n "$art" ] && docker exec $P-brian-b1 sh -c 'cd "$1" && grep -rLE "gh[a-z]_[A-Za-z0-9]{20,}|github_pat_" . | tar cf - -T -' sh "$art" 2>$T/art.err | tar xf - -C "$LOGS/sessions-ci-artifacts" 2>>$T/art.err \
       && [ -n "$(ls "$LOGS/sessions-ci-artifacts")" ]; then ok "the run's artifacts, read after its Job ended: $LOGS/sessions-ci-artifacts"
    else bad "no artifacts of the run (${art:-it named none}): $(head -c 300 $T/art.err 2>/dev/null)"; fi
    sed 's/\x1b\[[0-9;]*m//g' $T/full.out > $T/full.txt
    jobs=$(sed -n 's/^Completed \([0-9]*\) jobs.*/\1/p' $T/full.txt | tail -1)
    fjobs=$(sed -n '/jobs failed:$/,/^$/p' $T/full.txt | sed -n 's/^  • //p')
    fchecks=$(sed -n '/checks failed:$/,/^$/p' $T/full.txt | sed -n 's/^  • //p')
    echo "  | exit $e after $(( $(date +%s) - t0 ))s; $(grep '^Completed' $T/full.txt | tr '\n' ' ')"
    if [ "$jobs" != 8 ]; then bad "bb ci did not complete its 8 jobs: $(tail -5 $T/full.txt | tr '\n' ' ' | cut -c1-600)"
    else
      for j in "Unit Tests" "Shard A" "Shard B" "Shard C" "Shard 1" "Shard 2" "Shard 3"; do
        echo "$fjobs" | grep -q "^$j\( (timed out)\)\{0,1\}$" && bad "bb ci: $j failed" || ok "bb ci: $j passed"
      done
      unk=$(echo "$fchecks" | grep -v '^$' | grep -vxF -f $T/ci-known || true)
      if ! echo "$fjobs" | grep -q '^Checks'; then ok "bb ci: Checks passed"
      elif [ -n "$fchecks" ] && [ -z "$unk" ]; then
        ok "bb ci: Checks ran, failing nothing but checks that fail without nido too"
        echo "$fchecks" > $T/full-failed; while read -r c; do pending "bb ci: brian's check \"$c\""; done < $T/full-failed
      else bad "bb ci: Checks failed: ${unk:-no summary}"; fi
    fi
    for d in e2e-results integ-results; do
      n=$(docker exec -w "$wt" $P-brian-b1 sh -c "find $d -type f 2>/dev/null | wc -l"); [ "$n" -gt 0 ] && ok "$n report files in b1's $d" || bad "no report in b1's $d"
    done
    fi
    fi
  fi
  if [ -n "${COSTS_OUT:-}" ]; then
    step "the :session-start cost, measured by the bench: fresh brian sessions brought up, each container's peak"
    # the bench writes the table into a checkout; this one holds only the table it merges into
    in_cli 'mkdir -p /nido/code/nido-costs/resources/nido/admission'
    in_cli 'cat > /nido/code/nido-costs/resources/nido/admission/costs.edn' < resources/nido/admission/costs.edn
    t0=$(date +%s)
    nido bench:costs :kinds '[:session-start]' :project brian :samples ${COST_SAMPLES:-2} :nido-dir /nido/code/nido-costs :host "$(uname -n)" > $T/costs.out 2>&1 && e=0 || e=$?
    grep -v launcher $T/costs.out | grep -E 'measuring|sample|wrote|refused|rror' | cut -c1-300 | sed 's/^/  | /'
    [ "$e" = 0 ] && ok "bench:costs :session-start ran in $(( $(date +%s) - t0 ))s" || bad "bench:costs exited $e: $(grep -v launcher $T/costs.out | tail -5)"
    in_cli 'cat /nido/code/nido-costs/resources/nido/admission/costs.edn' > "$COSTS_OUT"
    grep -q ':kind :session-start' "$COSTS_OUT" && grep -q "nido session:up of a fresh brian session in nido's runtime" "$COSTS_OUT" \
      && ok "the table written by the bench: $COSTS_OUT" || bad "no measured :session-start in the table"
    # each sample is two containers' peaks added; the verb container's part stands in its answer, which
    # the clutch's home keeps, and the session container's is the rest
    in_cli 'grep -h "^nido-verb-result: .*cost-bench-.*" $NIDO_HOME/runtime/verbs/*/out' 2>/dev/null \
      | grep ':verb-memory-peak [0-9]' \
      | sed 's/^.*"\(cost-bench-[0-9]*\)".*$/\1 &/' | sort -u -k1,1 | sed 's/^.*:verb-memory-peak \([0-9]*\).*$/\1/' > $T/cost-verb
    sed -n "s/^.*nido session:up of a fresh brian session.*; peaks \([0-9, ]*\).*\$/\1/p" "$COSTS_OUT" | tr -d ' ' | tr ',' '\n' > $T/cost-sum
    parts=0; wrong=0
    while read -r sum <&4 && read -r verb <&5; do
      echo "  | sample $((parts+1)): $sum bytes = session container $((sum-verb)) + verb container $verb"
      parts=$((parts+1)); [ "$verb" -gt 0 ] && [ "$((sum-verb))" -gt 0 ] || wrong=1
    done 4< $T/cost-sum 5< $T/cost-verb
    [ "$parts" = "${COST_SAMPLES:-2}" ] && [ "$wrong" = 0 ] && [ "$(wc -l < $T/cost-verb | tr -d ' ')" = "$parts" ] \
      && ok "both parts of each of $parts samples: memory.peak was read in a real verb container" \
      || bad "the samples' parts: $(wc -l < $T/cost-sum | tr -d ' ') sums, $(wc -l < $T/cost-verb | tr -d ' ') verb containers' peaks, ${COST_SAMPLES:-2} samples asked"
    [ -z "$(docker ps -aq --filter name=^/$P-brian-cost-bench)" ] && ok "the bench's sessions were destroyed" || bad "bench sessions left: $(docker ps -a --filter name=^/$P-brian-cost-bench --format '{{.Names}}')"
  fi
  [ "${KEEP:-}" = 1 ] && { DONE=1; rm -rf "$T"; echo "KEEP=1: brian b1 and the clutch left up"
    echo "$(uname -n) $(uname -m): $pass passed, $fail failed, $pend pending, the teardown not run"; [ "$fail" = 0 ]; exit; }
  nido session:destroy :project brian b1 > $T/bx.out 2>&1 && ok "brian b1 destroyed" || bad "brian destroy: $(tail -5 $T/bx.out)"
}
[ -z "${BRIAN:-}" ] || brian_steps

step "full teardown"
boot $R1 nido:runtime:down :clutch $C :volumes true :volumes-spec $VOLS > $T/down.out 2>&1 || true
docker volume rm -f $P-machine >/dev/null 2>&1 || true  # the runtime's machine volume: down leaves it, other clutches live on it
for v in demo-pg-data brian-pg-data brian-document-service-data; do docker volume rm -f $P-$v >/dev/null 2>&1 || true; done
drop_releases
drop_built_images
drop_pg_tag
trap - EXIT
# this clutch's alone: other throwaway clutches (nido-build-*) may be running beside it
[ -z "$(docker ps -aq --filter name=^/$P-)$(docker ps -aq --filter label=nido.clutch=$C)" ] && ok "no $P- container left" || bad "containers left: $(docker ps -a --filter name=^/$P- --format '{{.Names}}' | tr '\n' ' ')"
left=""; for p in $PINS; do docker image inspect $p >/dev/null 2>&1 && left="$left $p"; done
[ -n "$PINS" ] && [ -z "$left" ] && ok "no release anchor left (nido-pin)" || bad "anchors left:$left, of those looked for:$PINS"
[ -z "$(docker volume ls -q --filter name=^$P-)" ] && ok "no $P- volume left" || bad "volumes left: $(docker volume ls -q --filter name=^$P- | tr '\n' ' ')"
[ -z "$(docker network ls -q --filter name=^$P)" ] && ok "no $P network left" || bad "networks left"
[ -z "$(docker images -q "nido:${C}1")$(docker images -q "nido:${C}2")$(docker images -q "$P-pgimg")$(built_images)" ] && ok "no build image left" || bad "images left: $(built_images | tr '\n' ' ') $(docker images --format '{{.Repository}}:{{.Tag}}' | grep -E "^(nido:${C}|$P-pgimg)" | tr '\n' ' ')"
rm -rf "$T"
echo; echo "$(uname -n) $(uname -m): $pass passed, $fail failed, $pend pending"
[ "$fail" = 0 ]
}
