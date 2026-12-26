#!/bin/sh
# the run's first line names the tree it runs on (dev/runtime/tree-id.sh; TREE_ROOT, else SRC, else this script's checkout, else $PWD)
_tr=${TREE_ROOT:-${SRC:-$(cd "$(dirname "$0")/../.." 2>/dev/null && pwd)}}; [ -f "$_tr/dev/runtime/tree-id.sh" ] || _tr=$PWD
if [ -f "$_tr/dev/runtime/tree-id.sh" ]; then . "$_tr/dev/runtime/tree-id.sh"; tree_line "$_tr"; else echo "tree unknown (no dev/runtime/tree-id.sh under $_tr)"; fi
. "$_tr/dev/runtime/images.sh"  # image_build, image_failed
# Phonehome over ssh from nido's runtime, verified on one machine, in throwaway resources all named
# nido-<C>* (C, default build-p): the runtime image built from resources/runtime as
# nido-<C>-runtime, volumes nido-<C>-{secrets,machine,cache}.
#
# Every machine:
#   - the image's ssh, scp and ssh-keygen work as a uid the image names no passwd entry for (4242,
#     as the Mac's 501 is), and as one it does (1000) and root — nss_wrapper (nido-nss) for the
#     command alone, /etc/passwd left the image's;
#   - the command phonehome runs on a remote whose machine directory is its runtime's volume, run here by
#     this machine's own shell: on the image of the core that keeps its home there, reading an outbox and
#     deleting from it, and refused naming the volume where no core does;
#   - the image's entrypoint (nido-home) copies the claude volume's nido-claude.json to a container's
#     own ~/.claude.json, where it has none;
#   - `nido runtime:secret:put` keeps an ssh key loadable (its final newline), and an ssh config
#     kept as nido-ssh-config resolves a host alias for phonehome's argv (`ssh -G`, no network).
# With REMOTE=<ssh host> (run it where that host is the mothership's remote — the Mac, REMOTE=devbox):
#   - a mothership-like clutch of the runtime — its home on a machine volume whose clutches.edn lists
#     REMOTE twice under :remotes, once as a plain machine directory (/tmp/nido-<C>/machine there)
#     and once as that machine's runtime volume nido-<C>-machine — runs the :phonehome source's
#     poll (nido.coordinator.source.phonehome/poll-once!, what its intake runs each pass) as this
#     machine's uid, HOME a tmpfs of its own, the ssh config, key and known hosts on its secrets
#     volume (carried in by value on stdin from ~/.ssh: KEY, default ~/.ssh/id_ed25519, and the
#     known-hosts lines `ssh-keygen -F` finds for the host's HostKeyAlias or HostName);
#   - each seeded message is emitted, acknowledged into the home's received/, and deleted from its
#     remote outbox; a second pass emits nothing.
# Never prints a key or token. Removes everything it made on both machines (KEEP=1 leaves it).
# Run from the checkout: sh dev/runtime/verify-phonehome.sh   [REMOTE=devbox [REMOTE_HOSTNAME=<addr>]] [C=build-d]
set -eu
cd "$(dirname "$0")/../.."
{ # read whole before any of it runs
C=${C:-build-p}
P=nido-$C
IMG=${IMG:-$P-runtime:latest}
REMOTE=${REMOTE:-}
RIMG=${RIMG:-nido-runtime:latest}   # an image REMOTE holds, for its stand-in core
KEY=${KEY:-$HOME/.ssh/id_ed25519}
UID_=$(id -u); GID_=$(id -g)
RDIR=/tmp/nido-$C
pass=0; fail=0; skipped=0
ok()  { pass=$((pass+1)); echo "  PASS  $*"; }
bad() { fail=$((fail+1)); echo "  FAIL  $*"; }
step() { STEP="$*"; echo; echo "== $*"; }

cleanup() {
  [ "${KEEP:-}" = 1 ] && { echo "KEEP=1: left $P-* in place"; return 0; }
  [ -n "${SNAP:-}" ] && rm -rf "$SNAP"
  docker rm -f $P-far-core >/dev/null 2>&1 || true
  docker volume rm -f $P-secrets $P-machine $P-cache $P-claude $P-far >/dev/null 2>&1 || true
  docker image rm -f "$IMG" >/dev/null 2>&1 || true
  if [ -n "$REMOTE" ]; then
    ssh -o BatchMode=yes "$REMOTE" "rm -rf '$RDIR'; docker rm -f $P-far-core >/dev/null 2>&1; docker volume rm -f $P-machine >/dev/null 2>&1 || true" || true
  fi
}
trap 'e=$?; [ -n "${DONE:-}" ] || { echo; echo "  FAIL  died (exit $e) at the step: ${STEP:-before the first}"; }; cleanup' EXIT

# a container of the image as uid:gid $1, HOME a tmpfs of its own as in every container of the runtime
as() { u=$1; shift; docker run --rm -u "$u" --tmpfs "/nido/user:uid=${u%%:*},gid=${u##*:},mode=0755,exec" "$IMG" sh -c "$*"; }

step "the runtime image, as $IMG"
if image_build --label nido.build=$P -t "$IMG" resources/runtime; then ok "built $(uname -m)"; else image_failed "$IMG"; exit 1; fi

step "ssh as a uid with no passwd entry, with one, and root"
for u in 4242:4242 1000:1000 0:0; do
  out=$(as $u 'ssh -o BatchMode=yes -o ConnectTimeout=3 -p 1 127.0.0.1 true 2>&1; echo "/$(getent passwd $(id -u) >/dev/null && echo named || echo unnamed)"' || true)
  case "$out" in
    *"No user exists"*) bad "ssh as $u: $out" ;;
    *"Connection refused"*) ok "ssh as $u reaches the network (${out##*/} in /etc/passwd)" ;;
    *) bad "ssh as $u: $out" ;;
  esac
