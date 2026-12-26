package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizedPlan;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassContext;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.planner.CorrelatedScans;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.plan.AccumulateType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CrossProduct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ExpressionsScan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Limit;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.SemiMasker;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PlannerInvariantException;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskPosition;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipDependency;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipDirection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipInfo;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Optimizer passes over optional-match plans. */
class OptionalMatchOptimizerTest {

  /**
   * First clause, uncorrelated, unnested, correlated, chained, a WITH between legs, an aggregate
   * over null-extended rows, a limit above a left join, and a match over an optional variable.
   */
  private static final List<String> AUDITED =
      List.of(
          "OPTIONAL MATCH (a:Person) WHERE a.ID < 0 RETURN COUNT(*)",
          "OPTIONAL MATCH (a:Person)-[:knows]->(b:Person) RETURN a.ID, b.ID",
          "MATCH (a:Person) OPTIONAL MATCH (b:Organisation) WHERE b.ID = 1 RETURN a.ID, b.ID",
          "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE a.ID = 933 RETURN a.ID,"
              + " b.ID",
          "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN a.ID, b.ID",
          "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE b.firstName = 'Jan'"
              + " RETURN a.ID, b.ID",
          "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) OPTIONAL MATCH"
              + " (b)-[:knows]->(c:Person) RETURN a.ID, b.ID, c.ID",
          "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WITH a, b OPTIONAL MATCH"
              + " (b)-[:studyAt]->(o:Organisation) RETURN a.ID, b.ID, o.ID",
          "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN a.ID, COUNT(b)",
          "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN a.ID, b.ID LIMIT 3",
          "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) MATCH"
              + " (b)-[:knows]->(c:Person) RETURN a.ID, c.ID",
          "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN a.ID");

  private static BoundRegularQuery bind(String query) {
    return (BoundRegularQuery) PlannerFixtures.bind(query);
  }

  private static OptimizedPlan optimize(BoundStatement statement) {
    return Optimizer.optimize(statement, Optional.empty(), TestStatistics.SNAPSHOT);
  }

  private static NormalizedQueryPart finalPart(BoundRegularQuery statement) {
    return statement.singleQueries().getFirst().queryParts().getLast();
  }

  private static <T extends LogicalOperator> List<T> collect(LogicalOperator root, Class<T> type) {
    List<T> result = new ArrayList<>();
    List<LogicalOperator> pending = new ArrayList<>(List.of(root));
    while (!pending.isEmpty()) {
      LogicalOperator operator = pending.removeLast();
      if (type.isInstance(operator)) {
        result.add(type.cast(operator));
      }
      pending.addAll(operator.children());
    }
    return result;
  }

  private static HashJoin leftJoin(LogicalOperator root) {
    return collect(root, HashJoin.class).stream()
        .filter(join -> join.joinType() == JoinType.LEFT)
        .findFirst()
        .orElseThrow();
  }

  private static void assertSameResults(
      BoundRegularQuery statement, LogicalPlan plan, String label) {
    LogicalPlan reference = Planner.plan(statement);
    for (long seed = 1; seed <= PlanEquivalenceTest.SEEDS; seed++) {
      InMemoryGraph graph =
          InMemoryGraph.random(
              PlanEquivalenceTest.catalog(), seed, PlanEquivalenceTest.planted(statement));
      PlanEquivalenceTest.assertSameResult(
          finalPart(statement).projectionBody(),
          LogicalPlanInterpreter.execute(reference, graph),
          LogicalPlanInterpreter.execute(plan, graph),
          label + ", seed " + seed + "\n" + plan.explain());
    }
  }

  @Test
  void correlatedOptionalLegIsLinked() {
    OptimizedPlan optimized =
        optimize(
            bind("MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN a.ID, b.ID"));
    HashJoin left = leftJoin(optimized.plan().root());
    assertEquals(SipDependency.BUILD_DEPENDS_ON_PROBE, left.sipInfo().dependency());
    assertEquals(SipDirection.PROBE_TO_BUILD, left.sipInfo().direction());
    ExpressionsScan scan = collect(left.build(), ExpressionsScan.class).getFirst();
    assertEquals(
        CorrelatedScans.outerAccumulate(left),
        CorrelatedScans.link(optimized.plan().root()).get(scan));
    assertTrue(
        optimized.trace().render().contains("CorrelatedSubqueryUnnestSolver IMPLEMENTED changed"),
        optimized.trace().render());
  }

