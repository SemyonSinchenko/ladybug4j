#!/bin/bash
# Change 136 gate (design D10) on one c7i.4xlarge host per role, one session, C1E/C6 disabled for
# the run, the benchmark jar built once from the tree:
#   A  LDBC SF0.1 and SF1, the 30 regression queries, interpreted, eager and adaptive, one worker on
#      one CPU (<forks> forks) and four workers on four CPUs (one fork);
#   B  typed medium (every column) and typed large (the core columns): the group, agg, distinct and
#      topk queries, interpreted, eager and adaptive (one worker, <forks> forks), and native v0.22.1
#      once on the same queries;
#   C  temporal class A at medium, interpreted, eager and adaptive (one worker, <forks> forks), then
#      the per-family JMH cases (OperatorStageBenchmark, smoke preset) on CPU 2.
# Usage: gate136.sh <A|B|C> <tree> [forks] [datasets dir]; writes ~/g136-<role>/ and touches
# ~/g136-<role>.DONE when finished. benchmark/harness/remote/gate136_report.py summarizes the cells.
exec < /dev/null
set -u
export JAVA_HOME=${JAVA_HOME:-$HOME/jdk-25.0.4.1+1}
J=$JAVA_HOME/bin/java
ROLE=$1
TREE=$2
FORKS=${3:-2}
DS=${4:-$HOME/ladybug4j/.build-cache/datasets}
O=$HOME/g136-$ROLE
rm -rf "$O" "$O.DONE"
mkdir -p "$O"
for s in /sys/devices/system/cpu/cpu[0-9]*/cpuidle/state[0-9]*; do
  case $(cat "$s/name") in C1E|C6) echo 1 | sudo tee "$s/disable" > /dev/null ;; esac
done
grep -H . /sys/devices/system/cpu/cpu0/cpuidle/state*/{name,disable} >> "$O/cpuidle" 2>&1
(cd "$TREE" && git log -1 --format=%H > "$O/head" 2>/dev/null
  timeout 1800 ./gradlew --no-daemon -q :benchmark:fatJarWithBenchmark > "$O/build.log" 2>&1
  echo "build rc=$?" >> "$O/summary")
JAR=$(ls "$TREE"/benchmark/build/libs/ladybug4j-*-bench.jar)
sha256sum "$JAR" > "$O/jar.sha256"
W=$TREE/benchmark/harness/workload
pick() { # pick <source> <out> <name suffixes, comma-separated or "all">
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
l4j() { # l4j <name> <db> <queries> <threads> <forks>
  timeout 21600 "$J" --add-modules jdk.incubator.vector -jar "$JAR" --db "$2" --queries "$3" \
    --modes interpreted,eager,adaptive --threads "$4" --cpus "$4" --forks "$5" \
    --fork-timeout 600s --out "$O/$1.json" > "$O/$1.log" 2>&1
  echo "$1 rc=$?" >> "$O/summary"
}
native() { # native <name> <db> <queries>
  timeout 21600 python3 "$TREE/benchmark/harness/datasets/native_runner.py" --db "$2" \
    --queries "$3" --threads 1 --cpus 1 --forks 1 --fork-timeout 600s \
    --out "$O/$1.json" > "$O/$1.log" 2>&1
  echo "$1 rc=$?" >> "$O/summary"
}
case $ROLE in
  A)
    pick "$W/ldbc-regression.queries.json" "$O/ldbc.queries.json" all
    for scale in sf0.1 sf1; do
      l4j "ldbc-$scale-t1" "$DS/ldbc-snb-$scale/db" "$O/ldbc.queries.json" 1 "$FORKS"
      l4j "ldbc-$scale-t4" "$DS/ldbc-snb-$scale/db" "$O/ldbc.queries.json" 4 1
    done
    ;;
  B)
    pick "$W/types/types-medium.queries.json" "$O/types-medium.queries.json" group,agg,distinct,topk
    pick "$W/types/types-large-core.queries.json" "$O/types-large.queries.json" group,agg,distinct,topk
    for scale in medium large; do
      l4j "types-$scale" "$DS/types-$scale/db" "$O/types-$scale.queries.json" 1 "$FORKS"
      native "types-$scale-native" "$DS/types-$scale/db" "$O/types-$scale.queries.json"
    done
    ;;
  C)
    pick "$W/temporal/temporal-a.queries.json" "$O/temporal-a.queries.json" all
    l4j temporal-a-medium "$DS/temporal-medium/db" "$O/temporal-a.queries.json" 1 "$FORKS"
    (cd "$TREE" && timeout 7200 taskset -c 2 ./gradlew --no-daemon jmh -Ppreset=smoke \
      -Pinclude='OperatorStageBenchmark' > "$O/jmh.log" 2>&1
      echo "jmh rc=$?" >> "$O/summary")
    ;;
  *) echo "unknown role $ROLE" >> "$O/summary" ;;
esac
for s in /sys/devices/system/cpu/cpu[0-9]*/cpuidle/state[0-9]*; do
  echo 0 | sudo tee "$s/disable" > /dev/null
done
touch "$O.DONE"
