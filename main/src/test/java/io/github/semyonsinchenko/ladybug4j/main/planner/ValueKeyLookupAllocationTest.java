package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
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
 * A primary-key lookup keyed by a value of the plan before allocates no heap object per looked-up
 * row: between two inputs of the same plan that differ only in their number of keys, the worker
 * heap grows by less than one object per extra lookup.
 */
@Tag("allocation")
@Timeout(300)
class ValueKeyLookupAllocationTest {

  private static final String QUERY =
      "MATCH (x:Q) WITH x.ref AS s MATCH (a:P {id: s}) RETURN count(a.v)";
  private static final int TARGETS = 20_000;
  // Less than the smallest heap object: no object per looked-up row.
  private static final long BUDGET = 8;

  /** {@code keys} Q nodes referencing P nodes by primary key, one in ten names no P node. */
  private static InMemoryStorage graph(int keys) {
    TestCatalog catalog =
        new TestCatalog()
            .node(
                "P", "id", property("id", LogicalTypeId.INT64), property("v", LogicalTypeId.INT64))
            .node(
                "Q",
                "id",
                property("id", LogicalTypeId.INT64),
                property("ref", LogicalTypeId.INT64));
    Object[] ids = new Object[TARGETS];
    Object[] values = new Object[TARGETS];
    for (int i = 0; i < TARGETS; i++) {
      ids[i] = (long) i;
      values[i] = (long) (i % 7);
    }
    Object[] keyIds = new Object[keys];
    Object[] refs = new Object[keys];
    for (int i = 0; i < keys; i++) {
      keyIds[i] = (long) i;
      refs[i] = i % 10 == 0 ? (long) (TARGETS + i) : (long) ((i * 7919L) % TARGETS);
    }
    return InMemoryStorage.of(
        InMemoryTables.builder(catalog)
            .column("P", "id", ids)
            .column("P", "v", values)
            .column("Q", "id", keyIds)
            .column("Q", "ref", refs)
            .build());
  }

  private static int lookupId(PhysicalPlan plan) {
    for (int id = 0; id < plan.operatorCount(); id++) {
      if (plan.operator(id) != null
          && plan.operator(id).type() == PhysicalOperatorType.QUERY_PRIMARY_KEY_LOOKUP) {
        return id;
      }
    }
    throw new AssertionError("no lookup\n" + plan.explain());
  }

  /** One execution: the worker heap bytes and the rows the lookup produced. */
  private static long[] run(
      InMemoryStorage storage,
      PhysicalPlan plan,
      int lookup,
      TaskScheduler scheduler,
      MemoryGovernor governor) {
    try (Transaction transaction = storage.transaction()) {
      long before = scheduler.workerAllocatedBytes();
      MemoryScope scope = MemoryScope.create("value lookup allocation", ScopeRole.QUERY);
      ExecutionContext context =
          ExecutionContext.create(transaction, governor, scope, ExecutionOptions.withThreads(1));
      try {
        ResultBatches.execute(scheduler, plan, context).close();
      } finally {
        scope.close();
      }
      return new long[] {
        scheduler.workerAllocatedBytes() - before,
        context.profile().get(QueryProfile.Metric.OUTPUT_ROWS, lookup)
      };
    }
  }

  @Test
  void aLookedUpRowAllocatesNoObject() {
    InMemoryStorage few = graph(2_000);
    InMemoryStorage many = graph(20_000);
    PhysicalPlan fewPlan = InMemoryQueries.map(few, InMemoryStatistics.of(few), QUERY);
    PhysicalPlan manyPlan = InMemoryQueries.map(many, InMemoryStatistics.of(many), QUERY);
    assertEquals(fewPlan.explain(), manyPlan.explain(), "one plan shape");
    int lookup = lookupId(fewPlan);
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (TaskScheduler scheduler = TaskScheduler.create(1)) {
      AllocationBudget.assertSteadyState(
          "value-keyed lookup worker heap per extra looked-up row",
          BUDGET,
          5,
          () -> {
            long[] small = run(few, fewPlan, lookup, scheduler, governor);
            long[] large = run(many, manyPlan, lookup, scheduler, governor);
            long rows = large[1] - small[1];
            assertEquals(16_200, rows, "extra lookups that found a node");
            return Math.max(0, (large[0] - small[0]) / rows);
          });
    } finally {
      governor.close();
    }
  }
}
