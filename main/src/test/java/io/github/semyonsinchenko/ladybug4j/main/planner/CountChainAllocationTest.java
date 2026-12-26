package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatches;
import io.github.semyonsinchenko.ladybug4j.processor.TaskScheduler;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.Transaction;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A warmed {@code COUNT_EXTEND_CHAIN} allocates no Java object per edge, and every execution of one
 * prepared plan leases the same count vectors and returns them.
 *
 * <p>Two graphs have the same node tables, so the same count vectors and morsels, and differ only
 * in their edges, eight times as many in the second. The heap difference of a warmed execution is
 * then what the extra edges cost: only the per-batch shells of the storage scan, as extra edges
 * mean extra neighbour batches.
 */
@Timeout(300)
class CountChainAllocationTest {

  private static final int NODES = 3000;
  private static final String QUERY =
      "MATCH (a:A)-[:AB]->(b1:B)-[:R]->(b2:B)-[:R]->(b3:B) RETURN count(*)";

  /** A tree for the opt-in rule {@code CountExtendTrees}: leaf hops from b0, an inner hop to b1. */
  private static final String TREE =
      "MATCH (b0:B)-[:R]->(b1:B), (b0)-[:R]->(b2:B), (a:A)-[:AB]->(b0), (b1)-[:R]->(b3:B)"
          + " RETURN count(*)";

  private static final PassSequence TREES =
      OptimizerRules.only(List.of("CountExtendTrees")).sequence();

  private static InMemoryTables graph(int edgesPerNode) {
    TestCatalog catalog =
        new TestCatalog()
            .node("A", "id", property("id", LogicalTypeId.INT64))
            .node("B", "id", property("id", LogicalTypeId.INT64))
            .rel("AB", "A", "B")
            .rel("R", "B", "B");
    Object[] ids = new Object[NODES];
    for (int i = 0; i < NODES; i++) {
      ids[i] = (long) i;
    }
    InMemoryTables.Builder builder =
        InMemoryTables.builder(catalog).column("A", "id", ids).column("B", "id", ids);
    Random random = new Random(124_6);
    for (int e = 0; e < NODES * edgesPerNode; e++) {
      builder.edge("AB", random.nextInt(NODES), random.nextInt(NODES));
      builder.edge("R", random.nextInt(NODES), random.nextInt(NODES));
    }
    return builder.build();
  }

  /** Worker heap bytes and native owners of each of {@code runs} executions of one plan. */
  private static long[][] measure(InMemoryTables tables, int runs) {
    return measure(tables, runs, QUERY, PassSequence.nativeOrder());
  }

  private static long[][] measure(
      InMemoryTables tables, int runs, String query, PassSequence sequence) {
    InMemoryStorage storage = InMemoryStorage.of(tables);
    PhysicalPlan plan =
        InMemoryQueries.map(
            storage,
            InMemoryStatistics.of(storage),
            query,
            ParameterValues.empty(),
            "UTC",
            sequence);
    boolean chain = false;
    for (var pipeline : plan.pipelines()) {
      for (var operator : pipeline.operators()) {
        chain |= operator.type() == PhysicalOperatorType.COUNT_EXTEND_CHAIN;
      }
    }
    assertTrue(chain, plan.explain());
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    long[][] measured = new long[runs][];
    try (TaskScheduler scheduler = TaskScheduler.create(1);
        Transaction transaction = storage.transaction()) {
      for (int run = 0; run < runs; run++) {
        long owners = governor.metrics().snapshot().ownersAllocated();
        long before = scheduler.workerAllocatedBytes();
        MemoryScope scope = MemoryScope.create("count chain allocation", ScopeRole.QUERY);
        ExecutionContext context =
            ExecutionContext.create(transaction, governor, scope, ExecutionOptions.withThreads(1));
        try {
          ResultBatches.execute(scheduler, plan, context).close();
        } finally {
          scope.close();
        }
        measured[run] =
            new long[] {
              scheduler.workerAllocatedBytes() - before,
              governor.metrics().snapshot().ownersAllocated() - owners
            };
        assertEquals(0, governor.outstandingBytes(), "run " + run);
      }
    } finally {
      governor.close();
    }
    return measured;
  }

