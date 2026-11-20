package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.BoundValue;
import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.main.planner.LogicalPlanInterpreter.WorkCounters;
import io.github.semyonsinchenko.ladybug4j.optimizer.CardinalityEstimator;
import io.github.semyonsinchenko.ladybug4j.optimizer.NativeCostModel;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizedPlan;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerPass;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerTrace;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassContext;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics.PrimaryKeyIndex;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.planner.BooleanFolding;
import io.github.semyonsinchenko.ladybug4j.planner.CanonicalRetention;
import io.github.semyonsinchenko.ladybug4j.planner.CostBasedRetention;
import io.github.semyonsinchenko.ladybug4j.planner.Factorization;
import io.github.semyonsinchenko.ladybug4j.planner.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.planner.JoinOrderEnumerator;
import io.github.semyonsinchenko.ladybug4j.planner.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Accumulate;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.CountRelTable;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Distinct;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.EmptyResult;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Intersect;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Limit;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.MultiplicityReducer;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.OrderBy;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.SemiMasker;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.PhysicalAlternative.ExistenceCandidate;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator.Checkpoint;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.PrimaryKeyScan;
import io.github.semyonsinchenko.ladybug4j.planner.PushedPredicate;
import io.github.semyonsinchenko.ladybug4j.planner.ScanNodeTableType;
import io.github.semyonsinchenko.ladybug4j.planner.SemiMaskPosition;
import io.github.semyonsinchenko.ladybug4j.planner.SemiMaskTargetType;
import io.github.semyonsinchenko.ladybug4j.planner.SemiMaskTargets;
import io.github.semyonsinchenko.ladybug4j.planner.SipDependency;
import io.github.semyonsinchenko.ladybug4j.planner.SipDirection;
import io.github.semyonsinchenko.ladybug4j.planner.SipInfo;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The rewrite passes of the stage-17 optimizer, scenario by scenario. */
class RewritePassesTest {

  private static <T extends LogicalOperator> T first(LogicalOperator root, Class<T> type) {
    List<T> all = all(root, type);
    return all.isEmpty() ? null : all.getFirst();
  }

  private static <T extends LogicalOperator> List<T> all(LogicalOperator root, Class<T> type) {
    List<T> result = new ArrayList<>();
    collect(root, type, result);
    return result;
  }

  private static <T extends LogicalOperator> void collect(
      LogicalOperator operator, Class<T> type, List<T> out) {
    if (type.isInstance(operator)) {
      out.add(type.cast(operator));
    }
    for (LogicalOperator child : operator.children()) {
      collect(child, type, out);
    }
  }

  private static OptimizedPlan optimize(BoundStatement statement, PlannerStatistics statistics) {
    return Optimizer.optimize(statement, Optional.of(statistics), statistics.snapshotId());
  }

  private static OptimizerPass pass(String name) {
    for (OptimizerPass pass : PassSequence.nativeOrder().passes()) {
      if (pass.nativeName().equals(name) && pass.status() != OptimizerPass.Status.PLACEHOLDER) {
        return pass;
      }
    }
    throw new AssertionError("no pass " + name);
  }

  private static LogicalPlan stripped(LogicalPlan plan) {
    return new LogicalPlan(Factorization.strip(plan.root()), plan.result());
  }

  private static InMemoryGraph seeded(BoundStatement statement, int query, long seed) {
    return BenchmarkOptimizationTest.graph(statement, query, seed);
  }

  private static void assertSameResults(
      BoundStatement statement, LogicalPlan reference, LogicalPlan plan, int query) {
    for (long seed = 1; seed <= PlanEquivalenceTest.SEEDS; seed++) {
      InMemoryGraph graph = seeded(statement, query, seed);
      PlanEquivalenceTest.assertSameResult(
          PlanEquivalenceTest.part(statement).projectionBody(),
          LogicalPlanInterpreter.execute(reference, graph),
          LogicalPlanInterpreter.execute(plan, graph),
          "seed " + seed + "\n" + plan.explain());
    }
  }

  /** The trace description of {@code operator}, as passes print it in reason lines. */
  private static String describe(LogicalOperator operator) {
    return operator.type().printName() + "[" + operator.printExpressions() + "]";
  }

  private static List<String> reasons(OptimizedPlan optimized, String pass) {
    for (OptimizerTrace.Entry entry : optimized.trace().entries()) {
      if (entry.name().equals(pass)) {
        return entry.reasons();
      }
    }
    throw new AssertionError("no pass " + pass);
  }

  /**
   * Every hash join of the plan has a SIP decision line naming its direction, or a declined line
   * when it got none.
   */
  private static void assertSipDecisionPerJoin(OptimizedPlan optimized) {
    List<String> sip = reasons(optimized, "HashJoinSIPOptimizer");
    List<HashJoin> joins = all(optimized.plan().root(), HashJoin.class);
    assertFalse(joins.isEmpty(), optimized.plan().explain());
    for (HashJoin join : joins) {
      String prefix = describe(join) + ": ";
      String decision =
          switch (join.sipInfo().direction()) {
            case BUILD_TO_PROBE -> prefix + "BUILD_TO_PROBE, ";
            case PROBE_TO_BUILD -> prefix + "PROBE_TO_BUILD, ";
            default -> null;
          };
      boolean found = false;
      for (String reason : sip) {
        found |=
            decision == null
                ? reason.startsWith(prefix) && reason.contains("SIP declined, ")
                : reason.startsWith(decision);
      }
      assertTrue(found, join.sipInfo() + " of " + prefix + "\n" + String.join("\n", sip));
    }
  }

  // 6.1 Factorization positions.

  @Test
  void optimizedPlansRoundTripThroughStripAndReconstruct() {
    for (int query = 1; query <= 30; query++) {
      BoundStatement statement = PlanEquivalenceTest.bound(query);
      LogicalPlan plan = optimize(statement, TestStatistics.of(seeded(statement, query, 2))).plan();
      assertEquals(
          plan.root(), Factorization.reconstruct(Factorization.strip(plan.root())), "q" + query);
    }
  }

  // 6.2 Boolean folding.

