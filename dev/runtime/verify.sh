#!/bin/sh
# the run's first line names the tree it runs on (dev/runtime/tree-id.sh; TREE_ROOT, else SRC, else this script's checkout, else $PWD)
_tr=${TREE_ROOT:-${SRC:-$(cd "$(dirname "$0")/../.." 2>/dev/null && pwd)}}; [ -f "$_tr/dev/runtime/tree-id.sh" ] || _tr=$PWD
if [ -f "$_tr/dev/runtime/tree-id.sh" ]; then . "$_tr/dev/runtime/tree-id.sh"; tree_line "$_tr"; else echo "tree unknown (no dev/runtime/tree-id.sh under $_tr)"; fi
. "$_tr/dev/runtime/images.sh"  # image_build, image_failed
# Step A of nido in the runtime, verified on one machine, in a throwaway clutch whose containers,
# volumes and network are all named nido-build-*:
#   the runtime and release images build; nido's Docker gate fronts the socket; a core runs in a
#   container; a Job it is asked to open runs in a detached container of its own and calls the core
#   back; a Job running past 11 minutes is recorded with its real exit; a core restarted while a Job
#   runs takes it back and records its outcome; the gate refuses a privileged create and a mount
#   outside its allowlist, and acts on no container but its clutch's — and every bypass review
#   round 1 named: a volume bound to a host path by its driver options, a foreign named volume, a
#   volume mount's driver config, a root or privileged exec, a connect to the API network, a second
#   request smuggled behind an Upgrade; a container that mounts no control socket is answered no
#   runtime command without a token the core handed it, and a Job's container mounts neither the
#   control socket nor the secrets; a capped Job's JVM sizes its heap to its cap without a word on
#   stderr; the chat reaper's exec passes; both gates refuse every bypass review round 2 named
#   (verify-gate.sh); the image build runs through the gate with BuildKit; nothing is left behind.
# Run from anywhere: sh dev/runtime/verify.sh   (KEEP=1 leaves everything up for a look)
# CLAUDE_CODE_OAUTH_TOKEN, when exported, reaches the core by name only.
set -eu
cd "$(dirname "$0")/../.."
{ # read whole before any of it runs, so an edit to this file never reaches a run under way
C=${C:-build-a}
P=nido-$C
NET=$P
UIDGID="$(id -u):$(id -g)"
REL=${REL:-nido:$C-boot}
GATE=tcp://$P-gate:2375
PORT=${PORT:-18911}
VOLS="machine=$P-machine,code=$P-code,claude=$P-claude,cache=$P-cache,ctl=$P-ctl,secrets=$P-secrets"
pass=0; fail=0; pend=0
ok()  { pass=$((pass+1)); echo "  PASS  $*"; }
bad() { fail=$((fail+1)); echo "  FAIL  $*"; }
pending() { pend=$((pend+1)); echo "  PENDING  $*"; }
step() { STEP="$*"; echo; echo "== $*"; }

clear_clutch() {
  for r in gate ci-gate core intake dashboard cli signer upgrade gate-probe asker target smuggled; do docker rm -f $P-$r >/dev/null 2>&1 || true; done
  docker network rm nido-build-x-other >/dev/null 2>&1 || true
  ids=$(docker ps -aq --filter label=nido.clutch=$C); [ -n "$ids" ] && docker rm -f $ids >/dev/null 2>&1 || true
  for v in machine code claude cache ctl secrets signer signer-key; do docker volume rm -f $P-$v >/dev/null 2>&1 || true; done
  for n in $NET $P-api $P-ci; do docker network rm $n >/dev/null 2>&1 || true; done
}
cleanup() {
  [ "${KEEP:-}" = 1 ] && { echo "KEEP=1: left up"; return; }
  clear_clutch
  # each release with its anchor (nido-pin:<id>), and before the toolchain it was built on: the runtime
  # finds the layers the classic builder made by going down to that base, so once the base is gone (a later
  # build moves its tag) a release removed takes its last layer alone, and the others stay without a name
  for t in $REL nido:$C; do
    id=$(docker image inspect -f '{{.Id}}' $t 2>/dev/null) || continue
    RELIDS="${RELIDS:-} $id"; docker image rm $t "nido-pin:${id#sha256:}" >/dev/null 2>&1 || true
  done
  docker image rm $P-toolchain:latest >/dev/null 2>&1 || true
  # the toolchain's anchor this run's build put on it (the image stays where a tag still names it)
  for id in ${BASEID:-} ${BUILTBASE:-}; do case "$id" in sha256:*) docker image rm "nido-pin:${id#sha256:}" >/dev/null 2>&1 || true;; esac; done
}
trap 'e=$?; [ -n "${DONE:-}" ] || { echo; echo "  FAIL  died (exit $e) at the step: ${STEP:-before the first}"; }; cleanup' EXIT

