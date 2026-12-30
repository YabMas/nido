#!/bin/sh
# the run's first line names the tree it runs on (dev/runtime/tree-id.sh; TREE_ROOT, else SRC, else this script's checkout, else $PWD)
_tr=${TREE_ROOT:-${SRC:-$(cd "$(dirname "$0")/../.." 2>/dev/null && pwd)}}; [ -f "$_tr/dev/runtime/tree-id.sh" ] || _tr=$PWD
if [ -f "$_tr/dev/runtime/tree-id.sh" ]; then . "$_tr/dev/runtime/tree-id.sh"; tree_line "$_tr"; else echo "tree unknown (no dev/runtime/tree-id.sh under $_tr)"; fi
. "$_tr/dev/runtime/images.sh"  # image_build, image_failed
# nido's own verbs, run for real in nido's runtime, as its workstreams run them: in a throwaway
# mothership whose nido project is a jj repository of this tree with a scratch bare origin, served over
# HTTP by a container of the run's own, and from a session of that project. dev/runtime/verbs.edn says
# which verb each script runs, and why the rest are not run (nido.runtime-verbs-test holds it to bb.edn).
#
# Nothing here names nido's real origin: the release's own release.origin, the release.origin in the
# tree the scratch origin holds (which the release a landing builds carries), and the remote of every
# checkout are the scratch one, and the run stops before its first verb where any is not.
#
#   sh dev/runtime/verify-verbs.sh     (KEEP=1 leaves everything up; REUSE=1 runs the verbs in a clutch
#                                       KEEP=1 left; ONLY="fabric review …", or the same names as
#                                       arguments, runs those parts alone;
#                                       COSTS_OUT=<file> also measures the explorer's memory, COST_SAMPLES
#                                       times, and writes the admission cost table with it there)
#   CLAUDE_TOKEN in the environment: the Claude setup-token the judges run under. Without one the review
#   verbs are not run, and say so as PENDING. With one, a review verb that does not exit 0 has failed,
#   but where the agents' own logs show their account refused them (refused.clj): then PENDING. The
#   landing then goes on over an outcome written in the review's stead.
#
# The parts, in the order they run: cli sessions records fabric bench pages review land release, then
# the landing queue's, which open their own sessions under names of their own and need no other part,
# so each is repeated by its name (REUSE=1 KEEP=1 sh dev/runtime/verify-verbs.sh needswork):
#   queue      two changes Landed: prepared at once outside the merge lane, landed one after the other
#   needswork  three, the second in conflict with the first: refused in words, the third lands behind it;
#              then the second, cleared, is queued again by its unit's own turn, which the core starts in
#              a container of its own: from that unit's working copy, and refused from any other
#   restart    the core replaced while a landing's tests run: it lands once
#   unanswered the start of a landing step's container withheld past its deadline (START_MS, 30000), and
#              one whose client is killed between create and start: the unit's next Job waits until
#              nothing of the first is left, nothing runs twice, and both changes land
#   upgrade    the upgrade a landing leaves owed: paid once, by the core; one that does not serve is put
#              back and not repeated; the next landing's is paid
#   unstarted  an upgrade that never starts: changes land between its tries, the fifth is the last, the
#              person is told, and the next landing's is paid. Its waits are the real ones, 15 minutes in all
#   rebase     main moves: the core rebases an idle session itself, puts back one that conflicts and hands
#              it over once, and leaves one with a program of a person's in it until that has ended; then main
#              moves MOVES more times (4) under the idle sessions, and nobody may be seen in any of them;
#              an exec carrying nido's own mark is nobody until its deadline, one without it is somebody
#   explorer   the dashboard replaced while its drawing stands: the core ends the explorer nobody shows any
#              more, within about a minute, and its admission is given back
#   claims     a drain waits with a claim: main moves at origin alone, and intake fetches it in its own
#              container and notes in the core which commit landed the claim. Last, for it leaves a
#              generic on main's canvas
# They run nido:land:step, nido:land:upgrade and nido:rebase:step as the core starts them. Before the
# first of them the scratch origin's main is given a tree whose tests are three small namespaces: a
# landing runs the suite of the tree it lands, and what is looked at here is the queue, not the suite,
# which the parts land and release run whole. A Land is the grant the button gives, sent to the core as
# the person's; the page's own rule of when it offers the button is not run. Each workstream's recipe is
# taken off, so no design is asked for and no agent runs on it.
# Needs: about 25 GiB of disk; the fukan pin (FUKAN_SRC, default ~/Code/fukan-pin).
set -eu
cd "$(dirname "$0")/../.."
. dev/runtime/cutover-block.sh  # cutover_block
{ # read whole before any of it runs
if [ $# -gt 0 ]; then ONLY="$*"; fi
for p in ${ONLY:-}; do case " cli sessions records fabric bench pages review land release queue needswork restart unanswered upgrade unstarted rebase explorer claims " in
  *" $p "*) ;; *) echo "no part is named $p"; exit 2;; esac; done
C=${C:-build-v}
P=nido-$C
UIDGID="$(id -u):$(id -g)"
PORT=${PORT:-18931}
R1=nido:${C}1
R0=nido:${C}r0  # the release as nido built it, which R1 is made from and then takes the name of: kept under
                # a name, so the teardown finds it, a later run's too (REUSE=1 on what KEEP=1 left)
R2=nido:${C}r2  # the parts restart's and explorer's: what the core then runs, under another name
R4=nido:${C}r4  # the part needswork's: the same, its claude one that runs what a turn is told here
R3=nido:${C}r3  # the part unanswered's: the same, its docker one that can fail to answer a start
VOLS="machine=$P-machine,code=$P-code,claude=$P-claude,cache=$P-cache"
ORIGIN=http://$P-git:8080/nido.git
FUKAN=${FUKAN_SRC:-$( [ -d "$HOME/Code/fukan-pin" ] && echo "$HOME/Code/fukan-pin" || echo "$HOME/Code/fukan")}
# a cutover's history on this host, which the clutch's core and its upgrader bind at every start: the
# part unstarted moves it away, as a person clearing up after a cutover may. Kept while the clutch is
HIST=$(cd /tmp && pwd -P)/nido-build-history-$C
T=$(mktemp -d)
pass=0; fail=0; pend=0
ok()  { pass=$((pass+1)); echo "  PASS  $*"; }
bad() { fail=$((fail+1)); echo "  FAIL  $*"; }
# what a check that failed before it leaves unasked: said, and counted no second time
not_reached() { echo "  NOT REACHED  $*"; }
pending() { pend=$((pend+1)); echo "  PENDING  $*"; }
step() { STEP="$*"; echo; echo "== $*"; }
# a suite this script runs, kept whole, red or green, past the scratch it ran in: $LOGS
LOGS=${LOGS:-${TMPDIR:-/tmp}/nido-build-logs}
keep() { # <name> <file>
  mkdir -p "$LOGS" && cp "$2" "$LOGS/$1.log" && echo "  | the whole output: $LOGS/$1.log"; }
part() { case " ${ONLY:-$1} " in *" $1 "*) ;; *) return 1;; esac; }

nido() { v=$1; shift; docker exec -i "$P-cli" bb --config /opt/nido/src/bb.edn "nido:$v" "$@"; }
in_cli() { docker exec -i "$P-cli" sh -c "$1"; }
# the runtime's raw socket: only ever beside an image named by its content id (round 11, decision 1)
idof() { docker image inspect -f '{{.Id}}' "$1"; }
boot() { img=$(idof "$1"); shift; docker run --rm -v /var/run/docker.sock:/var/run/docker.sock "$img" bb --config /opt/nido/src/bb.edn "$@"; }

clear_clutch() {
  ids=$(docker ps -aq --filter label=nido.clutch=$C); [ -n "$ids" ] && docker rm -f $ids >/dev/null 2>&1 || true
  # what carries no label of the clutch's goes by its exact name: a prefix is a longer clutch's too
  for x in gate ci-gate signer gate-prev ci-gate-prev signer-prev git; do docker rm -f "$P-$x" >/dev/null 2>&1 || true; done
  for v in machine code claude cache ctl secrets signer signer-key; do docker volume rm -f $P-$v >/dev/null 2>&1 || true; done
  docker network rm $P $P-api $P-ci >/dev/null 2>&1 || true
}
cleanup() {
  [ -n "${EVENTS:-}" ] && kill "$EVENTS" 2>/dev/null || true
  [ "${KEEP:-}" = 1 ] && { echo "KEEP=1: left up"; rm -rf "$T"; return; }
  # this run's releases — its own, and each a landing built, named for its commit (LANDED) — with
  # the anchors nido pinned them by
  clear_clutch
  for d in "$HIST" "$HIST.away"; do rmdir "$d" 2>/dev/null || true; done
  for r in $R0 $R1 $R2 $R3 $R4 $(for c in ${BASEC:-} ${LANDED:-}; do echo nido:$(echo $c | cut -c1-12); done); do
    id=$(docker image inspect -f '{{.Id}}' $r 2>/dev/null) || continue
    docker image rm $r "nido-pin:${id#sha256:}" >/dev/null 2>&1 || true
  done
  rm -rf "$T"
}
trap 'e=$?; [ -n "${DONE:-}" ] || { echo; echo "  FAIL  died (exit $e) at the step: ${STEP:-before the first}"; }; cleanup' EXIT
trap 'exit 130' INT TERM

if [ "${REUSE:-}" != 1 ]; then
step "images ($(uname -m)): this checkout's release, its origin the scratch one"
t0=$(date +%s)
bb nido:runtime:image:build :commit ${C}1 > $T/img.out 2>&1 || { image_failed "nido:runtime:image:build" $T/img.out; exit 1; }
docker tag $R1 $R0
printf 'FROM %s\nRUN echo %s > /opt/nido/src/resources/runtime/release.origin\n' $R1 $ORIGIN \
  | image_build --label nido.build=$P -t $R1 - || { image_failed $R1; exit 1; }
ok "$R1 built in $(( $(date +%s) - t0 ))s"

