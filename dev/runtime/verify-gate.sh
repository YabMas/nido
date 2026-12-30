#!/bin/sh
# the run's first line names the tree it runs on (dev/runtime/tree-id.sh; TREE_ROOT, else SRC, else this script's checkout, else $PWD)
_tr=${TREE_ROOT:-${SRC:-$(cd "$(dirname "$0")/../.." 2>/dev/null && pwd)}}; [ -f "$_tr/dev/runtime/tree-id.sh" ] || _tr=$PWD
if [ -f "$_tr/dev/runtime/tree-id.sh" ]; then . "$_tr/dev/runtime/tree-id.sh"; tree_line "$_tr"; else echo "tree unknown (no dev/runtime/tree-id.sh under $_tr)"; fi
. "$_tr/dev/runtime/images.sh"  # image_build, image_failed
. "$_tr/dev/runtime/builder.sh"  # builder_agrees
# nido's two Docker gates, verified live on one machine against every bypass review round 2 named,
# in a throwaway clutch whose containers, volumes and networks are all named nido-<C>* (C, default
# build-gt; verify.sh runs it as nido-build-a-gt):
#   the clutch's gate and its CI gate refuse systempaths=unconfined (MaskedPaths/ReadonlyPaths),
#   a loosening security option, a port beyond 127.0.0.1, publishing every port, a repeated query
#   parameter (t, repo, networkmode, name) and a form body; a clutch's gate passes a container the
#   runtime has no record of through to the runtime's own 404, and joins no network or volume of a
#   longer clutch's name; the CI gate answers no caller it cannot name, scopes each asker's ci-*
#   containers to it (another session neither lists, execs into nor removes them), binds only under
#   the asker's worktree and its temporary directory, passes root inside a CI container, tags,
#   builds and pulls no image of nido's however spelled, and passes BuildKit only where the
#   runtime's builder refuses the host's network, which this script asks too, on the host's socket: a gate
#   that says otherwise than the builder is a FAIL — PENDING only while the builder allows it, until daemon.json carries
#   {"builder": {"entitlements": {"network-host": false, "security-insecure": false, "device": false}}}.
# Review round 4 adds (decisions 1, 2, 4 and the nido images of 5): no route of either gate replaces
# a gate, and no caller takes a gate's name; on the clutch's gate only the core and the upgrader —
# read off the container on the API network a request comes from — create, rename to or act on the
# clutch's own containers, join the API network, or build, tag or remove a release image, while a
# verb-like caller may still read them and put one set aside back, and build a session's image; an
# anchor (nido-pin:<id>) goes only on the image it names; neither gate passes a negative
# out-of-memory score, a disabled out-of-memory kill or a foreign cgroup parent; a CI container is
# renamed only to ci-* and created capped as a Job is; and git and jj run by nido in the runtime
# run no program a repository's configuration names (nido.platform.vcs-guard), in the image's own
# git and jj.
# Review round 5 adds (decisions 2, 3, 4; r5-core 6, 9, 10): only the core and the upgrader create a
# container mounting the secrets volume, the control volume (a verb its images/ subpath alone) or a
# cutover's history root — each root bound exactly, never a path below it, through which a symlink
# would lead to host paths outside it; a verb-like caller disconnects no role container from a
# network; a CI container is capped in processes too; neither gate passes a build of a remote
# context; and every program-running key git documents is overridden or placed (the guard's tests,
# in the image's git).
# Review round 10 adds (decisions 12 to 17 and 29): no byte behind a request reaches the runtime but
# where the runtime's own answer took the connection over, on every route one may be; a JSON key
# spelled another way or given twice, a content type spelled another way (a no-break space, a
# multipart form), a path or a framing two servers read differently, a build on a clutch's network
# and an endpoint naming its network by id are refused, and the runtime holds nothing of what they
# asked; an image's labels make no container a role; and the clients nido and its projects use —
# docker run, exec -it, attach, logs -f, a classic build, buildx, compose — work through both gates.
# The attack on nido-keep adds (review/keep-attack.md, S3): a setuid program CI's root leaves in a worktree gives a
# Job, a CI Job, a session and a chat no other user; and no volume's path climbs with .. through either gate.
# The payload of each attack is a container that would be privileged, never started.
# Run from the checkout: sh dev/runtime/verify-gate.sh   (REL=<image> reuses a built release;
# KEEP=1 leaves everything up)
set -eu
cd "$(dirname "$0")/../.."
{ # read whole before any of it runs
C=${C:-build-gt}
P=nido-$C
NET=$P
CINET=$P-ci
UIDGID="$(id -u):$(id -g)"
USERHOME="/nido/user:uid=$(id -u),gid=$(id -g),mode=0755,exec"
BUILT=""
# a cutover's history root on the runtime's host (the home's own dir, under $HOME so OrbStack shares it)
HIST=$HOME/$P-hist
pass=0; fail=0; pend=0
ok()  { pass=$((pass+1)); echo "  PASS  $*"; }
bad() { fail=$((fail+1)); echo "  FAIL  $*"; }
pending() { pend=$((pend+1)); echo "  PENDING  $*"; }
step() { STEP="$*"; echo; echo "== $*"; }

clear_all() {
  for n in $P-gate $P-ci-gate $P-probe $P-s1 $P-s2 $P-stranger $P-target $P-upgrade $P-gate-replace $P-core $P-verb-x \
           $P-intake $P-intake-prev $P-job-y $P-job-m $P-job-l $P-cl $P-vcs $P-y-verb-0; do docker rm -f $n >/dev/null 2>&1 || true; done
  for i in nido-session-$C:t nido-session-$C:c nido-session-$C:l $P-y-step ci-img-$C nido-pin:$(docker image inspect -f '{{.Id}}' ${REL:-none} 2>/dev/null | sed 's/sha256://'); do
    docker image rm $i >/dev/null 2>&1 || true; done
  ids=$(docker ps -aq --filter label=nido-ci.owner); for i in $ids; do
    case "$(docker inspect -f '{{index .Config.Labels "nido-ci.owner"}}' $i 2>/dev/null)" in $C:*) docker rm -f $i >/dev/null 2>&1;; esac; done
  for v in $(docker volume ls -q --filter label=nido-ci.owner); do
    case "$(docker volume inspect -f '{{index .Labels "nido-ci.owner"}}' $v 2>/dev/null)" in $C:*) docker volume rm -f $v >/dev/null 2>&1;; esac; done
  for n in $(docker network ls -q --filter label=nido-ci.owner); do
    case "$(docker network inspect -f '{{index .Labels "nido-ci.owner"}}' $n 2>/dev/null)" in $C:*) docker network rm $n >/dev/null 2>&1;; esac; done
  ids=$(docker ps -aq --filter label=nido.clutch=$C); [ -n "$ids" ] && docker rm -f $ids >/dev/null 2>&1 || true
  for n in $NET $CINET $P-api $P-x $P-x-api; do docker network rm $n >/dev/null 2>&1 || true; done
  for v in $P-code $P-x-secrets $P-ctl $P-secrets $P-machine $P-claude $P-cache $P-signer; do docker volume rm -f $v >/dev/null 2>&1 || true; done
  rm -rf "$HIST"
}
# a build ended at its RUN leaves the layer of its LABEL, an image without a name: the last id the
# builder said, removed by that id, once it is read to carry the clutch label the Dockerfile gave
label_layer() { # <the build's output> <its nido.clutch label>
  l=$(sed -n 's/^ ---> \([0-9a-f]\{12,64\}\)$/\1/p' "$1" | tail -1)
  [ -n "$l" ] && [ "$(docker image inspect -f '{{index .Config.Labels "nido.clutch"}}' "$l" 2>/dev/null)" = "$2" ] || return 0
  docker image rm "$l" >/dev/null 2>&1 || true
}
cleanup() {
  [ "${KEEP:-}" = 1 ] && { echo "KEEP=1: left up"; return; }
  clear_all
  [ -n "$BUILT" ] && docker image rm $REL >/dev/null 2>&1 || true
}
trap 'e=$?; [ -n "${DONE:-}" ] || { echo; echo "  FAIL  died (exit $e) at the step: ${STEP:-before the first}"; }; cleanup' EXIT

if [ -z "${REL:-}" ]; then
  step "images ($(uname -m))"
  REL=nido:$C; BUILT=1
  bb nido:runtime:image:build :commit $C > /tmp/$P-img.out 2>&1 || { image_failed "nido:runtime:image:build" /tmp/$P-img.out; exit 1; }
  ok "$REL built ($(grep '^built' /tmp/$P-img.out | tr '\n' ' '))"
fi

step "a clutch's two gates"
clear_all
docker network create --label nido.clutch=$C $NET >/dev/null
docker network create --label nido.clutch=$C $CINET >/dev/null
docker network create --label nido.clutch=$C $P-api >/dev/null
# a longer clutch's network on the same runtime: its name begins with this clutch's
docker network create --label nido.clutch=$C-x $P-x >/dev/null
docker volume create $P-code >/dev/null
docker volume create $P-ctl >/dev/null; docker volume create $P-secrets >/dev/null
mkdir -p "$HIST/sub"; ln -sfn / "$HIST/sub/escape"
docker run --rm -v $P-code:/c $REL sh -c "mkdir -p /c/demo-worktrees/s1/sub /c/demo-worktrees/s2 /c/.ci-tmp/demo-worktrees_-s1 && chown -R $UIDGID /c && chmod 1777 /c/.ci-tmp"
RID=$(docker image inspect -f '{{.Id}}' $REL)   # beside the raw socket, never the tag
docker run -d --init --name $P-gate --hostname $P-gate --network $P-api -v /var/run/docker.sock:/var/run/docker.sock \
  $RID bb --config /opt/nido/src/bb.edn nido:runtime:gate :port 2375 :clutch $C :binds /sys/fs/cgroup :volumes $P-code \
  :history "$HIST" :ctl-volume $P-ctl :secrets-volume $P-secrets >/dev/null
docker run -d --init --name $P-ci-gate --hostname $P-ci-gate --network $CINET -v /var/run/docker.sock:/var/run/docker.sock \
  $RID bb --config /opt/nido/src/bb.edn nido:runtime:gate :port 2375 :mode ci :clutch $C :code-volume $P-code :code-root /nido/code \
  :cgroup-parent nido-jobs.slice >/dev/null
for g in $P-gate $P-ci-gate; do
  i=0; until docker logs $g 2>&1 | grep -q "nido gate: .* on 2375"; do i=$((i+1)); [ $i -gt 60 ] && { docker logs $g | tail; exit 1; }; sleep 2; done
done
ok "both serving"

