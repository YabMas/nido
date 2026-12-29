#!/bin/sh
# the run's first line names the tree it runs on (dev/runtime/tree-id.sh; TREE_ROOT, else SRC, else this script's checkout, else $PWD)
_tr=${TREE_ROOT:-${SRC:-$(cd "$(dirname "$0")/../.." 2>/dev/null && pwd)}}; [ -f "$_tr/dev/runtime/tree-id.sh" ] || _tr=$PWD
if [ -f "$_tr/dev/runtime/tree-id.sh" ]; then . "$_tr/dev/runtime/tree-id.sh"; TREE=$(tree_line "$_tr"); echo "$TREE"; else echo "tree unknown (no dev/runtime/tree-id.sh under $_tr)"; exit 1; fi
. "$_tr/dev/runtime/images.sh"  # image_build, image_failed
. "$_tr/dev/runtime/review/in-a-job.sh"  # agents_in_jobs, agents_gone
# One review of nido's, by a real agent, in nido's runtime: a throwaway clutch of its own holds a
# project of one namespace and a canvas of one claim (dev/runtime/review/project), a session changes the
# code that claim reads, and `nido review:loop` runs from it as a person runs it, with claude as the
# reviewer. Looked at: the review runs as a Job in a container of its own, and each agent it asks in
# another; the judge answers, its verdict is recorded and nido land:check reads it back; nothing is left.
#
#   sh dev/runtime/verify-review.sh
#       a stand-in answers in claude's place (dev/runtime/review/claude.standin): no token, no account,
#       and a token made up here goes the way the real one would
#       then the real codex and the real claude each make one call that only reads, in a Job's container
#       of nido's own shape, against a stand-in model with no way out (dev/runtime/review/in-a-job.sh); and
#       a second review by this clutch's core has the real codex as its reviewer, against that stand-in model
#   <what prints a Claude setup-token> | RUN_LOG=<the file this run's output goes to> TOKEN_FD3=1 \
#     sh -c 'exec 3<&0 </dev/null; exec sh dev/runtime/verify-review.sh' > <that file> 2>&1
#       the real claude, on that token's account. Once: it runs only where a run with the stand-in passed
#       on this same tree ($LOGS holds the mark of both), and never a second time while the mark is there.
#
# What it can spend: dev/runtime/review/claude stands before claude in every container of the clutch. It
# lets through only what asks for an answer in a schema (a judge, a lens, a fixer), MAX_CALLS (4) of
# them, each CALL_SECS (600) long and CALL_USD (2) dear at the most, none after RUN_SECS (1500) or once
# the review is over; a review that finds nothing wrong makes two. The account is in the clutch only from
# just before the review until just after it.
# The token is read from fd 3 into this shell, goes on by pipe, and is in no argv, no file but the one on
# the clutch's secrets volume, and no output; that volume goes at the end, and what the run kept is
# searched for it, the count printed and never the text.
# Needs: about 20 GiB of disk; the fukan pin (FUKAN_SRC, default ~/Code/fukan-pin).
set -eu
case $- in *x*) echo "not under sh -x: it would print the token"; exit 2;; esac
cd "$(dirname "$0")/../.."
{ # read whole before any of it runs
C=${C:-build-w}
P=nido-$C
case "$C" in build-*) ;; *) echo "C names a throwaway clutch: build-…"; exit 2;; esac
UIDGID="$(id -u):$(id -g)"
PORT=${PORT:-18937}
R1=nido:${C}1
S=r1
VOLS="machine=$P-machine,code=$P-code,claude=$P-claude,cache=$P-cache"
FUKAN=${FUKAN_SRC:-$( [ -d "$HOME/Code/fukan-pin" ] && echo "$HOME/Code/fukan-pin" || echo "$HOME/Code/fukan")}
MAX_CALLS=${MAX_CALLS:-4}; CALL_SECS=${CALL_SECS:-600}; CALL_USD=${CALL_USD:-2}; RUN_SECS=${RUN_SECS:-1500}
V=/nido/user/.claude/verify-review
CLAIM=canvas.demo.board/every-run-is-listed-once
T=$(mktemp -d)
pass=0; fail=0; pend=0
ok()  { pass=$((pass+1)); echo "  PASS  $*"; }
bad() { fail=$((fail+1)); echo "  FAIL  $*"; }
not_reached() { echo "  NOT REACHED  $*"; }
pending() { pend=$((pend+1)); echo "  PENDING  $*"; }
step() { STEP="$*"; echo; echo "== $*"; }
LOGS=${LOGS:-${TMPDIR:-/tmp}/nido-build-logs}; mkdir -p "$LOGS"
PASSED=$LOGS/review.standin-passed; SPENT=$LOGS/review.token-run
CONTENT=${TREE##*content }

# the token, read whole at once, and fd 3 closed, so nothing started from here on holds it
unset TOKEN; REAL=; TOKEN=  # never one its caller exported, which every command here would inherit
if [ "${TOKEN_FD3:-}" = 1 ]; then
  REAL=1
  TOKEN=$(cat <&3 | tr -d '\r\n'); exec 3<&-
  case "$TOKEN" in sk-ant-oat*) ;; *) echo "what came on fd 3 is no Claude setup-token"; exit 2;; esac
  case "$TOKEN" in *[!A-Za-z0-9_-]*) echo "what came on fd 3 is no Claude setup-token"; exit 2;; esac
  [ "${KEEP:-}" != 1 ] || { echo "KEEP=1 would leave the token up"; exit 2; }
  [ -n "${RUN_LOG:-}" ] && [ -f "$RUN_LOG" ] || { echo "RUN_LOG names the file this run's output goes to, so that it is searched too"; exit 2; }
  [ "$(cat "$PASSED" 2>/dev/null)" = "$CONTENT" ] || { echo "no run with the stand-in passed on this tree ($CONTENT): that one first"; exit 2; }
  [ ! -e "$SPENT" ] || { echo "a run with the token was made already ($SPENT)"; exit 2; }
