# Read by verify-review.sh. An agent that only reads, the real codex and the real claude, each in a Job's
# container by the argv nido's own code makes, against a stand-in model on a network with no way out: no
# login, no account. Uses its reader's ok, bad, T, KEPT and UIDGID.
#   agents_in_jobs <image id> <prefix>    names a clutch, a network and volumes of its own by <prefix>
#   agents_gone <prefix>                  removes them
IN_A_JOB=dev/runtime/review/in-a-job
agent_argv() { img=$1; shift; docker run --rm --network none -w /opt/nido/src "$img" bb --config /opt/nido/src/bb.edn /opt/nido/src/$IN_A_JOB/argv.clj "$@"; }
agents_gone() {
  ids=$(docker ps -aq --filter "label=nido.clutch=$1"; docker ps -aq --filter "name=^/$1-model$"); [ -z "$ids" ] || docker rm -f $ids >/dev/null 2>&1 || true
  # a Job that writes mounts its clutch's signer, whose volume the start of the control makes
  for v in machine code cache claude signer; do docker volume rm -f "$1-$v" "nido-$1-$v" >/dev/null 2>&1 || true; done
  docker network rm "$1-net" >/dev/null 2>&1 || true; }
# one call: what the model was told goes to $T/agent-<mode>.model, what the Job kept to $T/agent-<mode>.kept
agent_call() { mode=$1 img=$2 p=$3 id=nido-ctr-$(od -An -N8 -tx1 /dev/urandom | tr -d ' \n'); out=$T/agent-$mode; ended=
  agents_gone $p
  vols="-v $p-machine:/nido/machine -v $p-code:/nido/code -v $p-cache:/nido/cache -v $p-claude:/cl"
  docker network create --internal $p-net >/dev/null && docker create --name $p-model --network $p-net --entrypoint python3 $img -u /s/model.py >/dev/null \
    && docker cp $IN_A_JOB $p-model:/s >/dev/null 2>&1 && docker start $p-model >/dev/null \
    && agent_argv $img $mode $p $id $UIDGID $img > $out.json 2> $out.err \
    && docker run --rm -i -u 0 --network none $vols --entrypoint python3 $img -c "$(cat $IN_A_JOB/fill.py)" $UIDGID $p-model < $out.json 2>> $out.err \
    && python3 -I $IN_A_JOB/start.py $out.json >/dev/null 2>> $out.err || { bad "$mode was not started: $(tail -2 $out.err | cut -c1-300)"; return 1; }
  i=0; while [ $i -lt 90 ]; do i=$((i+1)); [ "$(docker inspect -f '{{.State.Status}}' $id 2>/dev/null)" = exited ] && { ended=1; break; }; sleep 1; done
  docker logs $p-model > $out.model 2>&1; docker logs $id > $out.log 2>&1
  docker run --rm --network none $vols --entrypoint sh $img -c 'cd /nido/machine/homes/c/launch/jobs/mine%2F1/attempt-1; echo "exit $(cat exit)"; echo "log $(wc -c < err)"
    echo "out $(tr "\n" " " < out | tail -c 3000)"; echo "answer $(cat /nido/machine/homes/c/review/j.log.answer 2>/dev/null)"' > $out.kept 2>&1
  cp $out.model "$KEPT/agent-$mode.model"; cp $out.kept "$KEPT/agent-$mode.kept"
  [ -n "$ended" ] || { bad "$mode did not end within 90s"; return 1; }; }
said() { grep '^RESULT ' "$T/agent-$1.model" | sed 's/\\n/\
/g'; }
agents_in_jobs() { img=$1 p=$2
  if agent_call codex $img $p; then
    said codex > $T/said
    grep -q "exited with code 0" $T/said && grep -q "the worktree is read" $T/said && ok "codex runs a command in a Job that only reads, and it reads the worktree" || bad "codex's command: $(tail -3 $T/said | cut -c1-300)"
    for x in "writes the worktree" "writes beside the log" "writes another Attempt" "writes the cache" "sees a core socket" "reaches a signer" "holds a credential"; do
      grep -qx "$x: no" $T/said || bad "codex's command, asked whether it $x: $(grep "^$x" $T/said || echo 'not said')"; done
    [ "$(grep -c ': no$' $T/said)" = 7 ] && ok "it writes no worktree, record, Attempt or cache, and meets no core, signer or credential"
    grep -q "^NoNewPrivs:.*1" $T/said && ok "and can gain no privilege" || bad "what it can gain: $(grep NoNewPrivs $T/said || echo 'not said')"
    grep -qx 'answer {"verdict":"stands"}' $T/agent-codex.kept && grep -qx "exit 0" $T/agent-codex.kept && ! grep -qx "log 0" $T/agent-codex.kept && grep -q '^out .*verdict' $T/agent-codex.kept \
      && ok "its answer, its log, its output and its exit are kept" || bad "what it kept: $(tr '\n' ' ' < $T/agent-codex.kept | cut -c1-400)"; fi
  if agent_call claude $img $p; then
    said claude | grep -q "the worktree is read" && grep -qx "exit 0" $T/agent-claude.kept && grep -q '^out .*stands' $T/agent-claude.kept && ok "claude runs grep in such a Job, reads the worktree and answers" \
      || bad "claude in a Job: $(said claude | tail -2 | cut -c1-300) $(tr '\n' ' ' < $T/agent-claude.kept | cut -c1-300)"; fi
  # its exit and its answer are good all the same, which is why the command's own output is what is looked at
  if agent_call control $img $p; then
    said control | grep -q "bwrap: .*namespace" && ok "the control: under codex's own sandbox the same command cannot start" || bad "the control ran: $(said control | tail -3 | cut -c1-300)"; fi
  agents_gone $p; }
