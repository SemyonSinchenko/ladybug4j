package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.planner.EnumeratedPlans;
import io.github.semyonsinchenko.ladybug4j.planner.Factorization;
import io.github.semyonsinchenko.ladybug4j.planner.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator.Checkpoint;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.PlannerInvariantException;
import java.util.List;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/** Strip and reconstruction of flattens (design D8). */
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
                      EnumeratedPlans alternatives = PlanEquivalenceTest.alternatives(statement);
                      for (LogicalOperator alternative : alternatives.plans()) {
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
   * Strip, swap the children of the first inner hash join, reconstruct: the plan validates after
   * factorization and returns the reference statement result on every seeded graph.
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
                      int joinId = firstInnerHashJoin(flattenFree);
                      if (joinId < 0) {
                        return;
                      }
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
                      var planted = PlanEquivalenceTest.planted(statement);
                      for (long seed = 1; seed <= PlanEquivalenceTest.SEEDS; seed++) {
                        InMemoryGraph graph =
                            InMemoryGraph.random(
                                PlanEquivalenceTest.catalog(), seed * 7919 + query, planted);
                        PlanEquivalenceTest.assertSameResult(
                            PlanEquivalenceTest.part(statement).projectionBody(),
                            LogicalPlanInterpreter.execute(reference, graph),
                            LogicalPlanInterpreter.execute(rewritten, graph),
                            "q" + query + " seed " + seed);
                      }
                    }));
  }

  private static int firstInnerHashJoin(LogicalPlan plan) {
    for (int id = 0; id < plan.operators().size(); id++) {
      if (plan.operator(id) instanceof HashJoin join && join.joinType() == JoinType.INNER) {
        return id;
      }
    }
    return -1;
  }
}
