#!/bin/sh
# the run's first line names the tree it runs on (dev/runtime/tree-id.sh; TREE_ROOT, else SRC, else this script's checkout, else $PWD)
_tr=${TREE_ROOT:-${SRC:-$(cd "$(dirname "$0")/../.." 2>/dev/null && pwd)}}; [ -f "$_tr/dev/runtime/tree-id.sh" ] || _tr=$PWD
if [ -f "$_tr/dev/runtime/tree-id.sh" ]; then . "$_tr/dev/runtime/tree-id.sh"; tree_line "$_tr"; else echo "tree unknown (no dev/runtime/tree-id.sh under $_tr)"; fi
# Decision 7 (r4-cutover B1): the change that moves nido into its runtime lands from a host
# checkout. Outside the runtime `bb nido:land:check` and `bb nido:land` run their Jobs (the landing
# Job, the check's fukan readings, the suite) under the harness's Enclosure driver, as
# `bb nido:test` does, and the landing upgrades nothing after its push, saying so.
#
# Everything runs from a fresh host clone whose `origin` is a scratch BARE remote this script
# creates — never a real origin — over a scratch nido home served by a core daemon of its own
# (started here from the clone's source, killed by its recorded pid), so nothing it runs reaches a
# live clutch's home, core or services.
#
#   A. The tree under landing (default: the workspace this script is in, working copy included),
#      as one commit on the main it was built on. `bb nido:land:check` there must READ the fabric
#      on the host: fukan's structure verdict and the implementation reading both answer. Its
#      verdict is printed; a refusal for want of a review of the arc is expected (no review ran
#      here), "the fabric could not be read" never is.
#   (r6 decision 9) B also shows that this tree's land:check refuses a landing that did not mark its
#   check as its own — the landing of a nido that predates its runtime, the host's `nido land` — and that
#   this tree's landing leaves the host's nido checkout (HOST_NIDO, default ~/Code/nido) where it was,
#   saying why: read with jj --ignore-working-copy before and after, so nothing is written there.
#   B. With the scratch remote's main moved to that tree, a one-line follow-on change is landed end
#      to end, by the route a person takes from a host checkout (decision 7, r5-cutover B1):
#      `bb nido:land:check` refuses for want of a review and names `bb nido:review:loop` as the way
#      out; that review runs from the same checkout — its judges, lens and fixer are Jobs under the
#      harness's Enclosure driver, recorded by the scratch core — and records its outcome; then
#      `bb nido:land:check` exits 0, and `bb nido:land` finds that review standing (it runs one itself
#      where none does), prepares the change, opens its gate as a landing Job over a copy of the code
#      it started with, and there runs the full suite and pushes main to the scratch remote. It tells
#      no core of the push and says the core was not upgraded because it ran outside the runtime.
#      A gate that dies before it says how it ended (`land INTERRUPTED · died`) fails here by name.
#      The review is one real agent run (its lens) over a one-line change. Where the account refuses
#      it (a usage limit), the review step is PENDING and the outcome bb nido:review:loop would
#      record (the change puts no claim at stake) is recorded by hand so the landing is still shown.
#      With CORE=main the scratch core has main's landing queue, whose clock starts the upgrade a
#      landing owes and reads main for a push nobody answered for. It is given longer than both take,
#      and must then have asked for neither, hold nothing owed, still be the process and release it
#      was, and have moved neither the checkout its registry names nor HOST_NIDO.
#   C. No file of the live home changed during the run names the scratch run.
#
# Which core records the run's Jobs (r5-cutover N6). The real landing's Jobs are recorded by the
# live host core, which runs main's release (the commit the arc is built on), not the arc's code.
# Its nido checkout is the tree it runs from, as an installed core's is its release. The scratch core
# finds a `bb` that keeps, and refuses, every nido:land:upgrade and nido:core:upgrade asked of it:
# what an upgrade would restart is this host's services.
# CORE=main (the default on macOS, where the mothership's host core runs) starts the scratch core
# from an export of $MAIN, with main's own Enclosure drivers and reaper, exactly as the live host
# core runs: the arc's clients (land, land:check, review:loop and their Jobs, enclosed in-process
# by the harness's driver) are then shown to be recorded and left alone by main's core. CORE=tree
# (the default elsewhere: main's systemd driver would place units of the host's outside the
# nido-build- names) starts it from the tree under landing, with the harness's driver. What is NOT
# shown either way: the live core's own state (its other Jobs, its reaper's timing under load) —
# a scratch home starts empty. Read for the arc: it adds no core command a host client sends (the
# :runtime op is asked only by a process that reaches no runtime, i.e. inside it) and no JobType,
# and main's reaper reads only the Enclosures its own drivers list live and a Job's launcher pid,
# so a harness Enclosure id is never ended or misread by it.
#
# Env: SRC (tree to land; default this checkout), MAIN/STORE (the main commit it was built on and a
#      git store holding it; default the fork point of the tree and today's main, read from SRC's jj
#      repo, and the run says which commit it took), S (scratch dir; default
#      /tmp/nido-build-a/land), LIVE_HOME (default ~/.nido/homes/mothership; LIVE_HOME=none
#      reads no live home, and C is then PENDING), KEEP=1 keeps $S,
#      CORE (main|tree, above); REVIEW_STAND_IN=1 asks no agent: the
#      review's outcome is recorded by hand, and its step is PENDING.
# Exit: 0 when every check passed.
set -uf          # -f: no pathname expansion (the core's -Sdeps EDN holds brackets)
SRC=${SRC:-$(cd "$(dirname "$0")/../.." && pwd)}
S=${S:-/tmp/nido-build-a/land}
LIVE_HOME=${LIVE_HOME:-$HOME/.nido/homes/mothership}
pass=0 fail=0 pend=0
# a suite this script runs, kept whole, red or green, past the scratch it ran in: $LOGS
LOGS=${LOGS:-${TMPDIR:-/tmp}/nido-build-logs}
keep() { # <name> <file>
  mkdir -p "$LOGS" && cp "$2" "$LOGS/$1.log" && echo "  | the whole output: $LOGS/$1.log"; }