step "a throwaway mothership"
clear_clutch
# nido:runtime:up itself, given the history only a cutover's import gives it
rmdir "$HIST.away" 2>/dev/null || true; mkdir -p "$HIST"
boot $R1 -e "(require 'nido.boot.launcher 'tasks.nido-container) (nido.boot.launcher/bind!)
  (alter-var-root (resolve 'tasks.nido-container/settings-arg) (fn [f] (fn [o] (assoc (f o) :history {\"jobs\" \"$HIST\"}))))
  (tasks.nido-container/up \":clutch\" \"$C\" \":user\" \"$UIDGID\" \":port\" \"$PORT\" \":volumes\" \"$VOLS\" \":zone\" \"Europe/Paris\")" > $T/up.out 2>&1 || true
i=0; until nido core:status 2>&1 | grep -q "serving:  yes"; do i=$((i+1)); [ $i -gt 100 ] && break; sleep 3; done
nido core:status 2>&1 | grep -q "serving:  yes" && ok "the core serves" || { bad "the core does not serve: $(cat $T/up.out)"; exit 1; }

step "nido's checkout and its scratch origin, on the code volume"
COPYFILE_DISABLE=1 tar -C "$FUKAN" --exclude ./.jj --exclude ./.git --exclude ./.cpcache -cf - . | in_cli 'mkdir -p /nido/code/fukan-pin && tar -C /nido/code/fukan-pin -xf - 2>/dev/null'
COPYFILE_DISABLE=1 tar -C . --exclude ./.jj --exclude ./.git --exclude ./.cpcache --exclude ./.nrepl-port -cf - . | in_cli 'mkdir -p /nido/code/seed && tar -C /nido/code/seed -xf - 2>/dev/null'
in_cli "set -e; mkdir -p /nido/code/git; git init -q --bare -b main /nido/code/git/nido.git
  cd /nido/code/seed; echo $ORIGIN > resources/runtime/release.origin
  git init -q -b main; git add -A; git -c user.name=verify -c user.email=v@v commit -q -m 'The tree under verification'
  git push -q /nido/code/git/nido.git main; cd /nido/code; rm -rf seed" || { bad "the scratch origin was not seeded"; exit 1; }
docker run -d --name $P-git --network $P --user $UIDGID -v $P-code:/nido/code --entrypoint python3 $R1 \
  /opt/nido/src/dev/runtime/git-http.py /nido/code/git >/dev/null
i=0; until in_cli "git ls-remote $ORIGIN main" 2>/dev/null | grep -q main; do i=$((i+1)); [ $i -gt 30 ] && break; sleep 1; done
in_cli "cd /nido/code && jj git clone --colocate $ORIGIN nido" > $T/clone.out 2>&1 || { bad "the checkout: $(tail -3 $T/clone.out)"; exit 1; }
nido project:add nido /nido/code/nido 2>&1 | grep -v launcher | sed 's/^/  | /' || true
in_cli 'cd $NIDO_HOME && cat > /tmp/reg.clj <<X
(let [f "projects.edn" m (clojure.edn/read-string (slurp f))]
  (spit f (pr-str (update m "nido" merge {:landing :push-main :design {:select (quote [(Band ?n)])}
                                          :test-command ["bb" "nido:test" ":suite" ":own"]}))))
X
bb /tmp/reg.clj; mkdir -p projects/nido; echo "{:lands-locally? true :services []}" > projects/nido/session.edn'
# what the cutover carries in from the host: the name commits are made under, and the Claude account
printf 'Verify Verbs <verify@nido.invalid>' | nido runtime:secret:put nido-committer 2>&1 | grep -q "Stored nido-committer" && ok "the clutch's committer is stored" || bad "nido-committer was not stored"
if [ -n "${CLAUDE_TOKEN:-}" ]; then
  # accounts/add!, not container:token:add: that asks the account a question first, and stores none
  # that is out of its usage — whose judgements this run reports PENDING. A bare -e binds no Enclosure, in
  # which alone nido-keep is asked, and add! answers a refusal rather than throwing it
  printf '%s' "$CLAUDE_TOKEN" | docker exec -i -w /opt/nido/src $P-cli bb --config /opt/nido/src/bb.edn \
    -e "(require '[nido.platform.claude-accounts :as a] 'nido.boot.launcher) (nido.boot.launcher/bind!)
        (when-not (:added (a/add! \"verify\" (clojure.string/trim (slurp *in*)))) (System/exit 1))" >/dev/null 2>&1 \
    && ok "a Claude account is stored" || bad "the Claude account was not stored"
fi
fi

step "nothing here names nido's real origin"
real=$(cat resources/runtime/release.origin)
for c in core cli; do
  o=$(docker exec $P-$c cat /opt/nido/src/resources/runtime/release.origin)
  [ "$o" = "$ORIGIN" ] || { bad "$P-$c's release carries the origin $o"; exit 1; }
done
o=$(in_cli 'git --git-dir=/nido/code/git/nido.git show main:resources/runtime/release.origin; cd /nido/code/nido; jj git remote list; git config --get-regexp "remote.*url"')
case "$o" in *"$real"*|*github*) bad "the scratch checkout names the real origin: $o"; exit 1;; esac
[ "$(echo "$o" | grep -c "$ORIGIN")" -ge 3 ] && ok "the release, main's own release.origin and the checkout's remote are all $ORIGIN" || { bad "$o"; exit 1; }
in_cli 'nido-keep get nido-github >/dev/null; test $? = 3' && ok "and the clutch holds no GitHub token" || { bad "a GitHub token is on the secrets volume"; exit 1; }
set +e  # from here every check reports, and the run goes on to the teardown

running() { nido core:status 2>/dev/null > $T/status.out; sed -n 's/^running:  *\([^ ]*\).*/\1/p' $T/status.out | head -1; }
# the name of a release made here of the one that serves: that one's commit in front, as every release's
# name has it, so that whether it holds a landing can be told and the landing's upgrade is not refused
named() { echo "$(running | cut -c1-12)-$C$1"; }
# The services on a commit nido's main holds, before anything lands. ${C}1 was built by hand, from none:
# whether it is past a landing cannot be told, so no landing moves it [landing-upgrade-takes-no-service-back],
# and what one leaves owed is asked for again and again. The way out is the one its refusal names.
on_main() {
  [ "$(running)" = "${C}1" ] || return 0
  BASEC=$(in_cli 'git --git-dir=/nido/code/git/nido.git rev-parse main' | tr -d '\r')
  nido core:upgrade > $T/base.out 2>&1
  i=0; until [ "$(running)" = "$(echo $BASEC | cut -c1-12)" ] && grep -q "serving:  yes" $T/status.out; do i=$((i+1)); [ $i -gt 100 ] && break; sleep 3; done
  case "$(running)" in "$(echo $BASEC | cut -c1-12)") ok "core:upgrade by hand put the services onto a commit nido's main holds ($(echo $BASEC | cut -c1-12))";;
    *) bad "core:upgrade by hand onto nido's main: $(grep -v launcher $T/base.out | tail -3)";; esac
}

WTS=/nido/code/nido-worktrees
V=${V:-v1}; W=${W:-w1}; L=${L:-l1}  # the plain session and the workstream's (REUSE=1 with another name starts anew)
# run "<sh>" in session <s>'s worktree, as its agent does; the launcher's own line left out
sess() { s=$1; shift; docker exec -i -w $WTS/$s $P-nido-$s sh -c "$1" 2>&1 | grep -v 'nido launcher'; }
# a verb in a session, its exit as the last line; its output kept in $T/<name>.out
verb() { s=$1; name=$2; shift 2; sess $s "$* ; echo \"exit \$?\"" > "$T/$name.out"; tail -1 "$T/$name.out" | sed 's/^exit //'; }
# the last lines a verb printed; of one that threw, its error's own first
show() { grep -E '^(Message|Data):' "$T/$1.out" | cut -c1-600 | sed 's/^/  | /'; grep -v '^$' "$T/$1.out" | tail -${2:-12} | cut -c1-220 | sed 's/^/  | /'; }
# the tests a suite's output reports failing or erroring, each once, by namespace; nothing where it names none
red_tests() { awk '/^Testing /{ns=$2} /^(FAIL|ERROR) in \(/{t=$0; sub(/^[A-Z]+ in \(/,"",t); sub(/\).*/,"",t); k=ns "/" t; if(!(k in seen)){seen[k]=1; print "  | red: " k}}' "$1"; }
# a verb answered with the exit its line names, printing no stack trace
answers() { want=$1; name=$2; got=$3
  if [ "$got" = "$want" ] && ! grep -q 'Stack trace' "$T/$name.out"; then ok "$name exits $got"; else bad "$name exits $got, not $want"; show $name; fi; }
# a form in the core's container, with the ports bb.edn's :init binds for every verb
in_core() { docker exec -i -w /opt/nido/src $P-core bb --config /opt/nido/src/bb.edn -e "
(require 'nido.boot.launcher 'nido.boot.jobs 'nido.design.check)
(nido.boot.launcher/bind!)
(alter-var-root #'nido.design.check/*runner* (constantly (nido.boot.jobs/command-runner :fukan-check)))
$1" 2>&1 | grep -v 'nido launcher'; }
# whether the agents of the reviews launched since <epoch s> were all refused by their account; says which
spent() { docker exec -i -w /opt/nido/src $P-cli sh -c "bb --config bb.edn dev/runtime/refused.clj \"\$NIDO_HOME/projects/nido\" $1" 2>&1 | grep -v 'nido launcher' > $T/spent.out
  grep -q '^Claude: \|^Codex: ' $T/spent.out; }
# a review verb's exit, judged: 0 passes; PENDING where the verb itself says an agent answered nothing
# and an account's own refusal is why, for every launch that gave no answer; anything else has failed
verdict() { # <verb> <exit> <since> <its output>
  if [ "$2" = 0 ]; then ok "$1 exits 0"
  elif grep -q "answered no\(ne\|thing\)" "$4" && spent "$3"; then pending "$1's judgements: an account refused its agents ($(tail -1 $T/spent.out))"
  else spent "$3" || true; bad "$1 exits $2: $(tail -1 "$4" | cut -c1-300) · $(tail -1 $T/spent.out | cut -c1-300)"; fi; }
# a Claude account to judge with: one was given to this run, or a clutch left up holds one
ACCOUNT=${CLAUDE_TOKEN:+given}
[ -n "$ACCOUNT" ] || { in_cli 'nido-keep list' 2>/dev/null | grep -q 'claude-token-' && ACCOUNT=kept; } || true
# the outcome review:loop records for a change its lens found nothing in, written for session <s>'s
standin() {
  sess $1 'cat > /tmp/outcome.clj' >/dev/null <<CLJ
(require '[nido.review.implementation :as impl] '[nido.coordinator.record.fabric :as rf] '[babashka.fs :as fs] 'nido.boot.launcher)
(nido.boot.launcher/bind!)
(let [chg (impl/change (str (fs/cwd)))
      f   (fs/path (rf/project-fabric-dir "nido") "review" "verify-verbs-$1" "outcome.edn")]
  (fs/create-dirs (fs/parent f))
  (spit (str f) (pr-str (merge (select-keys chg [:base :tip :files])
                               {:status :clean :gaps [] :raised [] :lens :answered :at (System/currentTimeMillis) :run "verify-verbs-$1"})))
  (println "stand-in outcome for" (subs (:tip chg) 0 12) (vec (:files chg))))
CLJ
  sess $1 'bb /tmp/outcome.clj' > "$T/standin.out"; tail -3 "$T/standin.out" | sed 's/^/  | /'
  grep -q "stand-in outcome for" "$T/standin.out" || bad "no stand-in outcome was written for $1"; }
# the change of session <s> reviewed; where no account answers, the stand-in outcome in the review's stead
reviewed() {
  STANDIN=
  if [ -z "$ACCOUNT" ]; then pending "no review of the change is run: this clutch has no Claude account"; STANDIN=1
  else
    since=$(in_cli 'date +%s'); pend0=$pend
    r=$(verb $1 review-land bb nido:review:loop :wall-clock 20m); show review-land 4
    verdict "review:loop, on the change to land," "$r" "$since" $T/review-land.out
    [ $pend = $pend0 ] || STANDIN=1
  fi
  [ -z "$STANDIN" ] || { echo "  | the landing goes on over an outcome written here in the review's stead"; standin $1; }; }

if part cli; then
step "the readings and lists a person runs in the clutch's cli"
for v in nido:help nido:project:list nido:clutch:list "nido:session:list :project nido" nido:session:containers \
         nido:coordinator:status nido:coordinator:source:list "nido:trigger:list :project nido" nido:trigger:held nido:runs:list nido:tickets:list \
         nido:recovery:failures "nido:facets:refresh :project nido" nido:reclaim nido:reentry:report nido:review:trend nido:queues:show nido:spend:show \
         nido:metrology:show nido:throughput nido:machine:show nido:admission:status nido:container:token:list nido:workstream:bindings nido:init; do
  n=$(echo "$v" | cut -d' ' -f1 | tr ':' '-')
  # shellcheck disable=SC2086
  docker exec -i "$P-cli" bb --config /opt/nido/src/bb.edn $v > "$T/$n.out" 2>&1; answers 0 $n $?
done
fi

if part cli; then
step "the cli verbs that write, each put back"
cli() { want=$1; name=$2; shift 2; docker exec -i "$P-cli" bb --config /opt/nido/src/bb.edn "$@" > "$T/$name.out" 2>&1; answers $want $name $?; }
cli 0 project-add nido:project:add scratchp /nido/code/nido
cli 0 project-remove nido:project:remove scratchp
cli 0 trigger-disable nido:trigger:disable :project nido none
cli 0 trigger-enable nido:trigger:enable :project nido none
cli 0 coordinator-halt nido:coordinator:halt
nido coordinator:status > $T/halted.out 2>&1; grep -q '^Halted: ' $T/halted.out && ok "intake is halted" || { bad "intake is not halted"; show halted; }
# the cutover's last block, as docs/reference/cutover.md writes it: a rehearsal on a copy of a clutch
# never runs it, since that intake would fire; nothing in this clutch does
b=$(cutover_block "14 · resume"); [ -n "$b" ] || bad "docs/reference/cutover.md has no block # cutover 14 · resume"
printf '%s\n' "$b" | sed 's/^/  $ /'; n=$C sh -c "$b" > $T/resume.out 2>&1; answers 0 resume $?
grep -q '^Core socket: *answering' $T/resume.out && ! grep -q '^Halted: ' $T/resume.out && ok "and it ends with intake's status, no longer halted" || { bad "after the block"; show resume; }
cli 0 runs-clean nido:runs:clean
cli 0 runs-import-loops nido:runs:import-loops
cli 0 revive nido:session:revive :dry-run true
for v in nido:core:install nido:core:start nido:core:stop; do
  docker exec -i "$P-cli" bb --config /opt/nido/src/bb.edn $v > $T/refused.out 2>&1; r=$?
  [ $r != 0 ] && grep -q "REFUSED · nido runs in its runtime" $T/refused.out && ok "$v is refused, naming the runtime's own verb" || bad "$v: exit $r"
done
fi

if part sessions; then
step "a session, and a workstream whose session the core provisions"
nido session:up :project nido $V > $T/up1.out 2>&1; i=0; until docker ps --format '{{.Names}}' | grep -qx $P-nido-$V; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 2; done
docker ps --format '{{.Names}}' | grep -qx $P-nido-$V && ok "session:up runs $V in its container" || { bad "session:up"; show up1; }
nido workstream:start :project nido $W :brief "A rehearsal: read shared_tmp.clj and stop." > $T/start.out 2>&1
i=0; until docker ps --format '{{.Names}}' | grep -qx $P-nido-$W; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 2; done
WS=$(grep -o 'ws-[0-9]*-[0-9a-f]*' $T/start.out | head -1)
[ -n "$WS" ] && docker ps --format '{{.Names}}' | grep -qx $P-nido-$W && ok "workstream:start opened $WS and the core brought its session up" || { bad "workstream:start"; show start; }
nido session:status :project nido $V > $T/session-status.out 2>&1; answers 0 session-status $?
nido workstream:list :project nido > $T/ws-list.out 2>&1; answers 0 ws-list $?
nido workstream:show :project nido :ws-id "$WS" > $T/ws-show.out 2>&1; answers 0 ws-show $?

step "a commit made in a session, and by a Job, carries the clutch's name"
r=$(sess $V 'jj new -m probe >/dev/null 2>&1; echo x > probe.txt; jj log --no-graph -r @ -T "author ++ \"|\" ++ committer"; jj abandon >/dev/null 2>&1')
case "$r" in *"verify@nido.invalid"*"|"*"verify@nido.invalid"*) ok "in a session: $r";; *) bad "in a session: $r";; esac
r=$(in_core "(require '[nido.platform.launch :as l]) (let [d (str (babashka.fs/create-temp-dir)) g (fn [& a] (let [r (apply l/sh! {:dir d :timeout-ms 20000} \"git\" a)] (if (= 0 (:exit r)) (clojure.string/trim (:out r)) (str \"git \" (first a) \" exit \" (:exit r) \" \" (:err r)))))] (g \"init\" \"-q\" \".\") (println (g \"log\" \"-1\" \"--format=%an <%ae>|%cn <%ce>\" (g \"commit-tree\" (g \"write-tree\") \"-m\" \"probe\"))))")
case "$r" in *"Verify Verbs <verify@nido.invalid>|Verify Verbs <verify@nido.invalid>"*) ok "a commit by a guarded git call of the core's: $r";; *) bad "the core's git: $r";; esac
fi

if part records; then
step "the records a workstream's agent writes from its session"
# the records, as files in the session's worktree's own ignored directory
sess $W 'mkdir -p /tmp/v; cat > /tmp/v/intent.edn' <<'EDN' >/dev/null
{:format :intent :goal "What a process left behind is cleared away, and what a live one uses is not."
 :done-when ["A sweep never deletes a temporary directory whose maker still lives."]}
EDN
r=$(verb $W add-intent bb nido:workstream:entry:add :project nido :ws-id $WS :kind intent :file /tmp/v/intent.edn); answers 0 add-intent $r
r=$(verb $W affirm "bb nido:design:affirm :scope '[nido.platform.shared-tmp]'"); answers 0 affirm $r
seq=$(nido workstream:show :project nido :ws-id $WS 2>/dev/null | sed -n 's/^ *\([0-9]*\)  intent .*/\1/p' | head -1)
sess $W 'cat > /tmp/v/design.edn' >/dev/null <<EDN
{:format :design :envisioned true :intent {:seq ${seq:-1}}
 :summary "A temporary directory goes only once the lock its maker holds for its life is seen free."
 :scope ["nido.platform.shared-tmp"]
 :serves {"canvas.platform.shared-tmp/platform-shared-tmp" [1]}
 :argue [{:element "canvas.platform.shared-tmp/platform-shared-tmp" :part 1
          :premises ["canvas.platform.shared-tmp/what-a-live-process-or-job-uses-is-never-swept"]
          :because "The claim says it: a sweep deletes what a process made only once its maker is gone, as the maker's own lock says."}]}
EDN
r=$(verb $W add-design bb nido:workstream:entry:add :project nido :ws-id $WS :kind design :file /tmp/v/design.edn); answers 0 add-design $r
r=$(verb $W owed bb nido:owed); answers 0 owed $r; show owed 6
r=$(verb $W watch bb nido:workstream:watch :sources true); answers 0 watch $r
r=$(verb $W guidance bb nido:ask:guidance); answers 0 guidance $r
r=$(verb $W link bb nido:session:link:add :type :notion-ticket :url https://example.org/x); answers 0 link $r
r=$(verb $W links bb nido:session:link:list); answers 0 links $r
r=$(verb $W ref bb nido:workstream:ref:add :project nido :ws-id $WS :adapter notion :id X1); answers 0 ref $r
r=$(verb $W stage bb nido:workstream:stage:advance :project nido :ws-id $WS :stage in-progress); answers 0 stage $r
r=$(verb $W shot 'printf x > /tmp/v/x.png; bb nido:workstream:screenshot:add :file /tmp/v/x.png'); answers 0 shot $r
r=$(verb $W tell bb nido:workstream:tell :text hello); answers 0 tell $r
r=$(verb $W attach bb nido:attach); answers 0 attach $r
r=$(verb $W deactivate bb nido:deactivate); answers 0 deactivate $r
r=$(verb $W activate bb nido:activate); answers 0 activate $r
r=$(verb $W hook "echo '{\"session_id\":\"x\"}' | bb nido:session:hook SessionStart"); answers 0 hook $r
r=$(verb $W gate "echo '{\"tool_name\":\"Bash\",\"tool_input\":{\"command\":\"jj git push -b main\"}}' | bb nido:commit:gate"); answers 0 gate $r
r=$(verb $W boundary "echo '{}' | bb nido:boundary"); answers 0 boundary $r

step "a person's establish and drain"
main=$(in_cli 'git --git-dir=/nido/code/git/nido.git rev-parse main')
nido establish:start :project nido :candidate "shared temp" > $T/establish.out 2>&1; answers 0 establish $?
nido drain:start :project nido :exit "no private temporary path reaches a Job" :established-by-commit "$main" > $T/drain.out 2>&1; answers 0 drain $?
D=$(grep -o 'ws-[0-9]*-[0-9a-f]*' $T/drain.out | head -1)
nido drain:brief :project nido :drain "$D" > $T/brief.out 2>&1; answers 0 brief $?
nido drain:census :project nido :drain "$D" > $T/census.out 2>&1; r=$?
# a drain whose claim nobody has recorded takes no census, says so, and exits 1
[ "$r" = 1 ] && grep -q ":skipped :no-claim" $T/census.out && ok "drain:census says the drain has no claim yet" || { bad "drain:census exits $r"; show census 3; }
for w in "$D" "$(grep -o 'ws-[0-9]*-[0-9a-f]*' $T/establish.out | head -1)"; do
  nido workstream:close :project nido :ws-id "$w" :outcome dropped > $T/close.out 2>&1; answers 0 close $?
done
fi

if part fabric; then
step "the readings of the fabric, in a session whose change puts one claim at stake"
sess $V 'jj describe -m "A change to land" >/dev/null 2>&1
grep -q unused-by-verify src/nido/platform/shared_tmp.clj || printf "\n(defn- unused-by-verify [] nil)\n" >> src/nido/platform/shared_tmp.clj' >/dev/null
r=$(verb $V design-check bb nido:design:check); answers 0 design-check $r; show design-check 3
r=$(verb $V design-diff bb nido:design:diff); answers 0 design-diff $r
r=$(verb $V retrace bb nido:fabric:retrace); answers 0 retrace $r
r=$(verb $V check1 bb nido:land:check); show check1 8
grep -q "land:check ok · the code obeys nido's declared design" $T/check1.out && ! grep -q "could not be read" $T/check1.out \
  && grep -q "no review has seen the change as it is" $T/check1.out && [ "$r" = 1 ] \
  && ok "land:check reads both ends of the fabric and refuses only for want of a review" || bad "land:check exits $r"
nido design:readings > $T/readings.out 2>&1; grep -q "build" $T/readings.out && ok "design:readings shows fukan's phases" || { bad "design:readings names no phase"; show readings; }

step "a drain's graduation reading"
r=$(in_core "(require '[nido.coordinator.lane.drain :as d]) (let [r (#'d/canvas-elements :nido \"main\")] (println (if (:unread r) (:unread r) (str \"listed \" (count r)))))" | tail -1)
case "$r" in "listed "[1-9]*) ok "the canvas's elements at main: $r";; *) bad "the graduation reading: $r";; esac
fi

if part bench; then
step "the benches: the readings on a copy of this clutch's log, and the surfaces on clones of its home"
b_() { name=$1; shift; docker exec -i -w /opt/nido/src "$P-cli" bb --config /opt/nido/src/bb.edn "$@" > "$T/$name.out" 2>&1; answers 0 $name $?; }
in_cli "rm -rf /nido/cache/mr0/$C"
b_ bench-copy nido:bench:readings copy :clutch $C
in_cli "test -s /nido/cache/mr0/$C/core/murmur.db && test -s /nido/cache/mr0/$C/copy.edn" && ok "the copy is on the cache volume, past the container that made it" || bad "no copy under /nido/cache/mr0"
b_ bench-run nido:bench:readings run :home /nido/cache/mr0/$C; show bench-run 6
b_ bench-surfaces nido:bench:surfaces :project nido :synthetic 20 :runs 1; show bench-surfaces 10
in_cli "rm -rf /nido/cache/mr0/$C; ls -d /nido/cache/nb-* 2>/dev/null" | grep -q . && bad "the surface bench left its clones on the cache volume" || ok "the surface bench removed its clones"
if [ -n "${COSTS_OUT:-}" ]; then
  # the bench writes the table into the checkout it measures: a copy of the clutch's, with the table it merges into
  in_cli 'cp -a --reflink=auto /nido/code/nido /nido/code/nido-costs'
  docker exec -i $P-cli sh -c 'cat > /nido/code/nido-costs/resources/nido/admission/costs.edn' < resources/nido/admission/costs.edn
  # the cli reaches no runtime API, so it reads no Job's memory: the verb says so, and where it runs
  nido bench:costs :kinds '[:explorer]' :samples 1 :nido-dir /nido/code/nido-costs :host "$(uname -n)" > $T/bench-costs-cli.out 2>&1
  grep -q "run the bench in the core's container" $T/bench-costs-cli.out && ok "bench:costs from the cli writes nothing and names where it runs" || { bad "bench:costs from the cli"; show bench-costs-cli; }
  docker exec -i -w /opt/nido/src "$P-core" bb --config /opt/nido/src/bb.edn nido:bench:costs :kinds '[:explorer]' :samples ${COST_SAMPLES:-3} :nido-dir /nido/code/nido-costs :host "$(uname -n)" > $T/bench-costs.out 2>&1; answers 0 bench-costs $?
  in_cli 'cat /nido/code/nido-costs/resources/nido/admission/costs.edn' > "$COSTS_OUT"
  grep -q ":explorer" "$COSTS_OUT" && ! cmp -s resources/nido/admission/costs.edn "$COSTS_OUT" && ok "the table with the explorer's cost as measured: $COSTS_OUT" || bad "bench:costs wrote no explorer cost"
fi
fi

if part pages; then
step "the dashboard's pages, and fukan's explorer behind Structure and Domain"
for p in / /workstreams /operations /operations/machine /operations/queues /operations/spend /operations/recovery \
         /operations/schedules /operations/release /structure/establish /structure/drains /functionality /presentation /development; do
  c=$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$PORT$p"); [ "$c" = 200 ] || bad "$p answers $c"
done
ok "the pages were asked for"
for p in structure domain; do
  curl -s -o /dev/null "http://127.0.0.1:$PORT/$p?project=nido"
  i=0; while :; do c=$(curl -s -o $T/explorer.html -w '%{http_code}' "http://127.0.0.1:$PORT/$p/explorer/nido/"); [ "$c" = 503 ] && [ $i -lt 90 ] || break; i=$((i+1)); sleep 2; done
  [ "$c" = 200 ] && ok "/$p draws fukan's explorer ($(wc -c < $T/explorer.html | tr -d ' ') bytes)" \
    || bad "/$p/explorer/nido/ answers $c: $(grep -o '<p class="meta notice-text">[^<]*' $T/explorer.html | cut -c1-300)"
done
# the explorer's fukan extracts nido's code; nido's own readings extract it themselves (scripts/fukan_roots.clj)
n=$(docker exec $P-core sh -c 'ls /nido/cache/fukan-extraction 2>/dev/null | wc -l' | tr -d ' ')
[ "${n:-0}" -gt 0 ] && ok "fukan's extractions are remembered on the cache volume ($n), past the Job that made them" || bad "no extraction was remembered"
# fukan's query engine loads and answers with no network: its native library is the image's
o=$(docker run --rm --network none -u $UIDGID --tmpfs /nido/user:uid=${UIDGID%:*},gid=${UIDGID#*:},mode=0755,exec -v $P-cache:/nido/cache $R1 \
  sh -c 'java -cp "$(find /nido/cache/m2/repository -name "*.jar" | grep -E "cozo_java|json" | tr "\n" ":")" org.cozodb.CozoDb' 2>&1 || true)
case "$o" in *downloadNativeLib*) bad "Cozo's native library is downloaded by each container";; *'"rows"'*) ok "Cozo's native library is the image's: it answers with no network";; *) bad "Cozo did not answer: $(echo "$o" | tail -2)";; esac
fi

