# Sourced by verify-sessions.sh: the Claude account an agent's turn runs under, with two made-up accounts
# and a stand-in for claude, in the scratch clutch alone and before any credential of a person's is
# brought into it. Uses that script's ok, bad, step, nido, in_cli and forget_account, and presence.sh's core_serves.
#
# The stand-in is baked into the session image of a project of its own, acct, so nido's release, its id
# and its real claude stay as they are: a turn works in its session's worktree, and so runs in its image.
# Its turns are a :run? trigger's, which have no conductor: a conductor's turn works in no session.
acct() { docker exec -i -w /opt/nido/src $P-cli bb --config /opt/nido/src/bb.edn /nido/code/.acct/look.clj "$@" 2>&1 | grep -v "nido launcher"; }
acct_add() { docker exec -i -w /opt/nido/src $P-cli bb --config /opt/nido/src/bb.edn /nido/code/.acct/look.clj add "$1" >/dev/null 2>&1; } # <account>, its token on stdin
acct_run() { acct runs | sed -n "s/^run $1 //p" | tail -1; } # <limit|token>: how the core holds that run's turn
# the turn of <limit|token> until the core holds what <pattern> names, within <seconds>: its line in $A
acct_until() {
  _e=$(( $(date +%s) + $3 ))
  while :; do A=$(acct_run "$1"); case "$A" in $2) return 0;; esac; [ "$(date +%s)" -ge $_e ] && return 1; sleep 3; done; }
hash16() { printf %s "$1" | (shasum -a 256 2>/dev/null || sha256sum) | cut -c1-16; }
file_within() { # <path on the code volume> <seconds>
  _e=$(( $(date +%s) + $2 )); until in_cli "test -f $1" 2>/dev/null; do [ "$(date +%s)" -ge $_e ] && return 1; sleep 2; done; }
# both accounts forgotten and the project gone, whatever came before: what follows holds none of it.
# ACCT_LEFT says one may still be there, and then the run ends before a person's token is read
ACCT_LEFT=
acct_clear() {
  ACCT_LEFT=1
  in_cli 'touch /nido/code/.acct/go' 2>/dev/null
  for _a in made-up-1 made-up-2; do forget_account $_a > $T/acct-rm-$_a.out 2>&1; done
  nido session:destroy :project acct k1 > $T/acct-x.out 2>&1 && ok "acct/k1 destroyed" || bad "destroy acct/k1: $(grep -v launcher $T/acct-x.out | tail -4)"
  _i=0; while [ -n "$(docker ps -aq --filter name=^/$P-acct-)" ]; do _i=$((_i+1)); [ $_i -gt 40 ] && break; sleep 3; done
  [ -z "$(docker ps -aq --filter name=^/$P-acct-)" ] && ok "its turns' sessions went with their runs" || bad "session containers of acct left: $(docker ps -a --filter name=^/$P-acct- --format '{{.Names}} {{.Status}}' | tr '\n' ' ')"
  _l=$(acct listing); _k=$(in_cli 'nido-keep list' 2>&1) || _k="unreadable $_k"
  case "$_l|$_k" in "|unreadable"*) bad "the clutch's secrets could not be listed: $_k";; "|"*claude-token*) bad "a made-up account's token is left: $_k";; "|"*) ACCT_LEFT=; ok "both made-up accounts and their tokens are gone from the clutch";; *) bad "accounts left: $_l";; esac
  nido project:remove acct > $T/acct-p.out 2>&1 || bad "project:remove acct: $(grep -v launcher $T/acct-p.out | tail -3)"
  in_cli 'rm -rf $NIDO_HOME/projects/acct /nido/code/acct /nido/code/acct-origin.git /nido/code/acct-worktrees /nido/code/.acct'
}