ok()  { pass=$((pass+1)); echo "PASS $*"; }
bad() { fail=$((fail+1)); echo "FAIL $*"; }
# <project>/<workstream> of the Job whose record live-home file $1 lies in, or nothing
job_ws() { echo "${1#"$LIVE_HOME"/launch/jobs/}" | sed -n 's|^\([A-Za-z0-9_.-]*\)%2F\(ws-[A-Za-z0-9-]*\)%2F[^/]*/.*|\1/\2|p'; }
step() { STEP="$*"; echo "== $*"; }
pending() { pend=$((pend+1)); echo "PENDING $*"; }

case "$S" in /tmp/nido-build-*) ;; *) echo "S must be under /tmp/nido-build-"; exit 2 ;; esac
rm -rf "$S"; mkdir -p "$S/machine" "$S/tmp"
S=$(cd "$S" && pwd -P)          # macOS: /tmp is /private/tmp, and cwd-derived paths are real
touch "$S/start"; started=$(date -u +%FT%TZ)
# the workstreams the live home holds as this run begins, <project>/<workstream> a line
(cd "$LIVE_HOME/projects" 2>/dev/null && ls -d */workstreams/ws-* 2>/dev/null | sed 's|/workstreams/|/|') > "$S/live-ws" || true
core_pid=
cleanup() {
  [ -n "$core_pid" ] && kill "$core_pid" 2>/dev/null && sleep 2 && kill -9 "$core_pid" 2>/dev/null
  [ "${KEEP:-}" = 1 ] || rm -rf "$S"
}
trap 'e=$?; [ -n "${DONE:-}" ] || { echo; echo "  FAIL  died (exit $e) at the step: ${STEP:-before the first}"; }; cleanup' EXIT

# ── the scratch remote, holding the main the tree was built on ───────────────────────────────
step "the scratch remote, holding the main the tree was built on"
# never today's main: main moves on while a tree is being made, and a newer main's core beside an
# older tree is a pair no landing ever is
if [ -n "${MAIN:-}" ]; then took="named by MAIN"
else
  MAIN=$(cd "$SRC" && jj --ignore-working-copy log -r 'fork_point(@ | main)' --no-graph -T 'commit_id ++ "\n"') \
    || { echo "no fork point of the tree and main in $SRC: name MAIN and STORE"; exit 2; }
  case "$MAIN" in ""|*[!0-9a-f]*) echo "the tree and main in $SRC have no one fork point ($MAIN): name MAIN"; exit 2 ;; esac
  took="the fork point of the tree and main, $(cd "$SRC" && jj --ignore-working-copy log -r "$MAIN..main" --no-graph -T '"x\n"' | grep -c x) commit(s) behind today's main"
