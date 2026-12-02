#!/bin/bash
# Change 150.1 gate (design D8) on one c7i.4xlarge host: the nine temporal class C queries at one
# scale, one jar, every mechanism added in turn through engine options, interpreted, one worker, two
# forks each: base (change 150's search), +A source batches, +B result forms, +C dominance, +D
# ordered steps. Then the kept configuration (every default) eager with two forks and interpreted
# with eight workers in one fork, the nine controls under base and kept (one fork), and native
# v0.22.1 for c01, c02, c03, c06 and c09 (c04, c05, c07 and c08 exceeded 600 s in change 150's
# session and are cited from it). Every fork stops after 600 s; C1E/C6 are disabled for the run.
# Usage: gate150-1.sh <tree> [scale] [--dry-run]; writes ~/g1501-<scale>/ and touches
# ~/g1501-<scale>.DONE when finished. --dry-run prints every run without building or running.
exec < /dev/null
set -u
export JAVA_HOME=${JAVA_HOME:-$HOME/jdk-25.0.4.1+1}
J=$JAVA_HOME/bin/java
TREE=$1
SCALE=${2:-medium}
DRY=${3:-}
O=$HOME/g1501-$SCALE
TR=graph.timeRespecting
BASE="--engine-option $TR.sourceBatch=1 --engine-option $TR.resultForms=false"
BASE="$BASE --engine-option $TR.dominance=false --engine-option $TR.orderedSteps=false"
A="--engine-option $TR.sourceBatch=0 --engine-option $TR.resultForms=false"
A="$A --engine-option $TR.dominance=false --engine-option $TR.orderedSteps=false"
AB="--engine-option $TR.resultForms=true --engine-option $TR.dominance=false"
AB="$AB --engine-option $TR.orderedSteps=false"
ABC="--engine-option $TR.dominance=true --engine-option $TR.orderedSteps=false"
KEPT=""
run() { # run <name> <queries> <modes> <threads> <forks> <engine options...>
  local name=$1 queries=$2 modes=$3 threads=$4 forks=$5
  shift 5
  if [ "$DRY" = --dry-run ]; then
    echo "$name: modes=$modes threads=$threads forks=$forks queries=$(basename "$queries") $*"
    return
  fi
  # shellcheck disable=SC2068
  timeout 14400 "$J" --add-modules jdk.incubator.vector -jar "$JAR" --db "$DB" --queries "$queries" \
    --modes "$modes" --threads "$threads" --cpus "$threads" --forks "$forks" --fork-timeout 600s \
    $@ --out "$O/$name.json" > "$O/$name.log" 2>&1
  echo "$name rc=$?" >> "$O/summary"
}
W=$TREE/benchmark/harness/workload/temporal
DB=$TREE/.build-cache/datasets/temporal-$SCALE/db
if [ "$DRY" != --dry-run ]; then
  rm -rf "$O" "$O.DONE"
  mkdir -p "$O"
  for s in /sys/devices/system/cpu/cpu[0-9]*/cpuidle/state[0-9]*; do
    case $(cat "$s/name") in C1E|C6) echo 1 | sudo tee "$s/disable" > /dev/null ;; esac
  done
  grep -H . /sys/devices/system/cpu/cpu0/cpuidle/state*/{name,disable} >> "$O/cpuidle" 2>&1
  (cd "$TREE" && timeout 1800 ./gradlew --no-daemon -q :benchmark:fatJarWithBenchmark \
    > "$O/build.log" 2>&1; echo "build rc=$?" >> "$O/summary")
  JAR=$(ls "$TREE"/benchmark/build/libs/ladybug4j-*-bench.jar)
  pick() { # pick <out> <controls: 0|1> [names...]
    python3 - "$W/temporal-c.queries.json" "$@" >> "$O/summary" <<'PY'
import json, sys
src, out, controls, names = sys.argv[1], sys.argv[2], sys.argv[3] == "1", sys.argv[4:]
d = json.load(open(src))
base = src.rsplit('/', 1)[0] + '/'
qs = [dict(q) for q in d["queries"] if q["name"].endswith("_ctl") == controls
      and (not names or q["name"].split("_")[0] in names)]
for q in qs:
    if "path" in q and not q["path"].startswith('/'):
        q["path"] = base + q["path"]
json.dump({"schema": d["schema"], "queries": qs}, open(out, 'w'))
print(out, len(qs), [q["name"] for q in qs])
PY
  }
  pick "$O/c.json" 0
  pick "$O/ctl.json" 1
  pick "$O/native-c.json" 0 c01 c02 c03 c06 c09
else
  O=.
fi
run base "$O/c.json" interpreted 1 2 $BASE
run a "$O/c.json" interpreted 1 2 $A
run ab "$O/c.json" interpreted 1 2 $AB
run abc "$O/c.json" interpreted 1 2 $ABC
run abcd "$O/c.json" interpreted 1 2 $KEPT
run kept-eager "$O/c.json" eager 1 2 $KEPT
run kept-t8 "$O/c.json" interpreted 8 1 $KEPT
run ctl-base "$O/ctl.json" interpreted 1 1 $BASE
run ctl-kept "$O/ctl.json" interpreted 1 1 $KEPT
if [ "$DRY" = --dry-run ]; then
  echo "native: c01 c02 c03 c06 c09, threads=1 forks=1 fork-timeout=600s"
  exit 0
fi
timeout 14400 python3 "$TREE/benchmark/harness/datasets/native_runner.py" --db "$DB" \
  --queries "$O/native-c.json" --threads 1 --cpus 1 --forks 1 --fork-timeout 600s \
  --out "$O/native.json" > "$O/native.log" 2>&1
echo "native rc=$?" >> "$O/summary"
for s in /sys/devices/system/cpu/cpu[0-9]*/cpuidle/state[0-9]*; do
  echo 0 | sudo tee "$s/disable" > /dev/null
done
touch "$O.DONE"
