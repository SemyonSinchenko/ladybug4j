#!/bin/bash
# Change 151.1 gate (design D6) on one c7i.4xlarge host: the Janino and the ClassFile stage backends
# on one workload, eager mode, in rounds janino, classfile, classfile, janino, plus interpreted once
# as the reference. One worker on one CPU, C1E/C6 disabled for the run. The two benchmark jars are
# prebuilt and pinned by SHA-256 in ~/j151/SHA256SUMS. Usage:
#   gate151-1.sh <tree> <name> <database dir> <queries json> <forks>
# Writes ~/g1511-<name>/ and touches ~/g1511-<name>.DONE when finished.
exec < /dev/null
set -u
export JAVA_HOME=${JAVA_HOME:-$HOME/jdk-25.0.4.1+1}
J=$JAVA_HOME/bin/java
TREE=$1
NAME=$2
DB=$3
QUERIES=$4
FORKS=$5
O=$HOME/g1511-$NAME
rm -rf "$O" "$HOME/g1511-$NAME.DONE"
mkdir -p "$O"
(cd "$HOME/j151" && sha256sum -c SHA256SUMS) > "$O/jars" 2>&1 || { echo "jar check failed" >> "$O/summary"; touch "$HOME/g1511-$NAME.DONE"; exit 1; }
for s in /sys/devices/system/cpu/cpu[0-9]*/cpuidle/state[0-9]*; do
  case $(cat "$s/name") in C1E|C6) echo 1 | sudo tee "$s/disable" > /dev/null ;; esac
done
grep -H . /sys/devices/system/cpu/cpu0/cpuidle/state*/{name,disable} >> "$O/cpuidle" 2>&1
python3 - "$QUERIES" "$O/q.json" >> "$O/summary" <<'PY'
import json, sys
src, out = sys.argv[1:]
d = json.load(open(src))
base = src.rsplit('/', 1)[0] + '/'
qs = [dict(q) for q in d["queries"]]
for q in qs:
    if "path" in q and not q["path"].startswith('/'):
        q["path"] = base + q["path"]
json.dump({k: v for k, v in d.items() if k != "queries"} | {"queries": qs}, open(out, 'w'))
print(len(qs), "queries")
PY
run() { # backend round modes
  timeout 21600 "$J" --add-modules jdk.incubator.vector -jar "$HOME/j151/$1.jar" --db "$DB" \
    --queries "$O/q.json" --modes "$3" --threads 1 --cpus 1 --forks "$FORKS" \
    --out "$O/$1-$2.json" > "$O/$1-$2.log" 2>&1
  echo "$1 $2 rc=$?" >> "$O/summary"
}
run janino 1 interpreted,eager
run classfile 1 eager
run classfile 2 eager
run janino 2 eager
for s in /sys/devices/system/cpu/cpu[0-9]*/cpuidle/state[0-9]*; do
  echo 0 | sudo tee "$s/disable" > /dev/null
done
touch "$HOME/g1511-$NAME.DONE"
