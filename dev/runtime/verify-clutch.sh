#!/bin/sh
# the run's first line names the tree it runs on (dev/runtime/tree-id.sh; TREE_ROOT, else SRC, else this script's checkout, else $PWD)
_tr=${TREE_ROOT:-${SRC:-$(cd "$(dirname "$0")/../.." 2>/dev/null && pwd)}}; [ -f "$_tr/dev/runtime/tree-id.sh" ] || _tr=$PWD
if [ -f "$_tr/dev/runtime/tree-id.sh" ]; then . "$_tr/dev/runtime/tree-id.sh"; tree_line "$_tr"; else echo "tree unknown (no dev/runtime/tree-id.sh under $_tr)"; fi
. "$_tr/dev/runtime/images.sh"  # image_build, image_failed
# Step B of nido in the runtime, verified on one machine, in a throwaway clutch whose containers,
# volumes and networks are all named nido-build-b*:
#   the clutch comes up from nothing as containers (gate, core, intake, dashboard, cli), again as a
#   no-op, and its core serves; the dashboard answers on its published port and reloads a Surface
#   namespace from a checkout on the code volume; `nido core:status` answers from the host through
#   the forwarding CLI; a turn-like Job opened from the cli — which reaches no runtime, so through the
#   core — runs bb nido:design:check, whose fukan reading is a Job of its own; core:upgrade to a second
#   image while a long Job runs passes its gate and the new core takes the Job back and records it; a
#   broken release fails the gate and the previous core serves again; the desk reads an effect from
#   the cli container; a carried credential lands in the file backend; nothing is left behind.
# Review round 1 adds: the CI gate on a network of its own; the control socket and the secrets on
# volumes only the clutch's own containers mount (a Job sees neither); a token-less or forged
# runtime command on the core's socket refused; an upgrade cut off — by a kill between its stop and
# its next start — put back, by the next bring-up and by an upgrader in recover mode; a bring-up
# run while an upgrade runs leaves the upgrade its own; the runtime's builder refusing host
# networking (a machine setting the gate cannot enforce).
# Review round 2 adds: every container runs its image by content id, and retagging a release's tag
# changes nothing that runs or starts; the dashboard acts only for a holder of the clutch's key
# (a Job reaches its port but not the key, and is refused), and reloads only Surface from the
# clutch's own checkout; an upgrade cut off at each point — recorded and not yet stopped, set aside,
# the new release run under the name, the core itself set aside (put back by intake), a role gone
# altogether, a stale -prev left by a decided one — is put back; a session verb on another's
# session, and a landing naming anything but a commit, asked on core.sock are refused; a landing
# asked of the core works in the clutch's checkout whatever the asker names; old release images are
# pruned, never the one that runs.
# Review round 3 adds: the clutch's own containers (core, intake, dashboard, cli, gates) load bb's
# jars from their image alone, never the cache volume's ~/.m2 a Job writes; an upgrade replaces
# the gate and the CI gate once the new release serves, and a running Job outlives it; a landing
# asked of the core builds a clean export of origin's main — the checkout's uncommitted and
# snapshotted edits are not in the image it runs, nor in what a Surface-only landing reloads —
# and a commit main does not hold upgrades nothing; a reload reads an upgrade's export alone.
# Review round 4 adds (decisions 1, 2, 5): an upgrade onto an image takes it by its content id
# alone — a tag is refused; no upgrade or landing replaces a gate, and the person replaces both from
# the runtime's host (nido:runtime:gates:replace in a bootstrap container), never from inside the
# clutch; a landing builds nido's main as fetched from the URL the release carries into the store
# on the control volume — a tampered checkout (its origin pointed at a repository of a Job's, its
# working copy edited) and a tampered projects registry change nothing it builds; a cut-off
# upgrade is recovered by the core, and a cut-off core by intake, which starts no upgrader.
# Review round 5 adds (decision 1): with the runtime image's tag and both its external bases' names
# retagged onto a planted image — the base names by CI through the CI gate, the runtime image's tag
# as a BuildKit build of CI's may name its output inside /grpc, which no gate reads — a gate replace
# from a checkout still builds the true bases (pulled by their pinned digests, the release FROM the
# runtime image's content id): nothing of the plant reaches the gates. And (decision 3) intake mounts
# neither the secrets nor the control volume (but its images/), which the core does.
# The rebase onto main adds: an upgrade that fails and puts the core back, but not an intake that
# serves, reads FAILED, names intake and the way out, and never says restored; with the cause lifted,
# that way out works. It costs the ten minutes an upgrade gives intake.
# And, about 40 minutes: a new core that takes connections and never answers, on its command socket or
# on its read socket alone, is given up within its serving limit and the old release serves again; an
# upgrader killed with a new core present that does not serve is recovered by that core's own look, the
# one at each start where it ends over and over, the five-minute one where it stays up; the command
# CLAUDE.md names for a core that never reaches its own code, given by hand; and an upgrader past its
# own limit (170s in a release built for it) ends by itself, and what it had set aside is put back.
# The rebase onto 95960ad7b728 adds: the readings' engine runs in the core's container, at the log's
# end and with no failure, in the first core and again in the one an upgrade puts there.
# Layer 13 adds: the readings' data is made beside the running core, by a container of the new release, one more
# after a maker that was killed; another upgrade goes live meanwhile and is not taken back; the core restarted
# meanwhile; a new core judged by its own words, never those of the one before it; a release that can make no
# data stops nothing, and goes live only when asked for without.
# Run from the checkout: sh dev/runtime/verify-clutch.sh   (KEEP=1 leaves everything up)
# PART=A or PART=B runs one half, each on a clutch of its own it brings up and takes down: B is the releases that do
# not serve, the upgrades cut off by them and the readings' data; A is all the rest. Without PART it is the whole.
# Names after it, with PART=B, run those of its steps alone, between the same set-up and teardown:
#   PART=B sh dev/runtime/verify-clutch.sh together silent
# One of: broken unserved mute mute-reads cut-ends cut-mute by-hand limit readings together maker-killed core-restarted
# silent no-data. Every step left out is named NOT RUN at the end, and the last line says it was no whole run.
# FUKAN_SRC names the fukan pin to copy into the code volume (default ~/Code/fukan-pin, else ~/Code/fukan).
set -eu
cd "$(dirname "$0")/../.."
{ # read whole before any of it runs
case "${PART:-}" in ""|A|B) ;; *) echo "PART is A, B or nothing, not $PART"; exit 2;; esac
part() { [ -z "${PART:-}" ] || [ "$PART" = "$1" ]; }
ONLY="$*"; NOTRUN=
[ -z "$ONLY" ] || [ "${PART:-}" = B ] || { echo "steps are named with PART=B alone"; exit 2; }
for s in $ONLY; do case " broken unserved mute mute-reads cut-ends cut-mute by-hand limit readings together maker-killed core-restarted silent no-data " in
  *" $s "*) ;; *) echo "PART=B has no step $s"; exit 2;; esac; done
needs() { [ -z "$ONLY" ] && return 0; for _n in "$@"; do case " $ONLY " in *" $_n "*) return 0;; esac; done; return 1; }   # whether one of these steps is run
# a step of part B, by its name and its heading: begun, or noted as left out
asked() { if needs $1; then shift; step "$*"; else NOTRUN="$NOTRUN $1"; _n=$1; shift; echo "  NOT RUN  $_n: $*" >> $T/not-run; return 1; fi; }
C=${C:-build-b}
P=nido-$C
UIDGID="$(id -u):$(id -g)"
PORT=${PORT:-18899}
R1=nido:${C}1
R2=nido:${C}2
RX=nido:$C-broken
RXD=nido:$C-broken-dash
RXN=nido:$C-new-op; RXP=nido:$C-newer-op; RXH=nido:$C-held-op
# releases whose core serves nothing, each its own way, and one whose upgrader has a short limit
RXM=nido:$C-mute; RXR=nido:$C-mute-reads; RXE=nido:$C-ends; RXS=nido:$C-short
# releases of layer 13: one whose readings are others, one that never says whether it has them, one that can make none
RXO=nido:$C-other; RXQ=nido:$C-silent; RXU=nido:$C-no-data
VOLS="machine=$P-machine,code=$P-code,claude=$P-claude,cache=$P-cache"
# the zone the clutch runs in: one no host of ours is in, without summer time, so what reads it is seen to
ZONE=Asia/Tokyo; ZSAYS="JST +0900"
FUKAN=${FUKAN_SRC:-$( [ -d "$HOME/Code/fukan-pin" ] && echo "$HOME/Code/fukan-pin" || echo "$HOME/Code/fukan")}
T=$(mktemp -d)
pass=0; fail=0; pend=0
ok()  { pass=$((pass+1)); echo "  PASS  $*"; }
bad() { fail=$((fail+1)); echo "  FAIL  $*"; }
pending() { pend=$((pend+1)); echo "  PENDING  $*"; }
# a suite this script runs, kept whole, red or green, past the scratch it ran in: $LOGS
LOGS=${LOGS:-${TMPDIR:-/tmp}/nido-build-logs}
keep() { # <name> <file>
  mkdir -p "$LOGS" && cp "$2" "$LOGS/$1.log" && echo "  | the whole output: $LOGS/$1.log"; }
step() { STEP="$*"; echo; echo "== $*"; }

# The host edge, as docs/reference/runtime.md's shell function forwards a verb to the clutch's cli container.
nido() { v=$1; shift; docker exec -i "nido-$NIDO_RUNTIME_CLUTCH-cli" bb --config /opt/nido/src/bb.edn "nido:$v" "$@"; }
NIDO_RUNTIME_CLUTCH=$C
# the runtime's raw socket: only ever beside an image named by its content id (round 11, decision 1)
idof() { docker image inspect -f '{{.Id}}' "$1"; }
boot() { _bimg=$(idof "$1"); shift; docker run --rm -v /var/run/docker.sock:/var/run/docker.sock "$_bimg" bb --config /opt/nido/src/bb.edn "$@"; }
probe() { c=$1; shift; docker exec $c bb --config /opt/nido/src/bb.edn /opt/nido/src/dev/runtime/probe.clj "$@" 2>&1 | grep -v "nido launcher"; }
status() { nido core:status 2>&1 | grep -v "nido launcher"; }
# the readings' engine inside the core that runs now: running, at the log's end, with no failure in its
# life, and in this core's words. The clutch's cores all number their processes alike, so whose words
# they are is told from the engine's own file by when the core's container started, not by a pid
engine() { # <which core, in words>
  _from=$(docker inspect -f '{{.State.StartedAt}}' $P-core); _i=0
  while :; do
    _line=$(status | sed -n 's/^readings: *//p')
    _said=$(docker exec -e FROM="$_from" $P-cli bb -e '(let [f (str (System/getenv "NIDO_HOME") "/core/derivation.edn") s (when (.exists (java.io.File. f)) (clojure.edn/read-string (slurp f))) from (.toEpochMilli (java.time.Instant/parse (System/getenv "FROM")))] (println (cond (nil? s) "nothing" (< from (:at s)) "since" :else "before") (str "from=" (:from s "none")) (str "store=" (:store-bytes s "none"))))' 2>/dev/null | tail -1)
    case "$_said/$_line" in since*"/running at "*", 0 behind"*) break;; esac
    _i=$((_i+1)); [ $_i -gt 40 ] && break; sleep 3
  done
  echo "  | readings: $_line · $_said"
  case "$_said" in since*) ok "the readings' engine spoke after $1's container started: the words are its own";; *) bad "the engine's last words are not $1's: ${_said:-unread}";; esac
  case "$_line" in "running at "*", 0 behind"*) ok "it runs in $1, 0 behind the log";; *) bad "the engine in $1: ${_line:-no readings line}";; esac
  case "$_line" in *"last failure"*|*" halted "*) bad "it failed or ran out of memory in $1: $_line";; "") bad "whether it failed in $1 is not known: no readings line";; *) ok "with no failure and no halt for memory";; esac; }

clear_clutch() {
  docker rm -f $P-desk >/dev/null 2>&1 || true
  ids=$(docker ps -aq --filter label=nido.clutch=$C); [ -n "$ids" ] && docker rm -f $ids >/dev/null 2>&1 || true
  # what carries no label of the clutch's goes by its exact name: a prefix is a longer clutch's too
  for x in gate ci-gate signer gate-prev ci-gate-prev signer-prev; do docker rm -f "$P-$x" >/dev/null 2>&1 || true; done
  for v in machine code claude cache ctl secrets signer signer-key; do docker volume rm -f $P-$v >/dev/null 2>&1 || true; done
  docker network rm $P $P-api $P-ci >/dev/null 2>&1 || true
}
cleanup() {
  [ "${KEEP:-}" = 1 ] && { echo "KEEP=1: left up"; return; }
  [ -n "${LOCKER:-}" ] && docker rm -f "$LOCKER" >/dev/null 2>&1 || true
  clear_clutch
  docker image rm $R1 $R2 $RX $RXD $RXH $RXP $RXN $RXM $RXR $RXE $RXS $RXO $RXQ $RXU >/dev/null 2>&1 || true
  for img in ${LANDIMG:-} ${BASEIMG:-} ${COREIMG:-} ${TIMG:-}; do docker image rm $img >/dev/null 2>&1 || true; done
  # each release's anchor (nido-pin:<id>), by the ids recorded as they were built
  for id in ${PIN0:-} ${GPIN:-} ${PIN1:-} ${PIN2:-} ${PINX:-} ${PINXD:-} ${LPIN:-} ${BPIN:-} ${WPIN:-} ${CPIN:-} ${TPIN:-} ${PINXN:-} ${PINXP:-} ${PINXH:-} ${PINXM:-} ${PINXR:-} ${PINXE:-} ${PINXS:-} ${PINXO:-} ${PINXQ:-} ${PINXU:-}; do case "$id" in sha256:*) docker image rm "nido-pin:${id#sha256:}" >/dev/null 2>&1 || true;; esac; done
  docker image rm "nido-census@*" >/dev/null 2>&1 || true
  unplant
  docker image rm nido:$C-gr $P-plant >/dev/null 2>&1 || true
  # the toolchain anchors this run's builds put (the images stay where a tag still names them)
  for id in ${BASEID:-} ${NB:-}; do case "$id" in sha256:*) docker image rm "nido-pin:${id#sha256:}" >/dev/null 2>&1 || true;; esac; done
  rm -rf "$T"
}
# the planted base names go only where they still name the plant: a real pull meanwhile stays
unplant() {
  [ -n "${PLANT:-}" ] || return 0
  for t in eclipse-temurin:21-jdk-noble docker:29.10.2-cli ${BASETAG:-}; do
    [ "$(docker image inspect -f '{{.Id}}' $t 2>/dev/null)" = "$PLANT" ] && docker image rm $t >/dev/null 2>&1 || true
  done
  [ -n "${BASEID:-}" ] && [ -n "${BASETAG:-}" ] && ! docker image inspect $BASETAG >/dev/null 2>&1 && docker tag $BASEID $BASETAG || true
}
trap 'e=$?; [ -n "${DONE:-}" ] || { echo; echo "  FAIL  died (exit $e) at the step: ${STEP:-before the first}${ONLY:+; only these steps were asked for: $ONLY}"; }; cleanup' EXIT

step "images ($(uname -m)): the toolchain, this checkout's release, a second tag of it, a broken one"
t0=$(date +%s)
# the bootstrap's own verb: the toolchain pulled by its pinned digests, the release FROM its content id
bb nido:runtime:image:build :commit ${C}1 > $T/img.out 2>&1 || { image_failed "nido:runtime:image:build" $T/img.out; exit 1; }
BASEID=$(sed -n 's/^built nido-runtime:[0-9a-f]* as \(sha256:[0-9a-f]*\)$/\1/p' $T/img.out | tail -1)
BASETAG=$(sed -n 's/^built \(nido-runtime:[0-9a-f]*\) as sha256:.*$/\1/p' $T/img.out | tail -1)
printf 'FROM %s\nENV NIDO_RELEASE=%s2\n' $R1 $C | image_build --label nido.build=$P -t $R2 - || { image_failed $R2; exit 1; }
# a release whose core cannot start: its JVM reads this before anything of nido's. Its entry namespace stays:
# the readings' data is made of the same release first, and one that cannot make it stops nothing
cat > $T/no-core.clj <<'E'
(ns user)
(when (.contains (str (System/getProperty "sun.java.command")) "nido.core.release run")
  (throw (ex-info "broken on purpose by verify-clutch.sh" {})))
E
printf 'FROM %s\nENV NIDO_RELEASE=%s-broken\nRUN echo %s | base64 -d > /opt/nido/src/resources/user.clj\n' $R1 $C "$(base64 < $T/no-core.clj | tr -d '\n')" \
  | image_build --label nido.build=$P -t $RX - || { image_failed $RX; exit 1; }
# a release whose dashboard cannot start (the rebase carry of main e408cf53: a move that does not serve is put back)
printf 'FROM %s\nENV NIDO_RELEASE=%s-broken-dash\nRUN rm /opt/nido/src/src/nido/ui/server.clj\n' $R1 $C \
  | image_build --label nido.build=$P -t $RXD - || { image_failed $RXD; exit 1; }
ok "$R1, $R2, $RX and $RXD built in $(( $(date +%s) - t0 ))s"
# nido's origin, as these releases carry it (resources/runtime/release.origin): a bare repository on
# the control volume, which a later step fills — not GitHub, so a landing here builds what it holds
# the image verb anchored $R1 as it built it; the build below gives the tag another content, and that
# anchor (nido-pin:<id>) stays: recorded here, removed with the rest
PIN0=$(docker image inspect -f '{{.Id}}' $R1)
for img in $R1 $R2 $RX $RXD; do
  printf 'FROM %s\nRUN printf "/nido/ctl/verify-origin.git\\n" > /opt/nido/src/resources/runtime/release.origin\n' $img \
    | image_build --label nido.build=$P -t $img - || { image_failed "$img, its origin the scratch one"; exit 1; }
done
# what each runs as: its content, never its tag
pin() { docker image inspect -f '{{.Id}}' $1; }
PIN1=$(pin $R1); PIN2=$(pin $R2); PINX=$(pin $RX); PINXD=$(pin $RXD)

# --- what both parts use
A=/nido/ctl/upgrades/aside.edn   # on the control volume, which every role but the Jobs' mounts
# an upgrade builds its runtime image and release with no cached layer (round 6, decision 2): minutes
# no upgrader is there any more: not one that runs, nor one that has ended and is not removed yet, which who looks
# by its name next would take for the next one. LASTUP is the last one seen. One that runs on for twenty minutes, or
# lies there ended for one, is said
LASTUP=
no_upgrader() { _t=$(date +%s); _e=
  while _u=$(docker inspect -f '{{.Id}} {{.State.Status}}' $P-upgrade 2>/dev/null); do
    [ "${_u% *}" = "$LASTUP" ] || { LASTUP=${_u% *}; _e=; }
    case "$_u" in
      *" exited"|*" dead"|*" removing") _e=${_e:-$(date +%s)}
        [ $(( $(date +%s) - _e )) -lt 60 ] || { bad "$P-upgrade has ended and is not removed after 60s: $_u"; return 0; };;
      *) _e=; [ $(( $(date +%s) - _t )) -lt 1200 ] || { bad "$P-upgrade still there after 20 minutes: $_u"; return 0; };; esac
    sleep 0.5; done; }
settled() { docker exec $P-core sh -c "test ! -f $A" 2>/dev/null; }   # a core that cannot be asked has settled nothing
# releases made of the first by editing its source, each its own way
# mute: takes connections on its command socket and answers none, its store never opened; mute-reads:
# the core whole, but its read socket takes connections and answers none; ends: exits before its store,
# over and over. All three first look for a cut-off upgrade, as every core does. short: a release like
# the first, but the upgraders it starts end after 170s: less than the 180s a new core has to serve.
cat > $T/serves-nothing.clj <<'E'
(defn edit! [f a b]
  (let [s (slurp f)]
    (assert (= 2 (count (clojure.string/split s (re-pattern (java.util.regex.Pattern/quote a)) -1))) (str f " does not hold " a " once"))
    (spit f (clojure.string/replace s a b))))
