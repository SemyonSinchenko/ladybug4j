package io.github.semyonsinchenko.ladybug4j.main.scan;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatches;
import io.github.semyonsinchenko.ladybug4j.processor.TaskScheduler;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.Transaction;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A scan that measures and changes the order of its predicates allocates nothing per batch, timed
 * or not: a warmed execution allocates at most a few objects of worker heap per extra scan batch,
 * between two tables of the same shape that differ only in node count, while both executions switch
 * the order.
 */
@Tag("allocation")
@Timeout(300)
class ScanPredicateOrderAllocationTest {

  // A few objects per extra batch: the tolerance of the shared helper, not a per-batch shell.
  private static final long BUDGET = 64;

  private static PhysicalPlan plan(InMemoryStorage storage) {
    return InMemoryQueries.map(
        storage, InMemoryStatistics.of(storage), ScanPredicateOrderQueriesTest.QUERY);
  }

  private static int scan(PhysicalPlan plan) {
    for (int id = 0; id < plan.operatorCount(); id++) {
      PhysicalOperator operator = plan.operator(id);
      if (operator != null && operator.type() == PhysicalOperatorType.SCAN_NODE_TABLE) {
        return id;
      }
    }
    throw new AssertionError("no scan\n" + plan.explain());
  }

  /** One execution: the worker heap bytes, the scan's batches and its order changes. */
  private static long[] run(
      InMemoryStorage storage,
      PhysicalPlan plan,
      int scan,
      TaskScheduler scheduler,
      MemoryGovernor governor) {
    try (Transaction transaction = storage.transaction()) {
      long before = scheduler.workerAllocatedBytes();
      MemoryScope scope = MemoryScope.create("scan predicate order allocation", ScopeRole.QUERY);
      ExecutionContext context =
          ExecutionContext.create(transaction, governor, scope, ExecutionOptions.withThreads(1));
      try {
        ResultBatches.execute(scheduler, plan, context).close();
      } finally {
        scope.close();
      }
      return new long[] {
        scheduler.workerAllocatedBytes() - before,
        context.profile().get(QueryProfile.Metric.BATCHES, scan),
        context.profile().total(QueryProfile.Metric.PREDICATE_ORDER_CHANGES)
      };
    }
  }

  @Test
  void theMeasuredOrderAllocatesNothingPerBatch() {
    InMemoryStorage few = ScanPredicateOrderQueriesTest.storage(600_000);
    InMemoryStorage many = ScanPredicateOrderQueriesTest.storage(1_800_000);
    PhysicalPlan fewPlan = plan(few);
    PhysicalPlan manyPlan = plan(many);
    assertEquals(fewPlan.explain(), manyPlan.explain(), "one plan shape");
    int scan = scan(fewPlan);
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (TaskScheduler scheduler = TaskScheduler.create(1)) {
      AllocationBudget.assertSteadyState(
          "measured scan predicate order worker heap per extra scan batch",
          BUDGET,
          5,
          () -> {
            long[] small = run(few, fewPlan, scan, scheduler, governor);
            long[] large = run(many, manyPlan, scan, scheduler, governor);
            assertTrue(small[2] > 0 && large[2] > 0, "both executions switch the order");
            long batches = large[1] - small[1];
            assertTrue(batches >= 300, "extra scan batches " + batches);
            return Math.max(0, (large[0] - small[0]) / batches);
          });
    } finally {
      governor.close();
    }
  }
}
