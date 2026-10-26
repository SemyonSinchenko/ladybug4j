package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.BoundValue;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryGraph.InternalId;
import io.github.semyonsinchenko.ladybug4j.main.planner.LogicalPlanInterpreter.WorkCounters;
import io.github.semyonsinchenko.ladybug4j.optimizer.CardinalityEstimator;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizedPlan;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerPass;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassContext;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics.PrimaryKeyIndex;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.planner.BooleanFolding;
import io.github.semyonsinchenko.ladybug4j.planner.Factorization;
import io.github.semyonsinchenko.ladybug4j.planner.IndexAccessMode;
import io.github.semyonsinchenko.ladybug4j.planner.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.CountRelTable;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Distinct;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.EmptyResult;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.HashJoin;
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
import io.github.semyonsinchenko.ladybug4j.planner.PushedPredicate;
import io.github.semyonsinchenko.ladybug4j.planner.ScanNodeTableType;
import io.github.semyonsinchenko.ladybug4j.planner.SemiMaskPosition;
import io.github.semyonsinchenko.ladybug4j.planner.SemiMaskTargets;
import io.github.semyonsinchenko.ladybug4j.planner.SipDependency;
import io.github.semyonsinchenko.ladybug4j.planner.SipDirection;
import io.github.semyonsinchenko.ladybug4j.planner.SipInfo;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/** The rewrite passes of the stage-17 optimizer, scenario by scenario (tasks 6.1 to 6.11). */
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
      if (pass.nativeName().equals(name) && pass.status() == OptimizerPass.Status.IMPLEMENTED) {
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

  @Test
  void queryThreeChoosesAPrimaryKeyScanByIndexMode() {
    BoundStatement statement = PlanEquivalenceTest.bound(3);
    for (IndexAccessMode mode : IndexAccessMode.values()) {
      OptimizedPlan optimized = optimize(statement, queryThreeStatistics(PrimaryKeyIndex.of(mode)));
      ScanNodeTable post = postScan(optimized.plan());
      assertEquals(ScanNodeTableType.PRIMARY_KEY_SCAN, post.scanType(), mode.name());
      assertEquals(mode, post.primaryKeyScan().orElseThrow().mode());
      for (Filter filter : all(optimized.plan().root(), Filter.class)) {
        assertFalse(filter.predicate().render().contains("post.ID"), optimized.plan().explain());
      }
      assertTrue(
          optimized.trace().render().contains("PRIMARY_KEY_SCAN mode=" + mode),
          optimized.trace().render());
    }
    OptimizedPlan fallback =
        optimize(statement, queryThreeStatistics(PrimaryKeyIndex.scan("index is a placeholder")));
    ScanNodeTable post = postScan(fallback.plan());
    assertEquals(ScanNodeTableType.SCAN, post.scanType());
    assertTrue(
        all(fallback.plan().root(), Filter.class).stream()
            .anyMatch(filter -> filter.predicate().render().contains("post.ID")));
    assertTrue(
        fallback.trace().render().contains("scan fallback, index is a placeholder"),
        fallback.trace().render());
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
    assertTrue(after.child() instanceof Filter below && below.child() instanceof ScanNodeTable);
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
        optimize(statement, queryThreeStatistics(PrimaryKeyIndex.of(IndexAccessMode.NATIVE)))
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

  // 6.6 Hash-join SIP.

  @Test
  void queryOneMasksTheProbeFromItsFilteredBuilds() {
    BoundStatement statement = PlanEquivalenceTest.bound(1);
    LogicalPlan plan = optimize(statement, TestStatistics.of(seeded(statement, 1, 1))).plan();
    int joins = 0;
    for (int id = 0; id < plan.operators().size(); id++) {
      if (!(plan.operator(id) instanceof HashJoin join)
          || all(join.build(), Filter.class).isEmpty()) {
        continue;
      }
      joins++;
      assertEquals(SipInfo.BUILD_TO_PROBE, join.sipInfo(), plan.explain());
      LogicalOperator root = join.build();
      while (root
          instanceof io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Flatten f) {
        root = f.child();
      }
      SemiMasker masker = (SemiMasker) root;
      assertTrue(join.joinNodeIds().contains(masker.key()));
      int maskerId = -1;
      for (int i = id; i < plan.operators().size(); i++) {
        if (plan.operator(i) == masker) {
          maskerId = i;
          break;
        }
      }
      for (int target : SemiMaskTargets.resolve(plan, maskerId)) {
        assertTrue(target > id && target < plan.operatorId(join.build()), "probe-side target");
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
    List<OptimizerPass> passes = new ArrayList<>(PassSequence.nativeOrder().passes());
    passes.add(passes.indexOf(pass("HashJoinSIPOptimizer")), prohibit);
    PlannerStatistics statistics = TestStatistics.of(seeded(statement, 1, 1));
    OptimizedPlan optimized =
        Optimizer.optimize(
            statement, Optional.of(statistics), statistics.snapshotId(), PassSequence.of(passes));
    assertTrue(all(optimized.plan().root(), SemiMasker.class).isEmpty());
    assertTrue(optimized.trace().render().contains("SIP declined, PROHIBIT"));
  }

  @Test
  void aPrimaryKeyScanIsNeverAMaskTarget() {
    BoundStatement statement = PlanEquivalenceTest.bound(21);
    List<OptimizerPass> passes = new ArrayList<>(PassSequence.nativeOrder().passes());
    passes.set(
        0, JoinOrderTest.forced(statement, "HJ(p._ID){Filter()S(p)}{E(p)Filter()Filter()S(p2)}"));
    PlannerStatistics statistics =
        new StatisticsBuilder()
            .node("Person", 1000, "firstName", 20, "lastName", 400)
            .node("Post", 3000)
            .rel("likePost", 4000, 600, 30, 2000, 10)
            .build();
    OptimizedPlan optimized =
        Optimizer.optimize(
            statement, Optional.of(statistics), statistics.snapshotId(), PassSequence.of(passes));
    HashJoin join = first(optimized.plan().root(), HashJoin.class);
    assertTrue(
        first(join.probe(), ScanNodeTable.class).primaryKeyScan().isPresent(),
        optimized.plan().explain());
    assertNull(first(join.build(), SemiMasker.class), optimized.plan().explain());
    assertTrue(
        optimized
            .trace()
            .render()
            .contains("build-to-probe SIP declined, no target on the probe side"),
        optimized.trace().render());
  }

  @Test
  void sipKeepsResultsAndSavesProbeWork() {
    for (int query : new int[] {1, 2, 4, 6}) {
      BoundStatement statement = PlanEquivalenceTest.bound(query);
      List<OptimizerPass> withoutSip = new ArrayList<>(PassSequence.nativeOrder().passes());
      int sip = withoutSip.indexOf(pass("HashJoinSIPOptimizer"));
      withoutSip.set(sip, noOp("HashJoinSIPOptimizer"));
      boolean saved = false;
      for (long seed = 1; seed <= PlanEquivalenceTest.SEEDS; seed++) {
        InMemoryGraph graph = seeded(statement, query, seed);
        PlannerStatistics statistics = TestStatistics.of(graph);
        LogicalPlan masked = optimize(statement, statistics).plan();
        LogicalPlan unmasked =
            Optimizer.optimize(
                    statement,
                    Optional.of(statistics),
                    statistics.snapshotId(),
                    PassSequence.of(withoutSip))
                .plan();
        assertEquals(
            PlanEquivalenceTest.sorted(LogicalPlanInterpreter.execute(unmasked, graph)),
            PlanEquivalenceTest.sorted(LogicalPlanInterpreter.execute(masked, graph)));
        if (all(masked.root(), SemiMasker.class).isEmpty()) {
          continue;
        }
        WorkCounters with = LogicalPlanInterpreter.run(masked, graph).counters();
        WorkCounters without = LogicalPlanInterpreter.run(unmasked, graph).counters();
        assertTrue(
            with.edgesExpanded() <= without.edgesExpanded()
                && scanRows(masked, with) <= scanRows(unmasked, without),
            "q" + query + " seed " + seed);
        saved |=
            with.edgesExpanded() < without.edgesExpanded()
                || scanRows(masked, with) < scanRows(unmasked, without);
      }
      assertTrue(saved, "q" + query + ": some seeded build side filters keys");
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
    LogicalPlan plan = new LogicalPlan(removed, reference.result());
    assertDoesNotThrow(() -> PlanValidator.validate(plan, statement, Checkpoint.PHYSICAL_MAPPING));
    InMemoryGraph graph = new InMemoryGraph(PlanEquivalenceTest.catalog());
    for (long i = 0; i < 5; i++) {
      graph.node("Person", "ID", i);
    }
    assertEquals(List.of(List.of(2L)), LogicalPlanInterpreter.execute(plan, graph));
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

  // 6.11 Estimates on the final plan.

  @Test
  void everyOperatorCarriesAnEstimateAndTheRootCostIsTheModelCost() {
    for (int query = 1; query <= 30; query++) {
      BoundStatement statement = PlanEquivalenceTest.bound(query);
      PlannerStatistics statistics = TestStatistics.of(seeded(statement, query, 3));
      LogicalPlan plan = optimize(statement, statistics).plan();
      String explain = plan.explain();
      int lines = explain.split("\n  ?\\s*estimate: ", -1).length - 1;
      assertEquals(plan.operators().size(), lines, explain);
      assertEquals(
          CardinalityEstimator.of(statement, statistics, CardinalityEstimator.Mode.FINAL)
              .cost(plan.root()),
          plan.estimates().orElseThrow().cost(0),
          "q" + query);
    }
  }
}