(def core "src/nido/core/release.clj")
(def opens "(try ((req 'nido.core.store/open) (:db ps))")
(defn with-mute! []
  (edit! core "(defn- reaches-runtime?"
         "(defn- mute! [path]
  (java.nio.file.Files/deleteIfExists (java.nio.file.Path/of path (make-array String 0)))
  (let [srv  (doto (java.nio.channels.ServerSocketChannel/open java.net.StandardProtocolFamily/UNIX)
               (.bind (java.net.UnixDomainSocketAddress/of ^String path)))
        kept (atom [])]
    (doto (Thread. ^Runnable (fn [] (loop [] (swap! kept conj (.accept srv)) (recur)))) (.setDaemon true) (.start))
    (println \"stand-in: takes connections and answers none at\" path) (flush)))

(defn- reaches-runtime?"))
(case (first *command-line-args*)
  "mute"       (do (with-mute!) (edit! core opens "(try (do (mute! (:socket ps)) @(promise))"))
  "mute-reads" (do (with-mute!)
                   ;; the call goes on over a line where the read socket is given what it follows too
                   (edit! core "{:store s :socket (:read-socket ps)"
                          "{:store s :socket (do (mute! (:read-socket ps)) (str (:read-socket ps) \".real\"))"))
  "ends"       (edit! core opens "(try (do (println \"stand-in: ends before its store\") (flush) (System/exit 3))")
  ;; one relation more, so none of the stores the others use is its own; its maker waits for $NIDO_HOME/verify-go
  "other"      (do (edit! "src/nido/core/derived.clj" "   :core-closed {:select"
                          "   :verify-closed {:select {:from :ws-state :where `aspects/closed-head?}}\n   :core-closed {:select")
                   (edit! core "\"prepare\" (let [ps (paths)]"
                          "\"prepare\" (let [ps (paths)
                    _ (loop [n 0] (when-not (or (> n 900) (.exists (io/file (:home ps) \"verify-go\"))) (Thread/sleep 1000) (recur (inc n))))]"))
  ;; its engine says what it does into another file, so what the core before it said stands there still
  "silent"     (edit! "src/nido/core/derivation.clj" "f (io/file home \"core\" \"derivation.edn\")\n            text"
                      "f (io/file home \"core\" \"derivation.silent.edn\")\n            text")
  "no-data"    (edit! core "\"prepare\" (let [ps (paths)]"
                      "\"prepare\" (let [ps (do (println \"stand-in: this release makes no data\") (flush) (System/exit 1))]")
  "short"      (edit! "src/nido/platform/runtime.clj" "(* 95 60 1000))" "(* 170 1000))"))
E
# what an image says of its own source is written as it is built (release.Dockerfile): said again of the edited one, or
# the dashboard's move and the readings' data would go by the first release's
cat > $T/says-itself.clj <<'E'
(require 'nido.core.release 'tasks.nido-container)
(nido.core.release/record-release-facts! "/opt/nido/src" nil)
(tasks.nido-container/record-outside-dashboard! "/opt/nido/src")
E
stand_in() { # <kind> <tag>
  printf 'FROM %s\nENV NIDO_RELEASE=%s-%s\nWORKDIR /opt/nido/src\nRUN echo %s | base64 -d > /tmp/e.clj && bb /tmp/e.clj %s && rm /tmp/e.clj\nRUN echo %s | base64 -d > /tmp/r.clj && bb --config bb.edn /tmp/r.clj && rm /tmp/r.clj\n' \
    $R1 $C $1 "$(base64 < $T/serves-nothing.clj | tr -d '\n')" $1 "$(base64 < $T/says-itself.clj | tr -d '\n')" | image_build --label nido.build=$P -t $2 - \
    && ok "$2 built" || { image_failed $2; exit 1; }; }
stand_in other $RXO; PINXO=$(pin $RXO)   # what other readings are, for the data's steps (B) and the dashboard's (A)

step "a clutch that has no container comes up in no zone nobody named, nor in one the image does not know"
clear_clutch
for z in "" "Mars/Olympus"; do
  boot $R1 nido:runtime:up :clutch $C :user $UIDGID :port $PORT :volumes $VOLS ${z:+:zone $z} > $T/up-zone.out 2>&1 && bad "an up with ${z:-no zone} exited 0" || ok "an up with ${z:-no zone} exits non-zero"
  grep -q ":zone \"\$(readlink /etc/localtime" $T/up-zone.out && ok "and says how to name the host's" || bad "it says: $(grep -v launcher $T/up-zone.out | tail -3)"
done
[ -z "$(docker ps -aq --filter label=nido.clutch=$C)$(docker volume ls -q --filter name=$P-)$(docker network ls -q --filter label=nido.clutch=$C)" ] \
  && ok "neither made a container, a volume or a network" || bad "left: $(docker ps -a --filter label=nido.clutch=$C --format '{{.Names}}' | tr '\n' ' ') $(docker volume ls -q --filter name=$P- | tr '\n' ' ') $(docker network ls --filter label=nido.clutch=$C --format '{{.Name}}' | tr '\n' ' ')"
# what a program prints, never TZ alone: with no file for the zone it would read UTC under that name
zone_of() { echo "$(docker exec $1 date '+%Z %z') $(docker exec -w / $1 bb -e '(println (str (java.time.ZoneId/systemDefault)))' 2>/dev/null | tail -1)"; }
in_zone() { for r in core intake dashboard cli; do z=$(zone_of $P-$r); [ "$z" = "$ZSAYS $ZONE" ] && ok "$P-$r runs in $ZONE, its programs and Java alike$1" || bad "$P-$r$1 reads the zone $z"; done; }

step "the clutch comes up from nothing"
clear_clutch
t0=$(date +%s)
boot $R1 nido:runtime:up :clutch $C :user $UIDGID :port $PORT :volumes $VOLS :zone $ZONE > $T/up.out 2>&1 || true
sed 's/^/  | /' $T/up.out | grep -v launcher
for r in gate ci-gate core intake dashboard cli; do
  img=$(docker inspect -f '{{.Config.Image}}' $P-$r 2>/dev/null || echo missing)
  [ "$img" = "$PIN1" ] && ok "$P-$r is created from $PIN1, not the tag $R1" || bad "$P-$r image: $img"
  s=$(docker inspect -f '{{.State.Running}} {{.Config.Hostname}} {{.HostConfig.RestartPolicy.Name}}' $P-$r 2>/dev/null || echo missing)
  case "$s" in "true $P-$r unless-stopped") ok "$P-$r running, hostname $P-$r, restart unless-stopped";; *) bad "$P-$r: $s";; esac
done
nets() { docker inspect -f '{{range $k, $v := .NetworkSettings.Networks}}{{$k}} {{end}}' $1 | tr -s ' ' '\n' | grep . | sort | tr '\n' ' '; }
[ "$(nets $P-core)" = "$P $P-api " ] && [ "$(nets $P-intake)" = "$P $P-api " ] && ok "core and intake on the gate's network" || bad "core $(nets $P-core) intake $(nets $P-intake)"
[ "$(nets $P-dashboard)" = "$P " ] && [ "$(nets $P-cli)" = "$P " ] && [ "$(nets $P-gate)" = "$P-api " ] && ok "dashboard and cli not on it; the gate only on it" || bad "dashboard $(nets $P-dashboard) cli $(nets $P-cli) gate $(nets $P-gate)"
[ "$(nets $P-ci-gate)" = "$P-ci " ] && ok "the CI gate only on the CI network" || bad "ci-gate $(nets $P-ci-gate)"
for r in core intake dashboard cli; do
  m=$(docker inspect -f '{{range .Mounts}}{{.Name}}={{.Destination}} {{end}}' $P-$r)
  case "$m" in *"$P-ctl=/nido/ctl"*"$P-secrets=/nido/secrets"*|*"$P-secrets=/nido/secrets"*"$P-ctl=/nido/ctl"*) ok "$P-$r mounts the control socket's and the secrets' volumes";; *) bad "$P-$r mounts: $m";; esac
done
for r in core intake dashboard cli; do
  docker exec $P-$r sh -c 'test -r /nido/host-cgroup/cgroup.controllers && ! touch /nido/host-cgroup/x 2>/dev/null' \
    && ok "$P-$r reads the runtime's cgroup tree at /nido/host-cgroup, read-only" || bad "$P-$r: /nido/host-cgroup not read-only readable"
done
p=$(docker exec $P-cli bb --config /opt/nido/src/bb.edn -e "(require '[nido.platform.host :as h]) (prn (:pressure (h/read-host {:path \"/nido/machine\"})))" 2>&1 | grep -v launcher | tail -1)
# a runtime whose kernel keeps no PSI (OrbStack's VM) has no pressure for anyone to read
if docker exec $P-cli test -r /nido/host-cgroup/memory.pressure; then
  case "$p" in [0-9]*) ok "admission in the cli reads the runtime's memory pressure there: $p";; *) bad "the cli reads no runtime pressure: $p";; esac
else
  [ "$p" = nil ] && ok "this runtime keeps no PSI (no memory.pressure in its cgroup tree): admission reads none, as in the core" || bad "pressure read where none is kept: $p"
fi
i=0; until docker exec $P-cli sh -c 'test -S /nido/ctl/ctl.sock'; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 1; done
docker exec $P-cli sh -c 'test -S /nido/ctl/ctl.sock' && ok "the core serves its control socket" || bad "no /nido/ctl/ctl.sock"
m=$(docker exec $P-cli sh -c 'stat -c "%a %u" /nido/secrets; ls /nido/secrets >/dev/null 2>&1 && echo listed; nido-keep get ui-key | wc -c | tr -d " "; test -s /nido/secrets/ui-key && echo seen; ln -s /nido/secrets/ui-key /tmp/l && cat /tmp/l 2>/dev/null; rm -f /tmp/l')
[ "$m" = "700 970
64" ] && ok "the secrets are their keeper's (970, 0700): nido-keep hands one out by name, and no path or link opens one" || bad "secrets: $(echo "$m" | sed -E 's/[0-9a-f]{64}/<a key>/' | tr '\n' ' ')"
# the option a Job, a session and a chat are started with is never a role's: under it nido-keep reaches no credential
r=$(docker exec $P-core sh -c 'grep NoNewPrivs /proc/self/status | tr -d "[:space:]"; echo; nido-keep list | grep -c "^ui-key$"' 2>&1 || true)
[ "$r" = "NoNewPrivs:0
1" ] && ok "the core runs without no-new-privileges, and nido-keep answers it" || bad "the core and nido-keep: $r"
# each way a JVM is started where the image is read-only, by a user who owns nothing there: the core's, its setup's and
# the readings' data's. decode-store says its line and exits 2, which shows the JVM and nido's namespaces loaded
for j in "-J--enable-native-access=ALL-UNNAMED -J-Xmx4g -J-XX:G1PeriodicGCInterval=60000" "" "-J--enable-native-access=ALL-UNNAMED -J-Xmx4g"; do
  x=0; r=$(docker run --rm --name $P-ro --read-only --tmpfs /tmp:mode=1777,exec --network none -u 12345:12345 -e HOME=/tmp -w /opt/nido/src $PIN1 clojure $j -M -m nido.core.release decode-store 2>&1) || x=$?
  case "$x $r" in "2 "*"no earlier format"*) ok "a JVM starts from a read-only image: clojure ${j:+$j }-M -m";; *) bad "clojure $j under --read-only exits $x: $(echo "$r" | tail -3)";; esac
done
for r in core intake dashboard cli; do [ "$(docker inspect -f '{{.HostConfig.ReadonlyRootfs}}' $P-$r)" = true ] && ok "$P-$r runs from a read-only image" || bad "$P-$r can write its image"; done
for r in core intake dashboard cli gate ci-gate; do
  m=$(docker inspect -f '{{range .Mounts}}{{.Destination}} {{end}}' $P-$r)
  case "$m" in *"/nido/user/.m2"*) bad "$P-$r mounts the cache volume's ~/.m2: $m";; *) ;; esac
  cp=$(docker exec -w / $P-$r bb --config /opt/nido/src/bb.edn -e "(require '[babashka.classpath :as c]) (println (c/get-classpath))" 2>&1 | grep -v launcher | tail -1)
  outside=$(echo "$cp" | tr ':' '\n' | grep '\.jar$' | grep -v '^/opt/nido/' | head -3)
  n=$(echo "$cp" | tr ':' '\n' | grep -c '\.jar$' || true)
  [ "$n" -gt 0 ] && [ -z "$outside" ] && ! echo "$m" | grep -q '/nido/user/.m2' \
    && ok "$P-$r: bb's $n jars all come from the image (/opt/nido/m2), no ~/.m2 of the cache volume mounted" \
    || bad "$P-$r: jars from outside the image: ${outside:-none read ($cp)}"
done
i=0; until status | grep -q "serving:  yes"; do i=$((i+1)); [ $i -gt 100 ] && break; sleep 3; done
st=$(status); echo "$st" | sed 's/^/  | /'
case "$st" in *"running:  ${C}1"*"serving:  yes"*"reads:    yes"*) ok "the core serves, as ${C}1, $(( $(date +%s) - t0 ))s from nothing";; *) bad "status: $st";; esac
boot $R1 nido:runtime:up :clutch $C :user $UIDGID :port $PORT :volumes $VOLS > $T/up2.out 2>&1 || true
[ "$(grep -c ': running' $T/up2.out)" = 7 ] && ok "up again, no zone named, is a no-op: all seven left running" || bad "up again: $(cat $T/up2.out)"
in_zone ""
boot $R1 nido:runtime:up :clutch $C :user $UIDGID :port $PORT :volumes $VOLS :zone Europe/Paris > $T/up3.out 2>&1 || true
grep -q "$P: zone-kept — it runs in $ZONE, not in Europe/Paris" $T/up3.out && [ "$(grep -c ': running' $T/up3.out)" = 7 ] && ok "an up that names another zone changes nothing and says so" || bad "another zone: $(grep -v launcher $T/up3.out | tail -4)"

step "nido core:status from the host, through the forwarding CLI"
st=$(status)
case "$st" in *"serving:  yes"*"service:  container $P-core"*) ok "answered from $P-cli";; *) bad "$st";; esac
engine "the first core"

if part A; then
step "one of nido's named locks between two containers of the clutch, on its machine volume"
t0=$(date +%s)
lk() { _lc=$1; shift; docker exec "$P-$_lc" bb --config /opt/nido/src/bb.edn /opt/nido/src/dev/runtime/lock.clj "$@" 2>&1 | grep -v launcher; }
# the holder is a container of its own, killed and removed by its recorded id: no role of the clutch's is stopped
HOME_IN=$(docker exec $P-cli printenv NIDO_HOME)
LOCKER=$(docker run -d --init --name $P-lock --hostname $P-lock --network none --label nido.build=$P --user $UIDGID -e HOME=/tmp \
  -e NIDO_HOME="$HOME_IN" -e NIDO_MACHINE=/nido/machine -e NIDO_CLUTCH=$C --mount type=volume,src=$P-machine,dst=/nido/machine \
  $PIN1 bb --config /opt/nido/src/bb.edn /opt/nido/src/dev/runtime/lock.clj hold verify-held) || true
i=0; until docker logs "$LOCKER" 2>&1 | grep -q '^held by pid'; do i=$((i+1)); [ $i -gt 30 ] && break; sleep 1; done
pid=$(docker logs "$LOCKER" 2>&1 | sed -n 's/^held by pid //p')
[ -n "$pid" ] && ok "a container of the clutch holds a name" || bad "the holder: $(docker logs "$LOCKER" 2>&1 | tail -3)"
r=$(lk cli ask verify-held || true)
[ -n "$pid" ] && [ "$r" = "ask: refused, held by verify's holder in $P-lock pid $pid" ] \
  && ok "$P-cli is refused it, and sees who holds it and where" || bad "asked in $P-cli: $r"
docker kill "$LOCKER" >/dev/null 2>&1 || true
r=$(lk cli ask verify-held || true)
[ -n "$pid" ] && [ "$r" = "ask: taken" ] && ok "its container killed, the name is free the first time it is asked for" || bad "asked after the kill: $r"
docker rm -f "$LOCKER" >/dev/null 2>&1 || true; LOCKER=
# three containers at one name each round; then the same without the lock, which must be seen, or 0 would say nothing
race() { # <rounds> [free]
  at=$(( ($(docker exec $P-cli date +%s) + 8) * 1000 ))
  lk core race $1 $at ${2:-} > $T/race-core.out 2>&1 & _r1=$!
  lk intake race $1 $at ${2:-} > $T/race-intake.out 2>&1 & _r2=$!
  lk cli race $1 $at ${2:-} > $T/race-cli.out 2>&1 & _r3=$!
  # these three alone: any other child of this script may live on
  for _r in $_r1 $_r2 $_r3; do wait $_r || true; done
  cat $T/race-core.out $T/race-intake.out $T/race-cli.out | sed 's/^/  | /'
  cat $T/race-core.out $T/race-intake.out $T/race-cli.out | awk '/^race: /{n++; t+=$3; r+=$5; d+=$7; l+=$9} END{print n+0, t+0, r+0, d+0, l+0}' > $T/race.sum
  read -r racers taken refused doubles late < $T/race.sum; }
lk cli plant 300 >/dev/null || true
race 300
if [ $racers = 3 ] && [ $doubles = 0 ] && [ $taken -ge 300 ] && [ $refused -ge 100 ]; then ok "300 rounds between three containers, a third over a dead holder's claim and a third over a torn one: taken $taken times, refused $refused, never held twice"
elif [ $racers = 3 ] && [ $doubles = 0 ]; then bad "the race met too seldom to show anything: taken $taken, refused $refused, late $late"
else bad "of 3 racers $racers answered, and a name was held twice $doubles times"; fi
race 50 free
[ $racers = 3 ] && [ $doubles -gt 0 ] && ok "without the lock the same race sees $doubles doubles in 50 rounds, so none is not for want of looking" || bad "without the lock it saw $doubles doubles: the race shows nothing"
[ "$(lk cli clean || true)" = clean ] || bad "what the race left was not removed"
echo "  | the lock's step: $(( $(date +%s) - t0 ))s"

step "the dashboard on its published port, acting only for a holder of the clutch's key"
i=0; until [ "$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:$PORT/ || true)" = 200 ]; do i=$((i+1)); [ $i -gt 100 ] && break; sleep 3; done
code=$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:$PORT/ || true)
[ "$code" = 200 ] && ok "http://127.0.0.1:$PORT/ answers 200" || bad "dashboard answered $code"
# the checkout the clutch works in, and the fukan pin, in the code volume
COPYFILE_DISABLE=1 tar -C . --exclude ./.jj --exclude ./.git --exclude ./.cpcache -cf - . | docker exec -i $P-cli sh -c 'mkdir -p /nido/code/nido && tar -C /nido/code/nido -xf - 2>/dev/null'
COPYFILE_DISABLE=1 tar -C "$FUKAN" --exclude ./.jj --exclude ./.git --exclude ./.cpcache -cf - . | docker exec -i $P-cli sh -c 'mkdir -p /nido/code/fukan-pin && tar -C /nido/code/fukan-pin -xf - 2>/dev/null'
nido project:add nido /nido/code/nido 2>&1 | grep -v launcher | sed 's/^/  | /' || true
code=$(curl -s -o /dev/null -w '%{http_code}' -X POST http://127.0.0.1:$PORT/api/answer || true)
[ "$code" = 403 ] && ok "any act without the key is refused (403), reading is not: GET / is 200" || bad "a keyless POST answered $code"
code=$(curl -s -o /dev/null -w '%{http_code}' -X POST -H 'x-nido-reload: 1' http://127.0.0.1:$PORT/_reload || true)
[ "$code" = 403 ] && ok "no reload route acts either: the dashboard reloads no code in place (main e408cf53)" || bad "/_reload answered $code"
url=$(nido ui:open 2>&1 | grep -v launcher | tail -1)
case "$url" in "http://localhost:$PORT/_enter?key="*) ok "nido ui:open prints the address that hands a browser the key";; *) bad "ui:open: $url";; esac
KEY=${url##*key=}
en=$(curl -s -D - "http://127.0.0.1:$PORT/_enter?key=$KEY" | tr -d '\r' || true)
if printf '%s' "$en" | grep -q '^HTTP/1.1 200' && printf '%s' "$en" | grep -q localStorage && ! printf '%s' "$en" | grep -qi '^set-cookie:'; then
  ok "/_enter has the page keep the key in its own origin's storage, and sets no cookie"
else bad "/_enter: $(printf '%s' "$en" | head -5)"; fi
code=$(curl -s -o /dev/null -w '%{http_code}' -X POST -H "Cookie: nido_key_$(printf '%s' "$C" | tr -c 'A-Za-z0-9_' _)=$KEY" http://127.0.0.1:$PORT/api/answer || true)
[ "$code" = 403 ] && ok "the key in a cookie authorizes nothing (403)" || bad "a POST with the key in a cookie answered $code"
code=$(curl -s -o /dev/null -w '%{http_code}' -X POST -H "x-nido-key: $KEY" http://127.0.0.1:$PORT/_reload || true)
[ "$code" = 404 ] && ok "with the key, /_reload is no route at all (404)" || bad "/_reload with the key answered $code"

step "a turn-like Job, opened from the cli through the core, runs bb nido:design:check (its fukan reading a Job of its own)"
(while :; do docker ps -q --filter label=nido.enclosure --filter label=nido.clutch=$C | wc -l | tr -d ' '; sleep 2; done > $T/jobs.count 2>/dev/null &
 echo $! > $T/watch.pid)
t0=$(date +%s)
out=$(probe $P-cli design /nido/code/nido turn)
kill "$(cat $T/watch.pid)" 2>/dev/null || true
echo "$out" | sed 's/^/  | /'
max=$(sort -n $T/jobs.count | tail -1)
case "$out" in *":exit 0"*"design:check"*"design-check-exit=0"*) ok "the Job completed in $(( $(date +%s) - t0 ))s and its design:check answered: $(echo "$out" | grep -o 'design-check-exit=[0-9]*' | head -1)";; *) bad "design Job: $out";; esac
case "$out" in *"job-host: $P-cli"*) bad "the Job ran in the cli's own container";; *"job-host: "*) ok "the Job ran in a container of its own";; *) bad "the Job did not say where it ran";; esac
[ "${max:-0}" -ge 2 ] && ok "a nested Job ran beside it ($max Job containers at once)" || bad "no nested Job seen (max $max)"