  @Test
  void chainedCorrelatedLegs() {
    LogicalPlan plan =
        optimize(
                bind(
                    "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) OPTIONAL MATCH"
                        + " (b)-[:knows]->(c:Person) RETURN a.ID, b.ID, c.ID"))
            .plan();
    List<HashJoin> lefts =
        collect(plan.root(), HashJoin.class).stream()
            .filter(join -> join.joinType() == JoinType.LEFT)
            .toList();
    assertEquals(2, lefts.size());
    var links = CorrelatedScans.link(plan.root());
    for (HashJoin left : lefts) {
      for (ExpressionsScan scan : collect(left.build(), ExpressionsScan.class)) {
        assertEquals(CorrelatedScans.outerAccumulate(left), links.get(scan));
      }
    }
    assertEquals(2, links.size());
  }

  @Test
  void unlinkedExpressionsScan() {
    NodeExpression a =
        (NodeExpression)
            bind("MATCH (a:Organisation) RETURN a")
                .statementResult()
                .columns()
                .getFirst()
                .expression();
    LogicalOperator scan = new ExpressionsScan(List.of(a.internalId()));
    assertThrows(PlannerInvariantException.class, () -> CorrelatedScans.link(scan));
    OptimizerRule solver = pass("CorrelatedSubqueryUnnestSolver");
    BoundRegularQuery statement =
        bind("MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN a.ID, b.ID");
    PassContext context = PassContext.create(statement, Optional.empty(), 0);
    assertThrows(PlannerInvariantException.class, () -> solver.apply(scan, context));
    // The planned correlated leg with its sides swapped: its expressions scan is no longer in the
    // build side of a hash join over an accumulate. The left join itself is solved.
    HashJoin left = leftJoin(Planner.plan(statement).root());
    HashJoin inner =
        new HashJoin(
            left.joinNodeIds(),
            left.valueConditions(),
            JoinType.INNER,
            SipInfo.NONE,
            left.build(),
            left.probe(),
            left.alternatives(),
            null);
    assertEquals(1, collect(inner.probe(), ExpressionsScan.class).size());
    PlannerInvariantException failure =
        assertThrows(PlannerInvariantException.class, () -> solver.apply(inner, context));
    assertTrue(failure.getMessage().contains("reads no outer accumulate"), failure.getMessage());
    HashJoin solved = assertInstanceOf(HashJoin.class, solver.apply(left, context));
    assertEquals(SipDependency.BUILD_DEPENDS_ON_PROBE, solved.sipInfo().dependency());
  }

  @Test
  void leftJoinWithAFilteredBuildSide() {
    BoundRegularQuery statement =
        bind(
            "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE a.ID = 933 RETURN"
                + " a.ID, b.ID");
    for (long seed = 1; seed <= 4; seed++) {
      InMemoryGraph graph =
          InMemoryGraph.random(
              PlanEquivalenceTest.catalog(), seed, PlanEquivalenceTest.planted(statement));
      LogicalPlan plan =
          Optimizer.optimize(
                  statement, Optional.of(TestStatistics.of(graph)), TestStatistics.SNAPSHOT)
              .plan();
      HashJoin left = leftJoin(plan.root());
      assertTrue(collect(left.probe(), SemiMasker.class).isEmpty(), plan.explain());
      assertFalse(left.sipInfo().equals(SipInfo.BUILD_TO_PROBE), plan.explain());
      PlanEquivalenceTest.assertSameResult(
          finalPart(statement).projectionBody(),
          LogicalPlanInterpreter.execute(Planner.plan(statement), graph),
          LogicalPlanInterpreter.execute(plan, graph),
          "seed " + seed);
    }
  }

