#!/usr/bin/env bash
# Builds nido's own native file of SQLite for Linux x86-64: sqlite-jdbc's, with one flag more,
# so that SQLite forces its log with fdatasync instead of fsync.
#
#   build.sh <a folder that does not exist yet>
#
# Downloads four files, checks each against the sums below before anything of them runs, and
# builds twice in upstream's own image, without network and with nothing mounted but the
# folder of that build. It ends by printing what goes in build.edn. Needs docker, curl,
# unzip, openssl, python3 and a JDK. A new sqlite-jdbc takes new sums, found the same way:
# the tree of its commit, and the source id SQLite publishes for its version.
set -euo pipefail

jdbc_version=3.54.1.0
jdbc_commit=2b39e1f8b315fbe11cdd7271ee929ae8f9638e07
jdbc_tree=2e0c9481e35f910403fb9739ab4bf64406f94dd8
sqlite_version=3.54.1
sqlite_zip=sqlite-src-3540100
sqlite_year=2026
sqlite_zip_sha256=387e7f6cad4797b17848c07d453dc6606917bb356a6cfe5a3abafd38c240c71b
sqlite_source_id=555e07ef33f69a0957d24d8e555b702464a131d6f1607f4c3c1e4551e8e6ca76
slf4j_sha256=d3ef575e3e4979678dc01bf1dcce51021493b4d11fb7f1be8ad982877c16a1c0
image=xerial/centos5-linux-x86_64@sha256:2393b96f07c1c596f6f489c9d6fbc6037e0e76b1b0a621c8f4c245c26718abca
flags=-DHAVE_FDATASYNC=1

say() { printf '%s\n' "$*" >&2; }
die() { say "build.sh: $*"; exit 1; }
same() { [ "$2" = "$3" ] || die "$1 is $2, not $3"; }
sum() { sha256sum "$1" | cut -d' ' -f1; }

[ $# = 1 ] || die "name a folder that does not exist yet"
[ ! -e "$1" ] || die "$1 is there already"
mkdir -p "$1/in"
work=$(cd "$1" && pwd)
export GIT_CONFIG_GLOBAL=/dev/null GIT_CONFIG_SYSTEM=/dev/null

say "downloading"
fetch() { curl -fsSL --max-time 600 -o "$work/in/$1" "$2"; }
fetch sqlite.zip "https://www.sqlite.org/$sqlite_year/$sqlite_zip.zip"
fetch jdbc.tar.gz "https://github.com/xerial/sqlite-jdbc/archive/$jdbc_commit.tar.gz"
fetch slf4j-api.jar https://repo1.maven.org/maven2/org/slf4j/slf4j-api/1.7.36/slf4j-api-1.7.36.jar

say "checking"
same "the sum of SQLite's sources" "$(sum "$work/in/sqlite.zip")" $sqlite_zip_sha256
same "the sum of slf4j-api" "$(sum "$work/in/slf4j-api.jar")" $slf4j_sha256

mkdir "$work/check"
unzip -q "$work/in/sqlite.zip" -d "$work/check"
# The source id is the hash of the manifest, which holds the hash of every file. An export
# adds one line to it.
same "SQLite's source id" \
     "$(sed '/^# Remove this line/d' "$work/check/$sqlite_zip/manifest" | openssl dgst -sha3-256 | sed 's/.*= //')" \
     $sqlite_source_id
python3 -I - "$work/check/$sqlite_zip" <<'P' || die "SQLite's sources are not those of its manifest"
import hashlib, os, sys
root, held = sys.argv[1], {"manifest", "manifest.uuid", "manifest.tags"}
for line in open(os.path.join(root, "manifest"), encoding="utf-8"):
    if line.startswith("F "):
        name, want = line.split()[1:3]
        name = name.replace("\\s", " ")
        held.add(name)
        data = open(os.path.join(root, name), "rb").read()
        if (hashlib.sha1 if len(want) == 40 else hashlib.sha3_256)(data).hexdigest() != want:
            sys.exit(name + " differs")
for at, _, files in os.walk(root):
    for f in files:
        name = os.path.relpath(os.path.join(at, f), root)
        if name not in held:
            sys.exit(name + " is not in the manifest")
P

mkdir "$work/check/jdbc"
tar xzf "$work/in/jdbc.tar.gz" -C "$work/check/jdbc" --strip-components=1
git -C "$work/check/jdbc" init -q
git -C "$work/check/jdbc" -c core.autocrlf=false add -A -f .
same "the tree of sqlite-jdbc" "$(git -C "$work/check/jdbc" write-tree)" $jdbc_tree
rm -rf "$work/check"

docker pull -q "$image" >&2

build() {
  local at="$work/$1"
  mkdir "$at"
  tar xzf "$work/in/jdbc.tar.gz" -C "$at" --strip-components=1
  mkdir -p "$at/target/classpath" "$at/target/common-lib"
  # The image has no unzip.
  unzip -q "$work/in/sqlite.zip" -d "$at/target"
  cp "$work/in/slf4j-api.jar" "$at/target/classpath/slf4j-api.jar"
  # The one step that asks for a JDK, which the image lacks: a header of names and constants.
  (cd "$at" && javac -proc:none -nowarn -cp target/classpath/slf4j-api.jar -sourcepath src/main/java \
     -d target/common-lib -h target/common-lib src/main/java/org/sqlite/core/NativeDB.java \
   && mv target/common-lib/org_sqlite_core_NativeDB.h target/common-lib/NativeDB.h)
  docker run --rm --network none --cpus 2 --cpu-shares 128 --memory 4g --pids-limit 512 \
    --cap-drop ALL --security-opt no-new-privileges --user "$(id -u):$(id -g)" \
    -v "$at:/work" -w /work "$image" \
    bash -ec 'cd "target/$0"; ./configure --update-limit; make sqlite3.c; cd /work
              make -o target/sqlite-unpack.log native OS_NAME=Linux OS_ARCH=x86_64 "SQLITE_SOURCE=target/$0" "SQLITE_FLAGS=$1"' \
    "$sqlite_zip" "$flags" > "$at.log" 2>&1 \
    || { tail -n 30 "$at.log" >&2; die "the build failed; its output is $at.log"; }
  cp "$at/src/main/resources/org/sqlite/native/Linux/x86_64/libsqlitejdbc.so" "$at.so"
}

say "building twice"
build one
build two
cmp -s "$work/one.so" "$work/two.so" && twice=true || twice=false
[ $twice = true ] || say "the two builds differ"

glibc=$(objdump -T "$work/one.so" | grep -o 'GLIBC_[0-9.]*' | sed 's/GLIBC_//' | sort -Vu | tail -n 1)
objdump -T "$work/one.so" | grep -q ' fdatasync$' || die "the file built does not call fdatasync"
cp "$work/one.so" "$work/libsqlitejdbc.so"

cat <<R
{:sqlite-jdbc "$jdbc_version"
 :sqlite      "$sqlite_version"
 :flags       ["$flags"]
 :glibc       "$glibc"
 :sha256      "$(sum "$work/libsqlitejdbc.so")"
 :same-twice? $twice
 :built-from  {:sqlite-jdbc-commit "$jdbc_commit"
               :sqlite-jdbc-tree   "$jdbc_tree"
               :sqlite-source-id   "$sqlite_source_id"
               :sqlite-zip-sha256  "$sqlite_zip_sha256"
               :slf4j-api-sha256   "$slf4j_sha256"
               :image              "$image"}}
R