done
out=$(as 4242:4242 'ssh-keygen -q -t ed25519 -N "" -f /nido/user/k && ssh-keygen -y -f /nido/user/k >/dev/null && echo keygen-ok; scp -V 2>&1 | head -1 >/dev/null; scp -o BatchMode=yes -P 1 /nido/user/k.pub 127.0.0.1:/x 2>&1 | head -1' || true)
case "$out" in keygen-ok*refused*) ok "ssh-keygen and scp as 4242" ;; *) bad "ssh-keygen/scp as 4242: $out" ;; esac
out=$(as 4242:4242 'grep -c "^nido:" /etc/passwd; test -w /etc/passwd && echo writable || echo read-only')
[ "$out" = "0
read-only" ] && ok "/etc/passwd is the image's, unwritable" || bad "/etc/passwd: $out"

step "the entrypoint gives each container its own ~/.claude.json (nido-home)"
out=$(as 4242:4242 'test -e /nido/user/.claude.json && echo present || echo absent')
[ "$out" = absent ] && ok "no claude volume: no ~/.claude.json made" || bad "without the volume: $out"
docker volume create $P-claude >/dev/null
docker run --rm -u 0 -v $P-claude:/c --entrypoint sh "$IMG" -c 'echo "{\"carried\":1}" > /c/nido-claude.json && chown -R 4242:4242 /c'
claude_in() { docker run --rm -u 4242:4242 --tmpfs "/nido/user:uid=4242,gid=4242,mode=0755,exec" -v $P-claude:/nido/user/.claude "$IMG" sh -c "$1"; }
out=$(claude_in 'cat /nido/user/.claude.json; echo "{}" > /nido/user/.claude.json')
[ "$out" = '{"carried":1}' ] && ok "copied from the claude volume's nido-claude.json at start" || bad "copy: $out"
out=$(claude_in 'cat /nido/user/.claude.json')
[ "$out" = '{"carried":1}' ] && ok "a container's own copy is its own: the next starts from the carried file again" || bad "second: $out"
out=$(docker run --rm -u 4242:4242 --tmpfs "/nido/user:uid=4242,gid=4242,mode=0755,exec" -v $P-claude:/nido/user/.claude "$IMG" sh -c 'echo x' 2>&1)
[ "$out" = x ] && ok "the command runs as given, its output its own" || bad "command: $out"

step "the ssh credentials on a secrets volume"
docker volume create $P-secrets >/dev/null; docker volume create $P-machine >/dev/null; docker volume create $P-cache >/dev/null
docker run --rm -u 0 -v $P-secrets:/nido/secrets -v $P-machine:/nido/machine -v $P-cache:/nido/cache "$IMG" sh -c \
  "mkdir -p /nido/cache/m2 /nido/cache/gitlibs /nido/cache/deps.clj /nido/machine/homes/$C && chown -R $UID_:$GID_ /nido/secrets /nido/machine /nido/cache && chmod 700 /nido/secrets"
# nido's source: one snapshot of this checkout, copied again into each container (bb writes beside
# its bb.edn) — a snapshot, so an edit made meanwhile in the checkout is never read half-written
SNAP=$(mktemp -d)
tar cf - --exclude=./.jj --exclude=./.cpcache . | (cd "$SNAP" && tar xf -)
SRC="-v $SNAP:/src:ro"
CACHE="--mount type=volume,src=$P-cache,dst=/nido/user/.m2,volume-subpath=m2 --mount type=volume,src=$P-cache,dst=/nido/user/.gitlibs,volume-subpath=gitlibs --mount type=volume,src=$P-cache,dst=/nido/user/.deps.clj,volume-subpath=deps.clj"
nido_in() { # a mothership-like role container of clutch $C, running `$1` (sh) with nido's source at /w
  docker run --rm -i -u "$UID_:$GID_" --tmpfs "/nido/user:uid=$UID_,gid=$GID_,mode=0755,exec" $CACHE $SRC \
    -e NIDO_RUNTIME=1 -e NIDO_SECRETS=/nido/secrets -e NIDO_MACHINE=/nido/machine -e NIDO_HOME=/nido/machine/homes/$C \
    -e NIDO_ENCLOSURE=$P-intake-probe \
    -v $P-secrets:/nido/secrets -v $P-machine:/nido/machine "$IMG" \
    sh -c "mkdir -p /tmp/w && cp -a /src/. /tmp/w/ && cd /tmp/w && $1"
}
put() { nido_in "bb nido:runtime:secret:put $1 >/dev/null"; }
# a test key made in a container: never the person's, and never printed
TK=$(docker run --rm "$IMG" sh -c 'ssh-keygen -q -t ed25519 -N "" -C nido-verify -f /tmp/k >/dev/null && cat /tmp/k')
printf '%s\n' "$TK" | put nido-ssh-key && unset TK
printf 'Host far-alias\n  HostName 192.0.2.7\n  User farer\n  Port 2222\n' | put nido-ssh-config
out=$(docker run --rm -u "$UID_:$GID_" --tmpfs "/nido/user:uid=$UID_,gid=$GID_,mode=0755,exec" -v $P-secrets:/nido/secrets "$IMG" sh -c \
  'ssh-keygen -y -f /nido/secrets/nido-ssh-key >/dev/null && echo key-loads; stat -c %a /nido/secrets/nido-ssh-key')
[ "$out" = "key-loads
600" ] && ok "the key carried in by stdin loads, 0600" || bad "carried key: $out"
out=$(nido_in 'bb -e "$(cat)"' 2>&1 <<'CLJ' || true
(require '[nido.platform.phonehome :as p] '[babashka.process :as proc])
(let [a (p/ssh-argv "far-alias" "true")]
  (println (pr-str a))
  (proc/shell (concat ["ssh" "-G"] (rest (butlast a)))))
CLJ
)
case "$out" in
  *'"-F" "/nido/secrets/nido-ssh-config"'*) ok "phonehome's argv names the clutch's ssh config" ;;
  *) bad "argv: $(echo "$out" | head -3)" ;;