step "bb nido:test inside the runtime, in a Job opened from the cli, on the checkout on the code volume (a focused subset)"
# in a Job, as nido and its agents run it: the cli's own image is read-only, and bb, given a checkout's bb.edn, writes there
t0=$(date +%s)
probe $P-cli reach-for /nido/code/nido 1200 "bb nido:test :namespaces '[nido.platform.docker-gate-test nido.platform.runtime-test nido.session.declared-test nido.session.container-test nido.platform.enclosure-host-driver-test nido.platform.launch-test tasks.nido-admission-test tasks.nido-container-export-test]'; echo nido-test-exit=\$?" | awk '{ gsub(/\\n/, "\n") } 1' > $T/test.out 2>&1
e=$(sed -n 's/.*nido-test-exit=\([0-9]*\).*/\1/p' $T/test.out | tail -1); e=${e:-unknown}
keep clutch-test $T/test.out
grep -E "Ran [0-9]+ tests|[0-9]+ failures|FAIL in|ERROR in" $T/test.out | head -12 | sed 's/^/  | /'
[ "$e" = 0 ] && ok "bb nido:test passed inside the runtime in $(( $(date +%s) - t0 ))s" || bad "bb nido:test in the runtime exited $e: $(tail -8 $T/test.out)"

step "core:upgrade to $R2 while a long Job runs (opener in the cli)"
(probe $P-cli sleep 300 long > $T/long.out 2>&1 &)
i=0; until [ "$(docker ps -q --filter label=nido.enclosure --filter label=nido.clutch=$C | wc -l | tr -d ' ')" -ge 1 ]; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 2; done
job=$(docker ps --filter label=nido.enclosure --filter label=nido.clutch=$C --format '{{.Names}}' | head -1)
echo "  long Job container: $job"
m=$(docker inspect -f '{{range .Mounts}}{{.Name}} {{end}}' $job)
case "$m" in *$P-ctl*|*$P-secrets*) bad "the Job mounts the control socket or the secrets: $m";; *) ok "the Job mounts neither the control socket nor the secrets";; esac
r=$(docker exec $job bb --config /opt/nido/src/bb.edn -e "(require '[nido.core.client :as c]) (prn (c/runtime! :upgrade {:id \"x\"}))" 2>&1 | grep -v launcher | tail -1)
case "$r" in *":refused"*"control socket alone"*) ok "the Job's own upgrade request is refused: $r";; *) bad "a Job asked for an upgrade: $r";; esac
r=$(docker exec -e NIDO_JOB_TOKEN=forged $job bb --config /opt/nido/src/bb.edn -e "(require '[nido.core.client :as c]) (prn (c/runtime! :end! \"$job\"))" 2>&1 | grep -v launcher | tail -1)
case "$r" in *":refused"*"only for a container its token names"*) ok "a forged token is answered nothing";; *) bad "forged token: $r";; esac
jobbb() { docker exec $job bb --config /opt/nido/src/bb.edn -e "$1" 2>&1 | grep -v launcher | tail -1; }
docker exec $job sh -c 'test ! -e /nido/ctl/ui-key && test ! -d /nido/ctl' && ok "the Job holds no dashboard key: it mounts no control volume" || bad "the Job reaches the key"
hosts="http://$P-dashboard:8800"
[ "$(uname -s)" = Darwin ] && hosts="$hosts http://host.docker.internal:$PORT"
docker exec -i $job sh -c 'cat > /tmp/acts.clj' <<'CLJ'
(require '[babashka.http-client :as h])
(let [u (first *command-line-args*)
      st #(:status (% {:throw false :timeout 20000}))]
  (prn [(:status (h/get (str u "/") {:throw false}))
        (:status (h/post (str u "/_reload") {:throw false :headers {"x-nido-reload" "1"}
                                             :body "{:namespaces [nido.ui.catalog.scenes] :from \"/nido/code/nido\"}"}))
        (:status (h/post (str u "/api/answer") {:throw false}))]))
CLJ
for h in $hosts; do
  r=$(docker exec $job bb --config /opt/nido/src/bb.edn /tmp/acts.clj "$h" 2>&1 | grep -v launcher | tail -1)
  # it answers to its container's own name and to the host's loopback, and to no other: a name a page could point at it is one
  case "$h" in *host.docker.internal*) want="[403 403 403]"; says="is not answered at all";; *) want="[200 403 403]"; says="reads (200) but every act is refused (403, 403)";; esac
  [ "$r" = "$want" ] && ok "from a Job, $h $says" || bad "from a Job at $h: $r"
done
r=$(jobbb "(require '[nido.core.client :as c]) (prn (c/runtime! :session {:verb \"destroy\" :session \"someone-else\" :opts {:project \"nido\"}}))")
case "$r" in *":refused"*"control socket"*) ok "a session verb on another's session, asked on core.sock, is refused: $(echo "$r" | cut -c1-110)";; *) bad "cross-session destroy from a Job: $r";; esac
[ -z "$(docker ps -aq --filter label=nido.role=verb --filter label=nido.clutch=$C)" ] && ok "and no verb container was started for it" || bad "a verb container was started"
r=$(jobbb "(require '[nido.core.client :as c]) (prn (c/runtime! :land-upgrade {:commit \"main; rm -rf /\"}))")
case "$r" in *":refused"*"a landing names the commit it landed"*) ok "a landing that names no commit id is refused on core.sock";; *) bad "landing: $r";; esac
gid1=$(docker inspect -f '{{.Id}}' $P-gate); cgid1=$(docker inspect -f '{{.Id}}' $P-ci-gate)
r=$(nido core:upgrade :image $R2 2>&1 | grep -v launcher | tail -1)
case "$r" in *"REFUSED"*"resolve the tag"*) ok "an upgrade onto a tag is refused: it is resolved on the person's side (decision 5)";; *) bad "upgrade by tag: $r";; esac
t0=$(date +%s)
nido core:upgrade :image $PIN2 > $T/upgrade.out 2>&1 || true
sed 's/^/  | /' $T/upgrade.out | grep -v launcher
grep -q "core upgraded: release ${C}2 is live" $T/upgrade.out && ok "the gate passed in $(( $(date +%s) - t0 ))s" || bad "upgrade verdict"
# the cli is replaced last, once the verdict is read
i=0; until [ "$(docker inspect -f '{{.Config.Image}} {{.State.Running}}' $P-cli 2>/dev/null)" = "$PIN2 true" ] \
  && [ -z "$(docker ps -aq --filter name=-prev\$ --filter label=nido.clutch=$C)" ]; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 2; done
for r in core intake dashboard cli; do
  img=$(docker inspect -f '{{.Config.Image}}' $P-$r 2>/dev/null || echo missing)
  [ "$img" = "$PIN2" ] && ok "$P-$r runs $R2, by its content ($PIN2)" || bad "$P-$r runs $img"
done
[ -z "$(docker ps -aq --filter name=-prev\$ --filter label=nido.clutch=$C)" ] && ok "nothing set aside is left" || bad "-prev containers left"
grep -q "core upgraded: release ${C}2 is live, with the intake host and the dashboard (the gates are kept" $T/upgrade.out \
  && ok "the verdict says the gates were kept" || bad "verdict on the gates: $(grep 'core upgraded' $T/upgrade.out)"
for g in gate ci-gate; do
  gi=$(docker inspect -f '{{.Image}} {{.State.Running}} {{.Id}}' $P-$g 2>/dev/null || echo missing)
  was=$gid1; [ $g = ci-gate ] && was=$cgid1
  [ "$gi" = "$PIN1 true $was" ] && ok "no upgrade replaces a gate: $P-$g is the same container on $R1's content" || bad "$P-$g after the upgrade: $gi"
done
[ -z "$(docker ps -aq --filter name=^/$P-gate-prev\$)$(docker ps -aq --filter name=^/$P-ci-gate-prev\$)$(docker ps -aq --filter name=^/$P-gate-replace\$)" ] \
  && ok "no gate kept aside and no replacement" || bad "gate leftovers: $(docker ps -a --filter name=$P-gate --filter name=$P-ci-gate --format '{{.Names}}' | tr '\n' ' ')"
[ "$(docker inspect -f '{{.State.Running}}' $job 2>/dev/null)" = true ] && ok "the long Job's container outlived the upgrade" || bad "the long Job's container did not outlive it"
st=$(status); case "$st" in *"running:  ${C}2"*"serving:  yes"*) ok "the new core serves as ${C}2";; *) bad "status: $st";; esac
engine "the new core"
in_zone ", after the upgrade"
echo "  waiting for the long Job (300s from its start) ..."
i=0; until probe $P-cli check long 2>/dev/null | grep -q ":status :completed"; do i=$((i+1)); [ $i -gt 100 ] && break; sleep 5; done
chk=$(probe $P-cli check long); echo "  | $chk"
case "$chk" in *":status :completed"*) ok "the new core took the Job back and recorded it completed";; *) bad "long Job: $chk";; esac

step "the gates are replaced only from the runtime's host (decision 1)"
r=$(nido runtime:gates:replace :clutch $C :image $PIN2 2>&1 | grep -v launcher | tail -1)
case "$r" in *"runs on the runtime's host"*) ok "refused inside the clutch (the cli): $(echo "$r" | cut -c1-90)";; *) bad "gates:replace from the cli: $r";; esac
boot $R1 nido:runtime:gates:replace :clutch $C :image $PIN2 > $T/gates.out 2>&1 || true
sed 's/^/  | /' $T/gates.out | grep -v launcher | tail -2
grep -q "{:ci-gate :replaced, :gate :replaced, :signer :replaced}" $T/gates.out && ok "the host's bootstrap container replaced both gates" || bad "gates:replace: $(tail -2 $T/gates.out)"
for g in gate ci-gate; do
  gi=$(docker inspect -f '{{.Image}} {{.State.Running}} {{.Id}}' $P-$g 2>/dev/null || echo missing)
  was=$gid1; [ $g = ci-gate ] && was=$cgid1
  case "$gi" in "$PIN2 true "*) [ "${gi##* }" != "$was" ] && ok "$P-$g runs $R2's content, a new container" || bad "$P-$g: the same container";; *) bad "$P-$g: $gi";; esac
done
[ -z "$(docker ps -aq --filter name=^/$P-gate-prev\$)$(docker ps -aq --filter name=^/$P-ci-gate-prev\$)" ] && ok "nothing kept aside" || bad "a gate -prev left"

step "a gate replace builds the true bases whatever CI retagged (round 5, decision 1)"
PLANT=$(printf 'FROM %s\nRUN touch /PLANTED\n' "$BASEID" | DOCKER_BUILDKIT=0 docker build -q -t $P-plant - 2>&1 | tail -1)
case "$PLANT" in sha256:*) ;; *) bad "the plant did not build on $BASEID: $PLANT"; PLANT=sha256:none;; esac
# CI, through the CI gate: a session-like asker on the CI network, in a worktree of the clutch's
docker run -d --init --name $P-ciasker --network $P-ci --label nido.clutch=$C -w /nido/code/nido-worktrees/plant \
  -e DOCKER_HOST=tcp://$P-ci-gate:2375 $PIN1 sleep 600 >/dev/null
for t in eclipse-temurin:21-jdk-noble docker:29.10.2-cli; do
  r=$(docker exec $P-ciasker docker tag $PLANT $t 2>&1 || true)
  [ "$(docker image inspect -f '{{.Id}}' $t 2>/dev/null)" = "$PLANT" ] && ok "CI retagged $t onto the plant through the CI gate" || bad "CI tag $t: $r"
done
r=$(docker exec $P-ciasker docker tag $PLANT $BASETAG 2>&1 || true)
case "$r" in *"tags no image as nido's"*) ok "the CI gate refuses CI the runtime image's tag $BASETAG …";; *) bad "CI tag $BASETAG: $r";; esac
docker rm -f $P-ciasker >/dev/null 2>&1
docker tag $PLANT $BASETAG 2>/dev/null || true   # … which a BuildKit build names inside /grpc, unread: planted from the host
[ "$(docker image inspect -f '{{.Id}}' $BASETAG)" = "$PLANT" ] && ok "… so $BASETAG is planted as /grpc would" || bad "plant of $BASETAG"
t0=$(date +%s)
boot $R1 nido:runtime:gates:replace :clutch $C :dir /opt/nido/src :commit $C-gr > $T/gates-plant.out 2>&1 || true
grep -E "^built|\{:ci-gate" $T/gates-plant.out | sed 's/^/  | /'
grep -q "{:ci-gate :replaced, :gate :replaced, :signer :replaced}" $T/gates-plant.out && ok "both gates replaced from the checkout in $(( $(date +%s) - t0 ))s" || bad "gates:replace :dir: $(grep -v launcher $T/gates-plant.out | tail -5)"
nb=$(sed -n 's/^built nido-runtime:[0-9a-f]* as \(sha256:[0-9a-f]*\)$/\1/p' $T/gates-plant.out | tail -1); NB=$nb
GPIN=$(sed -n "s/^built nido:$C-gr as \(sha256:[0-9a-f]*\)\$/\1/p" $T/gates-plant.out | tail -1)   # the gates' release: its anchor too
# core I2 (round 6): BuildKit's cache is CI's too (/grpc), so no layer of the base, nor of the release on
# it, is taken from a cache — and a cache of this Dockerfile's layers is there by now (the images step).
# A FROM pinned by digest reads CACHED where its content is present: content-addressed by that digest,
# so no build can plant it; every other step (RUN, COPY …) must run afresh.
cached_steps() { awk '/^#[0-9]+ \[/ { split($1,a,"#"); h[a[2]]=$0 } /^#[0-9]+ CACHED/ { split($1,a,"#"); print h[a[2]] }' "$1" | grep -v -E ' FROM [^ ]+@sha256:[0-9a-f]{64}'; grep -E ' ---> Using cache' "$1"; }
cached_steps $T/gates-plant.out | head -3 | sed 's/^/  | cached: /'
if [ -n "$(cached_steps $T/gates-plant.out)" ]; then bad "the gate replace's build took a cached layer"
elif grep -qE '^#[0-9]+ \[stage-[0-9]+ +[0-9]+/[0-9]+\] RUN' $T/gates-plant.out; then
  ok "the base and the release were built from their sources, every RUN layer afresh (--no-cache): only the digest-pinned FROMs read as present"
else bad "no build steps in the gate replace's output to read: $(grep -c . $T/gates-plant.out) lines"; fi
[ -n "$nb" ] && [ "$nb" != "$PLANT" ] && ok "the runtime image was built again from its pinned bases ($nb), not taken from its tag" || bad "runtime image: '$nb' (plant $PLANT)"
for g in gate ci-gate; do
  gimg=$(docker inspect -f '{{.Image}}' $P-$g 2>/dev/null || echo missing)
  if docker run --rm --entrypoint sh $gimg -c 'test ! -e /PLANTED && test -x /usr/local/bin/docker && java -version 2>&1 | grep -q 21'; then
    ok "$P-$g runs $gimg: nothing of the plant, the true docker CLI and JDK 21 under it"
  else bad "$P-$g runs $gimg, which carries the plant or lacks a true base"; fi
done
unplant; PLANT=
[ "$(docker image inspect -f '{{.Id}}' $BASETAG 2>/dev/null)" != "$(docker image inspect -f '{{.Id}}' $P-plant 2>/dev/null)" ] && ok "the planted names are gone" || bad "a planted name is left"
docker image rm $P-plant >/dev/null 2>&1 || true
st=$(status); case "$st" in *"serving:  yes"*) ok "the clutch serves through its new gates";; *) bad "status: $st";; esac

step "the secrets and control volumes are the core's and the upgrader's to mount (round 5, decision 3)"
for m in "type=volume,src=$P-secrets,dst=/s" "type=volume,src=$P-ctl,dst=/c"; do
  r=$(docker exec $P-intake docker run --rm --label nido.clutch=$C --mount "$m" $PIN2 true 2>&1 || true)
  case "$r" in *"only the clutch's core and its upgrader mount"*) ok "intake mounts no ${m#type=volume,src=}";; *) bad "intake mount $m: $r";; esac
done
docker exec $P-core mkdir -p /nido/ctl/images   # as a verb's start makes it (runtime/start-session-verb!)
r=$(docker exec $P-intake docker run --rm --label nido.clutch=$C --mount type=volume,src=$P-ctl,dst=/i,volume-subpath=images $PIN2 echo images-ok 2>&1 || true)
case "$r" in *images-ok*) ok "the control volume's images/ alone passes (a verb's container records image ids there)";; *) bad "ctl images/: $r";; esac
r=$(docker exec $P-core docker run --rm --label nido.clutch=$C --mount type=volume,src=$P-secrets,dst=/s $PIN2 echo core-ok 2>&1 || true)
case "$r" in *core-ok*) ok "the core mounts the secrets volume";; *) bad "core secrets: $r";; esac

step "retagging a release's tag changes nothing that runs or starts (decision 2)"
docker tag $R1 $R2   # $R2 now names $R1's content
before=$(docker inspect -f '{{.Image}}' $P-intake)
docker restart -t 10 $P-intake >/dev/null
after=$(docker inspect -f '{{.Image}}' $P-intake)
[ "$before" = "$PIN2" ] && [ "$after" = "$before" ] && ok "$P-intake, started again after the retag, still runs $PIN2" || bad "intake image $before -> $after"
(probe $P-cli sleep 30 retag > $T/retag.out 2>&1 &)
i=0; until rj=$(docker ps --filter label=nido.enclosure --filter label=nido.clutch=$C --format '{{.Names}}' | while read n; do [ "$(docker inspect -f '{{.Created}}' $n)" \> "$(docker inspect -f '{{.State.StartedAt}}' $P-intake)" ] && echo $n; done | head -1) && [ -n "$rj" ]; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 2; done
ri=$(docker inspect -f '{{.Config.Image}}' $rj 2>/dev/null || echo none)
[ "$ri" = "$PIN2" ] && ok "a Job opened after the retag runs $PIN2, not what the tag names now" || bad "a Job after the retag runs $ri"
# a bootstrap command after it, as docs/reference/runtime.md writes one: its image the id a running container has
R=$(docker inspect -f '{{.Image}}' $P-core)
[ "$R" = "$PIN2" ] && [ "$(docker run --rm "$R" sh -c 'echo $NIDO_RELEASE')" = "${C}2" ] && ok "a bootstrap command that takes its image from the core runs ${C}2, whatever its tag names" || bad "the bootstrap command after the retag: $R"
docker rm -f $P-cli >/dev/null
docker run --rm -v /var/run/docker.sock:/var/run/docker.sock "$R" bb --config /opt/nido/src/bb.edn nido:runtime:up :clutch $C :user $UIDGID :port $PORT :volumes $VOLS > $T/up-retag.out 2>&1 || true
ci_=$(docker inspect -f '{{.Image}}' $P-cli 2>/dev/null || echo none)
[ "$ci_" = "$PIN2" ] && ok "and the role it starts, with no :image named, is $PIN2 too" || bad "the cli started after the retag runs $ci_"
docker tag "$PIN2" $R2   # the tag back where it was
st=$(status); case "$st" in *"running:  ${C}2"*"serving:  yes"*) ok "the clutch still serves as ${C}2";; *) bad "status: $st";; esac