turn_account_steps() {
step "an agent's turn names its Claude account: MADE-UP accounts and a stand-in for claude, in this scratch clutch alone"
echo "  | no credential of a person's is in this clutch yet: the GitHub token comes in a later step, once these accounts are gone"
_k=$(in_cli 'nido-keep list' 2>&1) || _k="unreadable: $_k"
case "$_k" in unreadable*|*nido-github*|*claude-token*) bad "the clutch already holds a credential, or does not say: no made-up account is added ($_k)"; return;; esac
ok "the clutch holds no GitHub token and no Claude account"
in_cli 'set -e; g="git -c user.name=nido -c user.email=nido@localhost"
  git init -q --bare -b main /nido/code/acct-origin.git
  mkdir -p /nido/code/.acct /nido/code/acct $NIDO_HOME/projects/acct && cd /nido/code/acct && git init -q -b main
  echo "a project whose claude is a stand-in" > README && $g add README && $g commit -qm init
  git remote add origin /nido/code/acct-origin.git && git push -q origin main && git fetch -q origin
  echo "{:image {:dockerfile \"session.Dockerfile\"} :services []}" > $NIDO_HOME/projects/acct/session.edn' || bad "the project acct was not made"
in_cli '{ printf "%s\n" "ARG BASE" "FROM \${BASE}"; echo "RUN echo $(base64 -w0) | base64 -d > /usr/local/bin/claude && chmod 0755 /usr/local/bin/claude"; } > $NIDO_HOME/projects/acct/session.Dockerfile' <<'STANDIN'
#!/bin/sh
# Stands in for claude: calls nobody, and says which account and which token (by its hash) it was handed.
[ "${1:-}" = --version ] && { echo "stand-in"; exit 0; }
for say in "$@"; do :; done  # the prompt comes last
words="the stand-in under ${NIDO_CLAUDE_ACCOUNT:-none}, token $(printf %s "${CLAUDE_CODE_OAUTH_TOKEN:-}" | sha256sum | cut -c1-16)"
echo '{"type":"system","subtype":"init","session_id":"stand-in"}'
case "$say" in
  *stand-in:answer*) echo '{"type":"result","subtype":"success","is_error":false,"num_turns":1,"result":"answered: '"$words"'"}'; exit 0;;
  *stand-in:limit*)  echo '{"type":"rate_limit_event","rate_limit_info":{"status":"rejected","resetsAt":'$(( $(date +%s) + 3600 ))',"rateLimitType":"five_hour"}}'
                     echo '{"type":"result","subtype":"success","is_error":true,"num_turns":1,"result":"limit: '"$words"'"}'; exit 1;;
  *stand-in:token*)  touch /nido/code/.acct/waiting; i=0
                     until [ -f /nido/code/.acct/go ]; do i=$((i+1)); [ $i -gt 600 ] && break; sleep 1; done
                     echo '{"type":"result","subtype":"success","is_error":true,"num_turns":1,"api_error_status":401,"api_error_type":"authentication_error","result":"refused: '"$words"'"}'; exit 1;;
esac
echo '{"type":"result","subtype":"success","is_error":true,"num_turns":1,"result":"the stand-in was asked nothing it knows"}'; exit 1
STANDIN
in_cli 'cat > $NIDO_HOME/projects/acct/triggers.edn' <<'EDN'
{:triggers
 [{:name :stand-in-turn :source {:type :manual} :skill :stand-in :run? true :session-profile :full
   :payload "stand-in:{{event/say}}" :session-name-prefix "turn-" :limits {:budget "15m"}}
  {:name :stand-in-call :source {:type :manual} :limits {:budget "15m"}
   :command ["bb" "--config" "/opt/nido/src/bb.edn" "/nido/code/.acct/call.clj"]}]}
