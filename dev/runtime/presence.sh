# Sourced by verify-sessions.sh: which sessions are up, as the core records it in its log
# (:session-presence, one fact per change), looked at from outside while containers are killed,
# stopped, and the core is replaced. Uses that script's ok, bad, step, nido, in_cli and work_in.
# The last fact the core committed of a session, read from its log, "<up|down|none> <why> <at, epoch ms>":
# the time moves with every fact, so the same answer twice says that nothing was committed between. The
# Session itself forgets a session that left it, within seconds of its stop.
fact_of() { # <runtime> <session>: the fact, as the log's row
  echo "select row from murmur_change where rel = 'session-presence' and op = 'assert' and row like '%:ws \"session:demo/$1\"%' and row like '%:name \"$2\",%' order by pos desc, idx desc limit 1;" \
    | in_cli 'sqlite3 -readonly "$NIDO_HOME/core/murmur.db"' 2>&1 | tail -1; }
held() { # <runtime> <session>
  _f=$(fact_of "$1" "$2")
  case "$_f" in "") echo "none";; *":op :came-up"*|*":op :went-down"*) printf '%s\n' "$_f" | sed 's/^{:at \([0-9]*\),.*:op :\([a-z-]*\),.*:why \(:[a-z-]*\).*/\2 \3 \1/; s/^came-up/up/; s/^went-down/down/';; *) echo "unread: $_f";; esac; }
held_until() { # <runtime> <session> <what it begins with> <seconds>: the last answer in $H
  _e=$(( $(date +%s) + $4 )); while :; do H=$(held "$1" "$2"); case "$H" in "$3"*) return 0;; esac; [ "$(date +%s)" -ge $_e ] && return 1; sleep 2; done; }
since_of() { # <runtime> <session>: the registration the last fact of it is of
  fact_of "$1" "$2" | sed -n 's/.*:since "\([^"]*\)".*/\1/p'; }
last_beat() { in_cli "bb --config /opt/nido/src/bb.edn -e '(require (quote [nido.platform.heartbeat :as h])) (println (get (h/beats (System/getenv \"NIDO_HOME\") [[\"demo\" \"$1\"]]) [\"demo\" \"$1\"]))'" 2>&1 | grep -v launcher | tail -1; }
# the sessions the board, the TUI and the pane show as up
shown() { in_cli "bb --config /opt/nido/src/bb.edn -e '(require (quote nido.boot.launcher)) (nido.boot.launcher/bind!) (println (vec (sort ((requiring-resolve (quote nido.coordinator.work/live-session-names)) :demo))))'" 2>&1 | grep -v launcher | tail -1; }
core_said() { docker logs --since "$1" "$P-core" 2>&1 | grep -c "$2"; } # <since> <text>
core_serves() { _i=0; until status | grep -q "serving:  yes"; do _i=$((_i+1)); [ $_i -gt 60 ] && return 1; sleep 3; done; }
chats_of() { rt_says "$1" | sed -n 's/.* chats=\([0-9]*\) .*/\1/p'; }