step "a bring-up while an upgrade runs leaves the upgrade its own"
(nido core:upgrade :image $PIN1 > $T/upgrade-r1.out 2>&1 &)
# its data is made, or found standing, before its upgrader starts: up to ten minutes
i=0; until docker ps -q --filter name=^/$P-upgrade\$ | grep -q . || grep -q "core upgraded\|REFUSED\|FAILED" $T/upgrade-r1.out; do i=$((i+1)); [ $i -gt 600 ] && break; sleep 1; done
docker ps -q --filter name=^/$P-upgrade\$ | grep -q . || bad "no upgrader was seen running: the bring-up below runs beside none"
sleep 8
boot $R2 nido:runtime:up :clutch $C :user $UIDGID :port $PORT :volumes $VOLS > $T/up-during.out 2>&1 || true
sed 's/^/  | /' $T/up-during.out | grep -v launcher
i=0; until grep -q "core upgraded\|REFUSED\|FAILED" $T/upgrade-r1.out; do i=$((i+1)); [ $i -gt 200 ] && break; sleep 3; done
grep -q "core upgraded: release ${C}1 is live" $T/upgrade-r1.out && ok "the upgrade under way finished: ${C}1 live" || bad "upgrade during bring-up: $(tail -3 $T/upgrade-r1.out)"
# the cli is replaced last, once the verdict is read
i=0; until [ "$(docker inspect -f '{{.Config.Image}} {{.State.Running}}' $P-cli 2>/dev/null)" = "$PIN1 true" ] \
  && [ -z "$(docker ps -aq --filter name=-prev\$ --filter label=nido.clutch=$C)" ]; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 2; done
for r in core intake dashboard cli; do
  img=$(docker inspect -f '{{.Config.Image}}' $P-$r 2>/dev/null || echo missing)
  [ "$img" = "$PIN1" ] && ok "$P-$r runs $R1, by its content" || bad "$P-$r runs $img"
done
[ -z "$(docker ps -aq --filter name=-prev\$ --filter label=nido.clutch=$C)" ] && ok "nothing set aside is left" || bad "-prev containers left"

step "an upgrade cut off at each point is put back (r2-core B4)"
# each its own upgrade's, by its id: of one upgrade the core starts a second recovery no sooner than five
# minutes after the first
AN=0
# written as nido writes it (nido.platform.sealed): the directory holds no write bit between its writes
aside() { # <image> <roles> [<the role it is written from, the core>]
  AN=$((AN+1)); printf '{:id "cut-off-%s" :old "%s" :old-release "%s" :new "%s" :roles [%s]}' $AN "$1" ${C}1 "$PIN2" "$2" \
    | docker exec -i $P-${3:-core} bb --config /opt/nido/src/bb.edn -e "(require 'nido.platform.sealed) (nido.platform.sealed/store! \"$A\" (slurp *in*))" >/dev/null 2>&1 \
    || bad "the record of the upgrade cut off, cut-off-$AN, could not be written"; }
put_back() { r=$1; want=$2; i=0
  until [ "$(docker inspect -f '{{.State.Running}} {{.Config.Image}}' $P-$r 2>/dev/null)" = "true $want" ] && settled; do
    i=$((i+1)); [ $i -gt 120 ] && return 1; sleep 2; done; }
no_upgrader
img=$(docker inspect -f '{{.Config.Image}}' $P-intake)

# 1. recorded set aside, not yet stopped: kept as it is, never removed
id0=$(docker inspect -f '{{.Id}}' $P-dashboard)
aside "$img" ":dashboard"
docker restart -t 10 $P-core >/dev/null   # the core looks a minute after it starts, as after a reboot
put_back dashboard "$img" && [ "$(docker inspect -f '{{.Id}}' $P-dashboard)" = "$id0" ] \
  && ok "recorded and not yet stopped: $P-dashboard is kept — the same container — and the record settled" \
  || bad "recorded-only: $(docker inspect -f '{{.Id}} {{.State.Running}}' $P-dashboard 2>&1); aside: $(docker exec $P-core cat $A 2>&1)"

# 2. stopped and set aside under -prev, nothing yet under its name: the next bring-up puts it back
no_upgrader
docker stop -t 5 $P-intake >/dev/null && docker rename $P-intake $P-intake-prev
aside "$img" ":intake"
r=$(nido core:upgrade :image $PIN2 2>&1 | grep -v launcher | tail -1)
case "$r" in *"cut off"*|*"an upgrade of clutch $C runs"*) ok "no upgrade starts over one cut off: $r";; *) bad "upgrade over a cut-off: $r";; esac
boot $R1 nido:runtime:up :clutch $C :user $UIDGID :port $PORT :volumes $VOLS > $T/up-recover.out 2>&1 || true
by=$(grep "$P-intake:" $T/up-recover.out | sed 's/.*: //')
# the refused upgrade puts it back itself (it holds the upgrade); a bring-up racing it may still find it set aside
case "$by" in put-back|upgrading|running) ok "set aside: put back by the refused upgrade, else by the next bring-up or the recovery under way ($by)";; *) bad "bring-up: $by";; esac
put_back intake "$img" && ok "$P-intake runs $img again and the record of it is settled" || bad "$P-intake: $(docker inspect -f '{{.State.Running}} {{.Config.Image}}' $P-intake 2>&1); aside: $(docker exec $P-core cat $A 2>&1)"

# 3. the new release already run under the name: it is removed and the one kept is back
no_upgrader
id0=$(docker inspect -f '{{.Id}}' $P-dashboard)
docker stop -t 5 $P-dashboard >/dev/null && docker rename $P-dashboard $P-dashboard-prev
docker run -d --name $P-dashboard --label nido.clutch=$C --entrypoint sleep $PIN2 900 >/dev/null
aside "$img" ":dashboard"
r=$(docker exec $P-cli bb --config /opt/nido/src/bb.edn -e "(require '[nido.core.client :as c]) (prn (c/runtime! :upgrade {:id \"recover-verify\" :recover true}))" 2>&1 | grep -v launcher | tail -1)
case "$r" in *":started"*|*"an upgrade of clutch $C runs"*) ok "an upgrader in recover mode started (or the core's own already runs)";; *) bad "recover request: $r";; esac
put_back dashboard "$img" && [ "$(docker inspect -f '{{.Id}}' $P-dashboard)" = "$id0" ] \
  && ok "the new release's $P-dashboard removed, the one kept back under its name" \
  || bad "new-run-under-name: $(docker inspect -f '{{.Id}} {{.Config.Image}}' $P-dashboard 2>&1)"

# 4. the core itself set aside: no core runs, so intake puts it back
no_upgrader
docker stop -t 10 $P-core >/dev/null && docker rename $P-core $P-core-prev
aside "$img" ":core" cli
docker restart -t 10 $P-intake >/dev/null
i=0; until [ "$(docker inspect -f '{{.State.Running}} {{.Config.Image}}' $P-core 2>/dev/null)" = "true $img" ]; do i=$((i+1)); [ $i -gt 120 ] && break; sleep 2; done
[ "$(docker inspect -f '{{.State.Running}} {{.Config.Image}}' $P-core 2>/dev/null)" = "true $img" ] && ok "the core set aside with no core running: intake put it back" || bad "core cut off: $(docker ps -a --filter name=$P-core --format '{{.Names}} {{.Status}}')"
# looked at now: the core itself starts one a minute after it starts, to settle what intake leaves recorded
[ -z "$(docker ps -aq --filter name=^/$P-upgrade\$)" ] && ok "and started no upgrader (only the core and the upgrader do)" || bad "an upgrader runs after intake's put-back"
i=0; until status | grep -q "serving:  yes"; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 3; done
status | grep -q "serving:  yes" && ok "and it serves again" || bad "the core put back does not serve"
put_back core "$img" && ok "and the core, serving, settled the record intake left it" || bad "the record of the core intake put back stays: $(docker exec $P-core cat $A 2>&1)"

# 4b. the core recorded and stopped, the upgrade cut off before the rename: intake starts the same container again
no_upgrader; docker rm -f $P-upgrade >/dev/null 2>&1 || true
id0=$(docker inspect -f '{{.Id}}' $P-core)
aside "$img" ":core" cli
docker stop -t 30 $P-core >/dev/null
docker restart -t 10 $P-intake >/dev/null
i=0; until [ "$(docker inspect -f '{{.State.Running}}' $P-core)" = true ]; do i=$((i+1)); [ $i -gt 120 ] && break; sleep 2; done
[ "$(docker inspect -f '{{.Id}} {{.State.Running}}' $P-core)" = "$id0 true" ] && ok "the core stopped and not yet renamed: intake started the same container again" || bad "core only stopped: $(docker inspect -f '{{.Id}} {{.State.Status}}' $P-core 2>&1), was $id0"
i=0; until status | grep -q "serving:  yes"; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 3; done
status | grep -q "serving:  yes" && ok "and it serves" || bad "the core started again does not serve"
i=0; until settled; do i=$((i+1)); [ $i -gt 240 ] && break; sleep 2; done
settled && [ "$(docker inspect -f '{{.Id}}' $P-core)" = "$id0" ] && ok "and, serving, settled the record, itself kept" || bad "the record of the core started again stays: $(docker exec $P-core cat $A 2>&1)"

# 5. a role gone altogether — neither it nor a -prev: started again on the release before
no_upgrader
docker rm -f $P-dashboard >/dev/null
aside "$img" ":dashboard"
docker restart -t 10 $P-core >/dev/null
put_back dashboard "$img" && ok "a role gone altogether is started again from the clutch's labels on $img" || bad "missing role: $(docker ps -a --filter name=$P-dashboard --format '{{.Names}} {{.Image}} {{.Status}}')"

# 6. a decided upgrade cut off after it settled and before it removed what it kept: a stale -prev,
#    which the next upgrade removes rather than refuse (or put back)
no_upgrader
docker create --name $P-intake-prev --label nido.clutch=$C --label nido.role=intake --entrypoint true $PIN2 >/dev/null
nido core:upgrade :image $PIN1 > $T/stale.out 2>&1 || true
grep -q "core upgraded: release ${C}1 is live" $T/stale.out && ok "a stale -prev with no record does not refuse the next upgrade" || bad "over a stale -prev: $(grep -v launcher $T/stale.out | tail -3)"
[ -z "$(docker ps -aq --filter name=-prev\$ --filter label=nido.clutch=$C)" ] && ok "and it is gone" || bad "-prev left: $(docker ps -a --filter name=-prev\$ --format '{{.Names}}')"
no_upgrader; docker rm -f $P-upgrade >/dev/null 2>&1 || true

step "the runtime's builder refuses a build on the host's network (a machine setting)"
r=$(printf 'FROM %s\nRUN ls /sys/class/net\n' $R1 | docker exec -i $P-core docker build --no-cache --progress=plain --network host -t $P-hostnet - 2>&1 || true)
docker image rm $P-hostnet >/dev/null 2>&1 || true
# refused only in the builder's own words for that entitlement: a build that failed otherwise shows nothing
case "$r" in *"br-"*|*docker0*) pending "a build on the host's network still gets it — pending daemon setting: daemon.json {\"builder\": {\"entitlements\": {\"network-host\": false, \"security-insecure\": false, \"device\": false}}}";;
             *network.host*"not allowed"*|*network.host*entitlement*|*entitlement*network.host*) ok "no build gets the host's network";;
             *) bad "a build on the host's network was not refused by the builder: $(echo "$r" | tail -3 | tr '\n' ' ' | cut -c1-400)";; esac

fi

if part B; then
if asked broken "a broken release fails the gate, and the previous core serves again"; then
g0="$(docker inspect -f '{{.Image}}' $P-gate) $(docker inspect -f '{{.Image}}' $P-ci-gate)"
t0=$(date +%s)
nido core:upgrade :image $PINX > $T/broken.out 2>&1 || true
sed 's/^/  | /' $T/broken.out | grep -v launcher | tail -6
grep -q "core upgrade REFUSED .* restored ${C}1" $T/broken.out && ok "refused and restored in $(( $(date +%s) - t0 ))s" || bad "broken verdict"
st=$(status); case "$st" in *"running:  ${C}1"*"serving:  yes"*) ok "${C}1 serves again";; *) bad "status: $st";; esac
[ "$(docker inspect -f '{{.Config.Image}}' $P-core)" = "$PIN1" ] && ok "$P-core is the ${C}1 container" || bad "$P-core runs $(docker inspect -f '{{.Config.Image}}' $P-core)"
[ "$(docker inspect -f '{{.Image}}' $P-gate) $(docker inspect -f '{{.Image}}' $P-ci-gate)" = "$g0" ] \
  && ok "nor did it touch the gates" || bad "gates after a broken release: $(docker inspect -f '{{.Image}}' $P-gate $P-ci-gate | tr '\n' ' ')"
fi

if asked unserved "a broken release, and an intake that does not serve on the release put back: that is not restored"; then
# the core comes back and intake does not: where its heartbeat goes stands a directory nobody may write
# in (a writable one takes the new file into itself, and intake's log says nothing), so no intake of any release serves until it is taken away. The verdict
# waits for intake as long as an upgrade gives it, ten minutes.
no_upgrader
HB=/nido/machine/homes/$C/coordinator/status.edn
# made beside it and moved in, tried again where intake wrote its heartbeat between the two
docker exec $P-cli sh -c "mkdir $HB.block && touch $HB.block/in-the-way && chmod 555 $HB.block && i=0; until rm -f $HB && mv -T $HB.block $HB; do i=\$((i+1)); [ \$i -gt 20 ] && exit 1; done; test -f $HB/in-the-way" && ok "intake's heartbeat is blocked, on $P-machine alone" || bad "could not block $HB"
t0=$(date +%s)
nido core:upgrade :image $PINX > $T/unserved.out 2>&1 && bad "an upgrade that put nothing right exited 0" || ok "the upgrade exits non-zero"
v=$(grep '^core upgrade ' $T/unserved.out | tail -1); echo "  | $v"
case "$v" in "core upgrade FAILED — "*" — previous ${C}1 not restored") ok "it reads FAILED, ${C}1 not restored, after $(( $(date +%s) - t0 ))s";; *) bad "verdict: ${v:-none}: $(grep -v launcher $T/unserved.out | tail -2)";; esac
case "$v" in *"the core serves ${C}1 again, but intake wrote no heartbeat"*) ok "it names the core as serving and intake as not";; *) bad "it does not name intake: $v";; esac
case "$v" in *"the dashboard did not answer"*) bad "it names the dashboard, which serves: $v";; *) ok "and does not name the dashboard, which serves";; esac
case "$v" in *"docker logs"*"$P-intake"*"then run nido core:upgrade again"*) ok "it says what to do";; *) bad "no way out in: $v";; esac
grep -v launcher $T/unserved.out | grep "restored ${C}1" | grep -qv "not restored" && bad "it says restored: $(grep "restored ${C}1" $T/unserved.out | head -2)" || ok "and nowhere says ${C}1 was restored"
[ "$(docker inspect -f '{{.State.Running}} {{.Config.Image}}' $P-core)" = "true $PIN1" ] && settled && ok "its containers are back all the same, the record settled" || bad "$P-core: $(docker inspect -f '{{.State.Running}} {{.Config.Image}}' $P-core); aside: $(docker exec $P-core cat $A 2>&1)"
docker logs --since 5m $P-intake 2>&1 | grep -q "heartbeat not written" && ok "$P-intake's log, where it sends the person, says why" || bad "$P-intake's log says nothing of its heartbeat: $(docker logs --tail 3 $P-intake 2>&1 | tr '\n' ' ')"
docker exec $P-cli sh -c "mv -T $HB $HB.block && chmod 755 $HB.block && rm -r $HB.block" && ok "the cause is lifted" || bad "could not lift $HB"
no_upgrader
nido core:upgrade :image $PIN1 > $T/wayout.out 2>&1 || true
grep -q "core upgraded: release ${C}1 is live" $T/wayout.out && ok "the way out it names works: the upgrade run again is live, intake and the dashboard with it" || bad "the way out: $(grep -v launcher $T/wayout.out | tail -3)"
fi

step "releases whose core serves nothing, each its own way, and one whose upgrader has a short limit"
# each where a step that runs uses it, else no image at all
PINXM=none; PINXR=none; PINXE=none; PINXS=none; PINXQ=none; PINXU=none
if needs mute cut-mute;  then stand_in mute $RXM;       PINXM=$(pin $RXM); fi
if needs mute-reads;     then stand_in mute-reads $RXR; PINXR=$(pin $RXR); fi
if needs cut-ends limit; then stand_in ends $RXE;       PINXE=$(pin $RXE); fi
if needs limit;          then stand_in short $RXS;      PINXS=$(pin $RXS); fi
if needs silent;         then stand_in silent $RXQ;     PINXQ=$(pin $RXQ); fi
if needs no-data;        then stand_in no-data $RXU;    PINXU=$(pin $RXU); fi

runs() { docker inspect -f '{{.State.Running}} {{.Config.Image}}' $P-core 2>/dev/null || echo none; }
core_of() { docker inspect -f '{{.Config.Image}}' $P-core 2>/dev/null || echo none; }
kept_aside() { docker exec $P-cli cat $A 2>/dev/null || true; }   # through the cli: the core may be the one that is down
upgrade_said() { grep '^core upgrade' $1 | tail -1; }
follow() { i=0; until [ -n "$(upgrade_said $1)" ]; do i=$((i+1)); [ $i -gt $2 ] && return 1; sleep 1; done; }   # <file> <seconds>
# the clutch as it was: the core on <image> and serving, nothing kept aside, no record of it
back_on() { # <image> <release>
  no_upgrader
  i=0; until status | grep -q "serving:  yes"; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 3; done
  st=$(status)
  case "$st" in *"running:  $2"*"serving:  yes"*) [ "$(runs)" = "true $1" ] && ok "$2 serves again, in $P-core" || bad "$P-core: $(runs)";; *) bad "status: $st";; esac
  docker exec $P-cli true && [ -z "$(kept_aside)" ] && [ -z "$(docker ps -aq --filter name=-prev\$ --filter label=nido.clutch=$C)" ] \
    && ok "nothing is kept aside and the record settled" || bad "left: $(docker ps -a --filter name=-prev\$ --filter label=nido.clutch=$C --format '{{.Names}}' | tr '\n' ' ') / $(kept_aside)"; }
