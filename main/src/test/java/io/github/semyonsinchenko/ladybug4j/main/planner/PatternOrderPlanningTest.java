package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator.Checkpoint;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/**
 * The binding requirement on a node's tables: a node first written without labels and labelled at a
 * later mention gets the same internal-ID and property tables as when labelled first, so each
 * benchmark query with the comma-separated patterns of its first {@code MATCH} reversed join-orders
 * as the original and returns its rows.
 */
class PatternOrderPlanningTest {

  private static final Pattern FIRST_MATCH =
      Pattern.compile("MATCH\\s+(.*?)(\\s+(WHERE|RETURN|WITH|MATCH|OPTIONAL)\\b)", Pattern.DOTALL);

  /**
   * Queries whose reversed patterns still plan differently on the seeded test graph, for reasons
   * other than labels: equal-cost plans whose tie the enumeration order breaks (q07, q19, q24, q28)
   * and an equal-cost hash join the subgraph's maximum cost gates out in one order only (q18). Each
   * fix removes its queries, and a listed query that plans alike fails, so the list only shrinks.
   */
  private static final Set<Integer> ORDER_SENSITIVE = Set.of(7, 18, 19, 24, 28);

  /** {@code query} with the comma-separated patterns of its first {@code MATCH} reversed. */
  private static Optional<String> reversedPatterns(String query) {
    Matcher matcher = FIRST_MATCH.matcher(query);
    if (!matcher.find()) {
      return Optional.empty();
    }
    List<String> patterns =
        new ArrayList<>(List.of(matcher.group(1).strip().split(",\\s*(?=\\()")));
    if (patterns.size() < 2) {
      return Optional.empty();
    }
    Collections.reverse(patterns);
    return Optional.of(
        query.substring(0, matcher.start(1))
            + String.join(", ", patterns)
            + query.substring(matcher.end(1)));
  }

  @TestFactory
  Stream<DynamicTest> benchmarkQueriesJoinOrderAlikeWithTheirPatternsReversed() {
    return reversedPlans(PassSequence.nativeOrder(), ORDER_SENSITIVE);
  }

  /**
   * With {@code CanonicalJoinOrderTies} (optimizer rules spec "Canonical join-order ties"), cost
   * ties no longer follow the patterns' order: every benchmark query, the order-sensitive ones
   * included, join-orders alike with its patterns reversed.
   */
  @TestFactory
  Stream<DynamicTest> canonicalTiesJoinOrderEveryBenchmarkQueryAlikeReversed() {
    return reversedPlans(
        OptimizerRules.none().withOptIn("CanonicalJoinOrderTies").sequence(), Set.of());
  }

  private static Stream<DynamicTest> reversedPlans(PassSequence sequence, Set<Integer> differ) {
    return IntStream.rangeClosed(1, 30)
        .filter(query -> reversedPatterns(PlannerFixtures.benchmarkQuery(query)).isPresent())
        .mapToObj(
            query ->
                DynamicTest.dynamicTest(
                    "q%02d".formatted(query),
                    () -> {
                      String text = PlannerFixtures.benchmarkQuery(query);
                      BoundStatement original = PlannerFixtures.bind(text);
                      BoundStatement variant =
                          PlannerFixtures.bind(reversedPatterns(text).orElseThrow());
                      InMemoryGraph graph = BenchmarkOptimizationTest.graph(original, query, 1);
                      PlannerStatistics statistics = TestStatistics.of(graph);
                      LogicalPlan originalPlan = optimize(original, statistics, sequence);
                      LogicalPlan variantPlan = optimize(variant, statistics, sequence);
                      String label = originalPlan.explain() + "\n" + variantPlan.explain();
                      boolean alike = originalPlan.encodeJoin().equals(variantPlan.encodeJoin());
                      if (differ.contains(query)) {
                        assertFalse(
                            alike,
                            "q%02d plans alike now: drop it from ORDER_SENSITIVE".formatted(query));
                      } else {
                        assertTrue(alike, label);
                      }
                      PlanEquivalenceTest.assertSameResult(
                          lastPart(original).projectionBody(),
                          LogicalPlanInterpreter.execute(originalPlan, graph),
                          LogicalPlanInterpreter.execute(variantPlan, graph),
                          label);
                    }));
  }

  private static LogicalPlan optimize(
      BoundStatement statement, PlannerStatistics statistics, PassSequence sequence) {
    LogicalPlan plan =
        Optimizer.optimize(statement, Optional.of(statistics), TestStatistics.SNAPSHOT, sequence)
            .plan();
    PlanValidator.validate(plan, statement, Checkpoint.PHYSICAL_MAPPING);
    return plan;
  }

  private static io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedQueryPart lastPart(
      BoundStatement statement) {
    return ((BoundRegularQuery) statement).singleQueries().getFirst().queryParts().getLast();
  }
}
