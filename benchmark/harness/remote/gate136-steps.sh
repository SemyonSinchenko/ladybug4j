#!/bin/bash
# Change 136 task 1.4 on one c7i.4xlarge host: the interpreted aggregate update JMH cases
# (GroupedAggregateBenchmark, OneEntryMinMaxBenchmark, smoke preset) on the HEAD tree and on the
# change tree, alternated base, head, base, head, each pinned to CPU 2, C1E/C6 disabled for the run.
# Usage:
#   gate136-steps.sh <base tree> <head tree> [preset] [params]
# The optional preset (default smoke) and JMH params (for example 'kind=COUNT_STAR') narrow a rerun.
# Writes ~/g136-steps/ and touches ~/g136-steps.DONE when finished.
exec < /dev/null
set -u
export JAVA_HOME=${JAVA_HOME:-$HOME/jdk-25.0.4.1+1}
O=$HOME/g136-steps
rm -rf "$O" "$O.DONE"
mkdir -p "$O"
for s in /sys/devices/system/cpu/cpu[0-9]*/cpuidle/state[0-9]*; do
  case $(cat "$s/name") in C1E|C6) echo 1 | sudo tee "$s/disable" > /dev/null ;; esac
done
grep -H . /sys/devices/system/cpu/cpu0/cpuidle/state*/{name,disable} >> "$O/cpuidle" 2>&1
for round in 1 2; do
  for side in base head; do
    tree=$1
    [ "$side" = head ] && tree=$2
    (cd "$tree" && timeout 5400 taskset -c 2 ./gradlew --no-daemon jmh -Ppreset="${3:-smoke}" \
      -Pinclude='(GroupedAggregateBenchmark|OneEntryMinMaxBenchmark)' \
      ${4:+-Pparams="$4"} > "$O/$side-$round.log" 2>&1)
    echo "$side-$round rc=$? load=$(cut -d' ' -f1 /proc/loadavg)" >> "$O/summary"
  done
done
for s in /sys/devices/system/cpu/cpu[0-9]*/cpuidle/state[0-9]*; do
  echo 0 | sudo tee "$s/disable" > /dev/null
done
touch "$O.DONE"