  /**
   * Seed 5's statistics estimate the unnested leg's probe side (the person 933) at 1 row and its
   * build side at 3, so native probe-to-build SIP applies; seed 1 estimates both at 1, so it is
   * declined. Every seed returns the result of the plan without SIP.
   */
  @Test
  void leftJoinWithASmallProbeSide() {
    BoundRegularQuery statement =
        bind(
            "MATCH (a:Person) WHERE a.ID = 933 OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE"
                + " a.firstName = 'Jan' RETURN a.ID, b.ID");
    LogicalPlan withoutSip = optimize(statement).plan();
    assertEquals(SipInfo.NONE, leftJoin(withoutSip.root()).sipInfo(), withoutSip.explain());
    for (long seed = 1; seed <= 8; seed++) {
      InMemoryGraph graph =
          InMemoryGraph.random(
              PlanEquivalenceTest.catalog(), seed, PlanEquivalenceTest.planted(statement));
      OptimizedPlan optimized =
          Optimizer.optimize(
              statement, Optional.of(TestStatistics.of(graph)), TestStatistics.SNAPSHOT);
      LogicalPlan plan = optimized.plan();
      HashJoin left = leftJoin(plan.root());
      String trace = optimized.trace().render();
      if (seed == 5) {
        assertEquals(SipInfo.PROBE_TO_BUILD, left.sipInfo(), plan.explain());
        assertTrue(trace.contains("HASH_JOIN[a._ID]: PROBE_TO_BUILD, probe 1 < build 3"), trace);
        LogicalOperator probe = left.probe();
        while (probe instanceof LogicalOperator.Flatten flatten) {
          probe = flatten.child();
        }
        LogicalOperator.Accumulate accumulate =
            assertInstanceOf(LogicalOperator.Accumulate.class, probe, plan.explain());
        assertEquals(AccumulateType.REGULAR, accumulate.accumulateType());
        SemiMasker masker = assertInstanceOf(SemiMasker.class, accumulate.child(), plan.explain());
        assertEquals("_0_a._ID", masker.key().uniqueName());
        assertTrue(collect(left.build(), SemiMasker.class).isEmpty(), plan.explain());
      }
      if (seed == 1) {
        assertEquals(SipInfo.NONE, left.sipInfo(), plan.explain());
        assertTrue(
            trace.contains(
                "HASH_JOIN[a._ID]: probe-to-build SIP declined, probe 1 is not below build 1"),
            trace);
      }
      List<List<Object>> expected = LogicalPlanInterpreter.execute(withoutSip, graph);
      PlanEquivalenceTest.assertSameResult(
          finalPart(statement).projectionBody(),
          LogicalPlanInterpreter.execute(Planner.plan(statement), graph),
          expected,
          "seed " + seed + " without SIP\n" + withoutSip.explain());
      PlanEquivalenceTest.assertSameResult(
          finalPart(statement).projectionBody(),
          expected,
          LogicalPlanInterpreter.execute(plan, graph),
          "seed " + seed + "\n" + plan.explain());
    }
  }

  @Test
  void correlatedLegKeepsTheSolversSip() {
    BoundRegularQuery statement =
        bind("MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN a.ID, b.ID");
    InMemoryGraph graph =
        InMemoryGraph.random(
            PlanEquivalenceTest.catalog(), 1, PlanEquivalenceTest.planted(statement));
    OptimizedPlan optimized =
        Optimizer.optimize(
            statement, Optional.of(TestStatistics.of(graph)), TestStatistics.SNAPSHOT);
    HashJoin left = leftJoin(optimized.plan().root());
    assertEquals(SipDependency.BUILD_DEPENDS_ON_PROBE, left.sipInfo().dependency());
    assertEquals(SemiMaskPosition.NONE, left.sipInfo().position());
    assertTrue(optimized.trace().render().contains("SIP declined, correlated leg"));
  }