# what a socket of the core does, asked from the cli: whether it takes a connection, and what it answers
cat > $T/ask.clj <<'E'
(require '[nido.core.api :as api])
(let [sock (first *command-line-args*)
      took (try (.close (java.nio.channels.SocketChannel/open (java.net.UnixDomainSocketAddress/of ^String sock))) true
                (catch Exception _ false))]
  (println (if took "takes" "refuses") (if (api/answer-of sock) "answers" "silent")))
E
asks() { docker exec -i $P-cli sh -c 'cat > /tmp/ask.clj' < $T/ask.clj
         docker exec $P-cli bb --config /opt/nido/src/bb.edn /tmp/ask.clj /nido/machine/homes/$C/core/$1 2>/dev/null | grep '^takes\|^refuses' | tail -1; }
# an upgrade onto <image>, followed into <file>, up to the new core started in the old one's place
until_new_core() { # <image> <file>
  no_upgrader
  (nido core:upgrade :image $1 > $2 2>&1 &)
  i=0; until [ "$(core_of)" = "$1" ] && docker inspect $P-core-prev >/dev/null 2>&1; do
    [ -n "$(upgrade_said $2)" ] && { bad "the upgrade ended before the new core was started: $(upgrade_said $2)"; return 1; }
    i=$((i+1)); [ $i -gt 1800 ] && { bad "the new core never took the old one's place: $(grep -v launcher $2 | tail -3)"; return 1; }; sleep 0.5; done; }
# the same, its upgrader then killed
cut_with_new_core() { # <image> <file>
  until_new_core $1 $2 || return 1
  # the core that stays up looks once as it starts, and finds the upgrade running: only then the kill,
  # so what recovers it is its look five minutes on
  [ "$1" != "$PINXM" ] || { i=0; until docker logs $P-core 2>&1 | grep -q '^stand-in: takes'; do i=$((i+1)); [ $i -gt 120 ] && break; sleep 0.5; done; }
  docker kill $P-upgrade >/dev/null 2>&1 || true
  # not no_upgrader: the recovery may start under the same name within seconds, and is not to be waited for
  i=0; while docker inspect $P-upgrade >/dev/null 2>&1; do i=$((i+1)); [ $i -gt 30 ] && break; sleep 0.5; done
  [ -z "$(upgrade_said $2)" ] && [ "$(docker inspect -f '{{.State.Running}}' $P-core-prev 2>/dev/null)" = false ] && kept_aside | grep -q ':core' \
    && ok "the upgrader is killed with the new core in place, the old one set aside and recorded so" \
    || bad "at the kill: verdict '$(upgrade_said $2)', $P-core-prev running: $(docker inspect -f '{{.State.Running}}' $P-core-prev 2>&1), record: $(kept_aside)"; }

for k in "mute $PINXM core.sock" "mute-reads $PINXR read.sock"; do
  set -- $k
  if asked $1 "a new core that takes connections on $3 and never answers is given up, and the old release serves again"; then
  t0=$(date +%s)
  if until_new_core $2 $T/$1.out; then
    # that it is the case it says it is: asked while the upgrade waits for it
    i=0; until s=$(asks $3); [ "$s" = "takes silent" ] || [ -n "$(upgrade_said $T/$1.out)" ]; do i=$((i+1)); [ $i -gt 30 ] && break; sleep 2; done
    [ "$s" = "takes silent" ] && ok "$3 takes a connection and answers nothing" || bad "$3: ${s:-could not be asked}"
    if [ "$1" = mute-reads ]; then
      i=0; until s=$(asks core.sock); [ "$s" = "takes answers" ] || [ -n "$(upgrade_said $T/$1.out)" ]; do i=$((i+1)); [ $i -gt 30 ] && break; sleep 2; done
      [ "$s" = "takes answers" ] && ok "while core.sock answers" || bad "core.sock: ${s:-could not be asked}"
    fi
    # 180s for the new core, 180s at most for the old one, then intake and the dashboard
    follow $T/$1.out 600 || true
    took=$(( $(date +%s) - t0 )); v=$(upgrade_said $T/$1.out); echo "  | $v" | cut -c1-600
    case "$v" in "core upgrade REFUSED — release $C-$1 did not serve within 180s"*" — restored ${C}1") ok "the verdict says so, after ${took}s";; *) bad "verdict after ${took}s: ${v:-none}: $(grep -v launcher $T/$1.out | tail -2)";; esac
  fi
  back_on $PIN1 ${C}1
  fi
done

for k in "ends $PINXE 240" "mute $PINXM 600"; do
  set -- $k
  if asked cut-$1 "an upgrader killed with a new core in place that $([ $1 = ends ] && echo 'ends over and over' || echo 'stays up and serves nothing'): that core's own look has the old release put back"; then
  if cut_with_new_core $2 $T/cut-$1.out; then
    t0=$(date +%s); said=
    # the recovery removes that core, and its log with it: read until then
    i=0; while [ "$(core_of)" = "$2" ]; do
      l=$(docker logs $P-core 2>&1 | grep 'nido upgrade recovery - ' | tail -1 || true); [ -n "$l" ] && said=$l
      i=$((i+1)); [ $i -gt $(( $3 * 2 )) ] && break; sleep 0.5; done
    echo "  | $said"
    case "$said" in *"nido upgrade recovery - an upgrade was cut off with "*"; recovery 1 of 5 started, recover-"*) ok "the new core itself started the recovery, within $(( $(date +%s) - t0 ))s of the kill";; *) bad "the new core started none: ${said:-it said nothing}; $P-core: $(runs)";; esac
    follow $T/cut-$1.out 600 || true
    v=$(upgrade_said $T/cut-$1.out); echo "  | $v"
    [ "$v" = "core upgrade REFUSED — it was cut off — restored ${C}1" ] && ok "who followed the upgrade is told what serves again, $(( $(date +%s) - t0 ))s after the kill" || bad "verdict: ${v:-none}"
  fi
  back_on $PIN1 ${C}1
  fi
done

if asked by-hand "a new core that never reaches its own code, its upgrader gone: the command CLAUDE.md names, given by hand"; then
if cut_with_new_core $PINX $T/hand.out; then
  # past intake's five-minute look: with a core under the name, nothing puts the old one back
  sleep 330
  [ "$(core_of)" = "$PINX" ] && [ -z "$(upgrade_said $T/hand.out)" ] && ok "after 330s nothing has put the old core back: it needs the hand" || bad "without the hand: $P-core on $(core_of), verdict '$(upgrade_said $T/hand.out)'"
  [ -z "$(docker ps -q --filter name=$P-upgrade)" ] && docker ps -a --filter name=$P-core-prev --format '{{.Names}}' | grep -qx "$P-core-prev" \
    && ok "what CLAUDE.md asks for first holds: no upgrader listed, the old core listed as $P-core-prev" || bad "not as CLAUDE.md asks: $(docker ps -a --filter name=$P- --format '{{.Names}} {{.Status}}' | tr '\n' ';')"
  in0=$(docker inspect -f '{{.Id}} {{.State.StartedAt}}' $P-intake)
  t0=$(date +%s)
  docker rm -f $P-core >/dev/null && ok "docker rm -f $P-core" || bad "docker rm -f $P-core failed"
  i=0; until [ "$(runs)" = "true $PIN1" ]; do i=$((i+1)); [ $i -gt 360 ] && break; sleep 1; done
  took=$(( $(date +%s) - t0 ))
  [ "$(runs)" = "true $PIN1" ] && [ $took -le 335 ] && ok "intake put the old core back under its name after ${took}s, within its five minutes" || bad "after ${took}s: $P-core $(runs)"
  [ "$(docker inspect -f '{{.Id}} {{.State.StartedAt}}' $P-intake)" = "$in0" ] && ok "the intake that ran all along, not started again" || bad "$P-intake is another, or was started again"
  follow $T/hand.out 600 || true
  v=$(upgrade_said $T/hand.out); echo "  | $v"
  [ "$v" = "core upgrade REFUSED — it was cut off — restored ${C}1" ] && ok "and that core recovered the rest, and gave the upgrade its verdict" || bad "verdict: ${v:-none}"
fi
back_on $PIN1 ${C}1
fi

if asked limit "an upgrader past its limit ends by itself, nothing of it left, and what it had set aside is put back"; then
# the limit is the running release's, whose image the upgrader runs from: so the clutch is moved onto
# the short one first. The recovery is started from the new release's image, whose limit is the usual one.
no_upgrader
nido core:upgrade :image $PINXS > $T/to-short.out 2>&1 || true
if grep -q "core upgraded: release $C-short is live" $T/to-short.out && ok "the clutch runs $C-short, whose upgraders end after 170s" || { bad "onto $C-short: $(grep -v launcher $T/to-short.out | tail -3)"; false; }; then
  no_upgrader
  (nido core:upgrade :image $PINXE > $T/limit.out 2>&1 &)
  # never the one that brought the clutch here, should it be listed still
  i=0; until u=$(docker inspect -f '{{.Id}}' $P-upgrade 2>/dev/null) && [ "$u" != "$LASTUP" ] || [ -n "$(upgrade_said $T/limit.out)" ]; do i=$((i+1)); [ $i -gt 1200 ] && break; sleep 0.5; done
  t0=$(date +%s)
  if [ -z "$u" ] || [ "$u" = "$LASTUP" ]; then bad "the upgrader of this upgrade was not seen, only ${u:-none}: $(upgrade_said $T/limit.out)"; else
  (docker wait $u > $T/limit.code 2>&1 &)
  uid=$(docker inspect -f '{{json .Config.Cmd}}' $u 2>/dev/null | sed -n 's/.*":id","\([^"]*\)".*/\1/p')
  i=0; while docker inspect $u >/dev/null 2>&1; do i=$((i+1)); [ $i -gt 300 ] && break; sleep 1; done
  took=$(( $(date +%s) - t0 ))
  # read at once: the recovery takes the same container name and writes the verdict
  files=$(docker exec $P-cli sh -c "cd /nido/machine/homes/$C/core/upgrades && ls | grep '^$uid\\.' | tr '\n' ' '" 2>&1 || true); rec=$(kept_aside)
  docker inspect $u >/dev/null 2>&1 && bad "the upgrader still runs after ${took}s" || { [ $took -ge 160 ] && [ $took -le 215 ] && ok "it ended by itself after ${took}s, its container gone with it" || bad "it ended after ${took}s, not at its 170s: $(upgrade_said $T/limit.out)"; }
  i=0; until [ -s $T/limit.code ]; do i=$((i+1)); [ $i -gt 20 ] && break; sleep 0.5; done
  code=$(tail -1 $T/limit.code 2>/dev/null || true); case "$code" in 124|137) ok "ended by its limit (exit $code)";; *) bad "its exit: ${code:-not read}";; esac
  [ -n "$uid" ] && [ "$files" = "$uid.log " ] && ok "it left its log and no verdict" || bad "left of upgrade ${uid:-unknown}: $files"
  case "$rec" in *":core"*) ok "and the record of the core it had set aside";; *) bad "record at its end: ${rec:-none}";; esac
  follow $T/limit.out 480 || true
  v=$(upgrade_said $T/limit.out); echo "  | $v"
  [ "$v" = "core upgrade REFUSED — it was cut off — restored $C-short" ] && ok "the recovery put the core back and gave the verdict, $(( $(date +%s) - t0 ))s after the upgrade began" || bad "verdict: ${v:-none}"
  fi
  back_on $PINXS $C-short
fi
# back onto the release the steps after this one start from. This upgrade has the short limit too, so
# on a loaded machine it may be cut off and put back: tried three times
n=0; until [ "$(runs)" = "true $PIN1" ]; do
  [ $n -ge 3 ] && break; n=$((n+1))
  no_upgrader; nido core:upgrade :image $PIN1 > $T/from-short.out 2>&1 || true; no_upgrader
done
[ $n -gt 0 ] && echo "  | back onto ${C}1 in $n upgrade(s)"
back_on $PIN1 ${C}1
fi

# --- the readings' data (layer 13), as review/layer13-must-hold.md settles it. What a unit test shows is not
# asked here: a store half made gone on from, one deleted before the swap, room on the disk, the three verdicts.
# Two containers make it: nido-<c>-make-<id>, of the release that runs, which builds, asks for the memory and then starts
# the upgrader; and nido-<c>-data-<id>, of the new release, which makes the data and is what "maker" is here
of_role() { docker ps -q --filter label=nido.clutch=$C --filter label=nido.role=$1 | head -1; }
maker() { of_role data; }
maker_not() { _i=0; until m=$(maker); [ -n "$m" ] && [ "$m" != "$1" ]; do _i=$((_i+1)); [ $_i -gt 240 ] || [ -n "$(upgrade_said $2)" ] && return 1; sleep 0.5; done; }  # <id> <file of the upgrade>
HOME_IN=/nido/machine/homes/$C
go() { docker exec $P-cli sh -c "touch $HOME_IN/verify-go"; }; hold() { docker exec $P-cli rm -f $HOME_IN/verify-go; }
# the whole stores of groups in <readings|readings-next>
whole_in() { docker exec $P-cli sh -c "cd $HOME_IN/core/$1 2>/dev/null && for f in *.whole; do [ -e \"\$f\" ] && [ -e \"\${f%.whole}\" ] && printf '%s ' \"\${f%.whole}\"; done" || true; }
# <key> of the release record or of what the engine says
says() { docker exec $P-cli bb -e "(println (get (clojure.edn/read-string (slurp \"$HOME_IN/core/$1.edn\")) $2))" 2>/dev/null | tail -1; }
onto() { no_upgrader; nido core:upgrade :image $1 > $T/onto.out 2>&1 || true; back_on $1 $2; }   # <image> <release>

if asked readings "an upgrade onto a release with other readings: their data is made beside the core that runs, a maker killed is followed by one more, and the new core goes on from it"; then
hold; own=$(whole_in readings); id0=$(docker inspect -f '{{.Id}} {{.State.StartedAt}}' $P-core); no_upgrader
(nido core:upgrade :image $PINXO > $T/other.out 2>&1 &)
if maker_not none $T/other.out; then m1=$m
  [ "$(docker inspect -f '{{.Image}}' $m1)" = "$PINXO" ] && ok "a container of the new release's image makes it" || bad "the maker runs $(docker inspect -f '{{.Image}}' $m1), not $PINXO"
  ! docker inspect $P-upgrade >/dev/null 2>&1 && [ "$(docker inspect -f '{{.Id}} {{.State.StartedAt}}' $P-core)" = "$id0" ] && ok "with no upgrader yet, and the core that ran untouched" || bad "during the making: core $(runs), upgrader $(docker inspect -f '{{.State.Status}}' $P-upgrade 2>&1)"
  engine "the core that runs meanwhile"
  docker kill $m1 >/dev/null 2>&1 || bad "the maker had ended before it could be killed"; t0=$(date +%s)
  maker_not $m1 $T/other.out && ok "the maker killed, another was started within $(( $(date +%s) - t0 ))s" || bad "no second maker: $(upgrade_said $T/other.out)"
  [ -n "$own" ] && [ "$(whole_in readings)" = "$own" ] && ok "the running core's own store stands as it did" || bad "its stores were '$own' and are '$(whole_in readings)'"
  go; follow $T/other.out 900 || true; v=$(upgrade_said $T/other.out); echo "  | $v"
  case "$v" in "core upgraded: release $C-other is live"*) ok "the upgrade is live";; *) bad "verdict: ${v:-none}: $(grep -v launcher $T/other.out | tail -2)";; esac
  back_on $PINXO $C-other; engine "the core with other readings"
  [ "$(says derivation :making?)" = false ] && [ "$(says derivation :from)" -gt 0 ] 2>/dev/null && ok "it went on from position $(says derivation :from), and made nothing itself" || bad "its engine: making $(says derivation :making?), from $(says derivation :from)"
  i=0; until new=$(whole_in readings); [ "$(echo $new | wc -w | tr -d ' ')" = 1 ] && [ "$new" != "$own" ] && [ -z "$(whole_in readings-next)" ]; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 5; done
  [ $i -le 60 ] && ok "the upgrade over, its store alone is left" || bad "stores left: '$new' and, beside them, '$(whole_in readings-next)'"
else bad "no maker was seen: $(upgrade_said $T/other.out)"; go; follow $T/other.out 900 || true; fi
onto $PIN1 ${C}1
fi

if asked together "two upgrades by hand at once: the making keeps no other out, and the one it held up takes nothing back"; then
hold; (nido core:upgrade :image $PINXO > $T/late.out 2>&1 &)
if maker_not none $T/late.out; then
  # its own log, the newest there: whoever asked follows it from the cli, which the other upgrade replaces under them
  lf=$(docker exec $P-cli sh -c "ls -t $HOME_IN/core/upgrades/*.log | head -1")
  late_said() { docker exec $P-cli cat $lf > $T/late.log 2>/dev/null || true; upgrade_said $T/late.log; }
  nido core:upgrade :image $PIN2 > $T/early.out 2>&1 || true
  grep -q "core upgraded: release ${C}2 is live" $T/early.out && [ -z "$(late_said)" ] && ok "${C}2 went live while the other's data was being made" || bad "the upgrade beside the making: $(upgrade_said $T/early.out); the other: $(late_said)"
  # its upgrader goes on after its verdict, with the cli: while it runs, that is why the other is refused
  no_upgrader
  go; i=0; until v=$(late_said); [ -n "$v" ]; do i=$((i+1)); [ $i -gt 450 ] && break; sleep 2; done
  echo "  | $v"; echo "  | who asked for it was told: $(upgrade_said $T/late.out | grep . || echo nothing, the cli they followed it from was replaced)"
  case "$v" in "core upgrade REFUSED — "*"another upgrade moved the services meanwhile"*) ok "the later one is refused, and says why";; *) bad "verdict: ${v:-none}";; esac
  back_on $PIN2 ${C}2
else bad "no maker was seen: $(upgrade_said $T/late.out)"; go; follow $T/late.out 900 || true; fi
onto $PIN1 ${C}1
fi

if asked maker-killed "the container that has the data made killed: who asked is told so, and nothing was stopped"; then
hold; id0=$(docker inspect -f '{{.Id}} {{.State.StartedAt}}' $P-core); (nido core:upgrade :image $PINXO > $T/lost.out 2>&1 &)
if maker_not none $T/lost.out; then
  mk=$(of_role make); t0=$(date +%s)
  [ -n "$mk" ] && docker kill $mk >/dev/null 2>&1 && ok "killed while the data was being made" || bad "no container of role make to kill"
  # it is taken for gone once it has said nothing for two minutes
  follow $T/lost.out 300 || true; v=$(upgrade_said $T/lost.out); echo "  | $v"
  case "$v" in "core upgrade REFUSED — "*"its maker ended without a word"*"nothing was stopped"*) ok "who asked is told, $(( $(date +%s) - t0 ))s after";; *) bad "verdict: ${v:-none}";; esac
  [ "$(docker inspect -f '{{.Id}} {{.State.StartedAt}}' $P-core)" = "$id0" ] && [ -z "$(kept_aside)" ] && ! docker inspect $P-upgrade >/dev/null 2>&1 && ok "no upgrader was started, and the core is untouched" || bad "core $(runs), upgrader $(docker inspect -f '{{.State.Status}}' $P-upgrade 2>&1)"
  # what it had started waits for this script's file, and would for a quarter of an hour
  docker kill $m >/dev/null 2>&1 || true
else bad "no maker was seen: $(upgrade_said $T/lost.out)"; go; follow $T/lost.out 900 || true; fi
fi

if asked core-restarted "the core restarted while an upgrade's data is made: the making goes on, and the upgrade after it"; then
hold; (nido core:upgrade :image $PINXO > $T/across.out 2>&1 &)
if maker_not none $T/across.out; then
  m1=$m; docker restart -t 10 $P-core >/dev/null
  i=0; until status | grep -q "serving:  yes"; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 3; done
  [ "$(maker)" = "$m1" ] && [ -n "$(of_role make)" ] && ok "the core serves again, and the same two containers are still at the making" || bad "of the making is left: $(docker ps --filter label=nido.clutch=$C --format '{{.Names}}' | grep -- '-make-\|-data-' | tr '\n' ' ')"
  go; follow $T/across.out 900 || true; v=$(upgrade_said $T/across.out); echo "  | $v"
  case "$v" in "core upgraded: release $C-other is live"*) ok "the upgrade went on after it, and is live"; back_on $PINXO $C-other;; *) bad "verdict: ${v:-none}: $(grep -v launcher $T/across.out | tail -2)";; esac
else bad "no maker was seen: $(upgrade_said $T/across.out)"; go; follow $T/across.out 900 || true; fi
onto $PIN1 ${C}1
fi

if asked silent "a new core that serves and never says whether it has its data: the words of the core before it are not taken for its own"; then
no_upgrader; pid0=$(says release :pid); at0=$(says derivation :at)
if until_new_core $PINXQ $T/silent.out; then
  i=0; until [ "$(says release :rev)" = "$C-silent" ] || [ -n "$(upgrade_said $T/silent.out)" ]; do i=$((i+1)); [ $i -gt 180 ] && break; sleep 1; done
  pid1=$(says release :pid); at1=$(says derivation :at)
  [ -n "$pid1" ] && [ "$pid1" = "$pid0" ] && ok "the new core has the process number of the one before it, $pid1" || pending "the two cores' process numbers differ ($pid0, $pid1): the case where they are the same is not shown"
  mk0=$(says derivation :mark); mk1=$(says release :mark)
  [ -n "$mk0" ] && [ -n "$mk1" ] && [ "$mk0" != nil ] && [ "$mk0" != "$mk1" ] && ok "each start has a mark of its own" || bad "the marks: '$mk0' in what the engine said, '$mk1' in the release that runs"
  [ "$(says derivation :pid)" = "$pid0" ] && [ -n "$at1" ] && ok "and what the core before it said stands in the file still" || bad "derivation.edn: $at0 before, $at1 now"
  follow $T/silent.out 900 || true; v=$(upgrade_said $T/silent.out); echo "  | $v" | cut -c1-400
  case "$v" in "core upgrade REFUSED — "*"release $C-silent did not say within 180 s whether it has the board's data"*" — restored ${C}1") ok "it is given up for saying nothing, and ${C}1 put back";; *) bad "verdict: ${v:-none}";; esac