EDN
# what a landing step does where it asks an agent: a command Job, in no session, opens the call. Its claude
# is named by the path the stand-in alone has, so in any other image the call fails and asks nobody
in_cli 'cat > /nido/code/.acct/call.clj' <<'CLJ'
(require '[nido.coordinator.agent :as agent])
((requiring-resolve 'nido.boot.launcher/bind!))
(let [dir "/nido/code/.acct/"
      r (agent/launch! {:agent :claude :bin "/usr/local/bin/claude" :cwd "/nido/code/acct-worktrees/k1"
                        :first-message "stand-in:answer" :tools :none :budget "5m"
                        :out-file (str dir "call.log") :fresh-log? true})]
  (spit (str dir "call.tmp") (str "own=" (or (System/getenv "NIDO_CLAUDE_ACCOUNT") "none")
                                  "/" (if (System/getenv "CLAUDE_CODE_OAUTH_TOKEN") "a-token" "no-token")
                                  " " (pr-str r)))
  (.renameTo (java.io.File. (str dir "call.tmp")) (java.io.File. (str dir "call.out"))))
CLJ
in_cli 'cat > /nido/code/.acct/look.clj' <<'CLJ'
;; runs: a line per turn of acct's runs, as the core holds it; listing: a line per account the clutch lists;
;; add <account>: keep that account, its token on stdin; held: how often what the core holds of acct names a
;; token on stdin, one to a line
(require '[nido.core.client :as c] '[nido.platform.claude-accounts :as a] '[clojure.string :as str])
((requiring-resolve 'nido.boot.launcher/bind!))  ; add asks nido-keep, a bounded call
(defn states [] (let [r (c/states (c/unit-of-work-key "acct" ""))]
                  (or (:states r) (do (println "unanswered" (pr-str r)) (System/exit 1)))))
(let [[what account] *command-line-args*]
  (case what
    "add"     (when-not (:added (a/add! account (slurp *in*))) (System/exit 1))
    "listing" (doseq [{:keys [account in-use? spent]} (a/listing (System/currentTimeMillis))]
                (println (str account " in-use=" (boolean in-use?) " spent=" (if spent (str (if (:until spent) "until-a-time" "until-added-again") ", " (:why spent)) "no"))))
    "held"    (let [held (pr-str (states))]
                (println (str "runs=" (count (states)) " tokens-named="
                              (reduce + (map #(count (re-seq (re-pattern (java.util.regex.Pattern/quote %)) held))
                                             (remove str/blank? (str/split-lines (slurp *in*))))))))
    "runs"    (doseq [[_ st] (states)
                      :let [say (get-in st [:unit-of-work :payload :say])
                            t   (first (remove :owner (vals (:jobs st))))
                            after (get-in t [:detail :after])]
                      :when (and say t)]
                (println (str "run " say " " (name (:status t)) " attempts=" (count (get-in t [:machine :attempts]))
                              " account=" (or (get-in t [:launch :executor-state :account]) "none")
                              " after=" (if after (str (:account after) "/" (if (:until after) "until-a-time" "until-added-again")) "none")
                              " said=" (or (get-in t [:detail :message]) (get-in t [:detail :summary]) (get-in t [:detail :reason])))))))
CLJ
nido project:add acct /nido/code/acct > $T/acct-add.out 2>&1 || bad "project:add acct: $(grep -v launcher $T/acct-add.out | tail -3)"
nido session:up :project acct k1 :wait true > $T/acct-up.out 2>&1 && ok "acct/k1 is up on the stand-in's image" || bad "up acct/k1: $(grep -v launcher $T/acct-up.out | tail -5)"
_w=$(docker exec $P-acct-k1 sh -c 'command -v claude; claude --version' 2>&1 | tr '\n' ' ')
# no turn is started where the real claude would answer it
if [ "$_w" != "/usr/local/bin/claude stand-in " ]; then bad "claude in acct's session image is not the stand-in: $_w; no turn is started"; acct_clear; return; fi
ok "claude in acct's session image is the stand-in; the release keeps its own"
T1="made-up-$(od -An -N16 -tx1 /dev/urandom | tr -d ' \n')"; T2="made-up-$(od -An -N16 -tx1 /dev/urandom | tr -d ' \n')"
(umask 077; printf '%s\n%s\n' "$T1" "$T2" > $T/made-up-tokens)
if printf %s "$T1" | acct_add made-up-1 && printf %s "$T2" | acct_add made-up-2; then :; else bad "the made-up accounts were not stored"; fi
_l=$(acct listing | tr '\n' ';')
[ "$_l" = "made-up-1 in-use=true spent=no;made-up-2 in-use=false spent=no;" ] && ok "two made-up accounts, made-up-1 in use" || { bad "the accounts: $_l"; acct_clear; return; }

step "an agent call a command Job opens, as a landing step's does: the call names the account, the Job is handed none"
nido trigger:fire :project acct stand-in-call > $T/acct-f0.out 2>&1
if file_within /nido/code/.acct/call.out 180; then _r=$(in_cli 'cat /nido/code/.acct/call.out')
  case "$_r" in "own=none/no-token "*) ok "the command Job was handed no account and no token";; *) bad "the command Job: $(echo "$_r" | cut -c1-200)";; esac
  case "$_r" in *":answer :succeeded"*"answered: the stand-in under made-up-1, token $(hash16 "$T1")"*|*"answered: the stand-in under made-up-1, token $(hash16 "$T1")"*":answer :succeeded"*) ok "its call ran under made-up-1, that account's token in its container, and answered";; *) bad "its call: $(echo "$_r" | cut -c1-500)";; esac
else bad "the call ended in nothing within 180s: $(grep -v launcher $T/acct-f0.out | tail -2)"; fi
case "$(acct listing | head -1)" in "made-up-1 in-use=true spent=no") ok "an account that answered is not spent";; *) bad "after an answer: $(acct listing | tr '\n' ';')";; esac

