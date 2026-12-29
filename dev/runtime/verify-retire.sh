#!/bin/sh
# the run's first line names the tree it runs on (dev/runtime/tree-id.sh; TREE_ROOT, else SRC, else this script's checkout, else $PWD)
_tr=${TREE_ROOT:-${SRC:-$(cd "$(dirname "$0")/../.." 2>/dev/null && pwd)}}; [ -f "$_tr/dev/runtime/tree-id.sh" ] || _tr=$PWD
if [ -f "$_tr/dev/runtime/tree-id.sh" ]; then . "$_tr/dev/runtime/tree-id.sh"; tree_line "$_tr"; else echo "tree unknown (no dev/runtime/tree-id.sh under $_tr)"; fi
# `bb nido:runtime:retire-host` rehearsed against a STAND-IN clutch, never the live services: a
# scratch machine directory registering clutch nido-build-c-retire, three throwaway services the
# host supervises under that clutch's names (LaunchAgents dev.nido.<c>.<role> on macOS, systemd
# --user units nido-<c>-<role>.service on Linux) — `sleep`s, the dashboard one listening on the
# clutch's port — a host Attempt that ends on its own writing its exit, a session's REPL and a front that
# do not, and a test cluster's postmaster that ignores SIGTERM. Checks:
# the services are out of the supervisor's hands and stay out (not restarted, not loaded again),
# the verb waits for the Attempt and names its exit, ends the REPL, the front and (by SIGINT) the
# postmaster with :stop-sessions, and finds the port free — and it does not complete while an agent
# of the person's (a stand-in `claude`) works in one of the clutch's checkouts, naming it, nor once
# that agent is quit refuses for one working elsewhere. An earlier retire's retired-host.edn, seeded
# before the refused retire and again before an INCOMPLETE one, is gone after each (r9 decision 6):
# the services ran again since, and only this retire's own success may vouch for them.
#   sh dev/runtime/verify-retire.sh
set -eu
cd "$(dirname "$0")/../.."
{
C=${C:-nido-build-c-retire}
PORT=${PORT:-18871}
T=$(mktemp -d)
M=$T/machine; H=$M/homes/$C
pass=0; fail=0
ok()  { pass=$((pass+1)); echo "  PASS  $*"; }
bad() { fail=$((fail+1)); echo "  FAIL  $*"; }
mac=; [ "$(uname)" = Darwin ] && mac=1
LA=$HOME/Library/LaunchAgents
units() { for r in core intake dashboard; do if [ -n "$mac" ]; then echo dev.nido.$C.$r; else echo nido-$C-$r.service; fi; done; }
PIDS=""
cleanup() {
  for u in $(units); do
    if [ -n "$mac" ]; then launchctl bootout gui/$(id -u)/$u >/dev/null 2>&1 || true; rm -f "$LA/$u.plist" "$LA/retired-nido/$u.plist"
    else systemctl --user disable --now $u >/dev/null 2>&1 || true; rm -f "$HOME/.config/systemd/user/$u"; fi
  done
  [ -z "$mac" ] && systemctl --user daemon-reload || true
  [ -n "$mac" ] && rmdir "$LA/retired-nido" 2>/dev/null || true
  for p in $PIDS; do kill $p 2>/dev/null || true; done
  rm -rf "$T"
}
trap 'e=$?; [ -n "${DONE:-}" ] || { echo; echo "  FAIL  died (exit $e) at the step: ${STEP:-before the first}"; }; cleanup' EXIT

step() { STEP="$*"; echo "== $*"; }
step "stand-in clutch $C in $M"
mkdir -p $H/launch/jobs/j1/attempt-1 $H/state
echo "{:mothership \"x\" :clutches [{:name \"$C\" :band [$PORT $((PORT+9))]}]}" > $M/clutches.edn
for r in core intake dashboard; do
  if [ $r = dashboard ]; then cmd="python3 -m http.server $PORT --bind 127.0.0.1"; else cmd="sleep 100000"; fi
  if [ -n "$mac" ]; then
    u=dev.nido.$C.$r
    args=$(for a in $cmd; do printf '<string>%s</string>' "$a"; done)
    cat > "$LA/$u.plist" <<EOF
<?xml version="1.0" encoding="UTF-8"?>
<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
<plist version="1.0"><dict><key>Label</key><string>$u</string>
<key>ProgramArguments</key><array>$(for a in /usr/bin/env $cmd; do printf '<string>%s</string>' "$a"; done)</array>
<key>KeepAlive</key><true/><key>RunAtLoad</key><true/></dict></plist>
EOF
    launchctl bootstrap gui/$(id -u) "$LA/$u.plist"
  else
    u=nido-$C-$r.service
    mkdir -p $HOME/.config/systemd/user
    printf '[Service]\nExecStart=/usr/bin/env %s\nRestart=always\n[Install]\nWantedBy=default.target\n' "$cmd" > $HOME/.config/systemd/user/$u
    systemctl --user daemon-reload; systemctl --user enable --now $u >/dev/null 2>&1
  fi
done
i=0; until curl -s -o /dev/null http://127.0.0.1:$PORT/; do i=$((i+1)); [ $i -gt 30 ] && break; sleep 1; done
curl -s -o /dev/null http://127.0.0.1:$PORT/ && ok "the stand-in services run, the dashboard on $PORT" || bad "stand-in dashboard not up"
# a host Attempt that ends in 20s — the core's turn: its agent, a stand-in `claude` working in the
# clutch's checkout, descends from the Attempt's recorded pid — and a session REPL that would run on;
# each started by a shell that exits at once, so neither is this script's child (left a zombie);
# the Attempt writes its exit as it ends, as the host's wrapper does
mkdir -p $T/code/p $T/elsewhere
sh -c "(bash -c 'cd $T/code/p && exec -a claude sleep 20'; echo 0 > $H/launch/jobs/j1/attempt-1/exit) >/dev/null 2>&1 & echo \$! > $H/launch/jobs/j1/attempt-1/pid"; a=$(cat $H/launch/jobs/j1/attempt-1/pid); PIDS="$PIDS $a"
sleep 1; ta=$(ps -axo pid=,ppid= | awk -v a=$a '$2 == a { print $1; exit }'); PIDS="$PIDS $ta"
ps -o args= -p "$ta" | grep -q '^claude' && ok "the core's turn runs a stand-in claude (pid $ta) under its Attempt (pid $a)" || bad "the turn's agent: '$(ps -o args= -p "$ta" 2>&1)'"
mkdir -p $T/w/s1 $H/state/p--s2 $H/state/p--s3 $H/test-pg/p/pg-data
sh -c "cd $T/w/s1 && { sleep 100000 >/dev/null 2>&1 & echo \$! > $T/s.pid; }"; s=$(cat $T/s.pid); PIDS="$PIDS $s"
# a pid the host has since given to a process of the person's: recorded a day ago for another session,
# in the registry the first session's entry is written in now
sh -c "cd $T/elsewhere && { sleep 100000 >/dev/null 2>&1 & echo \$! > $T/o.pid; }"; o=$(cat $T/o.pid); PIDS="$PIDS $o"
# and one nothing tells of, but a pid file: it may be the clutch's, or not
sh -c "cd $T/elsewhere && { sleep 100000 >/dev/null 2>&1 & echo \$! > $H/state/p--s3/repl-front.pid; }"; q=$(cat $H/state/p--s3/repl-front.pid); PIDS="$PIDS $q"
sleep 1
echo "{\"$T/w/s1\" {:project-name \"p\" :session-name \"s1\" :instance-id \"p--s1\" :repl-pid $s :project-dir \"$T/w/s1\" :created-at \"$(date -u +%Y-%m-%dT%H:%M:%SZ)\"}
       \"$T/w/s0\" {:project-name \"p\" :session-name \"s0\" :instance-id \"p--s0\" :repl-pid $o :project-dir \"$T/w/s0\" :created-at \"2026-01-01T00:00:00Z\"}}" > $H/state/sessions.edn
# a session's front, recorded only in its state directory (the devbox's sessions record no :repl-pid)
sh -c "cd $H/state/p--s2 && { sleep 100000 >/dev/null 2>&1 & echo \$! > $H/state/p--s2/repl-front.pid; }"; f=$(cat $H/state/p--s2/repl-front.pid); PIDS="$PIDS $f"
# the wrapper the host ran that front under: a session's service Job, an Attempt that never ends on
# its own — ended with its session, never waited for
SV=$H/launch/jobs/session%3Ap%2Fp--s2%2Frepl-front-1/attempt-1; mkdir -p $SV
sh -c "cd $H/state/p--s2 && { sleep 100000 >/dev/null 2>&1 & echo \$! > $SV/pid; }"; w=$(cat $SV/pid); PIDS="$PIDS $w"
# a test cluster's postmaster: like Postgres, SIGTERM (smart shutdown) does not end it while clients
# stay; SIGINT (fast shutdown) does
# (python, since a shell's background job starts with SIGINT ignored, which no trap undoes)
sh -c "cd $H/test-pg/p/pg-data; python3 -c 'import signal,time,sys; signal.signal(signal.SIGTERM, signal.SIG_IGN); signal.signal(signal.SIGINT, lambda *a: sys.exit(0)); time.sleep(100000)' >/dev/null 2>&1 & echo \$! > $H/test-pg/p/pg-data/postmaster.pid"; pm=$(cat $H/test-pg/p/pg-data/postmaster.pid); PIDS="$PIDS $pm"
# the person's agents: a stand-in `claude` working in the clutch's project, another elsewhere
echo "{\"p\" {:directory \"$T/code/p\"}}" > $H/projects.edn
bash -c "cd $T/code/p && exec -a claude sleep 100000" >/dev/null 2>&1 & ag=$!; PIDS="$PIDS $ag"
bash -c "cd $T/elsewhere && exec -a claude sleep 100000" >/dev/null 2>&1 & ag2=$!; PIDS="$PIDS $ag2"
sleep 1; ps -o args= -p $ag | grep -q '^claude' && ok "a stand-in agent runs as claude (pid $ag) in the clutch's checkout" || bad "the stand-in agent: $(ps -o args= -p $ag)"
sleep 1

stale() { echo '{:at "2026-01-01T00:00:00Z" :host "an earlier retire"}' > $H/retired-host.edn; }
stale

step "dry run changes nothing"
bb --config bb.edn nido:runtime:retire-host :clutch $C :machine $M :dry-run true > $T/dry 2>&1 || true
sed 's/^/  | /' $T/dry
grep -q "retire-host ok · nothing changed" $T/dry && ok "the dry run ran to its end" || bad "the dry run did not run to its end"
if [ -n "$mac" ]; then launchctl print gui/$(id -u)/dev.nido.$C.core >/dev/null 2>&1 && ok "dry run left the services loaded" || bad "dry run unloaded a service"
else systemctl --user is-active nido-$C-core.service >/dev/null && ok "dry run left the services running" || bad "dry run stopped a service"; fi

grep -q "an earlier retire" $H/retired-host.edn 2>/dev/null && ok "dry run left the earlier retire's record" || bad "dry run removed or changed retired-host.edn"

step "the preflight names the person's agent, and the core's turn apart"
bb --config bb.edn nido:runtime:preflight :clutch $C :machine $M :code "{\"p\" \"$T/code/p\" \"fukan\" \"$T/code/p\"}" > $T/pre 2>&1 || true
sed 's/^/  | /' $T/pre | grep -v launcher | tail -12
grep -q "AGENT RUNS · pid $ag in" $T/pre && ok "the preflight names the person's agent (pid $ag)" || bad "the preflight did not name the person's agent"
grep -q "the core's turn · pid $ta " $T/pre && ok "it names the core's turn apart, not for the person to end (pid $ta)" || bad "the core's turn not named as the core's"
grep -q "AGENT RUNS · pid $ta " $T/pre && bad "the core's turn named as the person's agent" || ok "the core's turn is not named as the person's"
grep -q "the home .*less its history" $T/pre && ! grep -q "^ *? *the home" $T/pre && ok "the home was measured: $(grep 'the home ' $T/pre | tr -s ' ' | head -c 80)" || bad "the home was not measured"

step "retire, while an agent of the person's works in the clutch's checkout"
t0=$(date +%s)
if bb --config bb.edn nido:runtime:retire-host :clutch $C :machine $M :wait 60 :stop-sessions true > $T/out 2>&1; then e=0; else e=$?; fi
sed 's/^/  | /' $T/out
[ $e = 1 ] && grep -q "AGENT RUNS · pid $ag in" $T/out && ok "it does not complete while the agent in $T/code/p runs, and names it (pid $ag)" || bad "the agent in the clutch's checkout did not hold the retire (exit $e)"
grep -q "pid $ag2 " $T/out && bad "an agent working elsewhere ($T/elsewhere) was named" || ok "an agent working elsewhere is not the clutch's"
grep -q "pid $ta " $T/out && bad "the core's turn held the retire" || ok "the core's turn did not hold the retire"
[ -e $H/retired-host.edn ] && bad "a retired-host.edn after a refused retire: $(cat $H/retired-host.edn)" || ok "the refused retire left no retired-host.edn, the earlier one's removed"
grep -q "REFUSED · nothing was touched" $T/out && ok "refused before it touched anything" || bad "not refused up front"
# decision 9: nothing touched — every service still supervised, every session process still running
touched=""
for u in $(units); do
  if [ -n "$mac" ]; then launchctl print gui/$(id -u)/$u >/dev/null 2>&1 || touched="$touched $u"
  else systemctl --user is-active $u >/dev/null 2>&1 || touched="$touched $u"; fi
done
for p in $s $f $w $pm $o $q; do kill -0 $p 2>/dev/null || touched="$touched pid$p"; done
[ -z "$touched" ] && ok "the services are still supervised and the sessions' REPL, front, wrapper and postmaster still run" || bad "the refused retire touched:$touched"
kill $ag; sleep 1
step "retire, the agent quit, the sessions' processes not to be ended: INCOMPLETE"
stale
if bb --config bb.edn nido:runtime:retire-host :clutch $C :machine $M :wait 60 > $T/out1 2>&1; then e=0; else e=$?; fi
sed 's/^/  | /' $T/out1
cat $T/out1 >> $T/out
[ $e = 1 ] && grep -q "INCOMPLETE" $T/out1 && ok "INCOMPLETE while the sessions' processes run (exit 1)" || bad "without :stop-sessions it exited $e"
[ -e $H/retired-host.edn ] && bad "a retired-host.edn after an INCOMPLETE retire: $(cat $H/retired-host.edn)" || ok "the INCOMPLETE retire left no retired-host.edn, the earlier one's removed"
step "retire with :stop-sessions: a process nothing shows to be the recorded one is named, never ended"
if bb --config bb.edn nido:runtime:retire-host :clutch $C :machine $M :wait 60 :stop-sessions true > $T/outq 2>&1; then e=0; else e=$?; fi
sed 's/^/  | /' $T/outq
cat $T/outq >> $T/out
[ $e = 1 ] && grep -q "IN DOUBT, not ended · pid $q " $T/outq && ok "INCOMPLETE, the one in doubt named with what it is (pid $q)" || bad "the one in doubt (exit $e): $(grep "$q" $T/outq)"
kill -0 $q 2>/dev/null && ok "and it still runs" || bad "the process in doubt was ended"
[ -e $H/retired-host.edn ] && bad "a retired-host.edn while one is in doubt" || ok "nothing recorded meanwhile"
step "retire again, the person's word that it is not the clutch's: :leave [$q]"
if bb --config bb.edn nido:runtime:retire-host :clutch $C :machine $M :wait 60 :stop-sessions true :leave "[$q]" > $T/out2 2>&1; then e=0; else e=$?; fi
sed 's/^/  | /' $T/out2
cat $T/out2 >> $T/out
[ $e = 0 ] && [ -e $H/retired-host.edn ] && ! grep -q "an earlier retire" $H/retired-host.edn && ok "it recorded its own retired-host.edn" || bad "no retired-host.edn of its own after the retire"
[ $e = 0 ] && ok "retire-host ok in $(( $(date +%s) - t0 ))s" || bad "retire-host exited $e"
[ $(( $(date +%s) - t0 )) -ge 10 ] && grep -q "waiting for 1 host Attempt" $T/out && ok "it waited for the host Attempt" || bad "it did not wait for the Attempt"
kill -0 $s 2>/dev/null && bad "the session's REPL still runs" || ok "the session's REPL was ended by its recorded pid"
kill -0 $f 2>/dev/null && bad "the session's front still runs" || ok "the session's front (state/p--s2/repl-front.pid) was ended by its recorded pid"
kill -0 $w 2>/dev/null && bad "the session service's wrapper still runs" || ok "the session service's wrapper (launch/jobs/session%3A…) was ended, not waited for"
grep -q "waiting for 2 host" $T/out && bad "it waited for a session's service as for an Attempt" || true
kill -0 $pm 2>/dev/null && bad "the test cluster's postmaster still runs" || ok "the test cluster's postmaster was ended by SIGINT (it ignores SIGTERM)"
grep -q "ended · launch/jobs/j1/attempt-1 · exit 0" $T/out && ok "the Attempt it waited for is named with the exit it wrote, carried for import" || bad "the ended Attempt's exit not named"
kill -0 $o 2>/dev/null && ok "a process that only reuses a recorded pid was not ended" || bad "a process of the person's was ended by a reused pid"
kill -0 $q 2>/dev/null && ok "nor the one left by the person's word" || bad "the process left was ended"
grep -q ":left " $H/retired-host.edn 2>/dev/null && ok "which the record keeps" || bad "retired-host.edn does not name what was left"
grep -q "pid $o " $T/out && bad "the reused pid was named as the clutch's" || ok "nor was it named"
grep -q "p--s1\|/w/s1" $H/state/sessions.edn && ok "the registry is kept for the export" || bad "registry changed"
sleep 3
for u in $(units); do
  if [ -n "$mac" ]; then
    launchctl print gui/$(id -u)/$u >/dev/null 2>&1 && bad "$u still loaded" || ok "$u booted out, not restarted"
    [ ! -e "$LA/$u.plist" ] && [ -e "$LA/retired-nido/$u.plist" ] && ok "$u's plist moved out of LaunchAgents (no login loads it)" || bad "$u's plist still in LaunchAgents"
  else
    systemctl --user is-active $u >/dev/null 2>&1 && bad "$u still active" || ok "$u stopped"
    systemctl --user is-enabled $u >/dev/null 2>&1 && bad "$u still enabled" || ok "$u disabled (no login starts it)"
  fi
done
curl -s -o /dev/null http://127.0.0.1:$PORT/ && bad "port $PORT still answers" || ok "port $PORT is free for the runtime"
if [ -n "$mac" ]; then
  # a service loaded still, its plist moved by the retire above: what a boot out that failed leaves.
  # A second retire asks launchctl, never the file (round 11, cutover nit 2)
  step "a second retire finds a service its supervisor still holds"
  u=dev.nido.$C.core
  launchctl bootstrap gui/$(id -u) "$LA/retired-nido/$u.plist"
  launchctl print gui/$(id -u)/$u >/dev/null 2>&1 && ok "$u is loaded again, with no plist in LaunchAgents" || bad "$u could not be loaded from its kept plist"
  if bb --config bb.edn nido:runtime:retire-host :clutch $C :machine $M :wait 5 :leave "[$q]" > $T/out3 2>&1; then e=0; else e=$?; fi
  sed 's/^/  | /' $T/out3
  grep -q "$u: booted-out" $T/out3 && [ $e = 0 ] && ok "it is booted out, not called absent" || bad "the second retire (exit $e): $(grep "$u" $T/out3)"
  launchctl print gui/$(id -u)/$u >/dev/null 2>&1 && bad "$u is still loaded" || ok "and is gone from launchctl"
fi
echo
DONE=1; echo "verify-retire: $pass passed, $fail failed"
[ $fail = 0 ]
exit
}