step "images ($(uname -m)) — bootstrap: the toolchain image, then this checkout's release on it"
t0=$(date +%s)
# the bootstrap's own verb: the toolchain pulled by its pinned digests, the release FROM its content id
bb nido:runtime:image:build :commit ${REL#nido:} > /tmp/$P-img.out 2>&1 || { image_failed "nido:runtime:image:build" /tmp/$P-img.out; exit 1; }
BASEID=$(sed -n 's/^built nido-runtime:[0-9a-f]* as \(sha256:[0-9a-f]*\)$/\1/p' /tmp/$P-img.out | tail -1)
TC=$P-toolchain:latest
docker tag "$BASEID" $TC   # the probes below run the toolchain by this name, the run's own
ok "the toolchain ($BASEID) and $REL built in $(( $(date +%s) - t0 ))s"
v=$(docker run --rm $REL sh -c 'git --version; bb --version; docker buildx version; tini --version; echo NIDO_RUNTIME=$NIDO_RUNTIME' | tr '\n' ' ')
echo "  toolchain: $v"
case "$v" in *"git version 2.5"[6-9]*"babashka"*"buildx"*"tini"*"NIDO_RUNTIME=1"*) ok "toolchain pinned (git ≥2.56, bb, buildx, tini, NIDO_RUNTIME=1)";; *) bad "toolchain: $v";; esac

step "a throwaway clutch, brought up as a person brings one up (nido:runtime:up)"
clear_clutch
docker run --rm -v /var/run/docker.sock:/var/run/docker.sock "$(docker image inspect -f '{{.Id}}' $REL)" bb --config /opt/nido/src/bb.edn \
  nido:runtime:up :clutch $C :user $UIDGID :port $PORT :volumes $VOLS :zone Europe/Paris > /tmp/$P-up.out 2>&1 || { tail -20 /tmp/$P-up.out; bad "nido:runtime:up failed"; exit 1; }
grep -v 'nido launcher' /tmp/$P-up.out | sed 's/^/  | /'
i=0; until docker logs $P-gate 2>&1 | grep -q "nido gate: clutch on 2375"; do i=$((i+1)); [ $i -gt 60 ] && { docker logs $P-gate | tail; bad "the gate does not serve"; exit 1; }; sleep 2; done
ok "gate serving: $(docker logs $P-gate 2>&1 | grep 'nido gate:')"

