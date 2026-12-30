# Sourced by verify-sessions.sh: a brian that did not come up may be repaired in the same run, on the same
# clutch and the same credential. Only where D6_HOLD names a directory, which row D6's own starter alone sets:
# without it nothing here waits, and a failure is counted and passed as ever.
# While it holds, $D6_HOLD/held says in one line what failed. It ends by a file made there: `again` (the
# declaration is taken afresh from $D6_HOLD/declaration, which holds a copy to change, and brian is brought up once
# more), `go-on` (as without it) or `end` (the teardown, at once). An hour after the first hold began, D6_HOLD_FOR
# seconds, there is no holding any more: what waits goes on, and a later failure is not held.
# A search of the clutch beside the run says so by $D6_HOLD/searching, and nothing goes on before it is done,
# for twenty minutes at most: a search that was killed leaves its word there.
HOLD_END=
hold() { # <what failed, one line> <declaration>: the word it ended by, in $HELD
  HELD=go-on; [ -n "${D6_HOLD:-}" ] || return 0
  _n=$(date +%s); HOLD_END=${HOLD_END:-$((_n + ${D6_HOLD_FOR:-3600}))}
  [ "$_n" -lt "$HOLD_END" ] || { echo "  | not held: the time for it is over"; return 0; }
  mkdir -p "$D6_HOLD/declaration"; [ -n "$(ls "$D6_HOLD/declaration")" ] || cp "$2"/* "$D6_HOLD/declaration/"
  rm -f "$D6_HOLD/again" "$D6_HOLD/go-on" "$D6_HOLD/end"
  _w="HELD $(date -u +%T) UTC, for $((HOLD_END - _n))s at most: $(printf '%s' "$1" | tr '\n' ' ' | cut -c1-400)"
  echo "  $_w"; echo "$_w" > "$D6_HOLD/held"; _s="its time was over"
  while [ "$(date +%s)" -lt "$HOLD_END" ]; do
    for _x in end again go-on; do [ -e "$D6_HOLD/$_x" ] && { HELD=$_x; _s="the word given"; break 2; }; done
    sleep 2; done
  rm -f "$D6_HOLD/held" "$D6_HOLD/again" "$D6_HOLD/go-on" "$D6_HOLD/end"
  _x=$(( $(date +%s) + ${D6_SEARCH_FOR:-1200} ))
  while [ -e "$D6_HOLD/searching" ]; do [ "$(date +%s)" -lt $_x ] || { echo "  | a search says it still runs: not waited for any longer"; break; }; sleep 2; done
  echo "  HELD NO MORE $(date -u +%T) UTC: $HELD ($_s)"; }
