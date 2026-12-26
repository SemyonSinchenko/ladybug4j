package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.planner.CostBasedRetention;
import io.github.semyonsinchenko.ladybug4j.planner.Factorization;
import io.github.semyonsinchenko.ladybug4j.planner.JoinOrderEnumerator;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator.Checkpoint;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PlannerInvariantException;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/** Strip and reconstruction of flattens. */
class FactorizationTest {

  private static LogicalPlan stripped(LogicalPlan plan) {
    return new LogicalPlan(Factorization.strip(plan.root()), plan.result());
  }

  private static LogicalPlan reconstructed(LogicalPlan plan) {
    return new LogicalPlan(Factorization.reconstruct(plan.root()), plan.result());
  }

  private static boolean hasFlatten(LogicalPlan plan) {
    return plan.operators().stream().anyMatch(operator -> operator instanceof Flatten);
  }

  @TestFactory
  Stream<DynamicTest> referencePlansAndAlternativesRoundTrip() {
    return IntStream.rangeClosed(1, 30)
        .mapToObj(
            query ->
                DynamicTest.dynamicTest(
                    "q%02d".formatted(query),
                    () -> {
                      BoundStatement statement = PlanEquivalenceTest.bound(query);
                      LogicalPlan reference = Planner.plan(statement);
                      assertRoundTrip(statement, reference);
                      List<LogicalOperator> alternatives =
                          new ArrayList<>(PlanEquivalenceTest.alternatives(statement).plans());
                      // Cost-based retention keeps other factorizations of the same subgraphs.
                      alternatives.addAll(
                          JoinOrderEnumerator.enumerate(
                                  statement, new CostBasedRetention(plan -> 0))
                              .getFirst()
                              .plans());
                      for (LogicalOperator alternative : alternatives) {
                        assertEquals(
                            alternative,
                            Factorization.reconstruct(Factorization.strip(alternative)));
                        assertRoundTrip(
                            statement, Planner.assemble(statement, List.of(alternative)));
                      }
                    }));
  }

  private static void assertRoundTrip(BoundStatement statement, LogicalPlan plan) {
    LogicalPlan flattenFree = stripped(plan);
    assertTrue(!hasFlatten(flattenFree));
    assertDoesNotThrow(
        () -> PlanValidator.validate(flattenFree, statement, Checkpoint.FLATTEN_FREE));
    LogicalPlan rebuilt = reconstructed(flattenFree);
    assertEquals(plan, rebuilt);
    assertEquals(plan.explain(), rebuilt.explain());
    assertDoesNotThrow(() -> PlanValidator.validate(rebuilt, statement, Checkpoint.FACTORIZED));
  }

  /** Flatten-free plans print and run: the row interpreter is flat, so the rows are unchanged. */
  @TestFactory
  Stream<DynamicTest> strippedPlansPrintAndInterpret() {
    return IntStream.rangeClosed(1, 30)
        .mapToObj(
            query ->
                DynamicTest.dynamicTest(
                    "q%02d".formatted(query),
                    () -> {
                      BoundStatement statement = PlanEquivalenceTest.bound(query);
                      LogicalPlan reference = Planner.plan(statement);
                      LogicalPlan flattenFree = stripped(reference);
                      String explain = flattenFree.explain();
                      assertTrue(explain.startsWith("#0 "), explain);
                      assertTrue(!explain.contains("FLATTEN"), explain);
                      var planted = PlanEquivalenceTest.planted(statement);
                      for (long seed = 1; seed <= PlanEquivalenceTest.SEEDS; seed++) {
                        InMemoryGraph graph =
                            InMemoryGraph.random(
                                PlanEquivalenceTest.catalog(), seed * 7919 + query, planted);
                        assertEquals(
                            LogicalPlanInterpreter.execute(reference, graph),
                            LogicalPlanInterpreter.execute(flattenFree, graph),
                            "q" + query + " seed " + seed);
                      }
                    }));
  }

  @Test
  void strippedQueryFiveIsNotExecutable() {
    BoundStatement statement = PlanEquivalenceTest.bound(5);
    LogicalPlan flattenFree = stripped(Planner.plan(statement));
    PlannerInvariantException e =
        assertThrows(
            PlannerInvariantException.class,
            () -> PlanValidator.validate(flattenFree, statement, Checkpoint.PHYSICAL_MAPPING));
    assertTrue(
        e.getMessage().startsWith("PHYSICAL_MAPPING checkpoint, operator #"), e.getMessage());
    assertTrue(e.getMessage().contains(" DISTINCT: "), e.getMessage());
  }

  /**
   * Strip, swap the children of each inner hash join in turn, reconstruct: every rewritten plan
   * validates after factorization and returns the reference statement result on every seeded graph.
   */
  @TestFactory
  Stream<DynamicTest> swappedJoinRoundTripPreservesResults() {
    return IntStream.rangeClosed(1, 30)
        .mapToObj(
            query ->
                DynamicTest.dynamicTest(
                    "q%02d".formatted(query),
                    () -> {
                      BoundStatement statement = PlanEquivalenceTest.bound(query);
                      LogicalPlan reference = Planner.plan(statement);
                      LogicalPlan flattenFree = stripped(reference);
                      var planted = PlanEquivalenceTest.planted(statement);
                      for (int joinId : innerHashJoins(flattenFree)) {
                        HashJoin join = (HashJoin) flattenFree.operator(joinId);
                        HashJoin swapped =
                            new HashJoin(
                                join.joinNodeIds(),
                                join.joinType(),
                                join.sipInfo(),
                                join.build(),
                                join.probe(),
                                join.alternatives(),
                                null);
                        LogicalPlan rewritten =
                            reconstructed(PlanRewrites.replace(flattenFree, joinId, swapped));
                        assertNotEquals(reference, rewritten);
                        PlanValidator.validate(rewritten, statement, Checkpoint.FACTORIZED);
                        for (long seed = 1; seed <= PlanEquivalenceTest.SEEDS; seed++) {
                          InMemoryGraph graph =
                              InMemoryGraph.random(
                                  PlanEquivalenceTest.catalog(), seed * 7919 + query, planted);
                          PlanEquivalenceTest.assertSameResult(
                              PlanEquivalenceTest.part(statement).projectionBody(),
                              LogicalPlanInterpreter.execute(reference, graph),
                              LogicalPlanInterpreter.execute(rewritten, graph),
                              "q" + query + " join #" + joinId + " seed " + seed);
                        }
                      }
                    }));
  }

  @Test
  void swapCoversQueriesWithHashJoins() {
    int withJoins = 0;
    for (int query = 1; query <= 30; query++) {
      if (!innerHashJoins(stripped(Planner.plan(PlanEquivalenceTest.bound(query)))).isEmpty()) {
        withJoins++;
      }
    }
    assertTrue(withJoins > 0, "some benchmark plan has an inner hash join to swap");
  }

  private static List<Integer> innerHashJoins(LogicalPlan plan) {
    List<Integer> result = new ArrayList<>();
    for (int id = 0; id < plan.operators().size(); id++) {
      if (plan.operator(id) instanceof HashJoin join && join.joinType() == JoinType.INNER) {
        result.add(id);
      }
    }
    return result;
  }
}
