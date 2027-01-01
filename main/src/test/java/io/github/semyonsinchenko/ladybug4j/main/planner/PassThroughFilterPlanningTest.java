package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator.Checkpoint;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Distinct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Limit;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import java.util.Optional;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/**
 * The planner requirement on a pass-through {@code WITH}'s predicate: {@code MATCH … WITH * WHERE
 * c} join-orders as {@code MATCH … WHERE c}, and a predicate that may raise, reads a computed item,
 * or follows an optional match, aggregation, {@code DISTINCT} or a limit stays above the
 * projection.
 */
class PassThroughFilterPlanningTest {

  /** {@code query} with its first {@code WHERE} behind a {@code WITH *}, or empty when none. */
  private static Optional<String> withStarWhere(String query) {
    int where = query.indexOf("WHERE ");
    if (where < 0) {
      return Optional.empty();
    }
    String before = query.substring(0, where);
    if (before.contains("WITH") || before.contains("RETURN") || before.contains("OPTIONAL")) {
      return Optional.empty();
    }
    return Optional.of(before + "WITH * " + query.substring(where));
  }

  @TestFactory
  Stream<DynamicTest> benchmarkQueriesJoinOrderAlikeWithTheirWhereBehindWithStar() {
    return IntStream.rangeClosed(1, 30)
        .filter(query -> withStarWhere(PlannerFixtures.benchmarkQuery(query)).isPresent())
        .mapToObj(
            query ->
                DynamicTest.dynamicTest(
                    "q%02d".formatted(query),
                    () -> {
                      String text = PlannerFixtures.benchmarkQuery(query);
                      BoundStatement original = PlannerFixtures.bind(text);
                      BoundStatement variant =
                          PlannerFixtures.bind(withStarWhere(text).orElseThrow());
                      InMemoryGraph graph = BenchmarkOptimizationTest.graph(original, query, 1);
                      PlannerStatistics statistics = TestStatistics.of(graph);
                      LogicalPlan originalPlan = optimize(original, statistics);
                      LogicalPlan variantPlan = optimize(variant, statistics);
                      String label = originalPlan.explain() + "\n" + variantPlan.explain();
                      assertEquals(originalPlan.encodeJoin(), variantPlan.encodeJoin(), label);
                      assertFalse(filterAboveProjection(variantPlan.root()), label);
                      PlanEquivalenceTest.assertSameResult(
                          lastPart(original).projectionBody(),
                          LogicalPlanInterpreter.execute(originalPlan, graph),
                          LogicalPlanInterpreter.execute(variantPlan, graph),
                          label);
                    }));
  }

  private static LogicalPlan optimize(BoundStatement statement, PlannerStatistics statistics) {
    LogicalPlan plan =
        Optimizer.optimize(statement, Optional.of(statistics), TestStatistics.SNAPSHOT).plan();
    PlanValidator.validate(plan, statement, Checkpoint.PHYSICAL_MAPPING);
    return plan;
  }

  private static io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedQueryPart lastPart(
      BoundStatement statement) {
    return ((BoundRegularQuery) statement).singleQueries().getFirst().queryParts().getLast();
  }

  @Test
  void renamedAndPartlyMovablePredicatesMoveTheirSafeConjuncts() {
    assertFalse(
        filterAboveProjection(
            PlannerFixtures.plan(
                    "MATCH (p:Person)-[:knows]->(f:Person) WITH p AS a, f WHERE a.firstName ="
                        + " 'Ann' RETURN f.ID")
                .root()));
    LogicalPlan partly =
        PlannerFixtures.plan(
            "MATCH (p:Person)-[:knows]->(f:Person) WITH * WHERE f.firstName = 'Ann' AND p.ID /"
                + " f.ID > 1 RETURN f.ID");
    assertTrue(filterAboveProjection(partly.root()), partly.explain());
    assertFalse(withFilterMentions(partly.root(), "Ann"), partly.explain());
  }

  @Test
  void predicatesThatCannotMoveStayAboveTheProjection() {
    for (String query :
        new String[] {
          "MATCH (p:Person)-[:knows]->(f:Person) WITH * WHERE p.ID / f.ID > 1 RETURN f.ID",
          "MATCH (p:Person)-[:knows]->(f:Person) WITH p, f, p.ID + f.ID AS s WHERE s > 1"
              + " RETURN f.ID",
          "MATCH (p:Person) OPTIONAL MATCH (p)-[:knows]->(f:Person) WITH * WHERE f.ID > 1"
              + " RETURN p.ID",
          "MATCH (p:Person)-[:knows]->(f:Person) WITH DISTINCT p, f WHERE f.ID > 1 RETURN p.ID",
          "MATCH (p:Person)-[:knows]->(f:Person) WITH p, count(*) AS c WHERE c > 1 RETURN p.ID",
          "MATCH (p:Person)-[:knows]->(f:Person) WITH * LIMIT 5 WHERE f.ID > 1 RETURN p.ID"
        }) {
      LogicalPlan plan = PlannerFixtures.plan(query);
      assertTrue(filterAboveProjection(plan.root()), query + "\n" + plan.explain());
    }
  }

  /** Whether a filter directly above a projection mentions {@code text}. */
  private static boolean withFilterMentions(LogicalOperator operator, String text) {
    if (operator instanceof Filter filter
        && closesPart(below(filter))
        && filter.predicate().render().contains(text)) {
      return true;
    }
    for (LogicalOperator child : operator.children()) {
      if (withFilterMentions(child, text)) {
        return true;
      }
    }
    return false;
  }

  private static boolean filterAboveProjection(LogicalOperator operator) {
    if (operator instanceof Filter filter && closesPart(below(filter))) {
      return true;
    }
    for (LogicalOperator child : operator.children()) {
      if (filterAboveProjection(child)) {
        return true;
      }
    }
    return false;
  }

  /** Whether {@code operator} is the last operator of a projection body. */
  private static boolean closesPart(LogicalOperator operator) {
    return operator instanceof Projection
        || operator instanceof Distinct
        || operator instanceof Limit;
  }

  private static LogicalOperator below(Filter filter) {
    LogicalOperator child = filter.child();
    while (child instanceof Flatten flatten) {
      child = flatten.child();
    }
    return child;
  }
}