fi
STORE=${STORE:-$(cd "$SRC" && jj --ignore-working-copy git root)} || { echo "no git store behind $SRC"; exit 2; }
MAIN=$(command git --git-dir="$STORE" rev-parse --verify -q "${MAIN}^{commit}") || { echo "$STORE holds no commit MAIN"; exit 2; }
echo "  main is $(command git --git-dir="$STORE" log -1 --format='%H · %s' "$MAIN")"
echo "  ($took)"
git init -q --bare -b main "$S/remote.git"
command git --git-dir="$STORE" push -q "$S/remote.git" "${MAIN}:refs/heads/main" \
  || { echo "could not seed the scratch remote"; exit 2; }

# ── a host checkout: a clone whose origin is the scratch remote, holding the tree as one commit ─
step "a host checkout: a clone whose origin is the scratch remote, holding the tree as one commit"
(cd "$S" && jj git clone "$S/remote.git" co >/dev/null 2>&1) || { echo "jj git clone failed"; exit 2; }
CO="$S/co"
(cd "$CO" && jj new main >/dev/null 2>&1) || exit 2
rsync -a --delete --exclude .jj --exclude .git --exclude .cpcache --exclude .nrepl-port "$SRC/" "$CO/"
(cd "$CO" && jj describe -m "verify-land-host: the tree under landing" >/dev/null 2>&1) || exit 2
case "$(cd "$CO" && jj git remote list | awk '$1=="origin"{print $2}')" in
  "$S/remote.git"|*"/${S#/}/remote.git") ok "the clone's origin is the scratch remote" ;;
  *) bad "the clone's origin is not the scratch remote"; exit 1 ;; esac

# ── a scratch nido home (no clutches.edn: a home not adopted), nido registered at the clone ──
step "a scratch nido home (no clutches.edn: a home not adopted), nido registered at the clone"
printf '{"nido" {:directory "%s" :landing :push-main :design {:select [(Band ?n)]}}}\n' "$CO" > "$S/machine/projects.edn"
export NIDO_MACHINE="$S/machine" NIDO_HOME="$S/machine" TMPDIR="$S/tmp"
unset NIDO_RUNTIME NIDO_CTL_SOCKET NIDO_SECRETS NIDO_CORE_LOCAL NIDO_CORE_WS NIDO_CORE_WORK NIDO_CORE_JOB \
      NIDO_CORE_UNIT NIDO_LANDING_JOB NIDO_HOST_ENCLOSURE_DRIVER DOCKER_HOST

# its core daemon. Started as a backgrounded subshell that execs clojure, which execs java: the
# pid recorded is the JVM's own, which the cleanup ends.
#  CORE=tree: from the clone's source, enclosing with the harness's driver.
#  CORE=main: from an export of $MAIN, with main's drivers, as the live host core runs main's release.
case "${CORE:-}" in main|tree) ;; "") [ "$(uname -s)" = Darwin ] && CORE=main || CORE=tree ;;
  *) echo "CORE must be main or tree"; exit 2 ;; esac
if [ "$CORE" = main ]; then
  CORE_DIR="$S/core-main"; mkdir -p "$CORE_DIR"
  command git --git-dir="$STORE" archive "$MAIN" | tar -x -C "$CORE_DIR" || { echo "could not export main"; exit 2; }
  CORE_ARGS='-M -m nido.core.release'
else
  CORE_DIR="$CO"
  CORE_ARGS='-Sdeps {:aliases{:h{:extra-paths["test"]}}} -J-Dnido.host.enclosure.driver=nido.test.enclosure-driver/host -M:h -m nido.core.release'
fi
(cd "$CORE_DIR" && exec clojure $CORE_ARGS setup) > "$S/core-setup.log" 2>&1 \
  || { cat "$S/core-setup.log"; echo "core setup failed"; exit 2; }
