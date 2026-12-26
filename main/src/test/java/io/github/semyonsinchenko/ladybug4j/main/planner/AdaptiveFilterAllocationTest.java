package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules;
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
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The adaptive filter of the opt-in rule {@code AdaptiveConjunctOrder} allocates nothing per batch,
 * sampled or not: a warmed execution allocates at most a few objects of worker heap per extra input
 * batch of the filter, between two graphs of the same shape that differ only in account count.
 */
@Tag("allocation")
@Timeout(300)
class AdaptiveFilterAllocationTest {

  // A few objects per extra input batch: the tolerance of the shared helper, not a per-batch shell.
  private static final long BUDGET = 64;

  private static PhysicalPlan plan(InMemoryStorage storage) {
    return InMemoryQueries.map(
        storage,
        InMemoryStatistics.of(storage),
        AdaptiveConjunctOrderTest.PAIRS,
        ParameterValues.empty(),
        "UTC",
        OptimizerRules.only(List.of("AdaptiveConjunctOrder")).sequence());
  }

  /** The id of the adaptive filter's child, whose output batches are the filter's input. */
  private static int filterInput(PhysicalPlan plan) {
    for (int id = 0; id < plan.operatorCount(); id++) {
      PhysicalOperator operator = plan.operator(id);
      if (operator != null
          && operator.type() == PhysicalOperatorType.FILTER
          && operator.describe().endsWith("adaptiveOrder")) {
        return operator.children().getFirst().id();
      }
    }
    throw new AssertionError("no adaptive filter\n" + plan.explain());
  }

  /** One execution: the worker heap bytes and the filter's input batches. */
  private static long[] run(
      InMemoryStorage storage,
      PhysicalPlan plan,
      int input,
      TaskScheduler scheduler,
      MemoryGovernor governor) {
    try (Transaction transaction = storage.transaction()) {
      long before = scheduler.workerAllocatedBytes();
      MemoryScope scope = MemoryScope.create("adaptive filter allocation", ScopeRole.QUERY);
      ExecutionContext context =
          ExecutionContext.create(transaction, governor, scope, ExecutionOptions.withThreads(1));
      try {
        ResultBatches.execute(scheduler, plan, context).close();
      } finally {
        scope.close();
      }
      return new long[] {
        scheduler.workerAllocatedBytes() - before,
        context.profile().get(QueryProfile.Metric.BATCHES, input)
      };
    }
  }

  @Test
  void theAdaptiveFilterAllocatesNothingPerBatch() {
    InMemoryStorage few = AdaptiveConjunctOrderTest.storage(1_000);
    InMemoryStorage many = AdaptiveConjunctOrderTest.storage(5_000);
    PhysicalPlan fewPlan = plan(few);
    PhysicalPlan manyPlan = plan(many);
    assertEquals(fewPlan.explain(), manyPlan.explain(), "one plan shape");
    int input = filterInput(fewPlan);
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (TaskScheduler scheduler = TaskScheduler.create(1)) {
      AllocationBudget.assertSteadyState(
          "adaptive filter worker heap per extra input batch",
          BUDGET,
          5,
          () -> {
            long[] small = run(few, fewPlan, input, scheduler, governor);
            long[] large = run(many, manyPlan, input, scheduler, governor);
            long batches = large[1] - small[1];
            assertTrue(batches >= 10_000, "extra filter input batches " + batches);
            return Math.max(0, (large[0] - small[0]) / batches);
          });
    } finally {
      governor.close();
    }
  }
}
