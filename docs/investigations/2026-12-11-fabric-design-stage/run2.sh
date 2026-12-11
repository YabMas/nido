#!/bin/bash
S=/private/tmp/claude-501/s/098229764422/scratchpad/sim
name=$(basename "$1" .clj); dir=$S/runs2/${SIM_HOME:-canvas}/$name; rm -rf "$dir"; mkdir -p "$dir"
cd "$dir" && clojure -Sdeps "{:paths [\".\" \"$S/harness\"] :deps {fukan/fukan {:local/root \"${FUKAN:-/Users/yabmas/Code/fukan-worktrees/fabric-cutover}\"}}}" \
  -M "$S/scenarios2/$name.clj" "$dir" 2>&1 | grep -v "^WARNING\|no spec root"