if part review; then
step "the review verbs"
if [ -z "$ACCOUNT" ]; then pending "review:loop and review:design are not run: this clutch has no Claude account (CLAUDE_TOKEN)"; else
since=$(in_cli 'date +%s')
r=$(verb $V review-loop bb nido:review:loop :wall-clock 30m); show review-loop 8
if grep -q "could not be read\|outside-runtime\|Stack trace" $T/review-loop.out; then bad "review:loop read no fabric"
else
  grep -q "[1-9][0-9]* reading(s)" $T/review-loop.out && ok "review:loop read the design at both ends" || bad "review:loop names no reading"
  verdict review:loop "$r" "$since" $T/review-loop.out
fi
since=$(in_cli 'date +%s')
r=$(verb $W review-design timeout 1500 bb nido:review:design); show review-design 8
# the verb runs itself again as one Job of its workstream's, which must know it is that Job
n=$(in_cli "ls \$NIDO_HOME/launch/jobs | grep -c '$WS%2Freview-'")
[ "$n" = 1 ] && ok "review:design ran as one Job of its workstream's" || bad "review:design opened $n review Jobs, not 1"
if grep -q "could not be read\|outside-runtime\|Stack trace" $T/review-design.out; then bad "review:design read no fabric"
else
  grep -q "[1-9][0-9]* reading(s)" $T/review-design.out && ok "review:design read the fabric" || bad "review:design names no reading"
  verdict review:design "$r" "$since" $T/review-design.out
fi
fi
fi

if part land; then
on_main
step "nido land, to the scratch origin, of a change no claim reads"
nido session:up :project nido $L > $T/upl.out 2>&1
i=0; until docker ps --format '{{.Names}}' | grep -qx $P-nido-$L; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 2; done
sess $L 'jj --ignore-working-copy git remote list' > $T/remote.out
grep -q "$ORIGIN" $T/remote.out && ! grep -q github $T/remote.out && ok "the session's origin is the scratch one" || { bad "remote: $(cat $T/remote.out)"; exit 1; }
sess $L 'date -u +%FT%TZ > dev/runtime/verify-verbs.landed; jj describe -m "A change to land" >/dev/null 2>&1'
reviewed $L
r=$(verb $L check2 bb nido:land:check); show check2 5
BASE=$(in_cli 'git --git-dir=/nido/code/git/nido.git rev-parse main')
CLI0=$(docker inspect -f '{{.Id}}' $P-cli)
r=$(verb $L land bb nido:land); keep verbs-land $T/land.out; grep '^land' $T/land.out | cut -c1-260 | sed 's/^/  | /'
LANDED=$(sed -n 's/^land pushed · \([0-9a-f]*\).*/\1/p' $T/land.out | tail -1)
now=$(in_cli 'git --git-dir=/nido/code/git/nido.git rev-parse main')
if [ -z "$LANDED" ]; then
  moved="the scratch origin's main is still $(echo $BASE | cut -c1-12)"; [ "$now" = "$BASE" ] || moved="yet the scratch origin's main went from $BASE to $now"
  bad "nothing landed: nido land exits $r, and $moved · $(grep -E '^land (REFUSED|INTERRUPTED)' $T/land.out | tail -1 | cut -c1-300)"
  red_tests $T/land.out; [ -n "$(red_tests $T/land.out)" ] || show land 30
  not_reached "the landed commit on main, by fast-forward, under the clutch's name and signed; the core upgraded onto it"
else
[ "$r" = 0 ] && ok "nido land exits 0" || { bad "nido land pushed $LANDED and exits $r"; show land 30; }
case "$now" in "$LANDED"*) ok "the scratch origin's main is the landed commit $LANDED";; *) bad "the origin's main is $now, not '$LANDED'";; esac
[ "$(in_cli 'git --git-dir=/nido/code/git/nido.git rev-parse main~1')" = "$BASE" ] && ok "by fast-forward from $BASE" || bad "no fast-forward from $BASE"
in_cli 'git --git-dir=/nido/code/git/nido.git log -1 --format="%an <%ae>" main' | grep -q "Verify Verbs <verify@nido.invalid>" && ok "committed under the clutch's name" || bad "the landed commit's author"
in_cli 'git --git-dir=/nido/code/git/nido.git cat-file commit main' | grep -q "^gpgsig -----BEGIN SSH SIGNATURE" && ok "and signed" || bad "the landed commit is unsigned"
i=0; while [ $i -lt 200 ]; do nido core:status > $T/status.out 2>&1; grep -q "$(echo $LANDED | cut -c1-12)" $T/status.out && grep -q "serving:  yes" $T/status.out && break; i=$((i+1)); sleep 6; done
# the upgrade replaces the cli last: what runs in it next waits for the new one
i=0; while [ $i -lt 40 ]; do n=$(docker inspect -f '{{.Id}}' $P-cli 2>/dev/null); [ -n "$n" ] && [ "$n" != "$CLI0" ] && break; i=$((i+1)); sleep 3; done
grep -q "$(echo $LANDED | cut -c1-12)" $T/status.out && ok "the core serves the landed release" || { bad "the core was not upgraded onto the landing"; show status 12; }
fi
fi

