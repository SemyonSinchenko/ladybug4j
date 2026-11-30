#!/bin/bash
# Change 150 gate (design D8) on one c7i.4xlarge host: temporal class C queries at the medium scale.
# Ladybug4j runs the nine time-respecting queries in the interpreted, eager and adaptive modes (one
# worker, two forks) and interpreted with eight workers (one fork), and the nine controls
# interpreted (one fork); native v0.22.1 runs the nine time-respecting queries once in the same
# session. Every fork stops after 600 s. C1E/C6 are disabled for the run. Usage: gate150.sh <tree>
# [scale] [native]; writes ~/g150-<scale>/ and touches ~/g150-<scale>.DONE when finished. With
# `native`, only the native part runs, into ~/g150-<scale>-native/, so a second host of the same
# type can take it in parallel.
exec < /dev/null
set -u
export JAVA_HOME=${JAVA_HOME:-$HOME/jdk-25.0.4.1+1}
J=$JAVA_HOME/bin/java
TREE=$1
SCALE=${2:-medium}
ONLY=${3:-all}
O=$HOME/g150-$SCALE
[ "$ONLY" = native ] && O=$HOME/g150-$SCALE-native
rm -rf "$O" "$O.DONE"
mkdir -p "$O"
DS=$TREE/.build-cache/datasets
for s in /sys/devices/system/cpu/cpu[0-9]*/cpuidle/state[0-9]*; do
  case $(cat "$s/name") in C1E|C6) echo 1 | sudo tee "$s/disable" > /dev/null ;; esac
done
grep -H . /sys/devices/system/cpu/cpu0/cpuidle/state*/{name,disable} >> "$O/cpuidle" 2>&1
[ "$ONLY" = native ] || (cd "$TREE" && timeout 1800 ./gradlew --no-daemon -q :benchmark:fatJarWithBenchmark > "$O/build.log" 2>&1
  echo "build rc=$?" >> "$O/summary")
JAR=$(ls "$TREE"/benchmark/build/libs/ladybug4j-*-bench.jar)
W=$TREE/benchmark/harness/workload/temporal
pick() { # pick <out> <controls: 0|1>
  python3 - "$W/temporal-c.queries.json" "$1" "$2" >> "$O/summary" <<'PY'
import json, sys
src, out, controls = sys.argv[1], sys.argv[2], sys.argv[3] == "1"
d = json.load(open(src))
base = src.rsplit('/', 1)[0] + '/'
qs = [dict(q) for q in d["queries"] if q["name"].endswith("_ctl") == controls]
for q in qs:
    if "path" in q and not q["path"].startswith('/'):
        q["path"] = base + q["path"]
json.dump({"schema": d["schema"], "queries": qs}, open(out, 'w'))
print(out, len(qs), [q["name"] for q in qs])
PY
}
pick "$O/c.json" 0
pick "$O/ctl.json" 1
DB=$DS/temporal-$SCALE/db
l4j() { # l4j <name> <queries> <modes> <threads> <forks>
  timeout 14400 "$J" --add-modules jdk.incubator.vector -jar "$JAR" --db "$DB" --queries "$2" \
    --modes "$3" --threads "$4" --cpus "$4" --forks "$5" --fork-timeout 600s \
    --out "$O/$1.json" > "$O/$1.log" 2>&1
  echo "$1 rc=$?" >> "$O/summary"
}
if [ "$ONLY" != native ]; then
  l4j l4j-t1 "$O/c.json" interpreted,eager,adaptive 1 2
  l4j l4j-t8 "$O/c.json" interpreted 8 1
  l4j l4j-ctl "$O/ctl.json" interpreted 1 1
fi
timeout 14400 python3 "$TREE/benchmark/harness/datasets/native_runner.py" --db "$DB" \
  --queries "$O/c.json" --threads 1 --cpus 1 --forks 1 --fork-timeout 600s \
  --out "$O/native.json" > "$O/native.log" 2>&1
echo "native rc=$?" >> "$O/summary"
for s in /sys/devices/system/cpu/cpu[0-9]*/cpuidle/state[0-9]*; do
  echo 0 | sudo tee "$s/disable" > /dev/null
done
touch "$O.DONE"