esac
echo "$out" | grep -qx "hostname 192.0.2.7" && echo "$out" | grep -qx "user farer" && echo "$out" | grep -qx "port 2222" \
  && ok "the host alias resolves from the config (hostname, user, port)" || bad "ssh -G: $(echo "$out" | grep -E '^(hostname|user|port) ' | tr '\n' ' ')"
echo "$out" | grep -qx "identityfile /nido/secrets/nido-ssh-key" && ok "the clutch's key is the identity" || bad "identityfile not the clutch's"

step "the command for a remote whose machine directory is its runtime's volume"
docker volume create $P-far >/dev/null
docker run --rm -u 0 -v $P-far:/nido/machine --entrypoint sh "$IMG" -c \
  'mkdir -p /nido/machine/homes/far/phonehome/outbox && echo "{:id \"m1\"}" > /nido/machine/homes/far/phonehome/outbox/m1.edn'
remote_command() { printf '%s' "$1" > "$SNAP/.remote-script"; nido_in 'bb -e "$(cat)"' 2>/dev/null <<CLJ | sed -n 's/^COMMAND //p'
(require '[nido.platform.phonehome :as p])
(println "COMMAND" (p/remote-command {:host "x" :machine "/nido/machine" :volume "$P-far"} (slurp "/src/.remote-script")))
CLJ
}
read_=$(remote_command 'for f in /nido/machine/homes/*/phonehome/outbox/*.edn; do cat "$f"; done')
out=$(sh -c "$read_" 2>&1) && bad "answered with no core on the volume: $out" || {
  case "$out" in *"no nido core here keeps its home on volume $P-far"*) ok "with no core on the volume it fails, naming it" ;; *) bad "no core: $out" ;; esac; }
