#!/bin/bash
# run.sh <scenario-file> — one JVM per scenario, its own root
S=/private/tmp/claude-501/s/098229764422/scratchpad/sim
name=$(basename "$1" .clj); dir=$S/runs/${SIM_POLICY:-protocol}/$name; rm -rf "$dir"; mkdir -p "$dir"
cd "$dir" && clojure -Sdeps "{:paths [\".\" \"$S/harness\"] :deps {fukan/fukan {:local/root \"${FUKAN:-/Users/yabmas/Code/fukan-worktrees/fabric-cutover}\"}}}" \
  -J-Dclj-reload.auto-init=false -M "$S/scenarios/$name.clj" "$dir" 2>&1 | grep -v "^WARNING"