# A container of the clutch's as a person might make one: its user, its volumes, a HOME of its own.
run_args() {
  echo "--network $NET -u $UIDGID --tmpfs /nido/user:uid=${UIDGID%:*},gid=${UIDGID#*:},mode=0755 \
 --mount type=volume,src=$P-machine,dst=/nido/machine --mount type=volume,src=$P-code,dst=/nido/code \
 --mount type=volume,src=$P-cache,dst=/nido/cache \
 --mount type=volume,src=$P-claude,dst=/nido/user/.claude,volume-subpath=claude \
 --mount type=volume,src=$P-claude,dst=/nido/user/.codex,volume-subpath=codex \
 --mount type=volume,src=$P-cache,dst=/nido/user/.m2,volume-subpath=m2 \
 -e NIDO_HOME=/nido/machine/homes/$C -e NIDO_MACHINE=/nido/machine -e NIDO_CLUTCH=$C -e NIDO_RUNTIME_VOLUMES=$VOLS \
 -e NIDO_CONTAINER_IMAGE=$REL -e DOCKER_HOST=$GATE -w /opt/nido/src"
}
# The clutch's own containers (the core, the cli) also mount its control socket's and secrets' volumes.
priv_args() {
  echo "--mount type=volume,src=$P-ctl,dst=/nido/ctl --mount type=volume,src=$P-secrets,dst=/nido/secrets \
 -e NIDO_CTL_SOCKET=/nido/ctl/ctl.sock -e NIDO_SECRETS=/nido/secrets"
}

step "the core, in a container"
wait_serving() {
  i=0; until docker logs --since "$1" $P-core 2>&1 | grep -q serving; do
    i=$((i+1)); [ $i -gt 100 ] && { docker logs $P-core 2>&1 | tail -20; bad "the core does not serve: $(docker inspect -f '{{.State.Status}} exit {{.State.ExitCode}}' $P-core)"; return 1; }; sleep 3; done
}
wait_serving 0
ok "core serving: $(docker logs $P-core 2>&1 | grep serving | tail -1)"
probe() { c=$1; shift; docker exec $c bb --config /opt/nido/src/bb.edn /opt/nido/src/dev/runtime/probe.clj "$@" 2>&1 | grep -v "nido launcher"; }

step "a Job the core opens runs detached in its own container and calls the core back"
out=$(probe $P-core status)
echo "$out" | sed 's/^/  | /'
case "$out" in *":exit 0"*"in-a-container"*"serving"*) ok "Job ran in a container and read the core over its socket";; *) bad "status Job: $out";; esac
case "$out" in *"job-host: $P-core"*) bad "the Job ran in the core's own container";; *"job-host: "*) ok "the Job's host is not the core's";; *) bad "the Job did not say where it ran";; esac
left=$(docker ps -aq --filter label=nido.clutch=$C --filter label=nido.enclosure | wc -l | tr -d ' ')
[ "$left" = 0 ] && ok "its container was removed once its outcome was recorded" || bad "$left Job containers left"

step "a Job holds of a list its opener inherited only what both hold, started directly and through the core"
listed() { docker exec -e NIDO_INPUT_PATHS=/nido/code/a:/tmp/y $1 bb --config /opt/nido/src/bb.edn /opt/nido/src/dev/runtime/probe.clj list 2>&1 | grep -v "nido launcher" || true; }
for w in "core false" "cli true"; do
  r=$(listed $P-${w% *}); echo "$r" | sed 's/^/  | /'
  case "$r" in *"asked-the-core=${w#* }"*"held=[/nido/code/a]"*) ok "from $P-${w% *} (asked the core: ${w#* }) the /tmp entry is gone and the other stays";; *) bad "from $P-${w% *} the Job holds: $r";; esac
done

