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
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.Transaction;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * A probe on value keys allocates nothing per probe row: a warmed execution allocates at most a few
 * objects of worker heap per extra probe row between two graphs that differ only in person count,
 * for a fixed-width and a variable-width key, through an optional leg (LEFT) and an existential
 * subquery (MARK).
 */
@Tag("allocation")
@Timeout(300)
class ValueKeyedProbeAllocationTest {

  // A few objects per extra probe row: the tolerance of the shared helper, not a per-row shell.
  private static final long BUDGET = 64;

  private static InMemoryStorage storage(int people) {
    TestCatalog schema =
        new TestCatalog()
            .node(
                "P",
                "id",
                property("id", LogicalTypeId.INT64),
                property("grp", LogicalTypeId.INT64),
                property("name", LogicalTypeId.STRING));
    Object[] ids = new Object[people];
    Object[] groups = new Object[people];
    Object[] names = new Object[people];
    for (int i = 0; i < people; i++) {
      ids[i] = (long) i;
      groups[i] = (long) (i % 4);
      names[i] = "name-" + (i % 4);
    }
    InMemoryTables.Builder tables =
        InMemoryTables.builder(schema)
            .column("P", "id", ids)
            .column("P", "grp", groups)
            .column("P", "name", names);
    return InMemoryStorage.of(tables.build());
  }

  private static PhysicalPlan plan(InMemoryStorage storage, String query) {
    return InMemoryQueries.map(
        storage,
        InMemoryStatistics.of(storage),
        query,
        ParameterValues.empty(),
        "UTC",
        PassSequence.nativeOrder());
  }

  private static int probe(PhysicalPlan plan) {
    for (int id = 0; id < plan.operatorCount(); id++) {
      PhysicalOperator operator = plan.operator(id);
      if (operator != null && operator.type() == PhysicalOperatorType.HASH_JOIN_PROBE) {
        return id;
      }
    }
    throw new AssertionError("no hash join probe\n" + plan.explain());
  }

  /** One execution: the worker heap bytes and the probe's input rows. */
  private static long[] run(
      InMemoryStorage storage,
      PhysicalPlan plan,
      int probe,
      TaskScheduler scheduler,
      MemoryGovernor governor) {
    try (Transaction transaction = storage.transaction()) {
      long before = scheduler.workerAllocatedBytes();
      MemoryScope scope = MemoryScope.create("value-keyed probe allocation", ScopeRole.QUERY);
      ExecutionContext context =
          ExecutionContext.create(transaction, governor, scope, ExecutionOptions.withThreads(1));
      try {
        ResultBatches.execute(scheduler, plan, context).close();
      } finally {
        scope.close();
      }
      return new long[] {
        scheduler.workerAllocatedBytes() - before,
        context.profile().get(QueryProfile.Metric.PROBE_ROWS, probe)
      };
    }
  }

  @ParameterizedTest
  @ValueSource(
      strings = {
        "MATCH (a:P) OPTIONAL MATCH (b:P) WHERE b.grp = a.grp AND b.id < 4 RETURN count(b)",
        "MATCH (a:P) OPTIONAL MATCH (b:P) WHERE b.name = a.name AND b.id < 4 RETURN count(b)",
        "MATCH (a:P) WHERE EXISTS { MATCH (b:P) WHERE b.grp = a.grp AND b.id < 2 }"
            + " RETURN count(*)",
        "MATCH (a:P) WHERE EXISTS { MATCH (b:P) WHERE b.name = a.name AND b.id < 2 }"
            + " RETURN count(*)"
      })
  void probingValueKeysAllocatesNothingPerProbeRow(String query) {
    InMemoryStorage few = storage(2_000);
    InMemoryStorage many = storage(10_000);
    PhysicalPlan fewPlan = plan(few, query);
    PhysicalPlan manyPlan = plan(many, query);
    assertEquals(fewPlan.explain(), manyPlan.explain(), "one plan shape");
    int probe = probe(fewPlan);
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (TaskScheduler scheduler = TaskScheduler.create(1)) {
      AllocationBudget.assertSteadyState(
          "value-keyed probe worker heap per extra probe row",
          BUDGET,
          5,
          () -> {
            long[] small = run(few, fewPlan, probe, scheduler, governor);
            long[] large = run(many, manyPlan, probe, scheduler, governor);
            long rows = large[1] - small[1];
            assertTrue(rows >= 8_000, "extra probe rows " + rows);
            return Math.max(0, (large[0] - small[0]) / rows);
          });
    } finally {
      governor.close();
    }
  }
}