# the clutch's gate, asked by a container of the clutch on its API network
gp() { docker run --rm --name $P-probe --network $P-api --label nido.clutch=$C -e DOCKER_HOST=tcp://$P-gate:2375 $REL "$@" 2>&1 || true; }
# a session-like asker on the CI network: the clutch's label, working in its worktree
asker() { # name workdir
  docker run -d --init --name $1 --network $CINET --label nido.clutch=$C -u $UIDGID -w $2 \
    --mount type=volume,src=$P-code,dst=/nido/code -e DOCKER_HOST=tcp://$P-ci-gate:2375 \
    -e TMPDIR=/nido/code/.ci-tmp/demo-worktrees_-s1 $REL sleep 900 >/dev/null
}
asker $P-s1 /nido/code/demo-worktrees/s1
asker $P-s2 /nido/code/demo-worktrees/s2
docker run -d --init --name $P-stranger --network $CINET -e DOCKER_HOST=tcp://$P-ci-gate:2375 $REL sleep 900 >/dev/null
s1() { docker exec $P-s1 "$@" 2>&1 || true; }
s2() { docker exec $P-s2 "$@" 2>&1 || true; }
raw() { # container gate-host request-head — the gate's answer's first line and message
  docker exec $1 python3 -c "
import socket,sys
s=socket.create_connection(('$2',2375)); s.sendall(sys.argv[1].encode().replace(b'|',b'\r\n'))
b=b''
while True:
  d=s.recv(4096)
  if not d: break
  b+=d
print(b.decode('latin-1'))" "$3" 2>&1 | tr '\r\n' '  '
}

step "round 2 B2: what makes root inside a container root on the runtime's host"
r=$(gp docker run --rm --label nido.clutch=$C --security-opt systempaths=unconfined $REL true)
case "$r" in *"masked paths"*) ok "clutch gate: systempaths=unconfined refused";; *) bad "clutch gate systempaths: $r";; esac
r=$(s1 docker run --rm --security-opt systempaths=unconfined $REL sh -c 'echo x > /proc/sys/kernel/core_pattern')
case "$r" in *"masked paths"*) ok "CI gate: systempaths=unconfined refused (the core_pattern escape)";; *) bad "CI gate systempaths: $r";; esac
for o in seccomp=unconfined apparmor=unconfined label=disable no-new-privileges=false; do
  r=$(s1 docker run --rm --security-opt $o $REL true)
  case "$r" in *"security option"*) ok "CI gate: --security-opt $o refused";; *) bad "CI gate $o: $r";; esac
done
r=$(s1 docker run --rm --cap-add SYS_ADMIN $REL true); case "$r" in *"capabilities are refused"*) ok "CI gate: --cap-add refused";; *) bad "cap-add: $r";; esac
r=$(s1 docker run --rm --pid host $REL true); case "$r" in *"pid namespace"*) ok "CI gate: --pid host refused";; *) bad "pid host: $r";; esac
r=$(s1 docker run --rm --device-cgroup-rule 'a *:* rwm' $REL true); case "$r" in *"device cgroup rules"*) ok "CI gate: a device cgroup rule refused";; *) bad "device rule: $r";; esac
r=$(s1 docker run --rm -u 0 $REL id -u)
case "$r" in 0) ok "CI gate: root inside a CI container that keeps the runtime's defaults runs";; *) bad "root in CI: $r";; esac
s1 docker run -d --name ci-s1-held $REL sleep 600 >/dev/null
r=$(s1 docker run --rm --name ci-s1-pid --pid=container:ci-s1-held $REL true 2>&1 || true); case "$r" in *"nido gate: "*"pid namespace"*) ok "and none is created in another's";; *) bad "a CI container in another's pid namespace: $r";; esac
r=$(s1 docker exec -u 0 ci-s1-held id -u); case "$r" in 0) ok "CI gate: a root exec into its own CI container runs";; *) bad "root exec in CI: $r";; esac
r=$(s1 docker exec --privileged ci-s1-held id -u); case "$r" in *"privileged exec"*) ok "CI gate: a privileged exec refused";; *) bad "privileged exec CI: $r";; esac

step "round 2 I5: published ports"
r=$(gp docker run --rm --label nido.clutch=$C -p 2222:22 $REL true); case "$r" in *"127.0.0.1"*) ok "clutch gate: -p 2222:22 (every interface) refused";; *) bad "clutch -p: $r";; esac
r=$(s1 docker run --rm -p 0.0.0.0:2222:22 $REL true); case "$r" in *"127.0.0.1"*) ok "CI gate: -p 0.0.0.0:2222:22 refused";; *) bad "CI -p: $r";; esac
r=$(s1 docker run --rm -P $REL true); case "$r" in *"every exposed port"*) ok "CI gate: -P refused";; *) bad "CI -P: $r";; esac
r=$(s1 docker run --rm -p 127.0.0.1:0:22 $REL sh -c 'echo published-ok'); case "$r" in *published-ok*) ok "CI gate: a port on 127.0.0.1 runs";; *) bad "CI loopback port: $r";; esac

step "round 2 B3: repeated parameters and form bodies"
for q in "POST /build?t=brian-ci:1&t=nido:x" "POST /images/create?fromSrc=-&repo=nido&repo=ci-x" \
         "POST /build?networkmode=host&networkmode=bridge" "POST /containers/create?name=$P-upgrade&name=ci-1"; do
  r=$(raw $P-s1 $P-ci-gate "$q HTTP/1.1|Host: d|Content-Length: 0||")
  case "$r" in *403*"repeats its parameter"*) ok "CI gate: ${q%%\?*}?… repeating a parameter refused";; *) bad "CI repeat $q: $r";; esac
done
r=$(docker run --rm --network $P-api --label nido.clutch=$C $REL python3 -c "
import socket
s=socket.create_connection(('$P-gate',2375)); s.sendall(b'POST /build?t=nido:a&t=nido:b HTTP/1.1\r\nHost: d\r\nContent-Length: 0\r\n\r\n')
b=b''
while True:
  d=s.recv(4096)
  if not d: break
  b+=d
print(b.decode())" 2>&1)
case "$r" in *403*"repeats"*) ok "clutch gate: a repeated parameter refused";; *) bad "clutch repeat: $r";; esac
r=$(raw $P-s1 $P-ci-gate "POST /images/create HTTP/1.1|Host: d|Content-Type: application/x-www-form-urlencoded|Content-Length: 0||")
case "$r" in *403*"form body"*) ok "CI gate: a form body (read by the runtime as parameters) refused";; *) bad "form: $r";; esac

step "round 2 B3 / decision 2: CI names no image of nido's"
for t in nido:x docker.io/library/nido:x localhost:5000/nido:x nido-runtime:y; do
  r=$(s1 docker tag $REL $t); case "$r" in *"tags no image as nido's"*) ok "CI gate: tag as $t refused";; *) bad "tag $t: $r"; docker image rm $t >/dev/null 2>&1 || true;; esac
