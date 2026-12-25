package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLeakException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryLimitExceededException;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.testing.NestedTestValues;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.NestedPublication;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.processor.JoinTestPlans.IdSource;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashJoinBuild;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashJoinProbe;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashTable;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultCollector;
import java.lang.foreign.MemorySegment;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The hash-join build sink and probe operator over scripted internal-ID inputs (and 3.4):
 * first-match output of an unflat key in every selection form, every duplicate of a flat key across
 * consecutive batches, multi-key cycle closure, equal offsets in different tables, list payload
 * groups, empty inputs, null keys, build multiplicity, both table variants with one and four
 * workers, the profile counters, steady-state allocation of the build sink and each probe shape,
 * and cleanup after a row-limit, memory-limit, probe, cancellation, or timeout failure. Every run
 * checks that native bytes return to the governor's baseline.
 *
 * <p>Internal-ID vectors have no validity in this runtime ({@code VectorLayout.internalId()} is
 * non-nullable), so a null join key cannot reach the join from a plan; the null-key tests write
 * into the test-only {@link JoinTestPlans#NULLABLE_ID} layout to drive the build and probe null
 * paths.
 */
class HashJoinTest {

  private final MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());

  private static ExecutionOptions options(int threads, boolean direct) {
    return ExecutionOptions.withThreads(threads).withDirectJoin(direct);
  }

  private static long[][] dense(long tableId, int from, int count) {
    long[][] rows = new long[count][];
    for (int i = 0; i < count; i++) {
      rows[i] = JoinTestPlans.id(tableId, from + i);
    }
    return rows;
  }

  private static long[][] repeated(long[] id, int count) {
    long[][] rows = new long[count][];
    for (int i = 0; i < count; i++) {
      rows[i] = id;
    }
    return rows;
  }

  /** Probe batches with absent offsets and equal offsets of another table. */
  private static long[][][] probeBatches() {
    long[][][] batches = new long[4][1500][];
    for (int b = 0; b < 4; b++) {
      for (int j = 0; j < 1500; j++) {
        int n = b * 1500 + j;
        long offset = (n * 3L) % 5000;
        batches[b][j] = JoinTestPlans.id(n % 11 == 0 ? 8 : 7, offset);
      }
    }
    return batches;
  }

  /** The naive join of every build row with every selected probe row, rendered and sorted. */
  private static List<String> expected(
      long[][][] build, long[][][] probe, SelectionForm form, boolean payloads) {
    List<String> rows = new ArrayList<>();
    for (long[][] probeBatch : probe) {
      for (int row = 0; row < probeBatch.length; row++) {
        long[] key = probeBatch[row];
        if (!IdSource.selected(form, row)) {
          continue;
        }
        for (long[][] buildBatch : build) {
          for (long[] other : buildBatch) {
            if (other[0] == key[0] && other[1] == key[1]) {
              rows.add(
                  payloads
                      ? JoinTestPlans.render(key)
                          + "|"
                          + (other[1] * 10 + other[0])
                          + "|v"
                          + other[0]
                          + ":"
                          + other[1]
                      : JoinTestPlans.render(key));
            }
          }
        }
      }
    }
    rows.sort(null);
    return rows;
  }

  /**
   * The bytes a probe copies for the rendered matches {@code key|number|label}: eight per INT64
   * value and the label's bytes plus its four-byte offset per string.
   */
  private static long payloadBytes(List<String> matches) {
    long bytes = 0;
    for (String match : matches) {
      String label = match.substring(match.lastIndexOf('|') + 1);
      bytes += 8 + label.length() + 4;
    }
    return bytes;
  }

  private static long probedKeys(long[][][] probe, SelectionForm form) {
    long count = 0;
    for (long[][] batch : probe) {
      for (int row = 0; row < batch.length; row++) {
        if (IdSource.selected(form, row)) {
          count++;
        }
      }
    }
    return count;
  }

  private static PhysicalPlan singleKey(
      long[][][] build, long[][][] probe, SelectionForm form, boolean flat, boolean payloads) {
    return JoinTestPlans.singleKey(
        List.of(IdSource.of(0, SelectionForm.ALL, payloads, build)),
        IdSource.of(2, form, false, probe),
        flat,
        payloads,
        HashTable.NO_ROW_LIMIT,
        JoinTestPlans.collector());
  }

  private JoinTestPlans.Outcome run(PhysicalPlan plan, ExecutionOptions options) {
    return JoinTestPlans.run(plan, options, governor);
  }

  @Test
  void anUnflatKeyKeepsTheFirstMatchInEverySelectionFormAndBothVariants() {
    long[][][] build = {dense(7, 0, 1000), dense(7, 1000, 1000), dense(7, 2000, 1000)};
    long[][][] probe = probeBatches();
    for (SelectionForm form : SelectionForm.values()) {
      PhysicalPlan plan = singleKey(build, probe, form, false, true);
      List<String> expected = expected(build, probe, form, true);
      assertTrue(expected.size() > 500, form + ": " + expected.size());
      long[] counters = null;
      for (int threads : new int[] {1, 4}) {
        for (boolean direct : new boolean[] {true, false}) {
          JoinTestPlans.Outcome outcome = run(plan, options(threads, direct));
          String label = form + " threads=" + threads + " direct=" + direct;
          assertEquals(expected, outcome.rows(), label);
          QueryProfile profile = outcome.profile();
          assertEquals(direct ? "DIRECT" : "CHAINED", profile.joinVariant(1), label);
          long[] observed = {
            profile.get(QueryProfile.Metric.BUILD_ROWS, 1),
            profile.get(QueryProfile.Metric.PROBE_ROWS, 3),
            profile.get(QueryProfile.Metric.MATCHES, 3),
            profile.get(QueryProfile.Metric.FLATTENED_ROWS, 3)
          };
          assertEquals(3000, observed[0], label);
          assertEquals(probedKeys(probe, form), observed[1], label);
          assertEquals(expected.size(), observed[2], label);
          assertEquals(0, observed[3], "an unflat key flattens nothing: " + label);
          assertEquals(
              payloadBytes(expected),
              profile.get(QueryProfile.Metric.BYTES_COPIED, 3),
              "only build payloads are copied, never a probe column: " + label);
          assertTrue(profile.get(QueryProfile.Metric.JOIN_TABLE_BYTES, 1) > 0, label);
          if (counters == null) {
            counters = observed;
          }
          assertEquals(
              List.of(counters[0], counters[1], counters[2], counters[3]),
              List.of(observed[0], observed[1], observed[2], observed[3]),
              "counters are equal with one and four workers: " + label);
        }
      }
    }
  }

  @Test
  void aFlatKeyEmitsEveryDuplicateAcrossConsecutiveBatches() {
    long[][] second = new long[1260][];
    for (int i = 0; i < 1250; i++) {
      second[i] = JoinTestPlans.id(7, 5);
    }
    for (int i = 0; i < 10; i++) {
      second[1250 + i] = JoinTestPlans.id(7, 6);
    }
    long[][][] build = {repeated(JoinTestPlans.id(7, 5), 1250), second};
    long[][][] probe = {{JoinTestPlans.id(7, 5), JoinTestPlans.id(7, 6), JoinTestPlans.id(7, 9)}};
    PhysicalPlan plan = singleKey(build, probe, SelectionForm.ALL, true, true);
    List<String> expected = expected(build, probe, SelectionForm.ALL, true);
    assertEquals(2510, expected.size());
    long recordedCopies = -1;
    for (int threads : new int[] {1, 4}) {
      for (boolean direct : new boolean[] {true, false}) {
        long before = governor.metrics().snapshot().resultCopyBytes();
        JoinTestPlans.Outcome outcome = run(plan, options(threads, direct));
        long recorded = governor.metrics().snapshot().resultCopyBytes() - before;
        assertEquals(expected, outcome.rows());
        assertEquals("CHAINED", outcome.profile().joinVariant(1), "duplicates force chaining");
        // The probe counts its per-tuple copies locally; closing its states records them all.
        long probeCopied = outcome.profile().get(QueryProfile.Metric.BYTES_COPIED, 4);
        assertTrue(probeCopied > 0);
        assertTrue(recorded >= probeCopied, recorded + " recorded, " + probeCopied + " copied");
        if (recordedCopies < 0) {
          recordedCopies = recorded;
        }
        assertEquals(recordedCopies, recorded, "threads=" + threads + " direct=" + direct);
        assertEquals(2510, outcome.profile().get(QueryProfile.Metric.MATCHES, 4));
        assertEquals(2510, outcome.profile().get(QueryProfile.Metric.FLATTENED_ROWS, 4));
        assertEquals(2510, outcome.profile().get(QueryProfile.Metric.BATCHES, 4));
        assertEquals(3, outcome.profile().get(QueryProfile.Metric.PROBE_ROWS, 4));
      }
    }
  }

  @Test
  void oneDuplicateInADenseSingleTableBuildFallsBackToChainingAndKeepsEveryMatch() {
    long[][][] build = {dense(7, 0, 1000), {JoinTestPlans.id(7, 42)}};
    long[][][] probe = {
      {JoinTestPlans.id(7, 41), JoinTestPlans.id(7, 42), JoinTestPlans.id(7, 43)}
    };
    PhysicalPlan plan = singleKey(build, probe, SelectionForm.ALL, true, true);
    List<String> expected = expected(build, probe, SelectionForm.ALL, true);
    assertEquals(
        List.of("7:41|417|v7:41", "7:42|427|v7:42", "7:42|427|v7:42", "7:43|437|v7:43"), expected);
    for (int threads : new int[] {1, 4}) {
      JoinTestPlans.Outcome outcome = run(plan, options(threads, true));
      assertEquals(expected, outcome.rows(), "threads=" + threads);
      assertEquals("CHAINED", outcome.profile().joinVariant(1), "the duplicate fallback");
      assertEquals(1001, outcome.profile().get(QueryProfile.Metric.BUILD_ROWS, 1));
      assertEquals(4, outcome.profile().get(QueryProfile.Metric.MATCHES, 4));
    }
  }

  @Test
  void nullBuildKeysAreDiscardedAndNullProbeKeysMatchNothing() {
    long[][][] build = {
      {
        JoinTestPlans.id(7, 0),
        null,
        JoinTestPlans.id(7, 2),
        null,
        JoinTestPlans.id(7, 4),
        JoinTestPlans.id(7, 5)
      }
    };
    long[][][] probe = {
      {
        null,
        JoinTestPlans.id(7, 0),
        JoinTestPlans.id(7, 1),
        JoinTestPlans.id(7, 2),
        null,
        JoinTestPlans.id(7, 5)
      }
    };
    List<String> expected = List.of("7:0|7|v7:0", "7:2|27|v7:2", "7:5|57|v7:5");
    for (boolean flat : new boolean[] {false, true}) {
      PhysicalPlan plan = singleKey(build, probe, SelectionForm.ALL, flat, true);
      int join = flat ? 4 : 3;
      for (boolean direct : new boolean[] {true, false}) {
        String label = "flat=" + flat + " direct=" + direct;
        JoinTestPlans.Outcome outcome = run(plan, options(1, direct));
        assertEquals(expected, outcome.rows(), label);
        assertEquals(direct ? "DIRECT" : "CHAINED", outcome.profile().joinVariant(1), label);
        assertEquals(
            4, outcome.profile().get(QueryProfile.Metric.BUILD_ROWS, 1), "nulls not built");
        assertEquals(
            4, outcome.profile().get(QueryProfile.Metric.PROBE_ROWS, join), "nulls not probed");
        assertEquals(3, outcome.profile().get(QueryProfile.Metric.MATCHES, join), label);
      }
    }
  }

  @Test
  void aNullFlatKeyDiscardsItsBuildBatchAndMatchesNothingOnTheProbe() {
    long[][][] buildA = {dense(1, 0, 5), {JoinTestPlans.id(1, 0)}};
    long[][][] buildB = {
      {JoinTestPlans.id(2, 0), null, JoinTestPlans.id(2, 2)}, {JoinTestPlans.id(2, 7)}
    };
    long[][][] probeA = {{JoinTestPlans.id(1, 0), JoinTestPlans.id(1, 1), JoinTestPlans.id(1, 9)}};
    long[][][] probeB = {{null, JoinTestPlans.id(2, 7), JoinTestPlans.id(2, 2)}};
    PhysicalPlan plan =
        JoinTestPlans.twoKeys(
            new IdSource(0, buildA, buildB, SelectionForm.ALL, false, 2),
            new IdSource(3, probeA, probeB, SelectionForm.ALL, false, 1));
    for (boolean direct : new boolean[] {true, false}) {
      JoinTestPlans.Outcome outcome = run(plan, options(1, direct));
      assertEquals(List.of("1:0|2:2", "1:0|2:7", "1:1|2:2"), outcome.rows());
      // Build: 5 unflat keys times the two non-null flat keys, plus (1:0, 2:7).
      assertEquals(11, outcome.profile().get(QueryProfile.Metric.BUILD_ROWS, 2));
      // Probe: three of the nine flattened tuples have a null second key.
      assertEquals(6, outcome.profile().get(QueryProfile.Metric.PROBE_ROWS, 6));
    }
  }

  /** A single-key join whose build batches pass through a multiplicity-setting operator. */
  private static PhysicalPlan multipliedBuild(long[][][] build, long[][][] probe, boolean flat) {
    IdSource source = IdSource.of(0, SelectionForm.ALL, true, build);
    return JoinTestPlans.singleKey(
        List.of(source, JoinTestPlans.multiplicity(1, source, 2)),
        IdSource.of(3, SelectionForm.ALL, false, probe),
        flat,
        true,
        HashTable.NO_ROW_LIMIT,
        JoinTestPlans.collector());
  }

  @Test
  void aBuildMultiplicityAppendsEachTupleThatManyTimes() {
    long[][][] build = {dense(7, 0, 10)};
    long[][][] probe = {{JoinTestPlans.id(7, 3), JoinTestPlans.id(7, 11)}};
    for (boolean direct : new boolean[] {true, false}) {
      JoinTestPlans.Outcome outcome = run(multipliedBuild(build, probe, true), options(1, direct));
      assertEquals(List.of("7:3|37|v7:3", "7:3|37|v7:3"), outcome.rows());
      assertEquals(20, outcome.profile().get(QueryProfile.Metric.BUILD_ROWS, 2));
      assertEquals("CHAINED", outcome.profile().joinVariant(2), "each key is stored twice");
    }
  }

  /**
   * Native {@code HashJoinBuild} appends a tuple once per unit of multiplicity, and native {@code
   * matchUnFlatKey} keeps the first match, so an unflat probe key would silently drop the copies.
   * The unique-key requirement turns that into the duplicate-key diagnostic instead.
   */
  @Test
  void aBuildMultiplicityFailsAJoinThatNeedsUniqueKeys() {
    long[][][] build = {dense(7, 0, 10)};
    long[][][] probe = {{JoinTestPlans.id(7, 3)}};
    for (boolean direct : new boolean[] {true, false}) {
      QueryExecutionException failure =
          assertThrows(
              QueryExecutionException.class,
              () -> run(multipliedBuild(build, probe, false), options(1, direct)));
      assertEquals(QueryExecutionException.JOIN_DUPLICATE_KEY, failure.diagnosticId());
      assertBalanced();
    }
  }

  @Test
  void anUnflatKeyRejectsADuplicateBuildKeyInsteadOfDroppingMatches() {
    long[][][] build = {dense(7, 0, 100), {JoinTestPlans.id(7, 42)}};
    PhysicalPlan plan = singleKey(build, probeBatches(), SelectionForm.ALL, false, false);
    for (boolean direct : new boolean[] {true, false}) {
      QueryExecutionException failure =
          assertThrows(QueryExecutionException.class, () -> run(plan, options(2, direct)));
      assertEquals(QueryExecutionException.JOIN_DUPLICATE_KEY, failure.diagnosticId());
      assertEquals(0, governor.outstandingBytes());
    }
  }

  @Test
  void twoKeysCloseACycleOnlyWhenBothKeysAreEqual() {
    long[][][] buildA = {dense(1, 0, 5), {JoinTestPlans.id(1, 0)}};
    long[][][] buildB = {dense(2, 0, 3), {JoinTestPlans.id(2, 7)}};
    long[][][] probeA = {{JoinTestPlans.id(1, 0), JoinTestPlans.id(1, 1), JoinTestPlans.id(1, 9)}};
    long[][][] probeB = {{JoinTestPlans.id(2, 1), JoinTestPlans.id(2, 7), JoinTestPlans.id(2, 8)}};
    PhysicalPlan plan =
        JoinTestPlans.twoKeys(
            new IdSource(0, buildA, buildB, SelectionForm.ALL, false, 2),
            new IdSource(3, probeA, probeB, SelectionForm.ALL, false, 1));
    for (int threads : new int[] {1, 4}) {
      for (boolean direct : new boolean[] {true, false}) {
        JoinTestPlans.Outcome outcome = run(plan, options(threads, direct));
        // (1:1, 2:7) matches the first key of the build tuple (1:0, 2:7) and the second key of
        // nothing on the same tuple: it closes no cycle.
        assertEquals(List.of("1:0|2:1", "1:0|2:7", "1:1|2:1"), outcome.rows());
        assertEquals("CHAINED", outcome.profile().joinVariant(2), "several keys always chain");
        assertEquals(16, outcome.profile().get(QueryProfile.Metric.BUILD_ROWS, 2));
      }
    }
  }

  /**
   * The build hashes flat keys once per batch and unflat keys through the vector kernels, combined
   * left to right; the probe hashes each flattened tuple's keys. Every arrangement of flat and
   * unflat build keys must agree with the probe, so each closes the same cycles.
   */
  @Test
  void everyFlatAndUnflatBuildKeyArrangementHashesLikeTheProbe() {
    long[][][] buildA = {dense(1, 0, 5), {JoinTestPlans.id(1, 0)}};
    long[][][] buildB = {dense(2, 0, 3), {JoinTestPlans.id(2, 7)}};
    long[][][] probeA = {{JoinTestPlans.id(1, 0), JoinTestPlans.id(1, 1), JoinTestPlans.id(1, 9)}};
    long[][][] probeB = {{JoinTestPlans.id(2, 1), JoinTestPlans.id(2, 7), JoinTestPlans.id(2, 8)}};
    for (JoinTestPlans.BuildKeys arrangement : JoinTestPlans.BuildKeys.values()) {
      int probeId = arrangement == JoinTestPlans.BuildKeys.ALL_FLAT ? 4 : 3;
      PhysicalPlan plan =
          JoinTestPlans.twoKeys(
              arrangement,
              new IdSource(0, buildA, buildB, SelectionForm.ALL, false, 2),
              new IdSource(probeId, probeA, probeB, SelectionForm.ALL, false, 1));
      int sink = probeId - 1;
      for (int threads : new int[] {1, 4}) {
        for (boolean direct : new boolean[] {true, false}) {
          String label = arrangement + ", " + threads + " workers, direct " + direct;
          JoinTestPlans.Outcome outcome = run(plan, options(threads, direct));
          assertEquals(List.of("1:0|2:1", "1:0|2:7", "1:1|2:1"), outcome.rows(), label);
          assertEquals(16, outcome.profile().get(QueryProfile.Metric.BUILD_ROWS, sink), label);
          assertEquals("CHAINED", outcome.profile().joinVariant(sink), label);
        }
      }
    }
  }

  @Test
  void twoKeysOfOneUnflatBuildGroupCombineTheirHashesOverThatGroup() {
    // INDEXED keeps the even rows of each batch: build offsets 0, 2, ..., 598 of table 7.
    long[][][] build = {dense(7, 0, 300), dense(7, 300, 300)};
    long[][][] probe = {
      {
        JoinTestPlans.id(7, 4),
        JoinTestPlans.id(7, 5),
        JoinTestPlans.id(7, 598),
        JoinTestPlans.id(7, 599),
        JoinTestPlans.id(9, 4)
      }
    };
    PhysicalPlan plan =
        JoinTestPlans.sameGroupKeys(
            IdSource.of(0, SelectionForm.INDEXED, false, build),
            IdSource.of(2, SelectionForm.ALL, false, probe));
    for (int threads : new int[] {1, 4}) {
      JoinTestPlans.Outcome outcome = run(plan, options(threads, true));
      assertEquals(List.of("7:4|7:4", "7:598|7:598"), outcome.rows(), threads + " workers");
      assertEquals(300, outcome.profile().get(QueryProfile.Metric.BUILD_ROWS, 1));
      assertEquals("CHAINED", outcome.profile().joinVariant(1), "several keys always chain");
    }
  }

  @Test
  void equalOffsetsInDifferentTablesDoNotMatch() {
    long[][][] build = {{JoinTestPlans.id(7, 1), JoinTestPlans.id(9, 2)}};
    long[][][] probe = {
      {
        JoinTestPlans.id(9, 1),
        JoinTestPlans.id(7, 1),
        JoinTestPlans.id(7, 2),
        JoinTestPlans.id(9, 2)
      }
    };
    for (boolean direct : new boolean[] {true, false}) {
      PhysicalPlan plan = singleKey(build, probe, SelectionForm.ALL, false, false);
      assertEquals(List.of("7:1", "9:2"), run(plan, options(1, direct)).rows());
    }
  }

  @Test
  void anEmptyBuildSideReturnsNothingAndReportsTheProbe() {
    long[][][] build = {new long[0][]};
    PhysicalPlan plan = singleKey(build, probeBatches(), SelectionForm.ALL, false, true);
    JoinTestPlans.Outcome outcome = run(plan, options(4, true));
    assertEquals(List.of(), outcome.rows());
    assertEquals("EMPTY", outcome.profile().joinVariant(1));
    assertEquals(0, outcome.profile().get(QueryProfile.Metric.BUILD_ROWS, 1));
    assertEquals(
        probedKeys(probeBatches(), SelectionForm.ALL),
        outcome.profile().get(QueryProfile.Metric.PROBE_ROWS, 3));
  }

  @Test
  void anEmptyProbeSideReturnsNothingAndReleasesTheBuild() {
    long[][][] build = {dense(7, 0, 1000)};
    PhysicalPlan plan =
        JoinTestPlans.singleKey(
            List.of(IdSource.of(0, SelectionForm.ALL, true, build)),
            new IdSource(2, probeBatches(), null, SelectionForm.ALL, false, 0),
            false,
            true,
            HashTable.NO_ROW_LIMIT,
            JoinTestPlans.collector());
    JoinTestPlans.Outcome outcome = run(plan, options(4, true));
    assertEquals(List.of(), outcome.rows());
    assertEquals(1000, outcome.profile().get(QueryProfile.Metric.BUILD_ROWS, 1));
  }

  @Test
  void listPayloadGroupsAreRestoredAsUnflatGroups() {
    long[][][] keys = {{JoinTestPlans.id(7, 1), JoinTestPlans.id(7, 2)}, {JoinTestPlans.id(7, 1)}};
    long[][][] lists = {dense(9, 1, 3), {JoinTestPlans.id(9, 4)}};
    long[][][] probe = {{JoinTestPlans.id(7, 1), JoinTestPlans.id(7, 2), JoinTestPlans.id(7, 3)}};
    PhysicalPlan plan =
        JoinTestPlans.listPayload(
            new IdSource(0, keys, lists, SelectionForm.ALL, false, 2),
            IdSource.of(2, SelectionForm.ALL, false, probe));
    for (int threads : new int[] {1, 4}) {
      JoinTestPlans.Outcome outcome = run(plan, options(threads, true));
      assertEquals(
          List.of("7:1|9:1", "7:1|9:2", "7:1|9:3", "7:1|9:4", "7:2|9:1", "7:2|9:2", "7:2|9:3"),
          outcome.rows());
      assertEquals(3, outcome.profile().get(QueryProfile.Metric.MATCHES, 4));
      assertEquals(3, outcome.profile().get(QueryProfile.Metric.FLATTENED_ROWS, 4));
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Failure paths: no partial result, every native byte back to the baseline.

  @Test
  void theRowLimitFailsTheQueryAndReleasesEveryBuildBuffer() {
    PhysicalPlan plan =
        JoinTestPlans.singleKey(
            List.of(IdSource.of(0, SelectionForm.ALL, true, dense(7, 0, 10))),
            IdSource.of(2, SelectionForm.ALL, false, dense(7, 0, 10)),
            false,
            true,
            5,
            JoinTestPlans.collector());
    MemoryScope scope = MemoryScope.create("row-limit", ScopeRole.QUERY);
    ExecutionContext context = TestPlans.context(governor, scope, options(2, true));
    try (TaskScheduler scheduler = TaskScheduler.create(2)) {
      QueryExecutionException failure =
          assertThrows(
              QueryExecutionException.class, () -> ResultBatches.execute(scheduler, plan, context));
      assertEquals(QueryExecutionException.JOIN_ROW_LIMIT, failure.diagnosticId());
      JoinTestPlans.assertScopesReleased(scope);
    } finally {
      scope.close();
    }
    assertBalanced();
  }

  /** Every native byte, owner, and lease the governor saw was released exactly once. */
  private void assertBalanced() {
    assertBalanced(governor);
  }

  private static void assertBalanced(MemoryGovernor governor) {
    MemoryMetrics.Snapshot metrics = governor.metrics().snapshot();
    assertEquals(0, governor.outstandingBytes());
    assertTrue(metrics.ownersAllocated() > 0);
    assertEquals(metrics.ownersAllocated(), metrics.ownersReleased(), "owners released once");
    assertEquals(metrics.leasesRetained(), metrics.leasesReleased(), "leases released once");
    assertEquals(0, metrics.ownersOutstanding());
    assertEquals(0, metrics.leasesOutstanding());
  }

  @Test
  void aGovernorLimitBelowTheBuildFailsWithTheMemoryLimitDiagnostic() {
    long[][][] build = new long[25][][];
    for (int b = 0; b < build.length; b++) {
      build[b] = dense(7, b * 2000, 2000);
    }
    MemoryGovernor small = new MemoryGovernor(2L << 20, new MemoryMetrics());
    PhysicalPlan plan = singleKey(build, probeBatches(), SelectionForm.ALL, false, true);
    QueryExecutionException failure = failWithoutLeak(plan, options(2, true), small);
    assertEquals(QueryExecutionException.MEMORY_LIMIT, failure.diagnosticId());
    assertTrue(causedBy(failure, MemoryLimitExceededException.class), failure.toString());
    assertEquals(0, failure.pipelineId(), "the build pipeline failed; no probe batch ran");
    assertBalanced(small);
  }

  /**
   * Runs a plan that must fail and returns its failure, after checking the leak contract: the
   * failure carries no suppressed leak report, every child scope of the query closed with no
   * registered owner or lease, and closing the query scope reports no leak.
   */
  private static QueryExecutionException failWithoutLeak(
      PhysicalPlan plan, ExecutionOptions options, MemoryGovernor governor) {
    MemoryScope scope = MemoryScope.create("failing-join", ScopeRole.QUERY);
    ExecutionContext context = TestPlans.context(governor, scope, options);
    QueryExecutionException failure;
    try (TaskScheduler scheduler = TaskScheduler.create(options.maxThreads())) {
      failure =
          assertThrows(
              QueryExecutionException.class, () -> ResultBatches.execute(scheduler, plan, context));
      assertNoLeakReport(failure);
      JoinTestPlans.assertScopesReleased(scope);
    } finally {
      scope.close();
    }
    return failure;
  }

  private static void assertNoLeakReport(Throwable failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      assertFalse(cause instanceof MemoryLeakException, failure.toString());
      for (Throwable suppressed : cause.getSuppressed()) {
        assertNoLeakReport(suppressed);
      }
    }
  }

  private static boolean causedBy(Throwable failure, Class<? extends Throwable> type) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (type.isInstance(cause)) {
        return true;
      }
    }
    return false;
  }

  @Test
  void aProbeFailureAfterFinalizeReleasesTheJoinTable() {
    long[][][] build = {dense(7, 0, 1000), dense(7, 1000, 1000), dense(7, 2000, 1000)};
    PhysicalPlan plan =
        JoinTestPlans.singleKey(
            List.of(IdSource.of(0, SelectionForm.ALL, true, build)),
            IdSource.of(2, SelectionForm.ALL, false, probeBatches()),
            false,
            true,
            HashTable.NO_ROW_LIMIT,
            (child, id, types, outputs, descriptor) ->
                JoinTestPlans.collector()
                    .create(
                        new TestPlans.FailingOperator(id, child, 3),
                        id + 1,
                        types,
                        outputs,
                        descriptor));
    QueryExecutionException failure = failWithoutLeak(plan, options(4, true), governor);
    assertEquals(QueryExecutionException.FAILED, failure.diagnosticId());
    assertTrue(failure.getCause().getMessage().contains("injected"), failure.toString());
    assertEquals(1, failure.pipelineId(), "the probe pipeline failed after the build finalized");
    assertBalanced();
  }

  /** Passes its first batch, then waits for cancellation before pulling again. */
  private static final class PausingOperator implements PhysicalOperator {
    final int id;
    final PhysicalOperator child;
    final CountDownLatch paused = new CountDownLatch(1);

    PausingOperator(int id, PhysicalOperator child) {
      this.id = id;
      this.child = child;
    }

    @Override
    public int id() {
      return id;
    }

    @Override
    public PhysicalOperatorType type() {
      return PhysicalOperatorType.FILTER;
    }

    @Override
    public List<PhysicalOperator> children() {
      return List.of(child);
    }

    @Override
    public OperatorLocalState createLocalState(WorkerContext worker, OperatorLocalState input) {
      return new StreamingState(id, worker) {
        private int pulls;

        @Override
        public boolean next() {
          if (pulls++ == 1) {
            paused.countDown();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(20);
            while (!worker.execution().isCancelled() && System.nanoTime() < deadline) {
              TestPlans.sleepIgnoringInterrupts(2);
            }
          }
          return input.getNextTuple();
        }
      };
    }

    @Override
    public String describe() {
      return "pauses";
    }
  }

  private PhysicalPlan pausedBuild(PausingOperator pausing) {
    return JoinTestPlans.singleKey(
        List.of(pausing.child, pausing),
        IdSource.of(3, SelectionForm.ALL, false, probeBatches()),
        false,
        true,
        HashTable.NO_ROW_LIMIT,
        JoinTestPlans.collector());
  }

  @Test
  @Timeout(60)
  void cancellationDuringTheBuildReleasesEveryPartialBuffer() throws Exception {
    long[][][] build = new long[16][][];
    for (int b = 0; b < build.length; b++) {
      build[b] = dense(7, b * 2000, 2000);
    }
    PausingOperator pausing =
        new PausingOperator(1, IdSource.of(0, SelectionForm.ALL, true, build));
    PhysicalPlan plan = pausedBuild(pausing);
    ExecutionOptions options = options(4, true);
    MemoryScope scope = MemoryScope.create("cancelled", ScopeRole.QUERY);
    ExecutionContext context = TestPlans.context(governor, scope, options);
    try (TaskScheduler scheduler = TaskScheduler.create(4)) {
      CompletableFuture<Throwable> outcome =
          CompletableFuture.supplyAsync(
              () -> {
                try {
                  ResultBatches.execute(scheduler, plan, context).close();
                  return null;
                } catch (RuntimeException failure) {
                  return failure;
                }
              });
      assertTrue(pausing.paused.await(30, TimeUnit.SECONDS), "the build appended one batch");
      assertTrue(governor.outstandingBytes() > 0, "the partial build holds native bytes");
      context.cancel();
      Throwable failure = outcome.get(30, TimeUnit.SECONDS);
      QueryExecutionException cancelled = assertInstanceOf(QueryExecutionException.class, failure);
      assertEquals(QueryExecutionException.CANCELLED, cancelled.diagnosticId());
      assertNoLeakReport(cancelled);
      JoinTestPlans.assertScopesReleased(scope);
    } finally {
      scope.close();
    }
    assertBalanced();
  }

  @Test
  @Timeout(60)
  void theQueryDeadlineDuringTheBuildReleasesEveryPartialBuffer() {
    long[][][] build = {dense(7, 0, 2000), dense(7, 2000, 2000)};
    PausingOperator pausing =
        new PausingOperator(1, IdSource.of(0, SelectionForm.ALL, true, build));
    ExecutionOptions options =
        new ExecutionOptions(1, Duration.ofMillis(300), Duration.ofSeconds(10));
    assertThrows(
        ExecutionTimeoutException.class,
        () -> JoinTestPlans.run(pausedBuild(pausing), options, governor));
    assertEquals(0, governor.outstandingBytes());
  }

  // ---------------------------------------------------------------------------------------------
  // Steady-state allocation: per probe batch, the documented shell constant and no native buffer.

  /** Runs every pipeline like {@link QueryProcessor}, for plans rooted at a counting sink. */
  private QueryProfile runAll(
      PhysicalPlan plan, ExecutionOptions options, TaskScheduler scheduler) {
    try (MemoryScope scope = MemoryScope.create("budget", ScopeRole.QUERY)) {
      ExecutionContext context = TestPlans.context(governor, scope, options);
      if (plan.root() instanceof ResultCollector collector && collector.isRoot()) {
        ResultBatches.execute(scheduler, plan, context).close();
        return context.profile();
      }
      context.start(plan);
      try {
        for (Pipeline pipeline : plan.pipelines()) {
          new Task(plan, pipeline, context).run(scheduler);
        }
      } finally {
        for (OperatorSharedState state : context.sharedStates()) {
          if (state != null) {
            state.close();
          }
        }
      }
      return context.profile();
    }
  }

  /**
   * Scenarios "Null of every payload form" and "Matched payloads unchanged": a left join's
   * unmatched probe tuples carry a null in every payload form, scalar and nested, with a node or
   * relationship value null as a whole (its own validity bit 0, not a struct of null fields); its
   * matched tuples carry the build row's values and nulls, as for an inner join. Every published
   * validity bitmap has zero bits past the batch's rows. Both table variants.
   */
  @Test
  @Timeout(300)
  void nullOfEveryPayloadForm() {
    long[][] buildRows = dense(7, 0, 12);
    // 23 probe rows, so the result's validity bitmaps have unused tail bits.
    long[][] probeRows = dense(7, 0, 23);
    List<LogicalType> payloadTypes = JoinTestPlans.allPayloadTypes(true);
    List<LogicalType> columnTypes = new ArrayList<>();
    columnTypes.add(LogicalType.INTERNAL_ID);
    columnTypes.addAll(payloadTypes);
    boolean[] nullableIds = new boolean[columnTypes.size()];
    nullableIds[8] = true;
    int scalarColumns = JoinTestPlans.ALL_PAYLOAD_TYPES.size();
    for (boolean direct : new boolean[] {true, false}) {
      String what = "direct=" + direct;
      JoinTestPlans.AllPayloadIdSource build =
          new JoinTestPlans.AllPayloadIdSource(
              0, new long[][][] {buildRows}, SelectionForm.ALL, true, 1, true);
      JoinTestPlans.AllPayloadIdSource probe =
          new JoinTestPlans.AllPayloadIdSource(
              2, oneRowBatches(probeRows), SelectionForm.ALL, false, probeRows.length, true);
      PhysicalPlan plan =
          JoinTestPlans.singleKeyAllPayloads(
              build,
              probe,
              true,
              HashTable.NO_ROW_LIMIT,
              JoinTestPlans.collector(columnTypes, nullableIds),
              true);
      long baseline = governor.outstandingBytes();
      try (MemoryScope scope = MemoryScope.create("left-all-payload-join", ScopeRole.QUERY);
          TaskScheduler scheduler = TaskScheduler.create(1)) {
        ExecutionContext context = TestPlans.context(governor, scope, options(1, direct));
        ResultBatches.Drained table = ResultBatches.execute(scheduler, plan, context);
        try (table) {
          assertEquals(direct ? "DIRECT" : "CHAINED", context.profile().joinVariant(1), what);
          assertEquals(23, table.rowCount(), what);
          boolean[] seen = new boolean[23];
          for (ResultBatch batch : table.batches()) {
            for (int row = 0; row < batch.rowCount(); row++) {
              int at = (int) batch.getInternalId(row, 0).offset();
              assertFalse(seen[at], "duplicate probe tuple " + at);
              seen[at] = true;
              if (at < 12) {
                assertNestedPayload(batch, row, at, scalarColumns, what + " matched " + at);
                continue;
              }
              String miss = what + " offset " + at;
              for (int column = 1; column < batch.columnCount(); column++) {
                assertTrue(batch.isNull(row, column), miss + " column " + column);
              }
              for (int c = scalarColumns + 1; c < batch.columnCount(); c++) {
                VectorView view = batch.nestedView(c);
                assertFalse(view.isValid(row), miss + " nested column " + c + " null as a whole");
                assertNull(NestedTestValues.read(view, row), miss + " nested column " + c);
              }
            }
            assertValidityTailsZero(batch, what);
          }
          for (int at = 0; at < seen.length; at++) {
            assertTrue(seen[at], what + " missing probe tuple " + at);
          }
        }
      }
      assertEquals(baseline, governor.outstandingBytes(), what);
    }
  }

  /** The scalar payloads as {@link #assertPayload}, then each nested payload as built. */
  private static void assertNestedPayload(
      ResultBatch batch, int row, int offset, int scalarColumns, String what) {
    assertScalarPayload(batch, row, offset, what);
    List<Object> expected = JoinTestPlans.nestedPayloads(7, offset);
    for (int k = 0; k < expected.size(); k++) {
      int column = scalarColumns + 1 + k;
      assertEquals(
          expected.get(k),
          NestedTestValues.read(batch.nestedView(column), row),
          what + " nested column " + column);
      assertEquals(expected.get(k) == null, batch.isNull(row, column), what + " column " + column);
    }
  }

  /** {@link #assertPayload} over one result batch. */
  private static void assertScalarPayload(ResultBatch batch, int row, int offset, String what) {
    if (offset % 5 == 0) {
      for (int column = 1; column <= 7; column++) {
        assertTrue(batch.isNull(row, column), what + " column " + column);
      }
    } else {
      assertEquals((byte) (offset * 3), (byte) batch.getLong(row, 1), what);
      assertEquals((short) (offset * 257 - 300), (short) batch.getLong(row, 2), what);
      assertEquals((int) (offset * 100_003 - 5000), (int) batch.getLong(row, 3), what);
      assertEquals(offset * 1_000_000_007L - 7, batch.getLong(row, 4), what);
      java.math.BigInteger expected =
          java.math.BigInteger.valueOf(-offset * 17L + 3)
              .shiftLeft(64)
              .or(new java.math.BigInteger(Long.toUnsignedString(offset * 13L - 5)));
      assertEquals(expected, batch.getBigInteger(row, 5), what);
      assertEquals(offset % 2 == 0, batch.getBoolean(row, 6), what);
      assertEquals(offset % 3 == 0 ? "" : "v7:" + offset, batch.getString(row, 7), what);
    }
    // The internal-ID payload is never null on the build side.
    assertFalse(batch.isNull(row, 8), what);
    assertEquals(7, batch.getInternalId(row, 8).tableId(), what);
    assertEquals(offset + 1000, batch.getInternalId(row, 8).offset(), what);
  }

  /**
   * Every published validity bitmap of {@code batch}, scalar or nested at any level, has zero bits
   * from its row count to the end of its buffer (Arrow polarity: 1 is valid).
   */
  private static void assertValidityTailsZero(ResultBatch batch, String what) {
    ResultBatch.Published published = batch.publish();
    try {
      for (int c = 0; c < published.columns().size(); c++) {
        ResultBatch.PublishedColumn column = published.columns().get(c);
        if (column.validity() != null) {
          MemorySegment bits = column.validity().segment();
          assertZeroBits(bits, 0, bits.byteSize(), published.rows(), what + " column " + c);
        }
        if (column.nodes() == null) {
          continue;
        }
        for (int n = 0; n < column.nodes().size(); n++) {
          NestedPublication.Node node = column.nodes().get(n);
          NestedPublication.Buffer validity = node.buffers().getFirst();
          if (node.layout().form() == VectorLayout.Form.DENSE_UNION || validity.retain() == null) {
            continue;
          }
          org.apache.arrow.memory.ArrowBuf buffer = validity.retain().buffer();
          MemorySegment bytes = MemorySegment.ofArray(new byte[(int) validity.length()]);
          for (long i = 0; i < validity.length(); i++) {
            bytes.set(
                java.lang.foreign.ValueLayout.JAVA_BYTE, i, buffer.getByte(validity.offset() + i));
          }
          assertZeroBits(
              bytes, 0, validity.length(), node.length(), what + " column " + c + " node " + n);
        }
      }
    } finally {
      for (PublicationRetain retain : published.retains()) {
        retain.close();
      }
    }
  }

  private static void assertZeroBits(
      MemorySegment bytes, long offset, long length, long validBits, String what) {
    for (long bit = validBits; bit < length << 3; bit++) {
      int value = bytes.get(java.lang.foreign.ValueLayout.JAVA_BYTE, offset + (bit >>> 3)) & 0xFF;
      assertEquals(0, (value >>> (bit & 7)) & 1, what + ": validity bit " + bit);
    }
  }

  @Test
  @Timeout(300)
  void everyPayloadFormIsCopiedThroughTheUnflatAndFlatProbe() {
    for (boolean flat : new boolean[] {false, true}) {
      long[][] buildRows = dense(7, 0, 12);
      JoinTestPlans.AllPayloadIdSource build =
          new JoinTestPlans.AllPayloadIdSource(
              0, new long[][][] {buildRows}, SelectionForm.ALL, true, 1);
      JoinTestPlans.AllPayloadIdSource probe =
          flat
              ? new JoinTestPlans.AllPayloadIdSource(
                  2, oneRowBatches(buildRows), SelectionForm.ALL, false, buildRows.length)
              : new JoinTestPlans.AllPayloadIdSource(
                  2, new long[][][] {buildRows}, SelectionForm.ALL, false, 1);
      PhysicalPlan plan =
          JoinTestPlans.singleKeyAllPayloads(
              build, probe, flat, HashTable.NO_ROW_LIMIT, JoinTestPlans.collector());
      long baseline = governor.outstandingBytes();
      try (MemoryScope scope = MemoryScope.create("all-payload-join", ScopeRole.QUERY);
          TaskScheduler scheduler = TaskScheduler.create(1)) {
        ExecutionContext context = TestPlans.context(governor, scope, options(1, false));
        ResultBatches.Drained table = ResultBatches.execute(scheduler, plan, context);
        try (table) {
          assertEquals(12, table.rowCount(), "flat=" + flat);
          boolean[] seen = new boolean[12];
          for (long row = 0; row < table.rowCount(); row++) {
            long tableId = table.getInternalId(row, 0).tableId();
            long offset = table.getInternalId(row, 0).offset();
            assertEquals(7, tableId, "flat=" + flat);
            int at = (int) offset;
            assertFalse(seen[at], "duplicate match of offset " + at);
            seen[at] = true;
            assertPayload(table, row, at, "flat=" + flat);
          }
          for (int at = 0; at < seen.length; at++) {
            assertTrue(seen[at], "missing match of offset " + at + " flat=" + flat);
          }
        }
      }
      assertEquals(baseline, governor.outstandingBytes(), "flat=" + flat);
    }
  }

  /**
   * Offset 3 repeats on the build side past one batch of matches and offset 5 a few times. The
   * batched probe passes the matches of one probe tuple in at most one batch per buffer of matches,
   * with every payload form, and equals the probe that passes one match per batch.
   */
  @Test
  @Timeout(300)
  void aBatchedFlatProbeCopiesEveryPayloadFormOfEveryDuplicate() {
    // Two build batches, each within one batch's capacity.
    long[][] first = new long[12 + 1000][];
    System.arraycopy(dense(7, 0, 12), 0, first, 0, 12);
    for (int i = 0; i < 1000; i++) {
      first[12 + i] = JoinTestPlans.id(7, 3);
    }
    long[][] second = new long[1500 + 3][];
    for (int i = 0; i < 1500; i++) {
      second[i] = JoinTestPlans.id(7, 3);
    }
    for (int i = 0; i < 3; i++) {
      second[1500 + i] = JoinTestPlans.id(7, 5);
    }
    long[][] probeRows = dense(7, 0, 15);
    for (boolean batched : new boolean[] {false, true}) {
      String what = "batched=" + batched;
      JoinTestPlans.AllPayloadIdSource build =
          new JoinTestPlans.AllPayloadIdSource(
              0, new long[][][] {first, second}, SelectionForm.ALL, true, 2);
      JoinTestPlans.AllPayloadIdSource probe =
          new JoinTestPlans.AllPayloadIdSource(
              2, new long[][][] {probeRows}, SelectionForm.ALL, false, 1);
      PhysicalPlan plan =
          JoinTestPlans.singleKeyAllPayloads(
              build,
              probe,
              true,
              HashTable.NO_ROW_LIMIT,
              JoinTestPlans.collector(),
              false,
              batched);
      long baseline = governor.outstandingBytes();
      try (MemoryScope scope = MemoryScope.create("batched-all-payload-join", ScopeRole.QUERY);
          TaskScheduler scheduler = TaskScheduler.create(1)) {
        ExecutionContext context = TestPlans.context(governor, scope, options(1, false));
        ResultBatches.Drained table = ResultBatches.execute(scheduler, plan, context);
        try (table) {
          assertEquals(2515, table.rowCount(), what);
          int[] seen = new int[15];
          for (long row = 0; row < table.rowCount(); row++) {
            assertEquals(7, table.getInternalId(row, 0).tableId(), what);
            int at = (int) table.getInternalId(row, 0).offset();
            seen[at]++;
            assertPayload(table, row, at, what);
          }
          for (int at = 0; at < seen.length; at++) {
            int expected = at >= 12 ? 0 : at == 3 ? 2501 : at == 5 ? 4 : 1;
            assertEquals(expected, seen[at], what + " matches of offset " + at);
          }
          QueryProfile profile = context.profile();
          assertEquals(2515, profile.get(QueryProfile.Metric.MATCHES, 4), what);
          assertEquals(15, profile.get(QueryProfile.Metric.PROBE_ROWS, 4), what);
          // Unbatched: one batch per match. Batched: one per probe tuple, two for offset 3.
          assertEquals(batched ? 13 : 2515, profile.get(QueryProfile.Metric.BATCHES, 4), what);
          assertEquals(
              batched ? 0 : 2515, profile.get(QueryProfile.Metric.FLATTENED_ROWS, 4), what);
        }
      }
      assertEquals(baseline, governor.outstandingBytes(), what);
    }
  }

  private static void assertPayload(
      ResultBatches.Drained table, long row, int offset, String what) {
    boolean nullPayload = offset % 5 == 0;
    if (nullPayload) {
      // The internal-ID payload has no null representation (its layout is non-nullable).
      for (int column = 1; column <= 7; column++) {
        assertTrue(table.isNull(row, column), what + " column " + column + " offset " + offset);
      }
      assertEquals(7, table.getInternalId(row, 8).tableId(), what);
      assertEquals(offset + 1000, table.getInternalId(row, 8).offset(), what);
      return;
    }
    assertEquals((byte) (offset * 3), (byte) table.getLong(row, 1), what);
    assertEquals((short) (offset * 257 - 300), (short) table.getLong(row, 2), what);
    assertEquals((int) (offset * 100_003 - 5000), (int) table.getLong(row, 3), what);
    assertEquals(offset * 1_000_000_007L - 7, table.getLong(row, 4), what);
    long low = offset * 13L - 5;
    long high = -offset * 17L + 3;
    java.math.BigInteger expected =
        java.math.BigInteger.valueOf(high)
            .shiftLeft(64)
            .or(new java.math.BigInteger(Long.toUnsignedString(low)));
    assertEquals(expected, table.getBigInteger(row, 5), what);
    assertEquals(offset % 2 == 0, table.getBoolean(row, 6), what);
    assertEquals(offset % 3 == 0 ? "" : "v7:" + offset, table.getString(row, 7), what);
    assertEquals(7, table.getInternalId(row, 8).tableId(), what);
    assertEquals(offset + 1000, table.getInternalId(row, 8).offset(), what);
  }

  private static long[][][] oneRowBatches(long[][] rows) {
    long[][][] batches = new long[rows.length][][];
    for (int i = 0; i < rows.length; i++) {
      batches[i] = new long[][] {rows[i]};
    }
    return batches;
  }

  private PhysicalPlan allPayloadBudgetPlan(boolean flat, int probeBatches) {
    long[][] probe = new long[2048][];
    for (int i = 0; i < probe.length; i++) {
      probe[i] = JoinTestPlans.id(7, (i * 7L) % 2000);
    }
    JoinTestPlans.AllPayloadIdSource build =
        new JoinTestPlans.AllPayloadIdSource(
            0, new long[][][] {dense(7, 0, 2000)}, SelectionForm.ALL, true, 1);
    JoinTestPlans.AllPayloadIdSource probeSource =
        new JoinTestPlans.AllPayloadIdSource(
            2, new long[][][] {probe}, SelectionForm.BITMASK, false, probeBatches);
    return JoinTestPlans.singleKeyAllPayloads(
        build, probeSource, flat, HashTable.NO_ROW_LIMIT, JoinTestPlans.counting());
  }

  /** Every build key repeats four times, so each batched probe tuple emits a batch of four. */
  private PhysicalPlan batchedAllPayloadBudgetPlan(int probeBatches) {
    long[][] buildRows = new long[2000][];
    for (int i = 0; i < buildRows.length; i++) {
      buildRows[i] = JoinTestPlans.id(7, i % 500);
    }
    long[][] probe = new long[64][];
    for (int i = 0; i < probe.length; i++) {
      probe[i] = JoinTestPlans.id(7, (i * 7L) % 500);
    }
    JoinTestPlans.AllPayloadIdSource build =
        new JoinTestPlans.AllPayloadIdSource(
            0, new long[][][] {buildRows}, SelectionForm.ALL, true, 1);
    JoinTestPlans.AllPayloadIdSource probeSource =
        new JoinTestPlans.AllPayloadIdSource(
            2, new long[][][] {probe}, SelectionForm.ALL, false, probeBatches);
    return JoinTestPlans.singleKeyAllPayloads(
        build, probeSource, true, HashTable.NO_ROW_LIMIT, JoinTestPlans.counting(), false, true);
  }

  @Tag("allocation")
  @Test
  @Timeout(300)
  void theBatchedAllPayloadProbeStaysWithinTheShellBudgetPerBatch() {
    long budget = 3 * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES;
    long owners =
        perBatch(
            batchedAllPayloadBudgetPlan(4),
            batchedAllPayloadBudgetPlan(404),
            options(1, false),
            4,
            "batched all payloads",
            budget);
    assertEquals(0, owners, "batched all payloads: no native allocation per batch");
  }

  @Tag("allocation")
  @Test
  @Timeout(300)
  void theAllPayloadProbeStaysWithinTheShellBudgetPerBatch() {
    for (boolean flat : new boolean[] {false, true}) {
      ExecutionOptions options = options(1, false);
      int join = flat ? 4 : 3;
      long budget = 3 * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES;
      long owners =
          perBatch(
              allPayloadBudgetPlan(flat, 4),
              allPayloadBudgetPlan(flat, 404),
              options,
              join,
              "all payloads, flat=" + flat,
              budget);
      assertEquals(0, owners, "all payloads, flat=" + flat + ": no native allocation per batch");
    }
  }

  private PhysicalPlan budgetPlan(boolean flat, int probeBatches) {
    return budgetPlan(flat, probeBatches, false);
  }

  /**
   * A third of the probe keys miss the build side of an inner join. For a left join, half of the
   * selected probe tuples (every third row) match and half are null-extended: the selected rows
   * alternate between an offset inside and one outside the build's dense range.
   */
  private PhysicalPlan budgetPlan(boolean flat, int probeBatches, boolean leftJoin) {
    long[][] probe = new long[2048][];
    for (int i = 0; i < probe.length; i++) {
      long offset = (i * 7L) % 2000;
      probe[i] =
          leftJoin
              ? JoinTestPlans.id(7, (i / 3) % 2 == 0 ? offset : 2000 + offset)
              : JoinTestPlans.id(7, (i * 7L) % 3000);
    }
    return JoinTestPlans.singleKey(
        List.of(IdSource.of(0, SelectionForm.ALL, true, dense(7, 0, 2000))),
        new IdSource(2, new long[][][] {probe}, null, SelectionForm.BITMASK, false, probeBatches),
        flat,
        true,
        HashTable.NO_ROW_LIMIT,
        JoinTestPlans.counting(),
        leftJoin);
  }

  /**
   * Asserts that operator {@code operator} allocates at most {@code budget} heap bytes on the
   * worker thread per extra batch between a short and a long run of the same shape, in steady
   * state, and returns the extra native owners of the long run, which do not depend on the JIT.
   */
  private long perBatch(
      PhysicalPlan few,
      PhysicalPlan many,
      ExecutionOptions options,
      int operator,
      String what,
      long budget) {
    try (TaskScheduler scheduler = TaskScheduler.create(1)) {
      long[] extraOwners = new long[1];
      AllocationBudget.assertSteadyState(
          what,
          budget,
          5,
          () -> {
            long owners = governor.metrics().snapshot().ownersAllocated();
            long before = scheduler.workerAllocatedBytes();
            long fewBatches =
                runAll(few, options, scheduler).get(QueryProfile.Metric.BATCHES, operator);
            long small = scheduler.workerAllocatedBytes() - before;
            long fewOwners = governor.metrics().snapshot().ownersAllocated() - owners;
            owners = governor.metrics().snapshot().ownersAllocated();
            before = scheduler.workerAllocatedBytes();
            QueryProfile profile = runAll(many, options, scheduler);
            long manyBatches = profile.get(QueryProfile.Metric.BATCHES, operator);
            long large = scheduler.workerAllocatedBytes() - before;
            long manyOwners = governor.metrics().snapshot().ownersAllocated() - owners;
            long batches = manyBatches - fewBatches;
            assertTrue(batches >= 200, "batches " + batches);
            extraOwners[0] = manyOwners - fewOwners;
            return Math.max(0, (large - small) / batches);
          });
      return extraOwners[0];
    }
  }

  /**
   * Asserts the probe's heap bytes per extra output batch, the variant, and no native allocation.
   */
  private void assertProbeBudget(boolean flat, boolean direct, String what) {
    // A flat key emits one batch per match, so output batches are counted, not input batches.
    int join = flat ? 4 : 3;
    ExecutionOptions options = options(1, direct);
    try (TaskScheduler scheduler = TaskScheduler.create(1)) {
      assertEquals(
          direct ? "DIRECT" : "CHAINED",
          runAll(budgetPlan(flat, 1), options, scheduler).joinVariant(1));
    }
    long budget = 3 * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES;
    long owners = perBatch(budgetPlan(flat, 4), budgetPlan(flat, 404), options, join, what, budget);
    assertEquals(0, owners, what + ": no native allocation per probe batch");
  }

  @Tag("allocation")
  @Test
  void leftProbeAllocationBudget() {
    // Matched and null-extended output batches alike stay within the shell budget.
    long budget = 3 * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES;
    for (boolean direct : new boolean[] {true, false}) {
      String what = "left join, direct=" + direct;
      try (TaskScheduler scheduler = TaskScheduler.create(1)) {
        // 683 selected probe tuples per batch: 342 match one build tuple, 341 are null-extended.
        QueryProfile profile = runAll(budgetPlan(true, 1, true), options(1, direct), scheduler);
        assertEquals(direct ? "DIRECT" : "CHAINED", profile.joinVariant(1), what);
        assertEquals(342, profile.get(QueryProfile.Metric.MATCHES, 4), what);
        assertEquals(683, profile.get(QueryProfile.Metric.SELECTED_ROWS, 4), what);
      }
      long owners =
          perBatch(
              budgetPlan(true, 4, true),
              budgetPlan(true, 404, true),
              options(1, direct),
              4,
              what,
              budget);
      assertEquals(0, owners, what + ": no native allocation per probe batch");
    }
  }

  /**
   * {@link #budgetPlan} of a flat inner join whose build batches carry multiplicity 3 into a
   * weighted table: each match's batch carries the weight as its multiplicity.
   */
  private PhysicalPlan weightedBudgetPlan(int probeBatches, boolean weighted) {
    long[][] probe = new long[2048][];
    for (int i = 0; i < probe.length; i++) {
      probe[i] = JoinTestPlans.id(7, (i * 7L) % 3000);
    }
    IdSource build = IdSource.of(0, SelectionForm.ALL, true, dense(7, 0, 2000));
    return JoinTestPlans.singleKey(
        List.of(build, JoinTestPlans.multiplicity(1, build, 3)),
        new IdSource(3, new long[][][] {probe}, null, SelectionForm.BITMASK, false, probeBatches),
        true,
        true,
        HashTable.NO_ROW_LIMIT,
        JoinTestPlans.counting(),
        false,
        1,
        weighted);
  }

  @Tag("allocation")
  @Test
  void weightedProbeAllocationBudget() {
    long budget = 3 * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES;
    for (boolean direct : new boolean[] {true, false}) {
      String what = "weighted inner join, direct=" + direct;
      try (TaskScheduler scheduler = TaskScheduler.create(1)) {
        QueryProfile weighted = runAll(weightedBudgetPlan(1, true), options(1, direct), scheduler);
        QueryProfile repeated = runAll(weightedBudgetPlan(1, false), options(1, direct), scheduler);
        assertEquals(direct ? "DIRECT" : "CHAINED", weighted.joinVariant(2), what);
        assertEquals("CHAINED", repeated.joinVariant(2), what + ": copies repeat the keys");
        assertEquals(
            repeated.get(QueryProfile.Metric.OUTPUT_ROWS, 5),
            weighted.get(QueryProfile.Metric.OUTPUT_ROWS, 5),
            what);
        assertEquals(
            3 * weighted.get(QueryProfile.Metric.MATCHES, 5),
            repeated.get(QueryProfile.Metric.MATCHES, 5),
            what + ": one match per weighted entry");
      }
      long owners =
          perBatch(
              weightedBudgetPlan(4, true),
              weightedBudgetPlan(404, true),
              options(1, direct),
              5,
              what,
              budget);
      assertEquals(0, owners, what + ": no native allocation per probe batch");
    }
  }

  /**
   * A mark or count join whose probe tuples alternate between a key inside and one outside the
   * build's dense range; a count build stores each key once.
   */
  private PhysicalPlan markOrCountBudgetPlan(
      boolean flat, int probeBatches, HashJoinProbe.Mode mode) {
    long[][] probe = new long[2048][];
    for (int i = 0; i < probe.length; i++) {
      long offset = (i * 7L) % 2000;
      probe[i] = JoinTestPlans.id(7, (i / 3) % 2 == 0 ? offset : 2000 + offset);
    }
    return JoinTestPlans.singleKeyMarkOrCount(
        List.of(
            IdSource.of(0, SelectionForm.ALL, mode == HashJoinProbe.Mode.COUNT, dense(7, 0, 2000))),
        new IdSource(2, new long[][][] {probe}, null, SelectionForm.BITMASK, false, probeBatches),
        flat,
        mode,
        JoinTestPlans.counting());
  }

  @Tag("allocation")
  @Test
  void markAndCountProbeAllocationBudget() {
    // Matched and unmatched probe tuples alike stay within the shell budget, for the
    // flat and unflat mark probes and the flat count probe.
    long budget = 3 * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES;
    record Shape(boolean flat, HashJoinProbe.Mode mode) {}
    for (Shape shape :
        List.of(
            new Shape(true, HashJoinProbe.Mode.MARK),
            new Shape(false, HashJoinProbe.Mode.MARK),
            new Shape(true, HashJoinProbe.Mode.COUNT))) {
      int join = shape.flat() ? 4 : 3;
      for (boolean direct : new boolean[] {true, false}) {
        String what =
            shape.mode() + (shape.flat() ? " flat" : " unflat") + " join, direct=" + direct;
        try (TaskScheduler scheduler = TaskScheduler.create(1)) {
          // 683 selected probe tuples per batch: 342 match, 341 do not; each is emitted once.
          QueryProfile profile =
              runAll(
                  markOrCountBudgetPlan(shape.flat(), 1, shape.mode()),
                  options(1, direct),
                  scheduler);
          assertEquals(direct ? "DIRECT" : "CHAINED", profile.joinVariant(1), what);
          assertEquals(342, profile.get(QueryProfile.Metric.MATCHES, join), what);
          assertEquals(683, profile.get(QueryProfile.Metric.SELECTED_ROWS, join), what);
        }
        long owners =
            perBatch(
                markOrCountBudgetPlan(shape.flat(), 4, shape.mode()),
                markOrCountBudgetPlan(shape.flat(), 404, shape.mode()),
                options(1, direct),
                join,
                what,
                budget);
        assertEquals(0, owners, what + ": no native allocation per probe batch");
      }
    }
  }

  @Tag("allocation")
  @Test
  void eachProbeShapeStaysWithinTheShellBudgetPerBatch() {
    assertProbeBudget(false, true, "direct");
    assertProbeBudget(false, false, "chained");
    assertProbeBudget(true, false, "flat key, chained");
    assertProbeBudget(true, true, "flat key, direct");
  }

  /**
   * A build of {@code buildBatches} batches of 2048 keys and no probe batch. Repeated keys need a
   * flat probe key, which does not require unique build keys.
   */
  private PhysicalPlan buildBudgetPlan(boolean payloads, int buildBatches) {
    return JoinTestPlans.singleKey(
        List.of(
            new IdSource(
                0,
                new long[][][] {dense(7, 0, 2048)},
                null,
                SelectionForm.ALL,
                payloads,
                buildBatches)),
        new IdSource(2, probeBatches(), null, SelectionForm.ALL, false, 0),
        true,
        payloads,
        HashTable.NO_ROW_LIMIT,
        JoinTestPlans.counting());
  }

  @Tag("allocation")
  @Test
  @Timeout(300)
  void theBuildSinkStaysWithinTheShellBudgetPerBatch() {
    // One partition of chunks growing geometrically up to 2^19 rows: the governor allocates only
    // when the build opens a chunk, so the long run's extra allocations are its extra chunks'
    // owners.
    ExecutionOptions options = options(1, true).withJoinChunkShift(19).withHashPartitionBits(0);
    long budget = 3 * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES;
    long newKeyChunks =
        chunks(buildBudgetPlan(false, 0), options, 204 * 2048L)
            - chunks(buildBudgetPlan(false, 0), options, 4 * 2048L);
    assertTrue(newKeyChunks >= 3, "new chunks: " + newKeyChunks);
    long keys =
        perBatch(
            buildBudgetPlan(false, 4),
            buildBudgetPlan(false, 204),
            options,
            1,
            "keys only",
            budget);
    // Per chunk: one allocation, the entry region with the key's fixed-size buffers.
    assertEquals(newKeyChunks, keys, "native allocations only at chunk boundaries");
    long payloads =
        perBatch(
            buildBudgetPlan(true, 4), buildBudgetPlan(true, 204), options, 1, "payloads", budget);
    // Per chunk, one more: the string payload's bytes. The payloads' fixed-size buffers share the
    // chunk's allocation, and labels fit the string bytes a chunk starts with.
    long newPayloadChunks =
        chunks(buildBudgetPlan(true, 0), options, 204 * 2048L)
            - chunks(buildBudgetPlan(true, 0), options, 4 * 2048L);
    assertEquals(2 * newPayloadChunks, payloads, "native allocations only at chunk boundaries");
  }

  /**
   * A build with a list payload group, under a flat and an unflat key: heap bytes per build tuple
   * stay within the shell budget, and the governor allocates only when the build opens an entry
   * chunk or the list store doubles (list stores grow geometrically).
   */
  @Tag("allocation")
  @Test
  void aListGroupBuildAllocatesOnlyAtChunkAndListStoreGrowth() {
    ExecutionOptions options = options(1, true).withJoinChunkShift(19).withHashPartitionBits(0);
    long budget = 3 * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES;
    for (boolean flat : new boolean[] {true, false}) {
      // A flat key appends one tuple per build row, an unflat key one batch of 64 tuples.
      int few = 4;
      int many = flat ? 40 : 404;
      String label = flat ? "flat key" : "unflat key";
      long owners =
          perBatch(
              listBudgetPlan(flat, few),
              listBudgetPlan(flat, many),
              options,
              flat ? 2 : 1,
              label,
              budget);
      long fewEntries = 64L * few;
      long manyEntries = 64L * many;
      long fewListRows = 3L * (flat ? fewEntries : few);
      long manyListRows = 3L * (flat ? manyEntries : many);
      // Per entry chunk: one allocation, its region with the key's buffers. Per list-store
      // growth: the list column's validity, table-ID, and offset buffers.
      PhysicalPlan shape = listBudgetPlan(flat, 0);
      long expected =
          (chunks(shape, options, manyEntries) - chunks(shape, options, fewEntries))
              + 3 * (growths(manyListRows) - growths(fewListRows));
      assertEquals(expected, owners, label + ": native allocations only at growth points");
    }
  }

  /**
   * The allocations of a hash-table row buffer that reaches {@code rows} rows in small appends: its
   * first capacity of 256 rows, then one per doubling.
   */
  private static long growths(long rows) {
    long allocations = 1;
    for (long capacity = 256; capacity < rows; capacity *= 2) {
      allocations++;
    }
    return allocations;
  }

  /** Batches of 64 build keys of table 7, each with a three-row list group of table 9. */
  private PhysicalPlan listBudgetPlan(boolean flat, int buildBatches) {
    long[][][] keys = {dense(7, 0, 64)};
    long[][][] lists = {dense(9, 0, 3)};
    long[][][] probe = {{JoinTestPlans.id(7, 1), JoinTestPlans.id(7, 70)}};
    return JoinTestPlans.listPayload(
        new IdSource(0, keys, lists, SelectionForm.ALL, false, buildBatches),
        IdSource.of(flat ? 3 : 2, SelectionForm.ALL, false, probe),
        flat);
  }

  /**
   * The chunks one worker of {@code plan}'s join build opens for {@code rows} entries of one
   * partition, by {@link HashTable#nextChunkCapacity} of a table the build creates under {@code
   * options}.
   */
  private static long chunks(PhysicalPlan plan, ExecutionOptions options, long rows) {
    HashJoinBuild build = null;
    for (int id = 0; id < plan.operatorCount(); id++) {
      if (plan.operator(id) instanceof HashJoinBuild candidate) {
        build = candidate;
      }
    }
    MemoryGovernor governor = new MemoryGovernor(Long.MAX_VALUE, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("chunk-model", ScopeRole.QUERY);
        HashTable table =
            (HashTable) build.createSharedState(TestPlans.context(governor, scope, options))) {
      long chunks = 0;
      int capacity = 0;
      for (long held = 0; held < rows; chunks++) {
        capacity = table.nextChunkCapacity(capacity);
        held += capacity;
      }
      return chunks;
    }
  }
}
