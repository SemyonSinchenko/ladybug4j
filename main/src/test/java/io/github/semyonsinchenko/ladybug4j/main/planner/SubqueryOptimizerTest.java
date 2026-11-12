package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizedPlan;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerPass;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassContext;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.planner.CorrelatedScans;
import io.github.semyonsinchenko.ladybug4j.planner.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.ExpressionsScan;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Limit;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.OrderBy;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.SemiMasker;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.SemiMaskPosition;
import io.github.semyonsinchenko.ladybug4j.planner.SipDependency;
import io.github.semyonsinchenko.ladybug4j.planner.SipDirection;
import io.github.semyonsinchenko.ladybug4j.planner.SipInfo;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** The native optimizer passes over mark and count joins (change 117, design D5). */
class SubqueryOptimizerTest {

  static final String CORRELATED_EXISTS =
      "MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE b.ID > a.ID } RETURN"
          + " a.ID";
  static final String CORRELATED_COUNT =
      "MATCH (a:Person) RETURN a.ID, COUNT { MATCH (a)-[:knows]->(b:Person) WHERE b.ID > a.ID }";
  static final String NESTED_CORRELATED =
      "MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE b.ID > a.ID AND"
          + " EXISTS { MATCH (b)-[:knows]->(c:Person) WHERE c.ID > b.ID } } RETURN a.ID";

  private static BoundRegularQuery bind(String query) {
    return (BoundRegularQuery) PlannerFixtures.bind(query);
  }

  private static OptimizedPlan optimize(String query) {
    return Optimizer.optimize(bind(query), Optional.empty(), TestStatistics.SNAPSHOT);
  }

  static <T> List<T> collect(LogicalOperator root, Class<T> type) {
    List<T> result = new ArrayList<>();
    collect(root, type, result);
    return result;
  }

  private static <T> void collect(LogicalOperator operator, Class<T> type, List<T> out) {
    if (type.isInstance(operator)) {
      out.add(type.cast(operator));
    }
    for (LogicalOperator child : operator.children()) {
      collect(child, type, out);
    }
  }

  static List<HashJoin> joins(LogicalOperator root, JoinType type) {
    return collect(root, HashJoin.class).stream().filter(j -> j.joinType() == type).toList();
  }

  @Test
  void correlatedSubqueriesAreLinked() {
    for (String query : List.of(CORRELATED_EXISTS, CORRELATED_COUNT)) {
      OptimizedPlan optimized = optimize(query);
      LogicalPlan plan = optimized.plan();
      List<HashJoin> legs =
          collect(plan.root(), HashJoin.class).stream()
              .filter(join -> CorrelatedScans.outerAccumulate(join) != null)
              .toList();
      assertEquals(1, legs.size(), plan.explain());
      HashJoin leg = legs.getFirst();
      assertTrue(
          leg.joinType() == JoinType.MARK || leg.joinType() == JoinType.COUNT, plan.explain());
      assertEquals(SipDependency.BUILD_DEPENDS_ON_PROBE, leg.sipInfo().dependency());
      assertEquals(SipDirection.PROBE_TO_BUILD, leg.sipInfo().direction());
      ExpressionsScan scan = collect(leg.build(), ExpressionsScan.class).getFirst();
      assertEquals(
          CorrelatedScans.outerAccumulate(leg), CorrelatedScans.link(plan.root()).get(scan));
      assertTrue(
          optimized.trace().render().contains("CorrelatedSubqueryUnnestSolver IMPLEMENTED changed"),
          optimized.trace().render());
    }
  }

  @Test
  void nestedCorrelatedSubqueries() {
    LogicalPlan plan = optimize(NESTED_CORRELATED).plan();
    List<HashJoin> marks = joins(plan.root(), JoinType.MARK);
    assertEquals(2, marks.size(), plan.explain());
    var links = CorrelatedScans.link(plan.root());
    assertEquals(2, links.size(), plan.explain());
    for (HashJoin mark : marks) {
      assertTrue(CorrelatedScans.outerAccumulate(mark) != null, plan.explain());
      assertEquals(SipDependency.BUILD_DEPENDS_ON_PROBE, mark.sipInfo().dependency());
      // Each scan of a join's own build side, outside a nested leg's build, reads its accumulate.
      for (ExpressionsScan scan : collect(mark.build(), ExpressionsScan.class)) {
        boolean nested = false;
        for (HashJoin other : marks) {
          nested |= other != mark && contains(mark.build(), other) && contains(other.build(), scan);
        }
        if (!nested) {
          assertEquals(CorrelatedScans.outerAccumulate(mark), links.get(scan), plan.explain());
        }
      }
    }
  }

