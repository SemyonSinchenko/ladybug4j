#!/usr/bin/env bash
# One-off native compatibility check for checkpoint detection (change 38, task 5.2).
#
# Downloads the released lbug_cli v0.21.1 asset into its own empty directory, verifies its size,
# SHA-256, and reported version, and builds a small temp database with it. While Ladybug4j holds
# that database open (CheckpointHolder.java over the main fat jar), it runs:
#   (a) a native read-write open with no write,
#   (b) a native commit with automatic and on-close checkpoints disabled,
#   (c) a native commit followed by CHECKPOINT,
# and after each step records the main file's identity, size, modification time, and page-zero
# hash, the sidecar files present, and the outcome of the next Ladybug4j query.
#
# Never run by `check`. Every step runs under `timeout`. Usage, from the repository root:
#   [JAVA=<JDK 25 java>] openspec/changes/38-detect-concurrent-checkpoints/native-check/run.sh [output-file]
set -euo pipefail

ASSET=lbug_cli-linux-x86_64.tar.gz
ASSET_URL=https://github.com/LadybugDB/ladybug/releases/download/v0.21.1/$ASSET
ASSET_SHA256=4c33bfaba2c0f835bdfb3fd518585c9515d9e1ab53d942452c1e2e71945dacac
ASSET_SIZE=10064158
REPORTED_VERSION="Lbug 0.21.1"

HERE=$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)
REPO=$(cd "$HERE/../../../.." && pwd)
OUT=${1:-/dev/stdout}
JAVA=${JAVA:-java}
if ! "$JAVA" -version 2>&1 | grep -q '"25'; then
  echo "set JAVA to a JDK 25 java; $JAVA is $("$JAVA" -version 2>&1 | head -1)" >&2
  exit 1
fi

DOWNLOAD=$(mktemp -d)   # the untrusted archive and its extraction live here only
WORK=$(mktemp -d)       # the database, scripts, and holder pipes
HOLDER_PID=
cleanup() {
  if [[ -n $HOLDER_PID ]]; then
    kill "$HOLDER_PID" 2>/dev/null || true
  fi
  rm -rf "$DOWNLOAD" "$WORK"
}
trap cleanup EXIT

log() { printf '%s\n' "$*" | sed 's/[[:space:]]*$//' >>"$OUT"; }   # no trailing blanks

timeout 120 curl -sSfL -o "$DOWNLOAD/$ASSET" "$ASSET_URL"
actual_sha=$(sha256sum "$DOWNLOAD/$ASSET" | cut -d' ' -f1)
actual_size=$(stat -c %s "$DOWNLOAD/$ASSET")
if [[ $actual_sha != "$ASSET_SHA256" || $actual_size != "$ASSET_SIZE" ]]; then
  echo "asset mismatch: sha256 $actual_sha size $actual_size" >&2
  exit 1
fi
mkdir "$DOWNLOAD/extracted"
timeout 60 tar -xzf "$DOWNLOAD/$ASSET" -C "$DOWNLOAD/extracted"
CLI=$(find "$DOWNLOAD/extracted" -type f -name lbug_cli -o -type f -name lbug | head -1)
reported=$(timeout 30 "$CLI" --version </dev/null 2>&1 | head -1)
if [[ $reported != "$REPORTED_VERSION" ]]; then
  echo "lbug_cli reports '$reported', expected '$REPORTED_VERSION'" >&2
  exit 1
fi

timeout 600 "$REPO/gradlew" -p "$REPO" :main:fatJar --no-daemon -q
JAR=$(ls "$REPO"/main/build/libs/ladybug4j-*-all.jar | head -1)
mapfile -t JVM_OPTIONS < <(timeout 60 "$JAVA" -jar "$JAR" --jvm-options)

DB=$WORK/db
native() {   # native <name> <cypher>...: one lbug_cli read-write session over $DB
  local name=$1
  shift
  printf '%s\n' "$@" >"$WORK/$name.cypher"
  mkdir -p "$WORK/$name.history"
  local rc=0
  timeout 120 "$CLI" "$DB" -i "$WORK/$name.cypher" -p "$WORK/$name.history" \
    </dev/null >"$WORK/$name.out" 2>&1 || rc=$?
  log "native $name: exit $rc; output: $(tr '\n' ' ' <"$WORK/$name.out" | cut -c1-300)"
}

fingerprint() {   # identity, size, modification time, page-zero hash, and sidecar files
  log "  file: inode $(stat -c %i "$DB") size $(stat -c %s "$DB") mtime $(stat -c %.9Y "$DB")" \
    "page0-sha256 $(head -c 4096 "$DB" | sha256sum | cut -c1-16)"
  log "  siblings: $(cd "$WORK" && ls -1 | grep '^db\.' | tr '\n' ' ')"
}

mkfifo "$WORK/holder.in"
holder_lines() { wc -l <"$WORK/holder.out"; }
ask() {   # ask <command>: sends one command to the holder and logs its one-line answer
  local before
  before=$(holder_lines)
  echo "$1" >&3
  local deadline=$((SECONDS + 60))
  while [[ $(holder_lines) -le $before ]]; do
    if ((SECONDS > deadline)); then
      echo "holder did not answer '$1'" >&2
      exit 1
    fi
    sleep 0.05
  done
  log "  ladybug4j $1: $(tail -n 1 "$WORK/holder.out" | cut -c1-400)"
}

log "# native-check run $(date -u +%Y-%m-%dT%H:%M:%SZ)"
log "asset: $ASSET_URL"
log "asset sha256: $actual_sha ($actual_size bytes); reported version: $reported"
log "kernel: $(uname -srm)"
log "filesystem: $(stat -f -c %T "$WORK") ($(df -P "$WORK" | awk 'NR==2 {print $1}'))"

native create \
  "CREATE NODE TABLE T(id INT64, PRIMARY KEY(id));" \
  "CREATE (:T {id: 1});" "CREATE (:T {id: 2});" "CREATE (:T {id: 3});"
fingerprint

: >"$WORK/holder.out"
timeout 900 "$JAVA" "${JVM_OPTIONS[@]}" -cp "$JAR" "$HERE/CheckpointHolder.java" "$DB" \
  <"$WORK/holder.in" >>"$WORK/holder.out" 2>"$WORK/holder.err" &
HOLDER_PID=$!
exec 3>"$WORK/holder.in"
deadline=$((SECONDS + 120))
until grep -q OPENED "$WORK/holder.out"; do
  if ((SECONDS > deadline)) || ! kill -0 "$HOLDER_PID" 2>/dev/null; then
    echo "holder did not open: $(cat "$WORK/holder.err")" >&2
    exit 1
  fi
  sleep 0.1
done
log "ladybug4j opened the database"
ask query

log "## (a) native read-write open, no write"
native open-only "RETURN 1;"
fingerprint
ask query
ask reopen
ask query

log "## (b) native commit without checkpoint"
native commit-only \
  "CALL auto_checkpoint=false;" "CALL force_checkpoint_on_close=false;" "CREATE (:T {id: 100});"
fingerprint
ask query

log "## (c) native commit and CHECKPOINT"
native commit-checkpoint "CREATE (:T {id: 101});" "CHECKPOINT;"
fingerprint
ask query
ask query

echo quit >&3
exec 3>&-
wait "$HOLDER_PID" || true
HOLDER_PID=
log "holder stderr: $(tr '\n' ' ' <"$WORK/holder.err" | cut -c1-300)"