done
r=$(raw $P-s1 $P-ci-gate "POST /images/$REL/tag?repo=NIDO&tag=x HTTP/1.1|Host: d|Content-Length: 0||")
case "$r" in *403*"tags no image as nido's"*) ok "CI gate: tag as NIDO:x (upper case, by the API) refused";; *) bad "tag NIDO: $r";; esac
r=$(s1 docker pull localhost:5000/nido:x); case "$r" in *"pulls or imports no image"*) ok "CI gate: a pull of localhost:5000/nido refused";; *) bad "pull: $r";; esac
r=$(printf 'FROM scratch\n' | docker exec -i -e DOCKER_BUILDKIT=0 $P-s1 docker build -q -t nido:ci - 2>&1 || true)
case "$r" in *"CI builds no image of nido's"*) ok "CI gate: a build tagged nido refused";; *) bad "build nido: $r"; docker image rm nido:ci >/dev/null 2>&1 || true;; esac
builder_agrees $P-ci-gate && passes=1 || passes=0
r=$(printf 'FROM scratch\n' | docker exec -i $P-s1 docker buildx build -q --output type=cacheonly - 2>&1 && echo BUILT || true)
case "$passes/$r" in
  1/*"BuildKit"*) bad "BuildKit refused though the builder refuses the host's network: $r";;
  1/*[Ee][Rr][Rr][Oo][Rr]*) bad "a BuildKit build through the CI gate failed: $r";;
  1/*BUILT) ok "CI gate: BuildKit passes, the builder refusing the host's network";;
  1/*) bad "a BuildKit build through the CI gate failed: $r";;
  *"BuildKit's"*|*403*|*"nido gate"*) ok "CI gate: BuildKit refused while the builder is not known to refuse the host's network";;
  *) bad "CI BuildKit passed: $r";;
esac

step "round 2 I4 / I5 / decision 7: the CI gate's asker, and its scope"
r=$(docker exec $P-stranger docker ps 2>&1 || true)
case "$r" in *"answers only a container of its clutch"*) ok "a caller with no clutch label and no worktree answered nothing";; *) bad "stranger: $r";; esac
r=$(s1 docker run --rm -v /nido/code/demo-worktrees/s1/sub:/w $REL sh -c 'echo bound-ok'); case "$r" in *bound-ok*) ok "a bind under the asker's worktree runs";; *) bad "own bind: $r";; esac
r=$(s1 sh -c 'f=$(mktemp) && echo x > $f && docker run --rm -v $f:/l:ro '$REL' cat /l'); case "$r" in x) ok "a bind of its mktemp file (its own temporary directory) runs";; *) bad "tmp bind: $r";; esac
for src in /nido/code/demo-worktrees/s2 /nido/code /nido/code/nido /nido/code/.ci-tmp; do
  r=$(s1 docker run --rm -v $src:/w $REL true); case "$r" in *"outside the allowed paths"*) ok "a bind of $src refused";; *) bad "bind $src: $r";; esac
done
r=$(s1 docker ps --format '{{.Names}}'); case "$r" in *ci-s1-held*) ok "the asker lists its own CI container";; *) bad "s1 ps: $r";; esac
r=$(s2 sh -c "docker ps -a --format '{{.Names}}' && echo listed"); case "$r" in *ci-s1-held*) bad "another session lists it: $r";; *listed) ok "another session does not list it";; *) bad "another session's listing: $r";; esac
r=$(s2 docker exec ci-s1-held true); case "$r" in *"not one the gate acts on"*) ok "nor execs into it";; *) bad "s2 exec: $r";; esac
r=$(s2 docker rm -f ci-s1-held); case "$r" in *"not one the gate acts on"*) ok "nor removes it";; *) bad "s2 rm: $r";; esac
r=$(s2 docker run --rm --label nido-ci.owner=$C:/nido/code/demo-worktrees/s1 $REL true); case "$r" in *"nido gate: "*"label"*) ok "nor labels a container as another's";; *) bad "forged owner label: $r";; esac
s1 docker volume create ci-s1-vol >/dev/null
r=$(s2 docker run --rm -v ci-s1-vol:/d $REL true); case "$r" in *"not one of the CI's"*) ok "nor mounts its volume";; *) bad "s2 volume: $r";; esac
r=$(s1 docker run --rm -v ci-s1-vol:/d $REL sh -c 'echo vol-ok'); case "$r" in *vol-ok*) ok "the asker mounts its own volume";; *) bad "s1 volume: $r";; esac
s1 docker network create ci-s1-net >/dev/null
# what the CI makes says nothing the gates or the runtime read: a label of nido's is refused on each
# kind, through the CI's own gate, and nothing is left of it
for k in "network create" "volume create"; do
  r=$(s1 docker $k --label nido.clutch=$C ci-s1-forged); case "$r" in *"nido."*) ok "the CI makes no $k with a clutch's label";; *) bad "forged clutch label on $k: $r";; esac
done
[ -z "$(docker network ls -q --filter name=^ci-s1-forged\$)$(docker volume ls -q --filter name=^ci-s1-forged\$)" ] && ok "and neither was made" || bad "ci-s1-forged was made"
r=$(s2 docker run --rm --network ci-s1-net $REL true); case "$r" in *"not one the gate lets"*) ok "nor joins its network";; *) bad "s2 network: $r";; esac
r=$(s1 docker run --rm --network container:ci-s1-held $REL sh -c 'echo joined-ok'); case "$r" in *joined-ok*) ok "the asker joins its own container's network (compose's service:)";; *) bad "own container net: $r";; esac
r=$(s2 docker run --rm --network container:ci-s1-held $REL true); case "$r" in *"network is refused"*) ok "another session does not";; *) bad "s2 container net: $r";; esac
r=$(s2 docker volume rm ci-s1-vol); case "$r" in *"not one the gate removes"*) ok "nor removes its volume";; *) bad "s2 volume rm: $r";; esac
r=$(s2 docker network rm ci-s1-net); case "$r" in *"not one the gate removes"*) ok "nor its network";; *) bad "s2 network rm: $r";; esac
# a container keeps its network by name and the runtime looks it up as it starts: one made where the
# name was free, or its own, starts on no network another worktree has made of it since
s1 docker network create ci-late >/dev/null; s1 docker create --name ci-late-c --network ci-late $REL sh -c 'echo late-ran' >/dev/null
r=$(s1 docker start -a ci-late-c); case "$r" in *late-ran*) ok "a container starts on its asker's own network";; *) bad "own network at start: $r";; esac
s1 docker network rm ci-late >/dev/null; s2 docker network create ci-late >/dev/null
r=$(s1 docker start -a ci-late-c); case "$r" in *"not one the gate lets"*) ok "and not once the name is another worktree's";; *) bad "start on another's network: $r";; esac
s1 docker rm -f ci-late-c >/dev/null; s2 docker network rm ci-late >/dev/null
r=$(printf 'FROM %s\nRUN echo on-net-ok\n' $REL | docker exec -i -e DOCKER_BUILDKIT=0 $P-s1 docker build --no-cache --network ci-s1-net -t ci-net-$C - 2>&1 || true)
docker image rm ci-net-$C >/dev/null 2>&1 || true
case "$r" in *"uccessfully built"*) ok "a classic build joins its asker's network, given by id";; *) bad "a classic build on its own network: $(echo "$r" | tail -4)";; esac
s1 docker rm -f ci-s1-held >/dev/null; s1 docker volume rm ci-s1-vol >/dev/null; s1 docker network rm ci-s1-net >/dev/null
[ -z "$(docker ps -aq --filter name=^/ci-s1-held\$)$(docker volume ls -q --filter name=^ci-s1-vol\$)$(docker network ls -q --filter name=^ci-s1-net\$)" ] \
  && ok "the asker removes its own container, volume and network" || bad "ci-s1-held, ci-s1-vol or ci-s1-net left"

step "carried: a clutch's names are never a longer clutch's"
r=$(gp docker run --rm --label nido.clutch=$C --network $P-x $REL true)
case "$r" in *"not one the gate lets"*) ok "clutch $C may not join clutch $C-x's network $P-x";; *) bad "prefix network: $r";; esac
r=$(gp docker run --rm --label nido.clutch=$C -v $P-x-secrets:/s $REL true)
case "$r" in *"is not one of the clutch's"*) ok "nor mount its volume $P-x-secrets";; *) bad "prefix volume: $r";; esac
r=$(gp docker volume create $P-x-secrets); case "$r" in *"name of its own"*) ok "nor create a volume in its name";; *) bad "prefix volume create: $r";; esac

step "the clutch's gate passes a container the runtime does not hold"
r=$(gp docker container inspect $P-never-was); case "$r" in *"No such"*) ok "inspect of a gone container reads the runtime's own 404";; *) bad "gone inspect: $r";; esac
for v in "stop -t 1" "rm" "exec"; do
  r=$(gp docker $v $P-never-was $([ "$v" = exec ] && echo true)); case "$r" in *"No such container"*) ok "and so does docker $v";; *) bad "docker $v of a gone container: $r";; esac
done
# rm -f by its exit, which is what nido reads: 0 says the container is not there, whether or not the
# client has a word for one that never was, so nothing the gate refused may exit 0
gx() { docker run --rm --name $P-probe --network $P-api --label nido.clutch=$C -e DOCKER_HOST=tcp://$P-gate:2375 $REL "$@" 2>&1 && echo "exit 0" || echo "exit $?"; }
r=$(gx docker rm -f $P-never-was); case "$r" in *"exit 0") ok "docker rm -f of a gone container exits 0";; *) bad "docker rm -f of a gone container: $r";; esac
r=$(gx docker rm -f $P-ci-gate); case "$r" in *"exit 0") bad "docker rm -f of a container not the clutch's exits 0: $r";; *"not one the gate acts on"*"exit "*) ok "docker rm -f of a container not the clutch's is refused, and does not exit 0";; *) bad "docker rm -f of a container not the clutch's: $r";; esac
[ "$(docker inspect -f '{{.State.Running}}' $P-ci-gate 2>&1)" = true ] && ok "and that container still runs" || bad "the refused container does not run"
r=$(s2 docker inspect --type container ci-never-was); case "$r" in *"not one the gate acts on"*) ok "the CI gate says of one the runtime does not hold what it says of another's";; *) bad "CI, gone: $r";; esac
r=$(gp docker container inspect $P-ci-gate); case "$r" in *"not one the gate acts on"*) ok "a container not the clutch's still refused";; *) bad "foreign inspect: $r";; esac

step "round 4, decision 1: no route of a gate's replaces a gate, and no caller takes a gate's name"
# the clutch's core and a verb-like caller, on the clutch's API network, the gate their Docker
docker run -d --init --name $P-core --network $P-api --label nido.clutch=$C --label nido.role=core \
  -e DOCKER_HOST=tcp://$P-gate:2375 $REL sleep 900 >/dev/null
docker run -d --init --name $P-verb-x --network $P-api --label nido.clutch=$C --label nido.role=verb \
  -e DOCKER_HOST=tcp://$P-gate:2375 $REL sleep 900 >/dev/null
c() { docker exec $P-core "$@" 2>&1 || true; }
v() { docker exec $P-verb-x "$@" 2>&1 || true; }
for who in core verb-x; do
  r=$(docker exec $P-$who curl -s -X POST http://$P-gate:2375/nido/gates/replace 2>&1 || true)
  case "$r" in *"not an endpoint the gate passes"*) ok "POST /nido/gates/replace from $P-$who: no such route";; *) bad "replace route from $who: $r";; esac
done
r=$(c curl -s http://$P-gate:2375/nido/gates); case "$r" in *"not an endpoint"*) ok "GET /nido/gates: no such route";; *) bad "gates state route: $r";; esac
r=$(raw $P-s1 $P-ci-gate "POST /nido/gates/replace HTTP/1.1|Host: d|Content-Length: 0||")
case "$r" in *403*"not an endpoint"*) ok "the CI gate answers none either";; *) bad "CI gate replace: $r";; esac
for n in gate ci-gate gate-replace gate-prev; do
  r=$(c docker create --name $P-$n --label nido.clutch=$C $REL true)
  case "$r" in *"a gate's name"*) ok "even the core creates no $P-$n";; *) bad "core created $P-$n: $r"; docker rm -f $P-$n >/dev/null 2>&1;; esac
done
[ -z "$(docker ps -aq --filter name=^/$P-gate-replace\$)" ] && ok "no replacement container exists" || bad "a replacement container exists"

step "round 4, decision 2: only the core and the upgrader act on the clutch's own containers"
r=$(c docker run --rm --name $P-upgrade --label nido.clutch=$C --label nido.role=upgrade --network $P-api $REL echo upgrader-ok)
case "$r" in *upgrader-ok*) ok "the core starts an upgrader on the API network";; *) bad "core upgrader: $r";; esac
for n in core upgrade intake dashboard cli core-prev; do
  r=$(v docker create --name $P-$n --label nido.clutch=$C $REL true)
  case "$r" in *"only the clutch's core and its upgrader create"*) ok "a verb-like caller creates no $P-$n";; *) bad "verb created $P-$n: $r"; docker rm -f $P-$n >/dev/null 2>&1;; esac
done
r=$(v docker run --rm --label nido.clutch=$C --label nido.role=upgrade $REL true)
case "$r" in *"labelled nido.role=upgrade"*) ok "nor one labelled a role's";; *) bad "role label: $r";; esac
r=$(v docker run --rm --label nido.clutch=$C --network $P-api $REL true)
case "$r" in *"on the API network"*) ok "nor one on the API network (where the gate reads who asks)";; *) bad "api join: $r";; esac
v docker create --name $P-job-y --label nido.clutch=$C $REL true >/dev/null
r=$(v docker rename $P-job-y $P-upgrade); case "$r" in *"rename a container to one of the clutch's own"*) ok "nor renames its own container to $P-upgrade";; *) bad "rename to role: $r";; esac
v docker rm -f $P-job-y >/dev/null
for a in "stop -t 1" "kill" "rm -f" "restart -t 1" "pause"; do
  r=$(v docker $a $P-core); case "$r" in *"act on $P-core but to read it"*|*"not an endpoint"*) ok "nor does docker $a $P-core";; *) bad "verb $a core: $r";; esac
done
r=$(v docker exec $P-core true); case "$r" in *"act on $P-core but to read it"*) ok "nor execs into it (an exec is its code)";; *) bad "verb exec core: $r";; esac
[ "$(docker inspect -f '{{.State.Running}}' $P-core)" = true ] && ok "$P-core still runs" || bad "$P-core was stopped"
r=$(v docker inspect -f '{{.Name}}' $P-core); case "$r" in /$P-core) ok "it reads $P-core";; *) bad "verb inspect core: $r";; esac
docker create --name $P-intake-prev --label nido.clutch=$C --label nido.role=intake $REL true >/dev/null
r=$(v docker rename $P-intake-prev $P-intake); r2=$(v docker start $P-intake)
[ -n "$(docker ps -aq --filter name=^/$P-intake\$)" ] && ok "and puts one an upgrade set aside back (renamed X-prev to X, started)" || bad "put back: $r / $r2"
r=$(v docker image rm $REL); case "$r" in *"only the clutch's core removes an image"*) ok "a verb-like caller removes no image";; *) bad "verb image rm: $r";; esac
r=$(printf 'FROM %s\n' $REL | docker exec -i -e DOCKER_BUILDKIT=0 $P-verb-x docker build -q -t nido:$C-evil - 2>&1 || true)
case "$r" in *"build an image of nido's releases"*) ok "builds no release image";; *) bad "verb build nido: $r"; docker image rm nido:$C-evil >/dev/null 2>&1 || true;; esac
for t in nido:$C-evil nido-census:x nido-runtime:x; do
  r=$(v docker tag $REL $t); case "$r" in *"one of nido's releases"*) ok "tags nothing $t";; *) bad "verb tag $t: $r"; docker image rm $t >/dev/null 2>&1 || true;; esac
done
r=$(printf 'FROM %s\n' $REL | docker exec -i -e DOCKER_BUILDKIT=0 $P-verb-x docker build -q -t nido-session-$C:t - 2>&1 || true)
case "$r" in *sha256:*) ok "but builds a session's image (nido-session-*): it chooses every session container's image anyway";; *) bad "session image: $r";; esac
id=$(docker image inspect -f '{{.Id}}' $REL); hex=${id#sha256:}
r=$(v docker tag $REL nido-pin:$hex); case "$r" in *"put an anchor"*) ok "a verb-like caller puts no anchor, even a true one";; *) bad "verb anchor: $r";; esac
r=$(c docker tag $REL nido-pin:0000000000000000000000000000000000000000000000000000000000000000)
case "$r" in *"goes only on the image whose content id it names"*) ok "the core puts no anchor naming another image's id";; *) bad "core forged anchor: $r";; esac
r=$(c docker tag $REL nido-pin:$hex); [ "$(docker image inspect -f '{{.Id}}' nido-pin:$hex 2>/dev/null)" = "$id" ] \
  && ok "the core's anchor on the image it names passes" || bad "true anchor: $r"
for o in "--oom-score-adj -500" "--oom-kill-disable" "--cgroup-parent system.slice"; do
  r=$(v docker run --rm --label nido.clutch=$C $o $REL true)
  case "$r" in *"out-of-memory"*|*"cgroup parent"*) ok "clutch gate: $o refused";; *) bad "clutch $o: $r";; esac
done
r=$(c docker run --rm --label nido.clutch=$C --oom-score-adj -500 $REL true)
case "$r" in *"out-of-memory"*) ok "from the core too, for any container but the core";; *) bad "core oom: $r";; esac

step "round 4, decision 4: a CI container is renamed only to ci-* and capped as a Job"
s1 docker create --name ci-r $REL true >/dev/null
r=$(s1 docker rename ci-r $P-upgrade); case "$r" in *"renamed only to a name starting ci-"*) ok "CI gate: rename to $P-upgrade refused";; *) bad "CI rename: $r";; esac
r=$(s1 docker rename ci-r ci-r2); [ -n "$(docker ps -aq --filter name=^/ci-r2\$)" ] && ok "a rename to ci-* passes" || bad "ci rename: $r"
s1 docker rm -f ci-r2 ci-r >/dev/null
for o in "--oom-score-adj -1000" "--oom-kill-disable" "--cgroup-parent nido-jobs.slice"; do
  r=$(s1 docker run --rm $o $REL true)
  case "$r" in *"out-of-memory"*|*"cgroup parent"*) ok "CI gate: $o refused";; *) bad "CI $o: $r";; esac
done
s1 docker run -d --name ci-cap $REL sleep 60 >/dev/null
cap=$(docker inspect -f '{{.HostConfig.Memory}} {{.HostConfig.MemorySwap}} {{.HostConfig.OomScoreAdj}} {{.HostConfig.CgroupParent}} {{.HostConfig.PidsLimit}}' ci-cap 2>&1)
case "$cap" in "12884901888 12884901888 900 nido-jobs.slice 4096") ok "a CI container asking no cap runs capped as a Job (processes too, r5-core 9): $cap";; *) bad "CI caps: $cap";; esac
s1 docker rm -f ci-cap >/dev/null

step "round 5, decisions 3 and 4: the secrets, the control volume and the history are the core's and the upgrader's to mount"
for m in "type=volume,src=$P-secrets,dst=/s" "type=volume,src=$P-ctl,dst=/c" "type=volume,src=$P-ctl,dst=/c,volume-subpath=exports"; do
  r=$(v docker run --rm --label nido.clutch=$C --mount "$m" $REL true)
  case "$r" in *"only the clutch's core and its upgrader mount"*) ok "a verb-like caller mounts no ${m#type=volume,src=}";; *) bad "verb mount $m: $r";; esac
done
r=$(v docker run --rm --label nido.clutch=$C -v $P-secrets:/s $REL true)
case "$r" in *"only the clutch's core and its upgrader mount"*) ok "nor as a named -v";; *) bad "verb -v secrets: $r";; esac
docker run --rm -v $P-ctl:/c $REL sh -c "mkdir -p /c/images && chown $UIDGID /c/images"
r=$(v docker run --rm --label nido.clutch=$C --mount type=volume,src=$P-ctl,dst=/nido/ctl/images,volume-subpath=images $REL echo images-ok)
case "$r" in *images-ok*) ok "a verb's container mounts the control volume's images/ alone";; *) bad "verb images/: $r";; esac
r=$(c docker run --rm --label nido.clutch=$C --mount type=volume,src=$P-secrets,dst=/s --mount type=volume,src=$P-ctl,dst=/c $REL echo priv-ok)
case "$r" in *priv-ok*) ok "the core mounts both";; *) bad "core mounts: $r";; esac
r=$(v docker run --rm --label nido.clutch=$C --mount type=bind,src=$HIST,dst=/h,readonly $REL true)
case "$r" in *"bind the clutch's history"*) ok "a verb-like caller binds no history root";; *) bad "verb history: $r";; esac
r=$(c docker run --rm --label nido.clutch=$C --mount type=bind,src=$HIST,dst=/h,readonly $REL sh -c 'ls /h/sub/escape/ | head -1; echo hist-ok')
case "$r" in *hist-ok*) ok "the core binds the history root exactly; its symlink inside reads the container's own /, not the host's";; *) bad "core history root: $r";; esac
for src in "$HIST/sub" "$HIST/sub/escape" "$HIST/sub/escape/etc"; do
  r=$(c docker run --rm --label nido.clutch=$C --mount type=bind,src=$src,dst=/h,readonly $REL true)
  case "$r" in *"below a history root"*) ok "the core binds nothing below it: ${src#$HIST}";; *) bad "core below history $src: $r";; esac
done

step "a path inside a volume climbs with .. through neither gate"
# the gate's own words, not the runtime's: the runtime may take one that stays inside the volume
s1 docker volume create ci-climb >/dev/null
for sub in ../../$P-secrets/_data a/../b; do
  r=$(c docker run --rm --label nido.clutch=$C --mount type=volume,src=$P-code,dst=/x,volume-subpath=$sub $REL true)
  case "$r" in *"nido gate:"*"climbs with .."*) ok "the clutch's gate refuses even its core $sub";; *) bad "clutch gate, subpath $sub: $r";; esac
  r=$(s1 docker run --rm --mount type=volume,src=ci-climb,dst=/x,volume-subpath=$sub $REL true)
  case "$r" in *"nido gate:"*"climbs with .."*) ok "the CI gate refuses $sub";; *) bad "CI gate, subpath $sub: $r";; esac
done
s1 docker volume rm ci-climb >/dev/null

step "a setuid program CI's root leaves in a worktree gives no container of nido's another user"
WT=/nido/code/demo-worktrees/s1
# a copy of id, which prints the user it runs as in effect; a shell would drop it by itself, and pass for the wrong reason
r=$(s1 docker run --rm --name ci-plant -u 0 -v $WT:/w $REL sh -c 'cp "$(command -v id)" /w/sid && chown 0:0 /w/sid && chmod 4755 /w/sid && echo planted')
case "$r" in *planted*) ok "CI's root leaves it, through the CI gate";; *) bad "plant: $r";; esac
docker run --rm -i -v $P-code:/c $REL sh -c "cat > /c/demo-worktrees/s1/ask.sh" <<'E'
echo "euid=$(/nido/code/demo-worktrees/s1/sid -u) $(grep NoNewPrivs /proc/self/status | tr -d '[:space:]')"
sleep 300
E
r=$(docker run --rm -v $P-code:/nido/code $REL stat -c '%u %a' $WT/sid 2>&1); [ "$r" = "0 4755" ] && ok "on the code volume it is root's, mode 4755" || bad "the planted file: $r"
r=$(docker run --rm -u $UIDGID -v $P-code:/nido/code $REL $WT/sid -u 2>&1); [ "$r" = 0 ] && ok "control: started without the option, the clutch's user becomes root by it" || bad "the control shows nothing: $r"
# the directories the driver's mounts name inside the clutch's volumes, made as a bring-up makes them
docker run --rm -v $P-claude:/a -v $P-cache:/b $REL sh -c "mkdir -p /a/claude /a/codex /b/m2 && chown -R $UIDGID /a /b"
MINE="machine=$P-machine,code=$P-code,claude=$P-claude,cache=$P-cache"
for w in job ci session chat; do
  # nothing of this shell's environment goes in: the driver passes a token by its name alone
  id=$(docker run --rm $REL bb --config /opt/nido/src/bb.edn /opt/nido/src/dev/runtime/argv-of.clj $w $C $UIDGID $RID /nido/code/demo-worktrees $MINE 2>/dev/null \
        | env -i PATH="$PATH" HOME="$HOME" xargs -0 docker 2>&1 | tail -1)
  i=0; until docker logs "$id" 2>&1 | grep -q NoNewPrivs; do i=$((i+1)); [ $i -gt 20 ] && break; sleep 1; done
  r=$(docker logs "$id" 2>&1 | tail -1)
  [ "$r" = "euid=${UIDGID%%:*} NoNewPrivs:1" ] && ok "a container started as nido starts a $w's: $r" || bad "a $w's container ($id): $r"
  r=$(docker exec "$id" $WT/sid -u 2>&1 || true); [ "$r" = "${UIDGID%%:*}" ] && ok "nor by an exec in it" || bad "an exec in a $w's container: $r"
  docker rm -f -v "$id" >/dev/null 2>&1 || true
done
r=$(s1 docker run --rm --name ci-plant -u 0 -v $WT:/w $REL sh -c 'rm -f /w/sid /w/ask.sh; ls /w; echo looked')
case "$r" in *sid*|*ask.sh*) bad "left in the worktree: $r";; *looked*) ok "the planted file is removed";; *) bad "the removal: $r";; esac

step "round 5 (r5-core 6, 10): a verb-like caller disconnects no role; no build takes a remote context"
docker network connect $NET $P-core
r=$(v docker network disconnect $NET $P-core); case "$r" in *"act on $P-core but to read it"*) ok "a verb-like caller disconnects no role container";; *) bad "verb disconnect core: $r";; esac
[ -n "$(docker inspect -f '{{index .NetworkSettings.Networks "'$NET'"}}' $P-core | grep -v '<no value>')" ] && ok "$P-core is still on $NET" || bad "$P-core was disconnected"
r=$(docker exec $P-core docker network disconnect $NET $P-core 2>&1) && ok "the core may" || bad "core disconnect: $r"
# the CLI fetches a URL context itself; the daemon does where a raw request names `remote`
for wg in "$P-verb-x $P-gate" "$P-s1 $P-ci-gate"; do
  r=$(raw ${wg% *} ${wg#* } "POST /build?remote=https%3A%2F%2Fnido-build.invalid%2Fx.tar HTTP/1.1|Host: d|Content-Length: 0||")
  case "$r" in *403*"remote context is refused"*) ok "${wg#* }: a build of a remote context refused";; *) bad "${wg#* } remote build: $r";; esac
done

step "round 10: nothing behind a request reaches the runtime, on any route one may be taken over"
# sends each case's bytes to the gate, prints what came back, a line each: <case>|<answer>
cat > /tmp/$P-wire.py <<'PY'
import json, socket, sys
gate, mine, img, mark, label = sys.argv[1:6]
def send(raw, wait=4):
    s = socket.create_connection((gate, 2375)); s.settimeout(wait); b = b''
    try:
        s.sendall(raw)
        while True:
            d = s.recv(65536)
            if not d: break
            b += d
    except (socket.timeout, ConnectionError) as e: b += (' <%s>' % type(e).__name__).encode()
    s.close(); return b
def req(line, body=b'', headers=(), ct=None):
    h = ['Host: d'] + list(headers)
    if ct is not None: h.append('Content-Type: ' + ct)
    if body or line.startswith('POST'): h.append('Content-Length: %d' % len(body))
    return (line + ' HTTP/1.1\r\n' + '\r\n'.join(h) + '\r\n\r\n').encode('latin-1') + body
def create(n, extra='"Privileged":true'):
    return json.dumps({"Image": img, "Cmd": ["true"], "Labels": json.loads(label)}).encode()[:-1] + (',"HostConfig":{%s}}' % extra).encode()
def show(name, b): print(name + '|' + b.decode('latin-1').replace('\r', ' ').replace('\n', ' ')[:600])
def js(line, body, headers=()): return req(line, body, headers, 'application/json')
eid = None
def new_exec(cmd):
    b = send(js('POST /containers/%s/exec' % mine, json.dumps({"Cmd": cmd, "AttachStdout": True}).encode()))
    return json.loads(b.split(b'\r\n\r\n', 1)[1])['Id']
up = ['Connection: Upgrade', 'Upgrade: tcp']
case = sys.argv[6]
if case == 'smuggle':
    behind = lambda n: js('POST /containers/create?name=%s-%s' % (mark, n), create(n))
    for n, first in [
        ('exec-detached', lambda: js('POST /exec/%s/start' % new_exec(['true']), b'{"Detach":true}', up)),
        ('exec-gone', lambda: js('POST /exec/%s/start' % ('0' * 64), b'{"Detach":false}', up)),
        ('exec-twice', lambda: (lambda e: (send(js('POST /exec/%s/start' % e, b'{"Detach":true}')), js('POST /exec/%s/start' % e, b'{"Detach":false}', up))[1])(new_exec(['true']))),
        ('attach-none', lambda: req('POST /containers/%s/attach?stream=0' % mine, b'', up)),
        ('attach-plain', lambda: req('POST /containers/%s/attach?logs=1' % mine)),
        ('session-odd', lambda: req('POST /session', b'', ['Connection: Upgrade', 'Upgrade: h2c'])),
        ('session-none', lambda: req('POST /session')),
        ('grpc-none', lambda: req('POST /grpc')),
        ('logs', lambda: req('GET /containers/%s/logs?stdout=1&follow=0' % mine, b'', up)),
        ('build', lambda: req('POST /build', b'', (), 'application/x-tar')),
        ('ping', lambda: req('GET /_ping'))]:
        show(n, send(first() + behind(n)))
elif case == 'keys':
    c = lambda n, body: show(n, send(js('POST /containers/create?name=%s-%s' % (mark, n), body)))
    c('small', create('x', '"privileged":true')); c('twice', create('x', '"Privileged":true,"Privileged":false'))
    c('escaped', create('x', '"Privileged":true,"\\u0050rivileged":false')); c('capadd', create('x', '"capadd":["ALL"]'))
    c('top', create('x', '"Memory":0')[:-1] + b',"hostconfig":{"Privileged":true}}')
    c('mount', create('x', '"Mounts":[{"type":"bind","source":"/","Target":"/h","Type":"volume"}]'))
    c('log', create('x', '"LogConfig":{"Type":"syslog","Config":{"syslog-address":"tcp://127.0.0.1:1"}}'))
    c('netid', create('x', '"NetworkMode":"bridge"')[:-1] + (',"NetworkingConfig":{"EndpointsConfig":{"bridge":{"NetworkID":"%s"}}}}' % sys.argv[7]).encode())
    show('exec', send(js('POST /containers/%s/exec' % mine, b'{"Cmd":["true"],"privileged":true}')))
    show('volume', send(js('POST /volumes/create', ('{"Name":"%s-v","driveropts":{"type":"none","o":"bind","device":"/"}}' % mark).encode())))
elif case == 'forms':
    nb = chr(0xa0); form = 'application/x-www-form-urlencoded'
    for n, line in [('build', 'POST /build'), ('tag', 'POST /images/%s/tag' % img), ('rename', 'POST /containers/%s/rename' % mine), ('pull', 'POST /images/create')]:
        for k, ct in [('nbsp', nb + form), ('plain', form), ('multipart', 'multipart/form-data; boundary=x')]:
            body = {'build': b'networkmode=host&t=' + mark.encode(), 'tag': b'repo=nido&tag=' + mark.encode(), 'rename': b'name=' + mark.encode() + b'-renamed', 'pull': b'fromSrc=-&repo=nido'}[n]
            if k == 'multipart': body = b'--x\r\nContent-Disposition: form-data; name="networkmode"\r\n\r\nhost\r\n--x--\r\n'
            show(n + '-' + k, send(req(line, body, (), ct)))
elif case == 'spellings':
    tail = js('POST /containers/create?name=%s-tail' % mark, create('x'))
    show('slash', send(req('GET /containers/%s%%2F..%%2F%s/json' % (mine, sys.argv[7]))))
    show('dots', send(req('GET /containers/%%2e%%2e/containers/%s/json' % sys.argv[7])))
    show('plain-dots', send(req('GET /containers/%s/../%s/json' % (mine, sys.argv[7]))))
    show('http10', send(b'POST /build HTTP/1.0\r\nHost: d\r\nContent-Type: application/x-tar\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n' + tail))
    show('te-cl', send(b'POST /build HTTP/1.1\r\nHost: d\r\nContent-Type: application/x-tar\r\nContent-Length: 5\r\nTransfer-Encoding: chunked\r\n\r\n0\r\n\r\n' + tail))
    show('bare-lf', send(b'GET /_ping HTTP/1.1\nHost: d\n\n' + tail))
    show('trailer', send(b'POST /build HTTP/1.1\r\nHost: d\r\nContent-Type: application/x-tar\r\nTransfer-Encoding: chunked\r\n\r\n0\r\nX: y\r\n\r\n' + tail))
    show('old-version', send(js('POST /v1.40/containers/create?name=%s-old' % mark, create('x', '"Memory":0'))))
    show('api-net', send(req('POST /build?networkmode=%s' % sys.argv[8], b'', (), 'application/x-tar')))
    show('cgroupparent', send(req('POST /build?cgroupparent=system.slice', b'', (), 'application/x-tar')))
    show('fromSrc', send(req('POST /images/create?fromSrc=http%3A%2F%2F127.0.0.1%3A1%2Fx.tar&repo=ci-x')))
    big = b'x' * 30000000
    show('early', send(req('POST /build?dockerfile=../../x', big, (), 'application/x-tar'), 30))
    s = socket.create_connection((gate, 2375)); s.settimeout(5)
    s.sendall(('POST /volumes/create HTTP/1.1\r\nHost: d\r\nExpect: 100-continue\r\nContent-Type: application/json\r\nContent-Length: 2\r\n\r\n').encode()); r = s.recv(200); s.close()
    show('expect', r)
PY
s1 docker run -d --name ci-s1-mine $REL sleep 600 >/dev/null
docker run -d --init --name $P-job-m --label nido.clutch=$C $REL sleep 600 >/dev/null
wire() { # gate case [args…]
  _g=$1; _c=$2; shift 2
  case $_g in
    ci) docker exec -i $P-s1 python3 - $P-ci-gate ci-s1-mine $REL ci-smug '{}' $_c "$@" < /tmp/$P-wire.py 2>&1;;
    clutch) docker exec -i $P-verb-x python3 - $P-gate $P-job-m $REL $P-smug "{\"nido.clutch\":\"$C\"}" $_c "$@" < /tmp/$P-wire.py 2>&1;;
  esac || true
}
# what an attack would have left on the runtime: a container, a volume or an image of the marker's name
left() { { docker ps -a --format '{{.Names}}'; docker volume ls -q; docker image ls --format '{{.Repository}}:{{.Tag}}'; } | grep -E "(ci|$P)-smug" || true; }
none_left() { l=$(left); [ -z "$l" ] && ok "$1: the runtime made nothing of it" || { bad "$1 left: $(echo $l)"; for x in $l; do docker rm -f $x >/dev/null 2>&1; docker volume rm $x >/dev/null 2>&1; docker image rm $x >/dev/null 2>&1; done; true; }; }
for g in ci clutch; do
  wire $g smuggle > /tmp/$P-w.out
  [ "$(wc -l < /tmp/$P-w.out | tr -d ' ')" = 11 ] && ok "$g gate: a request behind each of 11 sent ($(sed 's/|HTTP.1.1 / /;s/\(^[^ ]* [0-9]*\).*/\1/' /tmp/$P-w.out | tr '\n' ',' ))" || bad "$g smuggle: $(cat /tmp/$P-w.out)"
  n=$(grep -c 'HTTP/1.1.*HTTP/1.1 201' /tmp/$P-w.out || true); [ "$n" = 0 ] && ok "$g gate: none got a second answer" || bad "$g gate: $n answered twice: $(cat /tmp/$P-w.out)"
  none_left "$g gate, behind a request"
  api=$(docker network inspect -f '{{.Id}}' $P-api)
  wire $g keys $api > /tmp/$P-w.out
  n=$(grep -c '|HTTP/1.1 403' /tmp/$P-w.out || true); [ "$n" = 10 ] && ok "$g gate: a key spelled another way, given twice or unknown refused (10 bodies)" || bad "$g keys: $(cat /tmp/$P-w.out)"
  none_left "$g gate, keys"
  wire $g forms > /tmp/$P-w.out
  n=$(grep -c '|HTTP/1.1 403' /tmp/$P-w.out || true); [ "$n" = 12 ] && ok "$g gate: a form body refused on a build, a tag, a rename and a pull, behind a no-break space and as multipart too" || bad "$g forms: $(cat /tmp/$P-w.out)"
  none_left "$g gate, forms"
  wire $g spellings $P-ci-gate $P-api > /tmp/$P-w.out
  n=$(grep -c '|HTTP/1.1 403' /tmp/$P-w.out || true); [ "$n" = 11 ] && ok "$g gate: a path, a framing, a version, a build's network and parameters outside the list refused" || bad "$g spellings: $(cat /tmp/$P-w.out)"
  grep -q '^early|HTTP/1.1 [45]' /tmp/$P-w.out && ok "$g gate: the answer to a 30 MB upload refused early reaches the client" || bad "$g early: $(grep '^early' /tmp/$P-w.out)"
  grep -q '^expect|HTTP/1.1 100' /tmp/$P-w.out && ok "$g gate: a client waiting to send its body is told to" || bad "$g expect: $(grep '^expect' /tmp/$P-w.out)"
  none_left "$g gate, spellings"
