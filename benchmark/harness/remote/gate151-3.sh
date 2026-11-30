#!/bin/bash
# Change 151.3 gate (design D4) on one c7i.4xlarge host: compiled stages with the compare-to-bitmask
# Vector API flavor against the forced scalar mode (engine option codegen.vectorFlavors=false), one
# workload, eager, in rounds vector, scalar, scalar, vector. One worker on one CPU, C1E/C6 disabled
# for the run. The benchmark jar is prebuilt and pinned by SHA-256 in ~/j1513/SHA256SUMS. Usage:
#   gate151-3.sh <name> <database dir> <queries json> <forks> [stride]
#   gate151-3.sh jmh <tree>
# A stride n keeps every n-th query of the set. The jmh form runs the flavor's JMH grid
# (GeneratedFilterBenchmark, preset grid) from the tree. Writes ~/g1513-<name>/ and touches
# ~/g1513-<name>.DONE when finished.
exec < /dev/null
set -u
export JAVA_HOME=${JAVA_HOME:-$HOME/jdk-25.0.4.1+1}
J=$JAVA_HOME/bin/java
NAME=$1
O=$HOME/g1513-$NAME
rm -rf "$O" "$O.DONE"
mkdir -p "$O"
for s in /sys/devices/system/cpu/cpu[0-9]*/cpuidle/state[0-9]*; do
  case $(cat "$s/name") in C1E|C6) echo 1 | sudo tee "$s/disable" > /dev/null ;; esac
done
grep -H . /sys/devices/system/cpu/cpu0/cpuidle/state*/{name,disable} >> "$O/cpuidle" 2>&1
if [ "$NAME" = jmh ]; then
  cd "$2" && timeout 10800 taskset -c 2 ./gradlew --no-daemon jmh -Ppreset=grid \
    -Pinclude=GeneratedFilterBenchmark \
    -Pparams='filter=int64-lt,date;selection=ALL,BITMASK-50;nulls=0,10' > "$O/jmh.log" 2>&1
  echo "jmh rc=$?" >> "$O/summary"
  cp -r "$2"/build/perf "$O/" 2>/dev/null
else
  DB=$2
  QUERIES=$3
  FORKS=$4
  STRIDE=${5:-1}
  (cd "$HOME/j1513" && sha256sum -c SHA256SUMS) > "$O/jars" 2>&1 || { echo "jar check failed" >> "$O/summary"; touch "$O.DONE"; exit 1; }
  python3 - "$QUERIES" "$O/q.json" "$STRIDE" >> "$O/summary" <<'PY'
import json, sys
src, out, stride = sys.argv[1], sys.argv[2], int(sys.argv[3])
d = json.load(open(src))
base = src.rsplit('/', 1)[0] + '/'
qs = [dict(q) for q in d["queries"]][::stride]
for q in qs:
    if "path" in q and not q["path"].startswith('/'):
        q["path"] = base + q["path"]
json.dump({k: v for k, v in d.items() if k != "queries"} | {"queries": qs}, open(out, 'w'))
print(len(qs), "queries")
PY
  run() { # name flavors
    timeout 21600 "$J" --add-modules jdk.incubator.vector -jar "$HOME/j1513/head.jar" --db "$DB" \
      --queries "$O/q.json" --modes eager --threads 1 --cpus 1 --forks "$FORKS" \
      --engine-option "codegen.vectorFlavors=$2" --out "$O/$1.json" > "$O/$1.log" 2>&1
    echo "$1 rc=$?" >> "$O/summary"
  }
  run vector-1 true
  run scalar-1 false
  run scalar-2 false
  run vector-2 true
fi
for s in /sys/devices/system/cpu/cpu[0-9]*/cpuidle/state[0-9]*; do
  echo 0 | sudo tee "$s/disable" > /dev/null
done
touch "$O.DONE"
