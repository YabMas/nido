#!/bin/sh
# the run's first line names the tree it runs on (dev/runtime/tree-id.sh; TREE_ROOT, else SRC, else this script's checkout, else $PWD)
_tr=${TREE_ROOT:-${SRC:-$(cd "$(dirname "$0")/../.." 2>/dev/null && pwd)}}; [ -f "$_tr/dev/runtime/tree-id.sh" ] || _tr=$PWD
if [ -f "$_tr/dev/runtime/tree-id.sh" ]; then . "$_tr/dev/runtime/tree-id.sh"; tree_line "$_tr"; else echo "tree unknown (no dev/runtime/tree-id.sh under $_tr)"; fi
# nido's full suite (`bb nido:test`) on a machine where no clutch home may be used — the devbox, whose one
# home is a live clutch's — run standalone over a scratch nido home served by a core daemon of its own,
# started here from this tree (enclosing with the harness's driver, as verify-land-host's CORE=tree
# does) and ended by its recorded pid. Nothing it runs reaches a live clutch's home, core or services.
#   sh dev/runtime/suite-scratch.sh [<an option of bb nido:test> …]
#                                          (S: scratch dir, default /tmp/nido-build-suite; KEEP=1 keeps it)
#   DOCKER=none sh dev/runtime/suite-scratch.sh
#     the same where Docker does not answer, as in a Job container that reaches no runtime: a test that
#     needs it to is red here, on the host, without a container. The suite hands its tests no DOCKER_HOST
#     (nido_test.clj's host-env), but it hands them PATH: a `docker` put first there sets DOCKER_HOST to a
#     socket that does not exist and runs the real one. How often it was asked is printed at the end, so
#     a run whose tests never met it is not read as one that did
# Exit: the suite's own exit code; 2 when the scratch core could not be started, or DOCKER is no such mode.
set -uf
SRC=$(cd "$(dirname "$0")/../.." && pwd)
S=${S:-/tmp/nido-build-suite}
case "${DOCKER:-}" in ''|none) ;; *) echo "DOCKER is none, or unset"; exit 2 ;; esac
case "$S" in /tmp/nido-build-*) ;; *) echo "S must be under /tmp/nido-build-"; exit 2 ;; esac
rm -rf "$S"; mkdir -p "$S/machine" "$S/tmp"; S=$(cd "$S" && pwd -P)
core_pid=
cleanup() {
  [ -n "$core_pid" ] && kill "$core_pid" 2>/dev/null && sleep 2 && kill -9 "$core_pid" 2>/dev/null
  [ "${KEEP:-}" = 1 ] || rm -rf "$S"
}
trap cleanup EXIT
# dash runs no EXIT trap for a script a signal ends
trap 'exit 130' INT TERM
printf '{"nido" {:directory "%s" :landing :push-main}}\n' "$SRC" > "$S/machine/projects.edn"
export NIDO_MACHINE="$S/machine" NIDO_HOME="$S/machine" TMPDIR="$S/tmp"
unset NIDO_RUNTIME NIDO_CTL_SOCKET NIDO_SECRETS NIDO_CORE_LOCAL NIDO_CORE_WS NIDO_CORE_WORK NIDO_CORE_JOB \
      NIDO_CORE_UNIT NIDO_LANDING_JOB NIDO_HOST_ENCLOSURE_DRIVER DOCKER_HOST
CORE_ARGS='-Sdeps {:aliases{:h{:extra-paths["test"]}}} -J-Dnido.host.enclosure.driver=nido.test.enclosure-driver/host -M:h -m nido.core.release'
(cd "$SRC" && exec clojure $CORE_ARGS setup) > "$S/core-setup.log" 2>&1 || { cat "$S/core-setup.log"; echo "core setup failed"; exit 2; }
(cd "$SRC" && exec clojure $CORE_ARGS run "$SRC") > "$S/core.log" 2>&1 &
core_pid=$!
i=0; while [ $i -lt 120 ] && ! grep -q "serving" "$S/core.log"; do sleep 2; i=$((i+1)); done
grep -q "serving $S/machine/core/core.sock" "$S/core.log" || { echo "the scratch core did not serve"; tail -20 "$S/core.log"; exit 2; }
echo "scratch core serving $S/machine (pid $core_pid)"
if [ "${DOCKER:-}" = none ]; then
  real=$(command -v docker || true); mkdir "$S/bin"; : > "$S/docker.calls"
  export DOCKER_HOST="unix://$S/no-docker.sock"
  cat > "$S/bin/docker" <<SH
#!/bin/sh
echo "\$*" >> "$S/docker.calls"
export DOCKER_HOST="$DOCKER_HOST"
[ -n "$real" ] && exec "$real" "\$@"
echo "failed to connect to the docker API at $DOCKER_HOST" >&2; exit 1
SH
  chmod +x "$S/bin/docker"; export PATH="$S/bin:$PATH"
  docker version >/dev/null 2>&1 && { echo "Docker answers at $DOCKER_HOST, where nothing should"; exit 2; }
  : > "$S/docker.calls"
  echo "the suite runs where Docker does not answer: $DOCKER_HOST"
fi
(cd "$SRC" && bb nido:test "$@"); rc=$?
[ "${DOCKER:-}" = none ] && echo "docker was asked $(wc -l < "$S/docker.calls" | tr -d ' ') time(s) by the suite, and answered none"
echo "EXIT $rc"
exit $rc