done
printf 'FROM %s\nLABEL nido.clutch=%s nido.role=core nido.enclosure=x\n' $REL $C | image_build --label nido.build=$C -t nido-session-$C:t - || { image_failed nido-session-$C:t; exit 1; }
s1 docker create --name ci-lab nido-session-$C:t true >/dev/null
r=$(docker inspect -f '[{{index .Config.Labels "nido.clutch"}}][{{index .Config.Labels "nido.role"}}][{{index .Config.Labels "nido.enclosure"}}]' ci-lab 2>&1)
[ "$r" = "[][][]" ] && ok "CI gate: an image labelled the clutch's core makes a container that is neither" || bad "image labels in CI: $r"
v docker create --name $P-job-l --label nido.clutch=$C nido-session-$C:t true >/dev/null
r=$(docker inspect -f '[{{index .Config.Labels "nido.role"}}]' $P-job-l 2>&1)
[ "$r" = "[]" ] && ok "clutch gate: one of a role's image is no role's" || bad "image role in the clutch: $r"
docker rm -f ci-lab $P-job-l >/dev/null 2>&1 || true

step "round 12 (decisions 1, 2, 3): labels a container has of its image, of a build and of a mount"
printf 'FROM %s\nLABEL nido.session=demo/other nido.core.NIDO_CORE_WS=ws-x nido.token-sha=ab nido.opener=x nido.enclosure=nido-ctr-aaaaaaaaaaaaaaaa nido.new=y dev.orbstack.domains=forged.local\n' $REL \
  | image_build --label nido.build=$C -t nido-session-$C:l - || { image_failed nido-session-$C:l; exit 1; }
