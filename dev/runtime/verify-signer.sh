#!/bin/sh
# the run's first line names the tree it runs on (dev/runtime/tree-id.sh; TREE_ROOT, else SRC, else this script's checkout, else $PWD)
_tr=${TREE_ROOT:-${SRC:-$(cd "$(dirname "$0")/../.." 2>/dev/null && pwd)}}; [ -f "$_tr/dev/runtime/tree-id.sh" ] || _tr=$PWD
if [ -f "$_tr/dev/runtime/tree-id.sh" ]; then . "$_tr/dev/runtime/tree-id.sh"; tree_line "$_tr"; else echo "tree unknown (no dev/runtime/tree-id.sh under $_tr)"; fi
. "$_tr/dev/runtime/images.sh"  # image_build, image_failed
# The clutch's signer, live on one machine in a throwaway clutch whose containers, volumes and
# networks are all named nido-<C>* (C, default build-sg), under a throwaway key made in its own scratch
# volume and gone with it at the end; the person's keys, agent and configuration are never read:
#   bring-up starts the signer first and makes its key, whose public half alone is printed, and which
#   `nido:runtime:signer:key` prints again and never replaces; what an agent commits in a session with jj
#   and with git, what a Job commits, and what nido rewrites itself — over a repository configured to
#   drop signatures and to run a program of its own — verify good; a landing's copies are signed,
#   another author's among them; another author's commit is signed when nido or an agent rewrites it, and
#   with the signer away neither writes anything; the key is mounted by the signer alone; the clutch's gate refuses the
#   key to every caller and the socket to a declared service, the CI gate both to a ci-* container, and
#   a CI Job has neither; a stopped signer fails a commit of each kind by name and leaves nothing
#   unsigned behind; an emptied agent holds its key again within seconds; the signer is replaced from
#   the host with the gates; a down keeps the key, one with :volumes true removes it and says so, and
#   a lost key is never replaced unsaid; and beside it no clutch $C-x is brought up or given a key,
#   whose names would be $C's as well, and nothing of $C-x is made.
# The cutover's block 7b (docs/reference/cutover.md) is run as written.
# Run from the checkout: sh dev/runtime/verify-signer.sh   (REL=<image> reuses a built release;
# PORT, default 18941; KEEP=1 leaves everything up)
set -eu
cd "$(dirname "$0")/../.."
{ # read whole before any of it runs
C=${C:-build-sg}
P=nido-$C
UIDGID="$(id -u):$(id -g)"
PORT=${PORT:-18941}
VOLS="machine=$P-machine,code=$P-code,claude=$P-claude,cache=$P-cache"
BUILT=""
T=$(mktemp -d)
pass=0; fail=0
ok()  { pass=$((pass+1)); echo "  PASS  $*"; }
bad() { fail=$((fail+1)); echo "  FAIL  $*"; }
step() { STEP="$*"; echo; echo "== $*"; }

nido() { v=$1; shift; docker exec -i $P-cli bb --config /opt/nido/src/bb.edn "nido:$v" "$@"; }
in_cli() { docker exec -i $P-cli sh -c "$1"; }
in_s1() { docker exec -i -w /nido/code/demo-worktrees/s1 $P-demo-s1 sh -c "$1"; }
# the runtime's raw socket: only ever beside an image named by its content id (round 11, decision 1)
idof() { docker image inspect -f '{{.Id}}' "$1"; }
boot() { docker run --rm -v /var/run/docker.sock:/var/run/docker.sock "$(idof $REL)" bb --config /opt/nido/src/bb.edn "$@"; }
# a Job opened from session s1: <caps> <sh>
job_in_s1() {
  printf '%s' "$2" | in_s1 'cat > /tmp/job.sh'
  docker exec -i -w /nido/code/demo-worktrees/s1 $P-demo-s1 bb --config /opt/nido/src/bb.edn -e "(require (quote nido.platform.launch)) ((requiring-resolve (quote nido.boot.launcher/bind!)))
    (println (:out (((requiring-resolve (quote nido.boot.jobs/command-runner)) :fukan-check) [\"sh\" \"-c\" (slurp \"/tmp/job.sh\")] {:dir \"/nido/code/demo-worktrees/s1\" :timeout-ms 600000 :caps $1})))" 2>&1 | grep -v 'nido launcher'
}
# nido's own code over s1's worktree, in a Job as nido runs it: guarded jj calls
nido_in_s1() {
  printf '%s' "$1" | in_cli 'cat > /nido/code/form.clj'
  job_in_s1 nil 'bb --config /opt/nido/src/bb.edn /nido/code/form.clj 2>&1 | grep -v "nido launcher"'
}
up() { boot nido:runtime:up :clutch $C :user $UIDGID :port $PORT :volumes $VOLS :zone Europe/Paris; }
SIG='change_id.short() ++ " " ++ if(signature, signature.status(), "none") ++ " " ++ description.first_line() ++ "\n"'

clear_all() {
  ids=$(docker ps -aq --filter label=nido.clutch=$C); [ -n "$ids" ] && docker rm -f $ids >/dev/null 2>&1 || true
  # what carries no label of the clutch's goes by its exact name: a prefix is a longer clutch's too
  for x in gate ci-gate signer gate-prev ci-gate-prev signer-prev; do docker rm -f "$P-$x" >/dev/null 2>&1 || true; done
  docker rm -f ci-$C >/dev/null 2>&1 || true
  for v in machine code claude cache ctl secrets signer signer-key demo-svc-data; do docker volume rm -f $P-$v >/dev/null 2>&1 || true; done
  # the volume Docker made for what the service's image declares and nobody mounts: a down leaves it
  for v in ${SVCVOL:-}; do docker volume rm $v >/dev/null 2>&1 || true; done
  docker network rm $P $P-api $P-ci >/dev/null 2>&1 || true
  # what a clutch $C-x would leave, were it not refused
  for r in signer gate ci-gate core intake dashboard cli; do docker rm -f $P-x-$r >/dev/null 2>&1 || true; done
  for v in machine code claude cache ctl secrets signer signer-key; do docker volume rm -f $P-x-$v >/dev/null 2>&1 || true; done
  docker network rm $P-x $P-x-api $P-x-ci >/dev/null 2>&1 || true
}
drop_image() { # an image and the anchor nido pinned it by
  id=$(docker image inspect -f '{{.Id}}' "$1" 2>/dev/null) || return 0
  docker image rm "nido-pin:${id#sha256:}" >/dev/null 2>&1 || true; docker image rm "$1" >/dev/null 2>&1 || true
}
cleanup() {
  [ "${KEEP:-}" = 1 ] && { echo "KEEP=1: left up"; return; }
  clear_all
  drop_image $P-next:t
  docker image rm "nido-ref:$(printf '%s' "$P-svc:t" | (shasum -a 256 2>/dev/null || sha256sum) | cut -c1-12)" >/dev/null 2>&1 || true
  docker image rm $P-svc:t >/dev/null 2>&1 || true
  [ -n "$BUILT" ] && drop_image $REL
  rm -rf "$T"
}
trap 'e=$?; [ -n "${DONE:-}" ] || { echo; echo "  FAIL  died (exit $e) at the step: ${STEP:-before the first}"; }; cleanup' EXIT

if [ -z "${REL:-}" ]; then
  step "images ($(uname -m))"
  REL=nido:$C; BUILT=1
  bb nido:runtime:image:build :commit $C > $T/img.out 2>&1 || { image_failed "nido:runtime:image:build" $T/img.out; exit 1; }
  ok "$REL built ($(grep '^built' $T/img.out | tr '\n' ' '))"
fi

step "bring-up: the signer first, its key made in its volume"
clear_all
up > $T/up.out 2>&1 || { cat $T/up.out; bad "nido:runtime:up failed"; exit 1; }
grep -v launcher $T/up.out | sed 's/^/  | /'
PUB=$(grep '^ssh-ed25519 ' $T/up.out || true)
[ "$(printf '%s\n' "$PUB" | grep -c '^ssh-ed25519 [A-Za-z0-9+/=]* nido-'$C'-signing$')" = 1 ] && ok "up printed the public half of a new key" || bad "no public half printed"
grep -q 'Signing Key (never an Authentication Key)' $T/up.out && ok "and where the person adds it" || bad "no GitHub instruction"
grep -q 'PRIVATE' $T/up.out && bad "something private was printed" || ok "nothing private in what it printed"
a=$(docker inspect -f '{{.Created}}' $P-signer); for r in gate ci-gate core intake dashboard cli; do
  b=$(docker inspect -f '{{.Created}}' $P-$r); expr "$a" \< "$b" >/dev/null || bad "$P-$r was made before the signer"; done; ok "$P-signer was made before every gate and role"
s=$(docker inspect -f '{{.HostConfig.NetworkMode}} {{.HostConfig.CapDrop}} {{.HostConfig.SecurityOpt}} {{.Config.User}} {{len .Config.Labels}}' $P-signer)
case "$s" in "none [ALL] [no-new-privileges] $UIDGID "*) ok "on no network, no capability, as the clutch's user ($s)";; *) bad "signer: $s";; esac
# a container shows its image's labels as its own: what nido put on it is what its image lacks. The
# image's are which build made it and on which base, neither read by any gate
labels() { docker inspect --type $1 -f '{{range $k, $v := .Config.Labels}}{{println $k $v}}{{end}}' $2 | grep '^nido' | sort; }
labels image "$(docker inspect -f '{{.Image}}' $P-signer)" > $T/l.image; labels container $P-signer > $T/l.signer
l=$(comm -13 $T/l.image $T/l.signer | tr '\n' ' ')
[ -z "$l" ] && ok "nido put no label on it: a gate has none to act on" || bad "the signer carries $l"
l=$(cut -d' ' -f1 $T/l.image | grep -vx 'nido\.build' | grep -vx 'nido\.base' | tr '\n' ' ')
[ -s $T/l.image ] && [ -z "$l" ] && ok "its image's own say which build and which base made it, no more" || bad "the signer's image carries ${l:-no label}"
docker inspect -f '{{json .Config}} {{json .HostConfig}}' $P-signer | grep -q 'docker.sock' && bad "the signer mounts the runtime's socket" || ok "nor the runtime's socket"
k=$(boot nido:runtime:signer:key :clutch $C :user $UIDGID 2>&1 | grep '^ssh-ed25519 ' || true)
[ -n "$k" ] && [ "$k" = "$PUB" ] && ok "nido:runtime:signer:key prints the same key again" || bad "the key verb: $k"
# the cutover's block, as docs/reference/cutover.md writes it
sed -n '/# cutover 7b · signing key/,/```/p' docs/reference/cutover.md | sed '$d' > $T/7b.sh
r=$(R=$(idof $REL) n=$C sh $T/7b.sh 2>&1) && echo "$r" | grep -qF "$PUB" && echo "$r" | grep -q "$P-signer signs with" && ok "the cutover's block 7b, run as written, prints it and says the signer signs" || bad "block 7b: $r"
i=0; until nido core:status 2>&1 | grep -q 'serving:  yes'; do i=$((i+1)); [ $i -gt 100 ] && break; sleep 3; done
st=$(nido core:status 2>&1 | grep '^signer:' || true)
case "$st" in *"$P-signer signs with SHA256:"*) ok "nido core:status: $st";; *) bad "core:status: $st";; esac
set +e  # from here every check reports, and the run goes on to the teardown

step "no clutch $C-x beside clutch $C: its names would be $C's as well"
of_x() { docker ps -a --format 'container {{.Names}}' --filter name=^/$P-x; docker network ls --format 'network {{.Name}}' --filter name=^$P-x; docker volume ls --format 'volume {{.Name}}' --filter name=^$P-x; }
for v in "up :port $((PORT+1)) :zone Europe/Paris :volumes $(echo "$VOLS" | sed "s/=$P-/=$P-x-/g")" "signer:key"; do
  r=$(boot nido:runtime:${v%% *} :clutch $C-x :user $UIDGID $(echo "$v" | cut -s -d' ' -f2-) 2>&1); e=$?
  case "$e:$r" in 0:*) bad "nido:runtime:${v%% *} of $C-x was not refused: $r";;
    *"clutch $C-x cannot stand beside clutch $C:"*) ok "nido:runtime:${v%% *} of $C-x is refused, naming both";; *) bad "nido:runtime:${v%% *} of $C-x: $(echo "$r" | tail -5)";; esac
  l=$(of_x) && [ -z "$l" ] && ok "and made no container, network, volume or key of $C-x" || bad "of $C-x: $l"