step "a turn an account's usage limit refuses: the outcome names the account, and the account is spent"
nido trigger:fire :project acct stand-in-turn :say limit > $T/acct-f1.out 2>&1
acct_until limit "failed *" 240 || bad "the turn did not end within 240s: ${A:-the core holds none}"
case "$A" in *"said=limit: the stand-in under made-up-1, token $(hash16 "$T1")") ok "made-up-1's token was in the turn's container";; *) bad "the turn: $A";; esac
case "$A" in "failed attempts=1 account=made-up-1 "*) ok "the Attempt's record names made-up-1";; *) bad "the Attempt's record: $A";; esac
case "$A" in *" after=made-up-1/until-a-time "*) ok "the outcome says made-up-1 refused it, and until when";; *) bad "the outcome: $A";; esac
# marked once the outcome is committed, so a moment after it is read
_i=0; until _l=$(acct listing | tr '\n' ';'); case "$_l" in "made-up-1 in-use=false spent=until-a-time, usage limit"*";made-up-2 in-use=true spent=no;") true;; *) false;; esac; do _i=$((_i+1)); [ $_i -gt 10 ] && break; sleep 2; done
case "$_l" in "made-up-1 in-use=false spent=until-a-time, usage limit"*";made-up-2 in-use=true spent=no;") ok "made-up-1 is spent until its limit resets, and made-up-2 is in use";; *) bad "the accounts after the refusal: $_l";; esac