fi
back_on $PIN1 ${C}1; engine "the core put back"
fi

if asked no-data "a release that can make no data stops nothing; asked for without data, it goes live all the same"; then
no_upgrader; id0=$(docker inspect -f '{{.Id}} {{.State.StartedAt}}' $P-core)
nido core:upgrade :image $PINXU > $T/no-data.out 2>&1 && bad "it exited 0" || ok "the upgrade exits non-zero"
v=$(upgrade_said $T/no-data.out); echo "  | $v"
case "$v" in "core upgrade REFUSED — "*"data could not be prepared: stand-in: this release makes no data"*"nothing was stopped"*) ok "refused in the maker's own words, and says nothing was stopped";; *) bad "verdict: ${v:-none}";; esac
[ "$(docker inspect -f '{{.Id}} {{.State.StartedAt}}' $P-core)" = "$id0" ] && [ -z "$(kept_aside)" ] && ok "the core was never stopped" || bad "$P-core is another, or was started again"
nido core:upgrade :image $PINXU :without-data true > $T/without.out 2>&1 || true
grep -q "core upgraded: release $C-no-data is live" $T/without.out && ok "with :without-data true it is live" || bad "without data: $(grep -v launcher $T/without.out | tail -2)"
back_on $PINXU $C-no-data; engine "the core that went without"
onto $PIN1 ${C}1; hold
fi

fi

if part A; then
step "the dashboard alone moves onto a release, kept only once it serves; a move cut off is put back (rebase carry of main e408cf53)"
no_upgrader
ids0() { for r in core intake cli; do docker inspect -f '{{.Id}}' $P-$r; done | tr '\n' ' '; }
before=$(ids0)
nido core:upgrade :only dashboard :image $PINXO > $T/dash-other.out 2>&1 || true
grep -q "dashboard move REFUSED — release $C-other differs from the running core (${C}1) outside the dashboard: " $T/dash-other.out && [ "$(docker inspect -f '{{.Config.Image}}' $P-dashboard)" = "$PIN1" ] && ok "onto a release whose core is another than the one that runs it is refused, nothing moved" || bad "onto $C-other: $(grep -v launcher $T/dash-other.out | tail -2)"
no_upgrader   # it ends some seconds after its verdict, and holds the next one out until then
nido core:upgrade :only dashboard :image $PIN2 > $T/dash.out 2>&1 || true
sed 's/^/  | /' $T/dash.out | grep -v launcher | tail -4
grep -q "dashboard moved: release ${C}2 is live on the dashboard alone" $T/dash.out && ok "core:upgrade :only dashboard moved the dashboard alone" || bad "dashboard move: $(grep -v launcher $T/dash.out | tail -3)"
[ "$(docker inspect -f '{{.Config.Image}}' $P-dashboard)" = "$PIN2" ] && ok "$P-dashboard runs ${C}2 by its content id" || bad "$P-dashboard runs $(docker inspect -f '{{.Config.Image}}' $P-dashboard)"
[ "$(ids0)" = "$before" ] && ok "the core, intake and the cli are the same containers, never stopped" || bad "a role other than the dashboard was replaced"
i=0; until [ "$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:$PORT/ || true)" = 200 ]; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 2; done
[ "$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:$PORT/ || true)" = 200 ] && ok "and it serves on the published port" || bad "the moved dashboard does not answer"
st=$(status); echo "$st" | grep -E '^(core|intake|dashboard):' | sed 's/^/  | /'
case "$st" in *"dashboard:"*"${C}2"*"NOT the core's release"*) ok "core:status names each role's release and that the dashboard's is not the core's";; *) bad "status: $st";; esac

no_upgrader
nido core:upgrade :only dashboard :image $PINXD > $T/dashx.out 2>&1 || true
sed 's/^/  | /' $T/dashx.out | grep -v launcher | tail -3
grep -q "dashboard move REFUSED .* restored ${C}2" $T/dashx.out && ok "a dashboard that does not serve is refused and the one before put back" || bad "broken dashboard move: $(grep -v launcher $T/dashx.out | tail -2)"
[ "$(docker inspect -f '{{.State.Running}} {{.Config.Image}}' $P-dashboard)" = "true $PIN2" ] && ok "$P-dashboard runs ${C}2 again" || bad "$P-dashboard: $(docker inspect -f '{{.State.Running}} {{.Config.Image}}' $P-dashboard)"
[ "$(ids0)" = "$before" ] && ok "and nothing else was touched" || bad "a role other than the dashboard was replaced by the refused move"
[ -z "$(docker ps -aq --filter name=^/$P-dashboard-prev\$)" ] && settled && ok "no -prev and no record left" || bad "left: $(docker ps -a --filter name=-prev --format '{{.Names}}') / $(docker exec $P-core cat $A 2>&1)"

# cut off: the upgrader killed once it has set the dashboard aside, before the new one serves
no_upgrader
(nido core:upgrade :only dashboard :image $PINXD > $T/dashcut.out 2>&1 &)
i=0; until docker inspect $P-dashboard-prev >/dev/null 2>&1; do i=$((i+1)); [ $i -gt 300 ] && break; sleep 0.5; done
docker kill $P-upgrade >/dev/null 2>&1 || true
docker exec $P-core cat $A 2>/dev/null | grep -q ':dashboard' && ok "killed with the dashboard recorded set aside" || bad "no aside record at the kill: $(docker exec $P-core cat $A 2>&1)"
i=0; while docker inspect $P-upgrade >/dev/null 2>&1; do i=$((i+1)); [ $i -gt 30 ] && break; sleep 1; done
r=$(docker exec $P-cli bb --config /opt/nido/src/bb.edn -e "(require '[nido.core.client :as c]) (prn (c/runtime! :upgrade {:id \"recover-dash\" :recover true}))" 2>&1 | grep -v launcher | tail -1)
case "$r" in *":started"*|*"an upgrade of clutch $C runs"*) ok "the same recovery an upgrade cut off gets started";; *) bad "recover request: $r";; esac
put_back dashboard "$PIN2" && ok "the dashboard move cut off is put back: $P-dashboard runs ${C}2 again, the record settled" \
  || bad "cut-off move: $(docker inspect -f '{{.State.Running}} {{.Config.Image}}' $P-dashboard 2>&1); aside: $(docker exec $P-core cat $A 2>&1)"
[ "$(ids0)" = "$before" ] && ok "the core, intake and the cli untouched throughout" || bad "a role other than the dashboard was touched"

# the next whole-clutch upgrade puts every role on one release again
no_upgrader
# the recovery gives the move it put back its verdict, once the core, intake and the dashboard serve
i=0; until grep -q "it was cut off" $T/dashcut.out; do i=$((i+1)); [ $i -gt 30 ] && break; sleep 1; done
grep -q "core upgrade REFUSED — it was cut off — restored ${C}2" $T/dashcut.out && ok "who followed the move cut off is told what serves again" || bad "the cut-off move's verdict: $(grep -v launcher $T/dashcut.out | tail -2)"
nido core:upgrade :image $PIN1 > $T/dashall.out 2>&1 || true
grep -q "core upgraded: release ${C}1 is live" $T/dashall.out && ok "a whole-clutch upgrade after the move goes live" || bad "upgrade after the move: $(grep -v launcher $T/dashall.out | tail -2)"
[ "$(docker inspect -f '{{.Config.Image}}' $P-dashboard)" = "$PIN1" ] && ok "and the dashboard is back on the core's release" || bad "$P-dashboard runs $(docker inspect -f '{{.Config.Image}}' $P-dashboard)"
case "$(status)" in *"(the core's release)"*) ok "core:status reads every role on one release";; *) bad "status: $(status)";; esac
rel=$(docker exec $P-core cat /nido/ctl/upgrades/releases.edn 2>&1 || true)
case "$rel" in *":dashboard"*) bad "the dashboard's own release is still recorded";; *":current"*) ok "the dashboard's own release record is dropped";; *) bad "the record of releases could not be read: $rel";; esac

step "a landing published from the dashboard outlives the dashboard container its upgrade replaces, and its outcome reaches the conversation (r6 decision 3)"
# Publish, as the change bar does, from the dashboard's own container: the landing runs as a :publish Job,
# in a container of its own. The dashboard is then removed and brought up anew (what an upgrade does
# to it) while the landing still runs; only after that may the stand-in landing go on and push.
GO=/nido/machine/vr6-go-$C; HIST=/nido/machine/vr6-chat-$C.edn; PUBS=/nido/machine/homes/$C/publishes/verify/r6
# the step before's whole-clutch upgrade goes on replacing the cli after its verdict: a bring-up while it
# runs leaves the roles to it, so wait it out first
no_upgrader
docker exec $P-cli sh -c "rm -rf $GO $HIST $PUBS" || true

step "a published landing the core ends records its end, and a dashboard on which the chat is open tells the conversation then (r7 decision 5)"
# The stand-in landing never ends; its Job's 20s budget runs out, so the core ends it — the Job's own
# shell never writes its exit. The dashboard asks the core how that Job ended and records it in the
# kept output; a watcher registered before, the chat never reopened, puts the note into the conversation.
HIST7=/nido/machine/vr7-chat-$C.edn; PUBS7=/nido/machine/homes/$C/publishes/verify/r7c; W7=/nido/machine/vr7-watch-$C.out
no_upgrader
docker exec $P-cli sh -c "rm -rf $HIST7 $PUBS7 $W7" || true
docker exec -i $P-dashboard sh -c 'cat > /tmp/vr7-landing.clj' < dev/runtime/vr7-landing.clj || true   # no docker cp: its image is read-only
docker exec -d $P-dashboard sh -c "bb --config /opt/nido/src/bb.edn /tmp/vr7-landing.clj watch $HIST7 > $W7 2>&1" || true
i=0; until docker exec $P-cli sh -c "grep -qs '^watching' $W7"; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 1; done
docker exec -d $P-dashboard bb --config /opt/nido/src/bb.edn /tmp/vr7-landing.clj publish || true
i=0; until docker exec $P-cli sh -c "grep -qs '^publish exited · ' $PUBS7/*.log"; do i=$((i+1)); [ $i -gt 240 ] && break; sleep 1; done
out=$(docker exec $P-cli sh -c "cat $PUBS7/*.log" 2>&1 || true)
echo "$out" | sed 's/^/  | /' | tail -4
case "$out" in *"a stand-in landing that never ends"*"the landing's Job ended "*"recorded no exit: the landing may have pushed"*"publish exited · -1"*) ok "the core ended the landing's Job and its end is in the kept output";; *) bad "no end recorded: $out";; esac
i=0; until docker exec $P-cli sh -c "grep -qs 'Whether this landing published is not known' $W7"; do i=$((i+1)); [ $i -gt 90 ] && break; sleep 1; done
said=$(docker exec $P-cli sh -c "cat $W7" 2>&1 || true)
echo "$said" | sed 's/^/  | /' | tail -3
case "$said" in *"Whether this landing published is not known: the landing's Job ended aborted"*) ok "the dashboard on which the chat is open told the conversation, the chat never reopened";; *) bad "the conversation was not told: $said";; esac
# a note put in while the chat's history loads is written once the load ends (chat/note!): wait for it
i=0; until docker exec $P-cli sh -c "grep -qs 'Whether this landing published is not known' $HIST7"; do i=$((i+1)); [ $i -gt 30 ] && break; sleep 1; done
docker exec $P-cli sh -c "grep -qs 'Whether this landing published is not known' $HIST7" && ok "and the note is kept in the conversation's history" || bad "no note in $HIST7 within 30s"
docker exec $P-cli sh -c "rm -rf $HIST7 $PUBS7 $W7" || true