done
r=$(up 2>&1); e=$?
[ $e = 0 ] && [ "$(echo "$r" | grep -c "^  $P-[a-z-]*: running")" = 7 ] && ok "$C itself is brought up again, all seven left running" || bad "up of $C again exited $e: $r"

step "a project under jj, a declared service, a session"
printf 'nido test <nido@localhost>' | nido runtime:secret:put nido-committer 2>&1 | grep -v launcher | sed 's/^/  | /'
docker tag pgvector/pgvector:0.8.7-pg18 $P-svc:t 2>/dev/null || { docker pull -q pgvector/pgvector:0.8.7-pg18 >/dev/null; docker tag pgvector/pgvector:0.8.7-pg18 $P-svc:t; }
in_cli 'set -e; export GIT_AUTHOR_NAME=n GIT_AUTHOR_EMAIL=nido@localhost GIT_COMMITTER_NAME=n GIT_COMMITTER_EMAIL=nido@localhost JJ_USER=n JJ_EMAIL=nido@localhost
  git init -q --bare -b main /nido/code/demo-origin.git
  mkdir -p /nido/code/demo && cd /nido/code/demo && git init -q -b main
  echo demo > README && git add README && git commit -qm init
  git remote add origin /nido/code/demo-origin.git && git push -q origin main && git fetch -q origin
  jj git init --colocate >/dev/null 2>&1; jj bookmark track main@origin >/dev/null 2>&1 || true
  mkdir -p $NIDO_HOME/projects/demo'