step "a Job past 11 minutes (opener in $P-cli), and a core restart while Jobs run (opener in the core)"
(probe $P-cli sleep 670 long > /tmp/$P-long.out 2>&1 &)
(probe $P-core sleep 150 adopt > /tmp/$P-adopt.out 2>&1 &)
i=0; until [ "$(docker ps -q --filter label=nido.clutch=$C --filter label=nido.enclosure | wc -l | tr -d ' ')" -ge 2 ]; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 2; done
echo "  running Job containers: $(docker ps --filter label=nido.clutch=$C --filter label=nido.enclosure --format '{{.Names}} {{.Label "nido.attempt"}}' | tr '\n' ';')"
job=$(docker ps --filter label=nido.clutch=$C --filter label=nido.enclosure --format '{{.Names}}' | head -1)
m=$(docker inspect -f '{{range .Mounts}}{{.Name}} {{end}}' $job)
case "$m" in *$P-ctl*|*$P-secrets*) bad "a Job mounts the control socket or the secrets: $m";; *$P-code*) ok "a Job's container mounts neither the control socket nor the secrets ($job)";; *) bad "a Job's mounts read: $m";; esac
e=$(docker exec $job sh -c 'ls /nido/ctl /nido/secrets 2>&1; env | grep -c "NIDO_CTL_SOCKET\|NIDO_SECRETS"' || true)
case "$e" in *"No such file"*"No such file"*0) ok "and sees neither path nor variable";; *) bad "a Job sees: $e";; esac
docker exec $job sh -c 'test -r /nido/host-cgroup/cgroup.controllers && ! touch /nido/host-cgroup/x 2>/dev/null' && ok "it reads the runtime's cgroup tree at /nido/host-cgroup, read-only" || bad "a Job's /nido/host-cgroup is not read-only readable"
[ -n "$(docker inspect -f '{{index .Config.Labels "nido.token-sha"}}' $job)" ] && ok "it carries a token of its own (by its hash label)" || bad "no token label on $job"
r=$(docker exec $job sh -c 'echo $NIDO_JOB_TOKEN' | wc -c | tr -d ' ')
[ "$r" = 65 ] && ok "its token by value in its environment, never its argv" || bad "token length $r"
docker inspect -f '{{json .Config.Cmd}} {{json .Args}}' $job | grep -q "NIDO_JOB_TOKEN=" && bad "the token is in an argv" || ok "no token value in the container's argv"
sleep 20
since=$(date -u +%Y-%m-%dT%H:%M:%SZ)
docker restart -t 10 $P-core >/dev/null
wait_serving "$since" && ok "core restarted and serving again"
[ "$(docker ps -q --filter label=nido.clutch=$C --filter label=nido.enclosure | wc -l | tr -d ' ')" -ge 2 ] && ok "both Job containers outlived the core's restart" || bad "a Job container did not outlive the restart"
echo "  waiting for the adopted Job (150s) ..."
i=0; until probe $P-core check adopt 2>/dev/null | grep -q ":status :completed"; do i=$((i+1)); [ $i -gt 90 ] && break; sleep 5; done
chk=$(probe $P-core check adopt); echo "  | $chk"
case "$chk" in *":status :completed"*":exit {:code 0}"*) ok "the new core took the Job back and recorded its real exit";; *) bad "adopted Job: $chk";; esac
grep -q ":exit" /tmp/$P-adopt.out 2>/dev/null && bad "its opener outlived the restart: $(cat /tmp/$P-adopt.out)" || ok "its opener died with the old core; the new core recorded it"
aid=$(echo "$chk" | sed -n 's/.*:enclosure "\([^"]*\)".*/\1/p')
i=0; while [ -n "$aid" ] && [ -n "$(docker ps -aq --filter name=^/$aid\$)" ]; do i=$((i+1)); [ $i -gt 30 ] && break; sleep 2; done
[ -n "$aid" ] && [ -z "$(docker ps -aq --filter name=^/$aid\$)" ] && ok "its container was removed once its outcome was recorded" || bad "container $aid left"

