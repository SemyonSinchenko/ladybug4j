package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.planner.CanonicalRetention;
import io.github.semyonsinchenko.ladybug4j.planner.EnumeratedPlans;
import io.github.semyonsinchenko.ladybug4j.planner.JoinOrderEnumerator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/** Join-order alternatives of every benchmark query graph (task 4.2). */
class JoinOrderEnumerationTest {

  /** Pinned complete-plan counts and per-level truncation counts under canonical retention. */
  private static final Map<Integer, Pinned> PINNED =
      Map.ofEntries(
          entry(1, 17, "0, 0, 0, 0, 100, 101, 0"),
          entry(2, 4, "0, 0, 0, 0, 0"),
          entry(3, 17, "0, 0, 0, 0, 100, 101, 0"),
          entry(4, 4, "0, 0, 0, 0, 0"),
          entry(5, 4, "0, 0, 0, 0, 0"),
          entry(6, 4, "0, 0, 0, 0, 0"),
          entry(7, 68, "0, 0, 0, 0, 112, 1858, 4823, 5336, 527, 85, 0"),
          entry(8, 4, "0, 0, 0, 0, 0"),
          entry(9, 68, "0, 0, 0, 0, 14, 342, 424, 195, 0"),
          entry(10, 66, "0, 0, 0, 0, 14, 343, 424, 195, 0"),
          entry(11, 4, "0, 0, 0, 0, 0"),
          entry(12, 33, "0, 0, 0, 0, 21, 47, 0"),
          entry(13, 33, "0, 0, 0, 0, 21, 47, 0"),
          entry(14, 33, "0, 0, 0, 0, 21, 47, 0"),
          entry(15, 33, "0, 0, 0, 0, 21, 47, 0"),
          entry(16, 32, "0, 0, 0, 0, 21, 47, 0"),
          entry(17, 32, "0, 0, 0, 0, 21, 47, 0"),
          entry(18, 17, "0, 0, 0, 0, 100, 101, 0"),
          entry(19, 17, "0, 0, 0, 0, 100, 101, 0"),
          entry(20, 1, "0, 0, 0"),
          entry(21, 4, "0, 0, 0, 0, 0"),
          entry(22, 68, "0, 0, 0, 0, 35, 529, 522, 213, 0"),
          entry(23, 33, "0, 0, 0, 0, 21, 47, 0"),
          entry(24, 17, "0, 0, 0, 0, 100, 101, 0"),
          entry(25, 17, "0, 0, 0, 0, 100, 101, 0"),
          entry(26, 17, "0, 0, 0, 0, 100, 101, 0"),
          entry(27, 34, "0, 0, 0, 0, 81, 763, 756, 333, 0"),
          entry(28, 34, "0, 0, 0, 0, 81, 763, 756, 333, 0"),
          entry(29, 4, "0, 0, 0, 0, 0"),
          entry(30, 72, "0, 0, 0, 31, 174, 417, 257, 0"));

  private static final BoundStatementResult EMPTY = new BoundStatementResult(List.of());

  private record Pinned(int plans, String truncatedPerLevel) {}

  private static Map.Entry<Integer, Pinned> entry(int query, int plans, String truncated) {
    return Map.entry(query, new Pinned(plans, truncated));
  }

  static EnumeratedPlans enumerate(int query) {
    BoundStatement bound = PlannerFixtures.bind(PlannerFixtures.benchmarkQuery(query));
    List<EnumeratedPlans> all = JoinOrderEnumerator.enumerate(bound, new CanonicalRetention());
    assertEquals(1, all.size(), "every benchmark pattern is one connected query graph");
    return all.getFirst();
  }

  static List<String> encodings(EnumeratedPlans plans) {
    List<String> result = new ArrayList<>();
    for (LogicalOperator plan : plans.plans()) {
      result.add(encode(plan));
    }
    return result;
  }

  private static String encode(LogicalOperator graphPlan) {
    return new LogicalPlan(graphPlan, EMPTY).encodeJoin();
  }

  @TestFactory
  Stream<DynamicTest> everyQueryEnumeratesItsReferenceJoinOrder() {
    return IntStream.rangeClosed(1, 30)
        .mapToObj(
            query ->
                DynamicTest.dynamicTest(
                    "q%02d".formatted(query),
                    () -> {
                      EnumeratedPlans plans = enumerate(query);
                      String reference = PlannerFixtures.benchmark(query).encodeJoin();
                      assertTrue(
                          encodings(plans).stream().anyMatch(reference::endsWith),
                          "reference " + reference);
                      Pinned pinned = PINNED.get(query);
                      assertEquals(pinned.plans(), plans.plans().size(), "complete plans");
                      assertEquals(
                          pinned.truncatedPerLevel(),
                          plans.truncatedPerLevel().toString().replaceAll("[\\[\\]]", ""),
                          "truncation per level");
                    }));
  }

  @Test
  void bothStartNodesOfQueryTwoArePresent() {
    List<String> encodings = encodings(enumerate(2));
    assertTrue(
        encodings.stream().anyMatch(e -> e.endsWith("S(p)}{Filter()S(post)}")),
        encodings.toString());
    assertTrue(
        encodings.stream().anyMatch(e -> e.contains("E(p)Filter()S(post)")), encodings.toString());
  }

  @Test
  void queryThirtyClosesItsCycleByHashJoinAndByIntersection() {
    EnumeratedPlans plans = enumerate(30);
    boolean twoKeyJoin = false;
    boolean intersect = false;
    for (LogicalOperator plan : plans.plans()) {
      for (LogicalOperator operator : new LogicalPlan(plan, EMPTY).operators()) {
        twoKeyJoin |=
            operator instanceof LogicalOperator.HashJoin join && join.joinNodeIds().size() == 2;
        intersect |= operator.type() == LogicalOperatorType.INTERSECT;
      }
    }
    assertTrue(twoKeyJoin);
    assertTrue(intersect);
  }

  @Test
  void enumerationIsDeterministic() {
    assertEquals(encodings(enumerate(7)), encodings(enumerate(7)));
    assertEquals(enumerate(30), enumerate(30));
  }

  @Test
  void referencePlanEncodingIsItsGraphPlan() {
    // The statement plan wraps the graph plan in projection-body operators that encodeJoin hides.
    assertEquals(
        Planner.plan(PlannerFixtures.bind(PlannerFixtures.benchmarkQuery(2))).encodeJoin(),
        "HJ(post._ID){E(post)Filter()Filter()S(p)}{Filter()S(post)}");
  }
}
