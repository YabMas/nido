# Sourced, in a checkout of nido, by the scripts that run a block of docs/reference/cutover.md as the
# recipe writes it: `cutover_block <id>` prints the block `# cutover <id>`, its list indentation taken off.
cutover_block() {
  awk -v id="# cutover $1" '
    index($0, id) && $0 ~ ("^ *" id "$") { on = 1; n = match($0, /[^ ]/) - 1; next }
    on && /^ *```/ { exit }
    on { print substr($0, n + 1) }' docs/reference/cutover.md
}
