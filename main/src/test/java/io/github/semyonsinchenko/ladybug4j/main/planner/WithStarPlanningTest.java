package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator.Checkpoint;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/**
 * The projection push-down requirement on intermediate projections: each benchmark query with a
 * {@code WITH *} before its {@code RETURN} join-orders as the original, reads the same properties
 * in its scans and extensions, projects below its result no property and no relationship ID the
 * original does not, and returns the original's rows.
 */
class WithStarPlanningTest {

  private static Optional<String> withStar(String query) {
    int at = query.lastIndexOf("RETURN ");
    if (at < 0 || query.contains("UNION")) {
      return Optional.empty();
    }
    return Optional.of(query.substring(0, at) + "WITH * " + query.substring(at));
  }

  @TestFactory
  Stream<DynamicTest> benchmarkQueriesCarryOnlyWhatTheyReadThroughWithStar() {
    return IntStream.rangeClosed(1, 30)
        .mapToObj(
            query ->
                DynamicTest.dynamicTest(
                    "q%02d".formatted(query),
                    () -> {
                      String text = PlannerFixtures.benchmarkQuery(query);
                      BoundStatement original = PlannerFixtures.bind(text);
                      BoundStatement variant = PlannerFixtures.bind(withStar(text).orElseThrow());
                      InMemoryGraph graph = BenchmarkOptimizationTest.graph(original, query, 1);
                      PlannerStatistics statistics = TestStatistics.of(graph);
                      LogicalPlan originalPlan = optimize(original, statistics);
                      LogicalPlan variantPlan = optimize(variant, statistics);
                      String label = originalPlan.explain() + "\n" + variantPlan.explain();
                      assertEquals(originalPlan.encodeJoin(), variantPlan.encodeJoin(), label);
                      assertEquals(
                          readProperties(originalPlan.root()),
                          readProperties(variantPlan.root()),
                          label);
                      Set<String> projected = projectedColumns(variantPlan.root());
                      projected.removeAll(projectedColumns(originalPlan.root()));
                      assertEquals(Set.of(), projected, label);
                      PlanEquivalenceTest.assertSameResult(
                          lastPart(original).projectionBody(),
                          LogicalPlanInterpreter.execute(originalPlan, graph),
                          LogicalPlanInterpreter.execute(variantPlan, graph),
                          label);
                    }));
  }

  /** The properties scans and extensions read. */
  private static Set<String> readProperties(LogicalOperator operator) {
    Set<String> result = new TreeSet<>();
    if (operator instanceof ScanNodeTable scan) {
      scan.properties().forEach(p -> result.add(p.uniqueName()));
    }
    if (operator instanceof Extend extend) {
      extend.properties().forEach(p -> result.add(p.uniqueName()));
    }
    for (LogicalOperator child : operator.children()) {
      result.addAll(readProperties(child));
    }
    return result;
  }

  /** The non-ID properties and the relationship IDs projections list. */
  private static Set<String> projectedColumns(LogicalOperator root) {
    Set<String> rels = new TreeSet<>();
    extendedRels(root, rels);
    Set<String> result = new TreeSet<>();
    projectedColumns(root, rels, result);
    return result;
  }

  private static void projectedColumns(
      LogicalOperator operator, Set<String> rels, Set<String> result) {
    if (operator instanceof Projection projection) {
      for (BoundExpression expression : projection.expressions()) {
        if (expression instanceof PropertyExpression property
            && (!property.isInternalId() || rels.contains(property.variableUniqueName()))) {
          result.add(property.uniqueName());
        }
      }
    }
    for (LogicalOperator child : operator.children()) {
      projectedColumns(child, rels, result);
    }
  }

  private static void extendedRels(LogicalOperator operator, Set<String> rels) {
    if (operator instanceof Extend extend) {
      rels.add(extend.rel().uniqueName());
    }
    for (LogicalOperator child : operator.children()) {
      extendedRels(child, rels);
    }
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
}
