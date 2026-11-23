package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.testing.ForkedJvm;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Scenario "Compiled size guard" (change 135.6). Change 135 found slow forks in which C2 compiled
 * {@code HashTable$WorkerPartitions.appendEntries} and {@code Column.resolveDenseRanges} on stack
 * replacement into 62-94 KB of code shaped by the early profile. Their per-entry loops are now
 * methods of their own. In a fresh JVM that runs the guard's small and large input profiles,
 * neither method is compiled on stack replacement, and every C2 version of a loop method stays
 * within {@link #LOOP_BOUND_BYTES}.
 *
 * <p>Recorded on the change's tree: loop methods C2 2-5 KB. The normal C2 version of {@code
 * appendEntries} varies with how much of the row buffers' appends C2 inlines (23-59 KB over four
 * runs, 21-53 KB before the change), so it has no size bound; it is a normal compilation that C2
 * replaces when the profile changes. The tree before the change fails here: {@code appendEntries}
 * C2 OSR 58-65 KB, {@code resolveDenseRanges} OSR versions.
 */
class HotLoopJitTest {

  /** The restructured methods, which keep no per-entry loop and must never be compiled OSR. */
  static final Set<String> RESTRUCTURED =
      Set.of(
          "io.github.semyonsinchenko.ladybug4j.processor.HashTable$WorkerPartitions::appendEntries",
          "io.github.semyonsinchenko.ladybug4j.storage.Column::resolveDenseRanges");

  static final long LOOP_BOUND_BYTES = 16 * 1024;

  private static final String APPEND_ENTRIES =
      "io.github.semyonsinchenko.ladybug4j.processor.HashTable$WorkerPartitions::appendEntries";
  private static final String WRITE_DENSE_RANGES =
      "io.github.semyonsinchenko.ladybug4j.storage.Column::writeDenseRanges";
  private static final int ROUNDS = 1500;
  private static final int LARGE_ROUNDS = 20;

  @Test
  @Timeout(300)
  void restructuredLoopsCompileSmallAndNeverOnStackReplacement() throws Exception {
    ForkedJvm.Outcome outcome =
        ForkedJvm.run(
            HotLoopJitGuard.class,
            List.of("--enable-native-access=ALL-UNNAMED", "--add-modules=jdk.incubator.vector"),
            List.of(
                TestDatabases.benchmark().toString(),
                Integer.toString(ROUNDS),
                BinderFixtures.repositoryRoot()
                    .resolve("fixtures/native-v49/mid-scale/mid-scale-db")
                    .toString(),
                Integer.toString(LARGE_ROUNDS)),
            280);
    assertEquals(0, outcome.exitValue(), outcome.output());
    assertTrue(outcome.output().contains("DONE"), outcome.output());
    Set<String> reachedC2 = new HashSet<>();
    for (String line : outcome.output().lines().toList()) {
      if (!line.startsWith("COMPILED ")) {
        continue;
      }
      String[] fields = line.split(" ");
      String method = fields[1];
      int level = Integer.parseInt(fields[2]);
      boolean osr = Boolean.parseBoolean(fields[3]);
      long codeBytes = Long.parseLong(fields[4]);
      assertFalse(
          osr && RESTRUCTURED.contains(method),
          "on-stack replacement of " + line + "\n" + outcome.output());
      if (level == 4) {
        reachedC2.add(method);
        if (!RESTRUCTURED.contains(method)) {
          assertTrue(codeBytes <= LOOP_BOUND_BYTES, line + "\n" + outcome.output());
        }
      }
    }
    for (String method :
        List.of(
            APPEND_ENTRIES,
            WRITE_DENSE_RANGES,
            "io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateFunction::offerInt64sInArea",
            "io.github.semyonsinchenko.ladybug4j.function.aggregate.AggregateFunction::countStarsInArea",
            "io.github.semyonsinchenko.ladybug4j.function.row.FixedWidthValues::keepLongKeysAtMost")) {
      assertTrue(reachedC2.contains(method), method + " reached C2\n" + outcome.output());
    }
  }
}
