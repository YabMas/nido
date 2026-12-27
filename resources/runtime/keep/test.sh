#!/bin/sh
# Tries nido-keep (keep.c) against a directory of its own, built for this user and that directory:
# run where the runtime image compiles it (Dockerfile), so none is made with one that fails here.
set -eu
src=$(dirname "$0")/keep.c
T=$(mktemp -d)
D=$T/secrets
K=$T/keep
build() { gcc -std=c11 -O2 -Wall -Wextra -Werror -DKEEP_DIR="\"$D\"" -DKEEP_UID="$1" -o "$2" "$src"; }
build "$(id -u)" "$K"
mkdir -m 0700 "$D"
fail() { echo "nido-keep: FAILED $*" >&2; exit 1; }
# exits <code> <what> <args…>: the program's exit, its stdin this function's
exits() { want=$1; what=$2; shift 2; got=0; timeout 20 "$K" "$@" > "$T/out" 2> "$T/err" || got=$?
  [ "$got" = "$want" ] || fail "$what: exit $got, not $want: $(cat "$T/err")"; }
is() { [ "$(cat "$T/out")" = "$1" ] || fail "$2: it answered $(wc -c < "$T/out") bytes"; }

exits 3 "nothing stored" get a </dev/null
printf 'one' | exits 0 "a store" put a 3
exits 0 "a read" get a </dev/null; is one "a read"
[ "$(stat -c %a "$D/a")" = 400 ] || fail "the file's mode is $(stat -c %a "$D/a")"
printf 'tw' | exits 4 "a value cut short" put a 3
printf 'twoo' | exits 4 "a value longer than was said" put a 3
exits 0 "a read" get a </dev/null; is one "after a refused store the old value stands"
for v in tw twoo; do
  printf $v | exits 4 "a first store of $v as 3 bytes" put short 3
  [ -s "$T/err" ] || fail "$v as 3 bytes was refused without a word"
  exits 3 "nothing is stored of $v" get short </dev/null
done
printf 'left' > "$D/.new"
printf 'two' | exits 0 "a store after one that was killed" put a 3
exits 0 "a read" get a </dev/null; is two "a second store"

for n in '' . .. .new ../a a/b /etc/passwd -x 'a b' "$(printf 'a\nb')" "$(printf 'x%.0s' $(seq 129))"; do
  exits 4 "the name '$n'" get "$n" </dev/null; exits 4 "the name '$n'" forget "$n" </dev/null
  printf x | exits 4 "the name '$n'" put "$n" 1
done
for l in '' -1 +1 1x 65537 99999999999999999999; do printf x | exits 4 "the length '$l'" put b "$l"; done
exits 4 "no such command" print a </dev/null
exits 4 "one argument too many" get a b </dev/null

head -c 65536 /dev/zero | tr '\0' z > "$T/most"
exits 0 "the longest value" put most 65536 < "$T/most"
exits 0 "the longest value read" get most </dev/null; cmp -s "$T/out" "$T/most" || fail "the longest value came back otherwise"

echo outside > "$T/outside"
ln -s "$T/outside" "$D/link"; mkfifo "$D/pipe"; mkdir "$D/dir"; head -c 65537 /dev/zero > "$D/long"
for n in link pipe dir long; do exits 5 "a $n under a name" get "$n" </dev/null; [ ! -s "$T/out" ] || fail "a $n under a name was read"; done
printf in | exits 0 "a store over a link" put link 2
[ "$(cat "$T/outside")" = outside ] || fail "a store went through a link"
rm -rf "$D/pipe" "$D/dir" "$D/long"
exits 0 "the names" list </dev/null
[ "$(sort "$T/out")" = "$(ls "$D")" ] || fail "the names: $(cat "$T/out")"

i=0; while [ $i -lt 20 ]; do (head -c 40000 /dev/zero | tr '\0' "$(printf "\\$(printf %o $((97 + i)))")" | "$K" put race 40000) & i=$((i + 1)); done; wait
exits 0 "after twenty stores at once" get race </dev/null
[ "$(wc -c < "$T/out")" = 40000 ] && [ "$(fold -w1 "$T/out" | sort -u | wc -l)" = 1 ] || fail "twenty stores at once left a mixed value"
[ ! -e "$D/.new" ] || fail "a store left its file"

exits 0 "a removal" forget a </dev/null
exits 3 "a removed one" get a </dev/null
exits 3 "a removal of none" forget a </dev/null

NIDO_SECRETS=/etc KEEP_DIR=/etc HOME=/etc exits 3 "its directory is the one compiled in" get passwd </dev/null
chmod 0750 "$D"; exits 5 "a directory others can enter" get race </dev/null; chmod 0700 "$D"
mv "$D" "$T/moved"; ln -s "$T/moved" "$D"; exits 5 "a link in the directory's place" get race </dev/null
rm "$D"; exits 5 "no directory" get race </dev/null
build "$(($(id -u) + 1))" "$K"; exits 5 "another user than its own" get race </dev/null
grep -q no-new-privileges "$T/err" || fail "it does not say why it has no user of its own"
rm -rf "$T"
echo "nido-keep: it keeps what it is given"