  @Test
  void bareSideOverAnOptionalKeyKept() {
    // MATCH (a) OPTIONAL MATCH (a)-[:knows]->(b) leaves b._ID null-extended; an inner join of it
    // with a bare scan of b must stay, or the null rows would survive.
    BoundRegularQuery statement =
        bind(
            "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) MATCH"
                + " (b)-[:knows]->(c:Person) RETURN a.ID, c.ID");
    LogicalPlan planned = Planner.plan(statement);
    HashJoin left = leftJoin(planned.root());
    NodeExpression b =
        collect(left.build(), LogicalOperator.Extend.class).stream()
            .map(LogicalOperator.Extend::nbrNode)
            .filter(n -> n.variableName().equals("b"))
            .findFirst()
            .orElseThrow();
    LogicalOperator bareB =
        new ScanNodeTable(b, List.of(b.entries().getFirst().oid().value()), List.of(), List.of());
    HashJoin join = new HashJoin(List.of(b.internalId()), left, bareB, List.of());
    LogicalOperator result =
        pass("RemoveUnnecessaryJoinOptimizer")
            .apply(join, PassContext.create(statement, Optional.empty(), 0));
    assertEquals(join, result);
    // The kept join, the hand-built one, and the left join alone on seeded graphs: the inner join
    // drops every null-extended b, which the left join alone would keep.
    boolean leftKeepsANullB = false;
    for (long seed = 1; seed <= PlanEquivalenceTest.SEEDS; seed++) {
      InMemoryGraph graph =
          InMemoryGraph.random(
              PlanEquivalenceTest.catalog(), seed, PlanEquivalenceTest.planted(statement));
      List<Map<String, Object>> handBuilt = LogicalPlanInterpreter.rows(join, graph);
      assertEquals(
          sortedRows(handBuilt),
          sortedRows(LogicalPlanInterpreter.rows(result, graph)),
          "seed " + seed);
      for (Map<String, Object> row : handBuilt) {
        assertTrue(row.get(b.internalId().uniqueName()) != null, "seed " + seed + ": " + row);
      }
      for (Map<String, Object> row : LogicalPlanInterpreter.rows(left, graph)) {
        leftKeepsANullB |= row.get(b.internalId().uniqueName()) == null;
      }
    }
    assertTrue(leftKeepsANullB, "some seed has a person without a knows edge");
    assertSameResults(statement, optimize(statement).plan(), "bare side over an optional key");
    // The same join over a non-optional probe is removed, as before.
    HashJoin plain =
        new HashJoin(
            List.of(b.internalId()),
            collect(left.build(), LogicalOperator.Extend.class).getFirst(),
            bareB,
            List.of());
    assertInstanceOf(
        LogicalOperator.Extend.class,
        pass("RemoveUnnecessaryJoinOptimizer")
            .apply(plain, PassContext.create(statement, Optional.empty(), 0)));
  }

  private static List<String> sortedRows(List<Map<String, Object>> rows) {
    List<String> result = new ArrayList<>();
    for (Map<String, Object> row : rows) {
      result.add(new java.util.TreeMap<>(row).toString());
    }
    result.sort(null);
    return result;
  }

  private static OptimizerRule pass(String name) {
    return PassSequence.nativeOrder().steps().stream()
        .filter(pass -> pass.name().equals(name))
        .findFirst()
        .orElseThrow()
        .rule();
  }

  @Test
  void limitStopsAtALeftJoin() {
    LogicalPlan plan =
        optimize(
                bind(
                    "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN a.ID, b.ID"
                        + " LIMIT 3"))
            .plan();
    HashJoin left = leftJoin(plan.root());
    assertTrue(collect(left, Limit.class).isEmpty(), plan.explain());
  }

  @Test
  void unusedOptionalPayloadPruned() {
    BoundRegularQuery statement =
        bind("MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN a.ID");
    LogicalPlan plan = optimize(statement).plan();
    HashJoin left = leftJoin(plan.root());
    // No property payload: the build side holds only node internal IDs, and every expression the
    // join adds to its probe's scope is one. Whether the extension's b._ID itself may stay is open
    // (the scenario says "no build payload"; projection push-down keeps internal IDs by design).
    List<String> keys = new ArrayList<>();
    for (var condition : left.conditions()) {
      keys.add(condition.buildKey().uniqueName());
    }
    assertEquals(List.of("_0_a._ID"), keys);
    for (BoundExpression expression : left.build().schema().expressionsInScope()) {
      assertTrue(
          expression instanceof BoundExpression.PropertyExpression property
              && property.isInternalId(),
          expression.uniqueName() + "\n" + plan.explain());
    }
    assertSameResults(statement, plan, "pruned payload");
    // One row per knows match of a person, and one per person without a knows edge.
    for (long seed = 1; seed <= PlanEquivalenceTest.SEEDS; seed++) {
      InMemoryGraph graph =
          InMemoryGraph.random(
              PlanEquivalenceTest.catalog(), seed, PlanEquivalenceTest.planted(statement));
      long person = graph.tableId("Person");
      long[] matches = new long[graph.rows(person).size()];
      for (InMemoryGraph.Edge edge : graph.edges(graph.tableId("knows"))) {
        if (edge.src().tableId() == person && edge.dst().tableId() == person) {
          matches[(int) edge.src().offset()]++;
        }
      }
      long expected = 0;
      for (long count : matches) {
        expected += Math.max(1, count);
      }
      assertEquals(expected, LogicalPlanInterpreter.execute(plan, graph).size(), "seed " + seed);
    }
  }

