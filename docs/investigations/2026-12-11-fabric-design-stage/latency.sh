#!/bin/bash
# latency.sh — liveness over nido's real canvas + code (the W5 worktree), pinned fukan vs patched
cd ~/Code/nido-worktrees/fabric-w5
L=/private/tmp/claude-501/s/098229764422/scratchpad/sim/empty-ledger.edn; : > $L
for root in /Users/yabmas/Code/fukan-pin /Users/yabmas/Code/fukan-worktrees/fabric-cutover; do
  for i in 1 2; do
    s=$(date +%s)
    clojure -Sdeps "{:paths [\".\" \"src\"] :deps {fukan/fukan {:local/root \"$root\"}}}" -M -m fukan.cli liveness --src src --spec-dirs canvas --ledger $L --format edn > /tmp/lv.$$ 2>/tmp/lv.err.$$
    rc=$?; echo "$(basename $root) run $i: $(( $(date +%s) - s ))s exit $rc $(grep -o ':counts {[^}]*}' /tmp/lv.$$ | head -c 200)"
  done
done