if part release; then
step "nido verify and nido release: main's commit in full, and its tag on the scratch origin"
nido verify > $T/verify.out 2>&1; r=$?; keep verbs-verify $T/verify.out; tail -6 $T/verify.out | cut -c1-220 | sed 's/^/  | /'; [ $r = 0 ] && ok "nido verify exits 0" || bad "nido verify exits $r"
nido release > $T/release.out 2>&1; r=$?; tail -4 $T/release.out | cut -c1-220 | sed 's/^/  | /'
[ $r = 0 ] && in_cli 'git --git-dir=/nido/code/git/nido.git tag' | grep -q '^release/' && ok "nido release tagged it on the scratch origin" || bad "nido release exits $r"
fi

# ── the landing queue ────────────────────────────────────────────────────────
N=${N:-$(date +%H%M%S)}  # names this run's sessions and files, so a part can be repeated in one clutch
BARE="git --git-dir=/nido/code/git/nido.git"
# main's commit: asked again while there is no answer, as when an upgrade is replacing the cli
main_of() { for _ in $(seq 40); do _m=$(in_cli "$BARE rev-parse main" 2>/dev/null | tr -d '\r'); [ "${#_m}" = 40 ] && { echo "$_m"; return 0; }; sleep 3; done; echo "main could not be read" >&2; return 1; }
short() { echo "$1" | cut -c1-12; }
# forms over the core's state of a workstream, for q
QCLJ='(require (quote [nido.core.client :as c]) (quote [nido.core.landing :as l]) (quote [nido.coordinator.work :as w])
         (quote [nido.coordinator.work.core :as wc]) (quote [nido.coordinator.record.workstream :as ws]))