presence_steps() {
step "a session whose container is killed goes down in the log by its silence alone, and comes up again"
K3=rt-up; for s in ka kb; do nido session:up :project demo $s :runtime-key $K3 :wait true > $T/$s.out 2>&1 || bad "up $s: $(grep -v launcher $T/$s.out | tail -5)"; done
UP=$(rt_of ka); held_until $UP ka "up " 10 && held_until $UP kb "up " 10 && ok "ka and kb are up in the log as their session:up returns ($H)" || bad "after their ups: ka $(held $UP ka), kb $(held $UP kb)"
work_in ka; work_in kb; sleep 5; c0=$(chats_of $UP); kb0=$(held $UP kb)
docker kill $P-demo-ka >/dev/null; b=$(last_beat ka)
if held_until $UP ka "down :silence" 90; then at=${H##* }; took=$(( (at - b) / 1000 ))
  [ $took -ge 60 ] && [ $took -le 70 ] && ok "ka went down by :silence ${took}s after its last heartbeat" || bad "ka went down ${took}s after its last heartbeat, not 60 to 70"
else bad "90s after its container was killed ka is: $H"; fi
s=$(shown); case "$s" in *'"ka"'*|*' ka'*|*'[ka'*) bad "what is shown still holds ka up: $s";; *kb*) ok "what is shown holds kb up and not ka";; *) bad "what is shown: $s";; esac
[ "$(down_at $UP)" = none ] && ok "no down of the Session was committed" || bad "a down of $UP was committed: $(rt_says $UP)"
[ -n "$c0" ] && [ "$(chats_of $UP)" = "$c0" ] && ok "and its $c0 chats are not ended" || bad "the Session held $c0 chats and holds $(chats_of $UP)"
works kb && [ "$(held $UP kb)" = "$kb0" ] && ok "kb and the chat in it are as they were" || bad "kb was $kb0 and is $(held $UP kb)"
nido session:up :project demo ka :runtime-key $K3 :wait true > $T/ka2.out 2>&1; H=$(held $UP ka)
# by the bring-up's own word, or by its heartbeat where the core heard that first
case "$H" in "up :brought-up "*|"up :beat "*) ok "ka is up in the log as its session:up returns";; *) bad "after the up ka is: $H; $(grep -v launcher $T/ka2.out | tail -4)";; esac

step "one of two sessions stopped on purpose is down at once, the other stays up; the last takes the Session down"
nido session:down :project demo ka > $T/ka3.out 2>&1; H=$(held $UP ka)
case "$H" in "down :stopped "*) ok "ka is down by :stopped as its session:down returns";; *) bad "after its down ka is: $H";; esac
works_on kb 90 && [ "$(held $UP kb)" = "$kb0" ] && [ "$(down_at $UP)" = none ] && ok "90s later kb and its chat go on, with no fact of kb and no down of the Session" || bad "kb was $kb0 and is $(held $UP kb); $(rt_says $UP)"
H=$(held $UP ka); case "$H" in "down :stopped "*) ok "and ka did not come up again by a late heartbeat";; *) bad "ka is $H";; esac
nido session:down :project demo kb > $T/kb3.out 2>&1
case "$(held $UP kb)|$(down_at $UP)" in *"|none"|*"|") bad "kb was the last, and no down of the Session is committed: $(rt_says $UP)";; "down "*) ok "kb's down, the last, is committed with the Session's";; *) bad "kb: $(held $UP kb)";; esac

step "a session brought up while intake is away is up in the log as its session:up returns, and intake back changes nothing"
docker stop -t 20 $P-intake >/dev/null
nido session:up :project demo ka :runtime-key $K3 :wait true > $T/ka4.out 2>&1 || bad "up ka without intake: $(grep -v launcher $T/ka4.out | tail -4)"
a0=$(held $UP ka); case "$a0" in "up :brought-up "*) ok "with intake away ka is up in the log as its session:up returns";; *) bad "with intake away ka is: $a0";; esac
docker start $P-intake >/dev/null; sleep 90
held_until $UP ka "up " 10 && [ "$H" = "$a0" ] && ok "90s after intake was started no other fact of ka was committed" || bad "ka was $a0 and is $H"

step "heartbeats the core cannot read take nobody down"
nido session:up :project demo kb :runtime-key $K3 :wait true > $T/kb4.out 2>&1; held_until $UP kb "up " 60 || bad "up kb: $H"
a0=$(held $UP ka); b0=$(held $UP kb); since=$(date -u +%FT%TZ)
case "$a0|$b0" in "up "*"|up "*) ;; *) bad "ka and kb are not both up before it: $a0, $b0";; esac
in_cli 'chmod 000 "$NIDO_HOME/state"'
if docker exec $P-core sh -c 'ls "$NIDO_HOME/state"' >/dev/null 2>&1; then bad "the core still reads the state directory: nothing is shown here"; fi
sleep 90; in_cli 'chmod 755 "$NIDO_HOME/state"'; sleep 15
[ "$(core_said "$since" 'heartbeats cannot be read')" = 1 ] && ok "the core said once in 90s that they cannot be read" || bad "it said so $(core_said "$since" 'heartbeats cannot be read') times"
[ "$(core_said "$since" 'heartbeats are read again')" = 1 ] && ok "and once that they are read again" || bad "read again: said $(core_said "$since" 'heartbeats are read again') times"
sleep 75; [ "$(held $UP ka)|$(held $UP kb)" = "$a0|$b0" ] && ok "and no fact of ka or kb was committed, then or in the 90s after" || bad "ka $a0 is $(held $UP ka); kb $b0 is $(held $UP kb)"

