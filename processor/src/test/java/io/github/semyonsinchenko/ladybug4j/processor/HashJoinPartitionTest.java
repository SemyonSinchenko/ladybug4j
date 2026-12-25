package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.processor.JoinTestPlans.IdSource;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashTable;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The hash join on the shared hash table: results independent of the partition count and the worker
 * count, the variant rules, and the 64-bit reference space with its row-limit failure.
 */
class HashJoinPartitionTest {

  private final MemoryGovernor governor = new MemoryGovernor(1L << 31, new MemoryMetrics());

  private static ExecutionOptions options(int threads, int partitionBits, boolean direct) {
    return ExecutionOptions.withThreads(threads)
        .withHashPartitionBits(partitionBits)
        .withDirectJoin(direct);
  }

  private static long[][] dense(long tableId, int from, int count) {
    long[][] rows = new long[count][];
    for (int i = 0; i < count; i++) {
      rows[i] = JoinTestPlans.id(tableId, from + i);
    }
    return rows;
  }

  private static PhysicalPlan singleKey(long[][][] build, long[][][] probe, boolean flat) {
    return JoinTestPlans.singleKey(
        List.of(IdSource.of(0, SelectionForm.ALL, true, build)),
        IdSource.of(2, SelectionForm.ALL, false, probe),
        flat,
        true,
        HashTable.NO_ROW_LIMIT,
        JoinTestPlans.collector());
  }

  private JoinTestPlans.Outcome run(PhysicalPlan plan, ExecutionOptions options) {
    return JoinTestPlans.run(plan, options, governor);
  }

  private void assertBalanced() {
    MemoryMetrics.Snapshot metrics = governor.metrics().snapshot();
    assertEquals(0, governor.outstandingBytes(), "every native byte was released");
    assertEquals(metrics.ownersAllocated(), metrics.ownersReleased(), "owners released once");
    assertEquals(metrics.leasesRetained(), metrics.leasesReleased(), "leases released once");
  }

  @Test
  void oneAndSixteenPartitionsWithOneAndFourWorkersGiveEqualResults() {
    // Unflat key: unique build keys. Flat key: duplicates across batches.
    long[][][] unique = {dense(7, 0, 2000), dense(7, 2000, 2000), dense(7, 6000, 1500)};
    long[][] duplicates = new long[1800][];
    for (int i = 0; i < duplicates.length; i++) {
      duplicates[i] = JoinTestPlans.id(7, i % 600);
    }
    long[][][] repeated = {duplicates, dense(7, 100, 300)};
    long[][][] probe = new long[3][2000][];
    for (int b = 0; b < 3; b++) {
      for (int j = 0; j < 2000; j++) {
        int n = b * 2000 + j;
        probe[b][j] = JoinTestPlans.id(n % 13 == 0 ? 8 : 7, (n * 7L) % 8000);
      }
    }
    long[][][] flatProbe = {probe[0]};
    for (boolean flat : new boolean[] {false, true}) {
      PhysicalPlan plan =
          flat ? singleKey(repeated, flatProbe, true) : singleKey(unique, probe, false);
      List<String> first = null;
      for (int bits : new int[] {0, 4}) {
        for (int threads : new int[] {1, 4}) {
          for (boolean direct : new boolean[] {true, false}) {
            String label = "flat " + flat + ", bits " + bits + ", threads " + threads;
            JoinTestPlans.Outcome outcome = run(plan, options(threads, bits, direct));
            assertTrue(outcome.rows().size() > 500, label + ": " + outcome.rows().size());
            if (first == null) {
              first = outcome.rows();
            }
            assertEquals(first, outcome.rows(), label + ", direct " + direct);
          }
        }
      }
    }
    assertBalanced();
  }

  @Test
  void aDenseTwoKeyBuildNamesTheChainedVariant() {
    long[][][] buildA = {dense(1, 0, 200)};
    long[][][] buildB = {dense(2, 0, 200)};
    long[][][] probeA = {{JoinTestPlans.id(1, 3), JoinTestPlans.id(1, 4)}};
    long[][][] probeB = {{JoinTestPlans.id(2, 3), JoinTestPlans.id(2, 5)}};
    PhysicalPlan plan =
        JoinTestPlans.twoKeys(
            new IdSource(0, buildA, buildB, SelectionForm.ALL, false, 1),
            new IdSource(3, probeA, probeB, SelectionForm.ALL, false, 1));
    for (int bits : new int[] {0, 4}) {
      JoinTestPlans.Outcome outcome = run(plan, options(1, bits, true));
      assertEquals("CHAINED", outcome.profile().joinVariant(2), "bits " + bits);
      assertTrue(outcome.rows().contains("1:3|2:3"), outcome.rows().toString());
    }
    assertBalanced();
  }

  @Test
  void buildReferencesAboveTwoToTheThirtyOneMatchTheirProbeTuples() {
    // One partition of 2^31-row reference chunks: 256 + 512 + 1024 + 2048 rows, so every row past
    // the first chunk has a reference of 2^31 or more.
    long[][][] build = {dense(7, 0, 2000), dense(7, 2000, 2000)};
    long[][][] probe = {dense(7, 0, 2000), dense(7, 2000, 2000), dense(7, 4000, 100)};
    PhysicalPlan plan = singleKey(build, probe, false);
    for (boolean direct : new boolean[] {true, false}) {
      ExecutionOptions options = options(1, 0, direct).withJoinChunkShift(31);
      JoinTestPlans.Outcome outcome = run(plan, options);
      assertEquals(direct ? "DIRECT" : "CHAINED", outcome.profile().joinVariant(1));
      List<String> expected = new ArrayList<>();
      for (int offset = 0; offset < 4000; offset++) {
        long[] key = JoinTestPlans.id(7, offset);
        expected.add(JoinTestPlans.render(key) + "|" + (offset * 10L + 7) + "|v7:" + offset);
      }
      expected.sort(null);
      assertEquals(expected, outcome.rows(), "direct " + direct);
    }
    assertBalanced();
  }

  @Test
  void exceedingTheReferenceSpaceFailsWithTheRowLimitAtBaselineBytes() {
    // Shift 46 leaves four chunks per partition. One worker builds every batch, so the chunk count
    // does not depend on how batches are spread over workers: its four chunks hold between 4096 and
    // 6143 rows, and 8000 rows need a fifth. With two workers, one worker taking every batch fit
    // a smaller build into four chunks when the other worker started late.
    long[][][] build = {
      dense(7, 0, 2000), dense(7, 2000, 2000), dense(7, 4000, 2000), dense(7, 6000, 2000)
    };
    long[][][] probe = {dense(7, 0, 10)};
    PhysicalPlan plan = singleKey(build, probe, false);
    MemoryScope scope = MemoryScope.create("reference-space", ScopeRole.QUERY);
    ExecutionContext context =
        TestPlans.context(governor, scope, options(1, 0, true).withJoinChunkShift(46));
    try (TaskScheduler scheduler = TaskScheduler.create(1)) {
      QueryExecutionException failure =
          assertThrows(
              QueryExecutionException.class, () -> ResultBatches.execute(scheduler, plan, context));
      assertEquals(QueryExecutionException.JOIN_ROW_LIMIT, failure.diagnosticId());
      assertTrue(failure.getMessage().contains("8000 rows"), failure.getMessage());
      JoinTestPlans.assertScopesReleased(scope);
    } finally {
      scope.close();
    }
    assertBalanced();
  }
}
