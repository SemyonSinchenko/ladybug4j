package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenBackend;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.codegen.StatementStages;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.transaction.Transaction;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Change 136 task 7.3: generated aggregate (with fused arguments), distinct, build, probe and top-k
 * stages allocate no more per extra batch than the interpreted operators' shell budget
 * (query-specific-simd "Sink and probe budgets"), and borrow only: after a successful, a failing
 * and a cancelled execution every lease and owner is released ("Borrow only").
 */
@Timeout(900)
class OperatorStageAllocationTest {

  private static final CodegenBackend INTERPRETED =
      new CodegenBackend(CodegenOptions.defaults().withMode(CodegenOptions.Mode.INTERPRETED));
  private static final CodegenBackend EAGER =
      new CodegenBackend(CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER));

  private static final List<String> QUERIES =
      List.of(
          "MATCH (a:P) RETURN a.grp, count(*), sum(a.id * 3), max(a.id + 1);",
          "MATCH (a:P) RETURN DISTINCT a.grp;",
          "MATCH (a:P) RETURN sum(a.id * 2), count(*);",
          "MATCH (a:P) RETURN a.id ORDER BY a.grp DESC, a.id LIMIT 7;",
          "MATCH (a:P) OPTIONAL MATCH (a)-[:S]->(o:O) RETURN a.grp, count(o.name);");

  /** Nodes {@code P} with {@code n} rows of four groups, a {@code K} cycle and {@code S} edges. */
  private static InMemoryStorage graph(int n) {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "P",
                "id",
                property("id", LogicalTypeId.INT64),
                property("grp", LogicalTypeId.INT64))
            .node(
                "O",
                "id",
                property("id", LogicalTypeId.INT64),
                property("name", LogicalTypeId.STRING))
            .rel("K", "P", "P")
            .rel("S", "P", "O")
            .build();
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog);
    Object[] ids = new Object[n];
    Object[] groups = new Object[n];
    for (int i = 0; i < n; i++) {
      ids[i] = (long) i;
      groups[i] = (long) (i % 4);
    }
    builder.column("P", "id", ids).column("P", "grp", groups);
    builder.column("O", "id", 0L, 1L, 2L).column("O", "name", "o0", "o1", "o2");
    for (int i = 0; i < n; i++) {
      builder.edge("K", i, (i * 7 + 1) % n);
      if (i % 5 == 0) {
        builder.edge("S", i, i % 3);
      }
    }
    return InMemoryStorage.of(builder.build());
  }

  /**
   * A warm execution allocates at most the batch shell budget per plan operator per extra sink
   * batch, eager and interpreted alike, measured as the growth between a small and a five times
   * larger graph of the same shape; eager runs every sink and probe stage generated.
   */
  @Tag(AllocationBudget.TAG)
  @Test
  void generatedSinksAndProbesStayWithinTheShellBudgetPerBatch() {
    InMemoryStorage small = graph(20_000);
    InMemoryStorage large = graph(100_000);
    for (String query : QUERIES) {
      for (CodegenBackend backend : List.of(EAGER, INTERPRETED)) {
        assertBudget(query, backend, small, large);
      }
    }
  }

  private static void assertBudget(
      String query, CodegenBackend backend, InMemoryStorage small, InMemoryStorage large) {
    PhysicalPlan smallPlan = plan(small, query);
    PhysicalPlan largePlan = plan(large, query);
    StatementStages smallStages = backend.prepare(smallPlan);
    StatementStages largeStages = backend.prepare(largePlan);
    if (backend == EAGER) {
      assertGenerated(query, largePlan, largeStages);
    }
    long budget = (long) largePlan.operatorCount() * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES;
    MemoryGovernor governor = new MemoryGovernor(1L << 31, new MemoryMetrics());
    try (TaskScheduler scheduler = TaskScheduler.create(1)) {
      AllocationBudget.assertSteadyState(
          query + " in " + backend.options().mode(),
          budget,
          20,
          () -> {
            long before = scheduler.workerAllocatedBytes();
            QueryProfile smallRun =
                run(small, smallPlan, smallStages, governor, scheduler, false, 1);
            long middle = scheduler.workerAllocatedBytes();
            QueryProfile largeRun =
                run(large, largePlan, largeStages, governor, scheduler, false, 1);
            long after = scheduler.workerAllocatedBytes();
            long extraBatches = batches(largeRun, largePlan) - batches(smallRun, smallPlan);
            assertTrue(extraBatches > 20, "extra sink batches " + extraBatches);
            return Math.max(0, (after - middle) - (middle - before)) / extraBatches;
          });
    } finally {
      governor.close();
    }
  }

  /** Every aggregate, distinct, build, probe and top-k stage of the plan is generated. */
  private static void assertGenerated(String query, PhysicalPlan plan, StatementStages stages) {
    StageBindings bindings = stages.bindingsForExecution();
    int generated = 0;
    for (int id = 0; id < plan.operatorCount(); id++) {
      if (bindings.operatorStageAt(id) != null) {
        generated++;
      }
    }
    assertTrue(generated > 0, () -> query + "\n" + stages.explain());
    assertTrue(!stages.explain().contains("UNSUPPORTED"), () -> query + "\n" + stages.explain());
  }

  /** The plan of {@code query}, its top-k sinks marked by the opt-in rule GeneratedTopK. */
  private static PhysicalPlan plan(InMemoryStorage storage, String query) {
    return InMemoryQueries.map(
        storage,
        InMemoryStatistics.of(storage),
        query,
        ParameterValues.empty(),
        "UTC",
        InMemoryQueries.generatedTopK());
  }

  /** The batches the plan's sinks and probes consumed. */
  private static long batches(QueryProfile profile, PhysicalPlan plan) {
    long batches = 0;
    for (int id = 0; id < plan.operatorCount(); id++) {
      PhysicalOperator operator = plan.operator(id);
      if (operator != null
          && (operator.isSink() || operator.type() == PhysicalOperatorType.HASH_JOIN_PROBE)) {
        batches += profile.get(QueryProfile.Metric.BATCHES, id);
      }
    }
    return batches;
  }

  /**
   * Scenario "Borrow only": a generated execution that succeeds, one that fails in a fused argument
   * and one cancelled before it starts leave no lease or owner outstanding.
   */
  @Test
  void generatedStagesBorrowOnly() {
    InMemoryStorage storage = graph(30_000);
    MemoryGovernor governor = new MemoryGovernor(1L << 31, new MemoryMetrics());
    try (TaskScheduler scheduler = TaskScheduler.create(2)) {
      MemoryMetrics.Snapshot baseline = governor.metrics().snapshot();
      for (String query : QUERIES) {
        PhysicalPlan plan = plan(storage, query);
        run(storage, plan, EAGER.prepare(plan), governor, scheduler, false);
        assertReleased(query, baseline, governor);
        PhysicalPlan cancelled = plan(storage, query);
        assertThrows(
            QueryExecutionException.class,
            () -> run(storage, cancelled, EAGER.prepare(cancelled), governor, scheduler, true));
        assertReleased(query + " cancelled", baseline, governor);
      }
      String failing = "MATCH (a:P) RETURN a.grp, sum(10 / (a.id - 29000));";
      PhysicalPlan plan = plan(storage, failing);
      StatementStages stages = EAGER.prepare(plan);
      assertTrue(stages.explain().contains("fused arguments"), stages::explain);
      QueryExecutionException failure =
          assertThrows(
              QueryExecutionException.class,
              () -> run(storage, plan, stages, governor, scheduler, false));
      assertTrue(
          String.valueOf(failure.getMessage()).contains("Divide by zero"), failure::toString);
      assertReleased(failing, baseline, governor);
    } finally {
      governor.close();
    }
  }

  private static void assertReleased(
      String where, MemoryMetrics.Snapshot baseline, MemoryGovernor governor) {
    MemoryMetrics.Snapshot now = governor.metrics().snapshot();
    assertEquals(baseline.leasesOutstanding(), now.leasesOutstanding(), where + ": leases");
    assertEquals(baseline.ownersOutstanding(), now.ownersOutstanding(), where + ": owners");
  }

  private static QueryProfile run(
      InMemoryStorage source,
      PhysicalPlan plan,
      StatementStages stages,
      MemoryGovernor governor,
      TaskScheduler scheduler,
      boolean cancel) {
    return run(source, plan, stages, governor, scheduler, cancel, 2);
  }

  private static QueryProfile run(
      InMemoryStorage source,
      PhysicalPlan plan,
      StatementStages stages,
      MemoryGovernor governor,
      TaskScheduler scheduler,
      boolean cancel,
      int threads) {
    try (Transaction transaction = source.transaction()) {
      MemoryScope scope = MemoryScope.create("operator stage budget", ScopeRole.QUERY);
      ExecutionContext context =
          ExecutionContext.create(
              transaction,
              governor,
              scope,
              ExecutionOptions.withThreads(threads),
              stages.bindingsForExecution());
      if (cancel) {
        context.cancel();
      }
      ResultBatches.Drained table;
      try {
        table = ResultBatches.execute(scheduler, plan, context);
      } finally {
        scope.close();
      }
      table.close();
      return context.profile();
    }
  }
}