# the core's own bb: it keeps and refuses an upgrade, and is bb for everything else
# the executable that runs, as bb names it itself: bb on the PATH may be a version manager's shim, which
# looks bb up on the PATH again and would find the wrapper below
REAL_BB=$(bb -e '(println (.get (.command (.info (java.lang.ProcessHandle/current)))))') && [ -x "$REAL_BB" ] || { echo "no bb on the PATH"; exit 2; }
mkdir -p "$S/core-bin"; : > "$S/upgrades-asked"
cat > "$S/core-bin/bb" <<EOF
#!/bin/sh
for a in "\$@"; do case "\$a" in nido:land:upgrade|nido:core:upgrade)
  echo "\$*" >> "$S/upgrades-asked"; echo "verify-land-host: no upgrade runs from here"; exit 1 ;; esac; done
exec "$REAL_BB" "\$@"
EOF
chmod +x "$S/core-bin/bb"
(cd "$CORE_DIR" && PATH="$S/core-bin:$PATH" && export PATH && exec clojure $CORE_ARGS run "$CORE_DIR") > "$S/core.log" 2>&1 &
core_pid=$!
echo "  the scratch core runs from $CORE ($CORE_DIR)"
i=0; while [ $i -lt 120 ] && ! grep -q "serving" "$S/core.log"; do sleep 2; i=$((i+1)); done
grep -q "serving $S/machine/core/core.sock" "$S/core.log" && ok "a scratch core serves $S/machine (pid $core_pid)" \
  || { bad "the scratch core did not serve"; tail -20 "$S/core.log"; exit 1; }
core_release0=$(cat "$S/machine/core/release.edn" 2>/dev/null)

ident=$(cd "$CO" && bb -e "(require '[nido.core.client :as c]) (prn (c/core-identity))" 2>&1 | tail -1)
case "$ident" in *":daemon"*"$S/machine/core/core.sock"*) ok "the run's core is the scratch daemon ($ident)" ;;
                 *) bad "the run would reach another core: $ident"; exit 1 ;; esac

# ── A. the arc's land:check reads the fabric on the host ────────────────────────────────────
step "A. the arc's land:check reads the fabric on the host"
(cd "$CO" && bb nido:land:check) > "$S/check-arc.log" 2>&1; rc=$?
grep -E '^land:check' "$S/check-arc.log" | sed 's/^/  A | /'
echo "  A | exit $rc; $(grep -c '^  ' "$S/check-arc.log") claim line(s) listed"
grep -q "land:check ok · the code obeys nido's declared design" "$S/check-arc.log" \
  && ok "A: fukan's structure reading ran on the host: the code obeys nido's declared design" \
  || bad "A: no structure verdict"
# judged on what the check printed last, never on what is missing from its output: it cleared or
# refused what the change put at stake, and exited as that verdict does — 2 is a check that read nothing
v=$(grep -E '^land:check (ok · the fabric holds every claim|REFUSED · what this change put at stake is not clear)' "$S/check-arc.log" | tail -1)
case "$rc:$v" in "0:land:check ok"*|"1:land:check REFUSED"*) ok "A: the implementation reading of the fabric answered: $(printf %s "$v" | head -c 160)";;
  *) bad "A: no verdict of the fabric (exit $rc): $(grep '^land:check' "$S/check-arc.log" | tail -1)";; esac
j=$(grep -m1 "its Job did not run\|outside-runtime\|no Enclosure driver encloses" "$S/check-arc.log" || true)
case "$rc:$v" in *:"") bad "A: the check reached no verdict, so whether its Jobs ran is not known";;
  *) [ -z "$j" ] && ok "A: its verdict was reached with every Job of it run" || bad "A: a Job of the check did not run: $j";; esac

# ── B. a follow-on change landed end to end ─────────────────────────────────────────────────
step "B. a follow-on change landed end to end"
(cd "$CO" && jj bookmark set main -r @ >/dev/null 2>&1 && jj git push -b main >/dev/null 2>&1) \
  || { bad "B: could not move the scratch remote's main to the tree"; exit 1; }