  static boolean contains(LogicalOperator root, LogicalOperator target) {
    if (root == target) {
      return true;
    }
    for (LogicalOperator child : root.children()) {
      if (contains(child, target)) {
        return true;
      }
    }
    return false;
  }

  static final String FILTERED_BUILD =
      "MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE b.ID = 3 } RETURN a.ID";
  static final String SMALL_PROBE_EXISTS =
      "MATCH (a:Person) WHERE a.ID = 1 AND EXISTS { MATCH (a)-[:knows]->(b:Person) } RETURN a.ID";
  static final String SMALL_PROBE_COUNT =
      "MATCH (a:Person) WHERE a.ID = 1 RETURN a.ID, COUNT { MATCH (a)-[:knows]->(b:Person) }";
  static final String PATTERN = "MATCH (a:Person) WHERE (a)-[:knows]->(:Person) RETURN a.ID";
  static final String NEGATED_LIMIT =
      "MATCH (a:Person) WHERE NOT (a)-[:knows]->(:Person) RETURN a.ID LIMIT 3";
  static final String NEGATED =
      "MATCH (a:Person)-[:knows]->(b:Person) WHERE NOT (b)-[:knows]->(a) RETURN COUNT(*)";
  static final String Q8_SHAPE =
      "MATCH"
          + " (t1:Tag)<-[:postHasTag]-(m:Post)<-[:replyOfPost]-(c:Comment)-[:commentHasTag]->(t2:Tag)"
          + " WHERE NOT (c)-[:commentHasTag]->(t1) AND t1.ID <> t2.ID RETURN COUNT(*)";
  static final String Q9_SHAPE =
      "MATCH (p1:Person)-[:knows]->(p2:Person)-[:knows]->(p3:Person)-[:hasInterest]->(t:Tag) WHERE"
          + " NOT (p1)-[:knows]->(p3) AND id(p1) <> id(p3) RETURN COUNT(*)";

  /** The subquery plans of design D5's audit. */
  static final List<String> AUDITED =
      List.of(
          PATTERN,
          NEGATED,
          FILTERED_BUILD,
          SMALL_PROBE_EXISTS,
          SMALL_PROBE_COUNT,
          CORRELATED_EXISTS,
          CORRELATED_COUNT,
          NESTED_CORRELATED,
          NEGATED_LIMIT,
          "MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE EXISTS { MATCH"
              + " (b)-[:knows]->(c:Person) } } RETURN a.ID",
          "MATCH (a:Person) RETURN a.ID, COUNT { MATCH (a)-[:knows]->(b:Person) } AS n ORDER BY n"
              + " DESC, a.ID LIMIT 5",
          "MATCH (a:Person) WITH a, COUNT { MATCH (a)-[:knows]->(b:Person) } AS n WHERE n > 1"
              + " RETURN a.ID, n",
          "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN a.ID, EXISTS { MATCH"
              + " (b)-[:knows]->(c:Person) }",
          "MATCH (a:Person) WHERE EXISTS { MATCH (b:Person) WHERE b.ID = 3 } RETURN a.ID",
          Q8_SHAPE,
          Q9_SHAPE);

  private static NormalizedQueryPart finalPart(BoundRegularQuery statement) {
    return statement.singleQueries().getFirst().queryParts().getLast();
  }

  private static InMemoryGraph graph(BoundStatement statement, long seed) {
    return InMemoryGraph.random(
        PlanEquivalenceTest.catalog(), seed, PlanEquivalenceTest.planted(statement));
  }

  private static void assertSameResults(
      BoundRegularQuery statement, LogicalPlan plan, int seeds, String label) {
    LogicalPlan reference = Planner.plan(statement);
    for (long seed = 1; seed <= seeds; seed++) {
      InMemoryGraph graph = graph(statement, seed);
      PlanEquivalenceTest.assertSameResult(
          finalPart(statement).projectionBody(),
          LogicalPlanInterpreter.execute(reference, graph),
          LogicalPlanInterpreter.execute(plan, graph),
          label + ", seed " + seed + "\n" + plan.explain());
    }
  }