else
  TOKEN=sk-ant-oat01-standin-$(od -An -N24 -tx1 /dev/urandom | tr -d ' \n')
fi
KEPT=$LOGS/review-$([ -n "$REAL" ] && echo token || echo standin); rm -rf "$KEPT"; mkdir -p "$KEPT"

nido() { v=$1; shift; docker exec -i "$P-cli" bb --config /opt/nido/src/bb.edn "nido:$v" "$@" 2>&1 | grep -v 'nido launcher'; }
in_cli() { docker exec -i "$P-cli" sh -c "$1"; }
sess() { docker exec -i -w /nido/code/demo-worktrees/$S $P-demo-$S sh -c "$1" 2>&1 | grep -v 'nido launcher'; }
# a verb in the session, its exit as the last line; its output kept
verb() { name=$1; shift; sess "$* ; echo \"exit \$?\"" > "$KEPT/$name.out"; tail -1 "$KEPT/$name.out" | sed 's/^exit //'; }
show() { grep -v '^$' "$KEPT/$1.out" | tail -${2:-12} | cut -c1-240 | sed 's/^/  | /'; }
q() { docker exec -i -w /opt/nido/src $P-core bb --config /opt/nido/src/bb.edn -e "
(require 'nido.boot.launcher) (nido.boot.launcher/bind!)
(require '[nido.core.client :as c] '[nido.coordinator.work :as w] '[nido.coordinator.work.core :as wc]
         '[nido.coordinator.record.workstream :as ws] '[nido.coordinator.record.fabric :as rf] '[babashka.fs :as fs])
$1" 2>&1 | grep -v 'nido launcher'; }
# the runtime's raw socket: only ever beside an image named by its content id
idof() { docker image inspect -f '{{.Id}}' "$1"; }
boot() { img=$(idof "$1"); shift; docker run --rm -v /var/run/docker.sock:/var/run/docker.sock "$img" bb --config /opt/nido/src/bb.edn "$@"; }
ids_left() { { docker ps -aq --no-trunc --filter label=nido.clutch=$C; docker ps -aq --no-trunc --filter name=^/$P-; } | sort -u; }
vols_left() { docker volume ls -q | grep "^$P-" || true; }

clear_clutch() {
  ids=$(docker ps -aq --filter label=nido.clutch=$C); [ -n "$ids" ] && docker rm -f $ids >/dev/null 2>&1 || true
  # what carries no label of the clutch's goes by its exact name: a prefix is a longer clutch's too
  for x in gate ci-gate signer gate-prev ci-gate-prev signer-prev; do docker rm -f "$P-$x" >/dev/null 2>&1 || true; done
  agents_gone $P-agent; docker rm -f $P-judge-model >/dev/null 2>&1 || true
  for v in machine code claude cache ctl secrets signer signer-key; do docker volume rm -f $P-$v >/dev/null 2>&1 || true; done
  docker network rm $P $P-api $P-ci >/dev/null 2>&1 || true
}
# both images this run built, the release and the one with the limit over it, each with the anchor its build put
clear_images() {
  id=$(docker image inspect -f '{{.Id}}' $R1 2>/dev/null) && docker image rm $R1 "nido-pin:${id#sha256:}" >/dev/null 2>&1 || true
  [ -z "${BARE:-}" ] || docker image rm "nido-pin:${BARE#sha256:}" >/dev/null 2>&1 || true
}
# how many files below <paths> hold the text on stdin
held() { grep -rlF -f - "$@" 2>/dev/null | wc -l | tr -d ' '; }
cleanup() {
  [ -n "${EVENTS:-}" ] && kill "$EVENTS" 2>/dev/null || true
  [ "${KEEP:-}" = 1 ] && { echo "KEEP=1: left up"; rm -rf "$T"; return; }
  clear_clutch; clear_images
  # a run that ended before its own last steps says the same of its teardown
  [ -n "${DONE:-}" ] || echo "  | taken down: $(ids_left | grep -c .) container(s) and $(vols_left | grep -c .) volume(s) left; $(printf '%s\n' "$TOKEN" | held "$LOGS" "$T" ${RUN_LOG:+"$RUN_LOG"}) file(s) of what it kept hold the token"
  TOKEN=
  rm -rf "$T"
}
trap 'e=$?; [ -n "${DONE:-}" ] || { echo; echo "  FAIL  died (exit $e) at the step: ${STEP:-before the first}"; }; cleanup' EXIT
trap 'exit 130' INT TERM

if [ -n "$REAL" ]; then echo "with the real claude: at most $MAX_CALLS calls of ${CALL_SECS}s and \$$CALL_USD, none after ${RUN_SECS}s"; else echo "with the stand-in: no account is asked"; fi

step "images ($(uname -m)): this checkout's release, its claude behind the limit"
t0=$(date +%s)
bb nido:runtime:image:build :commit ${C}1 > $T/img.out 2>&1 || { image_failed "nido:runtime:image:build" $T/img.out; exit 1; }
BARE=$(docker image inspect -f '{{.Id}}' $R1)
mkdir $T/ctx; cp dev/runtime/review/claude dev/runtime/review/claude.standin $T/ctx/
[ -n "$REAL" ] && echo claude.real > $T/ctx/claude.next || echo claude.standin > $T/ctx/claude.next
# its origin is nobody's: this clutch fetches no main
cat > $T/ctx/Dockerfile <<DOCKER
FROM $R1
USER 0
RUN mv /opt/nido/bin/claude /opt/nido/bin/claude.real && echo http://$P-none:8080/nido.git > /opt/nido/src/resources/runtime/release.origin
COPY --chmod=0755 claude claude.standin /opt/nido/bin/
COPY --chmod=0644 claude.next /opt/nido/bin/
USER $(docker image inspect -f '{{.Config.User}}' $R1 | sed 's/^$/0/')
DOCKER
image_build --label nido.build=$P -t $R1 $T/ctx || { image_failed "$R1, its claude behind the limit"; exit 1; }
ok "$R1 built in $(( $(date +%s) - t0 ))s"

step "a throwaway clutch, and its project: one namespace, one claim"
clear_clutch
boot $R1 nido:runtime:up :clutch $C :user $UIDGID :port $PORT :volumes $VOLS :zone Europe/Paris > $T/up.out 2>&1 || true
i=0; until nido core:status | grep -q "serving:  yes"; do i=$((i+1)); [ $i -gt 100 ] && break; sleep 3; done
nido core:status | grep -q "serving:  yes" && ok "the core serves" || { bad "the core does not serve: $(tail -5 $T/up.out)"; exit 1; }
COPYFILE_DISABLE=1 tar -C "$FUKAN" --exclude ./.jj --exclude ./.git --exclude ./.cpcache -cf - . | in_cli 'mkdir -p /nido/code/fukan-pin && tar -C /nido/code/fukan-pin -xf - 2>/dev/null'
COPYFILE_DISABLE=1 tar -C dev/runtime/review/project --exclude ./.cpcache -cf - . | in_cli 'mkdir -p /nido/code/seed && tar -C /nido/code/seed -xf - 2>/dev/null'
in_cli "set -e; mkdir -p /nido/code/git $V; git init -q --bare -b main /nido/code/git/demo.git
  cd /nido/code/seed; git init -q -b main; git add -A; git -c user.name=verify -c user.email=v@v commit -q -m 'The project under review'
  git push -q /nido/code/git/demo.git main; cd /nido/code; rm -rf seed; jj git clone --colocate /nido/code/git/demo.git demo" > $T/seed.out 2>&1 || { bad "the project was not made: $(tail -3 $T/seed.out)"; exit 1; }
nido project:add demo /nido/code/demo | sed 's/^/  | /'
in_cli 'mkdir -p $NIDO_HOME/projects/demo; echo "{:services []}" > $NIDO_HOME/projects/demo/session.edn'
printf 'Verify Review <verify@nido.invalid>' | nido runtime:secret:put nido-committer | grep -q "Stored nido-committer" && ok "the clutch's committer is stored" || { bad "nido-committer was not stored"; exit 1; }
real=$(cat resources/runtime/release.origin)
o=$(in_cli 'cat /opt/nido/src/resources/runtime/release.origin; cd /nido/code/demo; jj git remote list')
case "$o" in *"$real"*|*github*) bad "something here names a real origin: $o"; exit 1;; *"$P-none:8080"*demo.git*) ok "nothing here names a real origin";; *) bad "the origins here could not be read: $o"; exit 1;; esac
# nothing asks an account before it is there: every call is refused until the limits are written
set +e  # from here every check reports, and the run goes on to the teardown