step "one session's heartbeat that cannot be read leaves that session as it is, and the other judged"
a0=$(held $UP ka); b0=$(held $UP kb); since=$(date -u +%FT%TZ)
kbd=$(in_cli "bb --config /opt/nido/src/bb.edn -e '(require (quote [nido.platform.core :as c])) (println (str \"dir:\" (c/keyed-id \"demo\" \"kb\")))'" 2>&1 | sed -n 's/^dir://p' | tail -1)
case "$a0|$b0" in "up "*"|up "*) ;; *) bad "ka and kb are not both up before it: $a0, $b0";; esac
if [ -z "$kbd" ] || ! in_cli "test -f \"\$NIDO_HOME/state/$kbd/alive\""; then bad "kb's heartbeat was not found: '$kbd'"; else
  in_cli "chmod 000 \"\$NIDO_HOME/state/$kbd\""
  if docker exec $P-core sh -c "ls \"\$NIDO_HOME/state/$kbd\"" >/dev/null 2>&1; then bad "the core still reads kb's state directory: nothing is shown here"; fi
  sleep 10; docker kill $P-demo-ka >/dev/null
  held_until $UP ka "down :silence" 90 && ok "ka, killed meanwhile, goes down by its silence" || bad "90s after its container was killed ka is: $H"
  sleep 15; [ "$(held $UP kb)" = "$b0" ] && ok "kb, unread for longer than a silence takes, has no new fact" || bad "kb was $b0 and is $(held $UP kb)"
  in_cli "chmod 755 \"\$NIDO_HOME/state/$kbd\""; sleep 90
  [ "$(core_said "$since" 'no heartbeat can be read of .*"kb"')" = 1 ] && [ "$(core_said "$since" 'no heartbeat can be read of .*"ka"')" = 0 ] && ok "the core said once that kb's cannot be read, and nothing of ka's" || bad "said of kb $(core_said "$since" 'no heartbeat can be read of .*"kb"') times, of ka $(core_said "$since" 'no heartbeat can be read of .*"ka"')"
  [ "$(core_said "$since" 'heartbeats are read again')" = 1 ] && ok "and once that they are read again" || bad "read again: said $(core_said "$since" 'heartbeats are read again') times"
  [ "$(held $UP kb)" = "$b0" ] && [ "$(running $P-demo-kb)" = true ] && ok "90s after it can be read again kb is up as before, with no new fact" || bad "kb was $b0 and is $(held $UP kb), its container running: $(running $P-demo-kb)"
fi
nido session:up :project demo ka :runtime-key $K3 :wait true > $T/ka9.out 2>&1; held_until $UP ka "up " 30 && ok "ka is up again" || bad "up ka: $H; $(grep -v launcher $T/ka9.out | tail -4)"

