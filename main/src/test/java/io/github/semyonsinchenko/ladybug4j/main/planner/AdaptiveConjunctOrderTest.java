package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizedPlan;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerTrace;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.parser.Parser;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The opt-in rule {@code AdaptiveConjunctOrder} (optimizer rules spec "Adaptive conjunct order
 * rule"): a run of stacked error-free filters over two relationships of a two-hop path becomes one
 * adaptive filter that returns the rows of the plain filters at one and several workers and in
 * every compilation mode, and that, once it has sampled a selective conjunct applied last, runs it
 * first, so fewer conjunct rows are evaluated; conjuncts that may raise and conjuncts an extend
 * owns keep their operators.
 */
@Timeout(300)
class AdaptiveConjunctOrderTest {

  private static final int ACCOUNTS = 600;

  /**
   * Every conjunct compares two properties, so every one has the estimator's fixed selectivity and
   * the default plan applies them in reverse text order: the flag comparison, written first, is
   * applied last. It passes about one pair in fifty, the next two about one in two each, and the
   * last written, applied first, almost every pair.
   */
  static final String PAIRS =
      "MATCH (x:Account)-[t1:Transfer]->(y:Account)-[t2:Transfer]->(z:Account)"
          + " WHERE t2.s > t1.s AND t2.a < t1.a AND t2.b >= t1.b AND t2.c <> t1.c"
          + " RETURN count(*)";

  private static final InMemoryStorage STORAGE = storage(ACCOUNTS);
  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);
  private static final PassSequence RULE =
      OptimizerRules.only(List.of("AdaptiveConjunctOrder")).sequence();

  /** {@code accounts} accounts with 4 to 16 transfers each and the properties of {@link #PAIRS}. */
  static InMemoryStorage storage(int accounts) {
    TestCatalog schema =
        new TestCatalog()
            .node("Account", "id", property("id", LogicalTypeId.INT64))
            .rel(
                "Transfer",
                "Account",
                "Account",
                property("s", LogicalTypeId.INT64),
                property("a", LogicalTypeId.INT64),
                property("b", LogicalTypeId.INT64),
                property("c", LogicalTypeId.INT64));
    Object[] ids = new Object[accounts];
    for (int account = 0; account < accounts; account++) {
      ids[account] = (long) account;
    }
    InMemoryTables.Builder tables = InMemoryTables.builder(schema).column("Account", "id", ids);
    long edge = 0;
    for (int account = 0; account < accounts; account++) {
      for (int out = 0; out < 4 + account % 13; out++) {
        long target = (account * 37L + out * 101L) % accounts;
        tables.edge(
            "Transfer",
            account,
            target,
            edge % 50 == 3 ? 1L : 0L,
            (edge * 104_729L) % 1_000,
            edge % 5 == 0 ? null : (edge * 1_299_709L) % 1_000,
            (edge * 15_485_863L) % 1_000);
        edge++;
      }
    }
    return InMemoryStorage.of(tables.build());
  }

  private static OptimizedPlan optimized(String query) {
    BoundStatement bound =
        Binder.bind(
            Parser.parseQuery(query).getFirst(),
            STORAGE.catalog(),
            FunctionRegistry.builtIn(),
            TestConstants.evaluator(),
            ParameterValues.empty(),
            "UTC");
    return Optimizer.optimize(
        bound, Planner.plan(bound), Optional.of(STATISTICS), STATISTICS.snapshotId(), RULE);
  }

  private static OptimizerTrace.Entry ruleEntry(String query) {
    OptimizedPlan optimized = optimized(query);
    for (OptimizerTrace.Entry entry : optimized.trace().entries()) {
      if (entry.name().equals("AdaptiveConjunctOrder")) {
        return entry;
      }
    }
    throw new AssertionError("the rule is not in the trace:\n" + optimized.trace().render());
  }

  private static InMemoryQueries.Outcome run(
      String query, PassSequence sequence, int threads, CodegenOptions codegen) {
    return InMemoryQueries.execute(
        STORAGE, STATISTICS, query, ExecutionOptions.withThreads(threads), codegen, sequence);
  }

  /** The conjunct rows the filters of {@code outcome} evaluated. */
  private static long filterRows(InMemoryQueries.Outcome outcome) {
    long rows = 0;
    for (var pipeline : outcome.plan().pipelines()) {
      for (PhysicalOperator operator : pipeline.operators()) {
        if (operator.type() == PhysicalOperatorType.FILTER) {
          rows += outcome.profile().get(QueryProfile.Metric.SCALAR_ROWS, operator.id());
        }
      }
    }
    return rows;
  }

  @Test
  void stackedCrossGroupFiltersBecomeOneAdaptiveFilterWithTheSameRows() {
    OptimizerTrace.Entry entry = ruleEntry(PAIRS);
    assertTrue(entry.changed(), entry::toString);
    assertTrue(entry.reasons().toString().contains("adaptive conjunct order"), entry::toString);
    String explain = run(PAIRS, RULE, 1, CodegenOptions.defaults()).plan().explain();
    assertTrue(explain.contains("adaptiveOrder"), explain);
    List<List<Object>> expected =
        run(PAIRS, PassSequence.nativeOrder(), 1, CodegenOptions.defaults()).rows();
    assertTrue((Long) expected.getFirst().getFirst() > 0, expected::toString);
    for (int threads : new int[] {1, 4}) {
      assertEquals(expected, run(PAIRS, RULE, threads, CodegenOptions.defaults()).rows());
      assertEquals(
          expected,
          run(PAIRS, RULE, threads, CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER))
              .rows());
    }
  }

  @Test
  void theObservedOrderRunsTheSelectiveConjunctFirst() {
    long plain = filterRows(run(PAIRS, PassSequence.nativeOrder(), 1, CodegenOptions.defaults()));
    long adaptive = filterRows(run(PAIRS, RULE, 1, CodegenOptions.defaults()));
    // Applied last, the flag comparison sees about a fifth of the pairs after three conjuncts that
    // see all, two in five and one in five of them; applied first, it lets one in fifty through,
    // so the best order evaluates about 0.57 of the plain plan's rows. Sampling costs some.
    assertTrue(adaptive * 10 < plain * 8, "adaptive " + adaptive + " against plain " + plain);
  }

  @Test
  void aConjunctThatMayRaiseKeepsItsFilter() {
    String query =
        "MATCH (x:Account)-[t1:Transfer]->(y:Account)-[t2:Transfer]->(z:Account)"
            + " WHERE t2.a + t1.a > 900 AND t2.s > t1.s RETURN count(*)";
    OptimizerTrace.Entry entry = ruleEntry(query);
    assertFalse(entry.changed(), entry::toString);
    assertEquals(
        run(query, PassSequence.nativeOrder(), 1, CodegenOptions.defaults()).rows(),
        run(query, RULE, 1, CodegenOptions.defaults()).rows());
  }

  @Test
  void conjunctsAnExtendOwnsStayWithTheExtend() {
    String query =
        "MATCH (x:Account)-[t:Transfer]->(y:Account) WHERE t.s = 1 AND t.a < 500 RETURN count(*)";
    String explain = run(query, RULE, 1, CodegenOptions.defaults()).plan().explain();
    assertFalse(explain.contains("adaptiveOrder"), explain);
    assertTrue(explain.contains("predicates=["), explain);
    assertEquals(
        run(query, PassSequence.nativeOrder(), 1, CodegenOptions.defaults()).rows(),
        run(query, RULE, 4, CodegenOptions.defaults()).rows());
  }
}
