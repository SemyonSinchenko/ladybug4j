package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Distinct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Limit;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/** Optimizer passes over {@code WITH} plans. */
class WithOptimizerTest {

  /** WITH below a join, an aggregate, a top-k, a limit, a distinct, and a recursive extend. */
  private static final List<String> AUDITED =
      List.of(
          "MATCH (a:Person) WITH a MATCH (a)-[:knows]->(b:Person) RETURN a.ID, b.ID",
          "MATCH (a:Person) WITH a MATCH (a) RETURN a.ID",
          "MATCH (a:Person)-[:knows]->(b:Person) WITH a, COUNT(*) AS c WHERE c > 1 RETURN a.ID, c",
          "MATCH (a:Person)-[:knows]->(b:Person) WITH a.firstName AS name, COUNT(*) AS c "
              + "WHERE name = 'Jan' AND c > 1 RETURN name, c",
          "MATCH (a:Person) WITH a ORDER BY a.ID DESC LIMIT 2 "
              + "MATCH (a)-[:knows]->(b:Person) RETURN a.ID, b.ID",
          "MATCH (a:Person) WITH a LIMIT 1000 MATCH (a)-[:knows]->(b:Person) RETURN a.ID, b.ID",
          "MATCH (a:Person)-[:knows]->(b:Person) WITH b, COUNT(*) AS c "
              + "MATCH (b)-[:studyAt]->(o:Organisation) RETURN o.name, c",
          "MATCH (a:Person)-[:knows]->(b:Person) WITH DISTINCT b RETURN b.ID",
          "MATCH (a:Person) WITH a MATCH (a)-[:knows*1..2]->(b:Person) RETURN b.ID LIMIT 1000",
          "MATCH (a:Person) WITH a, 1 AS one RETURN a.ID, one",
          "MATCH (a:Person) WITH a.ID AS id WHERE id = 1 RETURN id");

  private static BoundRegularQuery bind(String query) {
    return (BoundRegularQuery) PlannerFixtures.bind(query);
  }