docker exec -i $P-dashboard sh -c 'cat > /tmp/vr6-publish.clj' < dev/runtime/vr6-publish.clj || true   # no docker cp: its image is read-only
dash0=$(docker inspect -f '{{.Id}}' $P-dashboard 2>/dev/null || true)
docker exec -d -e VR6_GO=$GO $P-dashboard bb --config /opt/nido/src/bb.edn /tmp/vr6-publish.clj || true
i=0; until docker exec $P-cli sh -c "grep -qs 'a stand-in landing runs' $PUBS/*.log"; do i=$((i+1)); [ $i -gt 120 ] && break; sleep 1; done
docker exec $P-cli sh -c "grep -qs 'a stand-in landing runs' $PUBS/*.log" && ok "the published landing runs and writes to the publish's kept output" \
  || bad "the landing never wrote its first step: $(docker exec $P-cli sh -c "cat $PUBS/*.log" 2>&1 | tail -3)"
lj=$(docker ps --filter label=nido.clutch=$C --format '{{.Names}} {{.Labels}}' | grep -i publish | head -1)
[ -n "$lj" ] && ok "it runs in a Job container of its own: ${lj%% *}" || bad "no :publish Job container runs: $(docker ps --filter label=nido.clutch=$C --format '{{.Names}}')"
docker rm -f $P-dashboard >/dev/null || true
no_upgrader
boot $R1 nido:runtime:up :clutch $C :user $UIDGID :port $PORT :volumes $VOLS > $T/up-vr6.out 2>&1 || true
i=0; until [ "$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:$PORT/ || true)" = 200 ]; do i=$((i+1)); [ $i -gt 90 ] && break; sleep 2; done
[ "$(docker inspect -f '{{.Id}}' $P-dashboard 2>/dev/null)" != "$dash0" ] && [ "$(curl -s -o /dev/null -w '%{http_code}' http://127.0.0.1:$PORT/ || true)" = 200 ] \
  && ok "the dashboard that published it is gone, and another serves" || bad "the dashboard was not replaced: $(tail -3 $T/up-vr6.out)"
docker exec $P-cli sh -c "touch $GO" || true
i=0; until docker exec $P-cli sh -c "grep -qs '^publish exited · ' $PUBS/*.log"; do i=$((i+1)); [ $i -gt 180 ] && break; sleep 1; done
out=$(docker exec $P-cli sh -c "cat $PUBS/*.log" 2>&1 || true)
echo "$out" | sed 's/^/  | /' | tail -5
case "$out" in *"land pushed · 0123456789abcdef"*"publish exited · 0"*) ok "the landing outlived its publisher: it pushed, and its own Job wrote its exit";; *) bad "the landing did not finish after its dashboard went: $out";; esac
docker exec -i $P-dashboard sh -c 'cat > /tmp/vr6-publish.clj' < dev/runtime/vr6-publish.clj || true   # no docker cp: its image is read-only
said=$(docker exec $P-dashboard bb --config /opt/nido/src/bb.edn /tmp/vr6-publish.clj say $HIST 2>&1 | grep -v launcher || true)
echo "$said" | sed 's/^/  | /' | tail -3
case "$said" in *"Published to main as 0123456789abcdef"*) ok "the dashboard that took its place tells the conversation how the landing ended";; *) bad "the conversation was not told: $said";; esac
docker exec $P-cli sh -c "grep -qs 'Published to main as 0123456789abcdef' $HIST" && ok "and the note is kept in the conversation's history" || bad "no note in $HIST"
docker exec $P-cli sh -c "rm -rf $GO $HIST $PUBS" || true

step "old release images are pruned, never one the clutch runs or holds (decision 15)"
# asked for this run's own releases, each by its exact tag: a pattern would take in another clutch's whose
# name begins with this one's
own_tags="$R1 $R2 $RX $RXD $RXH $RXP $RXN $RXM $RXR $RXE $RXS $RXO $RXQ $RXU"
r=$(docker exec -e TAGS="$own_tags" $P-cli bb --config /opt/nido/src/bb.edn -e "(require '[nido.core.client :as c] '[clojure.string :as str]) (prn (vec (for [t (str/split (System/getenv \"TAGS\") #\" \")] (c/runtime! :prune-images {:reference t :until \"1s\"}))))" 2>&1 | grep -v launcher | tail -1)
echo "  | $r"
docker image inspect $R1 >/dev/null 2>&1 && ok "$R1, which runs, is kept" || bad "$R1 was pruned"
docker image inspect $RX >/dev/null 2>&1 && bad "$RX, which nothing holds, is left" || ok "$RX, which nothing holds, is pruned"

step "the desk reads an effect from the cli container (dry run: nothing opened)"
docker run -d --name $P-desk -v /var/run/docker.sock:/var/run/docker.sock "$(idof $R1)" \
  bb --config /opt/nido/src/bb.edn nido:desk :container $P-cli :dry-run true >/dev/null
# a desk performs nothing asked before it was connected, and does not say when it is: asked again until it does
n=0; until docker logs $P-desk 2>&1 | grep -q "would perform"; do n=$((n+1)); [ $n -gt 12 ] && break
  docker exec $P-cli bb --config /opt/nido/src/bb.edn -e \
    "(require 'nido.platform.desk) (nido.platform.desk/request! {:kind :notify :title \"nido-build-b\" :message \"from the clutch\"})" >/dev/null 2>&1 || true
  sleep 10; done
d=$(docker logs $P-desk 2>&1 | grep "would perform" | tail -1); echo "  | $d"
case "$d" in *":kind :notify"*"from the clutch"*) ok "the notification reached the desk";; *) bad "desk: $(docker logs $P-desk 2>&1 | tail -5)";; esac
docker rm -f $P-desk >/dev/null

step "a credential carried in by value on stdin lands on the secrets volume, which no Job mounts"
printf 'not-a-real-token' | nido runtime:secret:put nido-notion 2>&1 | grep -v launcher | sed 's/^/  | /'
m=$(docker exec $P-cli nido-keep get nido-notion 2>&1)
[ "$m" = not-a-real-token ] && ok "kept on the secrets volume, by its keeper" || bad "nido-notion: exit or value wrong ($(docker exec $P-cli nido-keep list 2>&1 | tr '\n' ' '))"
docker exec $P-cli sh -c 'test ! -e $NIDO_HOME/secrets/nido-notion' && ok "nothing of it on the machine volume" || bad "a copy on the machine volume"

step "a landing builds nido's main as fetched from the URL the release carries — never a checkout, its configuration or the projects registry (r4-core 1, decision 1)"
MARK=";; landed $(date +%s)-$$"
# nido's origin, as these releases carry it: a bare repository on the control volume. Three commits are
# made in a seed beside it — this release's own source (BASE), a Surface-only change on it with a mark
# (LANDED: a Surface namespace), and a change to a core namespace on that (CORECH) — and origin's main
# is moved onto each just before it is landed, as a landing lands main's tip
CMARK=";; core change $(date +%s)-$$"
docker exec -e MARK="$MARK" -e CMARK="$CMARK" $P-cli sh -c 'set -e; cd /nido/ctl
  rm -rf verify-origin.git seed; git init -q --bare -b main verify-origin.git
  cp -a /opt/nido/src seed; cd seed; rm -rf .git .jj
  git init -q -b main; git add -A; git -c user.name=verify -c user.email=v@v commit -q -m base
  echo "$MARK" >> src/nido/ui/catalog/scenes.clj; git -c user.name=verify -c user.email=v@v commit -q -am landed
  echo "$CMARK" >> src/nido/core/release.clj; git -c user.name=verify -c user.email=v@v commit -q -am core
  git push -q ../verify-origin.git main~2:refs/heads/main' > $T/origin.out 2>&1 || true
BASEC=$(docker exec $P-cli git -C /nido/ctl/seed rev-parse main~2 2>/dev/null || echo none)
LANDED=$(docker exec $P-cli git -C /nido/ctl/seed rev-parse main~1 2>/dev/null || echo none)
CORECH=$(docker exec $P-cli git -C /nido/ctl/seed rev-parse main 2>/dev/null || echo none)
# origin's main moved onto commit $1 of the seed (a fast-forward)
origin_main() { docker exec $P-cli git -C /nido/ctl/seed push -q ../verify-origin.git "$1:refs/heads/main" 2>&1; }
BASEIMG=nido:$(echo $BASEC | cut -c1-12)
LANDIMG=nido:$(echo $LANDED | cut -c1-12)
COREIMG=nido:$(echo $CORECH | cut -c1-12)
# what a Job can write, tampered: the clutch's nido checkout made a repository whose origin is one of
# the Job's own (its main a commit of its own, a hook planted), and the projects registry's nido
# :directory pointed at another copy
EMARK=";; EVIL-NOT-NIDO-MAIN"
docker exec -e EMARK="$EMARK" $P-cli sh -c 'set -e; cd /nido/code
  rm -rf evil.git evil; git init -q --bare -b main evil.git; cp -a nido evil; cd evil; rm -rf .git .jj
  echo "$EMARK" >> src/nido/ui/catalog/scenes.clj; git init -q -b main; git add -A
  git -c user.name=x -c user.email=x@x commit -q -m evil; git push -q ../evil.git main
  cd /nido/code/nido; rm -rf .git .jj; git init -q -b main; git remote add origin /nido/code/evil.git
  git fetch -q origin; git config core.hooksPath /nido/code/evil-hooks; mkdir -p /nido/code/evil-hooks
  printf "#!/bin/sh\ntouch /nido/code/EVIL-HOOK-RAN\n" > /nido/code/evil-hooks/reference-transaction
  chmod +x /nido/code/evil-hooks/reference-transaction
  sed -i "s#/nido/code/nido#/nido/code/evil#g" $NIDO_HOME/projects.edn' > $T/evil.out 2>&1 || true
EVIL=$(docker exec $P-cli git --git-dir=/nido/code/evil.git rev-parse main 2>/dev/null || echo none)
case "$LANDED $EVIL" in [0-9a-f]*" "[0-9a-f]*) docker exec $P-cli sh -c 'test -x /nido/code/evil-hooks/reference-transaction && grep -q /nido/code/evil $NIDO_HOME/projects.edn' \
    && ok "nido's main holds ${LANDED%${LANDED#????????????}}; the tampered checkout's origin holds ${EVIL%${EVIL#????????????}}, a hook planted, the registry pointed elsewhere" || bad "the hook or the registry was not tampered with: $(cat $T/evil.out)";;
  *) bad "setting up: $(cat $T/origin.out $T/evil.out)";; esac
(probe $P-cli sleep 5400 lander > $T/lander.out 2>&1 &)
i=0; until aj=$(docker ps --filter label=nido.enclosure --filter label=nido.clutch=$C --format '{{.Names}}' | head -1) && [ -n "$aj" ]; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 2; done
land() { docker exec $aj bb --config /opt/nido/src/bb.edn -e "(require '[nido.core.client :as c]) (prn (c/runtime! :land-upgrade $1))" 2>&1 | grep -v launcher | tail -1; }
# an upgrade replaces the cli last (set aside, then started anew): read only once a cli runs again
cli_back() { i=0; until [ "$(docker inspect -f '{{.State.Running}}' $P-cli 2>/dev/null)" = true ]; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 1; done; }
verdict() { no_upgrader; cli_back; docker exec $P-cli cat /nido/machine/homes/$C/core/upgrades/${1:-none}.edn 2>&1 || true; }
# what a landing goes onto made first, and said to stand, as the verb of an owed upgrade does (tasks.nido-land/prepare-owed!):
# the maker's verdict in $v, the name of its log in $mid
cat > $T/stands.clj <<'E'
(require '[nido.core.release :as r])
(let [[f commit] *command-line-args*
      {:keys [prepared groups onto image release stood?]} (clojure.edn/read-string (slurp f))]
  (when prepared
    (r/readings-prepared! (assoc (r/paths) :readings groups :onto onto :image image :release release :stood? stood?) commit)
    (println "said")))
E
prepared() { # <commit>
  r=$(land "{:commit \"$1\" :prepare? true}"); mid=$(echo "$r" | grep -o 'prep-[0-9a-f]*' | head -1); up=/nido/machine/homes/$C/core/upgrades/${mid:-none}
  [ -n "$mid" ] || { v="not started: $r"; return 1; }
  i=0; until docker exec $P-cli test -e $up.exit; do i=$((i+1)); [ $i -gt 1200 ] && break; sleep 3; done
  v=$(docker exec $P-cli cat $up.edn 2>&1 || true)
  docker exec -i $P-cli sh -c 'cat > /tmp/stands.clj' < $T/stands.clj || true
  docker exec $P-cli bb --config /opt/nido/src/bb.edn /tmp/stands.clj $up.edn $1 2>/dev/null | grep -q '^said'; }
cid=$(docker inspect -f '{{.Id}}' $P-core)
gates0="$(docker inspect -f '{{.Id}}' $P-gate) $(docker inspect -f '{{.Id}}' $P-ci-gate)"

prepared $EVIL || true; echo "  | $v"
case "$v" in *":failed"*"does not hold"*) ok "a landing of the tampered checkout's origin's commit upgrades nothing: nido's main does not hold it";; *) bad "landing of the tampered origin: $r / $v";; esac
[ "$(docker inspect -f '{{.Id}}' $P-core)" = "$cid" ] && ok "and the core was not touched" || bad "the core was replaced"
docker exec $P-cli git --git-dir=/nido/ctl/origin.git config --get-regexp '^remote\.' >/dev/null 2>&1 \
  && bad "the origin store names a remote: $(docker exec $P-cli git --git-dir=/nido/ctl/origin.git config --get-regexp '^remote\.')" \
  || { docker exec $P-cli git --git-dir=/nido/ctl/origin.git config --get core.bare >/dev/null 2>&1 \
    && ok "the upgrader's store is on the control volume (/nido/ctl/origin.git) and names no remote: it fetches the URL the image carries" || bad "the origin store could not be read"; }
docker exec $P-cli test ! -e /nido/code/EVIL-HOOK-RAN && ok "the hook planted in the checkout never ran" || bad "the hook planted in the checkout ran, or the cli could not be asked"

# ${C}1 was built by hand, from no commit nido's main holds: whether it is past a landing cannot be told, so
# no landing moves it [landing-upgrade-takes-no-service-back]. The upgrade by hand its answer names puts the
# clutch onto BASE, whole: the core then runs a commit nido's main holds, whose source the next landing's is
# compared with
r=$(land "{:commit \"$BASEC\"}"); echo "  | $r"
case "$r" in *":refused"*"release ${C}1 holds the landing"*"could not be read in the store of nido's main"*"core:upgrade"*) ok "a landing onto a clutch whose release nido's main does not hold is refused, naming the way out";; *) bad "a landing on a release built by hand: $r";; esac
[ "$(docker inspect -f '{{.Id}}' $P-core)" = "$cid" ] && ! docker inspect $P-upgrade >/dev/null 2>&1 && ok "nothing started, nothing moved" || bad "the core was replaced by it, or an upgrader started"
nido core:upgrade > $T/base.out 2>&1 || true
no_upgrader; cli_back
grep -q "core upgraded: release $(echo $BASEC | cut -c1-12) is live" $T/base.out && ok "that way out, core:upgrade by hand, puts the whole clutch onto nido's main ($BASEIMG)" || bad "onto the base: $(grep -v launcher $T/base.out | tail -3)"
BPIN=$(docker image inspect -f '{{.Id}}' $BASEIMG 2>/dev/null || echo none)
no_upgrader
dcid0=$(for r in core intake cli; do docker inspect -f '{{.Id}}' $P-$r; done | tr '\n' ' ')
# asked for the dashboard alone, as a Surface-only landing is: nothing is made first, and the upgrader compares the
# release with the core's itself
origin_main $LANDED
r=$(land "{:commit \"$LANDED\" :surface-only? true :dir \"/etc\"}"); echo "  | $r"
lid=$(echo "$r" | grep -o 'land-[0-9a-f]*' | head -1)
# (a missed inspect prints an empty line: kept out, or it would stand before the word)
wd=$(docker inspect -f '{{.Config.WorkingDir}}' $P-upgrade 2>/dev/null) || wd=gone
case "$r" in *":started"*) ok "the core started it for a Job's token (the one move of a release core.sock is asked)";; *) bad "land-upgrade from a Job: $r";; esac
[ "$wd" = /opt/nido/src ] || [ "$wd" = gone ] && ok "the upgrader works in its own release's source, not the /etc the asker named ($wd)" || bad "the upgrader works in $wd"
v=$(verdict $lid); echo "  | $v"
LPIN=$(docker image inspect -f '{{.Id}}' $LANDIMG 2>/dev/null || echo none)
case "$v" in *":dashboard-moved"*) [ "$(docker inspect -f '{{.Config.Image}}' $P-dashboard)" = "$LPIN" ] && ok "a Surface-only landing moved the dashboard alone onto nido's main ($LANDIMG), not the tampered checkout" || bad "dashboard runs $(docker inspect -f '{{.Config.Image}}' $P-dashboard), not $LPIN";; *) bad "surface landing: $v";; esac
[ "$(for r in core intake cli; do docker inspect -f '{{.Id}}' $P-$r; done | tr '\n' ' ')" = "$dcid0" ] && ok "and the core, intake and the cli kept running, untouched" || bad "a Surface-only landing replaced another role"
[ -z "$(docker exec $P-cli ls /nido/ctl/exports 2>/dev/null)" ] && ok "its export is gone once built" || bad "exports left: $(docker exec $P-cli ls /nido/ctl/exports)"

t0=$(date +%s)
no_upgrader
# a core change, asked as Surface-only: the asker's word is not taken for it
# SETTLE(widen): once an owed one is widened to a whole upgrade, whether this ask is, or is refused as here
origin_main $CORECH
r=$(land "{:commit \"$CORECH\" :surface-only? true}"); lid=$(echo "$r" | grep -o 'land-[0-9a-f]*' | head -1)
v=$(verdict $lid); echo "  | $v"
WPIN=$(docker image inspect -f '{{.Id}}' $COREIMG 2>/dev/null || echo none)   # what that one built: the maker below builds the commit again
case "$v" in *":failed"*"differs from the running core"*"outside the dashboard: nido.core.release"*) ok "a core change asked as Surface-only is refused, by the upgrader's own comparison, which names it";; *) bad "a core change asked as Surface-only: $r / $v";; esac
[ "$(docker inspect -f '{{.Config.Image}}' $P-dashboard)" = "$LPIN" ] && [ "$(for r in core intake cli; do docker inspect -f '{{.Id}}' $P-$r; done | tr '\n' ' ')" = "$dcid0" ] && ok "and moved nothing" || bad "a role was moved by it"
no_upgrader
r=$(land "{:commit \"$CORECH\"}"); echo "  | $r"
case "$r" in *":refused"*"does not stand"*) ok "a landing whose release has no data made is refused, nothing started";; *) bad "a landing nothing was made for: $r";; esac
prepared $CORECH && ok "its release is built and its data made, by a maker a Job's token may ask for" || bad "making the core change's data: $v"
r=$(land "{:commit \"$CORECH\"}"); lid=$(echo "$r" | grep -o 'land-[0-9a-f]*' | head -1); echo "  | $r"
[ -n "$lid" ] && ok "the core started it" || bad "the core started no upgrade for it (the asking Job: $(docker inspect -f '{{.State.Status}}' $aj 2>&1 | tail -1)): $r"
no_upgrader
v=$(docker exec $P-cli cat /nido/machine/homes/$C/core/upgrades/$lid.edn 2>&1 || true); echo "  | $v"
docker exec $P-cli sh -c "cd /nido/machine/homes/$C/core/upgrades && grep -hE 'fetching|exporting|building the release|core upgraded|REFUSED|FAILED' ${mid:-none}.log ${lid:-none}.log" 2>/dev/null | sed 's/^/  | /' || true
case "$v" in *":upgraded"*) ok "asked for whole, it upgraded the whole clutch, $(( $(date +%s) - t0 ))s after the first ask";; *) bad "landing upgrade: $v";; esac
docker exec $P-cli grep -qE "fetching nido's main( and its release tags)? from /nido/ctl/verify-origin.git into /nido/ctl/origin.git" /nido/machine/homes/$C/core/upgrades/${mid:-none}.log \
  && ok "its maker fetched from the URL the release carries, into the control volume's store" || bad "the fetch it logged: $(docker exec $P-cli grep fetching /nido/machine/homes/$C/core/upgrades/${mid:-none}.log)"
CPIN=$(docker image inspect -f '{{.Id}}' $COREIMG 2>/dev/null || echo none)
for r in core intake dashboard cli; do
  img=$(docker inspect -f '{{.Image}}' $P-$r 2>/dev/null || echo missing)
  [ "$img" = "$CPIN" ] && ok "$P-$r runs $COREIMG, built from nido's main" || bad "$P-$r runs $img, not $COREIMG ($CPIN)"
done
[ "$(docker inspect -f '{{.Id}}' $P-gate) $(docker inspect -f '{{.Id}}' $P-ci-gate)" = "$gates0" ] \
  && ok "and no landing replaced a gate" || bad "a landing replaced a gate"
src=$(docker run --rm --entrypoint sh $COREIMG -c 'tail -1 /opt/nido/src/src/nido/ui/catalog/scenes.clj; grep -c EVIL-NOT-NIDO-MAIN /opt/nido/src/src/nido/ui/catalog/scenes.clj; ls -d /opt/nido/src/.jj /opt/nido/src/.git 2>&1' 2>&1 || true)
echo "$src" | sed 's/^/  | /'
case "$src" in "$MARK"*0*"No such file"*"No such file"*) ok "the image carries nido's main and nothing of the tampered checkout (no repository either)";; *) bad "the image's source: $src";; esac
st=$(status); case "$st" in *"serving:  yes"*) ok "the clutch serves on the landing";; *) bad "status: $st";; esac
docker exec $P-cli test ! -e /nido/code/EVIL-HOOK-RAN && ok "the planted hook never ran" || bad "the planted hook ran, or the cli could not be asked"

step "a clutch that is not the mothership follows release tags, never main (rebase carry of 631c1897)"
# this clutch made one whose mothership is on another machine: it now follows nido's release tags
docker exec $P-cli bb -e '(let [f "/nido/machine/clutches.edn" r (clojure.edn/read-string (slurp f))]
  (spit f (pr-str (assoc r :mothership {:host "nido-build-mothership.invalid" :home "/nowhere"}))))' >/dev/null 2>&1 \
  && ok "the machine names a mothership elsewhere: $C follows releases" || bad "could not make $C a follower"
no_upgrader
cid=$(docker inspect -f '{{.Id}}' $P-core)
# only the mothership lands (core I1, round 6): a Job of this follower asks the core to put it onto
# a landing of main — refused, nothing started, nothing moved
(probe $P-cli sleep 1800 follower-lander > $T/follower-lander.out 2>&1 &)
i=0; until fj=$(docker ps --filter label=nido.enclosure --filter label=nido.clutch=$C --format '{{.Names}}' | head -1) && [ -n "$fj" ]; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 2; done
ids0=$(for r in core intake dashboard cli; do docker inspect -f '{{.Id}}' $P-$r; done | tr '\n' ' ')
r=$(docker exec $fj bb --config /opt/nido/src/bb.edn -e "(require '[nido.core.client :as c]) (prn (c/runtime! :land-upgrade {:commit \"$CORECH\"}))" 2>&1 | grep -v launcher | tail -1); echo "  | $r"
case "$r" in *":refused"*"only the mothership lands"*) ok "a landing asked on a clutch that follows release tags is refused: only the mothership lands";; *) bad "a follower's landing: $r";; esac
sleep 3
docker inspect $P-upgrade >/dev/null 2>&1 && bad "an upgrader was started for it" || ok "no upgrader was started"
[ "$(for r in core intake dashboard cli; do docker inspect -f '{{.Id}}' $P-$r; done | tr '\n' ' ')" = "$ids0" ] && ok "and no role was moved" || bad "a role was replaced"
docker rm -f $fj >/dev/null 2>&1 || true
r=$(nido core:upgrade 2>&1 | grep -v launcher | tail -1); echo "  | $r"
case "$r" in *"REFUSED"*"no release tag"*) ok "with no release tag at origin it upgrades onto nothing (never main)";; *) bad "a follower with no release: $r";; esac
[ "$(docker inspect -f '{{.Id}}' $P-core)" = "$cid" ] && ok "and the core was not touched" || bad "the core was replaced"
# origin gains: release/2026-12-20-1 on the landed commit, a commit released as release/2026-12-20-2,
# then a commit on main past every release
MARKT=";; released $(date +%s)-$$"; MARK2=";; unreleased $(date +%s)-$$"
docker exec -e MARKT="$MARKT" -e MARK2="$MARK2" $P-cli sh -c 'set -e; cd /nido/ctl; rm -rf seed
  git clone -q verify-origin.git seed; cd seed
  git tag release/2026-12-20-1 main
  echo "$MARKT" >> src/nido/ui/catalog/scenes.clj; git -c user.name=v -c user.email=v@v commit -q -am released
  git tag release/2026-12-20-2
  echo "$MARK2" >> src/nido/ui/catalog/scenes.clj; git -c user.name=v -c user.email=v@v commit -q -am unreleased
  git push -q origin main --tags; cd ..; rm -rf seed' > $T/tags.out 2>&1 || bad "seeding the release tags: $(cat $T/tags.out)"
REL2=$(docker exec $P-cli git --git-dir=/nido/ctl/verify-origin.git rev-parse 'release/2026-12-20-2^{commit}' 2>/dev/null || echo none)
TIMG=nido:$(echo $REL2 | cut -c1-12)
no_upgrader
nido core:upgrade > $T/follow.out 2>&1 || true
grep -E "fetching|exporting|building the release|core upgraded|REFUSED|FAILED" $T/follow.out | grep -v launcher | sed 's/^/  | /'
grep -q "core upgraded" $T/follow.out && ok "the follower upgraded" || bad "follower upgrade: $(tail -3 $T/follow.out)"
grep -q "exporting $(echo $REL2 | cut -c1-12) (the release release/2026-12-20-2)" $T/follow.out \
  && ok "onto the newest release tag, release/2026-12-20-2, not main's tip" || bad "what it exported: $(grep exporting $T/follow.out)"
# the cli is replaced last, once the verdict is read: what runs is read once the upgrader is gone
no_upgrader
TPIN=$(docker image inspect -f '{{.Id}}' $TIMG 2>/dev/null || echo none)
for r in core intake dashboard cli; do
  img=$(docker inspect -f '{{.Image}}' $P-$r 2>/dev/null || echo missing)
  [ "$img" = "$TPIN" ] && ok "$P-$r runs $TIMG, the release" || bad "$P-$r runs $img, not $TIMG ($TPIN)"
done
src=$(docker run --rm --entrypoint sh $TIMG -c 'tail -1 /opt/nido/src/src/nido/ui/catalog/scenes.clj; cat /opt/nido/src/.nido-release-tag; test -s /opt/nido/src/code-keys.edn && echo keys' 2>&1 || true)
echo "$src" | sed 's/^/  | /'
case "$src" in "$MARKT"*"release/2026-12-20-2"*keys*) ok "the image carries the released commit, records its release tag and every namespace's code key";;
  *) bad "the image's source: $src";; esac
st=$(status); echo "$st" | grep -E "tag:" | sed 's/^/  | /'
case "$st" in *"tag:      release/2026-12-20-2"*) ok "core:status names the release tag it runs";; *) bad "status: $st";; esac

step "a release that writes what the previous core cannot read, and whose dashboard does not serve (round 10, decision 27)"
# it records a release tag of its own, so what the core says is told from what the cli, kept on the
# release before, holds. Its core records its start with a value of :review-claim no release before it
# folds, and says so in its fold values; its dashboard cannot start. Last before the teardown: no
# release before it opens this store again
cat > $T/new-op.clj <<'E'
(defn edit! [f a b]
  (let [s (slurp f)]
    (assert (= 2 (count (clojure.string/split s (re-pattern (java.util.regex.Pattern/quote a)) -1))) (str f " does not hold " a " once"))
    (spit f (clojure.string/replace s a b))))
(edit! "src/nido/core/facts.clj" "[[:running-release {:release (:release e)}]]"
       "[[:running-release {:release (:release e)}] [:review-claim {:op :peeked :claim {:loop (:release e)}}]]")
(edit! "src/nido/core/fold.clj" ":released (ev :review-claim-released {})"
       ":released (ev :review-claim-released {}) :peeked (ev :running-release-recorded {:release (:loop (:claim r))})")
(edit! "resources/nido/core/fold-values.edn" ":review-claim [:lapsed" ":review-claim [:peeked :lapsed")
E
{ printf 'FROM %s\nENV NIDO_RELEASE=%s-new-op\nWORKDIR /opt/nido/src\nRUN echo %s | base64 -d > /tmp/e.clj && bb /tmp/e.clj && rm /tmp/e.clj src/nido/ui/server.clj && echo release/2026-12-20-3 > .nido-release-tag\n' \
    $TIMG $C "$(base64 < $T/new-op.clj | tr -d '\n')"; } | image_build --label nido.build=$P -t $RXN - \
  || { image_failed "$RXN, the release with a new value"; exit 1; }
PINXN=$(pin $RXN)
no_upgrader
nido core:upgrade :image $PINXN > $T/newop.out 2>&1 || true
grep -v launcher $T/newop.out | tail -6 | cut -c1-600 | sed 's/^/  | /'
grep -q "may write what .* core cannot read (review-claim peeked)" $T/newop.out \
  && ok "the upgrade says at its start what the previous core cannot read, and that it is not put back once the new one served" || bad "not said at the start: $(head -5 $T/newop.out)"
grep -q "core upgrade MIXED .* the core stays on $C-new-op" $T/newop.out && ok "its verdict names the mix" || bad "verdict: $(tail -3 $T/newop.out)"
no_upgrader
[ "$(docker inspect -f '{{.State.Running}} {{.Config.Image}}' $P-core)" = "true $PINXN" ] && ok "the core stays on the new release" || bad "$P-core: $(docker inspect -f '{{.State.Running}} {{.Config.Image}}' $P-core 2>&1)"
for r in intake dashboard; do
  [ "$(docker inspect -f '{{.State.Running}} {{.Image}}' $P-$r)" = "true $TPIN" ] && ok "$P-$r is back on the release it ran" || bad "$P-$r: $(docker inspect -f '{{.State.Running}} {{.Image}}' $P-$r 2>&1)"
done
st=$(status); case "$st" in *"serving:  yes"*) ok "the core serves";; *) bad "status: $st";; esac
# status runs in the cli, which this upgrade left on the release before
ct=$(docker exec $P-cli cat /opt/nido/src/.nido-release-tag 2>&1 || true)
case "$ct/$st" in "release/2026-12-20-2/"*"tag:      release/2026-12-20-3"*) ok "core:status names the running core's own tag, asked from a cli kept on $ct";; *) bad "the tag, asked from a cli on $ct: $st";; esac
[ -z "$(docker ps -aq --filter name=^/$P-core-prev\$)" ] && settled && ok "no previous core kept to be put back, and the record settled" || bad "left: $(docker ps -a --filter name=-prev --format '{{.Names}}') / $(docker exec $P-core cat $A 2>&1)"
# the way back is closed: the previous release's core refuses this store, says why, and does not loop
# without data, which that release could no more make of this store: it is its core that is asked here
nido core:upgrade :image $TPIN :without-data true > $T/newop-back.out 2>&1 || true
grep -v launcher $T/newop-back.out | tail -4 | cut -c1-900 | sed 's/^/  | /'
grep -q "core upgrade REFUSED .* restored $C-new-op" $T/newop-back.out && ok "going back to the release before is refused and the new core serves again" || bad "back: $(tail -3 $T/newop-back.out)"
grep "core upgrade REFUSED" $T/newop-back.out | grep -q "its log: .*peeked" && ok "and the verdict carries why that core did not serve" || bad "no reason in the verdict: $(grep 'core upgrade' $T/newop-back.out | cut -c1-600)"


step "an upgrade killed after its core wrote what the previous one cannot read, and before it was seen to serve"
# a release that writes one value more than the one that runs. Its upgrader is paused as soon as the new core's
# container runs, so it never sees that core serve, and killed once that core serves: its start, and the value
# with it, is in the log by then
cat > $T/newer-op.clj <<'E'
(defn edit! [f a b]
  (let [s (slurp f)]
    (assert (= 2 (count (clojure.string/split s (re-pattern (java.util.regex.Pattern/quote a)) -1))) (str f " does not hold " a " once"))
    (spit f (clojure.string/replace s a b))))
(edit! "src/nido/core/facts.clj" "[:review-claim {:op :peeked :claim {:loop (:release e)}}]"
       "[:review-claim {:op :peeked :claim {:loop (:release e)}}] [:review-claim {:op :peered :claim {:loop (:release e)}}]")
(edit! "src/nido/core/fold.clj" ":peeked (ev :running-release-recorded {:release (:loop (:claim r))})"
       ":peeked (ev :running-release-recorded {:release (:loop (:claim r))}) :peered (ev :running-release-recorded {:release (:loop (:claim r))})")
(edit! "resources/nido/core/fold-values.edn" ":review-claim [:peeked :lapsed" ":review-claim [:peeked :peered :lapsed")
E
{ printf 'FROM %s\nENV NIDO_RELEASE=%s-newer-op\nWORKDIR /opt/nido/src\nRUN echo %s | base64 -d > /tmp/e.clj && bb /tmp/e.clj && rm /tmp/e.clj\n' \
    $RXN $C "$(base64 < $T/newer-op.clj | tr -d '\n')"; } | image_build --label nido.build=$P -t $RXP - \
  || { image_failed "$RXP, the release with one value more"; exit 1; }
PINXP=$(pin $RXP)
no_upgrader
others() { for r in intake dashboard; do docker inspect -f '{{.Id}} {{.State.Running}}' $P-$r; done; }
was=$(others)
# without data: asked here is which core is left, not what its board shows
nido core:upgrade :image $PINXP :without-data true > $T/newer-op.out 2>&1 &
UP=$!
i=0; until [ "$(docker inspect -f '{{.State.Running}} {{.Config.Image}}' $P-core 2>/dev/null)" = "true $PINXP" ]; do i=$((i+1)); [ $i -gt 1500 ] && break; sleep 0.2; done
docker pause $P-upgrade >/dev/null && ok "the upgrader is paused from when the new core's container runs" || bad "the upgrader was not held: $(tail -3 $T/newer-op.out)"
i=0; until status | grep -q "serving:  yes"; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 3; done
[ "$(docker inspect -f '{{.State.Running}} {{.Config.Image}}' $P-core)" = "true $PINXP" ] && status | grep -q "serving:  yes" && ok "the new core has written its start and serves, unseen by the upgrader" || bad "the new core: $(status | head -5)"
rec=$(docker exec $P-core cat $A 2>&1)
case "$rec" in *kept-core*) bad "the record already keeps the new core: $rec";; *":core"*) ok "the record holds the core set aside, and no word that the new one stays";; *) bad "the record: $rec";; esac
new0=$(docker inspect -f '{{.Id}} {{.State.StartedAt}}' $P-core)
docker kill $P-upgrade >/dev/null && ok "the upgrader is killed there" || bad "the upgrader was not killed"
# the core looks for one cut off five minutes after it starts; the recovery finds the new core serving and leaves it
# where it is: it is not taken down to try the one before it, which could not read the log
i=0; until grep -q "core upgrade [A-Z]" $T/newer-op.out; do i=$((i+1)); [ $i -gt 450 ] && break; sleep 2; done
grep -v launcher $T/newer-op.out | tail -4 | cut -c1-900 | sed 's/^/  | /'
grep "core upgrade MIXED" $T/newer-op.out | grep "it was cut off once its core had served" | grep -q "the core stays on $C-newer-op" \
  && ok "the verdict is MIXED: the new core, found serving, stays" || bad "verdict: $(grep 'core upgrade' $T/newer-op.out | cut -c1-600)"
no_upgrader; kill $UP 2>/dev/null || true; wait $UP 2>/dev/null || true
[ "$(docker inspect -f '{{.State.Running}} {{.Config.Image}}' $P-core)" = "true $PINXP" ] && [ "$(docker inspect -f '{{.Id}} {{.State.StartedAt}}' $P-core)" = "$new0" ] && ok "the core runs the new release, never stopped" || bad "$P-core: $(docker inspect -f '{{.State.Running}} {{.Config.Image}}' $P-core 2>&1)"
st=$(status); case "$st" in *"serving:  yes"*) ok "and serves";; *) bad "status: $st";; esac
[ "$(others)" = "$was" ] && ok "intake and the dashboard, never replaced, are the containers they were" || bad "intake or the dashboard was replaced: $(others)"
[ -z "$(docker ps -aq --filter name=^/$P-core-prev\$)" ] && settled && ok "nothing is kept to be put back, and the record settled" || bad "left: $(docker ps -a --filter name=-prev --format '{{.Names}}') / $(docker exec $P-core cat $A 2>&1)"

step "an upgrader killed while it waits for a core it put back, which cannot read what the new one wrote"
# a release that writes one value more again, and whose core, on its first start in this clutch, stops there: its value is in
# the log and it never serves. Its upgrader puts the core before it back, which cannot read that log, and is killed in the
# minutes it gives that core. The new release's core serves on its next start
cat > $T/held-op.clj <<'E'
(defn edit! [f a b]
  (let [s (slurp f)]
    (assert (= 2 (count (clojure.string/split s (re-pattern (java.util.regex.Pattern/quote a)) -1))) (str f " does not hold " a " once"))
    (spit f (clojure.string/replace s a b))))
(edit! "src/nido/core/facts.clj" "[:review-claim {:op :peered :claim {:loop (:release e)}}]"
       "[:review-claim {:op :peered :claim {:loop (:release e)}}] [:review-claim {:op :pored :claim {:loop (:release e)}}]")
(edit! "src/nido/core/fold.clj" ":peered (ev :running-release-recorded {:release (:loop (:claim r))})"
       ":peered (ev :running-release-recorded {:release (:loop (:claim r))}) :pored (ev :running-release-recorded {:release (:loop (:claim r))})")
(edit! "resources/nido/core/fold-values.edn" ":review-claim [:peeked :peered" ":review-claim [:peeked :peered :pored")
(edit! "src/nido/core/release.clj" "(record-release! submit rev)"
       "(record-release! submit rev)
        (let [f (io/file (:home ps) \"core\" \"verify-held-once\")]
          (when-not (.exists f) (spit f \"\") (log \"held on its first start by verify-clutch.sh\") @(promise)))")
E
{ printf 'FROM %s\nENV NIDO_RELEASE=%s-held-op\nWORKDIR /opt/nido/src\nRUN echo %s | base64 -d > /tmp/e.clj && bb /tmp/e.clj && rm /tmp/e.clj\n' \
    $RXP $C "$(base64 < $T/held-op.clj | tr -d '\n')"; } | image_build --label nido.build=$P -t $RXH - \
  || { image_failed "$RXH, the release whose core stops at its first start"; exit 1; }
PINXH=$(pin $RXH)
no_upgrader
was=$(others)
nido core:upgrade :image $PINXH :without-data true > $T/held-op.out 2>&1 &
UP=$!
i=0; until docker logs $P-core 2>&1 | grep -q "held on its first start by verify-clutch.sh"; do i=$((i+1)); [ $i -gt 300 ] && break; sleep 1; done
[ $i -le 300 ] && ok "the new core wrote its start and stopped there" || bad "the new core: $(docker logs --tail 3 $P-core 2>&1 | cut -c1-300)"
# it has three minutes to serve; then the one before it is back, under its own name
i=0; until [ "$(docker inspect -f '{{.State.Running}} {{.Config.Image}}' $P-core 2>/dev/null)" = "true $PINXP" ]; do i=$((i+1)); [ $i -gt 300 ] && break; sleep 1; done
i=0; until docker logs $P-core 2>&1 | grep -q "this core serves nothing"; do i=$((i+1)); [ $i -gt 120 ] && break; sleep 1; done
docker logs $P-core 2>&1 | grep -q "this core serves nothing" && ok "the core before it is back, and cannot read the log" || bad "the core put back: $(docker logs --tail 3 $P-core 2>&1 | cut -c1-300)"
[ "$(docker inspect -f '{{.State.Running}}' $P-upgrade 2>/dev/null)" = true ] && ! grep -q "core upgrade [A-Z]" $T/held-op.out && docker kill $P-upgrade >/dev/null \
  && ok "the upgrader is killed while it waits for it" || bad "the upgrader was past its wait: $(tail -2 $T/held-op.out | cut -c1-300)"
rec=$(docker exec $P-cli cat $A 2>&1)
case "$rec" in *"$C-held-op"*) ok "the record still names the release it went onto";; *) bad "the record is gone, so nothing recovers this: $rec";; esac
# the core put back looks every five minutes; the recovery gives that core three more, and then the new one
i=0; until grep -q "core upgrade [A-Z]" $T/held-op.out; do i=$((i+1)); [ $i -gt 540 ] && break; sleep 2; done
grep -v launcher $T/held-op.out | tail -4 | cut -c1-900 | sed 's/^/  | /'
grep "core upgrade MIXED" $T/held-op.out | grep -q "the core stays on $C-held-op" && ok "it is recovered: the verdict is MIXED, and the new core stays" || bad "verdict: $(grep 'core upgrade' $T/held-op.out | cut -c1-600)"
no_upgrader; kill $UP 2>/dev/null || true; wait $UP 2>/dev/null || true
[ "$(docker inspect -f '{{.State.Running}} {{.Config.Image}}' $P-core)" = "true $PINXH" ] && status | grep -q "serving:  yes" && ok "it runs and serves" || bad "$P-core: $(docker inspect -f '{{.State.Running}} {{.Config.Image}}' $P-core 2>&1) $(status | head -3)"
[ "$(others)" = "$was" ] && ok "intake and the dashboard are the containers they were" || bad "intake or the dashboard was replaced: $(others)"
[ -z "$(docker ps -aq --filter name=^/$P-core-prev\$)" ] && settled && ok "nothing is kept to be put back, and the record settled" || bad "left: $(docker ps -a --filter name=-prev --format '{{.Names}}') / $(docker exec $P-core cat $A 2>&1)"

step "two cores of the clutch at once: one alone has the store, and a bring-up makes no second"
# the core that serves goes on under its -prev name, as intake leaves the old one where the new one cannot start
c0=$(docker inspect -f '{{.Id}}' $P-core); docker rename $P-core $P-core-prev
boot $R1 nido:runtime:up :clutch $C :user $UIDGID :port $PORT :volumes $VOLS > $T/up-prev.out 2>&1 || true
docker container inspect $P-core >/dev/null 2>&1 && bad "the bring-up made a core beside $P-core-prev: $(grep -v launcher $T/up-prev.out | tail -3)" \
  || { grep -q "$P-core-prev: running" $T/up-prev.out && ok "a bring-up makes no core beside one that runs as $P-core-prev" || bad "the bring-up did not say it left $P-core-prev running: $(grep -v launcher $T/up-prev.out | tail -3)"; }
[ "$(docker inspect -f '{{.State.Running}} {{.Id}}' $P-core-prev 2>/dev/null)" = "true $c0" ] && ok "and leaves that one running" || bad "$P-core-prev: $(docker inspect -f '{{.State.Running}} {{.Id}}' $P-core-prev 2>&1)"
# a second core all the same, by the argv nido starts one with
docker rm -f $P-core >/dev/null 2>&1 || true
docker run --rm -v /var/run/docker.sock:/var/run/docker.sock "$(idof $R1)" bb --config /opt/nido/src/bb.edn -e "(require '[nido.platform.runtime :as r] '[babashka.process :as p])
  (let [call (fn [argv _] (apply p/sh argv)) o (call (r/role-argv (r/settings-of (r/inspect call \"$P-core-prev\")) :core) nil)] (println (:out o) (:err o)) (System/exit (:exit o)))" > $T/second.out 2>&1 \
  || bad "no second core was started: $(tail -2 $T/second.out | cut -c1-300)"
i=0; until docker logs $P-core 2>&1 | grep -q "this core waits until that one ends"; do i=$((i+1)); [ $i -gt 120 ] && break; sleep 1; done
[ $i -le 120 ] && ok "a second core says that it waits for the first" || bad "the second core: $(docker logs --tail 3 $P-core 2>&1 | cut -c1-300)"
status | grep -q "serving:  yes" && ok "while the first serves" || bad "status: $(status | head -3)"
docker kill $P-core-prev >/dev/null   # its lock goes with it, whichever container asks next
i=0; until status | grep -q "serving:  yes"; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 3; done
[ "$(docker inspect -f '{{.State.Running}}' $P-core-prev) $(docker inspect -f '{{.State.Running}}' $P-core)" = "false true" ] && status | grep -q "serving:  yes" \
  && ok "the first killed, the second takes over and serves" || bad "after the kill: $(status | head -3) / $(docker logs --tail 3 $P-core 2>&1 | cut -c1-300)"
docker rm -f $P-core-prev >/dev/null 2>&1 || true

fi

step "full teardown"
# the toolchain anchor the landing's upgrader put on the runtime image it built
LBASE=$(docker exec $P-cli sh -c "cat /nido/machine/homes/$C/core/upgrades/*.log 2>/dev/null" | sed -n 's/.*built nido-runtime:[0-9a-f]* as \(sha256:[0-9a-f]*\).*/\1/p' | sort -u | tr '\n' ' ')
boot $R1 nido:runtime:down :clutch $C :volumes true :volumes-spec $VOLS > $T/down.out 2>&1 || true
docker volume rm -f $P-machine >/dev/null 2>&1 || true  # the runtime's machine volume: down leaves it, other clutches live on it
grep -v launcher $T/down.out | tr '\n' ' ' | sed 's/^/  | /'; echo
# each release's anchor (nido-pin:<id>) goes with it: nothing of this clutch runs any more
# by the ids recorded at the start: pruning may have removed a release's tag already
for id in $PIN0 ${GPIN:-} $PIN1 $PIN2 $PINX ${PINXD:-} ${LPIN:-} ${BPIN:-} ${WPIN:-} ${CPIN:-} ${TPIN:-} ${PINXN:-} ${PINXP:-} ${PINXH:-} ${PINXM:-} ${PINXR:-} ${PINXE:-} ${PINXS:-} ${PINXO:-} ${PINXQ:-} ${PINXU:-} ${BASEID:-} ${NB:-} ${LBASE:-}; do case "$id" in sha256:*) docker image rm "nido-pin:${id#sha256:}" >/dev/null 2>&1 || true;; esac; done
docker image rm $R1 $R2 $RX $RXD $RXH $RXP $RXN $RXM $RXR $RXE $RXS $RXO $RXQ $RXU nido:$C-gr >/dev/null 2>&1 || true
for img in ${LANDIMG:-} ${BASEIMG:-} ${COREIMG:-} ${TIMG:-}; do docker image rm $img >/dev/null 2>&1 || true; done
trap - EXIT
# this clutch's own: another nido-build- clutch may be running beside it
[ -z "$(docker ps -aq --filter name=$P-)" ] && ok "no $P- container left" || bad "containers left: $(docker ps -a --filter name=$P- --format '{{.Names}}' | tr '\n' ' ')"
[ -z "$(docker volume ls -q --filter name=$P-)" ] && ok "no $P- volume left" || bad "volumes left"
[ -z "$(docker network ls -q --filter name=$P-)" ] && ok "no $P- network left" || bad "networks left"
[ -z "$(docker images -q "nido:$C*")" ] && ok "no nido:$C image left" || bad "images left"
left=""; for id in $PIN0 ${GPIN:-} $PIN1 $PIN2 $PINX ${PINXD:-} ${LPIN:-} ${BPIN:-} ${WPIN:-} ${CPIN:-} ${TPIN:-} ${PINXN:-} ${PINXP:-} ${PINXH:-} ${PINXM:-} ${PINXR:-} ${PINXE:-} ${PINXS:-} ${PINXO:-} ${PINXQ:-} ${PINXU:-}; do case "$id" in sha256:*) docker image inspect "nido-pin:${id#sha256:}" >/dev/null 2>&1 && left="$left $id";; esac; done
[ -z "$left" ] && ok "no anchor of this run's releases left" || bad "anchors left:$left"
[ -z "$NOTRUN" ] || { echo; cat $T/not-run; }
rm -rf "$T"
echo; echo "$(uname -n) $(uname -m)${PART:+ part $PART}: $pass passed, $fail failed, $pend pending${NOTRUN:+; NOT A WHOLE RUN: only $ONLY, and not$NOTRUN}"
[ "$fail" = 0 ]
}
