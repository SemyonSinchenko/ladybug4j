#!/bin/bash
# Change 141 gate (task 4.2): cost-based plans now close cycles through intersections. One
# c7i.4xlarge host runs the base tree, this change's tree and native v0.22.1 in one session,
# C1E/C6 disabled, both jars built first, the cells interleaved base, change, native per round,
# one worker on one CPU, interpreted and eager, <forks> forks:
#   LDBC q30 at SF0.1 and SF1 (the one LDBC query whose plan changes);
#   LSQB SF1 q2, q3, q4 (q2 and q3 are cyclic; q2 and q4 are the short set of earlier checkpoints).
# Usage: gate141.sh <base tree> <change tree> [forks] [datasets dir]; writes ~/g141/ and touches
# ~/g141.DONE.
exec < /dev/null
set -u
export JAVA_HOME=${JAVA_HOME:-$HOME/jdk-25.0.4.1+1}
J=$JAVA_HOME/bin/java
BASE=$1
CHANGE=$2
FORKS=${3:-2}
DS=${4:-$HOME/ladybug4j/.build-cache/datasets}
O=$HOME/g141
rm -rf "$O" "$O.DONE"
mkdir -p "$O"
for s in /sys/devices/system/cpu/cpu[0-9]*/cpuidle/state[0-9]*; do
  case $(cat "$s/name") in C1E|C6) echo 1 | sudo tee "$s/disable" > /dev/null ;; esac
done
grep -H . /sys/devices/system/cpu/cpu0/cpuidle/state*/{name,disable} >> "$O/cpuidle" 2>&1
for tree in "$BASE" "$CHANGE"; do
  (cd "$tree" && timeout 1800 ./gradlew --no-daemon -q :benchmark:fatJarWithBenchmark \
    > "$O/build-$(basename "$tree").log" 2>&1
    echo "build $(basename "$tree") rc=$?" >> "$O/summary")
done
BASE_JAR=$(ls "$BASE"/benchmark/build/libs/ladybug4j-*-bench.jar)
CHANGE_JAR=$(ls "$CHANGE"/benchmark/build/libs/ladybug4j-*-bench.jar)
sha256sum "$BASE_JAR" "$CHANGE_JAR" > "$O/jar.sha256"
W=$CHANGE/benchmark/harness/workload
python3 - "$W" "$O" >> "$O/summary" <<'PY'
import json, sys
w, o = sys.argv[1], sys.argv[2]
d = json.load(open(w + "/ldbc-regression.queries.json"))
qs = [dict(q) for q in d["queries"] if q["name"].endswith("q30")]
for q in qs:
    if "path" in q and not q["path"].startswith('/'):
        q["path"] = w + "/" + q["path"]
json.dump({k: v for k, v in d.items() if k != "queries"} | {"queries": qs}, open(o + "/q30.json", "w"))
lsqb = [{"name": f"lsqb-{n}", "path": f"{w}/lsqb/{n}.cypher"} for n in ("q2", "q3", "q4")]
json.dump({"schema": "ladybug4j.benchmark-queries/1", "queries": lsqb}, open(o + "/lsqb.json", "w"))
print("queries", len(qs), len(lsqb))
PY
run() { # run <jar> <name> <db> <queries>
  timeout 7200 "$J" --add-modules jdk.incubator.vector -jar "$1" --db "$3" --queries "$4" \
    --modes interpreted,eager --threads 1 --cpus 1 --forks "$FORKS" \
    --fork-timeout 600s --out "$O/$2.json" > "$O/$2.log" 2>&1
  echo "$2 rc=$?" >> "$O/summary"
}
native() { # native <name> <db> <queries>
  timeout 7200 python3 "$CHANGE/benchmark/harness/datasets/native_runner.py" --db "$2" \
    --queries "$3" --threads 1 --cpus 1 --forks "$FORKS" --fork-timeout 600s \
    --out "$O/$1.json" > "$O/$1.log" 2>&1
  echo "$1 rc=$?" >> "$O/summary"
}
cells() { # cells <label> <db> <queries> <round>
  run "$BASE_JAR" "$1-base-$4" "$2" "$3"
  run "$CHANGE_JAR" "$1-change-$4" "$2" "$3"
  native "$1-native-$4" "$2" "$3"
}
for round in 1 2; do
  cells q30-sf0.1 "$DS/ldbc-snb-sf0.1/db" "$O/q30.json" "$round"
  cells q30-sf1 "$DS/ldbc-snb-sf1/db" "$O/q30.json" "$round"
  cells lsqb-sf1 "$DS/hf-lsqb-sf1/db" "$O/lsqb.json" "$round"
done
touch "$O.DONE"