step "what the core holds of the sessions is put right by intake within a minute, with nothing restarted"
# behind intake's back: ka leaves its Session though it is registered, and one no registry names joins it
a0=$(since_of $UP ka); b0=$(held $UP kb); d0=$(down_at $UP); i0=$(docker inspect -f '{{.State.StartedAt}}' $P-intake)
members() { in_cli "bb --config /opt/nido/src/bb.edn -e '(require (quote [nido.core.client :as c])) (println (str \"members:\" (pr-str (sort (keys (get-in (c/state (c/session-key \"demo\" \"$UP\")) [:state :members]))))))'" 2>&1 | sed -n 's/^members://p' | tail -1; }
in_cli "bb --config /opt/nido/src/bb.edn -e '(require (quote [nido.core.client :as c])) (let [k (c/session-key \"demo\" \"$UP\")] (doseq [m [{:command :record-session-member-left :name \"ka\" :registered-at \"$a0\"} {:command :record-session-member :name \"kghost\" :member {:worktree \"/nowhere/kghost\" :lite? false :registered-at \"$a0\"}}]] (println (str \"sent:\" (get-in (c/command! k (str \"verify/\" (random-uuid)) m) [:refused :reason] :taken)))))'" > $T/behind.out 2>&1
t0=$(date +%s); m=$(members)
[ -n "$a0" ] && [ "$(grep -c '^sent::taken' $T/behind.out)" = 2 ] && echo "  | behind intake's back the core held: $m; ka: $(held $UP ka)" || bad "the core was not changed behind intake's back: $(grep -v launcher $T/behind.out | tail -3)"
# a minute between two reads, a pass every 3s, and what asking costs here
while m=$(members); [ "$m" != '("ka" "kb")' ] && [ $(( $(date +%s) - t0 )) -lt 90 ]; do sleep 2; done; took=$(( $(date +%s) - t0 ))
[ "$m" = '("ka" "kb")' ] && [ $took -le 75 ] && ok "ka is a member again and the one no registry names is gone, after ${took}s" || bad "after ${took}s the core holds: $m"
held_until $UP ka "up :beat" 20 && ok "and ka, heard, is up in the log" || bad "ka is: $H"
[ "$(held $UP kb)|$(down_at $UP)" = "$b0|$d0" ] && [ "$(docker inspect -f '{{.State.StartedAt}}' $P-intake)" = "$i0" ] && ok "with no new fact of kb, no down of the Session, and intake the same process" || bad "kb was $b0 and is $(held $UP kb); $(rt_says $UP); intake started $i0, now $(docker inspect -f '{{.State.StartedAt}}' $P-intake)"

step "a session that runs no service, stopped on purpose, stays down"
in_cli 'echo "{:profiles {:full {:services :all :worktree {:strategy :git-worktree}} :lite {:services [] :worktree {:strategy :git-worktree}}}}" > $NIDO_HOME/projects/demo/session-profiles.edn'
nido session:up :project demo kl :session-profile :lite :wait true > $T/kl.out 2>&1; LRT=$(rt_of kl)
if held_until $LRT kl "up " 60; then
  nido session:down :project demo kl > $T/kl2.out 2>&1; held_until $LRT kl "down :stopped" 10 || bad "after its down kl is: $H"
  l0=$(held $LRT kl); sleep 200; H=$(held $LRT kl); case "$H" in "$l0") ok "kl is down still, 200s later";; *) bad "kl was $l0 and is $H";; esac
else bad "kl never came up in the log: $H; $(grep -v launcher $T/kl.out | tail -4)"; fi
nido session:destroy :project demo kl > $T/kl3.out 2>&1 || bad "destroy kl: $(grep -v launcher $T/kl3.out | tail -3)"