  @Test
  void aContradictionBecomesAnEmptyResult() {
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (p:Person) WHERE p.lastName = \"A\" AND false RETURN p.firstName");
    OptimizedPlan optimized =
        optimize(statement, new StatisticsBuilder().node("Person", 10).build());
    assertTrue(
        first(optimized.plan().root(), EmptyResult.class) != null, optimized.plan().explain());
    assertTrue(optimized.trace().render().contains("folds to false or null"));
    InMemoryGraph graph = seeded(statement, 0, 1);
    graph.node("Person", "ID", 1L, "firstName", "F", "lastName", "A");
    assertEquals(List.of(), LogicalPlanInterpreter.execute(optimized.plan(), graph));
    assertEquals(List.of(), NaiveMatcher.evaluate(statement, graph));
  }

  @Test
  void aNullConjunctBecomesAnEmptyResult() {
    BoundStatement statement =
        PlannerFixtures.bind("MATCH (p:Person) WHERE p.lastName = \"A\" AND NULL RETURN p.ID");
    LogicalPlan plan =
        optimize(statement, new StatisticsBuilder().node("Person", 10).build()).plan();
    assertTrue(first(plan.root(), EmptyResult.class) != null, plan.explain());
    InMemoryGraph graph = seeded(statement, 0, 1);
    graph.node("Person", "ID", 1L, "lastName", "A");
    assertEquals(List.of(), LogicalPlanInterpreter.execute(plan, graph));
  }

  @Test
  void aTautologyIsRemoved() {
    BoundStatement statement =
        PlannerFixtures.bind("MATCH (p:Person) WHERE p.lastName = \"A\" RETURN p.firstName");
    LogicalPlan reference = stripped(Planner.plan(statement));
    Filter filter = first(reference.root(), Filter.class);
    ScalarFunctionExpression or =
        new ScalarFunctionExpression(
            ExpressionType.OR,
            FunctionRegistry.builtIn().lookup("AND").orElseThrow().overloads().getFirst(),
            List.of(literal(true, filter.predicate()), filter.predicate()),
            LogicalType.BOOL,
            true,
            null,
            filter.predicate().span());
    assertEquals(BooleanFolding.Value.TRUE, BooleanFolding.fold(or));
    LogicalOperator withTautology =
        PlanRewrites.replace(reference, reference.operatorId(filter), new Filter(or, filter))
            .root();
    PassContext context = PassContext.create(statement, Optional.empty(), 0);
    LogicalOperator folded = pass("BoolFoldingOptimizer").apply(withTautology, context);
    assertEquals(reference.root(), folded);
    assertSame(folded, pass("BoolFoldingOptimizer").apply(folded, context), "nothing left to fold");
  }

  private static LiteralExpression literal(boolean value, BoundExpression near) {
    return new LiteralExpression(
        "_lit_" + value, new BoundValue.BooleanValue(value), LogicalType.BOOL, null, near.span());
  }

  @Test
  void foldingIsThreeValued() {
    BoundExpression any =
        PlannerFixtures.bind("MATCH (p:Person) WHERE p.lastName = \"A\" RETURN p.ID")
            .statementResult()
            .columns()
            .getFirst()
            .expression();
    LiteralExpression nul =
        new LiteralExpression(
            "_lit_null", new BoundValue.NullValue(), LogicalType.BOOL, null, any.span());
    var and = FunctionRegistry.builtIn().lookup("AND").orElseThrow().overloads().getFirst();
    ScalarFunctionExpression not =
        new ScalarFunctionExpression(
            ExpressionType.NOT, and, List.of(nul), LogicalType.BOOL, true, null, any.span());
    ScalarFunctionExpression falseAndNull =
        new ScalarFunctionExpression(
            ExpressionType.AND,
            and,
            List.of(literal(false, any), nul),
            LogicalType.BOOL,
            true,
            null,
            any.span());
    ScalarFunctionExpression notFalseAndNull =
        new ScalarFunctionExpression(
            ExpressionType.NOT,
            and,
            List.of(falseAndNull),
            LogicalType.BOOL,
            true,
            null,
            any.span());
    ScalarFunctionExpression trueAndNull =
        new ScalarFunctionExpression(
            ExpressionType.AND,
            and,
            List.of(literal(true, any), nul),
            LogicalType.BOOL,
            true,
            null,
            any.span());
    assertEquals(BooleanFolding.Value.NULL, BooleanFolding.fold(not));
    assertEquals(BooleanFolding.Value.TRUE, BooleanFolding.fold(notFalseAndNull));
    assertEquals(BooleanFolding.Value.NULL, BooleanFolding.fold(trueAndNull));
    assertEquals(BooleanFolding.Value.UNKNOWN, BooleanFolding.fold(any));
  }

  // 6.3 Filter pushdown.

  private static PlannerStatistics queryThreeStatistics(PrimaryKeyIndex postIndex) {
    return new StatisticsBuilder()
        .node("Post", 3000, postIndex)
        .node("Person", 1000)
        .node("Organisation", 100)
        .rel("postHasCreator", 3000, 3000, 1, 900, 40)
        .rel("studyAt", 500, 500, 1, 90, 20)
        .build();
  }

  /**
   * Query three optimized with {@code statistics} over its hash-join order. Native {@code v0.22.1}
   * plans query three with primary-key lookup joins, which leave no hash join; the filter- and
   * projection-pushdown tests below force the hash-join order those statistics chose before the
   * lookup join, so the joins whose SIP decisions and property reads they check stay in the plan.
   */
  private static OptimizedPlan optimizeQueryThree(
      BoundStatement statement, PlannerStatistics statistics) {
    String encoding =
        "HJ(person._ID){S(person)}{HJ(org._ID){S(org)}{E(org)E(person)Filter()S(post)}}";
    NativeCostModel model =
        new NativeCostModel(
            CardinalityEstimator.of(statement, statistics, CardinalityEstimator.Mode.PLANNING));
    LogicalOperator chosen = null;
    for (LogicalOperator plan :
        JoinOrderEnumerator.enumerate(statement, new CostBasedRetention(model), model)
            .getFirst()
            .plans()) {
      if (new LogicalPlan(plan, statement.statementResult()).encodeJoin().equals(encoding)) {
        chosen = plan;
      }
    }
    assertNotNull(chosen, "no cost-retained plan " + encoding);
    OptimizerPass joinOrder = NativeEstimateParityTest.forced(List.of(chosen));
    return Optimizer.optimize(
        statement,
        Optional.of(statistics),
        statistics.snapshotId(),
        PassSequence.nativeOrder().replace("JoinOrder", joinOrder));
  }

  @Test
  void queryThreeChoosesAPrimaryKeyScanByIndexMode() {
    BoundStatement statement = PlanEquivalenceTest.bound(3);
    for (IndexAccessMode mode : IndexAccessMode.values()) {
      OptimizedPlan optimized =
          optimizeQueryThree(statement, queryThreeStatistics(PrimaryKeyIndex.of(mode)));
      ScanNodeTable post = postScan(optimized.plan());
      assertEquals(ScanNodeTableType.PRIMARY_KEY_SCAN, post.scanType(), mode.name());
      assertEquals(mode, post.primaryKeyScan().orElseThrow().mode());
      for (Filter filter : all(optimized.plan().root(), Filter.class)) {
        assertFalse(filter.predicate().render().contains("post.ID"), optimized.plan().explain());
      }
      assertTrue(
          optimized.trace().render().contains("PRIMARY_KEY_SCAN mode=" + mode),
          optimized.trace().render());
      assertSipDecisionPerJoin(optimized);
    }
    OptimizedPlan fallback =
        optimizeQueryThree(
            statement, queryThreeStatistics(PrimaryKeyIndex.scan("index is a placeholder")));
    ScanNodeTable post = postScan(fallback.plan());
    assertEquals(ScanNodeTableType.SCAN, post.scanType());
    assertTrue(
        all(fallback.plan().root(), Filter.class).stream()
            .anyMatch(filter -> filter.predicate().render().contains("post.ID")));
    assertTrue(
        fallback.trace().render().contains("scan fallback, index is a placeholder"),
        fallback.trace().render());
    assertSipDecisionPerJoin(fallback);
  }

  private static ScanNodeTable postScan(LogicalPlan plan) {
    for (ScanNodeTable scan : all(plan.root(), ScanNodeTable.class)) {
      if (scan.node().internalId().rawVariableName().equals("post")) {
        return scan;
      }
    }
    throw new AssertionError("no post scan in\n" + plan.explain());
  }

  @Test
  void queryFourHintsItsLengthComparison() {
    BoundStatement statement = PlanEquivalenceTest.bound(4);
    LogicalPlan plan = optimize(statement, TestStatistics.of(seeded(statement, 4, 1))).plan();
    ScanNodeTable comment = null;
    for (ScanNodeTable scan : all(plan.root(), ScanNodeTable.class)) {
      if (scan.node().internalId().rawVariableName().equals("c")
          && !scan.pushedPredicates().isEmpty()) {
        comment = scan;
      }
    }
    assertTrue(comment != null, plan.explain());
    PushedPredicate hint = comment.pushedPredicates().getFirst();
    assertEquals("c.length", hint.property().render());
    assertEquals("GREATER_THAN(c.length,100)", hint.conjunct().render());
    assertTrue(
        all(plan.root(), Filter.class).stream()
            .anyMatch(filter -> filter.predicate().equals(hint.conjunct())),
        "the filter still applies the hinted conjunct");
  }

  private static ScanNodeTable scanOf(LogicalOperator root, String variable) {
    for (ScanNodeTable scan : all(root, ScanNodeTable.class)) {
      if (scan.node().internalId().rawVariableName().equals(variable)) {
        return scan;
      }
    }
    throw new AssertionError("no scan of " + variable);
  }

  @Test
  void aReversedComparisonIsHinted() {
    BoundStatement statement =
        PlannerFixtures.bind("MATCH (c:Comment) WHERE 100 < c.length RETURN c.ID");
    OptimizedPlan optimized =
        optimize(statement, new StatisticsBuilder().node("Comment", 1000).build());
    LogicalPlan plan = optimized.plan();
    ScanNodeTable comment = scanOf(plan.root(), "c");
    assertEquals(1, comment.pushedPredicates().size(), plan.explain());
    PushedPredicate hint = comment.pushedPredicates().getFirst();
    assertEquals("c.length", hint.property().render());
    assertEquals("LESS_THAN(100,c.length)", hint.conjunct().render());
    assertTrue(
        all(plan.root(), Filter.class).stream()
            .anyMatch(filter -> filter.predicate().equals(hint.conjunct())),
        "the filter still applies the hinted conjunct");
    assertTrue(
        optimized.trace().render().contains("zone-map hints [LESS_THAN(100,c.length)]"),
        optimized.trace().render());
  }

  @Test
  void nullChecksAreHinted() {
    // The binder rejects IS NULL in v0.22.1 queries, so the conjunct is built by hand.
    BoundStatement statement =
        PlannerFixtures.bind("MATCH (c:Comment) WHERE c.length > 100 RETURN c.ID");
    LogicalPlan reference = stripped(Planner.plan(statement));
    Filter filter = first(reference.root(), Filter.class);
    ScanNodeTable scan = (ScanNodeTable) filter.child();
    BoundExpression.PropertyExpression length =
        scan.properties().stream()
            .filter(property -> property.render().equals("c.length"))
            .findFirst()
            .orElseThrow();
    var overload = FunctionRegistry.builtIn().lookup("AND").orElseThrow().overloads().getFirst();
    for (ExpressionType type : List.of(ExpressionType.IS_NULL, ExpressionType.IS_NOT_NULL)) {
      ScalarFunctionExpression check =
          new ScalarFunctionExpression(
              type, overload, List.of(length), LogicalType.BOOL, false, null, length.span());
      LogicalPlan checked =
          PlanRewrites.replace(
              reference, reference.operatorId(filter), new Filter(check, filter.child()));
      LogicalOperator pushed =
          pass("FilterPushDownOptimizer")
              .apply(checked.root(), PassContext.create(statement, Optional.empty(), 0));
      ScanNodeTable hinted = scanOf(pushed, "c");
      assertEquals(
          List.of(new PushedPredicate(length, check)), hinted.pushedPredicates(), type.name());
      assertTrue(
          all(pushed, Filter.class).stream().anyMatch(kept -> kept.predicate() == check),
          type + ": the filter stays");
    }
  }

  @Test
  void nonConstantComparisonsAndContainsGetNoHint() {
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (p:Person) WHERE p.firstName = p.lastName AND p.gender CONTAINS \"a\""
                + " RETURN p.ID");
    LogicalPlan plan =
        optimize(statement, new StatisticsBuilder().node("Person", 100).build()).plan();
    for (ScanNodeTable scan : all(plan.root(), ScanNodeTable.class)) {
      assertTrue(scan.pushedPredicates().isEmpty(), plan.explain());
    }
  }

  @Test
  void queryTwentyOneAppliesTheMoreSelectiveFilterFirst() {
    BoundStatement statement = PlanEquivalenceTest.bound(21);
    PlannerStatistics statistics =
        new StatisticsBuilder()
            .node("Person", 1000, "firstName", 20, "lastName", 400)
            .node("Post", 3000)
            .rel("likePost", 4000, 600, 30, 2000, 10)
            .build();
    LogicalPlan plan = optimize(statement, statistics).plan();
    List<Filter> filters = new ArrayList<>();
    for (Filter filter : all(plan.root(), Filter.class)) {
      if (filter.predicate().render().contains("p2.")) {
        filters.add(filter);
      }
    }
    assertEquals(2, filters.size(), plan.explain());
    // Pre-order lists the upper filter first: lastName (fewer rows) sits below firstName.
    assertTrue(filters.get(1).predicate().render().contains("lastName"), plan.explain());
    assertTrue(filters.get(0).predicate().render().contains("firstName"), plan.explain());
    assertSameResults(statement, Planner.plan(statement), plan, 21);
  }

  @Test
  void tiedFiltersKeepNativeOrderEqualitiesFirstThenTopDown() {
    BoundStatement queryTwenty = PlanEquivalenceTest.bound(20);
    PlannerStatistics comments = new StatisticsBuilder().node("Comment", 1000).build();
    for (Optional<PlannerStatistics> statistics :
        List.of(Optional.of(comments), Optional.<PlannerStatistics>empty())) {
      LogicalPlan plan = Optimizer.optimize(queryTwenty, statistics, comments.snapshotId()).plan();
      List<Filter> filters = all(plan.root(), Filter.class);
      assertEquals(2, filters.size(), plan.explain());
      // Both estimate 0.1: the first collected top-down, c.length, is applied lowest.
      assertTrue(filters.get(1).predicate().render().contains("c.length"), plan.explain());
      assertTrue(filters.get(0).predicate().render().contains("CONTAINS"), plan.explain());
      assertSameResults(queryTwenty, Planner.plan(queryTwenty), plan, 20);
    }

    BoundStatement mixed =
        PlannerFixtures.bind(
            "MATCH (p:Person) WHERE p.gender <> \"x\" AND p.firstName = \"A\" RETURN p.ID");
    PlannerStatistics persons =
        new StatisticsBuilder().node("Person", 1000, "firstName", 10).build();
    for (Optional<PlannerStatistics> statistics :
        List.of(Optional.of(persons), Optional.<PlannerStatistics>empty())) {
      LogicalPlan plan = Optimizer.optimize(mixed, statistics, persons.snapshotId()).plan();
      List<Filter> filters = all(plan.root(), Filter.class);
      assertEquals(2, filters.size(), plan.explain());
      // 1000 / NDV 10 ties 1000 x 0.1: the equality comes first in native order.
      assertTrue(filters.get(1).predicate().render().contains("firstName"), plan.explain());
      assertTrue(filters.get(0).predicate().render().contains("gender"), plan.explain());
    }
  }

  /** The filters of {@code query} applied lowest first, as their rendered predicates. */
  private static List<String> appliedFilters(String query, Optional<PlannerStatistics> statistics) {
    BoundStatement statement = PlannerFixtures.bind(query);
    LogicalPlan plan = Optimizer.optimize(statement, statistics, TestStatistics.SNAPSHOT).plan();
    List<String> applied = new ArrayList<>();
    for (Filter filter : all(plan.root(), Filter.class)) {
      applied.addFirst(filter.predicate().render());
    }
    return applied;
  }

  /** Change 135.15, "Only error-free conjuncts move": a guard written first applies first. */
  @Test
  void aGuardWrittenFirstAppliesBeforeTheEqualityItGuards() {
    PlannerStatistics persons = new StatisticsBuilder().node("Person", 1000).build();
    for (Optional<PlannerStatistics> statistics :
        List.of(Optional.of(persons), Optional.<PlannerStatistics>empty())) {
      List<String> applied =
          appliedFilters(
              "MATCH (p:Person) WHERE p.ID <> 0 AND 10 / p.ID = 2 RETURN p.ID", statistics);
      assertEquals(List.of("NOT_EQUALS(p.ID,0)", "EQUALS(/(10,p.ID),2)"), applied);
    }
  }

  @Test
  void anErrorFreeConjunctMovesAheadOfOneThatMayRaise() {
    PlannerStatistics persons =
        new StatisticsBuilder().node("Person", 1000, "firstName", 1000).build();
    List<String> applied =
        appliedFilters(
            "MATCH (p:Person) WHERE 10 / p.ID > 2 AND p.firstName = \"A\" RETURN p.ID",
            Optional.of(persons));
    assertEquals(List.of("EQUALS(p.firstName,A)", "GREATER_THAN(/(10,p.ID),2)"), applied);
  }

  @Test
  void conjunctsThatMayRaiseKeepTheirWrittenOrder() {
    PlannerStatistics persons = new StatisticsBuilder().node("Person", 1000).build();
    for (Optional<PlannerStatistics> statistics :
        List.of(Optional.of(persons), Optional.<PlannerStatistics>empty())) {
      // The equality estimates fewer rows and comes first in native order, but was written last.
      List<String> applied =
          appliedFilters(
              "MATCH (p:Person) WHERE 10 / p.ID > 1 AND 100 / p.ID = 3 RETURN p.ID", statistics);
      assertEquals(List.of("GREATER_THAN(/(10,p.ID),1)", "EQUALS(/(100,p.ID),3)"), applied);
    }
  }

  @Test
  void anExtensionPropertyComparisonIsHinted() {
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (p:Person)-[s:studyAt]->(o:Organisation) WHERE s.classYear > 2000"
                + " RETURN o.name");
    LogicalPlan plan =
        Optimizer.optimize(statement, Optional.empty(), TestStatistics.SNAPSHOT).plan();
    Extend extend = first(plan.root(), Extend.class);
    assertEquals(1, extend.pushedPredicates().size(), plan.explain());
    PushedPredicate hint = extend.pushedPredicates().getFirst();
    assertEquals("s.classYear", hint.property().render());
    assertEquals("GREATER_THAN(s.classYear,2000)", hint.conjunct().render());
    assertTrue(
        all(plan.root(), Filter.class).stream()
            .anyMatch(filter -> filter.predicate().equals(hint.conjunct())),
        "the filter still applies the hinted conjunct");
  }

  @Test
  void aFilterAboveAnExtensionReachesItsScan() {
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (pl:Place)<-[:personIsLocatedIn]-(p:Person) WHERE pl.name = \"G\""
                + " RETURN p.firstName");
    LogicalPlan reference = stripped(Planner.plan(statement));
    Extend extend = first(reference.root(), Extend.class);
    Filter filter = (Filter) extend.child();
    ScanNodeTable scan = (ScanNodeTable) filter.child();
    LogicalOperator lifted =
        new Filter(filter.predicate(), PlanRewrites.replaceChild(extend, 0, scan));
    LogicalPlan above = PlanRewrites.replace(reference, reference.operatorId(extend), lifted);
    assertTrue(first(above.root(), Extend.class).child() instanceof ScanNodeTable);
    LogicalOperator pushed =
        pass("FilterPushDownOptimizer")
            .apply(above.root(), PassContext.create(statement, Optional.empty(), 0));
    Extend after = first(pushed, Extend.class);
    assertTrue(
        after.child() instanceof Filter, new LogicalPlan(pushed, reference.result()).explain());
    Filter below = (Filter) after.child();
    assertEquals("EQUALS(pl.name,G)", below.predicate().render());
    assertTrue(
        below.child() instanceof ScanNodeTable plScan
            && plScan.node().internalId().rawVariableName().equals("pl"),
        new LogicalPlan(pushed, reference.result()).explain());
    assertEquals(1, all(pushed, Filter.class).size(), "the filter moved, it was not copied");
    assertDoesNotThrow(
        () ->
            PlanValidator.validate(
                new LogicalPlan(pushed, reference.result()), statement, Checkpoint.FLATTEN_FREE));
  }

  // 6.4 Projection pushdown.

  @Test
  void queryThreeNoLongerReadsThePostKey() {
    BoundStatement statement = PlanEquivalenceTest.bound(3);
    LogicalPlan reference = Planner.plan(statement);
    LogicalPlan plan =
        optimizeQueryThree(
                statement, queryThreeStatistics(PrimaryKeyIndex.of(IndexAccessMode.NATIVE)))
            .plan();
    assertTrue(postScan(plan).properties().isEmpty(), plan.explain());
    boolean compared = false;
    for (long seed = 1; seed <= PlanEquivalenceTest.SEEDS; seed++) {
      InMemoryGraph graph = seeded(statement, 3, seed);
      long postTable = postScan(plan).tableIds().getFirst();
      if (graph.rows(postTable).size() < 2) {
        continue;
      }
      compared = true;
      WorkCounters before = LogicalPlanInterpreter.run(reference, graph).counters();
      WorkCounters after = LogicalPlanInterpreter.run(plan, graph).counters();
      assertTrue(after.propertyValuesRead() < before.propertyValuesRead(), "seed " + seed);
    }
    assertTrue(compared);
    assertSameResults(statement, reference, plan, 3);
  }

  // 6.5 Limit pushdown.

  @Test
  void queryFiveCapsItsDistinct() {
    BoundStatement statement = PlanEquivalenceTest.bound(5);
    LogicalPlan plan = optimize(statement, TestStatistics.of(seeded(statement, 5, 1))).plan();
    Distinct distinct = first(plan.root(), Distinct.class);
    assertEquals(OptionalLong.of(10), distinct.limit());
    assertTrue(plan.root() instanceof Limit limit && limit.limit().equals(OptionalLong.of(10)));
    assertTrue(plan.explain().contains("  limit: limit=10\n"), plan.explain());
    for (long seed = 1; seed <= PlanEquivalenceTest.SEEDS; seed++) {
      InMemoryGraph graph = seeded(statement, 5, seed);
      PlanEquivalenceTest.assertSameResult(
          PlanEquivalenceTest.part(statement).projectionBody(),
          NaiveMatcher.evaluate(statement, graph),
          LogicalPlanInterpreter.execute(plan, graph),
          "seed " + seed);
    }
  }

  @Test
  void aDistinctCapThatOverflowsIsDeclined() {
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (p:Person) RETURN DISTINCT p.firstName SKIP 9223372036854775807 LIMIT 1");
    OptimizedPlan optimized =
        optimize(statement, new StatisticsBuilder().node("Person", 10).build());
    Distinct distinct = first(optimized.plan().root(), Distinct.class);
    assertTrue(distinct.skip().isEmpty() && distinct.limit().isEmpty(), optimized.plan().explain());
    assertEquals(
        List.of(
            "DISTINCT[p.firstName]: cap declined, skip 9223372036854775807 + limit 1 overflows"),
        reasons(optimized, "LimitPushDownOptimizer"));
    Limit limit = first(optimized.plan().root(), Limit.class);
    assertEquals(OptionalLong.of(Long.MAX_VALUE), limit.skip());
    assertEquals(OptionalLong.of(1), limit.limit());
  }

  // 6.6 Hash-join SIP.

  private static boolean filtersOnAName(LogicalOperator root) {
    for (Filter filter : all(root, Filter.class)) {
      if (filter.predicate().render().matches("EQUALS\\(\\w+\\.name,.*")) {
        return true;
      }
    }
    return false;
  }

  /** The semi maskers chained at {@code root} below the flattens factorization appended. */
  private static List<SemiMasker> maskerChain(LogicalOperator root) {
    LogicalOperator current = root;
    while (current instanceof Flatten flatten) {
      current = flatten.child();
    }
    if (current instanceof Accumulate accumulate) {
      current = accumulate.child();
    }
    List<SemiMasker> chain = new ArrayList<>();
    while (current instanceof SemiMasker masker) {
      chain.add(masker);
      current = masker.child();
    }
    return chain;
  }

  private static int idOf(LogicalPlan plan, LogicalOperator operator) {
    for (int id = 0; id < plan.operators().size(); id++) {
      if (plan.operator(id) == operator) {
        return id;
      }
    }
    throw new AssertionError("not in the plan: " + describe(operator));
  }

  @Test
  void queryOneMasksTheProbeFromItsFilteredBuilds() {
    BoundStatement statement = PlanEquivalenceTest.bound(1);
    LogicalPlan plan = optimize(statement, TestStatistics.of(seeded(statement, 1, 1))).plan();
    int joins = 0;
    for (int id = 0; id < plan.operators().size(); id++) {
      if (!(plan.operator(id) instanceof HashJoin join) || !filtersOnAName(join.build())) {
        continue;
      }
      joins++;
      assertEquals(SipInfo.BUILD_TO_PROBE, join.sipInfo(), plan.explain());
      List<SemiMasker> maskers = maskerChain(join.build());
      assertFalse(maskers.isEmpty(), plan.explain());
      int probeStart = id + 1;
      int probeEnd = plan.operatorId(join.build());
      for (SemiMasker masker : maskers) {
        assertTrue(join.joinNodeIds().contains(masker.key()), plan.explain());
        List<Integer> targets = SemiMaskTargets.resolve(plan, idOf(plan, masker));
        assertFalse(targets.isEmpty(), plan.explain());
        for (int target : targets) {
          assertTrue(target >= probeStart && target < probeEnd, "probe-side target #" + target);
          LogicalOperator operator = plan.operator(target);
          switch (masker.targetType()) {
            case SCAN_NODE ->
                assertTrue(
                    operator instanceof ScanNodeTable scan
                        && scan.scanType() == ScanNodeTableType.SCAN
                        && scan.node().internalId().equals(masker.key()),
                    "#" + target + " is a plain scan of the join node\n" + plan.explain());
            case EXTEND_NBR_NODE ->
                assertTrue(
                    operator instanceof Extend extend
                        && extend.nbrNode().internalId().equals(masker.key()),
                    "#" + target + " extends to the join node\n" + plan.explain());
            default -> throw new AssertionError(masker.targetType().name());
          }
        }
      }
    }
    assertTrue(joins > 0, plan.explain());
  }

  @Test
  void aProhibitedJoinGetsNoMasker() {
    BoundStatement statement = PlanEquivalenceTest.bound(1);
    OptimizerPass prohibit =
        new OptimizerPass() {
          @Override
          public String nativeName() {
            return "Prohibit";
          }

          @Override
          public boolean isNative() {
            return false;
          }

          @Override
          public Status status() {
            return Status.IMPLEMENTED;
          }

          @Override
          public LogicalOperator apply(LogicalOperator root, PassContext context) {
            return PlanRewrites.transformUp(
                root,
                operator ->
                    operator instanceof HashJoin join
                        ? new HashJoin(
                            join.joinNodeIds(),
                            JoinType.INNER,
                            new SipInfo(
                                SemiMaskPosition.PROHIBIT, SipDependency.NONE, SipDirection.NONE),
                            join.probe(),
                            join.build(),
                            join.alternatives(),
                            null)
                        : operator);
          }
        };
    PlannerStatistics statistics = TestStatistics.of(seeded(statement, 1, 1));
    OptimizedPlan optimized =
        Optimizer.optimize(
            statement,
            Optional.of(statistics),
            statistics.snapshotId(),
            PassSequence.nativeOrder().insertBefore("HashJoinSIPOptimizer", prohibit));
    assertTrue(all(optimized.plan().root(), SemiMasker.class).isEmpty());
    assertTrue(optimized.trace().render().contains("SIP declined, PROHIBIT"));
  }

  @Test
  void aPrimaryKeyScanIsNeverAMaskTarget() {
    BoundStatement statement = PlanEquivalenceTest.bound(21);
    PassSequence passes =
        PassSequence.nativeOrder()
            .replace(
                "JoinOrder",
                JoinOrderTest.forced(
                    statement, "HJ(p._ID){Filter()S(p)}{E(p)Filter()Filter()S(p2)}"));
    PlannerStatistics statistics =
        new StatisticsBuilder()
            .node("Person", 1000, "firstName", 20, "lastName", 400)
            .node("Post", 3000)
            .rel("likePost", 4000, 600, 30, 2000, 10)
            .build();
    OptimizedPlan optimized =
        Optimizer.optimize(statement, Optional.of(statistics), statistics.snapshotId(), passes);
    HashJoin join = first(optimized.plan().root(), HashJoin.class);
    assertTrue(
        first(join.probe(), ScanNodeTable.class).primaryKeyScan().isPresent(),
        optimized.plan().explain());
    assertTrue(
        all(optimized.plan().root(), SemiMasker.class).isEmpty(), optimized.plan().explain());
    assertEquals(SemiMaskPosition.NONE, join.sipInfo().position());
    List<String> sip = reasons(optimized, "HashJoinSIPOptimizer");
    assertTrue(
        sip.contains(describe(join) + ": build-to-probe SIP declined, no target on the probe side"),
        String.join("\n", sip));
    for (String reason : sip) {
      assertFalse(reason.contains("BUILD_TO_PROBE,") || reason.contains("PROBE_TO_BUILD,"), reason);
    }
  }

  /**
   * Whether some semi masker of {@code plan} filters keys on {@code graph}: the side it reads
   * yields fewer distinct keys than the tables of one of its plain-scan targets hold.
   */
  private static boolean maskRemovesKeys(LogicalPlan plan, InMemoryGraph graph) {
    for (int id = 0; id < plan.operators().size(); id++) {
      if (!(plan.operator(id) instanceof SemiMasker masker)) {
        continue;
      }
      LogicalOperator keySide = masker.child();
      while (keySide instanceof SemiMasker below) {
        keySide = below.child();
      }
      Set<Object> keys = new HashSet<>();
      for (Map<String, Object> row : LogicalPlanInterpreter.rows(keySide, graph)) {
        keys.add(row.get(masker.key().uniqueName()));
      }
      for (int target : SemiMaskTargets.resolve(plan, id)) {
        if (plan.operator(target) instanceof ScanNodeTable scan) {
          long nodes = 0;
          for (long table : scan.tableIds()) {
            nodes += graph.rows(table).size();
          }
          if (keys.size() < nodes) {
            return true;
          }
        }
      }
    }
    return false;
  }

  @Test
  void probeToBuildMasksOnlyExtensionsAboveTheNativeThreshold() {
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (c:Comment)-[:commentHasCreator]->(p:Person), (post:Post)-[:postHasCreator]->(p)"
                + " WHERE p.firstName = \"A\" RETURN p.lastName");
    // The outer build joins two extensions to p: 20000 commented and 400 posted rows.
    PlannerStatistics statistics =
        new StatisticsBuilder()
            .node("Comment", 20_000)
            .node("Person", 1000, "firstName", 10)
            .node("Post", 400)
            .rel("commentHasCreator", 20_000, 20_000, 1, 1000, 100)
            .rel("postHasCreator", 400, 400, 1, 300, 5)
            .build();
    PassSequence sequence =
        PassSequence.nativeOrder()
            .replace(
                "JoinOrder",
                JoinOrderTest.forced(
                    statement, "HJ(p._ID){Filter()S(p)}{HJ(p._ID){E(p)S(c)}{E(p)S(post)}}"));
    OptimizedPlan optimized =
        Optimizer.optimize(statement, Optional.of(statistics), statistics.snapshotId(), sequence);
    LogicalPlan plan = optimized.plan();
    HashJoin outer = first(plan.root(), HashJoin.class);
    assertEquals(SipInfo.PROBE_TO_BUILD, outer.sipInfo(), plan.explain());
    List<SemiMasker> maskers = maskerChain(outer.probe());
    assertEquals(1, maskers.size(), plan.explain());
    SemiMasker masker = maskers.getFirst();
    assertEquals(SemiMaskTargetType.EXTEND_NBR_NODE, masker.targetType());
    List<Integer> targets = SemiMaskTargets.resolve(plan, idOf(plan, masker));
    assertEquals(1, targets.size(), plan.explain());
    Extend target = (Extend) plan.operator(targets.getFirst());
    assertEquals(List.of(target.rel().uniqueName()), masker.targetRelNames());
    assertEquals(
        "c",
        first(target.child(), ScanNodeTable.class).node().internalId().rawVariableName(),
        plan.explain());
    // Native compares the planner cardinality an extension keeps from its input scan: 20000 from c
    // reaches MIN_EXTEND_OUTPUT_FOR_PROBE_TO_BUILD_SIP (10000), 400 from post does not.
    CardinalityEstimator estimator =
        CardinalityEstimator.of(statement, statistics, CardinalityEstimator.Mode.PLANNING);
    List<Extend> extensions = all(outer.build(), Extend.class);
    assertEquals(2, extensions.size(), plan.explain());
    for (Extend extend : extensions) {
      String from =
          first(extend.child(), ScanNodeTable.class).node().internalId().rawVariableName();
      long expected = from.equals("c") ? 20_000 : 400;
      assertEquals(expected, estimator.planningCardinality(Factorization.strip(extend)), from);
      assertEquals(from.equals("c"), extend == target, describe(extend));
    }
    List<String> sip = reasons(optimized, "HashJoinSIPOptimizer");
    assertTrue(
        sip.stream().anyMatch(reason -> reason.startsWith(describe(outer) + ": PROBE_TO_BUILD, ")),
        String.join("\n", sip));
    assertSameResults(statement, Planner.plan(statement), plan, 0);
  }

  @Test
  void anIntersectionGetsOnlyProbeToBuildNodeScanMasks() {
    BoundStatement statement = PlanEquivalenceTest.bound(30);
    LogicalOperator graphPlan = null;
    for (LogicalOperator candidate :
        JoinOrderEnumerator.enumerate(statement, new CanonicalRetention()).getFirst().plans()) {
      if (first(candidate, Intersect.class) != null) {
        graphPlan = candidate;
        break;
      }
    }
    assertTrue(graphPlan != null, "query 30 enumerates an intersection");
    OptimizedPlan optimized = optimizeForced(statement, graphPlan);
    Intersect intersect = first(optimized.plan().root(), Intersect.class);
    String explain = optimized.plan().explain();
    assertEquals(SipInfo.PROBE_TO_BUILD, intersect.sipInfo(), explain);
    assertTrue(first(intersect.probe(), Accumulate.class) != null, explain);
    List<SemiMasker> maskers = all(intersect.probe(), SemiMasker.class);
    assertFalse(maskers.isEmpty(), explain);
    for (SemiMasker masker : maskers) {
      assertEquals(SemiMaskTargetType.SCAN_NODE, masker.targetType(), explain);
      assertTrue(intersect.keyNodeIds().contains(masker.key()), explain);
    }
    for (LogicalOperator build : intersect.builds()) {
      assertNull(first(build, SemiMasker.class), "builds get no masker\n" + explain);
    }
    assertTrue(
        reasons(optimized, "HashJoinSIPOptimizer").stream()
            .anyMatch(reason -> reason.endsWith(": PROBE_TO_BUILD node-scan masks")),
        String.join("\n", reasons(optimized, "HashJoinSIPOptimizer")));
    assertSameResults(statement, Planner.plan(statement), optimized.plan(), 30);

    Intersect original = first(graphPlan, Intersect.class);
    Intersect prohibited =
        new Intersect(
            original.intersectNodeId(),
            original.keyNodeIds(),
            new SipInfo(
                SemiMaskPosition.PROHIBIT,
                original.sipInfo().dependency(),
                original.sipInfo().direction()),
            original.probe(),
            original.builds(),
            null);
    LogicalOperator prohibitedPlan =
        PlanRewrites.transformUp(
            graphPlan, operator -> operator == original ? prohibited : operator);
    OptimizedPlan declined = optimizeForced(statement, prohibitedPlan);
    assertNull(first(declined.plan().root(), SemiMasker.class), declined.plan().explain());
    assertTrue(
        reasons(declined, "HashJoinSIPOptimizer").stream()
            .anyMatch(reason -> reason.endsWith(": SIP declined, PROHIBIT")),
        String.join("\n", reasons(declined, "HashJoinSIPOptimizer")));
  }

  /** The native pipeline without statistics over a forced graph plan. */
  private static OptimizedPlan optimizeForced(BoundStatement statement, LogicalOperator graphPlan) {
    return Optimizer.optimize(
        statement,
        Optional.empty(),
        0,
        PassSequence.nativeOrder()
            .replace("JoinOrder", NativeEstimateParityTest.forced(List.of(graphPlan))));
  }

  @Test
  void aNonInnerJoinGetsNoBuildToProbeSip() {
    BoundStatement statement = PlanEquivalenceTest.bound(1);
    List<SipInfo> innerSip = new ArrayList<>();
    OptimizerPass countJoins =
        new OptimizerPass() {
          @Override
          public String nativeName() {
            return "CountJoinSip";
          }

          @Override
          public boolean isNative() {
            return false;
          }

          @Override
          public Status status() {
            return Status.IMPLEMENTED;
          }

          @Override
          public LogicalOperator apply(LogicalOperator root, PassContext context) {
            // SIP runs on count-join stand-ins and reports into this step's trace; the pipeline
            // continues with the unchanged root, whose inner joins get build-to-probe SIP.
            LogicalOperator counted =
                PlanRewrites.transformUp(
                    root,
                    operator ->
                        operator instanceof HashJoin join
                            ? new HashJoin(
                                join.joinNodeIds(),
                                JoinType.COUNT,
                                join.sipInfo(),
                                join.probe(),
                                join.build(),
                                join.alternatives(),
                                null)
                            : operator);
            LogicalOperator after = pass("HashJoinSIPOptimizer").apply(counted, context);
            for (HashJoin join : all(after, HashJoin.class)) {
              assertNotEquals(SipInfo.BUILD_TO_PROBE, join.sipInfo(), "a count join");
            }
            return root;
          }
        };
    PlannerStatistics statistics = TestStatistics.of(seeded(statement, 1, 1));
    OptimizedPlan optimized =
        Optimizer.optimize(
            statement,
            Optional.of(statistics),
            statistics.snapshotId(),
            PassSequence.nativeOrder().insertBefore("HashJoinSIPOptimizer", countJoins));
    List<String> reasons = reasons(optimized, "CountJoinSip");
    assertEquals(all(optimized.plan().root(), HashJoin.class).size(), reasons.size());
    for (String reason : reasons) {
      assertFalse(reason.contains(": BUILD_TO_PROBE"), reason);
    }
    for (HashJoin join : all(optimized.plan().root(), HashJoin.class)) {
      innerSip.add(join.sipInfo());
    }
    assertTrue(innerSip.contains(SipInfo.BUILD_TO_PROBE), "the inner joins themselves are masked");
  }

  @Test
  void sipKeepsResultsAndSavesProbeWork() {
    PassSequence withoutSip =
        PassSequence.nativeOrder().replace("HashJoinSIPOptimizer", noOp("HashJoinSIPOptimizer"));
    for (int query : new int[] {1, 2, 4, 6}) {
      BoundStatement statement = PlanEquivalenceTest.bound(query);
      int filtering = 0;
      for (long seed = 1; seed <= PlanEquivalenceTest.SEEDS; seed++) {
        InMemoryGraph graph = seeded(statement, query, seed);
        PlannerStatistics statistics = TestStatistics.of(graph);
        LogicalPlan masked = optimize(statement, statistics).plan();
        LogicalPlan unmasked =
            Optimizer.optimize(
                    statement, Optional.of(statistics), statistics.snapshotId(), withoutSip)
                .plan();
        List<String> expected =
            PlanEquivalenceTest.sorted(
                LogicalPlanInterpreter.execute(Planner.plan(statement), graph));
        assertEquals(
            expected, PlanEquivalenceTest.sorted(LogicalPlanInterpreter.execute(unmasked, graph)));
        assertEquals(
            expected, PlanEquivalenceTest.sorted(LogicalPlanInterpreter.execute(masked, graph)));
        if (!maskRemovesKeys(masked, graph)) {
          continue;
        }
        filtering++;
        WorkCounters with = LogicalPlanInterpreter.run(masked, graph).counters();
        WorkCounters without = LogicalPlanInterpreter.run(unmasked, graph).counters();
        String what = "q" + query + " seed " + seed;
        assertTrue(with.edgesExpanded() <= without.edgesExpanded(), what);
        assertTrue(scanRows(masked, with) <= scanRows(unmasked, without), what);
        assertTrue(
            with.edgesExpanded() < without.edgesExpanded()
                || scanRows(masked, with) < scanRows(unmasked, without),
            what + ": the build side filters keys, so SIP saves work");
      }
      assertTrue(filtering > 0, "q" + query + ": some seeded build side filters keys");
    }
  }

  private static long scanRows(LogicalPlan plan, WorkCounters counters) {
    long rows = 0;
    for (int id = 0; id < plan.operators().size(); id++) {
      if (plan.operator(id) instanceof ScanNodeTable) {
        rows += counters.rowsPerOperator()[id];
      }
    }
    return rows;
  }

  private static OptimizerPass noOp(String name) {
    return new OptimizerPass() {
      @Override
      public String nativeName() {
        return name;
      }

      @Override
      public boolean isNative() {
        return true;
      }

      @Override
      public Status status() {
        return Status.PLACEHOLDER;
      }

      @Override
      public LogicalOperator apply(LogicalOperator root, PassContext context) {
        return root;
      }
    };
  }

  // 6.7 Top-k.

  @Test
  void topOneQueriesFoldTheirLimit() {
    for (int query : new int[] {11, 17, 19}) {
      BoundStatement statement = PlanEquivalenceTest.bound(query);
      LogicalPlan plan = optimize(statement, TestStatistics.of(seeded(statement, query, 1))).plan();
      OrderBy orderBy = first(plan.root(), OrderBy.class);
      assertEquals(OptionalLong.of(1), orderBy.limit(), plan.explain());
      assertNull(first(plan.root(), Limit.class), plan.explain());
      assertNull(first(plan.root(), MultiplicityReducer.class), plan.explain());
      assertSameResults(statement, Planner.plan(statement), plan, query);
    }
    BoundStatement skipAndLimit =
        PlannerFixtures.bind("MATCH (p:Person) RETURN p.ID ORDER BY p.ID SKIP 2 LIMIT 3");
    OptimizedPlan folded =
        optimize(skipAndLimit, new StatisticsBuilder().node("Person", 10).build());
    OrderBy topK = first(folded.plan().root(), OrderBy.class);
    assertEquals(OptionalLong.of(2), topK.skip(), folded.plan().explain());
    assertEquals(OptionalLong.of(3), topK.limit(), folded.plan().explain());
    assertNull(first(folded.plan().root(), Limit.class), folded.plan().explain());
    assertNull(first(folded.plan().root(), MultiplicityReducer.class), folded.plan().explain());
    assertTrue(
        folded.trace().render().contains("LIMIT[SKIP 2,LIMIT 3]: folded into ORDER_BY"),
        folded.trace().render());
    assertSameResults(skipAndLimit, Planner.plan(skipAndLimit), folded.plan(), 0);

    BoundStatement skipOnly =
        PlannerFixtures.bind("MATCH (p:Person) RETURN p.ID ORDER BY p.ID SKIP 2");
    LogicalPlan plan =
        optimize(skipOnly, new StatisticsBuilder().node("Person", 10).build()).plan();
    assertTrue(first(plan.root(), Limit.class) != null, plan.explain());
    assertTrue(first(plan.root(), OrderBy.class).limit().isEmpty());
  }

  // 6.8 Redundant work removal.

  @Test
  void aUniqueKeyDistinctOverAScanIsRemoved() {
    BoundStatement statement = PlannerFixtures.bind("MATCH (p:Person) RETURN DISTINCT p.ID");
    LogicalPlan plan =
        optimize(statement, new StatisticsBuilder().node("Person", 10).build()).plan();
    assertNull(first(plan.root(), Distinct.class), plan.explain());
    // Removal runs before factorization, so no flatten is placed for the removed distinct.
    assertNull(first(plan.root(), Flatten.class), plan.explain());
    for (long seed = 1; seed <= 4; seed++) {
      InMemoryGraph graph = seeded(statement, 0, seed);
      assertEquals(
          PlanEquivalenceTest.sorted(
              LogicalPlanInterpreter.execute(Planner.plan(statement), graph)),
          PlanEquivalenceTest.sorted(LogicalPlanInterpreter.execute(plan, graph)));
    }
    BoundStatement eight = PlanEquivalenceTest.bound(8);
    LogicalPlan kept = optimize(eight, TestStatistics.of(seeded(eight, 8, 1))).plan();
    assertTrue(first(kept.root(), Distinct.class) != null, kept.explain());
  }

  @Test
  void aPrimaryKeyDistinctOverAMultiTableScanStays() {
    // Primary keys are unique per table only: n.ID values of different tables collide.
    BoundStatement statement = PlannerFixtures.bind("MATCH (n) RETURN DISTINCT n.ID");
    boolean collided = false;
    for (long seed = 1; seed <= PlanEquivalenceTest.SEEDS; seed++) {
      InMemoryGraph graph = seeded(statement, 0, seed);
      OptimizedPlan optimized = optimize(statement, TestStatistics.of(graph));
      LogicalPlan plan = optimized.plan();
      ScanNodeTable scan = first(plan.root(), ScanNodeTable.class);
      assertTrue(scan.tableIds().size() > 1, plan.explain());
      assertTrue(first(plan.root(), Distinct.class) != null, plan.explain());
      assertFalse(
          optimized.trace().render().contains("keys are unique over a scan"),
          optimized.trace().render());
      List<String> reference =
          PlanEquivalenceTest.sorted(
              LogicalPlanInterpreter.execute(Planner.plan(statement), graph));
      assertEquals(
          reference, PlanEquivalenceTest.sorted(LogicalPlanInterpreter.execute(plan, graph)));
      collided |= reference.size() < LogicalPlanInterpreter.rows(scan, graph).size();
    }
    assertTrue(collided, "some seeded graph has equal IDs in different tables");
  }

  @Test
  void aBareScanJoinSideIsDropped() {
    BoundStatement statement =
        PlannerFixtures.bind("MATCH (p:Person)-[:knows]->(q:Person) RETURN p.firstName");
    LogicalPlan reference = stripped(Planner.plan(statement));
    Extend extend = first(reference.root(), Extend.class);
    ScanNodeTable bare =
        new ScanNodeTable(
            extend.nbrNode(),
            first(reference.root(), ScanNodeTable.class).tableIds(),
            List.of(),
            List.of());
    HashJoin join = new HashJoin(List.of(extend.nbrNode().internalId()), extend, bare, List.of());
    LogicalPlan joined = PlanRewrites.replace(reference, reference.operatorId(extend), join);
    LogicalOperator removed =
        pass("RemoveUnnecessaryJoinOptimizer")
            .apply(joined.root(), PassContext.create(statement, Optional.empty(), 0));
    assertEquals(reference.root(), removed);
  }

  @Test
  void onlyAPlainBareScanOfAnInnerJoinIsDropped() {
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (p:Person)-[:knows]->(q:Person) WHERE q.ID = 7 RETURN p.firstName");
    LogicalPlan reference = stripped(Planner.plan(statement));
    Extend extend = first(reference.root(), Extend.class);
    Filter keyFilter = first(reference.root(), Filter.class);
    long qTable = scanOf(reference.root(), "q").tableIds().getFirst();
    ScanNodeTable lookup =
        new ScanNodeTable(
            extend.nbrNode(),
            List.of(qTable),
            List.of(),
            ScanNodeTableType.PRIMARY_KEY_SCAN,
            Optional.of(
                new PrimaryKeyScan(
                    (BoundExpression.PropertyExpression) keyFilter.predicate().children().get(0),
                    keyFilter.predicate().children().get(1),
                    IndexAccessMode.NATIVE)),
            List.of(),
            List.of(),
            null);
    ScanNodeTable bare = new ScanNodeTable(extend.nbrNode(), List.of(qTable), List.of(), List.of());
    PassContext context = PassContext.create(statement, Optional.empty(), 0);
    OptimizerPass removeJoin = pass("RemoveUnnecessaryJoinOptimizer");
    for (LogicalOperator join :
        List.of(
            new HashJoin(List.of(extend.nbrNode().internalId()), extend, lookup, List.of()),
            new HashJoin(List.of(extend.nbrNode().internalId()), lookup, extend, List.of()),
            new HashJoin(
                List.of(extend.nbrNode().internalId()),
                JoinType.LEFT,
                SipInfo.NONE,
                extend,
                bare,
                List.of(),
                null),
            new HashJoin(
                List.of(extend.nbrNode().internalId()),
                JoinType.COUNT,
                SipInfo.NONE,
                bare,
                extend,
                List.of(),
                null))) {
      LogicalOperator root =
          PlanRewrites.replace(reference, reference.operatorId(extend), join).root();
      assertSame(root, removeJoin.apply(root, context), describe(join));
    }
  }

  @Test
  void anOrderByUnderAKeylessAggregateIsRemovedKeepingItsLimit() {
    BoundStatement statement = PlannerFixtures.bind("MATCH (p:Person) RETURN COUNT(*)");
    LogicalPlan reference = stripped(Planner.plan(statement));
    ScanNodeTable scan = first(reference.root(), ScanNodeTable.class);
    OrderBy topTwo =
        new OrderBy(
            List.of(scan.node().internalId()),
            List.of(true),
            OptionalLong.empty(),
            OptionalLong.of(2),
            scan);
    LogicalPlan ordered = PlanRewrites.replace(reference, reference.operatorId(scan), topTwo);
    LogicalOperator factorized = Factorization.reconstruct(ordered.root());
    LogicalOperator removed =
        pass("RemoveUnnecessaryOrderByOptimizer")
            .apply(factorized, PassContext.create(statement, Optional.empty(), 0));
    assertNull(first(removed, OrderBy.class));
    Limit limit = first(removed, Limit.class);
    assertEquals(OptionalLong.of(2), limit.limit());
    // v0.22.1 re-emits the top-k limit above a new multiplicity reducer.
    assertTrue(limit.child() instanceof MultiplicityReducer, String.valueOf(limit.child()));
    LogicalPlan plan = new LogicalPlan(removed, reference.result());
    assertDoesNotThrow(() -> PlanValidator.validate(plan, statement, Checkpoint.PHYSICAL_MAPPING));
    InMemoryGraph graph = new InMemoryGraph(PlanEquivalenceTest.catalog());
    for (long i = 0; i < 5; i++) {
      graph.node("Person", "ID", i);
    }
    assertEquals(List.of(List.of(2L)), LogicalPlanInterpreter.execute(plan, graph));
  }

  @Test
  void anOrderByUnderANonCountStarAggregateStays() {
    BoundStatement statement = PlannerFixtures.bind("MATCH (p:Person) RETURN SUM(p.ID)");
    assertOrderByBelowAggregateStays(statement);
  }

  @Test
  void aFilterBetweenTheAggregateAndTheOrderByKeepsIt() {
    BoundStatement statement =
        PlannerFixtures.bind("MATCH (p:Person) WHERE p.ID > 1 RETURN COUNT(*)");
    assertOrderByBelowAggregateStays(statement);
  }

  /** Puts a top-two order-by right above the scan of {@code statement} and expects it kept. */
  private static void assertOrderByBelowAggregateStays(BoundStatement statement) {
    LogicalPlan reference = stripped(Planner.plan(statement));
    ScanNodeTable scan = first(reference.root(), ScanNodeTable.class);
    OrderBy topTwo =
        new OrderBy(
            List.of(scan.node().internalId()),
            List.of(true),
            OptionalLong.empty(),
            OptionalLong.of(2),
            scan);
    LogicalPlan ordered = PlanRewrites.replace(reference, reference.operatorId(scan), topTwo);
    LogicalOperator factorized = Factorization.reconstruct(ordered.root());
    LogicalOperator result =
        pass("RemoveUnnecessaryOrderByOptimizer")
            .apply(factorized, PassContext.create(statement, Optional.empty(), 0));
    assertSame(factorized, result);
    assertTrue(first(result, OrderBy.class) != null);
  }

  // 6.9 Direct relationship count.

  @Test
  void knowsIsCountedDirectlyUnlessFiltered() {
    BoundStatement statement =
        PlannerFixtures.bind("MATCH (a:Person)-[k:knows]->(b:Person) RETURN COUNT(*)");
    OptimizedPlan optimized =
        optimize(
            statement,
            new StatisticsBuilder().node("Person", 10).rel("knows", 30, 10, 5, 10, 5).build());
    LogicalOperator input = optimized.plan().root().children().getFirst();
    assertTrue(input instanceof CountRelTable count && count.rel().render().equals("k"));
    assertTrue(optimized.trace().render().contains("COUNT_REL_TABLE of k"));
    InMemoryGraph graph = new InMemoryGraph(PlanEquivalenceTest.catalog());
    InternalId a = graph.node("Person", "ID", 1L);
    InternalId b = graph.node("Person", "ID", 2L);
    graph.edge("knows", a, b);
    graph.edge("knows", b, a);
    assertEquals(List.of(List.of(2L)), LogicalPlanInterpreter.execute(optimized.plan(), graph));

    BoundStatement filtered =
        PlannerFixtures.bind(
            "MATCH (a:Person)-[k:knows]->(b:Person) WHERE a.firstName = \"A\" RETURN COUNT(*)");
    OptimizedPlan kept =
        optimize(
            filtered,
            new StatisticsBuilder().node("Person", 10).rel("knows", 30, 10, 5, 10, 5).build());
    assertNull(first(kept.plan().root(), CountRelTable.class), kept.plan().explain());
    assertTrue(kept.trace().render().contains("COUNT_REL_TABLE declined"));
  }

  /** {@code countPlan} with its scan of {@code a} replaced by {@code scan}, then the count pass. */
  private static OptimizedPlan countWithScan(BoundStatement statement, ScanNodeTable scan) {
    OptimizerPass replaceScan =
        new OptimizerPass() {
          @Override
          public String nativeName() {
            return "ReplaceScan";
          }

          @Override
          public boolean isNative() {
            return false;
          }

          @Override
          public Status status() {
            return Status.IMPLEMENTED;
          }

          @Override
          public LogicalOperator apply(LogicalOperator root, PassContext context) {
            // The count pass runs on a stand-in scan and reports into this step's trace; the
            // pipeline continues with the unchanged root, so the stand-in never reaches a
            // checkpoint.
            LogicalPlan plan = new LogicalPlan(root, statement.statementResult());
            LogicalOperator replaced =
                PlanRewrites.replace(plan, plan.operatorId(scanOf(root, "a")), scan).root();
            LogicalOperator counted = pass("CountRelTableOptimizer").apply(replaced, context);
            context.reason(
                first(counted, CountRelTable.class) == null ? "not counted" : "counted directly");
            return root;
          }
        };
    PlannerStatistics statistics =
        new StatisticsBuilder().node("Person", 10).rel("knows", 30, 10, 5, 10, 5).build();
    return Optimizer.optimize(
        statement,
        Optional.of(statistics),
        statistics.snapshotId(),
        PassSequence.nativeOrder().insertBefore("CountRelTableOptimizer", replaceScan));
  }

  @Test
  void aCountNeedsAPlainScanWithoutPushedPredicates() {
    BoundStatement statement =
        PlannerFixtures.bind("MATCH (a:Person)-[k:knows]->(b:Person) RETURN COUNT(*)");
    BoundStatement keyed =
        PlannerFixtures.bind(
            "MATCH (a:Person)-[k:knows]->(b:Person) WHERE a.ID = 7 AND a.firstName = \"A\""
                + " RETURN COUNT(*)");
    ScanNodeTable plain = scanOf(Planner.plan(statement).root(), "a");
    List<Filter> filters = all(Planner.plan(keyed).root(), Filter.class);
    BoundExpression keyEquality = null;
    BoundExpression nameEquality = null;
    for (Filter filter : filters) {
      for (BoundExpression conjunct : List.of(filter.predicate())) {
        if (conjunct.render().contains("a.ID")) {
          keyEquality = conjunct;
        } else if (conjunct.render().contains("a.firstName")) {
          nameEquality = conjunct;
        }
      }
    }
    assertTrue(keyEquality != null && nameEquality != null, Planner.plan(keyed).explain());
    ScanNodeTable lookup =
        new ScanNodeTable(
            plain.node(),
            plain.tableIds(),
            List.of(),
            ScanNodeTableType.PRIMARY_KEY_SCAN,
            Optional.of(
                new PrimaryKeyScan(
                    (BoundExpression.PropertyExpression) keyEquality.children().get(0),
                    keyEquality.children().get(1),
                    IndexAccessMode.NATIVE)),
            List.of(),
            List.of(),
            null);
    ScanNodeTable hinted =
        new ScanNodeTable(
            plain.node(),
            plain.tableIds(),
            List.of(),
            ScanNodeTableType.SCAN,
            Optional.empty(),
            List.of(
                new PushedPredicate(
                    (BoundExpression.PropertyExpression) nameEquality.children().get(0),
                    nameEquality)),
            List.of(),
            null);
    assertEquals(
        "counted directly", reasons(countWithScan(statement, plain), "ReplaceScan").getLast());
    List<String> lookupReasons = reasons(countWithScan(statement, lookup), "ReplaceScan");
    assertTrue(lookupReasons.getLast().equals("not counted"), String.join("\n", lookupReasons));
    assertTrue(
        lookupReasons.getFirst().contains("the node scan is a PRIMARY_KEY_SCAN, not a plain scan"),
        lookupReasons.getFirst());
    List<String> hintedReasons = reasons(countWithScan(statement, hinted), "ReplaceScan");
    assertTrue(hintedReasons.getLast().equals("not counted"), String.join("\n", hintedReasons));
    assertTrue(
        hintedReasons.getFirst().contains("a scan carries pushed predicates"),
        hintedReasons.getFirst());
  }

  // 6.10 Existence.

  @Test
  void queryThirtyExitsAfterTheFirstMatch() {
    BoundStatement statement = PlanEquivalenceTest.bound(30);
    InMemoryGraph graph = new InMemoryGraph(PlanEquivalenceTest.catalog());
    List<InternalId> authors = new ArrayList<>();
    for (long i = 0; i < 4; i++) {
      authors.add(graph.node("Person", "ID", i));
    }
    for (long i = 0; i < 12; i++) {
      InternalId author = authors.get((int) (i % authors.size()));
      InternalId post = graph.node("Post", "ID", 100 + i);
      graph.edge("postHasCreator", post, author);
      for (long r = 0; r < 3; r++) {
        InternalId comment = graph.node("Comment", "ID", 1000 + i * 10 + r);
        graph.edge("replyOfPost", comment, post);
        graph.edge("commentHasCreator", comment, author);
      }
    }
    OptimizedPlan optimized = optimize(statement, TestStatistics.of(graph));
    LogicalPlan plan = optimized.plan();
    Aggregate aggregate = first(plan.root(), Aggregate.class);
    assertTrue(
        aggregate.child() instanceof Limit limit && limit.limit().equals(OptionalLong.of(1)));
    assertTrue(
        aggregate.alternatives().stream().noneMatch(ExistenceCandidate.class::isInstance),
        "the existence candidate is consumed");
    assertTrue(
        optimized.trace().render().contains("existence check reads LIMIT 1"),
        optimized.trace().render());
    LogicalPlan reference = Planner.plan(statement);
    assertEquals(List.of(List.of(true)), LogicalPlanInterpreter.execute(reference, graph));
    assertEquals(List.of(List.of(true)), LogicalPlanInterpreter.execute(plan, graph));
    long optimizedEdges = LogicalPlanInterpreter.run(plan, graph).counters().edgesExpanded();
    long referenceEdges = LogicalPlanInterpreter.run(reference, graph).counters().edgesExpanded();
    assertTrue(optimizedEdges < referenceEdges, optimizedEdges + " vs " + referenceEdges);
  }

  @Test
  void existenceQueriesKeepTheirResultsWithAndWithoutMatches() {
    for (int query = 21; query <= 30; query++) {
      BoundStatement statement = PlanEquivalenceTest.bound(query);
      boolean matched = false;
      boolean unmatched = false;
      for (long seed = 1; seed <= PlanEquivalenceTest.SEEDS; seed++) {
        InMemoryGraph graph = seeded(statement, query, seed);
        LogicalPlan plan = optimize(statement, TestStatistics.of(graph)).plan();
        List<List<Object>> expected = NaiveMatcher.evaluate(statement, graph);
        assertEquals(expected, LogicalPlanInterpreter.execute(plan, graph), "q" + query);
        matched |= expected.equals(List.of(List.of(true)));
        unmatched |= expected.equals(List.of(List.of(false)));
      }
      assertTrue(matched && unmatched, "q" + query + " sees both outcomes");
    }
    for (boolean selfReply : List.of(true, false)) {
      InMemoryGraph graph = new InMemoryGraph(PlanEquivalenceTest.catalog());
      InternalId author = graph.node("Person", "ID", 1L);
      InternalId other = graph.node("Person", "ID", 2L);
      InternalId post = graph.node("Post", "ID", 1L);
      InternalId comment = graph.node("Comment", "ID", 1L);
      graph.edge("commentHasCreator", comment, author);
      graph.edge("replyOfPost", comment, post);
      graph.edge("postHasCreator", post, selfReply ? author : other);
      BoundStatement statement = PlanEquivalenceTest.bound(30);
      LogicalPlan plan = optimize(statement, TestStatistics.of(graph)).plan();
      assertEquals(List.of(List.of(selfReply)), LogicalPlanInterpreter.execute(plan, graph));
    }
  }

  @Test
  void aNullableCountedPropertyDeclinesTheExistenceRewrite() {
    BoundStatement statement =
        PlannerFixtures.bind("MATCH (p:Person) RETURN COUNT(p.firstName) > 0 AS present");
    OptimizedPlan optimized =
        optimize(statement, new StatisticsBuilder().node("Person", 10).build());
    Aggregate aggregate = first(optimized.plan().root(), Aggregate.class);
    assertFalse(aggregate.child() instanceof Limit, optimized.plan().explain());
    assertTrue(
        optimized.trace().render().contains("the counted expression p.firstName may be null"),
        optimized.trace().render());
  }
}