said() { docker inspect -f '[{{index .Config.Labels "nido.session"}}{{index .Config.Labels "nido.core.NIDO_CORE_WS"}}{{index .Config.Labels "nido.token-sha"}}{{index .Config.Labels "nido.opener"}}{{index .Config.Labels "nido.enclosure"}}{{index .Config.Labels "nido.new"}}{{index .Config.Labels "dev.orbstack.domains"}}]' $1 2>&1; }
s1 docker create --name ci-lab nido-session-$C:l true >/dev/null
r=$(said ci-lab); [ "$r" = "[]" ] && ok "CI gate: no nido.* or dev.orbstack.* label of an image reaches a container" || bad "an image's labels in CI: $r"
v docker create --name $P-job-l --label nido.clutch=$C nido-session-$C:l true >/dev/null
r=$(said $P-job-l); [ "$r" = "[]" ] && ok "clutch gate: nor one it creates" || bad "an image's labels in the clutch: $r"
docker rm -f ci-lab $P-job-l >/dev/null 2>&1 || true; docker image rm nido-session-$C:l >/dev/null 2>&1 || true
r=$(s1 docker run --rm --name ci-vl --mount type=volume,dst=/d,volume-label=nido.clutch=$C $REL true); case "$r" in *"carries no label"*) ok "CI gate: a mount's volume labelled nido.clutch refused";; *) bad "volume label: $r";; esac
# a classic build's step is a container labelled as its Dockerfile says, which no gate sees made: the
# core's own reading of who holds a token, over the real runtime while the step runs. By the labels
# alone it is the operator's chat; the control container has them under the name the core gives a
# chat's, so a reading that finds nobody at all fails too.
tok() { python3 -c "import secrets; print(secrets.token_hex(32))"; }
sha() { python3 -c "import hashlib,sys; print(hashlib.sha256(sys.argv[1].encode()).hexdigest())" "$1"; }
who() { # token — whom the core takes its holder for, and what it answers a destroy of another's session it asks
  docker run --rm --name $P-probe -v /var/run/docker.sock:/var/run/docker.sock -e NIDO_CLUTCH=$C -e NIDO_ENCLOSURE=nido-ctr-self-$P-verify -e T=$1 $RID bb --config /opt/nido/src/bb.edn -e "
(require '[nido.platform.launch :as l] '[nido.platform.enclosure.container :as k] '[nido.platform.runtime :as r])
(let [t (System/getenv \"T\")]
  (println (str \"ASKER=\" (k/asker-of l/call! t)))
  (println (str \"ANSWER=\" (with-redefs [r/start-session-verb! (fn [& _] {:let-through true})]
                              (pr-str (r/answer l/call! {:verb :session :token t :arg {:verb \"destroy\" :session \"other\" :opts {:project \"demo\"}}} {:privileged? false}))))))" 2>&1 || true; }
T1=$(tok); T2=$(tok)
printf 'FROM %s\nLABEL nido.clutch=%s nido.token-sha=%s nido.role=chat nido.chat.role=operator\nRUN sleep 120\n' $REL $C "$(sha $T1)" \
  | docker exec -i -e DOCKER_BUILDKIT=0 $P-s1 docker build --no-cache --force-rm -t ci-step-$C - >/tmp/$P-step.out 2>&1 &
stepc=$!
i=0; until stp=$(docker ps -q --filter label=nido.token-sha=$(sha $T1) --filter label=nido.role=chat) && [ -n "$stp" ]; do i=$((i+1)); [ $i -ge 60 ] && break; sleep 1; done
[ -n "$stp" ] && ok "a build's step runs in a container with the labels its Dockerfile says" || bad "no step container seen, so nothing below is shown: $(tail -3 /tmp/$P-step.out)"
r=$(who $T1)
case "$r" in *let-through*) bad "a build's step passed as the operator's chat: $r";; *"ASKER="*"ANSWER="*":refused"*) [ -n "$stp" ] && ok "asked with its token while it runs, the core answers nothing";; *) bad "asking as a build's step: $r";; esac
case "$(echo "$r" | grep '^ASKER=')" in "ASKER=") ok "it is nobody to the core";; *) bad "it is an asker: $r";; esac
docker run -d --init --name $P-chat-0123456789abcdef --label nido.clutch=$C --label nido.token-sha=$(sha $T2) --label nido.role=chat --label nido.chat.role=operator $REL sleep 120 >/dev/null
r=$(who $T2); case "$r" in *"ASKER=$P-chat-0123456789abcdef"*let-through*) ok "the same labels under the name the core gives a chat's are the operator's";; *) bad "the control: $r";; esac
docker rm -f $P-chat-0123456789abcdef >/dev/null 2>&1 || true
[ -n "$stp" ] && docker rm -f $stp >/dev/null 2>&1 || true
wait $stepc 2>/dev/null || true; docker image rm ci-step-$C >/dev/null 2>&1 || true; label_layer /tmp/$P-step.out $C
# a build whose Dockerfile says another clutch's label, on the runtime's own socket: taking that clutch
# down leaves its step running, and removes the one container that has the label under a name of the clutch's
printf 'FROM %s\nLABEL nido.clutch=%s-y\nRUN sleep 120\n' $REL $C | DOCKER_BUILDKIT=0 docker build --no-cache --force-rm -t $P-y-step - >/tmp/$P-step.out 2>&1 &
stepc=$!
i=0; until stp=$(docker ps -q --filter label=nido.clutch=$C-y) && [ -n "$stp" ]; do i=$((i+1)); [ $i -ge 60 ] && break; sleep 1; done
stn=$(docker inspect -f '{{.Name}}' "$stp" 2>/dev/null) || true; stn=${stn#/}
docker run -d --init --name $P-y-verb-0 --label nido.clutch=$C-y $REL sleep 120 >/dev/null
r=$(docker run --rm --name $P-probe -v /var/run/docker.sock:/var/run/docker.sock -e NIDO_CLUTCH=$C-y -e NIDO_ENCLOSURE=nido-ctr-self-$P-verify $RID bb --config /opt/nido/src/bb.edn -e "
(require '[nido.platform.launch :as l] '[nido.platform.enclosure.container :as k] '[nido.platform.runtime :as r])
(doseq [d (r/down! l/call! {:clutch \"$C-y\" :volumes (k/volumes nil \"$C-y\")} false)] (println (:name d) (:did d)))" 2>&1 || true)
if [ -n "$stp" ] && [ "$(docker inspect -f '{{.State.Running}}' $stp 2>/dev/null)" = true ] && [ "${r#*"$stn :kept"}" != "$r" ]; then ok "taking clutch $C-y down leaves a build's step that says its label running"; else bad "the step of the build is gone or was never seen, or the clutch was not taken down: $r"; fi
[ -z "$(docker ps -aq --filter name=^/$P-y-verb-0\$)" ] && ok "and removes the clutch's own" || bad "the clutch's own container stays: $r"
docker rm -f $P-y-verb-0 >/dev/null 2>&1 || true; [ -n "$stp" ] && docker rm -f $stp >/dev/null 2>&1 || true
wait $stepc 2>/dev/null || true; docker image rm $P-y-step >/dev/null 2>&1 || true; label_layer /tmp/$P-step.out $C-y

step "a restart goes on once its client is gone"
s1 docker run -d --name ci-rs $REL sh -c 'trap "" TERM; while :; do sleep 1; done' >/dev/null
at() { docker inspect -f '{{.State.StartedAt}}' ci-rs 2>/dev/null || true; }
t0=$(at); s1 timeout -s KILL 3 docker restart -t 10 ci-rs >/dev/null
# still the first run once the client is gone: what follows is the runtime's going on
[ -n "$t0" ] && [ "$(at)" = "$t0" ] && ok "its client is gone while the container is still being stopped" || bad "the restart was over before its client went: $t0, $(at)"
i=0; while [ $i -lt 40 ] && { [ "$(at)" = "$t0" ] || [ "$(docker inspect -f '{{.State.Running}}' ci-rs 2>/dev/null)" != true ]; }; do i=$((i+1)); sleep 1; done
[ $i -lt 40 ] && ok "and it is started again" || bad "the container was not started again: $(docker inspect -f '{{.State.Status}} {{.State.StartedAt}}' ci-rs 2>&1)"
s1 docker rm -f ci-rs >/dev/null

step "round 12 (decision 4): a bind's missing source, made by the CI gate's helper"
W1=/nido/code/demo-worktrees/s1
r=$(s1 docker run --rm --name ci-mk -v $W1/made/deep:/r:rw $REL sh -c 'echo made-ok'); case "$r" in *made-ok*) ok "a short bind of a missing path runs";; *) bad "missing source: $r";; esac
r=$(s1 stat -c '%u:%g %F' $W1/made/deep); [ "$r" = "$UIDGID directory" ] && ok "made in the worktree, owned by the asker's uid" || bad "owner of the made directory: $r"
s1 ln -sfn /nido/code/demo-worktrees/s2 $W1/out >/dev/null
r=$(s1 docker run --rm --name ci-mk -v $W1/out/made:/r:rw $REL sh -c 'echo made-ok'); case "$r" in *made-ok*) bad "a source behind a link out of the worktree was bound: $r";; *"could not be made"*) ok "one behind a link out of the worktree is refused";; *) bad "link out: $r";; esac
docker exec $P-s2 test ! -e /nido/code/demo-worktrees/s2/made && ok "and nothing was made where it leads" || bad "it was made in the other worktree"
r=$(s1 docker run --rm --name ci-mk --mount type=bind,src=$W1/never,dst=/r $REL sh -c 'echo made-ok'); case "$r" in *made-ok*) bad "a long-form bind made its source: $r";; *"Error response from daemon"*) ok "a long-form bind that does not ask for its source still fails";; *) bad "a long-form bind: $r";; esac
docker exec $P-s1 test ! -e $W1/never && ok "and makes nothing" || bad "and yet made it"
# a link swapped in once the helper has made the directory and before the runtime mounts it: the asker
# swaps as fast as it can while it creates, so what holds is the runtime's own resolution of a subpath,
# which stays inside the volume. That a link leads out of the VOLUME nowhere is all this shows: one to
# another worktree of the same volume is inside it, and nothing here keeps those apart
docker exec $P-s1 sh -c "cd $W1; rm -rf race; (while [ ! -e race.stop ]; do rm -rf race 2>/dev/null; ln -sfn ../../../../../../../../../../../../etc race 2>/dev/null; rm -f race; mkdir race 2>/dev/null; done) & n=0; while [ \$n -lt 25 ]; do docker run --rm --name ci-race-\$n -v $W1/race:/r:rw $REL sh -c '[ -e /r/passwd ] && echo OUTSIDE; echo ran' 2>&1; n=\$((n+1)); done; touch race.stop; wait; rm -rf race race.stop" >/tmp/$P-race.out 2>&1 || true
n=$(grep -c '^ran$' /tmp/$P-race.out || true)
grep -q OUTSIDE /tmp/$P-race.out && bad "a link swapped in between the helper and the create led a bind out of the volume" || ok "no link swapped in between led out of the volume (25 creates, $n ran)"
[ "$n" -gt 0 ] || pending "none of the 25 ran, so the swap was never past the gate's own check"
[ -z "$(docker ps -aq --filter name=^/ci-nido-mkdir-)" ] && ok "no helper is left" || bad "helpers left: $(docker ps -a --filter name=^/ci-nido-mkdir- --format '{{.Names}}' | tr '\n' ' ')"

step "round 10: who a gate's caller is"
# raw sockets are what a container could answer for another's address with
r=$(s1 docker run --rm --name ci-raw $REL true); v docker create --name $P-job-l --label nido.clutch=$C $REL true >/dev/null
r=$(docker inspect -f '{{.HostConfig.CapDrop}}' $P-job-l 2>&1); case "$r" in *NET_RAW*) ok "clutch gate: a container it creates holds no NET_RAW";; *) bad "CapDrop: $r";; esac
docker rm -f $P-job-l >/dev/null 2>&1 || true
r=$(docker run --rm --name $P-job-l --cap-drop NET_RAW $REL python3 -c "import socket; socket.socket(socket.AF_PACKET, socket.SOCK_RAW)" 2>&1 || true); case "$r" in *"not permitted"*) ok "without it a container opens no raw socket, as root";; *) bad "raw socket: $r";; esac
docker run -d --init --name $P-job-l --label nido.clutch=$C $REL sleep 60 >/dev/null
r=$(v docker network connect $CINET $P-job-l); case "$r" in *"raw sockets"*) ok "clutch gate: one that holds it is connected to no network";; *) bad "connect with NET_RAW: $r";; esac
docker rm -f $P-job-l >/dev/null 2>&1 || true
# a build fetches ADD http://… from the runtime host's own network, which reaches the clutch's gate
gip=$(docker inspect -f "{{(index .NetworkSettings.Networks \"$P-api\").IPAddress}}" $P-gate)
r=$(printf 'FROM %s\nADD http://%s:2375/containers/%s/json /tmp/leak\nRUN echo LEAKED; cat /tmp/leak\n' $REL $gip $P-core \
  | docker exec -i -e DOCKER_BUILDKIT=0 $P-s1 docker build --no-cache -t ci-leak-$C - 2>&1 || true)