step "a stop's request that lands late changes nothing about a session brought up since"
nido session:down :project demo ka > $T/ka5.out 2>&1; old=$(since_of $UP ka)
nido session:up :project demo ka :runtime-key $K3 :wait true > $T/ka6.out 2>&1; held_until $UP ka "up " 30; a0=$H; b0=$(held $UP kb); work_in kb; c0=$(chats_of $UP); d0=$(down_at $UP)   # the down kb's stop committed above stays on record
# the request itself, as the older registration's stop sends it
in_cli "bb --config /opt/nido/src/bb.edn -e '(require (quote [nido.core.client :as c])) (let [k (c/session-key \"demo\" \"$UP\")] (doseq [m [{:command :record-session-stopped :name \"ka\" :registered-at \"$old\" :looked-at \"$old\"} {:command :commit-session-down :stopped {:name \"ka\" :registered-at \"$old\" :looked-at \"$old\"}}]] (println (str \"late:\" (get-in (c/command! k (str \"verify/\" (random-uuid)) m) [:refused :reason])))))'" > $T/late.out 2>&1
[ -n "$old" ] && [ "$(grep -c '^late::newer-registration' $T/late.out)" = 2 ] && ok "both forms of the stop of ka's registration of $old are refused: a newer one is up" || { bad "the late requests of the registration '$old'"; grep -v launcher $T/late.out | tail -4 | sed 's/^/  | /'; }
[ "$(held $UP ka)|$(held $UP kb)|$(down_at $UP)" = "$a0|$b0|$d0" ] && ok "and no fact of ka, kb or the Session was committed" || bad "ka $a0 is $(held $UP ka); kb $b0 is $(held $UP kb); $(rt_says $UP)"
# and a whole stop, made while the core stands still
pid=$(docker exec $P-core sh -c 'sed -n "s/.*:pid \([0-9]*\).*/\1/p" "$NIDO_HOME/core/release.edn"')
if [ -z "$pid" ] || ! docker exec $P-core kill -STOP "$pid"; then bad "the core's recorded process could not be held still"; else
  t0=$(date +%s); in_cli "timeout 300 bb --config /opt/nido/src/bb.edn nido:session:down :project demo ka" > $T/ka7.out 2>&1; r=$?
  docker exec $P-core kill -CONT "$pid"; took=$(( $(date +%s) - t0 ))
  [ $r = 124 ] && bad "the stop had not given up after 300s of a core that stands still" || echo "  | the stop ended after ${took}s, exit $r: $(grep -v launcher $T/ka7.out | grep -v '^$' | tail -1 | cut -c1-200)"
  nido session:up :project demo ka :runtime-key $K3 :wait true > $T/ka8.out 2>&1 || bad "up ka once the core went on: $(grep -v launcher $T/ka8.out | tail -4)"
  held_until $UP ka "up " 30; a0=$H; case "$a0" in "up "*) ok "ka is up in the log once brought up again";; *) bad "after its up ka is: $a0";; esac
  works_on kb 90 && ok "90s later the chat in kb goes on" || bad "the chat in kb is gone"
  [ "$(running $P-demo-ka)/$(running $P-demo-kb)" = true/true ] && ok "both containers run" || bad "ka's container: $(running $P-demo-ka), kb's: $(running $P-demo-kb)"
  [ "$(held $UP ka)|$(held $UP kb)|$(down_at $UP)|$(chats_of $UP)" = "$a0|$b0|$d0|$c0" ] && ok "with no new fact of ka, kb or the Session, and its $c0 chats held" || bad "ka $a0 is $(held $UP ka); kb $b0 is $(held $UP kb); chats $c0; $(rt_says $UP)"
fi

step "a core that stops and starts takes nobody down"
a0=$(held $UP ka); b0=$(held $UP kb)
case "$a0|$b0" in "up "*"|up "*) ;; *) bad "ka and kb are not both up before it: $a0, $b0";; esac
docker stop -t 30 $P-core >/dev/null; sleep 75; docker start $P-core >/dev/null
core_serves && ok "the core serves again after 75s away" || bad "the core does not serve: $(status | tail -3)"
sleep 90; [ "$(held $UP ka)|$(held $UP kb)" = "$a0|$b0" ] && ok "90s later no fact of ka or kb was committed" || bad "ka $a0 is $(held $UP ka); kb $b0 is $(held $UP kb)"
}

# around the core upgrade verify-sessions.sh makes: ka and kb stay up through it
presence_before_upgrade() { PA=$(held $UP ka); PB=$(held $UP kb); }
presence_after_upgrade() {
  sleep 90; case "$PA|$PB" in "up "*"|up "*) ;; *) bad "ka and kb were not both up before the upgrade: $PA, $PB"; return;; esac
  [ "$(held $UP ka)|$(held $UP kb)" = "$PA|$PB" ] && ok "the upgrade took no session down: 90s later no fact of ka or kb was committed" || bad "ka $PA is $(held $UP ka); kb $PB is $(held $UP kb)"; }
presence_done() { for s in ka kb; do nido session:destroy :project demo $s > $T/x-$s.out 2>&1 && ok "$s destroyed" || bad "destroy $s: $(grep -v launcher $T/x-$s.out | tail -3)"; done; }