step "a container of the clutch that mounts no control socket is answered nothing without its token"
asker() { docker run --rm --name $P-asker $(run_args) $REL bb --config /opt/nido/src/bb.edn -e "$1" 2>&1 | grep -v "nido launcher" | tail -1; }
r=$(asker "(require '[nido.core.client :as c]) (prn (c/runtime! :run {:id \"nido-ctr-0123456789abcdef\" :argv [\"true\"]}))")
case "$r" in *":refused"*"token"*) ok "a token-less start refused: $r";; *) bad "token-less start: $r";; esac
r=$(docker run --rm --name $P-asker $(run_args) -e NIDO_JOB_TOKEN=forged $REL bb --config /opt/nido/src/bb.edn -e "(require '[nido.core.client :as c]) (prn (c/runtime! :end! \"$(docker ps -q --filter label=nido.clutch=$C --filter label=nido.enclosure | head -1)\"))" 2>&1 | grep -v launcher | tail -1)
case "$r" in *":refused"*"only for a container its token names"*) ok "a forged token refused";; *) bad "forged token: $r";; esac
r=$(asker "(require '[nido.core.client :as c]) (prn (c/runtime! :upgrade {:id \"x\" :dir \"/\"}))")
case "$r" in *":refused"*"only for a container its token names"*|*":refused"*"control socket alone"*) ok "an upgrade asked on the core's socket refused";; *) bad "upgrade on core.sock: $r";; esac
r=$(docker exec $P-cli bb --config /opt/nido/src/bb.edn -e "(require '[nido.core.client :as c]) (prn (c/runtime! :upgrade {:id \"../x\" :dir \"/\"}))" 2>&1 | grep -v launcher | tail -1)
case "$r" in *":refused"*"plain name"*) ok "on the control socket, an upgrade with a path for an id refused";; *) bad "upgrade id on ctl: $r";; esac

step "a removal asked on the control socket holds back a start a Job asks for, before it and under way"
# the long Job is the asker with a token of its own; the cli asks on the control socket
lj=$(docker ps --filter label=nido.clutch=$C --filter label=nido.enclosure --format '{{.Names}}' | head -1)
rt_in() { docker exec $1 bb --config /opt/nido/src/bb.edn -e "(require '[nido.core.client :as c]) (prn (c/runtime! $2))" 2>&1 | grep -v "nido launcher" | tail -1; }
none_of() { [ -z "$(docker ps -aq --filter name=^/$1\$)" ]; }
if [ -z "$lj" ]; then bad "NOT REACHED: no Job runs that could ask"; else
  L=nido-ctr-$(od -An -tx1 -N8 /dev/urandom | tr -d ' \n')
  r=$(rt_in $P-cli ":remove! \"$L\"")
  case "$r" in *":removed true"*) ok "the cli's removal of a container not made yet: $r";; *) bad "removal before the start: $r";; esac
  r=$(rt_in $lj ":run {:id \"$L\" :argv [\"sleep\" \"60\"]}")
  case "$r" in *":refused"*"given up before it was made"*) none_of $L && ok "the Job's start of it is refused, and none is made" || bad "refused, yet $L is there";; *) bad "the Job's start after it: $r";; esac
  held=0
  for n in 1 2 3; do
    L=nido-ctr-$(od -An -tx1 -N8 /dev/urandom | tr -d ' \n')
    rt_in $lj ":run {:id \"$L\" :argv [\"sleep\" \"60\"]}" > /tmp/$P-late.out & lp=$!
    r=$(rt_in $P-cli ":remove! \"$L\""); wait $lp || true
    echo "  | both at once: removal $r; start $(cat /tmp/$P-late.out)"
    # whichever came first: once the removal is answered as made, nothing of it is there or comes
    case "$r" in *":removed true"*) sleep 5; none_of $L && held=$((held+1)) || { held=-9; bad "$L is there after its removal was answered: $(docker inspect -f '{{.State.Status}}' $L 2>&1)"; };; esac
    none_of $L || docker rm -f $L >/dev/null 2>&1 || true
  done
  [ $held -ge 1 ] && ok "asked at once with the start, $held of 3 removals answered as made and nothing came after" || bad "no removal asked at once with its start held"
  # a Job's own removal holds back no one else's start
  L=nido-ctr-$(od -An -tx1 -N8 /dev/urandom | tr -d ' \n')
  r1=$(rt_in $lj ":remove! \"$L\""); r2=$(rt_in $P-cli ":run {:id \"$L\" :argv [\"sleep\" \"60\"]}")
  case "$r1 / $r2" in *":removed true"*" / "*":exit 0"*) none_of $L && bad "said started, but $L is not there" || ok "a removal the Job asked holds back no start of the cli's";; *) bad "the Job's removal, then the cli's start: $r1 / $r2";; esac
  r=$(rt_in $P-cli ":remove! \"$L\""); none_of $L && ok "which the cli's own removal takes away, though it runs" || { docker rm -f $L >/dev/null 2>&1 || true; bad "its removal: $r"; }