docker create --name $P-far-core --label nido.role=core -v $P-far:/nido/machine "$IMG" true >/dev/null
out=$(sh -c "$read_" 2>&1); [ "$out" = '{:id "m1"}' ] && ok "reads the outbox on the image of the core that keeps its home there, stopped or not" || bad "read: $out"
gone=$(remote_command 'rm /nido/machine/homes/far/phonehome/outbox/m1.edn')
sh -c "$gone" && [ -z "$(sh -c "$(remote_command 'ls /nido/machine/homes/far/phonehome/outbox')")" ] \
  && ok "and deletes a message there" || bad "the message is still in the outbox"

if [ -n "$REMOTE" ]; then
  step "a mothership-like clutch's intake fetches $REMOTE's outboxes over ssh"
  [ -r "$KEY" ] || { bad "no key at $KEY"; exit 1; }
  # the person's ssh setup for REMOTE as the runtime needs it: the resolved host, user and port,
  # never a path of this host's
  G=$(ssh -G "$REMOTE")
  # REMOTE_HOSTNAME: an address the runtime's network reaches, where the host's own resolution
  # picks one it does not (a direct link OrbStack's VM does not route; its Tailscale name it does)
  hn=${REMOTE_HOSTNAME:-$(echo "$G" | awk '$1=="hostname"{print $2}')}; us=$(echo "$G" | awk '$1=="user"{print $2}')
  po=$(echo "$G" | awk '$1=="port"{print $2}'); ka=$(echo "$G" | awk '$1=="hostkeyalias"{print $2}')
  { echo "Host $REMOTE"; echo "  HostName $hn"; echo "  User $us"; echo "  Port $po"; [ -n "$ka" ] && echo "  HostKeyAlias $ka"; } | put nido-ssh-config
  put nido-ssh-key < "$KEY"
  ssh-keygen -F "${ka:-$hn}" 2>/dev/null | grep -v '^#' | put nido-ssh-known-hosts || true
  # seed: a plain machine directory and the remote runtime's machine volume, one message each
  ID1="vp-plain-$$-$(date +%s)"; ID2="vp-vol-$$-$(date +%s)"
  msg() { printf '{:id "%s" :kind :defect :body "# Defect: verify %s\\nline two" :origin "far" :sent-at "2026-12-19T00:00:00Z"}' "$1" "$1"; }
  msg "$ID1" | ssh -o BatchMode=yes "$REMOTE" "mkdir -p $RDIR/machine/homes/far/phonehome/outbox && cat > $RDIR/machine/homes/far/phonehome/outbox/$ID1.edn"
  msg "$ID2" | ssh -o BatchMode=yes "$REMOTE" "docker volume create $P-machine >/dev/null && docker create --name $P-far-core --label nido.role=core -v $P-machine:/nido/machine $RIMG true >/dev/null && docker run --rm -i -u 0 -v $P-machine:/nido/machine --entrypoint sh $RIMG -c 'mkdir -p /nido/machine/homes/far/phonehome/outbox && cat > /nido/machine/homes/far/phonehome/outbox/$ID2.edn'"
  nido_in "cat > /nido/machine/clutches.edn" <<EOF
{:mothership "$C" :clutches [{:name "$C" :band [18890 18899]}]
 :remotes [{:host "$REMOTE" :machine "$RDIR/machine"}
           {:host "$REMOTE" :machine "/nido/machine" :volume "$P-machine"}]}
