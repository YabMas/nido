# Sourced by verify-gate.sh and verify-sessions.sh: what the runtime's builder says to a build on
# the host's network, asked by the script itself on the host's own socket, and what a gate logged
# that it says. Each answers refused, allowed or unknown.
builder_host() {
  # buildx by name: a client without it falls back to the classic builder, which knows no entitlements
  _o=$(printf 'FROM scratch\nRUN true\n' | docker buildx build --network host --no-cache - 2>&1) && { echo allowed; return 0; }
  case "$_o" in
    *"entitlement network.host is not allowed"*) echo refused;;
    *"/bin/sh"*) echo allowed;;
    *) echo unknown;;
  esac
}
builder_gate_line() { docker logs "$1" 2>&1 | grep 'builder network-host' | tail -1; } # <gate container>
builder_gate() { # <gate container>; its first verdict comes within 30 s of its start
  _n=0
  while [ -z "$(builder_gate_line "$1")" ] && [ $_n -lt 45 ]; do _n=$((_n+1)); sleep 1; done
  case "$(builder_gate_line "$1")" in
    *"network-host refused"*) echo refused;; *"network-host allowed"*) echo allowed;; *) echo unknown;;
  esac
}
# builder_agrees <gate container>: ok where both say refused, pending where both say allowed (H1 is
# not applied), bad where the gate says anything else than the builder does: a gate that cannot read
# a builder that refuses keeps BuildKit from CI for ever. Leaves what the builder says in $BUILDER,
# and answers 0 only where BuildKit is to pass.
builder_agrees() {
  BUILDER=$(builder_host); _g=$(builder_gate "$1")
  case "$BUILDER/$_g" in
    refused/refused) ok "the builder refuses a build the host's network, and $1 says so"; return 0;;
    allowed/allowed) pending "the runtime's builder allows a build the host's network, and $1 says so — set daemon.json {\"builder\": {\"entitlements\": {\"network-host\": false, \"security-insecure\": false, \"device\": false}}} on cutover day (H1)";;
    unknown/*) bad "the runtime's builder could not be asked by this script (docker buildx build --network host); $1 says $_g: $(builder_gate_line "$1")";;
    *) bad "the runtime's builder says $BUILDER and $1 says $_g: $(builder_gate_line "$1")";;
  esac
  return 1
}
