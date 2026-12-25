package io.github.semyonsinchenko.ladybug4j.processor;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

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
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluationException;
import io.github.semyonsinchenko.ladybug4j.main.pipeline.PipelineFixture;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.scan.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import io.github.semyonsinchenko.ladybug4j.storage.transaction.Transaction;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.function.LongPredicate;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/**
 * The generated kernels of a node scan's predicate stages against the interpreted stages and a
 * row-by-row Java reference, over 10,000 nodes (several decoded windows) with null properties:
 * selective and non-selective conjuncts (the scan stops applying the latter), and a division that
 * may raise behind its guard. Every mode (interpreted, eager, adaptive) returns the reference's
 * rows, and the division raises the same error at the same row in every mode when the guard does
 * not hold. Each case runs counting ({@code count(*)}: the predicates read every property the scan
 * decodes, so the scan owns them and the filters above are not mapped) and projecting (the scan
 * also decodes {@code id} and {@code p}, which no predicate reads; it owns the predicates only when
 * the statistics estimate that they keep less than {@code ScanNodeTable.OWNED_PASS_FRACTION} of the
 * rows, and the filters above stay otherwise).
 *
 * <p>Properties: {@code x} null at every 13th node, else {@code (i * 37) % 101 - 50} (zero at some
 * nodes); {@code d} null at every 11th node, else {@code ((i * 7919) % 1000) / 1000.0}; {@code k =
 * i % 1000}; {@code p = 3 * i}.
 */
class NodeScanPredicateKernelTest {

  private static final int NODES = 10_000;