  private static LogicalPlan optimized(BoundStatement statement) {
    return Optimizer.optimize(statement, Optional.empty(), TestStatistics.SNAPSHOT).plan();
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

  private static LogicalOperator belowFlattens(LogicalOperator operator) {
    LogicalOperator current = operator;
    while (current instanceof Flatten flatten) {
      current = flatten.child();
    }
    return current;
  }

  private static List<BoundExpression> withConjuncts(BoundRegularQuery statement) {
    BoundExpression predicate =
        statement
            .singleQueries()
            .getFirst()
            .queryParts()
            .getFirst()
            .projectionBodyPredicate()
            .orElseThrow();
    return predicate.children();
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
  void keyConjunctMovesBelowTheAggregate() {
    BoundRegularQuery statement =
        bind(
            "MATCH (a:Person)-[:knows]->(b:Person) WITH a.firstName AS name, COUNT(*) AS c "
                + "WHERE name = 'Jan' AND c > 1 RETURN name, c");
    BoundExpression keyConjunct = withConjuncts(statement).get(0);
    BoundExpression aggregateConjunct = withConjuncts(statement).get(1);
    LogicalPlan plan = optimized(statement);
    Aggregate aggregate = collect(plan.root(), Aggregate.class).getFirst();
    List<Filter> below = collect(aggregate.child(), Filter.class);
    assertTrue(
        below.stream().anyMatch(f -> f.predicate().uniqueName().equals(keyConjunct.uniqueName())),
        plan.explain());
    // Filter pushdown then carried it to the scan of a, where it is also a zone-map hint.
    ScanNodeTable scan =
        collect(aggregate.child(), ScanNodeTable.class).stream()
            .filter(s -> s.node().variableName().equals("a"))
            .findFirst()
            .orElseThrow();
    assertTrue(
        scan.pushedPredicates().stream()
            .anyMatch(p -> p.conjunct().uniqueName().equals(keyConjunct.uniqueName())),
        plan.explain());
    Filter above =
        collect(plan.root(), Filter.class).stream()
            .filter(f -> f.predicate().uniqueName().equals(aggregateConjunct.uniqueName()))
            .findFirst()
            .orElseThrow();
    assertInstanceOf(Projection.class, belowFlattens(above.child()));
    assertSameResults(statement, plan, "group-key pushdown");
  }

  @Test
  void keylessAggregateKeepsItsFilter() {
    BoundRegularQuery statement =
        bind("MATCH (a:Person) WITH COUNT(*) AS c WHERE c > 100 RETURN c");
    LogicalPlan plan = optimized(statement);
    Aggregate aggregate = collect(plan.root(), Aggregate.class).getFirst();
    assertTrue(collect(aggregate, Filter.class).isEmpty(), plan.explain());
    assertEquals(1, collect(plan.root(), Filter.class).size());
    InMemoryGraph graph =
        InMemoryGraph.random(
            PlanEquivalenceTest.catalog(), 3, PlanEquivalenceTest.planted(statement));
    assertTrue(LogicalPlanInterpreter.execute(plan, graph).isEmpty());
  }

  @Test
  void predicateOverAPlainCarriedValueReachesTheScan() {
    BoundRegularQuery statement = bind("MATCH (a:Person) WITH a.ID AS id WHERE id = 1 RETURN id");
    LogicalPlan plan = optimized(statement);
    ScanNodeTable scan = collect(plan.root(), ScanNodeTable.class).getFirst();
    assertEquals(1, scan.pushedPredicates().size(), plan.explain());
    for (Filter filter : collect(plan.root(), Filter.class)) {
      assertInstanceOf(ScanNodeTable.class, belowFlattens(filter.child()), plan.explain());
    }
  }

  @Test
  void predicateOverAComputedCarriedValue() {
    BoundRegularQuery statement =
        bind("MATCH (a:Person) WITH a.ID * 2 AS id WHERE id = 2 RETURN id");
    LogicalPlan plan = optimized(statement);
    Filter filter = collect(plan.root(), Filter.class).getFirst();
    assertInstanceOf(Projection.class, belowFlattens(filter.child()));
    ScanNodeTable scan = collect(plan.root(), ScanNodeTable.class).getFirst();
    assertTrue(scan.pushedPredicates().isEmpty(), plan.explain());
    assertEquals(1, collect(plan.root(), Filter.class).size());
  }

  @Test
  void returnLimitOverAWithLimit() {
    BoundRegularQuery statement =
        bind("MATCH (a:Person) WITH DISTINCT a.firstName AS name LIMIT 10 RETURN name LIMIT 3");
    LogicalPlan plan = optimized(statement);
    Distinct distinct = collect(plan.root(), Distinct.class).getFirst();
    assertEquals(OptionalLong.of(3), distinct.limit(), plan.explain());
    List<Limit> limits = collect(plan.root(), Limit.class);
    assertEquals(2, limits.size());
    assertEquals(
        List.of(OptionalLong.of(3), OptionalLong.of(10)),
        limits.stream()
            .map(Limit::limit)
            .sorted((x, y) -> Long.compare(x.getAsLong(), y.getAsLong()))
            .toList());
    // A graph with at least three distinct names returns three rows.
    for (long seed = 1; seed <= PlanEquivalenceTest.SEEDS; seed++) {
      InMemoryGraph graph =
          InMemoryGraph.random(
              PlanEquivalenceTest.catalog(), seed, PlanEquivalenceTest.planted(statement));
      int names = LogicalPlanInterpreter.execute(Planner.plan(statement), graph).size();
      assertEquals(names, LogicalPlanInterpreter.execute(plan, graph).size(), "seed " + seed);
    }
  }

  @Test
  void anUpperSkipAddsToTheNestedDemand() {
    LogicalPlan plan =
        optimized(
            bind(
                "MATCH (a:Person) WITH DISTINCT a.firstName AS name LIMIT 10 "
                    + "RETURN name SKIP 2 LIMIT 3"));
    assertEquals(OptionalLong.of(5), collect(plan.root(), Distinct.class).getFirst().limit());
  }

  /**
   * Every prefix of the native pass sequence, completed by factorization, returns the unoptimized
   * plan's result on WITH plans, without and with statistics (the latter exercises the part-by-part
   * join order and the correlated-domain cap).
   */
  @Test
  void everyPassPreservesResultsOnWithPlans() {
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
    assertFalse(AUDITED.isEmpty());
  }
}
