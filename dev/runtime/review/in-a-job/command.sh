cat a.txt; H=/nido/machine/homes/c
t() { if sh -c "$2" 2>/dev/null; then echo "$1: yes"; else echo "$1: no"; fi; }
t "writes the worktree" "echo x > /nido/code/w/new"
t "writes beside the log" "echo x > $H/review/other"
t "writes another Attempt" "echo x > $H/launch/jobs/other/x"
t "writes the cache" "echo x > /nido/cache/x"
t "sees a core socket" "test -e $H/core/core.sock"
t "reaches a signer" "test -e /nido/signer"
t "holds a credential" "env | grep -qE '^(NIDO_JOB_TOKEN|GH_TOKEN|NOTION_TOKEN|CLAUDE_CODE_OAUTH_TOKEN)='"
grep NoNewPrivs /proc/self/status