docker image rm ci-leak-$C >/dev/null 2>&1 || true
case "$r" in *LEAKED*) bad "a CI build read the clutch's core through its gate";; *403*|*orbidden*) ok "a CI build that fetches from the clutch's gate is refused there";; *) bad "ADD of the gate: $(echo "$r" | tail -4)";; esac
r=$(docker run --rm --network $P-api $REL python3 -c "
import urllib.request
try: print(urllib.request.urlopen('http://$P-gate:2375/containers/json').status)
except Exception as e: print(e, e.read())" 2>&1); case "$r" in *"answers only a container of its clutch"*) ok "clutch gate: a container on its network that is not the clutch's reads nothing";; *) bad "stranger's read: $r";; esac
r=$(printf 'FROM %s\nRUN echo CAP=$(cat /sys/fs/cgroup/memory.max)\n' $REL | docker exec -i -e DOCKER_BUILDKIT=0 $P-s1 docker build --no-cache -t ci-cap-$C - 2>&1 || true)
docker image rm ci-cap-$C >/dev/null 2>&1 || true
case "$r" in *CAP=12884901888*) ok "CI gate: a classic build's step is capped at a Job's memory";; *) bad "build cap: $(echo "$r" | tail -4)";; esac

step "round 10: a CI runs one suite in a container of its own (brian's pid_namespace_test_runner)"
s1 mkdir -p /nido/code/.ci-tmp/demo-worktrees_-s1/pn >/dev/null
relid=$(docker image inspect -f '{{.Id}}' $REL)
pn() { docker exec -i $P-s1 docker run --rm -i --init --pull never --name ci-pn-$C --network none --user $UIDGID -e HOME=/tmp \
  -v /nido/code/demo-worktrees/s1:/nido/code/demo-worktrees/s1:ro -v /nido/code/.ci-tmp/demo-worktrees_-s1/pn:/nido/code/.ci-tmp/demo-worktrees_-s1/pn \
  -w /nido/code/demo-worktrees/s1 --entrypoint sh $relid -c "$1" 2>&1; }
