package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.processor.JoinTestPlans.IdSource;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashJoinProbe;
import io.github.semyonsinchenko.ladybug4j.processor.join.HashTable;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * A weighted hash-join build (id-hash-join spec "Weighted join builds") stores each build tuple
 * once with its batch multiplicity as a weight, and a flat-key probe emits each match with the
 * probe tuple's multiplicity times the match's weight. Every probe mode returns the rows of the
 * same plan whose build stores one entry per unit of multiplicity: inner with and without a probe
 * multiplicity, left with unmatched probe tuples, mark and count, in both table variants at one and
 * four workers. With one worker the weighted table holds fewer bytes.
 */
class WeightedJoinBuildTest {

  private final MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());

  private static ExecutionOptions options(int threads, boolean direct) {
    return ExecutionOptions.withThreads(threads).withDirectJoin(direct);
  }

  /** Build batches of table 7: batch {@code b} holds offsets {@code [b * 40, b * 40 + 60)}. */
  private static long[][][] build() {
    long[][][] batches = new long[6][60][];
    for (int b = 0; b < batches.length; b++) {
      for (int i = 0; i < 60; i++) {
        batches[b][i] = JoinTestPlans.id(7, b * 40L + i);
      }
    }
    return batches;
  }

  /** Probe batches: every third offset up to 330, some absent from the build. */
  private static long[][][] probe() {
    long[][][] batches = new long[2][60][];
    for (int b = 0; b < batches.length; b++) {
      for (int i = 0; i < 60; i++) {
        batches[b][i] = JoinTestPlans.id(7, (b * 60L + i) * 3 % 330);
      }
    }
    return batches;
  }

  /**
   * An operator that gives build batch {@code b}, whose first key has offset {@code b * 40}, the
   * multiplicity {@code 1 + b % 3}, so equal tuples of different batches carry different weights
   * whichever worker reads the batch.
   */
  private static PhysicalOperator varyingMultiplicity(int id, PhysicalOperator child) {
    return new PhysicalOperator() {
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
          @Override
          public boolean next() {
            if (!input.getNextTuple()) {
              return false;
            }
            long first = worker.chunk(0).vector(0).view().offsetAt(0);
            worker.resultSet().setMultiplicity(1 + first / 40 % 3);
            return true;
          }
        };
      }

      @Override
      public String describe() {
        return "varying multiplicity";
      }
    };
  }

  private static List<PhysicalOperator> buildChain(boolean payloads) {
    IdSource source = IdSource.of(0, SelectionForm.ALL, payloads, build());
    return List.of(source, varyingMultiplicity(1, source));
  }

  private static PhysicalPlan innerOrLeft(boolean left, long probeMultiplicity, boolean weighted) {
    return JoinTestPlans.singleKey(
        buildChain(true),
        IdSource.of(3, SelectionForm.ALL, false, probe()),
        true,
        true,
        HashTable.NO_ROW_LIMIT,
        JoinTestPlans.collector(),
        left,
        probeMultiplicity,
        weighted);
  }

  private void assertSameRows(
      java.util.function.Function<Boolean, PhysicalPlan> plan, int buildId, String label) {
    for (int threads : new int[] {1, 4}) {
      for (boolean direct : new boolean[] {true, false}) {
        String where = label + " threads=" + threads + " direct=" + direct;
        JoinTestPlans.Outcome repeated =
            JoinTestPlans.run(plan.apply(false), options(threads, direct), governor);
        JoinTestPlans.Outcome weighted =
            JoinTestPlans.run(plan.apply(true), options(threads, direct), governor);
        assertTrue(repeated.rows().size() > 100, where + ": " + repeated.rows().size());
        assertEquals(repeated.rows(), weighted.rows(), where);
        assertEquals(
            repeated.profile().get(QueryProfile.Metric.BUILD_ROWS, buildId),
            weighted.profile().get(QueryProfile.Metric.BUILD_ROWS, buildId),
            where);
        long repeatedBytes = repeated.profile().get(QueryProfile.Metric.JOIN_TABLE_BYTES, buildId);
        long weightedBytes = weighted.profile().get(QueryProfile.Metric.JOIN_TABLE_BYTES, buildId);
        // With several workers, chunk granularity outweighs a table this small.
        assertTrue(
            threads > 1 || weightedBytes < repeatedBytes,
            where + ": " + weightedBytes + " vs " + repeatedBytes);
      }
    }
    assertEquals(0, governor.outstandingBytes());
  }

  @Test
  void anInnerJoinRepeatsEachMatchByItsWeight() {
    assertSameRows(weighted -> innerOrLeft(false, 1, weighted), 2, "inner");
  }

  @Test
  void aProbeMultiplicityMultipliesTheWeight() {
    assertSameRows(weighted -> innerOrLeft(false, 3, weighted), 2, "inner x3");
  }

  @Test
  void aLeftJoinNullExtendsUnmatchedTuplesOnce() {
    assertSameRows(weighted -> innerOrLeft(true, 2, weighted), 2, "left x2");
  }

  @Test
  void markAndCountJoinsReturnTheRepeatedRows() {
    for (HashJoinProbe.Mode mode :
        new HashJoinProbe.Mode[] {HashJoinProbe.Mode.MARK, HashJoinProbe.Mode.COUNT}) {
      assertSameRows(
          weighted ->
              JoinTestPlans.singleKeyMarkOrCount(
                  buildChain(mode == HashJoinProbe.Mode.COUNT),
                  IdSource.of(3, SelectionForm.ALL, false, probe()),
                  true,
                  mode,
                  JoinTestPlans.collector(),
                  weighted),
          2,
          mode.name());
    }
  }

  @Test
  void batchedMatchesEmitOneBatchPerRunOfEqualWeight() {
    assertSameRows(
        weighted ->
            JoinTestPlans.batchedSingleKey(
                buildChain(true), IdSource.of(3, SelectionForm.ALL, false, probe()), weighted),
        2,
        "batched");
  }

  @Test
  void onlyAFlatKeyHashJoinBuildStoresWeights() {
    IllegalArgumentException failure =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                JoinTestPlans.singleKey(
                    buildChain(true),
                    IdSource.of(3, SelectionForm.ALL, false, probe()),
                    false,
                    true,
                    HashTable.NO_ROW_LIMIT,
                    JoinTestPlans.collector(),
                    false,
                    1,
                    true));
    assertTrue(failure.getMessage().contains("flat-key"), failure.getMessage());
  }
}
