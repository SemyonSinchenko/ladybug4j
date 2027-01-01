package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator.Checkpoint;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import java.util.Optional;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/**
 * The estimate requirement on operand order: a comparison written with its constant first is priced
 * as the same comparison written property first, so each benchmark query whose first property
 * equality with a literal is swapped join-orders as the original and returns its rows.
 */
class OperandOrderPlanningTest {

  private static final Pattern EQUALITY =
      Pattern.compile("(\\b\\w+\\.\\w+)\\s*=\\s*(\"[^\"]*\"|'[^']*'|-?\\d+)(?![\\w.])");

  /** {@code query} with its first property-literal equality written literal first. */
  private static Optional<String> literalFirst(String query) {
    Matcher matcher = EQUALITY.matcher(query);
    if (!matcher.find()) {
      return Optional.empty();
    }
    return Optional.of(
        query.substring(0, matcher.start())
            + matcher.group(2)
            + " = "
            + matcher.group(1)
            + query.substring(matcher.end()));
  }

  @TestFactory
  Stream<DynamicTest> benchmarkQueriesJoinOrderAlikeWithALiteralFirstEquality() {
    return IntStream.rangeClosed(1, 30)
        .filter(query -> literalFirst(PlannerFixtures.benchmarkQuery(query)).isPresent())
        .mapToObj(
            query ->
                DynamicTest.dynamicTest(
                    "q%02d".formatted(query),
                    () -> {
                      String text = PlannerFixtures.benchmarkQuery(query);
                      BoundStatement original = PlannerFixtures.bind(text);
                      BoundStatement variant =
                          PlannerFixtures.bind(literalFirst(text).orElseThrow());
                      InMemoryGraph graph = BenchmarkOptimizationTest.graph(original, query, 1);
                      PlannerStatistics statistics = TestStatistics.of(graph);
                      LogicalPlan originalPlan = optimize(original, statistics);
                      LogicalPlan variantPlan = optimize(variant, statistics);
                      String label = originalPlan.explain() + "\n" + variantPlan.explain();
                      assertEquals(originalPlan.encodeJoin(), variantPlan.encodeJoin(), label);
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
}