step "the next turn runs under the second account, over a core restart; the refusal after it still marks the account"
nido trigger:fire :project acct stand-in-turn :say token > $T/acct-f2.out 2>&1
if file_within /nido/code/.acct/waiting 240; then
  A=$(acct_run token); case "$A" in "running attempts=1 account=made-up-2 "*) ok "the next turn runs, its Attempt's record naming made-up-2";; *) bad "the next turn: $A";; esac
  # read off the runtime, not off what the stand-in says: the turn's container and its session's
  _j=$(docker ps --filter label=nido.clutch=$C --filter label=nido.enclosure --format '{{.Names}}' | while IFS= read -r _x; do
    docker inspect -f '{{.Config.WorkingDir}} {{.Image}}' "$_x"; done | grep '^/nido/code/acct-worktrees/' | head -1)
  _s=$(docker ps --filter label=nido.clutch=$C --filter label=nido.role=session --format '{{.Names}}' | while IFS= read -r _x; do
    docker inspect -f '{{.Config.WorkingDir}} {{.Image}}' "$_x"; done | grep "^${_j%% *} " | head -1)
  _r=$(docker inspect -f '{{.Image}}' $P-core)
  [ -n "$_j" ] && [ "$_j" = "$_s" ] && [ "${_j##* }" != "$_r" ] && ok "it runs in its session's own image, by content id, not in the release's" || bad "the turn's worktree and image: '$_j', its session's: '$_s', the release's: $_r"
  _ids=$(docker ps -aq --filter label=nido.clutch=$C)
  _n=$(docker inspect -f '{{json .Path}} {{json .Args}} {{json .Config.Labels}}' $_ids 2>/dev/null > $T/acct-argv; grep -cF -f $T/made-up-tokens $T/acct-argv)
  [ -s $T/acct-argv ] && [ "$_n" = 0 ] && ok "while it runs no container of the clutch has a token in its argv or labels" || bad "tokens in $_n containers' argv or labels, of $(wc -l < $T/acct-argv | tr -d ' ') read"
  _s0=$(docker inspect -f '{{.State.StartedAt}}' $P-core); docker restart -t 10 $P-core >/dev/null
  core_serves && [ "$(docker inspect -f '{{.State.StartedAt}}' $P-core)" != "$_s0" ] && ok "the core was restarted under the turn, and serves" || bad "the core does not serve after its restart"
  A=$(acct_run token); case "$A" in "running attempts=1 account=made-up-2 "*) ok "the new core holds the same Attempt, still under made-up-2";; *) bad "after the restart: $A";; esac
  in_cli 'touch /nido/code/.acct/go'
  acct_until token "failed *" 120 || bad "the turn did not end within 120s of the refusal: $A"
  case "$A" in "failed attempts=1 account=made-up-2 after=made-up-2/until-added-again said=refused: the stand-in under made-up-2, token $(hash16 "$T2")") ok "the refusal is on the outcome with made-up-2, whose token the container had";; *) bad "the outcome after the restart: $A";; esac
  _i=0; until case "$(acct listing | tail -1)" in "made-up-2 in-use=false spent=until-added-again, "*) true;; *) false;; esac; do _i=$((_i+1)); [ $_i -gt 10 ] && break; sleep 2; done
  case "$(acct listing | tail -1)" in "made-up-2 in-use=false spent=until-added-again, "*) ok "and made-up-2 is spent until a person adds it again";; *) bad "the accounts: $(acct listing | tr '\n' ';')";; esac
else bad "the next turn did not start within 240s: $(acct_run token)"; fi

step "no made-up token is in what the core holds, in the clutch's files or in its log; then both accounts go"
_h=$(acct held < $T/made-up-tokens); case "$_h" in "runs=3 tokens-named=0") ok "the core's record of the three runs names neither token";; *) bad "the core's record: $_h";; esac
# one file is planted, so that finding nothing else says something. It takes the tokens on stdin
_f=$(docker exec -i $P-cli sh -c 'cat > /tmp/made-up; cp /tmp/made-up /nido/code/.acct/planted; grep -rlF -D skip -f /tmp/made-up "$NIDO_HOME" /nido/code /nido/user 2>/tmp/not-read; grep -v "No such file or directory" /tmp/not-read | sed "s/^/not read: /"; rm -f /tmp/made-up /tmp/not-read /nido/code/.acct/planted' < $T/made-up-tokens)
echo "$_f" | grep '^not read: ' | head -5 | sed 's/^/  | /'  # said, not judged: a file this user cannot read
_f=$(echo "$_f" | grep -v '^not read: ')
[ "$_f" = /nido/code/.acct/planted ] && ok "of the files of the home, the code and the agents' own, only the one planted holds a token" || bad "files that hold a made-up token (planted: /nido/code/.acct/planted): $(echo "$_f" | head -8 | tr '\n' ' ')"
_u=; for _c in core intake dashboard; do docker logs $P-$_c 2>&1 || _u="$_u $_c"; done > $T/acct-log
_n=$(grep -cF -f $T/made-up-tokens $T/acct-log)
[ -s $T/acct-log ] && [ -z "$_u" ] && [ "$_n" = 0 ] && ok "nor does the log of the core, intake or the dashboard" || bad "$_n log lines hold a made-up token, of $(wc -l < $T/acct-log | tr -d ' ') read${_u:+; not read:$_u}"
acct_clear
rm -f $T/made-up-tokens $T/acct-argv $T/acct-log; T1=; T2=
}