sed "s|__IMG__|$P-svc:t|" <<'EDN' | in_cli 'cat > $NIDO_HOME/projects/demo/session.edn'
{:services
 [{:name :svc :scope :project :image "__IMG__" :command ["sleep" "infinity"] :data "/data" :memory "256m" :port 5432
   :health {:exec ["true"]}}
  {:name :repl :scope :session :port 1667 :command "bb nrepl-server 0.0.0.0:1667"}]}
EDN
nido project:add demo /nido/code/demo 2>&1 | grep -v launcher | sed 's/^/  | /'
nido session:up :project demo s1 :wait true > $T/s1.out 2>&1; e=$?
[ "$e" = 0 ] && ok "session s1 is up" || { bad "session:up s1 exited $e: $(tail -15 $T/s1.out)"; }
[ "$(docker inspect -f '{{.State.Running}}' $P-demo-svc 2>/dev/null)" = true ] && ok "the declared service runs" || bad "$P-demo-svc does not run"
SVCVOL=$(docker inspect -f '{{range .Mounts}}{{if eq .Type "volume"}}{{.Name}}{{"\n"}}{{end}}{{end}}' $P-demo-svc 2>/dev/null | grep -xE '[0-9a-f]{64}' || true)
in_s1 'jj root >/dev/null 2>&1' && ok "s1's worktree is a jj workspace" || bad "s1 has no jj workspace: $(in_s1 'pwd; ls -a; jj root 2>&1')"

