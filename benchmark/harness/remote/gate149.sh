#!/bin/bash
# Change 149 gate (design D10) on one c7i.4xlarge host: temporal class A window queries and their
# controls, Ladybug4j with temporal adjacency off and auto in rounds off, auto, auto, off (two forks
# each, interpreted and eager), native v0.22.1 once. One worker on one CPU, C1E/C6 disabled for the
# run. Usage: gate149.sh <tree> <scale> [query names...]; writes ~/g149-<scale>/ and touches
# ~/g149-<scale>.DONE when finished.
exec < /dev/null
set -u
export JAVA_HOME=${JAVA_HOME:-$HOME/jdk-25.0.4.1+1}
J=$JAVA_HOME/bin/java
TREE=$1
SCALE=$2
shift 2
O=$HOME/g149-$SCALE
rm -rf "$O" "$HOME/g149-$SCALE.DONE"
mkdir -p "$O"
DS=$TREE/.build-cache/datasets
for s in /sys/devices/system/cpu/cpu[0-9]*/cpuidle/state[0-9]*; do
  case $(cat "$s/name") in C1E|C6) echo 1 | sudo tee "$s/disable" > /dev/null ;; esac
done
grep -H . /sys/devices/system/cpu/cpu0/cpuidle/state*/{name,disable} >> "$O/cpuidle" 2>&1
cd "$TREE" && timeout 1800 ./gradlew --no-daemon -q :benchmark:fatJarWithBenchmark > "$O/build.log" 2>&1
echo "build rc=$?" >> "$O/summary"
JAR=$(ls "$TREE"/benchmark/build/libs/ladybug4j-*-bench.jar)
W=$TREE/benchmark/harness/workload/temporal
python3 - "$W/temporal-a.queries.json" "$O/q.json" "$@" >> "$O/summary" <<'PY'
import json, sys
src, out, *names = sys.argv[1:]
d = json.load(open(src))
base = src.rsplit('/', 1)[0] + '/'
qs = [dict(q) for q in d["queries"] if not names or q["name"] in names]
for q in qs:
    if "path" in q and not q["path"].startswith('/'):
        q["path"] = base + q["path"]
json.dump({"schema": d["schema"], "queries": qs}, open(out, 'w'))
print(len(qs), [q["name"] for q in qs])
PY
DB=$DS/temporal-$SCALE/db
run() { # adjacency round
  timeout 14400 "$J" --add-modules jdk.incubator.vector -jar "$JAR" --db "$DB" --queries "$O/q.json" \
    --modes interpreted,eager --threads 1 --cpus 1 --forks 2 \
    --engine-option "adjacency.temporal=$1" --out "$O/$1-$2.json" > "$O/$1-$2.log" 2>&1
  echo "$1 $2 rc=$?" >> "$O/summary"
}
run off 1
run auto 1
run auto 2
run off 2
timeout 14400 python3 "$TREE/benchmark/harness/datasets/native_runner.py" --db "$DB" --queries "$O/q.json" \
  --threads 1 --cpus 1 --forks 2 --out "$O/native.json" > "$O/native.log" 2>&1
echo "native rc=$?" >> "$O/summary"
for s in /sys/devices/system/cpu/cpu[0-9]*/cpuidle/state[0-9]*; do
  echo 0 | sudo tee "$s/disable" > /dev/null
done
touch "$HOME/g149-$SCALE.DONE"