(defn st [id] (wc/state :nido id))
(defn step [id] (:step (:queued-landing (st id))))
(defn ends [id] (vec (ws/entries-of :nido id :landing)))
(defn landed [id] (:commit (last (filter #(= :landed (:step %)) (ends id)))))
(defn unpaid [] (vec (mapcat :unpaid-landings (vals (c/value! (c/states "") :states))))) ; throws where no core answers
(defn rows [since types] (filter #(contains? types (:type %)) (:rows (c/accounting since (System/currentTimeMillis)))))
'
q() { in_core "$QCLJ $1"; }
# wait up to <s> seconds for a form to hold, asked anew each time: the core may be replaced meanwhile
until_q() { end=$(( $(date +%s) + $1 )); while :; do
    q "(when $2 (println \"holds:yes\"))" 2>/dev/null | grep -q '^holds:yes' && return 0
    [ "$(date +%s)" -ge $end ] && return 1; sleep 5; done; }
say() { q "(let [s (st \"$1\")] (println \"$2:\" (pr-str {:step (step \"$1\") :closed (:closed? s) :merge-grant (contains? (:grants s) :merge) :ends (mapv #(select-keys % [:step :during :cause :words]) (ends \"$1\"))})))" | cut -c1-700 | sed 's/^/  | /'; }

# main's tests cut down to three namespaces, once: one of them waits while the hold file is there
HOLD=/nido/code/verify-verbs.hold; HELD=/nido/code/verify-verbs.held
small_suite() {
  on_main
  in_cli "$BARE cat-file -e main:test/nido/verify_hold_test.clj" 2>/dev/null && return 0
  echo "  | the scratch origin's main is given a tree with three small test namespaces; the whole suite is not what is looked at here"
  in_cli "set -e; rm -rf /nido/code/small; git clone -q /nido/code/git/nido.git /nido/code/small; cd /nido/code/small
    find test -name '*_test.clj' ! -path test/nido/core/landing_test.clj ! -path test/nido/platform/shared_tmp_test.clj -delete; rm -rf test-jvm
    cat > test/nido/verify_hold_test.clj" <<CLJ
(ns nido.verify-hold-test
  "Waits, for at most twenty minutes, while the file verify-verbs.sh makes is there."
  (:require [babashka.fs :as fs] [clojure.test :refer [deftest is]]))
(deftest waits-while-held
  (when (fs/exists? "$HOLD")
    (try (spit "$HELD" "held") (catch Exception e (println "no word of it:" (ex-message e))))
    (loop [n 0] (when (and (< n 1200) (fs/exists? "$HOLD")) (Thread/sleep 1000) (recur (inc n)))))
  (is true))
CLJ
  in_cli "set -e; cd /nido/code/small; git add -A; git -c user.name=verify -c user.email=v@v commit -q -m 'Three small test namespaces'
    git push -q origin HEAD:main; rm -rf /nido/code/small; cd /nido/code/nido; jj --quiet git fetch" > $T/small.out 2>&1
  in_cli "$BARE cat-file -e main:test/nido/verify_hold_test.clj" && ok "main's tests are three namespaces from here on" || { bad "main's tests were not cut down: $(tail -3 $T/small.out)"; exit 1; }; }

# a workstream with one unit, in a session <s> the core provisions, its recipe taken off; its id in $T/ws.<s>
open_ws() {
  q "(let [id (:id (ws/create! :nido {:external-refs []}))]
       (w/activate! \"nido\" id {:unit \"$1\"}) (ws/deactivate! :nido id nil (fn [_] nil)) (println (str \"opened:\" id)))" > $T/open.out 2>&1
  sed -n 's/^opened:\(ws-[0-9a-z-]*\).*/\1/p' $T/open.out | head -1 > "$T/ws.$1"
  [ -s "$T/ws.$1" ] || { bad "no workstream was opened for $1"; show open 6; exit 1; }
  until_q 300 "(= :ready (get-in (st \"$(cat $T/ws.$1)\") [:units \"$1\" :session :status]))" && docker ps --format '{{.Names}}' | grep -qx $P-nido-$1 \
    || { bad "the core did not bring session $1 up"; exit 1; }; }
wsid() { cat "$T/ws.$1"; }
# session <s>'s change: <file> holding <text>, described as "Queued: <s>"
change() { sess $1 "printf '%s\n' '$3' > $2; jj describe -m 'Queued: $1' >/dev/null 2>&1; jj --quiet diff --summary" | sed 's/^/  | /'; }
# a person's Land, on each of the sessions named, one right after the other
press() {
  f=; for s in "$@"; do f="$f (let [o (wc/act! :nido \"$(wsid $s)\" {:command :give-grant :grant :merge :by \"person\"})] (println (str \"land:$s:\" (if (some #(= :landing-queued (:event %)) (:events o)) \"queued\" (pr-str o)))))"; done
  q "$f" > $T/press.out 2>&1
  for s in "$@"; do rm -f "$T/queued.$s"; grep -q "^land:$s:queued" $T/press.out && { : > "$T/queued.$s"; ok "a Land on $s queues its change"; } || bad "Land on $s: $(grep "^land:$s" $T/press.out || tail -2 $T/press.out)"; done; }
# session <s>'s change is on main: recorded as landed, its workstream closed, the Land's grant spent.
# One that needs work or asks the person is waited for no longer: what it said, and the tests its suite
# reported red, are printed
landed() { # <s> <seconds>
  : > "$T/landed.$1"
  [ -e "$T/queued.$1" ] || { not_reached "$1 landing: it was never queued"; return 1; }
  until_q $2 "(or (#{:needs-work :asks-person} (step \"$(wsid $1)\")) (and (landed \"$(wsid $1)\") (:closed? (st \"$(wsid $1)\"))))"
  c=$(q "(println (str \"commit:\" (when (:closed? (st \"$(wsid $1)\")) (landed \"$(wsid $1)\"))))" | sed -n 's/^commit:\([0-9a-f]*\).*/\1/p' | head -1)
  if [ -n "$c" ]; then
    LANDED="${LANDED:-} $c"; echo "$c" > "$T/landed.$1"
    ok "$1 is recorded :landed at $(short "$c") and its workstream closed"
    q "(println (str \"grant:\" (contains? (:grants (st \"$(wsid $1)\")) :merge)))" | grep -q '^grant:false' && ok "its Land's grant is spent" || bad "the grant of $1 still stands"
  else
    bad "$1 did not land"; say "$(wsid $1)" $1
    in_cli "find \$NIDO_HOME/core/turns \$NIDO_HOME/launch/jobs -type f -path '*$(wsid $1)*' -path '*landing*' -exec cat {} + 2>/dev/null" > "$T/job.$1"; red_tests "$T/job.$1"
    return 1; fi; }
# <x>, Landed after <y>, may be on main before it: the queue takes the earliest-placed change that is
# ready, so only where <y> was still being prepared when <x>'s landing was opened
overtook() { # <x> <y>
  q "(let [js (fn [id p] (map :machine (filter #(.startsWith ^String (:id %) p) (vals (:jobs (st id))))))
           opened (reduce max 0 (keep :opened-at (js \"$(wsid $1)\" \"land landing \")))
           ready  (reduce max 0 (mapcat #(keep :ended-at (:attempts %)) (js \"$(wsid $2)\" \"prepare landing \")))]
       (println (str \"overtook:\" (and (pos? opened) (pos? ready) (< opened ready)))))" | grep -q '^overtook:true'; }
# the sessions named, which are given in their Lands' order, in the order main from <base> holds them
as_landed() { # <base> <s>…
  b=$1; shift; for c in $(in_cli "$BARE rev-list --reverse $b..main" | tr -d '\r'); do
    for s in "$@"; do [ "$(cat "$T/landed.$s")" = "$c" ] && echo "$s"; done; done; }
# main from <base>: linear, <n> commits, those landed in the order named — the Lands' — save one that
# overtook another still being prepared, each signed
main_is() { # <base> <n> <s>…
  b=$1; n=$2; shift 2; got=$(in_cli "$BARE rev-list --reverse $b..main" | tr -d '\r' | tr '\n' ' ')
  order=$(as_landed $b "$@" | tr '\n' ' '); by="in the Lands' order"
  if [ $# = 2 ] && [ "$order" = "$2 $1 " ]; then
    overtook $2 $1 && { set -- $2 $1; by="$1 first, ready while $2 was still being prepared"; }; fi
  want=$(for s in "$@"; do cat "$T/landed.$s"; done | tr '\n' ' ')
  [ "$(echo $got | wc -w | tr -d ' ')" = "$n" ] && [ "$(echo $got)" = "$(echo $want)" ] && ok "main holds $n new commit(s), what landed, $by" || bad "main from $(short $b) holds '$got', not '$want'"
  [ -z "$(in_cli "$BARE rev-list --merges $b..main")" ] && in_cli "$BARE merge-base --is-ancestor $b main" && ok "main is linear" || bad "main is not linear from $(short $b)"
  signed=0; for c in $got; do in_cli "$BARE cat-file commit $c" | grep -q "^gpgsig -----BEGIN SSH SIGNATURE" && signed=$((signed+1)); done
  [ $signed = "$n" ] && ok "each of them signed" || bad "$signed of $n new commit(s) are signed"; }
serves() { [ -n "$1" ] && case "$(running)" in "$1"*) grep -q "serving:  yes" $T/status.out;; *) false;; esac; }
# the core serves release <r>, and the upgrade that put it there has gone, the cli it replaces last included
await_release() { end=$(( $(date +%s) + $2 )); while :; do
    if serves "$1" && [ "$(docker inspect -f '{{.State.Running}}' $P-upgrade 2>/dev/null)" != true ]; then return 0; fi
    [ "$(date +%s)" -ge $end ] && return 1; sleep 6; done; }
# intake and the dashboard are on the core's image and serve: a heartbeat under a minute old, a page answered
others_serve() { # <seconds>
  end=$(( $(date +%s) + $1 )); want=$(docker inspect -f '{{.Image}}' $P-core)
  while :; do
    why=
    for x in intake dashboard; do [ "$(docker inspect -f '{{.State.Running}} {{.Image}}' $P-$x 2>/dev/null)" = "true $want" ] || why="$why $P-$x is not up on the core's image;"; done
    [ -n "$(in_cli 'find $NIDO_HOME/coordinator/status.edn -mmin -1' 2>/dev/null)" ] || why="$why intake wrote no heartbeat for a minute;"
    [ "$(curl -s -o /dev/null -m 20 -w '%{http_code}' "http://127.0.0.1:$PORT/")" = 200 ] || why="$why the dashboard does not answer;"
    [ -z "$why" ] && return 0; [ "$(date +%s)" -ge $end ] && return 1; sleep 6; done; }
# whether any of these landed: with none, no upgrade is owed and nothing is asked of one
any_landed() { for x in "$@"; do [ -s "$T/landed.$x" ] && return 0; done; not_reached "the upgrade a landing leaves owed"; return 1; }
# nothing owed is left behind for the part that follows
paid_up() { until_q 1800 "(empty? (unpaid))" && await_release "$(short "$(main_of)")" 600 && ok "the upgrade these landings owed is paid: the core serves main, $(short "$(main_of)")" \
  || { bad "main's upgrade was not paid: the core runs $(running)"; q '(println (pr-str (unpaid)))' | sed 's/^/  | /'; }; }
now_ms() { echo "$(in_cli 'date +%s' | tr -d '\r')000"; }
# how often the core started the making of what the upgrade onto <commit> goes on from
makes_for() { in_cli "ls \$NIDO_HOME/core/landing-prepares 2>/dev/null | grep -c -- '-$(short $1)\.'" | tr -d '\r'; }
runs_for() { in_cli "ls \$NIDO_HOME/core/landing-upgrades 2>/dev/null | grep -c -- '-$(short $1).edn'" | tr -d '\r'; }
# what the last upgrade the core started for <commit> said
upgrade_said() { in_cli "f=\$(ls \$NIDO_HOME/core/landing-upgrades/*-$(short $1).edn | tail -1); id=\$(sed -n 's/.*:started \"\\([0-9a-f]*\\)\".*/\\1/p' \$f); cat \$NIDO_HOME/runtime/verbs/\$id/out" > $T/upgrade.out 2>&1; }

# what a person is told of the upgrade that owed <commit>, read in the dashboard's container as it reads
# it: 0 it is told as not completed, 1 it is read as completed by the run that pays it, 2 neither
told() {
  docker exec -i -w /opt/nido/src $P-dashboard bb --config /opt/nido/src/bb.edn -e "
(require 'nido.boot.launcher '[nido.coordinator.control.release :as r] '[babashka.fs :as fs]) (nido.boot.launcher/bind!)
(let [c \"$1\" fs (sort (map str (fs/glob (fs/path (:core (nido.core.release/paths)) \"landing-upgrades\") \"*.edn\")))
      ran (filter (fn [w] (some #(or (.startsWith c %) (.startsWith % c)) (:pays w))) (keep #'r/upgrade-went fs))]
  (println (str \"told:\" (:words (r/landing-upgrade c)) \"|\" (count ran) \" run(s) pay it, \" (count (remove :words ran)) \" of them completed\")))" 2>&1 | grep -v 'nido launcher' > $T/told.out
  case "$(tail -1 $T/told.out)" in "told:|"*" run(s) pay it, 0 of them"*) return 2;; "told:|"*"of them completed") return 1;; "told:"?*) return 0;; *) return 2;; esac; }

# a release whose claude, in the turn of a unit whose workstream has a script in $TURN, runs that script
# in the agent's stead and ends its turn: no word is sent to a model. Everywhere else it is claude. The
# core's turns run in their session's image, so the sessions opened after this hold it
TURN=/nido/code/verify-verbs.turn
turn_release() {
  [ -n "$(docker exec $P-core sh -c 'ls /opt/nido/bin/claude.real' 2>/dev/null)" ] && return 0
  mkdir -p $T/turn; cat > $T/turn/claude <<SH
#!/bin/sh
f=$TURN/\${NIDO_CORE_WS##*/}
if [ -z "\${NIDO_CORE_UNIT:-}" ] || [ ! -f "\$f" ]; then exec /opt/nido/bin/claude.real "\$@"; fi
set=; prev=; for a in "\$@"; do [ "\$prev" = --settings ] && set=\$a; prev=\$a; done
sh "\$f" "\$set" > "\$f.part" 2>&1 < /dev/null
mv "\$f.part" "\$f.done"
echo '{"type":"system","subtype":"init"}'
echo '{"type":"result","subtype":"success","is_error":false,"stop_reason":"end_turn","result":"the stand-in turn is over"}'
SH
  # the gate every turn carries, asked as the agent's host asks it before it runs a command
  cat > $T/turn/ask-gate <<'PY'
#!/usr/bin/env python3
import json, os, subprocess, sys
settings, command = sys.argv[1:3]
hooks = [h["command"] for m in json.load(open(settings))["hooks"].get("PreToolUse", []) if m.get("matcher") == "Bash" for h in m["hooks"]]
event = json.dumps({"hook_event_name": "PreToolUse", "tool_name": "Bash", "tool_input": {"command": command}, "cwd": os.getcwd()})
runs = [subprocess.run(["sh", "-c", h], input=event, capture_output=True, text=True) for h in hooks]
print("gate:", "none" if not runs else "refuses" if any(r.returncode == 2 for r in runs) else "admits" if all(r.returncode == 0 for r in runs) else "broke", command)
for r in runs: print("  gate said:", (r.stderr.strip() or "nothing")[-400:].replace("\n", " "))
PY
  _cur=$(docker inspect -f '{{.Image}}' $P-core); REL4=$(named r4)
  printf 'FROM nido-pin:%s\nUSER 0\nRUN mv /opt/nido/bin/claude /opt/nido/bin/claude.real\nCOPY --chmod=0755 claude ask-gate /opt/nido/bin/\nENV NIDO_RELEASE=%s\n' "${_cur#sha256:}" $REL4 > $T/turn/Dockerfile
  image_build --label nido.build=$P -t $R4 $T/turn || { image_failed "$R4, the stand-in agent's"; return 1; }
  nido core:upgrade :image "$(idof $R4)" > $T/swap.out 2>&1; grep -v 'nido launcher' $T/swap.out | tail -3 | cut -c1-260 | sed 's/^/  | /'
  await_release $REL4 600; }
# a turn of unit <s>, started by the core on <s>'s workstream as job <job>, doing what stdin's script says;
# what it printed is in $T/turn.<job>, whose last line of the script's own is "over"
turn() { # <s> <job>
  in_cli "mkdir -p $TURN; rm -f $TURN/$(wsid $1).*; cat > $TURN/$(wsid $1)"; : > "$T/turn.$2"
  # the core may be at work in the unit itself, moving it onto main: asked again until that is over
  i=0; until q "(let [o (wc/act! :nido \"$(wsid $1)\" {:command :start-job :job \"$2\" :unit \"$1\" :spec {:instructions \"Land your change.\"}})] (println (str \"turn:\" (if (seq (:events o)) \"started\" (pr-str o)))))" > $T/start.out 2>&1; grep -q '^turn:started' $T/start.out; do
    i=$((i+1)); [ $i -gt 60 ] && { bad "the core started no turn of $1: $(grep '^turn:' $T/start.out | cut -c1-300)"; return 1; }; sleep 5; done
  i=0; until in_cli "test -e $TURN/$(wsid $1).done" 2>/dev/null; do i=$((i+1)); [ $i -gt 120 ] && break; sleep 5; done
  in_cli "cat $TURN/$(wsid $1).done $TURN/$(wsid $1).part 2>/dev/null; rm -f $TURN/$(wsid $1)*" > "$T/turn.$2"; sed 's/^/  | /' "$T/turn.$2" | cut -c1-320
  grep -qx over "$T/turn.$2" || { bad "the turn $2 of $1 did not run to its end"; return 1; }; }

if part queue; then
step "nido:land:step, as the queue runs it: two changes Landed one right after the other"
small_suite; A=q1-$N; B=q2-$N
open_ws $A; open_ws $B
change $A dev/runtime/verify-verbs.$A one; change $B dev/runtime/verify-verbs.$B two
reviewed $A
echo "  | $B goes over the stand-in outcome, whatever account there is: one review is enough here"; standin $B
BASE=$(main_of); t0=$(now_ms)
press $A $B
both=; two=; end=$(( $(date +%s) + 5400 ))
while [ "$(date +%s)" -lt $end ]; do
  l=$(q "(let [a (step \"$(wsid $A)\") b (step \"$(wsid $B)\")] (println (str \"steps:\" a b \":\" (and (:closed? (st \"$(wsid $A)\")) (:closed? (st \"$(wsid $B)\"))))))" | grep '^steps:')
  [ "$l" = "${last:-}" ] || echo "  | $l"; last=$l
  case "$l" in steps::preparing:preparing:*) both=1;; steps::landing:landing:*|steps::pushing:landing:*|steps::landing:pushing:*|steps::pushing:pushing:*) two=1;; esac
  case "$l" in *:true) break;; *:needs-work*|*:asks-person*) break;; esac; sleep 4
done
[ -n "$both" ] && ok "both were being prepared at once" || bad "no reading showed both being prepared at once"
[ -z "$two" ] && ok "no reading showed both in the lane" || bad "both were landing at once"
landed $A 300; landed $B 300
if [ -s $T/landed.$A ] && [ -s $T/landed.$B ]; then
main_is $BASE 2 $A $B
q "(doseq [r (rows $t0 #{:landing-prepare :landing})] (println (str \"job:\" (:type r) (:outcome r) (boolean (some #(= \"merge-lane\" (:resource %)) (:requests r))) \" in \" (pr-str (:enclosures r)))))" | grep '^job:' > $T/jobs.out
sed 's/^/  | /' $T/jobs.out
[ "$(grep -c '^job::landing-prepare:.*false in' $T/jobs.out)" -ge 2 ] && ! grep -q '^job::landing-prepare:.*true in' $T/jobs.out && ok "each was prepared by a Job that asks for no merge lane" || bad "the preparations' Jobs"
[ "$(grep -c '^job::landing:.*true in' $T/jobs.out)" -ge 2 ] && ! grep -q '^job::landing:.*false in' $T/jobs.out && ok "each was landed by a Job holding the merge lane" || bad "the landings' Jobs"
else not_reached "main's order and signatures, and the Jobs the two went by"; fi
any_landed $A $B && paid_up
fi

if part needswork; then
step "nido:land:step: one of three changes conflicts with the one landed before it, and the third lands all the same"
small_suite; A=n1-$N; B=n2-$N; D=n3-$N; X=n4-$N
for s in $A $B $D; do open_ws $s; done
change $A dev/runtime/verify-verbs.both-$N one; change $B dev/runtime/verify-verbs.both-$N two; change $D dev/runtime/verify-verbs.$D three
echo "  | all three go over stand-in outcomes: what is looked at is the queue"
for s in $A $B $D; do standin $s; done
BASE=$(main_of)
press $A $B $D
# the three are prepared at once, and whichever of the two that conflict is ready first lands first
W=one
until_q 5400 "(some #(or (#{:needs-work :asks-person} (step %)) (and (landed %) (:closed? (st %)))) [\"$(wsid $A)\" \"$(wsid $B)\"])"
q "(println (str \"first:\" (boolean (landed \"$(wsid $B)\"))))" | grep -q '^first:true' && { x=$A; A=$B; B=$x; W=two
  overtook $A $B && ok "$A was ready first and went first, $B still being prepared" || bad "$A, Landed after $B, went first though $B was ready"; }
landed $A 300; landed $D 3600
if [ -s $T/landed.$A ] && [ -s $T/landed.$D ]; then main_is $BASE 2 $A $D; else not_reached "main's order and signatures"; fi
# with the first not on main, the second meets no conflict
if [ -s $T/landed.$A ]; then
until_q 900 "(= :needs-work (step \"$(wsid $B)\"))" && ok "$B stands as needing work" || bad "$B does not stand as needing work"
say "$(wsid $B)" $B
q "(let [e (last (ends \"$(wsid $B)\"))] (println (str \"end:\" (:step e) (:cause e) \" \" (:words e))))" > $T/end.out
grep -q "^end::refused:conflict .*verify-verbs.both-$N" $T/end.out && ok "refused as a conflict, in words that name the file" || bad "how $B ended: $(grep '^end:' $T/end.out | cut -c1-300)"
q "(let [s (st \"$(wsid $B)\")] (println (str \"left:\" (contains? (:grants s) :merge) (:closed? s))))" | grep -q '^left:truefalse' && ok "its Land stands and its workstream is open, for its agent to clear and queue again" || bad "$B's grant or its workstream is gone"
in_cli "$BARE show main:dev/runtime/verify-verbs.both-$N" | grep -qx $W && ok "main holds the first one's file, not the second's" || bad "main's verify-verbs.both-$N"
[ -z "$(sess $B "jj --ignore-working-copy log --no-graph -r '@ & conflicts()' -T commit_id")" ] && ok "the conflict was not left in $B's worktree" || bad "$B's worktree holds the conflict"
else not_reached "$B's conflict with $A, which is not on main"; fi
any_landed $A $D && paid_up

step "nido:workstream:pr:land, asked in a turn of the unit's own: refused from any other working copy, admitted from its own"
# the upgrade paid above put main's own release under the core: the one with the stand-in agent follows it
if [ ! -s $T/landed.$A ]; then not_reached "a landing asked from inside a unit's turn: $B has nothing to clear"
elif ! turn_release; then [ -n "${IMAGE_FAILED:-}" ] || bad "the core does not run the release with the stand-in agent: $(running)"; not_reached "a landing asked from inside a unit's turn"
else ok "the core runs a release whose turns can be given a script"
# a turn runs in its session's image: $B's session, made before that release, is made again on it, as a
# down and an up does, before $X's holds the workstream's sessions up
nido session:down :project nido $B > $T/down.out 2>&1; nido session:up :project nido $B > $T/up.out 2>&1
i=0; until [ "$(docker inspect -f '{{.Image}} {{.State.Running}}' $P-nido-$B 2>/dev/null)" = "$(idof $R4) true" ]; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 5; done
[ $i -le 60 ] && ok "$B's session is made again on that release" || { bad "$B's session is not on that release"; show down 3; show up 6; }
# a second unit of $B's workstream, whose session is a working copy of the same workstream and not $B's
q "(println (str \"unit:\" (if (seq (:events (wc/act! :nido \"$(wsid $B)\" {:command :open-unit :unit \"$X\" :project \"nido\" :goal \"Another working copy\"}))) \"opened\" \"refused\")))" | grep -q '^unit:opened' \
  && until_q 300 "(= :ready (get-in (st \"$(wsid $B)\") [:units \"$X\" :session :status]))" && ok "$X, a second unit of $B's workstream, is up" || bad "no second unit of $B's workstream came up"
if turn $B turn-other-$N <<SH
echo "in: \$(hostname) \$(pwd) \$NIDO_CORE_WS \$NIDO_CORE_UNIT"
ask-gate "\$1" "cd $WTS/$X && nido workstream:pr:land"
for d in $WTS/$X /nido/code/nido; do cd \$d; nido workstream:pr:land 2>&1 | grep -v 'nido launcher' > /tmp/land.out; echo "from \$d: \$(tr '\n' ' ' < /tmp/land.out)"; done
echo over
SH
then
  o=$T/turn.turn-other-$N; h=$(docker exec $P-nido-$B hostname)
  grep '^in: ' $o | grep -q " $WTS/$B nido/$(wsid $B) $B\$" && [ -n "$h" ] && ! grep -q "^in: $h " $o && ok "the core's turn of $B runs in a container of its own, in $B's working copy" || bad "where the turn ran: $(grep '^in: ' $o)"
  grep -q "^gate: refuses cd $WTS/$X " $o && ok "the turn's gate refuses the landing from $X's working copy" || bad "the gate, of a landing from $X: $(grep -A1 '^gate:' $o | tr '\n' ' ')"
  grep -q "^from $WTS/$X: pr:land · refused: This turn works on unit $B of $(wsid $B), and this directory is not its working copy, $WTS/$B — run it from there" $o \
    && ok "and so does the verb, in main's words, naming $B's own" || bad "a landing from $X: $(grep "^from $WTS/$X" $o | cut -c1-400)"
  grep -q "^from /nido/code/nido: pr:land · refused: This turn works on $(wsid $B), and this directory is no session of an open workstream — run it from the workstream's own working copy" $o \
    && ok "from the project's checkout it is refused too" || bad "a landing from the project's checkout: $(grep '^from /nido/code/nido:' $o | cut -c1-400)"
else not_reached "the refusals of a landing from another working copy"; fi
q "(let [s (st \"$(wsid $B)\")] (println (str \"left:\" (step \"$(wsid $B)\") (contains? (:grants s) :merge))))" | grep -q '^left::needs-worktrue' && ok "nothing was queued, and the Land still stands" || bad "$B after the refusals"; say "$(wsid $B)" $B
until_q 120 "(seq (:events (wc/act! :nido \"$(wsid $B)\" {:command :retract-unit-goal :unit \"$X\"})))" || bad "$X was not given up"
# the conflict cleared, as the unit's agent would
sess $B "rm -f dev/runtime/verify-verbs.both-$N" >/dev/null; change $B dev/runtime/verify-verbs.$B two; standin $B
BASE=$(main_of)
if turn $B turn-own-$N <<SH
ask-gate "\$1" "cd $WTS/$B && nido workstream:pr:land"
ask-gate "\$1" "true; nido workstream:pr:land"
cd $WTS/$B && nido workstream:pr:land > /tmp/land.out 2>&1; echo "exit \$?: \$(grep -v 'nido launcher' /tmp/land.out | tr '\n' ' ')"
echo over
SH
then
  o=$T/turn.turn-own-$N
  grep -q "^gate: admits cd $WTS/$B " $o && ok "the turn's gate admits the landing from $B's own working copy, under the person's Land" || bad "the gate, of $B's own landing: $(grep -A1 '^gate:' $o | tr '\n' ' ')"
  grep -q '^gate: refuses true; nido' $o && grep -A1 '^gate: refuses true; nido' $o | grep -q "nido workstream:pr:land\`" && ok "one with another command before it is refused, in words that say how to write it" || bad "the gate, of a landing not written plainly: $(grep -A1 '^gate: [a-z]* true' $o | tr '\n' ' ')"
  if grep -q "^exit 0: .*pr:land · main — the change is in the landing queue" $o; then
    ok "and the verb queues the change again"
    if until_q 300 "(not= :needs-work (step \"$(wsid $B)\"))" && landed $B 5400; then main_is $BASE 1 $B; paid_up; else not_reached "$B on main, and the upgrade it leaves owed"; fi
  else bad "a landing from $B's own working copy: $(grep '^exit' $o | cut -c1-400)"; not_reached "$B landed"; fi
else not_reached "a landing asked in the unit's own turn"; fi
fi
in_cli "rm -rf $TURN"
fi

if part restart; then
step "nido:land:step with the core replaced under it, while the landing's tests run"
small_suite; A=r1-$N
open_ws $A; change $A dev/runtime/verify-verbs.$A one; standin $A
BASE=$(main_of); in_cli "rm -f $HELD; touch $HOLD"
press $A
i=0; [ -e $T/queued.$A ] && until in_cli "test -e $HELD" 2>/dev/null; do i=$((i+1)); [ $i -gt 600 ] && break; sleep 5; done
if ! in_cli "test -e $HELD"; then bad "the landing's tests never ran"; say "$(wsid $A)" $A; in_cli "rm -f $HOLD"
  not_reached "the core replaced under them, and what became of the landing"
else ok "the landing's tests are running, and held"
# what the core runs now, under another name: a release of its own to every reader
cur=$(docker inspect -f '{{.Image}}' $P-core); was=$(docker inspect -f '{{.Id}}' $P-core); REL2=$(named r2)
printf 'FROM nido-pin:%s\nENV NIDO_RELEASE=%s\n' "${cur#sha256:}" $REL2 | image_build --label nido.build=$P -t $R2 - || { image_failed $R2; exit 1; }
nido core:upgrade :image "$(idof $R2)" > $T/swap.out 2>&1; grep -v 'nido launcher' $T/swap.out | tail -3 | cut -c1-260 | sed 's/^/  | /'
await_release $REL2 600; [ "$(docker inspect -f '{{.Id}}' $P-core)" != "$was" ] && serves $REL2 && ok "the core is another container, on $REL2" || bad "the core was not replaced: $(running)"
[ "$(main_of)" = "$BASE" ] && ok "nothing was pushed yet" || bad "main moved while the tests were held"
say "$(wsid $A)" "$A, under the new core"
in_cli "rm -f $HOLD"
if landed $A 7200; then
main_is $BASE 1 $A
n=$(q "(println (str \"n:\" (count (filter #(= :landed (:step %)) (ends \"$(wsid $A)\"))) \":\" (count (filter #(= :interrupted (:step %)) (ends \"$(wsid $A)\")))))" | sed -n 's/^n:\([0-9]*:[0-9]*\).*/\1/p')
case "$n" in 1:0) ok "it landed once, the step the core left taken back by the one that followed";;
             1:*) ok "it landed once, the step tried again after ${n#1:} interruption(s)";; *) bad "landed:interrupted is '$n'";; esac
[ "$(in_cli "$BARE log --format=%s main" | grep -cx "Queued: $A")" = 1 ] && ok "main holds the change once" || bad "main holds the change more than once, or not at all"
paid_up
else not_reached "that it landed once, and the upgrade it leaves owed"; fi
fi
in_cli "rm -f $HOLD $HELD"
fi

if part unanswered; then
START_MS=${START_MS:-30000}
step "a Job's container whose start is not answered: withheld past ${START_MS}ms, and cut between create and start"
small_suite; A=a1-$N; B=b1-$N; CUT=/nido/code/verify-verbs.start
open_ws $A; open_ws $B
for s in $A $B; do change $s dev/runtime/verify-verbs.$s $s; standin $s; done
# the core's release, with a shorter deadline for starts and a docker that fails the first start of a
# preparation named in $CUT/<workstream>, once, against the real daemon: `withhold` starts the
# container and never answers; `between` makes it, and is killed before it asks for its start
mkdir -p $T/cut; cat > $T/cut/docker <<SH
#!/bin/sh
real=/usr/local/bin/docker.real
if [ "\${1:-} \${2:-}" = "run -d" ] && [ -d $CUT ]; then
  for f in $CUT/ws-*; do
    ws=\${f##*/}
    case "\$*" in *"nido.attempt="*"\$ws/prepare landing "*) ;; *) continue;; esac
    mode=\$(cat "\$f" 2>/dev/null) && mv "\$f" "$CUT/done.\$ws" 2>/dev/null || continue
    case "\$mode" in
      withhold) "\$real" "\$@" > "$CUT/made.\$ws" 2>&1; exec sleep 3600;;
      between)  shift 2; "\$real" create "\$@" > "$CUT/made.\$ws" 2>&1; kill -9 \$\$;;
    esac
  done
fi
exec "\$real" "\$@"
SH
cur=$(docker inspect -f '{{.Image}}' $P-core); REL3=$(named r3)
printf 'FROM nido-pin:%s\nUSER 0\nRUN mv /usr/local/bin/docker /usr/local/bin/docker.real\nCOPY --chmod=0755 docker /usr/local/bin/docker\nENV NIDO_RELEASE=%s NIDO_JOB_START_MS=%s\n' "${cur#sha256:}" $REL3 $START_MS > $T/cut/Dockerfile
image_build --label nido.build=$P -t $R3 $T/cut || { image_failed $R3; exit 1; }
nido core:upgrade :image "$(idof $R3)" > $T/swap.out 2>&1; grep -v 'nido launcher' $T/swap.out | tail -3 | cut -c1-260 | sed 's/^/  | /'
if ! await_release $REL3 600 || [ "$(docker exec $P-core printenv NIDO_JOB_START_MS)" != "$START_MS" ]; then
  bad "the core does not run the release whose starts can be cut: $(running)"; not_reached "both starts that are not answered"
else ok "the core runs a release whose starts can be cut, each with ${START_MS}ms to answer"
in_cli "rm -rf $CUT; mkdir -p $CUT; echo withhold > $CUT/$(wsid $A); echo between > $CUT/$(wsid $B)"
# every container of the clutch's, made, started, ended and removed, as the daemon tells it
docker events --filter type=container --filter label=nido.clutch=$C --filter event=create --filter event=start --filter event=die --filter event=destroy \
  --format '{{.TimeNano}} {{.Action}} {{.Actor.ID}} {{index .Actor.Attributes "nido.attempt"}}' > $T/events 2>$T/events.err & EVENTS=$!
sleep 2; BASE=$(main_of); t0=$(now_ms)
press $A $B
landed $A 5400; landed $B 3600
sleep 5; kill "$EVENTS" 2>/dev/null; wait "$EVENTS" 2>/dev/null; EVENTS=
sort -n $T/events > $T/events.sorted; keep verbs-unanswered $T/events.sorted
q "(doseq [r (rows $t0 #{:landing-prepare :landing})] (println (str \"job:\" (:type r) (:outcome r) \" in \" (pr-str (:enclosures r)))))" | grep '^job:' | sed 's/^/  | /'
# of workstream <ws>'s landing steps (what a step itself opens runs beside it, and is not counted): how
# the first container made for one went, and whether any was started twice or beside another
story() { # <ws>
  awk -v ws="$1/" '{ t=$1; a=$2; id=$3; $1=$2=$3=""; l=substr($0,4); if (index(l, ws "prepare landing ")==0 && index(l, ws "land landing ")==0) next
      if (a=="create") { made++; if (made==1) first=id; if (made==2) second=t }
      if (a=="start")  { if (id==first) fs=t; if (++started[l]>1) again=1; if (++up>1) beside=1; isup[id]=1 }
      if (a=="die" && isup[id]) { up--; isup[id]=0 }
      if (a=="destroy" && id==first) gone=t }
    END { printf "made:%d started:%s gone:%s held:%d waited:%s again:%s beside:%s\n", made, fs?"yes":"no", gone?"yes":"no",
          (fs&&gone)?(gone-fs)/1e9:0, (gone&&second&&second>gone)?"yes":"no", again?"yes":"no", beside?"yes":"no" }' $T/events.sorted; }
for s in $A $B; do
  w=$(wsid $s); o=$(story "$w"); echo "  | $s: $o"
  in_cli "test -e $CUT/done.$w && grep -qE '^[0-9a-f]{64}' $CUT/made.$w" || { bad "the first start of $s was not cut: $(in_cli "cat $CUT/made.$w" 2>&1 | tail -1 | cut -c1-300)"; continue; }
  if [ $s = $A ]; then
    case "$o" in *"started:yes gone:yes"*) ok "$s: a container whose start was withheld ran, and was removed";; *) bad "$s: its first container: $o";; esac
    h=$(echo "$o" | sed 's/.*held:\([0-9]*\).*/\1/'); [ "${h:-0}" -ge $((START_MS / 1000 - 5)) ] && ok "and not before the start's deadline, ${h}s after it started" || bad "$s: removed ${h}s after it started, before the start's deadline"
  else
    case "$o" in *"started:no gone:yes"*) ok "$s: a container made and never started was swept";; *) bad "$s: its first container: $o";; esac
  fi
  case "$o" in *"waited:yes"*) ok "$s: its next Job's container was made only once that one was gone";; *) bad "$s: its next Job did not wait: $o";; esac
  case "$o" in *"again:no beside:no") ok "$s: no Attempt was started twice, and no two of its Jobs ran at once";; *) bad "$s: something ran twice, or beside another: $o";; esac
  if [ -s $T/landed.$s ]; then
    n=$(q "(println (str \"n:\" (count (filter #(= :landed (:step %)) (ends \"$w\"))) \":\" (count (filter #(= :interrupted (:step %)) (ends \"$w\")))))" | sed -n 's/^n:\([0-9]*:[0-9]*\).*/\1/p')
    case "$n:$s" in "1:0:$A") ok "$s landed once: the cut try had said the change was prepared before its deadline ended it";;
      1:0:*) bad "$s landed, and no interruption is recorded";; 1:*) ok "$s landed once, the cut try an interruption the queue made good itself";; *) bad "$s: landed:interrupted is '$n'";; esac
    q "(println (str \"unknowns:\" (count (mapcat :unknowns (vals (:units (st \"$w\")))))))" | grep -q '^unknowns:0' && ok "and nothing of it waits for a person to settle" || bad "$s: its unit holds an unknown"
    [ "$(in_cli "$BARE log --format=%s main" | grep -cx "Queued: $s")" = 1 ] && ok "and main holds it once" || bad "main holds $s more than once, or not at all"
  else not_reached "that $s landed once"; fi