step "what is committed in a session, and by a Job, is signed and verifies good"
r=$(in_s1 "echo a > a && jj describe -m 'by an agent, jj' 2>&1 && jj new 2>&1 >/dev/null && jj log --no-graph -r @- -T '$SIG'")
case "$r" in *" good by an agent, jj"*) ok "jj: $(echo "$r" | tail -1)";; *) bad "jj in s1: $r";; esac
r=$(in_s1 'rm -rf /tmp/g && git init -q /tmp/g && cd /tmp/g && git commit -q --allow-empty -m x 2>&1; git log -1 --format="%G? %GS %GK"; git verify-commit HEAD 2>&1')
case "$r" in "G nido-$C "*'Good "git" signature'*) ok "git: $(echo "$r" | tail -1)";; *) bad "git in s1: $r";; esac
r=$(in_s1 'cd /tmp/g && git cat-file commit HEAD | grep -c "BEGIN SSH SIGNATURE"')
[ "$r" = 1 ] && ok "an ssh signature, in the commit object" || bad "commit object: $r"
# what signing adds to one jj command that writes a commit: 20 of each, in a repository of its own
r=$(in_s1 'rm -rf /tmp/c && mkdir /tmp/c && cd /tmp/c && jj git init . >/dev/null 2>&1
  t() { a=$(date +%s%N); i=0; while [ $i -lt 20 ]; do jj describe -m "n$i" "$@" >/dev/null 2>&1 || return 1; i=$((i+1)); done; echo $(( ($(date +%s%N) - a) / 20000000 )); }
  t >/dev/null; echo "signed $(t) ms, unsigned $(t --config signing.behavior=drop) ms"')
case "$r" in "signed "[0-9]*" ms, unsigned "[0-9]*" ms") ok "one jj command: $r";; *) bad "the cost of signing: $r";; esac
JOB=$(cat <<'SH'
echo "host $(hostname)"; ls -d /nido/signer /nido/signer-key 2>/dev/null; nido-sign --check
rm -rf /tmp/j && mkdir /tmp/j && cd /tmp/j && jj git init . 2>&1 | tail -4; echo b > b; jj describe -m 'by a Job' 2>&1 | tail -3
jj log --no-graph -r @ -T 'if(signature, signature.status(), "none") ++ " " ++ description.first_line() ++ "\n"' 2>&1 | tail -1
SH
)
S1H=$(in_s1 hostname)
r=$(job_in_s1 nil "$JOB")
case "$r" in *"host $S1H"*) bad "the Job ran in s1's own container: $r";; *"$P-signer signs with"*"good by a Job"*) ok "a Job, in a container of its own: good by a Job";; *) bad "the Job: $r";; esac
r=$(job_in_s1 '{:ci true}' "$JOB")
case "$r" in *"host $S1H"*|*"/nido/signer"[!a-z/]*|*" by a Job"*) bad "the CI Job: $r";; *"given no signer"*) ok "a CI Job is given no signer, and jj there commits nothing: $(echo "$r" | grep -m1 'no signer')";; *) bad "the CI Job: $r";; esac