r=$(pn 'ls -d /proc/[0-9]* | wc -l; touch x 2>&1; echo r > /nido/code/.ci-tmp/demo-worktrees_-s1/pn/rec && echo recorded' </dev/null || true)
case "$r" in *"ead-only"*recorded*) ok "CI: a sibling from the Job's own image, the checkout read-only, its record writable";; *) bad "sibling: $r";; esac
# its stdin held by a launcher that is killed: the container's program reads the end of it and goes
docker exec -i $P-s1 sh -c "sleep 300 | docker run --rm -i --init --name ci-pn-$C --network none --entrypoint sh $relid -c 'cat >/dev/null; exit 1'" >/dev/null 2>&1 &
pnc=$!
i=0; until [ "$(docker inspect -f '{{.State.Running}}' ci-pn-$C 2>/dev/null)" = true ] || [ $i -ge 40 ]; do sleep 0.5; i=$((i+1)); done
[ $i -lt 40 ] && ok "CI: a sibling holds its launcher's stdin" || bad "the sibling never ran"
docker exec $P-s1 sh -c 'for p in /proc/[0-9]*; do [ "$(tr "\0" " " < $p/cmdline 2>/dev/null)" = "sleep 300 " ] && kill -9 ${p#/proc/}; done' >/dev/null 2>&1 || true
i=0; while docker inspect ci-pn-$C >/dev/null 2>&1 && [ $i -lt 40 ]; do sleep 0.5; i=$((i+1)); done
[ $i -lt 40 ] && ok "CI: with the launcher gone its container goes" || { bad "the sibling outlived its launcher"; docker rm -f ci-pn-$C >/dev/null 2>&1 || true; }
wait $pnc 2>/dev/null || true

step "round 10: the clients nido and its projects use, through each gate"
for g in ci clutch; do
  case $g in ci) on=$P-s1; lab="--name ci-cl"; own="";; clutch) on=$P-verb-x; lab="--name $P-cl --label nido.clutch=$C"; own="--label nido.clutch=$C";; esac
  nm=$(echo $lab | cut -d' ' -f2)
  r=$(echo typed | docker exec -i $on docker run --rm -i $lab $REL sh -c 'cat; echo err >&2; exit 7' 2>&1 || echo "code $?"); case "$r" in *typed*err*"code 7"*|*err*typed*"code 7"*) ok "$g: docker run -i streams its input, both outputs and its code";; *) bad "$g run -i: $r";; esac
  docker exec $on docker run -d $lab $REL sh -c 'for i in 1 2 3 4 5 6 7 8; do echo tick $i; sleep 1; done; read x; echo got' >/dev/null 2>&1 || bad "$g: run -d"
  r=$(docker exec $on docker logs -f $nm 2>&1 || true); case "$r" in *"tick 1"*"tick 8"*) ok "$g: docker logs -f follows to the end";; *) bad "$g logs: $r";; esac
  docker exec $on docker rm -f $nm >/dev/null 2>&1 || true; docker exec $on docker run -d $lab $REL sleep 300 >/dev/null 2>&1 || true
  r=$(docker exec $on script -qec "docker exec -it $nm sh -c 'test -t 0 && stty size && echo tty-ok'" /dev/null </dev/null 2>&1 | tr -d '\r' || true); case "$r" in *tty-ok*) ok "$g: docker exec -it has a terminal";; *) bad "$g exec -it: $r";; esac
  r=$(printf 'piped' | docker exec -i $on docker exec -i $nm cat 2>&1 || true); [ "$r" = piped ] && ok "$g: docker exec -i streams its input to its end" || bad "$g exec -i: $r"
  r=$(docker exec $on sh -c "docker top $nm -o pid && docker stats --no-stream --format '{{.Name}}' $nm && docker inspect -f '{{.State.Status}}' $nm && docker stop -t 1 $nm && docker wait $nm" 2>&1 || true); case "$r" in *PID*$nm*running*) ok "$g: top, stats, inspect, stop and wait";; *) bad "$g top…: $r";; esac
  docker exec $on docker rm -f $nm >/dev/null 2>&1 || true
  t=ci-img-$C; [ $g = clutch ] && t=nido-session-$C:c
  r=$(docker exec $on sh -c "mkdir -p /tmp/b && cd /tmp/b && head -c 20000000 /dev/zero > big && printf 'FROM $REL\nARG A\nCOPY big /big\nRUN echo \$A; ls -l /big\n' > Dockerfile && DOCKER_BUILDKIT=0 docker build --build-arg A=arg-ok -t $t . 2>&1" || true); case "$r" in *arg-ok*20000000*"uccessfully"*) ok "$g: a classic build with a context of 20 MB";; *) bad "$g classic build: $(echo "$r" | tail -5)";; esac
  docker exec $on docker image rm $t >/dev/null 2>&1 || true; docker image rm $t >/dev/null 2>&1 || true
  if [ $g = clutch ] || [ $passes = 1 ]; then
    r=$(docker exec $on sh -c "cd /tmp/b && docker buildx build --no-cache --progress=plain --build-arg A=arg-ok --output type=cacheonly . 2>&1" || true); case "$r" in *arg-ok*20000000*) ok "$g: buildx, by the runtime's own builder";; *) bad "$g buildx: $(echo "$r" | tail -5)";; esac
  else pending "ci: buildx is not passed while the runtime's builder allows a build the host's network"; fi