  @Test
  @Tag("allocation")
  void warmedExecutionsAllocateNothingPerEdgeAndLeaseTheSameVectors() {
    long[][] few;
    long[][] many;
    try (InMemoryTables tables = graph(1)) {
      few = measure(tables, 30);
    }
    try (InMemoryTables tables = graph(8)) {
      many = measure(tables, 30);
    }
    // Extra edges scanned: AB once and R twice, 7 * NODES more rows each.
    long extraEdges = 3L * 7 * NODES;
    long extraBatches = extraEdges / 2048;
    long fewBytes = minimumOfLast(few, 10, 0);
    long manyBytes = minimumOfLast(many, 10, 0);
    assertTrue(
        manyBytes - fewBytes <= 128 * extraBatches,
        "extra edges cost " + (manyBytes - fewBytes) + " bytes over ~" + extraBatches + " batches");
    // The same vectors and scratch every warmed execution, whatever the edge count.
    for (int run = 10; run < few.length; run++) {
      assertEquals(few[10][1], few[run][1], "owners of run " + run);
      assertEquals(few[10][1], many[run][1], "owners of run " + run + " with more edges");
    }
  }

  /**
   * The tree count reads leaf degrees without neighbour batches and sums the inner hop's targets
   * through them, so extra edges cost no more than the chain's per-batch shells, and every warmed
   * execution leases the same products.
   */
  @Test
  @Tag("allocation")
  void warmedTreeCountsAllocateNothingPerEdgeAndLeaseTheSameVectors() {
    long[][] few;
    long[][] many;
    try (InMemoryTables tables = graph(1)) {
      few = measure(tables, 30, TREE, TREES);
    }
    try (InMemoryTables tables = graph(8)) {
      many = measure(tables, 30, TREE, TREES);
    }
    long extraBatches = 4L * 7 * NODES / 2048;
    long fewBytes = minimumOfLast(few, 10, 0);
    long manyBytes = minimumOfLast(many, 10, 0);
    assertTrue(
        manyBytes - fewBytes <= 128 * extraBatches,
        "extra edges cost " + (manyBytes - fewBytes) + " bytes over ~" + extraBatches + " batches");
    for (int run = 10; run < few.length; run++) {
      assertEquals(few[10][1], few[run][1], "owners of run " + run);
      assertEquals(few[10][1], many[run][1], "owners of run " + run + " with more edges");
    }
  }

  /** A three-hop chain under an inequality of its end nodes, both over {@code B}. */
  private static final String UNEQUAL_ENDS =
      "MATCH (b0:B)-[:R]->(b1:B)-[:R]->(b2:B)-[:R]->(b3:B) WHERE id(b0) <> id(b3) RETURN count(*)";

  /**
   * The equal-ends term copies the first and last hops and scans the middle one by morsels with a
   * stamp array per job: extra edges cost no more than per-batch shells, and every warmed execution
   * leases the same copies and stamps.
   */
  @Test
  @Tag("allocation")
  void warmedUnequalEndCountsAllocateNothingPerEdgeAndLeaseTheSameVectors() {
    long[][] few;
    long[][] many;
    try (InMemoryTables tables = graph(1)) {
      few = measure(tables, 30, UNEQUAL_ENDS, PassSequence.nativeOrder());
    }
    try (InMemoryTables tables = graph(8)) {
      many = measure(tables, 30, UNEQUAL_ENDS, PassSequence.nativeOrder());
    }
    // R read three times for the chain count, twice for the copies and once for the middle scan.
    long extraBatches = 6L * 7 * NODES / 2048;
    long fewBytes = minimumOfLast(few, 10, 0);
    long manyBytes = minimumOfLast(many, 10, 0);
    assertTrue(
        manyBytes - fewBytes <= 128 * extraBatches,
        "extra edges cost " + (manyBytes - fewBytes) + " bytes over ~" + extraBatches + " batches");
    for (int run = 10; run < few.length; run++) {
      assertEquals(few[10][1], few[run][1], "owners of run " + run);
      assertEquals(few[10][1], many[run][1], "owners of run " + run + " with more edges");
    }
  }

  private static long minimumOfLast(long[][] runs, int count, int column) {
    long minimum = Long.MAX_VALUE;
    for (int run = runs.length - count; run < runs.length; run++) {
      minimum = Math.min(minimum, runs[run][column]);
    }
    return minimum;
  }
}