fi

step "a capped Job's JVM takes three quarters of its cap, silently"
out=$(probe $P-cli heap 2>&1 || true)
echo "$out" | sed 's/^/  | /'
case "$out" in *"heap-mb="*"stderr-bytes=0"*) ok "heap and a silent stderr: $(echo "$out" | grep -o 'heap-mb=[0-9]*')";; *) bad "heap probe: $out";; esac

step "the gate refuses what a Job's container may not have"
gp() { docker run --rm --name $P-gate-probe --network $P-api --label nido.clutch=$C -e DOCKER_HOST=$GATE $TC "$@" 2>&1 || true; }
r=$(gp docker run --rm --privileged --label nido.clutch=$C $TC true)
case "$r" in *"nido gate: privileged containers are refused"*) ok "privileged refused";; *) bad "privileged: $r";; esac
r=$(gp docker run --rm --label nido.clutch=$C -v /etc:/host-etc $TC true)
case "$r" in *"nido gate: a bind mount of /etc is outside the allowed paths"*) ok "bind outside the allowlist refused";; *) bad "bind: $r";; esac
r=$(gp docker run --rm --label nido.clutch=$C -v /sys/fs/cgroup:/c $TC true)
case "$r" in *"nido gate: a bind mount of /sys/fs/cgroup is passed read-only only"*) ok "a writable bind of the runtime's cgroup tree refused";; *) bad "writable cgroup bind: $r";; esac
r=$(gp docker run --rm --label nido.clutch=$C --mount type=bind,src=/sys/fs/cgroup,dst=/c $TC true)
case "$r" in *"is passed read-only only"*) ok "and as a --mount";; *) bad "writable cgroup --mount: $r";; esac
r=$(gp docker run --rm --label nido.clutch=$C -v /sys/fs/cgroup:/c:ro $TC sh -c 'test -r /c/cgroup.controllers && echo ro-ok')
case "$r" in *ro-ok*) ok "a read-only bind of it runs";; *) bad "read-only cgroup bind: $r";; esac
r=$(gp docker run --rm -v /var/run/docker.sock:/s $TC true)
case "$r" in *"nido gate:"*"nido.clutch=$C"*) ok "unlabelled create refused";; *) bad "unlabelled: $r";; esac
r=$(gp docker inspect $P-gate)
case "$r" in *"is not one the gate acts on"*) ok "a container not the clutch's is not acted on";; *) bad "inspect: $r";; esac
r=$(gp docker run --rm --label nido.clutch=$C -v /nido/machine:/h:ro $TC sh -c 'echo allowed')
case "$r" in *allowed*) ok "a labelled create inside the allowlist runs";; *) bad "allowed create: $r";; esac
r=$(gp docker volume create -o type=none -o o=bind -o device=/ $P-evil)
case "$r" in *"nido gate: a volume's driver options are refused"*) ok "a volume bound to the host's root refused";; *) bad "volume opts: $r"; docker volume rm -f $P-evil >/dev/null 2>&1;; esac
r=$(gp docker run --rm --label nido.clutch=$C -v nido-other-secrets:/s $TC true)
case "$r" in *"is not one of the clutch's"*) ok "a foreign named volume refused";; *) bad "foreign volume: $r";; esac
r=$(gp docker run --rm --label nido.clutch=$C --mount 'type=volume,dst=/x,volume-driver=local,"volume-opt=type=none","volume-opt=o=bind","volume-opt=device=/"' $TC true)
case "$r" in *"driver configuration is refused"*) ok "a volume mount's driver config refused";; *) bad "mount driver config: $r";; esac
docker run -d --name $P-target --label nido.clutch=$C $TC sleep 300 >/dev/null
r=$(gp docker exec -u 0 $P-target id); case "$r" in *"nido gate: "*"an exec names its user as <uid> or <uid>:<gid>, neither of them root's, not \"0\""*) ok "a root exec refused, for the user it named";; *) bad "root exec: $r";; esac
r=$(gp docker exec --privileged $P-target id); case "$r" in *"a privileged exec is refused"*) ok "a privileged exec refused";; *) bad "privileged exec: $r";; esac
# the chat reaper's exec: its script, as the core runs it into a session's container (decision 13)
r=$(gp docker exec $P-target sh -c 'for d in /proc/[0-9]*; do tr "\000" "\n" < "$d/environ" 2>/dev/null | grep -qx NIDO_ENCLOSURE=x && echo "${d#/proc/}"; done; echo reaper-ok; exit 0')
case "$r" in *reaper-ok*) ok "the chat reaper's exec passes";; *) bad "reaper exec: $r";; esac
docker network create nido-build-x-other >/dev/null
r=$(gp docker network connect nido-build-x-other $P-target); case "$r" in *"not one the gate connects to"*) ok "a connect to another network refused";; *) bad "connect: $r";; esac
docker rm -f $P-target >/dev/null; docker network rm nido-build-x-other >/dev/null
r=$(docker run --rm --name $P-gate-probe --network $P-api --label nido.clutch=$C $TC python3 -c "
import socket
s=socket.create_connection(('$P-gate',2375))
s.sendall(b'GET /_ping HTTP/1.1\r\nHost: d\r\nUpgrade: tcp\r\nConnection: Upgrade\r\n\r\nPOST /containers/create?name=$P-smuggled HTTP/1.1\r\nHost: d\r\nContent-Type: application/json\r\nContent-Length: 30\r\n\r\n{\"Image\":\"$TC\"}')
import time; time.sleep(2); print(s.recv(4096)[:12])" 2>&1)
sleep 1
if [ -n "$(docker ps -aq --filter name=^/$P-smuggled\$)" ]; then bad "smuggled create reached the runtime"; docker rm -f $P-smuggled >/dev/null
else case "$r" in *HTTP/1.1*) ok "a create smuggled behind an Upgrade never reached the runtime";; *) bad "the gate answered nothing to it: $r";; esac; fi
# a BuildKit build on the host's network rides the gate's /grpc stream, which it cannot read: only
# the runtime's builder entitlements (daemon.json "builder": {"entitlements": {"network-host": false, "security-insecure": false, "device": false}}) refuse it
r=$(printf 'FROM %s\nRUN ls /sys/class/net\n' $TC | docker run --rm -i --name $P-gate-probe --network $P-api --label nido.clutch=$C -e DOCKER_HOST=$GATE $TC \
    docker build --no-cache --progress=plain --network host -t $P-hostnet - 2>&1 || true)