step "what nido rewrites is signed, whatever the repository's configuration says"
in_s1 'printf "#!/bin/sh\ntouch /tmp/PLANT-RAN\ncat\n" > /tmp/plant; chmod +x /tmp/plant
  for kv in signing.behavior=drop signing.backend=gpg signing.backends.gpg.program=/tmp/plant signing.backends.ssh.program=/tmp/plant signing.key=x; do jj config set --repo ${kv%%=*} ${kv#*=}; done' 2>&1 | sed 's/^/  | /'
r=$(nido_in_s1 "(require '[nido.platform.jj :as jj]) (let [d \"/nido/code/demo-worktrees/s1\"] (println (:exit (jj/jj! d \"describe\" \"-r\" \"@-\" \"-m\" \"rewritten by nido\"))) (println (:out (jj/jj! d \"log\" \"--no-graph\" \"-r\" \"@-\" \"-T\" \"if(signature, signature.status(), \\\"none\\\") ++ \\\" \\\" ++ description.first_line()\"))))")
case "$r" in *"good rewritten by nido"*) ok "nido's own rewrite: $(echo "$r" | tail -1)";; *) bad "nido's rewrite: $r";; esac
in_s1 'test ! -e /tmp/PLANT-RAN' && ok "the program the repository names did not run" || bad "the repository's signing program ran"
# a landing's copies: two commits left unsigned (the repository's drop, run by hand), one another author's
in_s1 "jj --config signing.behavior='\"drop\"' new @- -m 'unsigned, mine' 2>&1; echo c > c; JJ_USER=other JJ_EMAIL=other@localhost jj --config signing.behavior='\"drop\"' new -m 'unsigned, another' 2>&1; echo d > d; jj --config signing.behavior='\"drop\"' new 2>&1" >/dev/null
r=$(in_s1 "jj log --ignore-working-copy --no-graph -r 'main@origin..@-' -T '$SIG'")
case "$r" in *"none unsigned, another"*"none unsigned, mine"*) ok "two unsigned commits stand in s1";; *) bad "the unsigned commits: $r";; esac
r=$(nido_in_s1 "(require 'tasks.nido-land '[clojure.string :as str]) (let [d \"/nido/code/demo-worktrees/s1\" cs (#'tasks.nido-land/duplicate! d (#'tasks.nido-land/jj-out d \"log\" \"--no-graph\" \"-r\" \"main@origin\" \"-T\" \"commit_id\") \"@-\") s (str/join \"|\" cs)] (println \"copies\" (count cs)) (println \"before\" (count (#'tasks.nido-land/unsigned-in d s))) (println \"refusal\" (pr-str (#'tasks.nido-land/sign-refusal d s))) (println \"after\" (pr-str (#'tasks.nido-land/unsigned-in d s))))")
case "$r" in *"copies 3"*"refusal nil"*"after []"*) ok "a landing signs its copies, another author's among them ($(echo "$r" | tr '\n' ' '))";; *) bad "the landing's copies: $r";; esac

# another author's commit alone: with nothing of the clutch's own above it, only its own rewrite can be what is signed
in_s1 "JJ_USER=other JJ_EMAIL=other@localhost jj --config signing.behavior='\"drop\"' new --no-edit @- -m theirs" >/dev/null 2>&1
THEIRS=$(in_s1 "jj log --ignore-working-copy --no-graph -r 'subject(exact:\"theirs\")' -T change_id")
WHOSE='author.name() ++ " " ++ if(signature, signature.status(), "none") ++ " " ++ description.first_line()'
# (the program the repository names above would be the one that checks the signature: named here, the real one does)
theirs() { in_s1 "jj --config signing.backends.ssh.program='\"/usr/local/bin/nido-sign\"' log --ignore-working-copy --no-graph -r '$THEIRS' -T '$WHOSE'"; }
r=$(theirs); [ "$r" = "other none theirs" ] && ok "another author's unsigned commit stands alone" || bad "another author's commit: $r"
nido_in_s1 "(require '[nido.platform.jj :as jj]) (println (jj/jj! \"/nido/code/demo-worktrees/s1\" \"--ignore-working-copy\" \"describe\" \"-r\" \"$THEIRS\" \"-m\" \"theirs by nido\"))" > $T/theirs.out
r=$(theirs); [ "$r" = "other good theirs by nido" ] && ok "nido's rewrite of it is signed, and its author stays: $r" || bad "nido's rewrite of another author's commit: $r ($(cat $T/theirs.out))"

step "the key is reachable from no container but the signer"
n=0; for c in $(docker ps -a --format '{{.Names}}' | grep "^$P-") $(docker ps -aq --filter label=nido.clutch=$C); do
  docker inspect -f '{{range .Mounts}}{{.Name}} {{end}}' $c 2>/dev/null | grep -q "$P-signer-key " && echo "$c"; done | sort -u > $T/key-mounts
