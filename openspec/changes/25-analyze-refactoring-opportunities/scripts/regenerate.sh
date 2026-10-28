#!/usr/bin/env bash
# Regenerates data/ from a clean directory and compares it with the previous data/ (task 5.1).
# Needs compiled classes: timeout 600s ./gradlew classes testClasses --no-daemon
# The Error Prone probe is not part of this: its timings vary per run (see report.md).
set -euo pipefail

CHANGE="$(cd "$(dirname "$0")/.." && pwd)"
PREVIOUS=/tmp/change25-data-previous
rm -rf "$PREVIOUS"
cp -r "$CHANGE/data" "$PREVIOUS"
rm -rf "$CHANGE/data"
mkdir "$CHANGE/data"
cd "$CHANGE/scripts"
timeout 120s python3 loc.py
timeout 900s python3 type_facts.py
timeout 900s python3 deps.py
timeout 120s python3 large_classes.py
timeout 120s python3 registry.py
timeout 120s python3 inventory.py
timeout 120s python3 sites.py
timeout 120s python3 hand_tables.py
rm -rf "$CHANGE/scripts/__pycache__"
diff -r "$PREVIOUS" "$CHANGE/data" && echo "data/ regenerated identically"
