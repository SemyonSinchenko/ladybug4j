#!/usr/bin/env bash
# Error Prone probe (design D5). Works only on scratch copies exported with
# `git archive HEAD`; it never touches the real tree, its lockfiles, or .git.
#   /tmp/ep-base  : unmodified copy, timed `compileJava` baseline
#   /tmp/ep-probe : copy with net.ltgt.errorprone applied to every Java subproject
# The two checks run as warnings so every module compiles and all findings are
# collected; change 30 would promote them to errors.
set -euo pipefail

REPO="$(cd "$(dirname "$0")/../../../.." && pwd)"
ERROR_PRONE_VERSION=2.51.0
PLUGIN_VERSION=5.1.1
OUT=/tmp/ep-results
GRADLE_FLAGS=(compileJava --no-daemon --no-build-cache --rerun-tasks --dependency-verification=off --console=plain)

rm -rf /tmp/ep-base /tmp/ep-probe "$OUT"
mkdir -p /tmp/ep-base /tmp/ep-probe "$OUT"
git -C "$REPO" archive HEAD | tar -x -C /tmp/ep-base
git -C "$REPO" archive HEAD | tar -x -C /tmp/ep-probe

for copy in /tmp/ep-base /tmp/ep-probe; do
  # Locking would reject the new errorprone configuration; disable it in both copies
  # so the baseline differs from the probe only by the plugin.
  sed -i 's/^\(\s*\)lockAllConfigurations()$/\1\/\/ locking disabled for the probe/' \
    "$copy/build-logic/src/main/kotlin/io/github/semyonsinchenko/buildlogic/DependencyLockingPlugin.kt" \
    "$copy/build-logic/build.gradle.kts"
done

sed -i "0,/^plugins {/s//plugins {\n    id(\"net.ltgt.errorprone\") version \"$PLUGIN_VERSION\" apply false/" \
  /tmp/ep-probe/build.gradle.kts
cat >> /tmp/ep-probe/build.gradle.kts <<EOF

// --- Error Prone probe (change 25, design D5) ---
subprojects {
    plugins.withId("java") {
        apply(plugin = "net.ltgt.errorprone")
        dependencies.add("errorprone", "com.google.errorprone:error_prone_core:$ERROR_PRONE_VERSION")
        tasks.withType<JavaCompile>().configureEach {
            options.compilerArgs.add("-Xmaxwarns")
            options.compilerArgs.add("100000")
            (options as ExtensionAware).extensions.configure<net.ltgt.gradle.errorprone.ErrorProneOptions>("errorprone") {
                disableAllChecks.set(true)
                excludedPaths.set(".*/build/generated.*")
                warn("MissingCasesInEnumSwitch", "UnnecessaryDefaultInEnumSwitch")
            }
        }
    }
}
EOF

run_timed() {
  local copy="$1" name="$2"
  local start end status=0
  start=$(date +%s)
  (cd "$copy" && timeout 900s ./gradlew "${GRADLE_FLAGS[@]}") > "$OUT/$name.log" 2>&1 || status=$?
  end=$(date +%s)
  echo "$name exit=$status seconds=$((end - start))" | tee -a "$OUT/summary.txt"
}

# Warm the Gradle distribution and dependency caches once so the timed runs compare compilation.
(cd /tmp/ep-probe && timeout 900s ./gradlew help --no-daemon --dependency-verification=off --console=plain) \
  > "$OUT/warmup.log" 2>&1 || true
(cd /tmp/ep-base && timeout 900s ./gradlew help --no-daemon --dependency-verification=off --console=plain) \
  >> "$OUT/warmup.log" 2>&1 || true
run_timed /tmp/ep-base baseline
run_timed /tmp/ep-probe probe
grep -E "warning: \[(MissingCasesInEnumSwitch|UnnecessaryDefaultInEnumSwitch)\]" "$OUT/probe.log" \
  | sed "s#/tmp/ep-probe/##" | sort -u > "$OUT/findings.txt" || true
echo "findings=$(wc -l < "$OUT/findings.txt")" | tee -a "$OUT/summary.txt"

# Canary: proves the checks are active, and shows what they do not report
# (a `default` arm that hides missing constants is legal for both checks).
CANARY=/tmp/ep-probe/common/src/main/java/io/github/semyonsinchenko/ladybug4j/common/EpCanary.java
cat > "$CANARY" <<'JAVA'
package io.github.semyonsinchenko.ladybug4j.common;

final class EpCanary {
  enum Color { RED, GREEN, BLUE }

  static int missing(Color color) {
    switch (color) {
      case RED:
        return 1;
      case GREEN:
        return 2;
    }
    return 0;
  }

  static int unnecessary(Color color) {
    switch (color) {
      case RED:
        return 1;
      case GREEN:
        return 2;
      case BLUE:
        return 3;
      default:
        return 0;
    }
  }

  static int hidingDefault(Color color) {
    return switch (color) {
      case RED -> 1;
      default -> 0;
    };
  }
}
JAVA
(cd /tmp/ep-probe && timeout 900s ./gradlew :common:compileJava --no-daemon --dependency-verification=off \
  --console=plain) > "$OUT/canary.log" 2>&1 || true
grep -E "EpCanary.java:[0-9]+: warning: \[" "$OUT/canary.log" | sed "s#/tmp/ep-probe/##" \
  | cut -c1-160 > "$OUT/canary-findings.txt" || true
echo "canary_findings=$(wc -l < "$OUT/canary-findings.txt") (expected 2: lines 7 and 24; line 32 hides BLUE/GREEN unreported)" \
  | tee -a "$OUT/summary.txt"
rm -f "$CANARY"