BASE=$(command git --git-dir="$S/remote.git" rev-parse main)
(cd "$CO" && jj new >/dev/null 2>&1)
echo "verify-land-host: landed $(date -u +%FT%TZ)" > "$CO/dev/runtime/verify-land-host.landed"
(cd "$CO" && jj describe -m "verify-land-host: a follow-on change to land" >/dev/null 2>&1) || exit 2
# land:check refuses for want of a review, and names bb nido:review:loop as the way out
(cd "$CO" && bb nido:land:check) > "$S/check-pre.log" 2>&1; rc=$?
grep -E '^land:check' "$S/check-pre.log" | sed 's/^/  B | /'
[ "$rc" != 0 ] && grep -q "no review has seen the change as it is" "$S/check-pre.log" \
  && ok "B: before a review land:check refuses: no review has seen the change" \
  || bad "B: before a review land:check exited $rc without naming the missing review"
grep -q "Run bb nido:review:loop" "$S/check-pre.log" && ok "B: land:check names bb nido:review:loop as the way out" \
  || bad "B: land:check does not name bb nido:review:loop"

# the way out, run as named, from the same host checkout
if [ -n "${REVIEW_STAND_IN:-}" ]; then
  pending "B: bb nido:review:loop is not run (REVIEW_STAND_IN): it asks agents on the person's own account"
else
jobs_before=$(ls "$S/machine/launch/jobs" 2>/dev/null | wc -l | tr -d ' ')
since=$(date +%s)
(cd "$CO" && bb nido:review:loop) > "$S/review.log" 2>&1; rc=$?
sed 's/^/  B | review | /' "$S/review.log" | tail -15
jobs_after=$(ls "$S/machine/launch/jobs" 2>/dev/null | wc -l | tr -d ' ')
if grep -q "outside-runtime\|no Enclosure driver encloses" "$S/review.log"; then
  bad "B: bb nido:review:loop refused outside the runtime (exit $rc)"
elif [ "$rc" = 0 ]; then
  ok "B: bb nido:review:loop ran from the host checkout and exits 0 (change clear)"
  [ "$jobs_after" -gt "$jobs_before" ] \
    && ok "B: the review's Jobs ran under the harness's driver, recorded by the scratch core ($((jobs_after-jobs_before)) Job dir(s))" \
    || bad "B: the review recorded no Job in the scratch home"
elif why=$(cd "$CO" && bb --config "$CO/bb.edn" "$CO/dev/runtime/refused.clj" "$S/machine/projects/nido/fabric/review" "$since" 2>&1); then
  pending "B: an account refused every agent of the review that gave no answer ($(echo "$why" | tail -1)); its Jobs ran: $((jobs_after-jobs_before)) Job dir(s)"
  REVIEW_STAND_IN=1
else
  bad "B: bb nido:review:loop exited $rc: $(echo "$why" | tail -1 | cut -c1-400)"
fi
fi

