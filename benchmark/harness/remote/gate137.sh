#!/bin/bash
# Change 137 smoke (task 6.2): spilling stays off by default, so the only behaviour change is that
# finished shared states close after their last reading pipeline (design D7). One c7i.4xlarge host
# per role runs the base tree and this change's tree in one session, C1E/C6 disabled, both jars
# built first, the cells interleaved base, change, base, change:
#   A  LDBC SF0.1, the 30 regression queries, interpreted and eager, one worker on one CPU
#      (<forks> forks) and four workers on four CPUs (one fork);
#   B  typed medium: the group, agg, distinct and topk queries, interpreted and eager, one worker
#      (<forks> forks), one round.
# Usage: gate137.sh <A|B> <base tree> <change tree> [forks] [datasets dir]; writes ~/g137-<role>/
# and touches ~/g137-<role>.DONE. Compare with gate136_report.py-style geometric means per mode.
exec < /dev/null
set -u
export JAVA_HOME=${JAVA_HOME:-$HOME/jdk-25.0.4.1+1}
J=$JAVA_HOME/bin/java
ROLE=$1
BASE=$2
CHANGE=$3
FORKS=${4:-2}
DS=${5:-$HOME/ladybug4j/.build-cache/datasets}
O=$HOME/g137-$ROLE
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
pick() { # pick <source> <out> <name suffixes, comma-separated, or "all">; paths made absolute
  python3 - "$1" "$2" "$3" >> "$O/summary" <<'PY'
import json, sys
src, out, suffixes = sys.argv[1], sys.argv[2], sys.argv[3]
d = json.load(open(src))
base = src.rsplit('/', 1)[0] + '/'
keep = None if suffixes == "all" else tuple("-" + s for s in suffixes.split(","))
qs = [dict(q) for q in d["queries"] if keep is None or q["name"].endswith(keep)]
for q in qs:
    if "path" in q and not q["path"].startswith('/'):
        q["path"] = base + q["path"]
json.dump({k: v for k, v in d.items() if k != "queries"} | {"queries": qs}, open(out, 'w'))
print(out, len(qs))
PY
}
run() { # run <jar> <name> <db> <queries> <threads> <forks>
  timeout 21600 "$J" --add-modules jdk.incubator.vector -jar "$1" --db "$3" --queries "$4" \
    --modes interpreted,eager --threads "$5" --cpus "$5" --forks "$6" \
    --fork-timeout 600s --out "$O/$2.json" > "$O/$2.log" 2>&1
  echo "$2 rc=$?" >> "$O/summary"
}
both() { # both <name> <db> <queries> <threads> <forks> <round>
  run "$BASE_JAR" "$1-base-$6" "$2" "$3" "$4" "$5"
  run "$CHANGE_JAR" "$1-change-$6" "$2" "$3" "$4" "$5"
}
case $ROLE in
  A)
    pick "$W/ldbc-regression.queries.json" "$O/ldbc.queries.json" all
    for round in 1 2; do
      both ldbc-sf0.1-t1 "$DS/ldbc-snb-sf0.1/db" "$O/ldbc.queries.json" 1 "$FORKS" "$round"
      both ldbc-sf0.1-t4 "$DS/ldbc-snb-sf0.1/db" "$O/ldbc.queries.json" 4 1 "$round"
    done
    ;;
  B)
    pick "$W/types/types-medium.queries.json" "$O/types-medium.queries.json" group,agg,distinct,topk
    both types-medium "$DS/types-medium/db" "$O/types-medium.queries.json" 1 "$FORKS" 1
    ;;
esac
touch "$O.DONE"