EOF
  poll() { nido_in 'bb -e "$(cat)"' 2>&1 <<'CLJ' || true
(require '[nido.coordinator.source.phonehome :as s])
(let [got (atom [])]
  (s/poll-once! {:type :phonehome} (fn [e] (swap! got conj e) :ok))
  (doseq [e @got] (println "EMITTED" (:id e) "|" (:title e))))
CLJ
  }
  out=$(poll)
  echo "$out" | grep -q "EMITTED $ID1 | verify $ID1" && ok "fetched from the plain machine directory, emitted with its title" || bad "plain: $(echo "$out" | tail -3)"
  echo "$out" | grep -q "EMITTED $ID2 " && ok "fetched from the remote runtime's machine volume" || bad "volume: $(echo "$out" | tail -3)"
  echo "$out" | grep -q "No user exists" && bad "ssh refused the uid" || true
  rec=$(nido_in "ls /nido/machine/homes/$C/phonehome/received/; ls /nido/machine/homes/$C/phonehome/inbox/ 2>/dev/null | wc -l")
  echo "$rec" | grep -q "$ID1.edn" && echo "$rec" | grep -q "$ID2.edn" && [ "$(echo "$rec" | tail -1 | tr -d ' ')" = 0 ] \
    && ok "both acknowledged into received/, the inbox empty" || bad "home: $rec"
  left=$(ssh -o BatchMode=yes "$REMOTE" "ls $RDIR/machine/homes/far/phonehome/outbox/ | wc -l; docker run --rm -u 0 -v $P-machine:/nido/machine --entrypoint sh $RIMG -c 'ls /nido/machine/homes/far/phonehome/outbox/ | wc -l'")
  [ "$(echo $left)" = "0 0" ] && ok "deleted from both remote outboxes" || bad "left on $REMOTE: $(echo $left)"
  out=$(poll)
  echo "$out" | grep -q EMITTED && bad "a second pass emitted again" || ok "a second pass emits nothing"
else
  step "a mothership-like clutch's intake fetches a remote's outboxes over ssh"
  skipped=1; echo "  SKIPPED  the whole fetch over ssh: no REMOTE names a host to fetch from (REMOTE=<ssh host>)"
fi

DONE=1; echo; echo "verify-phonehome: $pass passed, $fail failed, $skipped part(s) skipped ($(uname -m))"
[ $fail = 0 ]
exit $?
}