docker image rm $P-hostnet >/dev/null 2>&1 || true
# refused only in the builder's own words for that entitlement: a build that failed otherwise shows nothing
case "$r" in *"br-"*|*docker0*) pending "a build on the host's network still gets it — pending daemon setting: daemon.json {\"builder\": {\"entitlements\": {\"network-host\": false, \"security-insecure\": false, \"device\": false}}}";;
             *network.host*"not allowed"*|*network.host*entitlement*|*entitlement*network.host*) ok "a build on the host's network got none of it";;
             *) bad "a build on the host's network was not refused by the builder: $(echo "$r" | tail -3 | tr '\n' ' ' | cut -c1-400)";; esac

step "both gates against every bypass review round 2 named (dev/runtime/verify-gate.sh, clutch $C-gt)"
if REL=$REL C=$C-gt sh dev/runtime/verify-gate.sh > /tmp/$P-gates.out 2>&1; then
  ok "$(tail -1 /tmp/$P-gates.out)"
else bad "$(grep -E 'FAIL' /tmp/$P-gates.out | tr '\n' ';') $(tail -1 /tmp/$P-gates.out)"; fi
grep -E "^ *PENDING" /tmp/$P-gates.out | sed 's/^ *PENDING  //' > /tmp/$P-gates.pend || true
while read -r l; do pending "$l"; done < /tmp/$P-gates.pend; rm -f /tmp/$P-gates.pend