  private static final CodegenBackend INTERPRETED =
      new CodegenBackend(CodegenOptions.defaults().withMode(CodegenOptions.Mode.INTERPRETED));
  private static final CodegenBackend EAGER =
      new CodegenBackend(CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER));
  private static final CodegenBackend ADAPTIVE =
      new CodegenBackend(
          CodegenOptions.defaults()
              .withMode(CodegenOptions.Mode.ADAPTIVE)
              .withAdaptiveTimeBudget(java.time.Duration.ZERO));

  private static final InMemoryStorage STORAGE = storage(NODES);

  private static Long x(long i) {
    return i % 13 == 0 ? null : (i * 37) % 101 - 50;
  }

  private static Double d(long i) {
    return i % 11 == 0 ? null : ((i * 7919) % 1000) / 1000.0;
  }

  private static long k(long i) {
    return i % 1000;
  }

  private static InMemoryStorage storage(int nodes) {
    TestCatalog catalog =
        new TestCatalog()
            .node(
                "N",
                "id",
                property("id", LogicalTypeId.INT64),
                property("x", LogicalTypeId.INT64),
                property("d", LogicalTypeId.DOUBLE),
                property("k", LogicalTypeId.INT64),
                property("p", LogicalTypeId.INT64));
    Object[] ids = new Object[nodes];
    Object[] xs = new Object[nodes];
    Object[] ds = new Object[nodes];
    Object[] ks = new Object[nodes];
    Object[] ps = new Object[nodes];
    for (int i = 0; i < nodes; i++) {
      ids[i] = (long) i;
      xs[i] = x(i);
      ds[i] = d(i);
      ks[i] = k(i);
      ps[i] = 3L * i;
    }
    return InMemoryStorage.of(
        InMemoryTables.builder(catalog)
            .column("N", "id", ids)
            .column("N", "x", xs)
            .column("N", "d", ds)
            .column("N", "k", ks)
            .column("N", "p", ps)
            .build());
  }

  @AfterAll
  static void closeBackends() {
    PipelineFixture.closeBackend(ADAPTIVE);
  }

  /**
   * A query over the scan, the reference predicate over node indexes, or the expected error, and
   * whether the projecting scan owns the predicates.
   */
  private record Case(
      String where, LongPredicate reference, String error, boolean ownedWhenProjecting) {

    Case(String where, LongPredicate reference, String error) {
      this(where, reference, error, false);
    }

    String query(boolean counting) {
      return "MATCH (n:N) WHERE " + where + (counting ? " RETURN count(*)" : " RETURN n.id, n.p");
    }

    boolean owned(boolean counting) {
      return counting || ownedWhenProjecting;
    }

    List<List<Object>> expected(boolean counting) {
      List<List<Object>> rows = new ArrayList<>();
      long count = 0;
      for (long i = 0; i < NODES; i++) {
        if (reference.test(i)) {
          rows.add(List.of(i, 3 * i));
          count++;
        }
      }
      return counting ? List.of(List.of(count)) : sorted(rows);
    }
  }

  private static boolean known(Object value) {
    return value != null;
  }

  private static final List<Case> CASES =
      List.of(
          new Case(
              "n.x % 7 < 3 AND n.d * n.d > 0.25",
              i -> known(x(i)) && known(d(i)) && x(i) % 7 < 3 && d(i) * d(i) > 0.25, null),
          new Case("n.k < 20", i -> k(i) < 20, null, true),
          new Case("n.k < 900", i -> k(i) < 900, null),
          new Case("n.x > -20 AND n.k < 900", i -> known(x(i)) && x(i) > -20 && k(i) < 900, null),
          new Case(
              "n.k < 200 AND n.d < 0.5", i -> k(i) < 200 && known(d(i)) && d(i) < 0.5, null, true),
          new Case("n.k >= 3 AND n.d IS NOT NULL", i -> k(i) >= 3 && known(d(i)), null),
          new Case(
              "(n.x < -40 OR n.d > 0.9) AND NOT n.k = 5",
              i -> k(i) != 5 && ((known(x(i)) && x(i) < -40) || (known(d(i)) && d(i) > 0.9)),
              null),
          new Case(
              "n.x <> 0 AND 1000 / n.x > 30",
              i -> known(x(i)) && x(i) != 0 && 1000 / x(i) > 30,
              null),
          new Case("n.k < 900 AND 1000 / n.x > 30", null, "Divide by zero"));

  @Test
  void everyModeReturnsTheReferenceRowsAndTheSameError() {
    for (Case c : CASES) {
      for (boolean counting : new boolean[] {true, false}) {
        assertModesAgree(c, counting);
      }
    }
  }

  private static void assertModesAgree(Case c, boolean counting) {
    PhysicalPlan plan =
        InMemoryQueries.map(STORAGE, InMemoryStatistics.of(STORAGE), c.query(counting));
    ScanNodeTable scan = scanOf(plan);
    assertFalse(scan.scanPredicates().isEmpty(), plan.explain());
    boolean owned = c.owned(counting);
    assertEquals(owned, scan.ownsPredicates(), plan.explain());
    boolean filters = false;
    for (PhysicalOperator operator : plan.pipelines().getFirst().operators()) {
      filters |= operator.type() == PhysicalOperatorType.FILTER;
    }
    assertEquals(!owned, filters, plan.explain());
    Outcome interpreted = executeIn(plan, INTERPRETED);
    if (c.error() == null) {
      assertNull(interpreted.error(), c.where());
      assertEquals(c.expected(counting), interpreted.rows(), c.where());
    } else {
      assertNotNull(interpreted.error(), c.where());
      assertTrue(
          interpreted.error().getMessage().contains(c.error()),
          c.where() + ": " + interpreted.error().getMessage());
    }
    for (CodegenBackend backend : List.of(EAGER, ADAPTIVE)) {
      Outcome generated = executeIn(plan, backend);
      assertEquals(interpreted.rows(), generated.rows(), c.where());
      if (c.error() == null) {
        assertNull(generated.error(), c.where());
      } else {
        assertNotNull(generated.error(), c.where());
        assertEquals(interpreted.error().getMessage(), generated.error().getMessage(), c.where());
        assertEquals(interpreted.error().row(), generated.error().row(), c.where());
      }
    }
  }

  @Test
  void eagerModeBindsAGeneratedKernelPerStageOfTheNodeScan() {
    for (Case c : CASES) {
      PhysicalPlan plan =
          InMemoryQueries.map(STORAGE, InMemoryStatistics.of(STORAGE), c.query(false));
      ScanNodeTable scan = scanOf(plan);
      int stages = scan.scanPredicates().ordered().size();
      StatementStages eager = EAGER.prepare(plan);
      StageBindings bindings = eager.bindingsForExecution();
      assertEquals(
          "GENERATED", bindings.reports().get(scan.id()).status(), c.where() + eager.explain());
      assertEquals(stages, bindings.predicateKernelsAt(scan.id()).size(), c.where());
      assertTrue(eager.explain().contains("SCAN PREDICATE #" + scan.id()), eager.explain());
      StageBindings interpreted = INTERPRETED.prepare(plan).bindingsForExecution();
      assertTrue(interpreted.predicateKernelsAt(scan.id()).isEmpty());
    }
  }

  /**
   * A warm eager execution, whose node scan evaluates its predicates through generated kernels, and
   * a warm interpreted one allocate at most the batch shell budget per plan operator per extra
   * decoded window of 2,048 rows on the worker: the kernels reuse their frames and scratch.
   * Measured as the growth between 10,240 and 30,720 nodes (ten extra windows).
   */
  @Tag(AllocationBudget.TAG)
  @Test
  void nodeScanKernelsAllocateNoHeapPerWindow() {
    InMemoryStorage small = storage(5 * 2048);
    InMemoryStorage large = storage(15 * 2048);
    for (String where :
        List.of("n.x % 7 < 3 AND n.d * n.d > 0.25", "n.x <> 0 AND 1000 / n.x > 30")) {
      String query = "MATCH (n:N) WHERE " + where + " RETURN count(*)";
      for (CodegenBackend backend : List.of(EAGER, INTERPRETED)) {
        PhysicalPlan smallPlan = InMemoryQueries.map(small, InMemoryStatistics.of(small), query);
        PhysicalPlan largePlan = InMemoryQueries.map(large, InMemoryStatistics.of(large), query);
        StatementStages smallStages = backend.prepare(smallPlan);
        StatementStages largeStages = backend.prepare(largePlan);
        long budget =
            (long) largePlan.operatorCount() * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES;
        MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
        try (TaskScheduler scheduler = TaskScheduler.create(1)) {
          AllocationBudget.assertSteadyState(
              query + " in " + backend.options().mode(),
              budget,
              20,
              () -> {
                long before = scheduler.workerAllocatedBytes();
                run(small, smallPlan, smallStages, governor, scheduler);
                long middle = scheduler.workerAllocatedBytes();
                run(large, largePlan, largeStages, governor, scheduler);
                long after = scheduler.workerAllocatedBytes();
                return Math.max(0, (after - middle) - (middle - before)) / 10;
              });
        } finally {
          governor.close();
        }
      }
    }
  }

  private static void run(
      InMemoryStorage source,
      PhysicalPlan plan,
      StatementStages stages,
      MemoryGovernor governor,
      TaskScheduler scheduler) {
    try (Transaction transaction = source.transaction()) {
      MemoryScope scope = MemoryScope.create("node scan kernel budget", ScopeRole.QUERY);
      ExecutionContext context =
          ExecutionContext.create(
              transaction,
              governor,
              scope,
              ExecutionOptions.withThreads(1),
              stages.bindingsForExecution());
      ResultBatches.Drained table;
      try {
        table = ResultBatches.execute(scheduler, plan, context);
      } finally {
        scope.close();
      }
      table.close();
    }
  }

  private static ScanNodeTable scanOf(PhysicalPlan plan) {
    ScanNodeTable found = null;
    for (int id = 0; id < plan.operatorCount(); id++) {
      if (plan.operator(id) instanceof ScanNodeTable scan) {
        found = scan;
      }
    }
    assertNotNull(found, plan.explain());
    return found;
  }

  /** The rows of a successful execution, or the evaluation error of a failed one. */
  private record Outcome(List<List<Object>> rows, ExpressionEvaluationException error) {}

  private static Outcome executeIn(PhysicalPlan plan, CodegenBackend backend) {
    StatementStages stages = backend.prepare(plan);
    MemoryGovernor governor = new MemoryGovernor(1L << 30, new MemoryMetrics());
    try (TaskScheduler scheduler = TaskScheduler.create(1);
        Transaction transaction = STORAGE.transaction()) {
      MemoryScope scope = MemoryScope.create("node scan kernels", ScopeRole.QUERY);
      ExecutionContext context =
          ExecutionContext.create(
              transaction,
              governor,
              scope,
              ExecutionOptions.withThreads(1),
              stages.bindingsForExecution());
      ResultBatches.Drained table;
      try {
        table = ResultBatches.execute(scheduler, plan, context);
      } catch (RuntimeException failure) {
        return new Outcome(List.of(), evaluationError(failure));
      } finally {
        scope.close();
      }
      try (table) {
        return new Outcome(sorted(PipelineFixture.rows(table)), null);
      }
    } finally {
      governor.close();
    }
  }

  private static ExpressionEvaluationException evaluationError(RuntimeException failure) {
    for (Throwable cause = failure; cause != null; cause = cause.getCause()) {
      if (cause instanceof ExpressionEvaluationException evaluation) {
        return evaluation;
      }
    }
    throw failure;
  }

  private static List<List<Object>> sorted(List<List<Object>> rows) {
    List<List<Object>> copy = new ArrayList<>(rows);
    copy.sort(Comparator.comparing(Object::toString));
    return copy;
  }
}
