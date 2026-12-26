package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatches;
import io.github.semyonsinchenko.ladybug4j.processor.TaskScheduler;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.Transaction;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Intersect "Galloping intersection over sorted lists": a warmed execution of an intersection plan
 * allocates at most the batch-shell budget of worker heap per extra intersect output batch, between
 * two graphs of the same shape that differ only in node count. The larger graph's builds lease more
 * table chunks, so native owners are not compared.
 */
@Tag("allocation")
@Timeout(300)
class IntersectAllocationTest {

  private static final String QUERY =
      "MATCH (a:P)-[:K]->(b:P)-[:K]->(c:P), (a)-[:K]->(c) RETURN count(*)";
  // The batch-shell budget of OperatorLocalState, per extra output batch of the intersect.
  private static final long BUDGET = 1024;

  /** Each node points to the next three, so each closes three triangles. */
  private static InMemoryStorage graph(int nodes) {
    TestCatalog catalog =
        new TestCatalog().node("P", "id", property("id", LogicalTypeId.INT64)).rel("K", "P", "P");
    Object[] ids = new Object[nodes];
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog);
    for (int i = 0; i < nodes; i++) {
      ids[i] = (long) i;
      for (int step = 1; step <= 3; step++) {
        builder.edge("K", i, (i + step) % nodes);
      }
    }
    builder.column("P", "id", ids);
    return InMemoryStorage.of(builder.build());
  }

  private static boolean intersects(LogicalOperator plan) {
    if (plan instanceof LogicalOperator.Intersect) {
      return true;
    }
    for (LogicalOperator child : plan.children()) {
      if (intersects(child)) {
        return true;
      }
    }
    return false;
  }

  /** One execution: the worker heap bytes and the intersect's batches. */
  private static long[] run(
      InMemoryStorage storage,
      PhysicalPlan plan,
      int intersect,
      TaskScheduler scheduler,
      MemoryGovernor governor) {
    try (Transaction transaction = storage.transaction()) {
      long before = scheduler.workerAllocatedBytes();
      MemoryScope scope = MemoryScope.create("intersect allocation", ScopeRole.QUERY);
      ExecutionContext context =
          ExecutionContext.create(transaction, governor, scope, ExecutionOptions.withThreads(1));
      try {
        ResultBatches.execute(scheduler, plan, context).close();
      } finally {
        scope.close();
      }
      return new long[] {
        scheduler.workerAllocatedBytes() - before,
        context.profile().get(QueryProfile.Metric.BATCHES, intersect)
      };
    }
  }

  private static int intersectId(PhysicalPlan plan) {
    for (int id = 0; id < plan.operatorCount(); id++) {
      if (plan.operator(id) != null && plan.operator(id).type() == PhysicalOperatorType.INTERSECT) {
        return id;
      }
    }
    throw new AssertionError("no intersect\n" + plan.explain());
  }

  @Test
  void theIntersectStaysWithinTheShellBudgetPerBatch() {
    InMemoryStorage few = graph(2_000);
    InMemoryStorage many = graph(20_000);
    PhysicalPlan fewPlan =
        InMemoryQueries.mapJoinOrder(
            few, InMemoryStatistics.of(few), QUERY, IntersectAllocationTest::intersects);
    PhysicalPlan manyPlan =
        InMemoryQueries.mapJoinOrder(
            many, InMemoryStatistics.of(many), QUERY, IntersectAllocationTest::intersects);
    assertEquals(fewPlan.explain(), manyPlan.explain(), "one plan shape");
    int intersect = intersectId(fewPlan);
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (TaskScheduler scheduler = TaskScheduler.create(1)) {
      AllocationBudget.assertSteadyState(
          "intersect worker heap per extra output batch",
          BUDGET,
          5,
          () -> {
            long[] small = run(few, fewPlan, intersect, scheduler, governor);
            long[] large = run(many, manyPlan, intersect, scheduler, governor);
            long batches = large[1] - small[1];
            assertTrue(batches >= 200, "extra intersect batches " + batches);
            return Math.max(0, (large[0] - small[0]) / batches);
          });
    } finally {
      governor.close();
    }
  }
}
