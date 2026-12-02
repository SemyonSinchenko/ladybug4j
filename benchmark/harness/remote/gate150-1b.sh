#!/bin/bash
# Change 150.1 regime gate (design "Regime gate") on one c7i.4xlarge host. The class C forms
# (increasing ts, 24-hour window) as exists (count(DISTINCT a)), count(*) and distinct pairs
# (WITH DISTINCT a, b), lengths 2..3 and 2..4, under three relationship filters, run in three
# configurations: A (source batches only), ABC (+ result forms and dominance, the kept set) and
# ABCD (+ ordered steps). Interpreted, one worker, two forks, 600 s per fork; C1E/C6 disabled.
#   part temporal: temporal medium with the class C 25 % filter (amount >= 15000.00), a 1 % filter
#                  (>= 19800.00) and no filter;
#   part hub: the power-law graph of hubgraph150-1.py (Zipf sources and targets), generated and
#             built here with the pinned native shell, with a 25 % filter (>= 15000.00) and none.
# Usage: gate150-1b.sh <tree> temporal|hub [--dry-run]; writes ~/g1501b-<part>/ and touches
# ~/g1501b-<part>.DONE when finished.
exec < /dev/null
set -u
export JAVA_HOME=${JAVA_HOME:-$HOME/jdk-25.0.4.1+1}
J=$JAVA_HOME/bin/java
TREE=$1
PART=$2
DRY=${3:-}
O=$HOME/g1501b-$PART
TR=graph.timeRespecting
# Ordered steps are the opt-in optimizer rule of change 161, off unless named.
A="--engine-option $TR.resultForms=false"
ABC=""
ABCD="--engine-option optimizer.rules=TimeRespectingOrderedSteps"
queries() { # queries <out> <filter label:amount bound or none>...
  python3 - "$@" <<'PY'
import json, sys
out, filters = sys.argv[1], sys.argv[2:]
up = ("all(i IN range(1, length(p) - 1) WHERE properties(rels(p), 'ts')[i + 1] >"
      " properties(rels(p), 'ts')[i]) AND properties(rels(p), 'ts')[length(p)] -"
      " properties(rels(p), 'ts')[1] < INTERVAL('24 hours')")
forms = {"exists": " RETURN count(DISTINCT a) AS accounts", "count": " RETURN count(*) AS paths",
         "pairs": " WITH DISTINCT a, b RETURN count(*) AS pairs"}
qs = []
for spec in filters:
    label, _, bound = spec.partition(":")
    for k in (3, 4):
        step = f" (r, _ | WHERE r.amount >= {bound})" if bound else ""
        for form, ret in forms.items():
            qs.append({"name": f"{label}_k{k}_{form}",
                       "cypher": f"MATCH p = (a:Account)-[:Transfer*2..{k}{step}]->(b:Account)"
                                 f" WHERE {up}{ret}"})
json.dump({"schema": "ladybug4j.benchmark-queries/1", "queries": qs}, open(out, "w"), indent=1)
print(out, len(qs))
PY
}
if [ "$DRY" = --dry-run ]; then
  O=/tmp/g1501b-dry; mkdir -p $O
fi
case $PART in
  temporal) DB=$TREE/.build-cache/datasets/temporal-medium/db; FILTERS="c25:15000.00 sparse1:19800.00 none:" ;;
  hub) DB=$O/hub/db; FILTERS="hub25:15000.00 hubnone:" ;;
  *) echo "part: temporal or hub"; exit 2 ;;
esac
if [ "$DRY" = --dry-run ]; then
  queries $O/q.json $FILTERS
  for c in A ABC ABCD; do echo "$c: $(eval echo \$$c)"; done
  python3 -c "import json; [print(q['name'], '|', q['cypher']) for q in json.load(open('$O/q.json'))['queries']]"
  exit 0
fi
rm -rf "$O" "$O.DONE"
mkdir -p "$O"
for s in /sys/devices/system/cpu/cpu[0-9]*/cpuidle/state[0-9]*; do
  case $(cat "$s/name") in C1E|C6) echo 1 | sudo tee "$s/disable" > /dev/null ;; esac
done
grep -H . /sys/devices/system/cpu/cpu0/cpuidle/state*/{name,disable} >> "$O/cpuidle" 2>&1
(cd "$TREE" && timeout 1800 ./gradlew --no-daemon -q :benchmark:fatJarWithBenchmark \
  > "$O/build.log" 2>&1; echo "build rc=$?" >> "$O/summary")
JAR=$(ls "$TREE"/benchmark/build/libs/ladybug4j-*-bench.jar)
if [ "$PART" = hub ]; then
  timeout 3600 python3 "$TREE/benchmark/harness/remote/hubgraph150-1.py" "$O/hub/csv" \
    >> "$O/summary" 2>&1
  mkdir -p "$O/hub/history"
  timeout 3600 "$TREE/.build-cache/datasets/lbug_cli-v0.22.1/cli/lbug" "$DB" \
    -i "$O/hub/csv/build.cypher" -p "$O/hub/history" > "$O/hub/build.log" 2>&1
  echo "hub build rc=$?" >> "$O/summary"
fi
queries "$O/q.json" $FILTERS >> "$O/summary"
for c in A ABC ABCD; do
  # shellcheck disable=SC2046
  timeout 14400 "$J" --add-modules jdk.incubator.vector -jar "$JAR" --db "$DB" --queries "$O/q.json" \
    --modes interpreted --threads 1 --cpus 1 --forks 2 --runs 10 --fork-timeout 600s \
    $(eval echo \$$c) --out "$O/$c.json" > "$O/$c.log" 2>&1
  echo "$c rc=$?" >> "$O/summary"
done
for s in /sys/devices/system/cpu/cpu[0-9]*/cpuidle/state[0-9]*; do
  echo 0 | sudo tee "$s/disable" > /dev/null
done
touch "$O.DONE"