done
left=$(docker ps -a --filter label=nido.clutch=$C --filter label=nido.enclosure --filter status=created --format '{{.Names}}') && [ -z "$left" ] && ok "no container is left made and never started" || bad "left, never started: $left"
in_cli "rm -rf $CUT"
fi
# the landings' own upgrade puts the core on main's release, whose docker is the plain one; with none, back by hand
if [ -s "$T/landed.$A" ] || [ -s "$T/landed.$B" ]; then paid_up
elif [ "$(docker inspect -f '{{.Image}}' $P-core)" != "$cur" ]; then nido core:upgrade :image "$cur" > $T/swap.out 2>&1
  i=0; until [ "$(docker inspect -f '{{.Image}}' $P-core 2>/dev/null)" = "$cur" ] && nido core:status 2>/dev/null | grep -q "serving:  yes"; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 5; done
  [ $i -le 60 ] && ok "the core is back on the release it had" || bad "the core was not put back on the release it had: $(tail -2 $T/swap.out)"; fi
fi

if part upgrade; then
WATCH=${WATCH:-180}  # past the first wait of [:landing :backoff], a minute: when one held to be tried again would run
step "nido:land:upgrade, started by the core: what a landing leaves owed is paid once"
small_suite; A=u1-$N; B=u2-$N; D=u3-$N
in_cli "$BARE cat-file -e main:resources/user.clj" 2>/dev/null && { bad "main still holds the broken release of an earlier run: start a new clutch"; exit 1; }
open_ws $A; change $A dev/runtime/verify-verbs.$A one; standin $A; t0=$(now_ms)
press $A; if ! landed $A 5400; then not_reached "every check of the upgrade a landing leaves owed"; else
GOOD=$(cat $T/landed.$A); paid_up
docker ps -a --filter label=nido.clutch=$C --filter label=nido.role=verb --format '{{.Names}} {{.Label "nido.verb"}}' > $T/verbs.out
grep -q "land-upgrade $(short $GOOD)" $T/verbs.out && ok "in a verb container of the core's: $(grep "land-upgrade $(short $GOOD)" $T/verbs.out)" || bad "no land-upgrade container for $(short $GOOD): $(cat $T/verbs.out)"
told $GOOD; r=$?; [ $r = 1 ] && ok "nothing is told of it: it is read as having put the services on $(short $GOOD), across the core being replaced" || bad "told of $(short $GOOD): $(tail -1 $T/told.out | cut -c1-400)"
q "(doseq [r (rows $t0 #{:core-upgrade})] (println (str \"job:\" (:outcome r) \" in \" (pr-str (:enclosures r)))))" | grep '^job:' > $T/jobs.out; sed 's/^/  | /' $T/jobs.out
[ "$(grep -c '^job::succeeded in \["' $T/jobs.out)" = 1 ] && [ "$(wc -l < $T/jobs.out | tr -d ' ')" = 1 ] && ok "as one :core-upgrade Job, in a container of its own" || bad "the :core-upgrade Jobs since the Land"
q "(doseq [r (rows $t0 #{:readings-prepare})] (println (str \"made:\" (:outcome r) (boolean (some #(= \"merge-lane\" (:resource %)) (:requests r))))))" | grep '^made:' > $T/made.out
[ "$(cat $T/made.out)" = "made::succeededfalse" ] && ok "after one Job that made its data and asked for no merge lane" || bad "the Jobs that made its data: $(tr '\n' ' ' < $T/made.out)"
sleep 60; [ "$(runs_for $GOOD)" = 1 ] && ok "and the core started none again" || bad "the core started $(runs_for $GOOD) upgrades onto $(short $GOOD)"

step "nido:land:upgrade onto a landing whose core does not serve: put back, and not repeated"
open_ws $B
# a core's JVM reads user.clj from its classpath before anything else; no other JVM of nido's is touched
sess $B 'cat > resources/user.clj' >/dev/null <<'CLJ'
;; Written by dev/runtime/verify-verbs.sh into its scratch origin alone: a core of this release dies at its start.
;; It names its namespace: land:check refuses a changed file whose namespace nothing declares.
(ns user)
(when (.contains (str (System/getProperty "sun.java.command")) "nido.core.release run")
  (throw (ex-info "broken on purpose by verify-verbs.sh" {})))
CLJ
change $B dev/runtime/verify-verbs.$B two; standin $B
press $B; if ! landed $B 5400; then not_reached "the upgrade onto a release that does not serve, and the one after it"; else
BROKEN=$(cat $T/landed.$B)
until_q 2400 "(some #(and (= \"$BROKEN\" (:commit %)) (:failed? %)) (unpaid))" && ok "the upgrade onto $(short $BROKEN) is answered as failed" || bad "no failed upgrade onto $(short $BROKEN)"
await_release "$(short $GOOD)" 600 && ok "the core serves $(short $GOOD) again" || bad "the core runs $(running), not $(short $GOOD)"
others_serve 300 && ok "and so do intake and the dashboard, on the same release" || bad "after the put-back:$why"
upgrade_said $BROKEN; grep '^land' $T/upgrade.out | cut -c1-300 | sed 's/^/  | /'
told $BROKEN && ok "what is told of $(short $BROKEN) is that upgrade's own words: $(tail -1 $T/told.out | cut -c1-200)" || bad "told of $(short $BROKEN): $(tail -1 $T/told.out | cut -c1-400)"
grep -q "restored $(short $GOOD)" $T/upgrade.out && grep -q "core not upgraded" $T/upgrade.out && ok "it said the core was not upgraded, and what was restored" || { bad "what the upgrade said"; show upgrade 6; }
echo "  | watching ${WATCH}s for a second try"; sleep $WATCH
[ "$(runs_for $BROKEN)" = 1 ] && ok "it was not tried again" || bad "the core started $(runs_for $BROKEN) upgrades onto $(short $BROKEN)"
serves "$(short $GOOD)" && ok "and $(short $GOOD) still serves" || bad "the core runs $(running)"

step "a landing whose release can make no data: no upgrade of it is started, it is told, and not made again"
U=u4-$N; open_ws $U
sess $U 'cat > resources/user.clj' >/dev/null <<'CLJ'
;; Written by dev/runtime/verify-verbs.sh into its scratch origin alone: a release of this makes no data.
;; It says so as nido's own maker does, in the last line it prints.
(ns user)
(when (.contains (str (System/getProperty "sun.java.command")) "nido.core.release prepare")
  (println "no data on purpose by verify-verbs.sh") (flush) (System/exit 1))
CLJ
change $U dev/runtime/verify-verbs.$U no-data; standin $U; was=$(docker inspect -f '{{.Id}} {{.State.StartedAt}}' $P-core)
press $U; if ! landed $U 5400; then not_reached "the upgrade onto a release that can make no data"; else
NODATA=$(cat $T/landed.$U)
until_q 1800 "(some #(and (= \"$NODATA\" (:commit %)) (:failed? %)) (unpaid))" && ok "the upgrade onto $(short $NODATA) is answered as failed" || bad "no failed upgrade onto $(short $NODATA)"
q "(println (str \"kept:\" (some #(when (= \"$NODATA\" (:commit %)) (str (:tries % 0) \"|\" (:words %))) (unpaid))))" | grep '^kept:' > $T/kept.out; cut -c1-300 $T/kept.out | sed 's/^/  | /'
grep -q "data could not be prepared.*no data on purpose" $T/kept.out && ok "with words that name the making, and the maker's own" || bad "the words kept: $(cut -c1-400 $T/kept.out)"
told $NODATA && ok "and it is told: $(tail -1 $T/told.out | cut -c1-200)" || bad "told of $(short $NODATA): $(tail -1 $T/told.out | cut -c1-400)"
sleep $WATCH; [ "$(makes_for $NODATA)" = 1 ] && [ "$(runs_for $NODATA)" = 0 ] && ok "in ${WATCH}s its data was not made again, and no upgrade was started" || bad "the core started $(makes_for $NODATA) makings and $(runs_for $NODATA) upgrades onto $(short $NODATA)"
[ "$(docker inspect -f '{{.Id}} {{.State.StartedAt}}' $P-core)" = "$was" ] && serves "$(short $GOOD)" && ok "the core was never stopped" || bad "the core is another, or was started again: $(running)"
fi

step "the landing after it is owed an upgrade again, and paid"
open_ws $D; sess $D 'rm -f resources/user.clj' >/dev/null; change $D dev/runtime/verify-verbs.$D three; standin $D
press $D; if ! landed $D 5400; then not_reached "the upgrade onto a landing after one that failed"; else
in_cli "$BARE cat-file -e main:resources && ! $BARE cat-file -e main:resources/user.clj" 2>/dev/null && ok "main no longer holds what broke the release" || bad "main still holds what broke the release, or could not be read"
paid_up
told "$(cat $T/landed.$D)"; r=$?; [ $r = 1 ] && ok "and nothing is told of $D" || bad "told of $D: $(tail -1 $T/told.out | cut -c1-400)"
fi; fi; fi
fi

if part unstarted; then
step "nido:land:upgrade, whose upgrader cannot start: tried five times while changes land, then failed and told"
small_suite; A=h1-$N; B=h2-$N; D=h3-$N
[ -d "$HIST.away" ] && [ ! -e "$HIST" ] && mv "$HIST.away" "$HIST"
case "$(docker inspect -f '{{index .Config.Labels "nido.history"}}' $P-core)" in "jobs=$HIST") ;; *) bad "this clutch was brought up without the history this part moves away: start a new one"; exit 1;; esac
for s in $A $B $D; do open_ws $s; change $s dev/runtime/verify-verbs.$s $s; standin $s; done
was=$(docker inspect -f '{{.Id}}' $P-core)
mv "$HIST" "$HIST.away"; echo "  | $HIST is moved away: no container that binds it starts"
# what the core holds of the upgrade it owes: <tries>:<failed>:<words>
owes() { q '(let [u (unpaid)] (println (str "owes:" (reduce max 0 (keep :tries u)) ":" (boolean (some :failed? u)) ":" (some :words (reverse u)))))' | grep '^owes:' | tail -1; }
tries() { owes | cut -d: -f2; }
press $A; if ! landed $A 5400; then not_reached "every check of an upgrade that never starts"; else
until_q 600 "(some #(pos? (:tries % 0)) (unpaid))" && ok "the upgrade onto $(short "$(cat $T/landed.$A)") was tried and is held to be tried again" || bad "no try was counted: $(owes)"
owes | grep -q "$HIST" && ok "with the reason, the path that is gone" || bad "the reason kept: $(owes | cut -c1-400)"
n1=$(tries); press $B
if landed $B 1800; then
  o=$(owes); case "$o" in *:true:*) bad "the upgrade had failed for good before $B landed, so nothing is shown of a landing between two tries";;
    *) ok "$B landed behind the upgrade that does not start"; n2=$(echo "$o" | cut -d: -f2)
       [ "${n2:-0}" -ge "${n1:-1}" ] && [ "${n2:-0}" -gt 0 ] && ok "and the count went on over it, ${n1} to ${n2}" || bad "the count was ${n1} and is ${n2} after $B landed";; esac
