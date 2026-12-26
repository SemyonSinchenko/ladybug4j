package io.github.semyonsinchenko.ladybug4j.main.with;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.parser.Parser;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionContext;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalMapper;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.Pipeline;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatches;
import io.github.semyonsinchenko.ladybug4j.processor.TaskScheduler;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.Transaction;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Scenario "Warm carried batches": a carried projection with a filter, followed by a correlated
 * join, adds per steady-state batch no worker heap beyond the batch shell budget of the operators
 * its plan contains. The query aggregates, so streamed result batches stay out of the measurement.
 */
@Timeout(300)
class WithAllocationTest {

  private static final int N = 400_000;
  private static InMemoryTables tables;
  private static InMemoryStorage storage;

  /** Person {@code i} with {@code grp = i % 4} knows person {@code i + 1}. */
  @BeforeAll
  static void createTables() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "P",
                "id",
                property("id", LogicalTypeId.INT64),
                property("grp", LogicalTypeId.INT64))
            .rel("K", "P", "P")
            .build();
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog);
    Object[] ids = new Object[N];
    Object[] groups = new Object[N];
    for (int i = 0; i < N; i++) {
      ids[i] = (long) i;
      groups[i] = (long) (i % 4);
    }
    builder.column("P", "id", ids).column("P", "grp", groups);
    for (int i = 0; i < N; i++) {
      builder.edge("K", i, (i + 1) % N);
    }
    tables = builder.build();
    storage = InMemoryStorage.of(tables);
  }

  @AfterAll
  static void closeTables() {
    tables.close();
  }

  private static String query(int sources) {
    return "MATCH (a:P) WHERE a.id < "
        + sources
        + " WITH a, a.grp AS g WHERE g < 3 MATCH (a)-[:K]->(b:P) RETURN COUNT(*), SUM(g)";
  }

  /** Worker heap bytes, probe batches and operators of the last of {@code runs} runs. */
  private static long[] measure(String query, int runs) {
    // Without statistics the optimizer keeps the reference join order and plans no probe-to-build
    // semi mask, so both sizes run the same operators; with statistics only the smaller one would
    // add a probe-side accumulate.
    BoundStatement bound =
        Binder.bind(
            Parser.parseQuery(query).getFirst(),
            storage.catalog(),
            FunctionRegistry.builtIn(),
            TestConstants.evaluator());
    LogicalPlan optimized =
        Optimizer.optimize(bound, Planner.plan(bound), Optional.empty(), 1L).plan();
    PhysicalPlan plan = PhysicalMapper.map(optimized, storage.view());
    MemoryGovernor governor = new MemoryGovernor(1L << 32, new MemoryMetrics());
    try (TaskScheduler scheduler = TaskScheduler.create(1);
        Transaction transaction = storage.transaction()) {
      long bytes = 0;
      long batches = 0;
      for (int run = 0; run < runs; run++) {
        MemoryScope scope = MemoryScope.create("with allocation", ScopeRole.QUERY);
        ExecutionContext context =
            ExecutionContext.create(transaction, governor, scope, ExecutionOptions.withThreads(1));
        long before = scheduler.workerAllocatedBytes();
        try {
          ResultBatches.execute(scheduler, plan, context).close();
        } finally {
          scope.close();
        }
        bytes = scheduler.workerAllocatedBytes() - before;
        batches = probeBatches(plan, context.profile());
      }
      return new long[] {bytes, batches, operatorCount(plan)};
    } finally {
      governor.close();
    }
  }

  private static long probeBatches(PhysicalPlan plan, QueryProfile profile) {
    long batches = 0;
    for (int operator = 0; operator < plan.operatorCount(); operator++) {
      if (plan.operator(operator).type() == PhysicalOperatorType.HASH_JOIN_PROBE) {
        batches += profile.get(QueryProfile.Metric.BATCHES, operator);
      }
    }
    return batches;
  }

  private static int operatorCount(PhysicalPlan plan) {
    Map<PhysicalOperator, Boolean> seen = new IdentityHashMap<>();
    for (Pipeline pipeline : plan.pipelines()) {
      for (PhysicalOperator operator : pipeline.operators()) {
        seen.put(operator, Boolean.TRUE);
      }
    }
    return seen.size();
  }

  /**
   * The same query over 40,000 and 400,000 sources: the difference cancels per-query costs, leaving
   * the heap of the extra carried batches, which stays within the batch shell budget of the plan's
   * operators.
   */
  @Test
  @Tag("allocation")
  void warmCarriedBatchesStayWithinTheShellBudget() {
    // Warms the JIT for the shape.
    measure(query(N), 6);
    long[] few = measure(query(N / 10), 3);
    long[] many = measure(query(N), 3);
    long batches = many[1] - few[1];
    long bytes = many[0] - few[0];
    assertTrue(batches >= 64, "extra probe batches " + batches);
    long perBatch = Math.max(0, bytes) / batches;
    long budget = many[2] * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES;
    assertTrue(
        perBatch <= budget,
        perBatch
            + " heap bytes per extra carried batch ("
            + bytes
            + " B over "
            + batches
            + " batches), budget "
            + budget);
  }
}
