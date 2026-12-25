package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.processor.JoinTestPlans.IdSource;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashTable;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

/**
 * The left hash-join probe: native {@code getLeftJoinResult} null-extends every probe tuple without
 * a match, including null keys and an empty build side, keeps the probe multiplicity, and needs
 * both keys of a two-key join to match, over both table variants, 1 and 3 workers, and one and the
 * default number of hash partitions; mapping one with an unflat probe key is a planner invariant
 * violation. Every run checks that native bytes return to the governor's baseline.
 */
class LeftHashJoinTest {

  private final MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());

  @AfterEach
  void close() {
    governor.close();
  }

  /** One hash partition when {@code onePartition}, else the default partition count. */
  private static ExecutionOptions options(int threads, boolean direct, boolean onePartition) {
    ExecutionOptions options = ExecutionOptions.withThreads(threads).withDirectJoin(direct);
    return onePartition ? options.withHashPartitionBits(0) : options;
  }

  private static PhysicalPlan leftJoin(long[][][] build, long[][][] probe) {
    return JoinTestPlans.singleKey(
        List.of(IdSource.of(0, SelectionForm.ALL, true, build)),
        IdSource.of(2, SelectionForm.ALL, false, probe),
        true,
        true,
        HashTable.NO_ROW_LIMIT,
        JoinTestPlans.collector(),
        true);
  }

  /** Every probe row's matches, or one null-extended row, rendered {@code key|number|label}. */
  private static List<String> expected(long[][][] build, long[][][] probe) {
    List<String> rows = new ArrayList<>();
    for (long[][] probeBatch : probe) {
      for (long[] key : probeBatch) {
        boolean matched = false;
        for (long[][] buildBatch : build) {
          for (long[] other : buildBatch) {
            if (key != null && other != null && other[0] == key[0] && other[1] == key[1]) {
              matched = true;
              rows.add(
                  JoinTestPlans.render(key)
                      + "|"
                      + (other[1] * 10 + other[0])
                      + "|v"
                      + other[0]
                      + ":"
                      + other[1]);
            }
          }
        }
        if (!matched) {
          rows.add((key == null ? "null" : JoinTestPlans.render(key)) + "|null|null");
        }
      }
    }
    rows.sort(null);
    return rows;
  }

  private static long[][] repeated(long[] id, int count) {
    long[][] rows = new long[count][];
    for (int i = 0; i < count; i++) {
      rows[i] = id;
    }
    return rows;
  }

  /**
   * Runs {@code plan} with 1 and 3 workers, both table variants, and one and the default number of
   * hash partitions, and asserts every run returns {@code expected}.
   */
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

  private void assertJoin(long[][][] build, long[][][] probe, String label) {
    assertEveryRun(leftJoin(build, probe), expected(build, probe), label);
  }

  @Test
  void unmatchedProbeTupleIsNullExtended() {
    long[][][] build = {{JoinTestPlans.id(7, 0), JoinTestPlans.id(7, 2)}};
    long[][][] probe = {{JoinTestPlans.id(7, 0), JoinTestPlans.id(7, 1), JoinTestPlans.id(8, 2)}};
    assertEquals(List.of("7:0|7|v7:0", "7:1|null|null", "8:2|null|null"), expected(build, probe));
    assertJoin(build, probe, "unmatched");
  }

  @Test
  void matchedProbeTuple() {
    long[][][] build = {repeated(JoinTestPlans.id(7, 5), 3)};
    long[][][] probe = {{JoinTestPlans.id(7, 5)}};
    assertEquals(3, expected(build, probe).size());
    assertJoin(build, probe, "three matches, no null row");
  }

  @Test
  void emptyBuildSideOfALeftJoin() {
    long[][][] build = {new long[0][]};
    long[][][] probe = {{JoinTestPlans.id(7, 0), JoinTestPlans.id(7, 1), null}};
    assertJoin(build, probe, "empty build");
  }

  @Test
  void nullProbeKeyOnALeftJoin() {
    long[][][] build = {{JoinTestPlans.id(7, 0)}};
    long[][][] probe = {{null, JoinTestPlans.id(7, 0), null}};
    assertEquals(List.of("7:0|7|v7:0", "null|null|null", "null|null|null"), expected(build, probe));
    assertJoin(build, probe, "null probe keys");
  }

  @Test
  void manyMatchesAcrossBatches() {
    long[][][] build = {
      repeated(JoinTestPlans.id(7, 5), 1250), repeated(JoinTestPlans.id(7, 5), 1250)
    };
    long[][][] probe = {{JoinTestPlans.id(7, 5), JoinTestPlans.id(7, 6)}};
    List<String> expected = expected(build, probe);
    assertEquals(2501, expected.size());
    assertJoin(build, probe, "more matches than one batch holds");
  }

  @Test
  void alternatingMatchesAndMisses() {
    long[][] buildRows = new long[1000][];
    long[][] probeRows = new long[2000][];
    for (int i = 0; i < 1000; i++) {
      buildRows[i] = JoinTestPlans.id(7, 2L * i);
    }
    for (int i = 0; i < 2000; i++) {
      probeRows[i] = JoinTestPlans.id(7, i);
    }
    assertJoin(new long[][][] {buildRows}, new long[][][] {probeRows}, "alternating");
  }

  /**
   * Scenario "Multiplicity kept": the probe tuples carry multiplicity 3. The unmatched one yields
   * one null-extended tuple, which the collector expands into three rows; the profile counts one
   * selected tuple per probe tuple and three output rows per tuple.
   */
  @Test
  void multiplicityKept() {
    long[][][] build = {{JoinTestPlans.id(7, 0)}};
    long[][][] probe = {{JoinTestPlans.id(7, 9), JoinTestPlans.id(7, 0)}};
    PhysicalPlan plan =
        JoinTestPlans.singleKey(
            List.of(IdSource.of(0, SelectionForm.ALL, true, build)),
            IdSource.of(2, SelectionForm.ALL, false, probe),
            true,
            true,
            HashTable.NO_ROW_LIMIT,
            JoinTestPlans.collector(),
            true,
            3);
    // IDs: build source 0, sink 1, probe source 2, flatten 3, multiplicity 4, probe 5.
    int join = 5;
    List<String> expected =
        List.of(
            "7:0|7|v7:0",
            "7:0|7|v7:0",
            "7:0|7|v7:0",
            "7:9|null|null",
            "7:9|null|null",
            "7:9|null|null");
    assertEveryRun(plan, expected, "multiplicity 3");
    for (boolean direct : new boolean[] {true, false}) {
      QueryProfile profile = JoinTestPlans.run(plan, options(1, direct, false), governor).profile();
      assertEquals(1, profile.get(QueryProfile.Metric.MATCHES, join), "direct=" + direct);
      assertEquals(
          2,
          profile.get(QueryProfile.Metric.SELECTED_ROWS, join),
          "one matched and one null-extended tuple, direct=" + direct);
      assertEquals(
          6,
          profile.get(QueryProfile.Metric.OUTPUT_ROWS, join),
          "each tuple carries multiplicity 3, direct=" + direct);
    }
  }

  /**
   * Scenario "Partial key match": a two-key left join null-extends a probe tuple that equals a
   * build tuple on one key only, and matches one that equals another build tuple on both keys.
   * Build tuples: (1:0, 2:0), (1:1, 2:1), (1:0, 2:5).
   */
  @Test
  void partialKeyMatch() {
    long[][][] buildA = {
      {JoinTestPlans.id(1, 0)}, {JoinTestPlans.id(1, 1)}, {JoinTestPlans.id(1, 0)}
    };
    long[][][] buildB = {
      {JoinTestPlans.id(2, 0)}, {JoinTestPlans.id(2, 1)}, {JoinTestPlans.id(2, 5)}
    };
    long[][][] probeA = {{JoinTestPlans.id(1, 0), JoinTestPlans.id(1, 1)}};
    long[][][] probeB = {{JoinTestPlans.id(2, 0), JoinTestPlans.id(2, 1), JoinTestPlans.id(2, 5)}};
    // a|number|label|b: the payloads come from the build tuple's first key.
    List<String> expected =
        List.of(
            "1:0|1|v1:0|2:0",
            "1:0|1|v1:0|2:5",
            // Equal to (1:0, 2:0) and (1:0, 2:5) on the first key, and to (1:1, 2:1) on the
            // second key only.
            "1:0|null|null|2:1",
            "1:1|11|v1:1|2:1",
            // Equal to (1:1, 2:1) on the first key and (1:0, 2:0) on the second only.
            "1:1|null|null|2:0",
            "1:1|null|null|2:5");
    for (JoinTestPlans.BuildKeys arrangement : JoinTestPlans.BuildKeys.values()) {
      int probeId = arrangement == JoinTestPlans.BuildKeys.ALL_FLAT ? 4 : 3;
      PhysicalPlan plan =
          JoinTestPlans.twoKeysLeft(
              arrangement,
              new IdSource(0, buildA, buildB, SelectionForm.ALL, true, buildA.length),
              new IdSource(probeId, probeA, probeB, SelectionForm.ALL, false, 1));
      assertEveryRun(plan, expected, "two keys, " + arrangement);
    }
  }
}