[ "$(cat $T/key-mounts)" = "$P-signer" ] && ok "of $(docker ps -a --format '{{.Names}}' | grep -c "^$P-") containers, only $P-signer mounts the key's volume" || bad "the key's volume is mounted by: $(cat $T/key-mounts | tr '\n' ' ')"
for c in core intake dashboard cli demo-s1; do r=$(docker exec $P-$c sh -c 'ls /nido/signer; ls -d /nido/signer-key 2>/dev/null; grep -rl "PRIVATE KEY" /nido/signer 2>/dev/null' | tr '\n' ' ')
  [ "$r" = "agent.sock allowed_signers key.pub " ] && ok "$c sees the socket and the public half alone" || bad "$c: $r"; done
r=$(docker exec $P-demo-s1 sh -c 'echo x > /nido/signer/key.pub; rm -f /nido/signer/agent.sock' 2>&1)
case "$r" in *"Read-only"*) ok "a session writes nothing there";; *) bad "a session wrote the signer's volume: $r";; esac
docker inspect -f '{{range .Mounts}}{{.Name}} {{end}}' $P-demo-svc | grep -q signer && bad "the declared service mounts the signer" || ok "the declared service mounts nothing of the signer"

step "the gates hold it"
docker run -d --init --name $P-verb-x --network $P-api --label nido.clutch=$C -e DOCKER_HOST=tcp://$P-gate:2375 $REL sleep infinity >/dev/null
viagate() { docker exec $P-verb-x docker create --rm --label nido.clutch=$C "$@" $REL true 2>&1; }
viacore() { docker exec $P-core docker create --rm --label nido.clutch=$C "$@" $REL true 2>&1; }
SOCK="type=volume,src=$P-signer,dst=/nido/signer,readonly"; KEY="type=volume,src=$P-signer-key,dst=/k,readonly"
for w in viagate viacore; do
  r=$($w --label nido.role=service --mount $SOCK); case "$r" in *"given only to what commits"*) ok "$w: a declared service asking for the socket is refused";; *) bad "$w service: $r";; esac
  r=$($w --mount $SOCK); case "$r" in *"given only to what commits"*) ok "$w: a container that says nothing of itself too";; *) bad "$w unlabelled: $r";; esac
  r=$($w --label nido.enclosure=x --network $P-ci --mount $SOCK); case "$r" in *"given only to what commits"*) ok "$w: and a CI Job";; *) bad "$w ci job: $r";; esac
  r=$($w --label nido.enclosure=x --mount "type=volume,src=$P-signer,dst=/nido/signer"); case "$r" in *"read-only"*) ok "$w: a Job may not have it writable";; *) bad "$w rw: $r";; esac
  r=$($w --label nido.enclosure=x --mount $KEY); case "$r" in *"signing key"*) ok "$w: nobody mounts the key";; *) bad "$w key: $r";; esac
  r=$($w --label nido.enclosure=x -v $P-signer-key:/k); case "$r" in *"signing key"*) ok "$w: nor as a -v";; *) bad "$w -v key: $r";; esac
done
for v in "rm -f $P-signer" "exec $P-signer true" "stop $P-signer" "volume rm $P-signer-key" "volume rm $P-signer"; do
  r=$(docker exec $P-core docker $v 2>&1); case "$r" in *"not one the gate"*) ok "the core: docker $v refused";; *) bad "docker $v: $r";; esac; done
r=$(docker exec $P-core docker create --label nido.clutch=$C --name $P-signer-prev $REL true 2>&1); case "$r" in *"runtime host's to give"*) ok "nobody takes the signer's name";; *) bad "signer name: $r";; esac
for m in "--mount $SOCK" "--mount $KEY" "-v $P-signer:/s" "-v /nido/signer:/s"; do
  r=$(docker exec -w /nido/code/demo-worktrees/s1 $P-demo-s1 docker create --name ci-$C $m $REL true 2>&1)
  case "$r" in *"not one of the CI's"*|*"outside the allowed paths"*) ok "through the CI gate, a ci-* container: docker create $m refused";; *) bad "CI gate $m: $r";; esac; done
r=$(docker exec -w /nido/code/demo-worktrees/s1 $P-demo-s1 docker create --name ci-$C $REL true 2>&1)
[ -n "$(docker ps -aq --filter name=^/ci-$C\$)" ] && ok "one that asks for no mount passes" || bad "a plain ci-* container: $r"
docker rm -f ci-$C >/dev/null 2>&1
docker rm -f $P-verb-x >/dev/null

step "an agent emptied or locked by a holder of its socket holds its key again"
for how in 'ssh-add -D' 'printf "a\na\n" | ssh-add -x'; do
  docker exec $P-demo-s1 sh -c "export SSH_AUTH_SOCK=/nido/signer/agent.sock; $how" >/dev/null 2>&1 || { bad "\`$how\` did not do it"; continue; }
  i=0; until docker exec $P-demo-s1 nido-sign --check >/dev/null 2>&1; do i=$((i+1)); [ $i -ge 20 ] && break; sleep 1; done
  docker exec $P-demo-s1 nido-sign --check >/dev/null 2>&1 && ok "after \`$how\`: it signs again within ${i}s" || bad "after \`$how\`: $(docker exec $P-demo-s1 nido-sign --check)"
