package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.processor.JoinTestPlans.IdSource;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashJoinProbe;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The mark and count hash-join probes: native {@code getMarkJoinResult} and {@code
 * getCountJoinResult} emit every probe tuple once, with a non-null mark or count, false or zero for
 * a miss, a null key and an empty build side. Every scenario runs over both table variants, 1 and 3
 * workers, and one and the default number of hash partitions; every run checks that native bytes
 * return to the governor's baseline.
 */
class MarkCountHashJoinTest {

  private final MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());

  @AfterEach
  void close() {
    governor.close();
  }

  private static ExecutionOptions options(int threads, boolean direct, boolean onePartition) {
    ExecutionOptions options = ExecutionOptions.withThreads(threads).withDirectJoin(direct);
    return onePartition ? options.withHashPartitionBits(0) : options;
  }

  private static PhysicalPlan plan(
      long[][][] build,
      long[][][] probe,
      boolean flatProbe,
      SelectionForm probeForm,
      HashJoinProbe.Mode mode) {
    return JoinTestPlans.singleKeyMarkOrCount(
        List.of(IdSource.of(0, SelectionForm.ALL, mode == HashJoinProbe.Mode.COUNT, build)),
        IdSource.of(2, probeForm, false, probe),
        flatProbe,
        mode,
        JoinTestPlans.collector());
  }

  /** Every selected probe row once, rendered {@code key|mark} or {@code key|count}. */
  private static List<String> expected(
      long[][][] build, long[][][] probe, SelectionForm probeForm, HashJoinProbe.Mode mode) {
    List<String> rows = new ArrayList<>();
    for (long[][] probeBatch : probe) {
      for (int i = 0; i < probeBatch.length; i++) {
        if (!IdSource.selected(probeForm, i)) {
          continue;
        }
        long[] key = probeBatch[i];
        long count = 0;
        boolean matched = false;
        for (long[][] buildBatch : build) {
          for (long[] other : buildBatch) {
            if (key != null && other != null && other[0] == key[0] && other[1] == key[1]) {
              matched = true;
              // The count build stores each key once, with its number as the count.
              count = other[1] * 10 + other[0];
            }
          }
        }
        String rendered = key == null ? "null" : JoinTestPlans.render(key);
        rows.add(rendered + "|" + (mode == HashJoinProbe.Mode.MARK ? matched : count));
      }
    }
    rows.sort(null);
    return rows;
  }

  private void assertEveryRun(PhysicalPlan plan, List<String> expected, String label) {
    for (int threads : new int[] {1, 3}) {
      for (boolean direct : new boolean[] {true, false}) {
        for (boolean onePartition : new boolean[] {true, false}) {
          JoinTestPlans.Outcome outcome =
              JoinTestPlans.run(plan, options(threads, direct, onePartition), governor);
          assertEquals(
              expected,
              outcome.rows(),
              label
                  + ", threads="
                  + threads
                  + " direct="
                  + direct
                  + " onePartition="
                  + onePartition);
        }
      }
    }
  }

  private void assertJoin(
      long[][][] build, long[][][] probe, boolean flat, HashJoinProbe.Mode mode, String label) {
    assertEveryRun(
        plan(build, probe, flat, SelectionForm.ALL, mode),
        expected(build, probe, SelectionForm.ALL, mode),
        label + " " + mode + (flat ? " flat" : " unflat"));
  }

  private static long[][] repeated(long[] id, int count) {
    long[][] rows = new long[count][];
    for (int i = 0; i < count; i++) {
      rows[i] = id;
    }
    return rows;
  }

  @Test
  void matchedAndUnmatchedProbeTuples() {
    long[][][] build = {repeated(JoinTestPlans.id(7, 5), 3)};
    long[][][] probe = {{JoinTestPlans.id(7, 5), JoinTestPlans.id(7, 6)}};
    assertEquals(
        List.of("7:5|true", "7:6|false"),
        expected(build, probe, SelectionForm.ALL, HashJoinProbe.Mode.MARK));
    assertJoin(build, probe, true, HashJoinProbe.Mode.MARK, "three build matches");
  }

  @Test
  void emptyBuildSideOfAMarkJoin() {
    long[][][] build = {new long[0][]};
    long[][][] probe = {{JoinTestPlans.id(7, 0), JoinTestPlans.id(7, 1)}};
    assertJoin(build, probe, true, HashJoinProbe.Mode.MARK, "empty build");
    assertJoin(build, probe, false, HashJoinProbe.Mode.MARK, "empty build");
  }

  @Test
  void nullProbeKeyOnAMarkJoin() {
    long[][][] build = {{JoinTestPlans.id(7, 0)}};
    long[][][] probe = {{null, JoinTestPlans.id(7, 0), null, JoinTestPlans.id(7, 3)}};
    assertEquals(
        List.of("7:0|true", "7:3|false", "null|false", "null|false"),
        expected(build, probe, SelectionForm.ALL, HashJoinProbe.Mode.MARK));
    assertJoin(build, probe, true, HashJoinProbe.Mode.MARK, "null keys");
    // The unflat probe marks a null key false instead of dropping it.
    assertJoin(build, probe, false, HashJoinProbe.Mode.MARK, "null keys");
  }

  @Test
  void manyProbeTuplesAcrossBatches() {
    long[][] buildRows = new long[1000][];
    long[][] probeRows = new long[2048][];
    for (int i = 0; i < 1000; i++) {
      buildRows[i] = JoinTestPlans.id(7, 2L * i);
    }
    for (int i = 0; i < 2048; i++) {
      probeRows[i] = JoinTestPlans.id(7, i);
    }
    long[][][] build = {buildRows};
    long[][][] probe = {probeRows, probeRows};
    for (HashJoinProbe.Mode mode : List.of(HashJoinProbe.Mode.MARK, HashJoinProbe.Mode.COUNT)) {
      assertJoin(build, probe, true, mode, "alternating");
    }
    assertJoin(build, probe, false, HashJoinProbe.Mode.MARK, "alternating");
  }

  /**
   * Scenario "Unflat mark probe": 2,048 keys under an indexed selection; the selection is unchanged
   * and every selected position is marked.
   */
  @Test
  void unflatMarkProbeKeepsTheSelection() {
    long[][] buildRows = new long[700][];
    long[][] probeRows = new long[2048][];
    for (int i = 0; i < 700; i++) {
      buildRows[i] = JoinTestPlans.id(7, 3L * i);
    }
    for (int i = 0; i < 2048; i++) {
      probeRows[i] = i % 11 == 0 ? null : JoinTestPlans.id(7, i);
    }
    long[][][] build = {buildRows};
    long[][][] probe = {probeRows};
    for (SelectionForm form : SelectionForm.values()) {
      List<String> expected = expected(build, probe, form, HashJoinProbe.Mode.MARK);
      assertEveryRun(
          plan(build, probe, false, form, HashJoinProbe.Mode.MARK), expected, "unflat " + form);
      assertEveryRun(
          plan(build, probe, true, form, HashJoinProbe.Mode.MARK), expected, "flat " + form);
    }
  }

  @Test
  void countedAndUncountedProbeTuples() {
    long[][][] build = {{JoinTestPlans.id(7, 5), JoinTestPlans.id(7, 9)}};
    long[][][] probe = {{JoinTestPlans.id(7, 5), JoinTestPlans.id(7, 6)}};
    assertEquals(
        List.of("7:5|57", "7:6|0"),
        expected(build, probe, SelectionForm.ALL, HashJoinProbe.Mode.COUNT));
    assertJoin(build, probe, true, HashJoinProbe.Mode.COUNT, "counted");
  }

  @Test
  void emptyBuildSideOfACountJoin() {
    long[][][] build = {new long[0][]};
    long[][][] probe = {{JoinTestPlans.id(7, 0), JoinTestPlans.id(7, 1)}};
    assertJoin(build, probe, true, HashJoinProbe.Mode.COUNT, "empty build");
  }

  @Test
  void nullProbeKeyOnACountJoin() {
    long[][][] build = {{JoinTestPlans.id(7, 0)}};
    long[][][] probe = {{null, JoinTestPlans.id(7, 0)}};
    assertEquals(
        List.of("7:0|7", "null|0"),
        expected(build, probe, SelectionForm.ALL, HashJoinProbe.Mode.COUNT));
    assertJoin(build, probe, true, HashJoinProbe.Mode.COUNT, "null key");
  }
}