step "a workstream's session, and its change: the code one claim reads"
q "(let [id (:id (ws/create! :demo {:external-refs []}))]
     (w/activate! \"demo\" id {:unit \"$S\"}) (ws/deactivate! :demo id nil (fn [_] nil)) (println (str \"opened:\" id)))" > $T/open.out
WS=$(sed -n 's/^opened:\(ws-[0-9a-z-]*\).*/\1/p' $T/open.out | head -1)
i=0; until q "(when (= :ready (get-in (wc/state :demo \"$WS\") [:units \"$S\" :session :status])) (println \"ready:yes\"))" | grep -q '^ready:yes'; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 5; done
if [ -z "$WS" ] || [ "$(docker inspect -f '{{.State.Running}}' $P-demo-$S 2>/dev/null)" != true ]; then
  bad "no session of a workstream came up: $(tail -5 $T/open.out)"; not_reached "the review"; exit 1; fi
sess "sed -i 's/(str (:id run))/(-> run :id str)/' src/demo/board.clj; jj describe -m 'Read the id by threading' >/dev/null 2>&1; jj --quiet diff --summary" > $KEPT/change.out
[ "$(sed '/^$/d' $KEPT/change.out)" = "M src/demo/board.clj" ] && ok "$WS changes src/demo/board.clj and nothing else" || { bad "the change: $(cat $KEPT/change.out)"; not_reached "the review"; exit 1; }
r=$(verb design-check nido design:check); [ "$r" = 0 ] && ok "its canvas checks out" || { bad "design:check exits $r"; show design-check; not_reached "the review"; exit 1; }
r=$(verb check-before nido land:check :ask false)
[ "$r" = 1 ] && grep -q "no review has seen the change as it is" $KEPT/check-before.out && grep -q "$CLAIM" $KEPT/check-before.out \
  && ok "land:check refuses it before the review: the one claim is unjudged, and no review has seen the change" || { bad "land:check before the review exits $r"; show check-before; }
if ! in_cli "cat $V/refused 2>/dev/null; ls $V" > $KEPT/calls-before.out; then bad "what was asked before the review could not be read"
elif grep -q '^call\.' $KEPT/calls-before.out; then bad "a call was let through before the review"; else ok "no agent was asked yet"; fi

step "the account, for the review alone"
now=$(in_cli 'date +%s' | tr -d '\r')
[ -n "$REAL" ] || { printf '%s' "$TOKEN" | in_cli "sha256sum | cut -d' ' -f1 > $V/standin.sha256"; }
in_cli "printf 'max=%s\nuntil=%s\nsecs=%s\nusd=%s\n' $MAX_CALLS $((now + RUN_SECS)) $CALL_SECS $CALL_USD > $V/limits"
before=$(ids_left)
docker events --filter type=container --filter label=nido.clutch=$C --filter event=start --format '{{.Actor.ID}} {{.Actor.Attributes.name}}' > $KEPT/started 2>/dev/null & EVENTS=$!
sleep 2
[ -z "$REAL" ] || date > "$SPENT"
# accounts/add!, not container:token:add, which asks the account a question first
if printf '%s' "$TOKEN" | docker exec -i -w /opt/nido/src $P-cli bb --config /opt/nido/src/bb.edn \
  -e '(require (quote [nido.platform.claude-accounts :as a]) (quote nido.boot.launcher)) (nido.boot.launcher/bind!) (when-not (:added (a/add! "verify" (slurp *in*))) (System/exit 1))' >/dev/null 2>&1
then ok "it is stored"; else bad "the account was not stored"; not_reached "the review"; exit 1; fi
# asked of nido-keep: the secrets' directory opens to it alone, so a test in it is answered no whatever it holds
in_cli 'nido-keep list | grep -qx claude-token-verify && test ! -e "$NIDO_HOME/secrets/claude-token-verify"' && ok "on the secrets volume, not the home" || bad "it is not where the clutch's secrets are"

step "nido review:loop, with claude as the reviewer"
t0=$(in_cli 'date +%s' | tr -d '\r')
r=$(verb review timeout -k 30 $((RUN_SECS + 120)) nido review:loop :reviewer claude :max-rounds 2 :budget 10m :wall-clock 20m)
# nothing is spent past here, whatever is still up
in_cli "touch $V/closed" || bad "the limit was not closed"
nido container:token:remove verify > $T/remove.out
in_cli 'k=$(nido-keep list) && ! printf "%s\n" "$k" | grep -qx claude-token-verify' && ok "the review is over, and the account is gone from the clutch" || bad "the account is still in the clutch: $(tail -2 $T/remove.out)"
took=$(( $(in_cli 'date +%s' | tr -d '\r') - t0 )); show review 14
in_cli "cd $V; for c in call.*; do [ -d \$c ] && echo \"\$c \$(tr '\n' ' ' < \$c/who)\"; done; [ -e token-in-argv ] && echo token-in-argv; sed 's/^/refused /' refused 2>/dev/null; true" > $KEPT/calls.out
sed 's/^/  | /' $KEPT/calls.out | cut -c1-240
n=$(grep -c '^call\.' $KEPT/calls.out)
[ "$n" -ge 1 ] && [ "$n" -le "$MAX_CALLS" ] && ok "$n call(s) of $MAX_CALLS, in ${took}s" || bad "$n call(s) of $MAX_CALLS, in ${took}s"
grep -q '^token-in-argv' $KEPT/calls.out && bad "a call had the token in its argv" || ok "no call had the token in its argv"
q "(let [root (rf/project-fabric-dir \"demo\")]
     (doseq [f (fs/glob root \"review/*/{judge,lens}-*-launch.edn\")] (println (str \"launch:\" (fs/file-name f) \" \" (slurp (str f)))))
     (doseq [f (fs/glob root \"review/*/judge-*-out.json\")] (println (str \"answer:\" (slurp (str f)))))
     (doseq [r (rf/read-project-records \"demo\") :when (and (= \"$CLAIM\" (:subject r)) (= \"truth\" (name (:aspect r))))]
       (println (str \"record:\" (name (:verdict r)) \" \" (:id r) \" traced at \" (count (:trace r)))))
     (doseq [e (ws/entries-of :demo \"$WS\" :review)] (println (str \"entry:\" (pr-str (select-keys e [:status :rounds :judged :at-stake :live :agent :error])))))
     (doseq [r (:rows (c/accounting ${t0}000 (System/currentTimeMillis))) :when (#{:review :review-judge :review-fixer} (:type r))]
       (println (str \"job:\" (name (:type r)) \" \" (:outcome r) \" in \" (pr-str (:enclosures r))))))" > $KEPT/records.out
sed 's/^/  | /' $KEPT/records.out | cut -c1-400
answer=$(sed -n 's/^record:\([a-z]*\) impl-.*/\1/p' $KEPT/records.out | tail -1)
if grep -q "^answer:.*\"$CLAIM\"" $KEPT/records.out; then ok "the judge answered for the claim"; else bad "the judge gave no answer for the claim: $(grep '^launch:' $KEPT/records.out | cut -c1-300)"; fi
[ -n "$answer" ] && ok "its verdict is recorded: $answer" || bad "no verdict on the claim is recorded"
grep -q '^entry:.*:judged [1-9]' $KEPT/records.out && ok "and the review is on the workstream" || bad "no :review entry that counts a judgement"
cat $KEPT/started | cut -c1-12 | sort -u > $T/started.ids
if [ "$(grep -c '^job:review ' $KEPT/records.out)" = 1 ]; then ok "the review ran as one Job"; else bad "$(grep -c '^job:review ' $KEPT/records.out) review Jobs, not 1"; fi
apart=0; hosts=$(sed -n 's/^call\..* host=\([^ ]*\) .*/\1/p' $KEPT/calls.out)
for h in $hosts; do grep -qx "$h" $T/started.ids && [ "$h" != "$(docker exec $P-demo-$S hostname)" ] && apart=$((apart+1)); done
[ "$n" -ge 1 ] && [ $apart = "$n" ] && [ "$(echo "$hosts" | sort -u | grep -c .)" = "$n" ] && ok "each agent ran in a container of its own, started for it" || bad "where the agents ran: $hosts"
reading=$(grep -c 'writes=no asks=\(judge\|lens\)' $KEPT/calls.out); asked=$(grep -c 'asks=\(judge\|lens\)' $KEPT/calls.out)
[ "$asked" -ge 1 ] && [ "$reading" = "$asked" ] && ok "and none of the $asked that only read could write the worktree" || bad "$reading of the $asked calls that only read were kept from the worktree"
grep '^job:review-judge ' $KEPT/records.out | grep -v ' in nil$' | grep -q . && ok "as Jobs the review opened" || bad "no judge's Job is recorded"

step "nido land:check reads it back, asking nobody"
c=$(verb check-after nido land:check :ask false); show check-after 6
if [ "$r" = 0 ] && [ "$answer" = holds ]; then
  ok "the review ends clear"
  [ "$c" = 0 ] && ok "and land:check, which refused the change before, passes it" || bad "land:check exits $c after a review that ended clear"
elif [ -n "$answer" ] && [ "$r" = 2 ] && grep -q '^entry:.*:status :agent' $KEPT/records.out; then
  # an agent's own judgement of the change: that it is recorded and read back is this script's, what it says a person's
  [ "$c" = 1 ] && ok "the review names something owed, and land:check refuses the change for it" || bad "the review names something owed, and land:check exits $c"
  pending "what the review found is a person's to read: $KEPT/review.out"
else bad "review:loop exits $r with the claim '$answer', and land:check exits $c"; fi

step "nothing is left running"
i=0; while :; do now_ids=$(ids_left); [ "$now_ids" = "$before" ] && break; i=$((i+1)); [ $i -gt 36 ] && break; sleep 5; done
if [ "$now_ids" = "$before" ]; then ok "the clutch's containers are those of before the review"; else
  bad "more or fewer containers than before the review: $(docker ps -a --filter label=nido.clutch=$C --format '{{.Names}} {{.Status}};' | tr '\n' ' ')"; fi
kill "$EVENTS" 2>/dev/null; wait "$EVENTS" 2>/dev/null; EVENTS=
# the shell that lists them is itself among them, so a listing that was made is never without it
procs=$(docker exec $P-demo-$S sh -c 'for f in /proc/[0-9]*/cmdline; do tr "\0" " " < $f 2>/dev/null; echo; done')
p=$(printf '%s\n' "$procs" | grep -c 'claude --\|review:loop')
printf '%s\n' "$procs" | grep -q 'for f in /proc/' || p="an unread number of"
[ "$p" = 0 ] && ok "no agent and no review runs in the session" || bad "$p process(es) of the review still run in the session"
wl=$(sess 'jj --ignore-working-copy workspace list && echo listed:yes'); w=$(printf '%s\n' "$wl" | grep -c 'nido-base-')
printf '%s\n' "$wl" | grep -q '^listed:yes' || w="an unread number of"
[ "$w" = 0 ] && ok "no working copy the review made is left" || bad "$w working copies of the review's are left"

if [ -z "$REAL" ]; then
step "a judge the live core starts through the live gate: nido review:loop with the real codex, against a stand-in model"
# a Job that only reads is on the runtime's default network, not the clutch's: so is the model, met by its address. No
# login and no account is there, and codex is told of no other model
docker create --name $P-judge-model -e COMMAND=command-live.sh -e CLUTCH=$C --entrypoint python3 $BARE -u /s/model.py >/dev/null \
  && docker cp dev/runtime/review/in-a-job $P-judge-model:/s >/dev/null 2>&1 && docker start $P-judge-model >/dev/null
at=$(docker inspect -f '{{range .NetworkSettings.Networks}}{{.IPAddress}}{{end}}' $P-judge-model)
printf 'model = "standin"\nmodel_provider = "s"\n[model_providers.s]\nname = "s"\nbase_url = "http://%s:8080/v1"\nwire_api = "responses"\n' "$at" | in_cli 'cat > /nido/user/.codex/config.toml'
sess "sed -i 's/(-> run :id str)/(str (get run :id))/' src/demo/board.clj; jj describe -m 'Read the id by get' >/dev/null 2>&1; jj --quiet diff --summary" > $KEPT/change-codex.out
in_cli 'grep -q "get run :id" /nido/code/demo-worktrees/'$S'/src/demo/board.clj' && ok "the code its claim reads is changed again, so a judge is due" || bad "the second change: $(cat $KEPT/change-codex.out)"
# by a review's Jobs alone: nido asks claude for a board title or a conductor's turn beside it, and is refused
asked_claude() { in_cli "{ grep -h '^job=review-' $V/call.*/who; grep ' review-[a-z]*-[0-9a-f]*\$' $V/refused; } 2>/dev/null | wc -l" | tr -d ' \r'; }
c0=$(asked_claude); t1=$(in_cli 'date +%s' | tr -d '\r')
docker events --filter type=container --filter label=nido.clutch=$C --filter event=start --format '{{.Actor.ID}} {{.Actor.Attributes.name}}' > $KEPT/started-codex 2>/dev/null & EVENTS=$!
sleep 2
r=$(verb review-codex timeout -k 30 900 nido review:loop :reviewer codex :max-rounds 1 :budget 5m :wall-clock 12m); show review-codex 10
kill "$EVENTS" 2>/dev/null; wait "$EVENTS" 2>/dev/null; EVENTS=
docker logs $P-judge-model > $KEPT/judge-model.out 2>&1
[ "$r" = 0 ] && ok "the review ends clear" || bad "review:loop with codex exits $r"
grep -q '^ASKED verdicts' $KEPT/judge-model.out && grep -q '^ASKED defects' $KEPT/judge-model.out && ok "codex was asked for the judge's verdicts and the lens's defects" || bad "what codex was asked: $(grep '^ASKED' $KEPT/judge-model.out | tr '\n' ' '; tail -2 $KEPT/judge-model.out | cut -c1-300)"
[ "${c0:-0}" -ge 1 ] && [ "$(asked_claude)" = "$c0" ] && ok "and claude, which would stand in for it, was not" || bad "claude was called in codex's place"
q "(doseq [f (fs/glob (rf/project-fabric-dir \"demo\") \"review/*/judge-*-out.json\") :when (<= ${t1}000 (.toMillis (fs/last-modified-time f)))] (println (str \"answer:\" (slurp (str f)))))
   (doseq [r (rf/read-project-records \"demo\") :when (and (= \"$CLAIM\" (:subject r)) (= \"truth\" (name (:aspect r))))] (println (str \"record:\" (name (:verdict r)) \" \" (:id r))))
   (doseq [r (:rows (c/accounting ${t1}000 (System/currentTimeMillis))) :when (= :review-judge (:type r))] (println (str \"job:\" (:outcome r) \" in \" (pr-str (:enclosures r)))))" > $KEPT/records-codex.out
sed 's/^/  | /' $KEPT/records-codex.out | cut -c1-300
grep -q "^answer:.*\"$CLAIM\".*holds" $KEPT/records-codex.out && [ "$(grep -c '^record:holds impl-' $KEPT/records-codex.out)" -gt "$(grep -c '^record:holds impl-' $KEPT/records.out)" ] \
  && ok "its answer for the claim was read and is one record more" || bad "codex's answer is not in the record"
sed 's/\\n/\
/g' $KEPT/judge-model.out > $T/judge.said
n=$(grep -c '^host=\|"host=' $T/judge.said); hosts=$(sed -n 's/^host=\([0-9a-f]*\) .*/\1/p' $T/judge.said | sort -u)
apart=0; for h in $hosts; do grep -q "^$h.* nido-ctr-" $KEPT/started-codex && apart=$((apart+1)); done
[ "$n" -ge 2 ] && [ "$apart" = "$n" ] && ok "each of its $n commands ran in a Job's container of the clutch's own, which the gate made" || bad "where codex's commands ran: $(echo $hosts); $n command(s)"
[ "$(grep -cx 'reads: 1' $T/judge.said)" = "$n" ] && ok "each read the code under review" || bad "the code was not read: $(grep '^RESULT' $KEPT/judge-model.out | cut -c1-400)"
for x in "writes the worktree" "writes the code volume" "writes the home" "writes the cache" "sees a core socket" "reaches a signer" "holds a credential"; do
  [ "$n" -ge 1 ] && [ "$(grep -cx "$x: no" $T/judge.said)" = "$n" ] && ok "none of them $x" || bad "asked whether it $x: $(grep "^$x" $T/judge.said | sort | uniq -c | tr '\n' ' ')"; done
[ "$(grep -c '^NoNewPrivs:.*1$' $T/judge.said)" = "$n" ] && ok "nor can gain a privilege" || bad "what they can gain: $(grep NoNewPrivs $T/judge.said | tr '\n' ' ')"
docker rm -f $P-judge-model >/dev/null 2>&1; in_cli 'rm -f /nido/user/.codex/config.toml'

step "the limit, asked of the wrapper itself, and the real claude's reading of nido's words"
ask() { docker exec -i -e CLAUDE_CODE_OAUTH_TOKEN $P-cli claude "$@" < /dev/null 2>&1; }
ask --print --json-schema '{"properties":{"defects":{}}}' > $T/closed.out
grep -q "the run is closed" $T/closed.out && ok "nothing more is let through once the review is over" || bad "after the review: $(tail -1 $T/closed.out)"
in_cli "rm $V/closed"; export CLAUDE_CODE_OAUTH_TOKEN="$TOKEN"
ask -p hello > $T/plain.out; grep -q "no answer in a schema" $T/plain.out && ok "a turn's call is refused" || bad "a turn's call: $(tail -1 $T/plain.out)"
i=0; while [ $i -le "$MAX_CALLS" ]; do i=$((i+1)); ask --print --json-schema '{"properties":{"defects":{}}}' > $T/more.out; done
[ "$(in_cli "ls -d $V/call.* | wc -l" | tr -d ' \r')" = "$MAX_CALLS" ] && grep -q "that is the limit" $T/more.out && ok "the call past $MAX_CALLS is refused" || bad "past the limit: $(tail -1 $T/more.out)"
in_cli "rm -rf $V/call.*[2-9] ; sed -i 's/^until=.*/until=1/' $V/limits"
ask --print --json-schema '{"properties":{"defects":{}}}' > $T/late.out; grep -q "out of time" $T/late.out && ok "and one past the time" || bad "past the time: $(tail -1 $T/late.out)"
unset CLAUDE_CODE_OAUTH_TOKEN
# the real claude, with no account and no network, handed the first call's own words: it must know every option
docker run --rm --network none -u $UIDGID --tmpfs /h:uid=${UIDGID%:*},gid=${UIDGID#*:},mode=0755 -e HOME=/h -e CLAUDE_CONFIG_DIR=/h/.claude -v $P-claude:/v:ro "$(idof $R1)" \
  sh -c "echo x | timeout 90 xargs -0 -a /v/claude/verify-review/call.1/argv /opt/nido/bin/claude.real --max-budget-usd $CALL_USD" > $KEPT/real-argv.out 2>&1
if grep -qi "unknown option\|error: " $KEPT/real-argv.out; then bad "the real claude refuses nido's options: $(tail -2 $KEPT/real-argv.out | cut -c1-300)"
elif grep -qi "logged in\|/login" $KEPT/real-argv.out; then ok "the real claude takes every option, and stops for want of an account"
else bad "the real claude, with no account: $(tail -2 $KEPT/real-argv.out | cut -c1-300)"; fi
fi

if [ -z "$REAL" ]; then
step "the real codex and the real claude, each in a Job that only reads, against a stand-in model"
agents_in_jobs $BARE $P-agent
fi

step "the token is nowhere it should not be"
mark=mark-$(od -An -N12 -tx1 /dev/urandom | tr -d ' \n')
where=$(docker inspect -f '{{range .Mounts}}{{if eq .Type "volume"}}{{.Destination}} {{end}}{{end}}' $P-core | tr ' ' '\n' | grep -v '^/nido/secrets$' | grep . | tr '\n' ' ')
in_core() { docker exec -i $P-core sh -c "$1"; }
printf '%s\n' "$mark" | in_cli "cat > $V/mark"
m=$(printf '%s\n' "$mark" | in_core "grep -rlF -D skip -f - $where 2>/dev/null | wc -l" | tr -d ' \r')
h=$(printf '%s\n' "$TOKEN" | in_core "grep -rlF -D skip -f - $where 2>/dev/null | wc -l" | tr -d ' \r')
[ "${m:-0}" -ge 1 ] && [ "$h" = 0 ] && ok "0 files of the clutch's other volumes ($where) hold it" || bad "in the clutch's volumes: $h file(s) hold it (a mark put there is found in ${m:-0})"
for c in $(docker ps -a --filter label=nido.clutch=$C --format '{{.Names}}'); do
  docker logs $c > "$KEPT/container-$c.log" 2>&1; docker inspect $c > "$T/inspect-$c" 2>&1; done
h=$(printf '%s\n' "$TOKEN" | held $T/inspect-*); [ "$h" = 0 ] && [ -s "$T/inspect-$P-core" ] && ok "0 of the containers that are up were made with it" || bad "$h container(s) were made with it"

step "taken down"
[ -n "$REAL" ] && KEEP=
if [ "${KEEP:-}" = 1 ]; then pending "KEEP=1: the clutch is left up"; else
clear_clutch
docker info >/dev/null 2>&1 && [ -z "$(ids_left)" ] && ok "0 containers of the clutch are left" || bad "containers are left: $(ids_left | tr '\n' ' ')"
[ -z "$(vols_left)" ] && ok "0 volumes of it are left, its secrets among them" || bad "volumes are left: $(vols_left | tr '\n' ' ')"
clear_images
left=$(for l in ${C}1 $P; do docker images --filter label=nido.build=$l --format '{{.Repository}}:{{.Tag}}'; done | tr '\n' ' ')
[ -z "$left" ] && ok "0 images it built are left" || bad "images are left: $left"
fi
cp -R $T "$KEPT/scratch"; echo "$mark" > "$KEPT/mark"
m=$(printf '%s\n' "$mark" | held "$LOGS"); h=$(printf '%s\n' "$TOKEN" | held "$LOGS" ${RUN_LOG:+"$RUN_LOG"})
[ "$m" -ge 1 ] && [ "$h" = 0 ] && ok "0 files of what this run kept and printed hold the token" || bad "$h file(s) of what this run kept hold the token (a mark put there is found in $m): $LOGS"
# and anything of a token's shape, whole or cut off; the names of the files alone
h=$(printf 'sk-ant-oat\n' | grep -rlF -f - "$LOGS" ${RUN_LOG:+"$RUN_LOG"} 2>/dev/null | tee $T/shape | wc -l | tr -d ' ')
[ "$h" = 0 ] && ok "nor anything of a token's shape" || { bad "$h file(s) hold something of a token's shape"; sed 's/^/  | /' $T/shape; }

echo; echo "$pass passed, $fail failed, $pend pending · what it kept: $KEPT"
[ -n "$REAL" ] || { rm -f "$PASSED"; [ $fail = 0 ] && [ $pend = 0 ] && echo "$CONTENT" > "$PASSED"; }
DONE=1
[ $fail = 0 ]
exit $?
}