  @Test
  void predicateOverTheOptionalSideStaysAbove() {
    BoundRegularQuery statement =
        bind(
            "MATCH (a:Person) OPTIONAL MATCH (b:Organisation) WHERE b.ID = 1 WITH a, b WHERE"
                + " b.name = 'x' RETURN a.ID");
    LogicalPlan planned = Planner.plan(statement);
    CrossProduct crossProduct = collect(planned.root(), CrossProduct.class).getFirst();
    Filter onB =
        collect(planned.root(), Filter.class).stream()
            .filter(f -> f.predicate().render().contains("b.name"))
            .findFirst()
            .orElseThrow();
    LogicalOperator above = new Filter(onB.predicate(), crossProduct);
    LogicalOperator root =
        pass("FilterPushDownOptimizer")
            .apply(above, PassContext.create(statement, Optional.empty(), 0));
    assertInstanceOf(Filter.class, root);
    CrossProduct kept = collect(root, CrossProduct.class).getFirst();
    assertEquals(AccumulateType.OPTIONAL_, kept.accumulateType());
    assertTrue(
        collect(kept, Filter.class).stream().noneMatch(f -> f.predicate().equals(onB.predicate())));
  }

  @Test
  void countOfAnOptionalNode() {
    OptimizedPlan optimized =
        optimize(
            bind("MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN COUNT(b) > 0"));
    assertTrue(collect(optimized.plan().root(), Limit.class).isEmpty(), optimized.plan().explain());
    assertTrue(optimized.trace().render().contains("may be null"), optimized.trace().render());
  }

  @Test
  void optimizedOptionalPlansPassEveryCheckpoint() {
    for (String query : AUDITED) {
      BoundRegularQuery statement = bind(query);
      PlanValidator.validate(
          optimize(statement).plan(), statement, PlanValidator.Checkpoint.PHYSICAL_MAPPING);
    }
  }

  /**
   * Every prefix of the native pass sequence, completed by factorization, returns the unoptimized
   * plan's result on optional plans, without and with statistics.
   */
  @Test
  void everyPassPreservesResultsOnOptionalPlans() {
    List<OptimizerRule> passes =
        PassSequence.nativeOrder().steps().stream().map(PassSequence.Step::rule).toList();
    OptimizerRule factorization =
        passes.stream()
            .filter(pass -> pass.name().equals("FactorizationRewriter"))
            .findFirst()
            .orElseThrow();
    for (String query : AUDITED) {
      BoundRegularQuery statement = bind(query);
      for (int last = 2; last < passes.size(); last++) {
        List<OptimizerRule> prefix = new ArrayList<>(passes.subList(0, last + 1));
        if (!prefix.contains(factorization)) {
          prefix.add(factorization);
        }
        LogicalPlan plan =
            Optimizer.optimize(
                    statement, Optional.empty(), TestStatistics.SNAPSHOT, PassSequence.of(prefix))
                .plan();
        assertSameResults(statement, plan, query + " through " + passes.get(last).name());
      }
      for (long seed = 1; seed <= 4; seed++) {
        InMemoryGraph graph =
            InMemoryGraph.random(
                PlanEquivalenceTest.catalog(), seed, PlanEquivalenceTest.planted(statement));
        LogicalPlan withStatistics =
            Optimizer.optimize(
                    statement, Optional.of(TestStatistics.of(graph)), TestStatistics.SNAPSHOT)
                .plan();
        PlanEquivalenceTest.assertSameResult(
            finalPart(statement).projectionBody(),
            LogicalPlanInterpreter.execute(Planner.plan(statement), graph),
            LogicalPlanInterpreter.execute(withStatistics, graph),
            query + " with statistics, seed " + seed + "\n" + withStatistics.explain());
      }
    }
  }
}