if [ -n "${REVIEW_STAND_IN:-}" ]; then
(cd "$CO" && bb -e "
(require '[nido.review.implementation :as impl] '[nido.coordinator.record.fabric :as rf] '[babashka.fs :as fs]
         'nido.boot.jobs 'nido.boot.launcher 'nido.platform.launch)
;; a bare bb -e runs no task's :init: bind the launcher's ports as bb.edn's :init does, and
;; enclose with the harness's driver as bb nido:land does outside the runtime
(nido.boot.jobs/harness-outside-runtime!)
(nido.boot.launcher/bind!)
(let [chg (impl/change (str (fs/cwd)))
      f (fs/path (rf/project-fabric-dir \"nido\") \"review\" \"verify-land-host\" \"outcome.edn\")]
  (fs/create-dirs (fs/parent f))
  (spit (str f) (pr-str (merge (select-keys chg [:base :tip :files])
                               {:status :clean :gaps [] :raised [] :lens :answered
                                :at (System/currentTimeMillis) :run \"verify-land-host\"})))
  (println \"  B | stand-in review outcome recorded for change\" (subs (:tip chg) 0 12) \"files\" (vec (:files chg))))") \
  || bad "B: could not record the stand-in review outcome"
fi

(cd "$CO" && bb nido:land:check) > "$S/check.log" 2>&1; rc=$?
grep -E '^land:check' "$S/check.log" | sed 's/^/  B | /'
[ "$rc" = 0 ] && ok "B: bb nido:land:check exits 0 from the host checkout" || bad "B: bb nido:land:check exited $rc"
grep -q "REFUSED" "$S/check.log" && bad "B: land:check printed a REFUSED line" || ok "B: no REFUSED line in land:check"

# r6 decision 9: a landing driven by a nido that predates its runtime (the host's `nido land`, which
# runs ~/Code/nido's older landing and rebases ~/Code/nido after its push) is refused by this tree's
# land:check before it reads anything; this tree's own landing marks its check and is not
(cd "$CO" && NIDO_LANDING_JOB=1 bb nido:land:check) > "$S/check-pre.log" 2>&1; rc=$?
[ "$rc" = 1 ] && grep -q "a nido that predates its runtime is landing this tree" "$S/check-pre.log" \
  && ok "B: a landing that did not mark its check (a pre-runtime nido's) is refused at land:check" \
  || bad "B: an unmarked landing's check: exit $rc · $(head -2 "$S/check-pre.log")"
# main's landing now asks its check for a report, and prepares outside its landing Job, unmarked by it
(cd "$CO" && bb nido:land:check :cwd "$CO" :ws-cwd "$CO" :report "$S/check-pre.report") > "$S/check-pre.log" 2>&1; rc=$?
[ "$rc" = 1 ] && grep -q "a nido that predates its runtime is landing this tree" "$S/check-pre.log" \
  && ok "B: the check main's landing asks of a prepared change (for a report, unmarked) is refused too" \
  || bad "B: the check main's landing asks: exit $rc · $(head -2 "$S/check-pre.log")"
# …and this tree's landing leaves the host's nido checkout where it is (read only: --ignore-working-copy)
HOSTNIDO=${HOST_NIDO:-$HOME/Code/nido}
at() { (cd "$1" 2>/dev/null && jj --ignore-working-copy log -r @ --no-graph -T 'commit_id ++ " " ++ parents.map(|p| p.commit_id()).join(",")' 2>/dev/null); }
host_at() { at "$HOSTNIDO"; }
host0=$(host_at); host0_bb=$(cksum < "$HOSTNIDO/bb.edn" 2>/dev/null)
# the host repo's newest operation now: a move during the landing is then attributed by the operations
# after it — this run's landing works in its own clone ($S), so none of them can be its own
host_op0=$(cd "$HOSTNIDO" 2>/dev/null && jj --ignore-working-copy op log -n1 --no-graph -T 'id' 2>/dev/null)
host_ops_since() { (cd "$HOSTNIDO" 2>/dev/null && jj --ignore-working-copy op log --no-graph -T 'id ++ " " ++ description ++ " | " ++ tags ++ "\n"' 2>/dev/null | sed "/^$host_op0/,\$d"); }
host_unmoved() { # <when>
  if [ "$(host_at)" = "$host0" ] && [ "$(cksum < "$HOSTNIDO/bb.edn")" = "$host0_bb" ]; then
    ok "B: $HOSTNIDO is where it was $1: its working copy and parent, and its bb.edn, unchanged"; return; fi
  ops=$(host_ops_since); n=$(printf '%s\n' "$ops" | grep -c .)
  if [ -n "$host_op0" ] && [ "$n" -gt 0 ] && ! printf '%s\n' "$ops" | grep -qF -e "$S" -e "${S#/private}"; then
    pending "B: $HOSTNIDO moved $1, by $n operation(s) of the host's own, none of this run's (its landing works in its own clone under $S): $(printf '%s\n' "$ops" | cut -c1-140 | head -3 | tr '\n' ';')"
  else bad "B: $HOSTNIDO moved $1: $host0 -> $(host_at)"; fi; }
(cd "$CO" && bb nido:land) > "$S/land.log" 2>&1; rc=$?
keep land-host-land "$S/land.log"
grep -E '^land' "$S/land.log" | sed 's/^/  B | /'
[ "$rc" = 0 ] && ok "B: bb nido:land exits 0" || { bad "B: bb nido:land exited $rc: $(grep -E '^land (REFUSED|INTERRUPTED) ' "$S/land.log" | tail -1)"; tail -30 "$S/land.log"; }
# the landing's parts, each by the line only it prints: the review it found standing, the change it
# prepared, and its gate, which runs in a Job of its own and says it holds the slot before anything else
grep -q "^review first " "$S/land.log" && bad "B: the landing ran a review although one stands: $(grep -m1 '^review first ' "$S/land.log")" \
  || ok "B: the landing ran no second review"
grep -q "^land · running bb nido:land:check at " "$S/land.log" && ok "B: the landing prepared the change and read its check" \
  || bad "B: the landing read no check of a prepared change"
grep -q "^land · holding the test slot" "$S/land.log" && ok "B: the landing's gate ran in its Job and held the test slot" \
  || bad "B: the landing's gate never held the test slot: its Job did not get as far as saying so"
landed=$(sed -n 's/^land pushed · \([0-9a-f]*\).*/\1/p' "$S/land.log" | tail -1)
[ -n "$landed" ] && ok "B: land pushed $landed" || bad "B: land printed no 'land pushed' line"
grep -q "running bb nido:test at" "$S/land.log" && ok "B: the landing ran the full suite" \
  || bad "B: the landing did not run the full suite"
rmain=$(command git --git-dir="$S/remote.git" rev-parse main)
[ -n "$landed" ] && [ "$rmain" = "$landed" ] && ok "B: the scratch remote's main is the landed commit" \
  || bad "B: the scratch remote's main is $rmain, not '$landed'"
[ "$(command git --git-dir="$S/remote.git" rev-parse main~1)" = "$BASE" ] \
  && ok "B: main moved by fast-forward from $BASE" || bad "B: main did not fast-forward from $BASE"
grep -q "core not upgraded · this landing ran outside nido's runtime" "$S/land.log" \
  && ok "B: land said it upgraded nothing outside the runtime" || bad "B: land did not say it skipped the upgrade"
grep -q "FAILED" "$S/land.log" && bad "B: land printed FAILED" || ok "B: no FAILED line"
grep -q "~/Code/nido and the host's services were left as they are" "$S/land.log" \
  && grep -q "do not rebase ~/Code/nido or run core:upgrade on the host: the cutover's sitting has begun" "$S/land.log" \
  && ok "B: land says it left ~/Code/nido and the host's services, and why" || bad "B: land did not say it left ~/Code/nido alone"
if [ -n "$host0" ]; then
  host_unmoved "during the landing"
else
  pending "B: no jj checkout at $HOSTNIDO to read (HOST_NIDO names another)"
fi
grep -q "the core starts it\|the core did not keep how this ended" "$S/land.log" \
  && bad "B: land left an upgrade to a core, or told one how it ended: $(grep -m1 'the core starts it\|the core did not keep' "$S/land.log")" \
  || ok "B: land left no upgrade to a core and told none how it ended"
grep -q "^land ok · .*no workstream owns" "$S/land.log" && ok "B: a checkout no workstream owns lands unrecorded, saying so" \
  || bad "B: land did not say the landing went unrecorded"

# …and the core it ran beside, which has main's landing queue, pays nothing for it
if [ "$CORE" = main ] && [ -n "$landed" ]; then
  step "B. main's core, given the time its queue takes, pays no upgrade for the landing"
  co0=$(at "$CO"); co0_bb=$(cksum < "$CO/bb.edn")
  # main's own word for how long: two looks of its clock past the wait before it reads main for a push
  wait_s=$(cd "$CORE_DIR" && bb -e "(require '[nido.core.policy :as p]) (println (quot (+ (p/of [:landing :settle-after-ms]) (* 2 (p/of [:landing :upgrade-check-ms]))) 1000))" 2>/dev/null | tail -1)
  case "$wait_s" in ""|*[!0-9]*) bad "B: main's policy does not say how often its core looks for an owed upgrade"; wait_s=0 ;;
    *) echo "  waiting ${wait_s}s"; sleep "$wait_s" ;; esac
  kill -0 "$core_pid" 2>/dev/null && [ -n "$core_release0" ] && [ "$(cat "$S/machine/core/release.edn" 2>/dev/null)" = "$core_release0" ] \
    && ok "B: main's core is the process and the release it was ($core_release0)" \
    || bad "B: main's core is not what it was: $core_release0 -> $(cat "$S/machine/core/release.edn" 2>/dev/null)"
  # its own state, read by main's code: that it recorded the landing's Job shows the reading reaches it
  owed=$(cd "$CORE_DIR" && bb -e "
(require '[nido.core.client :as c] '[nido.core.landing :as l])
(let [a (c/states \"\") r (c/accounting 0 (+ 60000 (System/currentTimeMillis)))]
  (if (or (c/unavailable? a) (c/unavailable? r))
    (println \"unread\")
    (let [sts (:states a)]
      (println (if (some #(= :landing (:type %)) (:rows r)) \"landing-job\" \"no-landing-job\")
               (if (or (l/upgrade-owed sts) (some (comp seq :unpaid-landings) (vals sts))) \"owed\" \"nothing-owed\")
               (if (some (comp seq :hand-pushes) (vals sts)) \"unanswered\" \"no-push-unanswered\")))))" 2>&1 | tail -1)
  [ "$owed" = "landing-job nothing-owed no-push-unanswered" ] \
    && ok "B: main's core recorded the landing's Job and holds no owed upgrade and no unanswered push" \
    || bad "B: main's core's state after the landing: $owed"
  asked=$(cat "$S/upgrades-asked")
  runs=$(find "$S/machine/core/landing-upgrades" "$S/machine/core/landing-settles" -type f 2>/dev/null)
  [ -z "$asked" ] && [ -z "$runs" ] && ! grep -q "starting the upgrade onto\|reading main for" "$S/core.log" \
    && ok "B: main's core started no upgrade and read main for no push" \
    || bad "B: main's core started an upgrade or read main for a push: $asked $runs $(grep -m1 'starting the upgrade onto\|reading main for' "$S/core.log")"
  [ -n "$co0" ] && [ "$(at "$CO")" = "$co0" ] && [ "$(cksum < "$CO/bb.edn")" = "$co0_bb" ] \
    && ok "B: the checkout the core's registry names as nido's is where the landing left it" \
    || bad "B: the checkout the core's registry names moved after the landing: $co0 -> $(at "$CO")"
  [ -n "$host0" ] && host_unmoved "since before the landing until main's core had its time"
elif [ "$CORE" = main ]; then
  bad "B: nothing landed, so whether main's core pays for a landing is not known"
else
  echo "  B | the core ran the tree under landing (CORE=$CORE), so nothing is shown of main's landing queue"
fi

# ── C. the live home was not written ────────────────────────────────────────────────────────
step "C. the live home was not written"
if [ -d "$LIVE_HOME" ]; then
  # this run's scratch directory, under either spelling of macOS's /tmp (another process of the
  # host may write the live home meanwhile; only what names THIS run counts). metrology/ is left
  # out: the live clutch's collector reads every agent transcript on the machine (Spend's :agents
  # pass), so the review's lens conversation — run in the scratch clone — is measured there as any
  # agent the person runs is; nothing of the run wrote it.
  # A file it finds is named. One is set aside, and said so: a Job record of a workstream the live
  # home held before this run began and the scratch home does not — its agent's own output, which
  # may quote a listing of the machine's processes, this run's among them. Any other is a failure.
  # -H: a home that is a link is followed, where find alone would look at the link and at nothing in it
  [ -n "$(find -H "$LIVE_HOME" -type f 2>/dev/null | head -1)" ] || bad "C: no file of $LIVE_HOME could be read, so nothing was looked at"
  find -H "$LIVE_HOME" -newer "$S/start" -type f -size -20M -not -path "$LIVE_HOME/metrology/*" -print0 2>/dev/null \
    | xargs -0 grep -l -e "$S" -e "${S#/private}" > "$S/named" 2>/dev/null || true
  n=0
  while IFS= read -r f; do
    w=$(job_ws "$f")
    if [ -n "$w" ] && grep -qxF "$w" "$S/live-ws" && [ ! -e "$S/machine/projects/${w%%/*}/workstreams/${w#*/}" ]; then
      echo "  C | set aside: $f — a Job's record of ${w}, a workstream of the live home from before this run"
    else n=$((n+1)); echo "  C | names this run: $f"; fi
  done < "$S/named"
  [ "$n" = 0 ] && ok "C: no file of $LIVE_HOME changed during the run names the scratch run but what is set aside above" \
    || bad "C: $n file(s) of $LIVE_HOME changed during the run name it"
else
  pending "C: not looked: LIVE_HOME ($LIVE_HOME) is no directory here. Files of the live home changed since $started that name $S or ${S#/private} are still to be looked for"
fi

DONE=1; echo "verify-land-host: $pass passed, $fail failed, $pend pending"
[ "$fail" = 0 ]
