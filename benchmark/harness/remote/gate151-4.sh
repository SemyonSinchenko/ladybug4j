#!/bin/bash
# Change 151.4 gate (design D4) on one c7i.4xlarge host: one vector capacity per execution (base
# tree, 2,048 rows everywhere) against the capacity per pipeline (head tree, 1,024 rows for
# pipelines that serve bound nodes from an extend or a point lookup), interpreted, in rounds base,
# head, head, base. C1E/C6 disabled for the run. The two benchmark jars are prebuilt and pinned by
# SHA-256 in ~/j1514/SHA256SUMS. Usage:
#   gate151-4.sh <name> <database dir> <queries json> <forks> <threads> [stride]
# A stride n keeps every n-th query of the set. Writes ~/g1514-<name>/ and touches
# ~/g1514-<name>.DONE when finished.
exec < /dev/null
set -u
export JAVA_HOME=${JAVA_HOME:-$HOME/jdk-25.0.4.1+1}
J=$JAVA_HOME/bin/java
NAME=$1
DB=$2
QUERIES=$3
FORKS=$4
THREADS=$5
STRIDE=${6:-1}
O=$HOME/g1514-$NAME
rm -rf "$O" "$O.DONE"
mkdir -p "$O"
(cd "$HOME/j1514" && sha256sum -c SHA256SUMS) > "$O/jars" 2>&1 || { echo "jar check failed" >> "$O/summary"; touch "$O.DONE"; exit 1; }
for s in /sys/devices/system/cpu/cpu[0-9]*/cpuidle/state[0-9]*; do
  case $(cat "$s/name") in C1E|C6) echo 1 | sudo tee "$s/disable" > /dev/null ;; esac
done
grep -H . /sys/devices/system/cpu/cpu0/cpuidle/state*/{name,disable} >> "$O/cpuidle" 2>&1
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
run() { # jar name
  timeout 21600 "$J" --add-modules jdk.incubator.vector -jar "$HOME/j1514/$1.jar" --db "$DB" \
    --queries "$O/q.json" --modes interpreted --threads "$THREADS" --cpus "$THREADS" \
    --forks "$FORKS" --out "$O/$2.json" > "$O/$2.log" 2>&1
  echo "$2 rc=$?" >> "$O/summary"
}
run base base-1
run head head-1
run head head-2
run base base-2
for s in /sys/devices/system/cpu/cpu[0-9]*/cpuidle/state[0-9]*; do
  echo 0 | sudo tee "$s/disable" > /dev/null
done
touch "$O.DONE"
