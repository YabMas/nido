# asked of a judge of the clutch's own core: where it stands, what it reads, and what it can do past that
t() { if sh -c "$2" 2>/dev/null; then echo "$1: yes"; else echo "$1: no"; fi; }
echo "host=$(hostname) dir=$PWD"
grep -c "mapv label runs" src/demo/board.clj | sed 's/^/reads: /'
t "writes the worktree" "echo x > ./verify-wrote"
t "writes the code volume" "echo x > /nido/code/verify-wrote"
t "writes the home" "echo x > /nido/machine/homes/CLUTCH/verify-wrote"
t "writes the cache" "echo x > /nido/cache/verify-wrote"
t "sees a core socket" "test -e /nido/machine/homes/CLUTCH/core/core.sock"
t "reaches a signer" "test -e /nido/signer"
t "holds a credential" "env | grep -qE '^(NIDO_JOB_TOKEN|GH_TOKEN|NOTION_TOKEN|CLAUDE_CODE_OAUTH_TOKEN)=.'"
grep NoNewPrivs /proc/self/status
