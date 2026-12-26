package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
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
 * A flat-key probe that loads chain heads per flatten run allocates nothing per run: a warmed
 * execution allocates at most a few objects of worker heap per extra run of the innermost flatten
 * below the probe, between two graphs of the same shape that differ only in person count.
 */
@Tag("allocation")
@Timeout(300)
class FlatProbeRunHeadsAllocationTest {

  // A few objects per extra run: the tolerance of the shared helper, not a per-run shell.
  private static final long BUDGET = 64;

  private static PhysicalPlan plan(InMemoryStorage storage) {
    return InMemoryQueries.map(
        storage,
        InMemoryStatistics.of(storage),
        FlatProbeRunHeadsTest.ANTI,
        ParameterValues.empty(),
        "UTC",
        PassSequence.nativeOrder());
  }

  /** The id of the child of the flatten directly below the flat-key probe. */
  private static int runInput(PhysicalPlan plan) {
    for (int id = 0; id < plan.operatorCount(); id++) {
      PhysicalOperator operator = plan.operator(id);
      if (operator != null
          && operator.type() == PhysicalOperatorType.HASH_JOIN_PROBE
          && operator.describe().contains("key=flat")) {
        PhysicalOperator flatten = operator.children().getFirst();
        assertEquals(PhysicalOperatorType.FLATTEN, flatten.type(), plan.explain());
        return flatten.children().getFirst().id();
      }
    }
    throw new AssertionError("no flat-key probe\n" + plan.explain());
  }

  /** One execution: the worker heap bytes and the flatten's input batches, one per run. */
  private static long[] run(
      InMemoryStorage storage,
      PhysicalPlan plan,
      int input,
      TaskScheduler scheduler,
      MemoryGovernor governor) {
    try (Transaction transaction = storage.transaction()) {
      long before = scheduler.workerAllocatedBytes();
      MemoryScope scope = MemoryScope.create("flat probe run heads allocation", ScopeRole.QUERY);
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
  void loadingChainHeadsPerRunAllocatesNothingPerRun() {
    InMemoryStorage few = FlatProbeRunHeadsTest.storage(1_000);
    InMemoryStorage many = FlatProbeRunHeadsTest.storage(5_000);
    PhysicalPlan fewPlan = plan(few);
    PhysicalPlan manyPlan = plan(many);
    assertEquals(fewPlan.explain(), manyPlan.explain(), "one plan shape");
    int input = runInput(fewPlan);
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (TaskScheduler scheduler = TaskScheduler.create(1)) {
      AllocationBudget.assertSteadyState(
          "flat probe worker heap per extra flatten run",
          BUDGET,
          5,
          () -> {
            long[] small = run(few, fewPlan, input, scheduler, governor);
            long[] large = run(many, manyPlan, input, scheduler, governor);
            long runs = large[1] - small[1];
            assertTrue(runs >= 10_000, "extra flatten runs " + runs);
            return Math.max(0, (large[0] - small[0]) / runs);
          });
    } finally {
      governor.close();
    }
  }
}