step "the image build, through the gate (bb nido:runtime:image:build): the toolchain by its pinned digests, the release FROM its id"
# only the clutch's core and its upgrader build a release image through its gate (read off the API
# network the request comes from): an upgrader-named container on it, as the core starts one
t0=$(date +%s)
if docker run --rm --name $P-upgrade --label nido.clutch=$C --label nido.role=upgrade \
     $(run_args | sed "s/--network $NET /--network $P-api /") $(priv_args) \
     $REL bb --config /opt/nido/src/bb.edn nido:runtime:image:build :commit $C > /tmp/$P-build.out 2>&1; then
  ok "$(grep '^built' /tmp/$P-build.out | tr '\n' ' ')in $(( $(date +%s) - t0 ))s"
else bad "image build: $(grep -v '^#' /tmp/$P-build.out | tail -5)"; fi
BUILTBASE=$(sed -n 's/^built nido-runtime:[0-9a-f]* as \(sha256:[0-9a-f]*\)$/\1/p' /tmp/$P-build.out | tail -1)
# asked from the release image, which holds the source it names as its context (the toolchain does not)
r=$(TC=$REL; gp env DOCKER_BUILDKIT=0 docker build -q -f /opt/nido/src/resources/runtime/release.Dockerfile --build-arg BASE=$BUILTBASE -t nido:$C-cli /opt/nido/src | tail -2)
docker image inspect nido:$C-cli >/dev/null 2>&1 && { bad "a caller that is neither the core nor the upgrader built a release: $r"; docker image rm nido:$C-cli >/dev/null 2>&1; } \
  || case "$r" in *"nido gate"*) ok "a caller that is neither the core nor the upgrader builds no release through the gate";; *) bad "no release was built, but the gate did not say so: $r";; esac

step "the Job past 11 minutes"
echo "  waiting for it ..."
i=0; until grep -q ":exit\|:not-started\|:timed-out" /tmp/$P-long.out 2>/dev/null; do i=$((i+1)); [ $i -gt 200 ] && break; sleep 5; done
long=$(cat /tmp/$P-long.out); echo "  | $long"
case "$long" in *":exit 0"*"slept-through 670"*) ok "recorded with its real exit after $(echo "$long" | sed -n 's/.*:elapsed-s \([0-9]*\).*/\1/p')s";; *) bad "long Job: $long";; esac
chk=$(probe $P-core check long); echo "  | $chk"
case "$chk" in *":status :completed"*) ok "the core holds it completed";; *) bad "long Job in the core: $chk";; esac

step "nothing left behind"
cleanup; trap - EXIT
# this clutch's own: another nido-build- clutch may be running beside it
left=$(docker ps -aq --filter name=^/$P- | wc -l | tr -d ' ')
[ "$left" = 0 ] && ok "no $P- container left" || bad "$left $P- containers left"
[ -z "$(docker volume ls -q --filter name=^$P-)" ] && ok "no $P- volume left" || bad "volumes left: $(docker volume ls -q --filter name=^$P- | tr '\n' ' ')"
left=""; for id in ${RELIDS:-}; do docker image inspect $id >/dev/null 2>&1 && left="$left $id"; done
[ -n "${RELIDS:-}" ] && [ -z "$left" ] && ok "neither release left, nor its anchor" || bad "releases left:$left, of those looked for:${RELIDS:-}"
rm -f /tmp/$P-*.out
echo; echo "$(uname -n) $(uname -m): $pass passed, $fail failed, $pend pending"
[ "$fail" = 0 ]
}