fi
until_q 2700 "(some :failed? (unpaid))" && ok "the upgrade is given up" || bad "it is not given up: $(owes | cut -c1-400)"
o=$(owes); echo "  | $o" | cut -c1-400
case "$o" in *"tried 5 times in a row"*"$HIST"*) ok "after five tries in a row, with the reason of the last";; *) bad "what is kept of it: $(echo "$o" | cut -c1-400)";; esac
runs() { r=0; for s in $A $B; do [ -s $T/landed.$s ] && r=$((r + $(runs_for "$(cat $T/landed.$s)"))); done; echo $r; }
[ "$(runs)" = 5 ] && ok "the core started five, by what it keeps of each" || bad "the core started $(runs)"
[ "$(docker inspect -f '{{.Id}}' $P-core)" = "$was" ] && serves "$(running)" && ok "the core is the one it was, and serves" || bad "the core is another, or does not serve: $(running)"
curl -s -m 30 "http://127.0.0.1:$PORT/operations" > $T/ops.html
grep -q "Failed upgrade" $T/ops.html && grep -q "tried 5 times in a row" $T/ops.html && ok "the Operations page tells the person, with the reason" || bad "the Operations page says nothing of it"
echo "  | the desktop notification is not looked at: there is no desktop here"
sleep 120; [ "$(runs)" = 5 ] && ok "none is started in the two minutes after" || bad "the core started $(runs)"

step "the cause lifted: the next landing owes an upgrade of its own, and it is paid"
mv "$HIST.away" "$HIST"
press $D; if ! landed $D 5400; then not_reached "the upgrade after one that was given up"; else paid_up
curl -s -f -m 30 "http://127.0.0.1:$PORT/operations" > $T/ops.html
grep -q 'id=\|class=' $T/ops.html && ! grep -q "Failed upgrade" $T/ops.html && ok "and the Operations page no longer names the failed one" || bad "the Operations page after it"; fi
fi
[ -d "$HIST.away" ] && [ ! -e "$HIST" ] && mv "$HIST.away" "$HIST" || true
fi

if part rebase; then
step "nido:rebase:step, as the core runs it: main moves, one session is idle, one conflicts and one has a program left running in it"
E=e1-$N; S=s1-$N; K=k1-$N
open_ws $E; open_ws $S; open_ws $K
change $E dev/runtime/verify-verbs.$E one; change $S dev/runtime/verify-verbs.$S two
MOVED=dev/runtime/verify-verbs.moved-$N; change $K $MOVED mine
# no shell, which nido's own reading of a session is too: a program, so the core's words tell the two apart
docker exec -d -w $WTS/$S $P-nido-$S sh -c 'echo $$ > /tmp/verify-program.pid; exec sleep 7200'
# intake reads main every two minutes, and its first reading tells nobody: it must have made one
i=0; until in_cli "find \$NIDO_HOME -type f -path '*main-nido*' 2>/dev/null" | grep -q .; do i=$((i+1)); [ $i -gt 40 ] && break; sleep 10; done
[ $i -le 40 ] && ok "intake watches the scratch origin's main" || bad "intake keeps no reading of main"
# a session's commit; where none is read, words no two readings share, so that nothing passes as not moved
tip_of() { sess $1 "jj --ignore-working-copy log --no-graph -r @ -T commit_id" | grep -o '[0-9a-f]\{40\}$' || echo "no commit of $1 was read at $(date +%s)"; }
# main moved by a commit that puts <text> into <file>: its new tip in M, 1 where it did not move
move_main() { # <file> <text>
  M0=$(main_of)
  in_cli "set -e; rm -rf /nido/code/moved; git clone -q /nido/code/git/nido.git /nido/code/moved; cd /nido/code/moved; echo $2 > $1
  git add -A; git -c user.name=verify -c user.email=v@v commit -q -m 'Main moves'; git push -q origin HEAD:main; rm -rf /nido/code/moved" > $T/moved.out 2>&1 || true
  M=$(main_of); [ -n "$M" ] && [ "$M" != "$M0" ] || { bad "main was not moved: $(tail -3 $T/moved.out)"; return 1; }; }
S0=$(tip_of $S); K0=$(tip_of $K)
if ! move_main $MOVED theirs; then not_reached "every rebase onto a main that moved"; else
until_q 420 "(every? #(= \"$M\" (get-in (st %) [:mains \"nido\" :commit])) [\"$(wsid $E)\" \"$(wsid $S)\" \"$(wsid $K)\"])" && ok "intake told the three workstreams that main moved to $(short $M)" || bad "main's move to $(short $M) reached not all three workstreams"
# what the core's rebase of a session answered: the report of its Job
reports() { in_cli "find \$NIDO_HOME/core/turns \$NIDO_HOME/launch/jobs -type f -path '*$(wsid $1)*' -path '*rebase*' -exec grep -hs '^NIDO-REPORT' {} +" | grep "$M" || true; }
answered() { reports $1 | tail -1; }
for s in $E $S $K; do i=0; until [ -n "$(answered $s)" ]; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 10; done; answered $s > $T/rebase.$s; echo "  | $s: $(cut -c1-300 $T/rebase.$s)"; done
# from the line's start: jj's word that it knows no such commit names it too
on_main() { [ -n "$(sess $1 "jj --ignore-working-copy log --no-graph -r '$M & ::@' -T commit_id" | grep "^$M")" ]; }
case "$(cat $T/rebase.$E)" in
  *":outcome :rebased"*) on_main $E && ok "the core rebased the idle $E onto main itself" || bad "$E reads rebased and is not on main"
     until_q 60 "(= \"$M\" (get-in (st \"$(wsid $E)\") [:units \"$E\" :base]))" && ok "and the core holds main as its base" || bad "$E's base is not main"
     sess $E "cat dev/runtime/verify-verbs.$E" | grep -qx one && ok "with its change kept" || bad "$E lost its change";;
  *":outcome :occupied"*) bad "the idle $E was left where it is as if somebody were in it: $(cut -c1-300 $T/rebase.$E)";;
  "") bad "the core tried no rebase of $E";; *) bad "the rebase of $E: $(cut -c1-300 $T/rebase.$E)";; esac
[ "$(tip_of $S)" = "$S0" ] && ok "$S, with a program left running in it, was not moved" || bad "$S was moved under the program in it"
case "$(cat $T/rebase.$S)" in
  *":outcome :occupied"*": a program nido did not start there, such as an editor or an agent, is open in the session's container $P-nido-$S\""*)
     ok "because of that program, which the core names by its kind and its container";;
  *":outcome :occupied"*) bad "$S was left, but not because of the program in it: $(cut -c1-300 $T/rebase.$S)";;
  *) bad "the rebase of $S: $(cut -c1-300 $T/rebase.$S)";; esac
case "$(cat $T/rebase.$K)" in *":outcome :conflicted"*"$MOVED"*) ok "the rebase of $K conflicts, and names the file";; *) bad "the rebase of $K: $(cut -c1-300 $T/rebase.$K)";; esac
[ "$(tip_of $K)" = "$K0" ] && sess $K "cat $MOVED" | grep -qx mine && ok "$K is back on the commit it had, its change and all" || bad "$K was not put back"
# its recipe is off, so no conductor turn hears it: what one would hear stays in the inbox to be counted
heard() { q "(let [s (st \"$(wsid $K)\")] (println (str \"heard:\" (count (filter #(= :rebase-handed-over (:kind %)) (vals (:inbox s)))) \":\" (first (get-in s [:units \"$K\" :rebase :handed-over :paths])))))" | grep '^heard:'; }
[ "$(heard)" = "heard:1:$MOVED" ] && ok "it is handed over, and put before the conductor once, by the file it conflicts in" || bad "$K's conflict before its conductor: $(heard)"