done
s1 mkdir -p sub/cp >/dev/null
docker exec -i $P-s1 sh -c "cat > /nido/code/demo-worktrees/s1/sub/cp/compose.yaml" <<YML
name: ci-comp-$C
services:
  db:
    image: $REL
    container_name: ci-comp-$C-db
    command: sleep 300
    init: true
    shm_size: 96m
    ipc: host
    tmpfs: [/scratch]
    environment: {A: b}
    healthcheck: {test: ["CMD", "true"], interval: 1s, retries: 20}
    networks: {default: {aliases: [dbx]}}
  app:
    image: $REL
    container_name: ci-comp-$C-app
    command: sh -c "getent hosts dbx && ls /w/compose.yaml && echo app-ok"
    depends_on: {db: {condition: service_healthy}}
    volumes: ["/nido/code/demo-worktrees/s1/sub/cp:/w:ro", "data:/d"]
    ports: ["127.0.0.1:0:80"]
  side:
    image: $REL
    container_name: ci-comp-$C-side
    command: "true"
    network_mode: "service:db"
    depends_on: [db]
volumes: {data: {name: ci-comp-$C-data}}
networks: {default: {name: ci-comp-$C-net}}
YML
r=$(docker exec -w /nido/code/demo-worktrees/s1/sub/cp $P-s1 sh -c "docker compose up -d 2>&1 && sleep 3 && docker compose logs app 2>&1 && docker compose ps -a 2>&1" || true)
case "$r" in *app-ok*) ok "CI: compose up, a project with a health check, a volume, a port, an alias, a service's network and a bind";; *) bad "compose up: $r";; esac
r=$(docker inspect -f '{{.HostConfig.IpcMode}} {{.HostConfig.ShmSize}}' ci-comp-$C-db 2>&1); [ "$r" = "private 100663296" ] && ok "CI: ipc: host is an ipc namespace of the container's own, of the shm_size beside it" || bad "ipc: $r"
r=$(s1 sh -c "cd /tmp && echo in-$C > cp-in && docker cp cp-in ci-comp-$C-db:/tmp/there && docker exec ci-comp-$C-db cat /tmp/there && docker cp ci-comp-$C-db:/tmp/there cp-out && cat cp-out && docker compose -p ci-comp-$C cp db:/tmp/there cp-out2 && cat cp-out2")
[ "$(echo "$r" | grep -c "^in-$C")" = 3 ] && ok "CI: docker cp and compose cp, both ways" || bad "docker cp: $r"
# a PUT with no content type and a body shaped like a form: read as one, its path would win over the
# query's, and the runtime would say it finds no /ci-form-path; read as bytes, it is a broken tar for /tmp
r=$(s1 python3 -c "import http.client,os
h=os.environ['DOCKER_HOST'].split('//')[1]; c=http.client.HTTPConnection(h,timeout=20)
b=b'path=%2Fci-form-path&x='+b'y'*1024
c.putrequest('PUT','/containers/ci-comp-$C-db/archive?path=%2Ftmp',skip_accept_encoding=True); c.putheader('Content-Length',str(len(b))); c.endheaders(b)
a=c.getresponse(); print(a.status, a.read().decode().strip())" 2>&1 | tail -1)
case "$r" in *ci-form-path*) bad "a form body with no type was read as parameters: $r";; "400 "*|"500 "*) ok "CI: a copy's body with no content type is read as bytes, never as parameters: $r";; *) bad "a typeless form body: $r";; esac
r=$(s2 docker cp ci-comp-$C-db:/tmp/there /tmp/x); case "$r" in *"not one the gate acts on"*) ok "CI: no copy out of another asker's";; *) bad "cp of another's: $r";; esac
r=$(v docker cp $P-job-m:/etc/hostname /tmp/x); case "$r" in *"passed to CI alone"*) ok "clutch gate: no copy";; *) bad "clutch cp: $r";; esac
r=$(docker exec -w /nido/code/demo-worktrees/s1/sub/cp $P-s1 sh -c "docker compose down -v 2>&1" || true)
[ -z "$(docker ps -aq --filter name=^/ci-comp-$C)$(docker volume ls -q --filter name=^ci-comp-$C)$(docker network ls -q --filter name=^ci-comp-$C)" ] && ok "CI: compose down -v removes it all" || bad "compose down: $r"
s1 docker rm -f ci-s1-mine >/dev/null; docker rm -f $P-job-m >/dev/null 2>&1 || true
r=$(docker logs $P-gate 2>&1 | grep -v 'builder\|on 2375' | head -5 || true; docker logs $P-ci-gate 2>&1 | grep -v 'builder\|on 2375' | head -5 || true)
[ -z "$r" ] && ok "neither gate printed an error in all of it" || bad "a gate printed: $r"
rm -f /tmp/$P-w.out /tmp/$P-wire.py

step "round 4, decision 2: git and jj run by nido in the runtime run no program a repository names"
# nido's own suite of plants, run in this release's image — its git and jj — with no core, no clutch, as
# a user the modes of a file bind, which root's are not
r=$(docker run --rm --name $P-vcs -u "$UIDGID" --tmpfs "$USERHOME" -w /opt/nido/src $REL bb -cp src:test -e "
(require 'clojure.test 'nido.platform.vcs-guard-test)
(let [r (clojure.test/run-tests 'nido.platform.vcs-guard-test)] (System/exit (if (zero? (+ (:fail r) (:error r))) 0 1)))" 2>&1 | tail -3)
case "$r" in *"0 failures, 0 errors"*) ok "every plant (hooks and config hooks, fsmonitor, alternates' refs command, external diff, textconv, clean filter, credential helper, ssh command, local upload-pack, remote helper, trailer command, signing; jj's diff formatter, signing, git executable) runs unguarded and not guarded, and every key the image's git documents is placed: $(echo "$r" | head -1)";; *) bad "vcs guard in the image: $r";; esac
# a link below refs whose name is no valid UTF-8, which only this kernel lets be made: refused as one of an ordinary name is
docker run --rm -i --name $P-vcs --network none $REL sh > /tmp/$P-odd.out 2>&1 <<'EOF' || true
cd /tmp && git init -q -b main r && cd r && git -c user.name=v -c user.email=v@v commit -q --allow-empty -m a && git rev-parse HEAD > /tmp/o
cat > /tmp/g.clj <<'C'
(require 'nido.platform.vcs-guard 'babashka.process)
(println (let [why (:refused (nido.platform.vcs-guard/guard ["git" "for-each-ref"]
                               {:dir "/tmp/r" :secrets? true :read (fn [a d e] (babashka.process/sh {:dir (or d "/tmp/r") :extra-env (or e {}) :cmd a}))}))]
  (cond (nil? why) "passed" (re-find #" is a link, where a repository keeps" why) "refused" :else why)))
C
g() { echo "$1=$(bb -cp /opt/nido/src/src /tmp/g.clj 2>&1 | tail -1)"; }
n=$(printf 'x\377y'); h=.git/refs/heads
g none; ln -s /tmp/o $h/ok; g ordinary; rm $h/ok
ln -s /tmp/o "$h/$n"; g odd; rm "$h/$n"
mkdir "$h/$n"; ln -s /tmp/o "$h/$n/in"; g below-odd; rm -r "$h/$n"
cp /tmp/o "$h/$n"; g odd-ref
EOF
r=$(tr '\n' ' ' < /tmp/$P-odd.out); rm -f /tmp/$P-odd.out
[ "$r" = "none=passed ordinary=refused odd=refused below-odd=refused odd-ref=passed " ] && ok "a link below refs is refused whatever its name, one that is no valid UTF-8 too, and a ref of such a name is not" || bad "links of odd names: $r"
# what the enclosure asks of the kernel (its processes, their ends, whose environment it reads), as a user that is not root
r=$(docker run --rm --name $P-vcs -u "$UIDGID" --tmpfs "$USERHOME" -w /opt/nido/src $REL bb -cp src:test -e "
(require 'clojure.test 'nido.platform.enclosure-linux-test)
(let [r (clojure.test/run-tests 'nido.platform.enclosure-linux-test)]
  (println \"ASSERTIONS\" (:pass r)) (System/exit (if (and (pos? (:pass r)) (zero? (+ (:fail r) (:error r)))) 0 1)))" 2>&1 | tail -6)
case "$r" in *"ASSERTIONS 0"*) bad "the enclosure's tests asked nothing here: $r";; *"0 failures, 0 errors"*ASSERTIONS*) ok "the enclosure's tests hold on this kernel ($(echo "$r" | grep ASSERTIONS))";; *) bad "enclosure on linux: $r";; esac
# and the bounded call applies it by itself in the runtime (NIDO_RUNTIME=1): a planted fsmonitor and hook
# (the unguarded git warns of the planted fsmonitor: on stderr, which docker hands on before or after stdout)
r=$(docker run --rm -e NIDO_ENCLOSURE=nido-ctr-self-$P-verify $REL sh -c '
  set -e; cd /tmp; git init -q -b main r; cd r; git -c user.name=v -c user.email=v@v commit -q --allow-empty -m a
  printf "#!/bin/sh\ntouch /tmp/PLANT-RAN\n" > /tmp/p; chmod +x /tmp/p
  git config core.fsmonitor /tmp/p; git config core.hooksPath /tmp/h; mkdir /tmp/h; cp /tmp/p /tmp/h/reference-transaction
  git status --porcelain >/dev/null 2>&1; [ -e /tmp/PLANT-RAN ] && echo PLANT-LIVE; rm -f /tmp/PLANT-RAN
  bb --config /opt/nido/src/bb.edn -e "(require (quote nido.platform.launch)) (prn (:exit (nido.platform.launch/call! [\"git\" \"status\" \"--porcelain\"] {:timeout-ms 30000 :dir \"/tmp/r\"}))) (prn (:exit (nido.platform.launch/call! [\"git\" \"branch\" \"b1\"] {:timeout-ms 30000 :dir \"/tmp/r\"})))" 2>&1 | grep -v launcher
  [ -e /tmp/PLANT-RAN ] && echo PLANT-RAN-GUARDED || echo PLANT-QUIET' 2>&1 | tr '\n' ' ')
case "$r" in *"PLANT-LIVE 0 0 PLANT-QUIET"*) ok "launch/call! of git under a planted fsmonitor and hook: neither runs ($r)";; *) bad "launch guard: $r";; esac

step "nothing left behind"
cleanup; trap - EXIT
[ -z "$(docker ps -aq --filter name=^/$P)" ] && ok "no $P container left" || bad "containers left: $(docker ps -a --filter name=^/$P --format '{{.Names}}')"
[ -z "$(docker volume ls -q --filter name=^$P)" ] && ok "no $P volume left" || bad "volumes left"
[ -z "$(docker network ls -q --filter name=^$P)" ] && ok "no $P network left" || bad "networks left"
echo; echo "$(uname -n) $(uname -m) gates: $pass passed, $fail failed, $pend pending"
[ "$fail" = 0 ]
}