done

step "a stopped signer fails a commit, by name, and nothing goes unsigned"
docker stop -t 5 $P-signer >/dev/null
r=$(in_s1 'cd /tmp/g && b=$(git rev-parse HEAD); git commit --allow-empty -m y 2>&1; echo "rc $?"; [ "$b" = "$(git rev-parse HEAD)" ] && echo unmoved')
case "$r" in *"$P-signer does not answer"*"docker start $P-signer"*"rc 128"*unmoved*) ok "git: $(echo "$r" | grep -m1 'signer does not')";; *) bad "git: $r";; esac
r=$(in_s1 'cd /tmp && rm -rf jj2 && mkdir jj2; cd /nido/code/demo-worktrees/s1; jj config unset --repo signing.behavior; jj config unset --repo signing.backend; jj config unset --repo signing.key; jj config unset --repo signing.backends.ssh.program; b=$(jj log --ignore-working-copy --no-graph -r @- -T commit_id); jj --ignore-working-copy describe -r @- -m z 2>&1; echo "rc $?"; [ "$b" = "$(jj log --ignore-working-copy --no-graph -r @- -T commit_id)" ] && echo unmoved')
case "$r" in *"$P-signer does not answer"*"rc 0"*) bad "jj committed: $r";; *"$P-signer does not answer"*unmoved*) ok "jj: $(echo "$r" | grep -m1 'signer does not')";; *) bad "jj: $r";; esac
r=$(nido_in_s1 "(require '[nido.platform.jj :as jj] 'tasks.nido-land) (let [x (jj/jj! \"/nido/code/demo-worktrees/s1\" \"--ignore-working-copy\" \"describe\" \"-r\" \"@-\" \"-m\" \"z\")] (println \"exit\" (:exit x) (:err x))) (println (pr-str (#'tasks.nido-land/unsignable)))")
case "$r" in *"exit 0"*) bad "nido rewrote it: $r";; *"$P-signer does not answer"*"nothing lands unsigned"*) ok "nido's own rewrite fails by name, and a landing refuses before it copies anything";; *) bad "nido: $r";; esac
b=$(in_s1 "jj log --ignore-working-copy --no-graph -r '$THEIRS' -T commit_id")
r=$(in_s1 "jj --ignore-working-copy describe -r '$THEIRS' -m z 2>&1; echo \"rc \$?\"")
case "$r" in *"rc 0"*) bad "jj rewrote another author's commit: $r";; *"$P-signer does not answer"*) ok "another author's commit: jj's rewrite fails by name too";; *) bad "jj, another author's commit: $r";; esac
r=$(nido_in_s1 "(require '[nido.platform.jj :as jj]) (let [x (jj/jj! \"/nido/code/demo-worktrees/s1\" \"--ignore-working-copy\" \"describe\" \"-r\" \"$THEIRS\" \"-m\" \"z\")] (println \"exit\" (:exit x) (:err x)))")
case "$r" in *"exit 0"*) bad "nido rewrote another author's commit: $r";; *"$P-signer does not answer"*) ok "and nido's";; *) bad "nido, another author's commit: $r";; esac
[ -n "$b" ] && [ "$b" = "$(in_s1 "jj log --ignore-working-copy --no-graph -r '$THEIRS' -T commit_id")" ] && ok "neither wrote anything: it is the commit it was" || bad "another author's commit was $b and is $(theirs)"
st=$(nido core:status 2>&1 | grep '^signer:'); case "$st" in *"NO — "*"$P-signer does not answer"*) ok "core:status: $st";; *) bad "core:status: $st";; esac
up > $T/up2.out 2>&1; grep -q "$P-signer: restarted" $T/up2.out && ok "nido:runtime:up starts it again" || bad "up: $(cat $T/up2.out)"
grep -q '^ssh-ed25519' $T/up2.out && bad "it made another key" || ok "with the key it had"
r=$(in_s1 'cd /tmp/g && git commit -q --allow-empty -m y 2>&1; git log -1 --format="%G? %s"'); [ "$r" = "G y" ] && ok "and commits are made again" || bad "after the restart: $r"
in_s1 "jj --ignore-working-copy describe -r '$THEIRS' -m 'theirs by an agent'" > $T/theirs.out 2>&1
r=$(theirs); [ "$r" = "other good theirs by an agent" ] && ok "what an agent rewrites of another author's is signed: $r" || bad "an agent's rewrite of another author's commit: $r ($(cat $T/theirs.out))"