step "the session a program held back: rebased once that has ended"
sess $S 'kill $(cat /tmp/verify-program.pid)' >/dev/null
# looked at again five minutes after it was found occupied
if until_q 720 "(= \"$M\" (get-in (st \"$(wsid $S)\") [:units \"$S\" :base]))"; then
  on_main $S && sess $S "cat dev/runtime/verify-verbs.$S" | grep -qx two && ok "the core rebased $S onto main, its change kept" || bad "the core holds main as $S's base, and its worktree is not on it or lost its change"
else answered $S > $T/rebase.$S; bad "$S was not rebased within 12 minutes of the program's end: $(cut -c1-300 $T/rebase.$S)"; fi
[ "$(tip_of $K)" = "$K0" ] && [ "$(heard)" = "heard:1:$MOVED" ] && ok "and $K, tried once, was neither tried nor told of again" || bad "$K meanwhile: $(heard)"

step "main moves ${MOVES:=4} times more: the steps of all the sessions run at once, and none may take another's reading for a person"
# nothing of this script's is run in a session while the core may look at it: what it asks, it asks from the
# cli and the core. $K, handed over, is tried anew on each main, so its step is among those that meet
seen=0; rounds=0
while [ $rounds -lt $MOVES ]; do
  rounds=$((rounds+1)); move_main dev/runtime/verify-verbs.round$rounds-$N $rounds || break
  for s in $E $S; do
    until_q 720 "(= \"$M\" (get-in (st \"$(wsid $s)\") [:units \"$s\" :base]))" || bad "move $rounds: $s was not rebased within 12 minutes"
  done
  for s in $E $S $K; do
    i=0; until [ -n "$(answered $s)" ]; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 10; done
    [ $i -le 60 ] || { seen=$((seen+1)); echo "  | move $rounds, $s: no rebase of it answered"; }
    reports $s | grep -v ':outcome :rebased\|:outcome :conflicted' | sort -u > $T/unvacant
    [ -s $T/unvacant ] || continue
    seen=$((seen+$(wc -l < $T/unvacant))); sed "s/^/  | move $rounds, $s: /" $T/unvacant | cut -c1-420
  done
done
[ $rounds = $MOVES ] && [ $seen = 0 ] && ok "in $rounds moves every session read vacant at once" || bad "$seen answer(s) in $rounds move(s) did not read vacant, each printed above"

step "an exec in a session that is nido's own is nobody until its deadline; the same one without nido's mark is somebody"
# asked of the core's own reading, from the core: what holds a rebase back, without a move of main for each
occupied() { docker exec -i $P-core sh -c 'cat > /tmp/verify-occ.clj && bb --config /opt/nido/src/bb.edn /tmp/verify-occ.clj 2>&1' <<X | grep '^occupancy' | tail -1
(require '[babashka.process :as p] '[nido.platform.occupancy :as o])
(println "occupancy" (pr-str (o/occupancy (fn [argv _] (select-keys @(p/process (mapv str argv) {:out :string :err :string}) [:exit :out :err]))
                                          {:cli "docker" :clutch "$C" :asker "$P-core"}
                                          {:worktree "$WTS/$E" :nrepl-ports []})))
X
}
# a program left in $E's container by an exec made with <options>, what the reading then says, and its end
with_exec() { # <options…>
  docker exec $P-nido-$E rm -f /tmp/verify-own.pid
  docker exec -d "$@" -w $WTS/$E $P-nido-$E sh -c 'echo $$ > /tmp/verify-own.pid; exec sleep 600'
  i=0; until docker exec $P-nido-$E test -s /tmp/verify-own.pid; do i=$((i+1)); [ $i -gt 20 ] && break; sleep 1; done
  # the reading counts only where the program was there to be read: it is ended after it
  sleep 3; _o=$(occupied); docker exec $P-nido-$E sh -c 'kill $(cat /tmp/verify-own.pid)' && echo "$_o" || echo "the program left in $E was not running"; }
r=$(occupied); case "$r" in *":seen :vacant"*) ok "nobody is in $E to begin with";; *) bad "$E before: ${r:-no answer}";; esac
r=$(with_exec -e NIDO_OWN_EXEC=600); case "$r" in *":seen :vacant"*) ok "one that carries nido's mark, within its 600s, is nobody";; *) bad "marked, 600s: ${r:-no answer}";; esac
r=$(with_exec -e NIDO_OWN_EXEC=1); case "$r" in *":seen :occupied"*"$P-nido-$E\""*) ok "one past the 1s it was marked with is somebody";; *) bad "marked, 1s: ${r:-no answer}";; esac
r=$(with_exec); case "$r" in *":seen :occupied"*"$P-nido-$E\""*) ok "and so is one with no mark";; *) bad "unmarked: ${r:-no answer}";; esac
r=$(occupied); case "$r" in *":seen :vacant"*) ok "$E is empty again once they ended";; *) bad "$E after: ${r:-no answer}";; esac

step "a shell a person opened, named as one"
docker exec -d -w $WTS/$E $P-nido-$E sh -c 'sleep 7200 & echo "$$ $!" > /tmp/verify-shell.pid; wait'
i=0; until docker exec $P-nido-$E sh -c 'test -s /tmp/verify-shell.pid' 2>/dev/null; do i=$((i+1)); [ $i -gt 20 ] && break; sleep 1; done
E0=$(tip_of $E)
if move_main dev/runtime/verify-verbs.shell-$N shell; then
  i=0; until [ -n "$(answered $E)" ]; do i=$((i+1)); [ $i -gt 60 ] && break; sleep 10; done; answered $E > $T/rebase.$E
  case "$(cat $T/rebase.$E)" in
    *":outcome :occupied"*": a shell is open in the session's container $P-nido-$E\""*) ok "$E is left because of its shell, which the core names";;
    *) bad "the rebase of $E with a shell in it: $(cut -c1-420 $T/rebase.$E)";; esac
  [ "$(tip_of $E)" = "$E0" ] && ok "and was not moved" || bad "$E was moved under its shell"
fi
sess $E 'kill $(cat /tmp/verify-shell.pid)' >/dev/null
fi
fi

if part explorer; then
step "the dashboard replaced while its drawing stands: the explorer it leaves is ended, and its room given back"
drawn() { # the explorers admitted now, a line each: the container
  nido admission:status 2>/dev/null | tr -d '\r' | awk '$2 == "explorer"' | sed -n 's/.*{:enclosure "\([^"]*\)"}.*/\1/p'; }
curl -s -o /dev/null "http://127.0.0.1:$PORT/structure?project=nido"
i=0; while :; do c=$(curl -s -o /dev/null -w '%{http_code}' "http://127.0.0.1:$PORT/structure/explorer/nido/"); [ "$c" = 503 ] && [ $i -lt 90 ] || break; i=$((i+1)); sleep 2; done
drawn > $T/drawn; old=$(docker inspect -f '{{.Id}}' $P-dashboard)
if [ "$c" != 200 ] || [ ! -s $T/drawn ]; then bad "no drawing stands: /structure/explorer/nido/ answers $c, explorers admitted: $(tr '\n' ' ' < $T/drawn)"; not_reached "what becomes of it"
else ok "a drawing stands, in $(tr '\n' ' ' < $T/drawn)"
# the moment the dashboard that shows it is gone, to the second, while the upgrade goes on
(while docker inspect -f '{{.State.Running}}' $old 2>/dev/null | grep -q true; do sleep 1; done; date +%s > $T/old.gone) & seen=$!
cur=$(docker inspect -f '{{.Image}}' $P-core); REL2=$(named r2x)
printf 'FROM nido-pin:%s\nENV NIDO_RELEASE=%s\n' "${cur#sha256:}" $REL2 | image_build --label nido.build=$P -t $R2 - || { image_failed $R2; exit 1; }
nido core:upgrade :image "$(idof $R2)" > $T/swap.out 2>&1; grep -v 'nido launcher' $T/swap.out | tail -3 | cut -c1-260 | sed 's/^/  | /'
if ! await_release $REL2 600 || [ ! -s $T/old.gone ]; then kill $seen 2>/dev/null; bad "the dashboard was not replaced: $(running)"; not_reached "what becomes of its drawing"
else ok "the dashboard is another container, on $REL2"
gone=$(cat $T/old.gone); left=; freed=
while [ $(( $(date +%s) - gone )) -lt 300 ]; do
  [ -n "$left" ] || { up=; while read -r x; do docker inspect -f '{{.State.Running}}' $x 2>/dev/null | grep -q true && up=1; done < $T/drawn; [ -n "$up" ] || left=$(( $(date +%s) - gone )); }
  # an answer that names its count of leases was read; none is no word that they are gone
  nido admission:status 2>/dev/null > $T/leases; grep -q '^leases:' $T/leases && ! grep -qFf $T/drawn $T/leases && freed=$(( $(date +%s) - gone ))
  [ -n "$left" ] && [ -n "$freed" ] && break; sleep 2; done
[ -n "$left" ] && [ $left -le 90 ] && ok "its explorer is ended ${left}s after it went" || bad "its explorer: ${left:-still there 300}s after it went"
[ -n "$freed" ] && [ $freed -le 90 ] && ok "and no lease of it is left, ${freed}s after" || bad "its lease: ${freed:-still held 300}s after"
fi; fi
fi

if part claims; then
step "a drain's claim: main moves at origin alone, and intake fetches it and notes in the core which commit landed the claim"
i=0; until in_cli "find \$NIDO_HOME -type f -path '*main-nido*' 2>/dev/null" | grep -q .; do i=$((i+1)); [ $i -gt 40 ] && break; sleep 10; done
[ $i -le 40 ] && ok "intake watches the scratch origin's main" || bad "intake keeps no reading of main"
nido drain:start :project nido :exit "no private temporary path reaches a Job" :established-by-commit "$(main_of)" > $T/drain.out 2>&1
D=$(grep -o 'ws-[0-9]*-[0-9a-f]*' $T/drain.out | head -1)
if [ -z "$D" ]; then bad "drain:start"; show drain; not_reached "what main holds of its claim"; else
HOLDER=canvas.platform.shared-tmp/platform-shared-tmp
q "(let [n (fn [] (count (:entries (ws/read-ws :nido \"$D\"))))]
     (ws/append-entry! :nido \"$D\" {:kind :intent} (pr-str {:format :intent :goal \"Every temporary path is made in one place.\" :done-when [\"Every temporary path is made in one place.\"]}))
     (ws/append-entry! :nido \"$D\" {:kind :design} (pr-str {:format :design :envisioned true :intent {:seq (n)} :summary \"Every temporary path is made in one place.\"
        :scope [\"nido.platform.shared-tmp\"] :serves {} :argue [] :establishes {\"$HOLDER\" [1]}}))
     (println (str \"design:\" (n))))" > $T/claim.out 2>&1
SEQ=$(sed -n 's/^design:\([0-9]*\).*/\1/p' $T/claim.out | head -1)
[ -n "$SEQ" ] && ok "the drain $D waits with the claim at its design #$SEQ" || { bad "the claim was not written"; show claim 6; }
# what the core holds of it: "<standing> <the commits> <main>"
noted() { q "(let [c (:claim-on-main (st \"$D\"))] (println (str \"noted:\" (when c (name (:standing c))) \" \" (pr-str (:commits c)) \" \" (:main c) \" \" (:why c))))" | sed -n 's/^noted://p' | tail -1; }
until_q 180 "(= [${SEQ:-0} :missing] ((juxt :design :standing) (:claim-on-main (st \"$D\"))))" && ok "the core holds that main has no commit of it yet" || bad "before main moved: $(noted)"
B0=$(main_of)
in_cli "set -e; rm -rf /nido/code/moved; git clone -q /nido/code/git/nido.git /nido/code/moved; cd /nido/code/moved; mkdir -p canvas/claims
cat > canvas/claims/verify_$N.clj <<X
(ns canvas.claims.verify-$N
  (:require [canvas.vocab.claim :refer [Generic]] [canvas.platform.shared-tmp :as shared-tmp]))
(Generic made-in-one-place-$N
  \"Every temporary path is made in one place.\"
  {:owner shared-tmp/platform-shared-tmp :kind \"guarantee\" :source \"judged\"
   :select '[(plays ?r ?n) [?r :entity/name \"verify-$N\"]]})
X
git add -A; git -c user.name=verify -c user.email=v@v commit -q -m 'State the claim' -m 'Drain: $D'; git push -q origin HEAD:main; rm -rf /nido/code/moved" > $T/moved.out 2>&1
M=$(main_of)
co_main() { in_cli 'cd /nido/code/nido && jj --ignore-working-copy log --no-graph -r main@origin -T commit_id' | tr -d '\r'; }
if [ "$M" = "$B0" ]; then bad "main was not moved: $(tail -3 $T/moved.out)"; not_reached "what main holds of the claim"; else
case "$(co_main)" in "$M") echo "  | the checkout held $(short $M) at once: who fetched it is not told apart here";;
  "") bad "the checkout's main of origin could not be read";; *) ok "main moved to $(short $M) at origin, and the project's checkout does not hold it";; esac
until_q 420 "(let [c (:claim-on-main (st \"$D\"))] (and (= :landed (:standing c)) (= [\"$M\"] (:commits c)) (= \"$M\" (:main c))))" \
  && ok "the core holds the claim landed, by $(short $M) alone, read at that main" || bad "after main moved: $(noted)"
[ "$(co_main)" = "$M" ] && ok "and the checkout's main of origin is $(short $M)" || bad "the checkout's main of origin is $(co_main)"
nido drain:claim :project nido :drain "$D" :design "$SEQ" :commit "$M" > $T/approve.out 2>&1; answers 0 approve $?
q "(println (str \"approved:\" (:commit (last (ws/entries-of :nido \"$D\" :claim-approved)))))" | grep -q "^approved:$(echo $M | cut -c1-8)" && ok "and the person's approval of it names that commit" || { bad "the approval is not recorded"; show approve 5; }
fi
nido workstream:close :project nido :ws-id "$D" :outcome dropped > $T/close.out 2>&1; answers 0 close $?
fi
fi

DONE=1; echo; echo "verify-verbs: $(uname -n) $(uname -m): $pass passed, $fail failed, $pend pending"
[ "$fail" = 0 ]
exit $?
}