  private static LogicalPlan withStatistics(BoundStatement statement, long seed) {
    return Optimizer.optimize(
            statement,
            Optional.of(TestStatistics.of(graph(statement, seed))),
            TestStatistics.SNAPSHOT)
        .plan();
  }

  private static OptimizerPass pass(String name) {
    for (OptimizerPass pass : PassSequence.nativeOrder().passes()) {
      if (pass.nativeName().equals(name)) {
        return pass;
      }
    }
    throw new AssertionError("no pass " + name);
  }

  private static PassSequence withoutSip() {
    return PassSequence.nativeOrder()
        .replace(
            "HashJoinSIPOptimizer",
            new OptimizerPass() {
              @Override
              public String nativeName() {
                return "HashJoinSIPOptimizer";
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
            });
  }

  @Test
  void markJoinWithAFilteredBuildSide() {
    BoundRegularQuery statement = bind(FILTERED_BUILD);
    for (long seed = 1; seed <= 4; seed++) {
      LogicalPlan plan = withStatistics(statement, seed);
      HashJoin mark = joins(plan.root(), JoinType.MARK).getFirst();
      assertTrue(collect(mark.probe(), SemiMasker.class).isEmpty(), plan.explain());
      assertNotEquals(SipInfo.BUILD_TO_PROBE, mark.sipInfo(), plan.explain());
      LogicalPlan noSip =
          Optimizer.optimize(
                  statement,
                  Optional.of(TestStatistics.of(graph(statement, seed))),
                  TestStatistics.SNAPSHOT,
                  withoutSip())
              .plan();
      InMemoryGraph graph = graph(statement, seed);
      PlanEquivalenceTest.assertSameResult(
          finalPart(statement).projectionBody(),
          LogicalPlanInterpreter.execute(noSip, graph),
          LogicalPlanInterpreter.execute(plan, graph),
          "seed " + seed);
    }
  }

  @Test
  void markAndCountJoinsWithASmallProbeSide() {
    for (String query : List.of(SMALL_PROBE_EXISTS, SMALL_PROBE_COUNT)) {
      BoundRegularQuery statement = bind(query);
      boolean masked = false;
      for (long seed = 1; seed <= 4; seed++) {
        LogicalPlan plan = withStatistics(statement, seed);
        HashJoin join =
            collect(plan.root(), HashJoin.class).stream()
                .filter(j -> j.joinType() == JoinType.MARK || j.joinType() == JoinType.COUNT)
                .findFirst()
                .orElseThrow();
        masked |= join.sipInfo().equals(SipInfo.PROBE_TO_BUILD);
        assertNotEquals(SipInfo.BUILD_TO_PROBE, join.sipInfo(), plan.explain());
        assertSameResults(statement, plan, 4, query);
        InMemoryGraph graph = graph(statement, seed);
        LogicalPlan noSip =
            Optimizer.optimize(
                    statement,
                    Optional.of(TestStatistics.of(graph)),
                    TestStatistics.SNAPSHOT,
                    withoutSip())
                .plan();
        PlanEquivalenceTest.assertSameResult(
            finalPart(statement).projectionBody(),
            LogicalPlanInterpreter.execute(noSip, graph),
            LogicalPlanInterpreter.execute(plan, graph),
            query + " against the plan without SIP, seed " + seed);
      }
      assertTrue(masked, query + " never got probe-to-build SIP");
    }
  }

  @Test
  void correlatedLegKeepsTheSolversSip() {
    for (String query : List.of(CORRELATED_EXISTS, CORRELATED_COUNT)) {
      LogicalPlan plan = withStatistics(bind(query), 1);
      for (HashJoin join : collect(plan.root(), HashJoin.class)) {
        // The correlated join itself gets no mask; joins inside its build side may.
        if (join.joinType() != JoinType.INNER && CorrelatedScans.outerAccumulate(join) != null) {
          assertTrue(collect(join.probe(), SemiMasker.class).isEmpty(), plan.explain());
          assertEquals(SemiMaskPosition.NONE, join.sipInfo().position(), plan.explain());
          assertEquals(SipDependency.BUILD_DEPENDS_ON_PROBE, join.sipInfo().dependency());
        }
      }
    }
  }

  @Test
  void markJoinKept() {
    BoundRegularQuery statement = bind(PATTERN);
    LogicalPlan plan = optimize(PATTERN).plan();
    assertEquals(1, joins(plan.root(), JoinType.MARK).size(), plan.explain());
    assertSameResults(statement, plan, PlanEquivalenceTest.SEEDS, PATTERN);
  }

  @Test
  void limitStopsAtAMarkJoin() {
    BoundRegularQuery statement = bind(NEGATED_LIMIT);
    LogicalPlan plan = optimize(NEGATED_LIMIT).plan();
    HashJoin mark = joins(plan.root(), JoinType.MARK).getFirst();
    assertTrue(collect(mark, Limit.class).isEmpty(), plan.explain());
    assertTrue(
        collect(mark, OrderBy.class).stream().noneMatch(o -> o.limit().isPresent()),
        plan.explain());
    for (long seed = 1; seed <= 4; seed++) {
      InMemoryGraph graph = graph(statement, seed);
      List<List<Object>> rows = LogicalPlanInterpreter.execute(plan, graph);
      List<List<Object>> all =
          LogicalPlanInterpreter.execute(
              Planner.plan(bind("MATCH (a:Person) WHERE NOT (a)-[:knows]->(:Person) RETURN a.ID")),
              graph);
      assertEquals(Math.min(3, all.size()), rows.size(), "seed " + seed);
      for (List<Object> row : rows) {
        assertTrue(all.contains(row), "seed " + seed + ": " + row);
      }
    }
  }

  @Test
  void limitStopsAtACountJoin() {
    String query =
        "MATCH (a:Person) RETURN a.ID, COUNT { MATCH (a)-[:knows]->(:Person) } AS n LIMIT 3";
    BoundRegularQuery statement = bind(query);
    LogicalPlan plan = optimize(query).plan();
    HashJoin count = joins(plan.root(), JoinType.COUNT).getFirst();
    assertTrue(collect(count, Limit.class).isEmpty(), plan.explain());
    assertTrue(
        collect(count, OrderBy.class).stream().noneMatch(o -> o.limit().isPresent()),
        plan.explain());
    for (long seed = 1; seed <= 4; seed++) {
      InMemoryGraph graph = graph(statement, seed);
      List<List<Object>> rows = LogicalPlanInterpreter.execute(plan, graph);
      List<List<Object>> all =
          LogicalPlanInterpreter.execute(
              Planner.plan(
                  bind(
                      "MATCH (a:Person) RETURN a.ID, COUNT { MATCH (a)-[:knows]->(:Person) } AS"
                          + " n")),
              graph);
      assertEquals(Math.min(3, all.size()), rows.size(), "seed " + seed);
      for (List<Object> row : rows) {
        assertTrue(all.contains(row), "seed " + seed + ": " + row);
      }
    }
  }

  /**
   * Group-key predicate push-down moves a conjunct over a probe-side grouping key below the
   * aggregate, and stops directly above a mark or count join instead of entering its probe side.
   */
  @Test
  void groupKeyPushDownStopsAtMarkAndCountJoins() {
    for (JoinType type : List.of(JoinType.MARK, JoinType.COUNT)) {
      String subquery =
          (type == JoinType.MARK ? "EXISTS" : "COUNT") + " { MATCH (a)-[:knows]->(:Person) }";
      String query =
          "MATCH (a:Person) WITH a.ID AS id, "
              + subquery
              + " AS s, COUNT(*) AS c WHERE id > 2 RETURN id, s, c";
      BoundRegularQuery statement = bind(query);
      OptimizedPlan optimized = optimize(query);
      LogicalPlan plan = optimized.plan();
      HashJoin join = joins(plan.root(), type).getFirst();
      List<Filter> idFilters =
          collect(plan.root(), Filter.class).stream()
              .filter(f -> f.predicate().uniqueName().startsWith("GREATER_THAN("))
              .toList();
      assertEquals(1, idFilters.size(), type + "\n" + plan.explain());
      assertTrue(contains(idFilters.getFirst(), join), type + "\n" + plan.explain());
      assertTrue(
          collect(plan.root(), LogicalOperator.Aggregate.class).stream()
              .anyMatch(aggregate -> contains(aggregate, idFilters.getFirst())),
          type + ": the conjunct moved below the aggregate\n" + plan.explain());
      assertTrue(
          optimized.trace().render().contains("grouping-key conjunct(s) moved below the aggregate"),
          optimized.trace().render());
      assertSameResults(statement, plan, 4, query);
    }
  }

  @Test
  void predicateOverTheMarkStaysAbove() {
    LogicalPlan plan = optimize(NEGATED).plan();
    HashJoin mark = joins(plan.root(), JoinType.MARK).getFirst();
    Filter not = null;
    for (Filter filter : collect(plan.root(), Filter.class)) {
      if (filter.predicate().uniqueName().startsWith("NOT(")) {
        not = filter;
      }
    }
    assertTrue(not != null && contains(not, mark), plan.explain());
    String markName = mark.mark().uniqueName();
    assertTrue(
        collect(mark, Filter.class).stream()
            .noneMatch(f -> f.predicate().uniqueName().contains(markName)),
        plan.explain());
  }

  /** {@link #Q9_SHAPE} with a property filter on the further hop's node. */
  static final String Q9_FILTERED =
      "MATCH (p1:Person)-[:knows]->(p2:Person)-[:knows]->(p3:Person)-[:hasInterest]->(t:Tag) WHERE"
          + " NOT (p1)-[:knows]->(p3) AND id(p1) <> id(p3) AND t.ID > 1 RETURN COUNT(*)";

  @Test
  void antiEdgeChainStaysAMarkJoin() {
    OptimizedPlan optimized = optimize(Q9_FILTERED);
    LogicalPlan plan = optimized.plan();
    HashJoin mark = joins(plan.root(), JoinType.MARK).getFirst();
    assertTrue(
        collect(plan.root(), Filter.class).stream()
            .anyMatch(
                f -> f.predicate().uniqueName().equals("NOT(" + mark.mark().uniqueName() + ")")),
        plan.explain());
    assertTrue(
        optimized
            .trace()
            .render()
            .contains(
                "COUNT_ANTI_EDGE_CHAIN declined, the filter GREATER_THAN(t.ID,1) is not an"
                    + " internal-ID inequality"),
        optimized.trace().render());
  }

  @Test
  void everyPassPreservesSubqueryResults() {
    List<OptimizerPass> passes = PassSequence.nativeOrder().passes();
    OptimizerPass factorization = pass("FactorizationRewriter");
    for (String query : AUDITED) {
      BoundRegularQuery statement = bind(query);
      for (int last = 2; last < passes.size(); last++) {
        List<OptimizerPass> prefix = new ArrayList<>(passes.subList(0, last + 1));
        if (!prefix.contains(factorization)) {
          prefix.add(factorization);
        }
        LogicalPlan plan =
            Optimizer.optimize(
                    statement, Optional.empty(), TestStatistics.SNAPSHOT, PassSequence.of(prefix))
                .plan();
        assertSameResults(statement, plan, 4, query + " through " + passes.get(last).nativeName());
        for (long seed = 1; seed <= 4; seed++) {
          InMemoryGraph graph = graph(statement, seed);
          LogicalPlan withStatistics =
              Optimizer.optimize(
                      statement,
                      Optional.of(TestStatistics.of(graph)),
                      TestStatistics.SNAPSHOT,
                      PassSequence.of(prefix))
                  .plan();
          PlanEquivalenceTest.assertSameResult(
              finalPart(statement).projectionBody(),
              LogicalPlanInterpreter.execute(Planner.plan(statement), graph),
              LogicalPlanInterpreter.execute(withStatistics, graph),
              query
                  + " through "
                  + passes.get(last).nativeName()
                  + " with statistics, seed "
                  + seed
                  + "\n"
                  + withStatistics.explain());
        }
      }
      for (long seed = 1; seed <= 4; seed++) {
        LogicalPlan optimized = withStatistics(statement, seed);
        InMemoryGraph graph = graph(statement, seed);
        PlanEquivalenceTest.assertSameResult(
            finalPart(statement).projectionBody(),
            LogicalPlanInterpreter.execute(Planner.plan(statement), graph),
            LogicalPlanInterpreter.execute(optimized, graph),
            query + " with statistics, seed " + seed + "\n" + optimized.explain());
      }
    }
  }
}