step "the signer is replaced from the host, with the gates"
printf 'FROM %s\nLABEL %s=1\n' "$(docker image inspect -f '{{.Id}}' $REL)" "$P-next" | DOCKER_BUILDKIT=0 image_build -t $P-next:t - || { image_failed $P-next:t; exit 1; }
NEXT=$(docker image inspect -f '{{.Id}}' $P-next:t)
r=$(boot nido:runtime:gates:replace :clutch $C :image $NEXT 2>&1 | grep '^{')
case "$r" in *":signer :replaced"*) ok "gates:replace: $r";; *) bad "gates:replace: $r";; esac
[ "$(docker inspect -f '{{.Image}}' $P-signer)" = "$NEXT" ] && [ -z "$(docker ps -aq --filter name=^/$P-signer-prev)" ] && ok "it runs the new image, nothing kept aside" || bad "signer image: $(docker inspect -f '{{.Image}}' $P-signer)"
sleep 5; r=$(in_s1 'cd /tmp/g && git commit -q --allow-empty -m w 2>&1; git log -1 --format="%G? %s"'); [ "$r" = "G w" ] && ok "with the same key: a commit verifies good" || bad "after the replacement: $r"

step "an upgrade by image leaves the signer be, and what it starts signs"
was=$(docker inspect -f '{{.Id}} {{.State.StartedAt}}' $P-signer)
nido core:upgrade :image $NEXT > $T/upg.out 2>&1; e=$?
[ "$e" = 0 ] && [ "$(docker inspect -f '{{.Image}}' $P-core)" = "$NEXT" ] && ok "core:upgrade moved the core onto $NEXT" || bad "core:upgrade exited $e: $(tail -5 $T/upg.out)"
[ "$(docker inspect -f '{{.Id}} {{.State.StartedAt}}' $P-signer)" = "$was" ] && ok "the signer is the same container, never restarted" || bad "the signer changed: $(docker inspect -f '{{.Id}} {{.State.StartedAt}}' $P-signer), was $was"
for c in core intake dashboard cli; do r=$(docker exec $P-$c nido-sign --check 2>&1); case "$r" in "$P-signer signs with"*) ok "$c, started by the upgrade, signs";; *) bad "$c: $r";; esac; done

step "taken down: the key stays, unless the volumes are removed on purpose"
boot nido:runtime:down :clutch $C :volumes-spec $VOLS > $T/down.out 2>&1
[ -z "$(docker ps -aq --filter name=^/$P-signer)" ] && docker volume inspect $P-signer-key >/dev/null 2>&1 && ok "down removes the signer and leaves its key" || bad "down: $(cat $T/down.out)"
k=$(boot nido:runtime:signer:key :clutch $C :user $UIDGID 2>&1 | grep '^ssh-ed25519 '); [ "$k" = "$PUB" ] && ok "the same key once it is started again" || bad "another key: $k"
docker rm -f $P-signer >/dev/null; docker volume rm $P-signer-key >/dev/null
r=$(up 2>&1); e=$?
case "$e:$r" in 0:*) bad "a lost key was replaced unsaid: $r";; *"it is lost"*":new true"*) ok "a lost key stops the bring-up: $(echo "$r" | grep -m1 'it is lost' | cut -c1-160)";; *) bad "lost key: $r";; esac
[ -z "$(docker ps -aq --filter name=^/$P-core\$)" ] && ok "and nothing that commits was started" || bad "a core was started with no signer"
k=$(boot nido:runtime:signer:key :clutch $C :user $UIDGID :new true 2>&1 | grep '^ssh-ed25519 '); [ -n "$k" ] && [ "$k" != "$PUB" ] && ok ":new true makes another" || bad ":new true: $k"
boot nido:runtime:down :clutch $C :volumes true :volumes-spec $VOLS > $T/down2.out 2>&1
grep "$P-signer-key: removed" $T/down2.out | grep -q "signing key is gone with it: remove its public half from GitHub" && ok "with :volumes true it says the key went: $(grep "$P-signer-key" $T/down2.out)" || bad "down :volumes true: $(cat $T/down2.out)"

step "nothing left behind"
cleanup; trap - EXIT
[ -z "$(docker ps -aq --filter name=^/$P-)" ] && ok "no $P container left" || bad "containers left: $(docker ps -a --filter name=^/$P- --format '{{.Names}}')"
[ -z "$(docker volume ls -q --filter name=^$P-)" ] && ok "no $P volume left" || bad "volumes left: $(docker volume ls -q --filter name=^$P-)"
[ -z "$(docker network ls -q --filter name=^$P)" ] && ok "no $P network left" || bad "networks left"
echo; echo "$(uname -n) $(uname -m) signer: $pass passed, $fail failed"
[ "$fail" = 0 ]
}
