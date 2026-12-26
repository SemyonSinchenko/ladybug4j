package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.planner.Factorization;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator.Checkpoint;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ExtendDirection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CountRelTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Distinct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PlannerInvariantException;
import java.util.List;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * The optimizer plan vocabulary additions: a distinct capped by a pushed skip and limit, the direct
 * relationship count, and early exit of the pull-based interpreter.
 */
class OptimizerPlanShapesTest {

  private static LogicalPlan stripped(LogicalPlan plan) {
    return new LogicalPlan(Factorization.strip(plan.root()), plan.result());
  }

  private static LogicalPlan reconstructed(LogicalPlan plan) {
    return new LogicalPlan(Factorization.reconstruct(plan.root()), plan.result());
  }

  private static int firstOf(LogicalPlan plan, Class<? extends LogicalOperator> type) {
    for (int id = 0; id < plan.operators().size(); id++) {
      if (type.isInstance(plan.operator(id))) {
        return id;
      }
    }
    throw new AssertionError("no " + type.getSimpleName() + " in\n" + plan.explain());
  }

  private static void assertRewriteOnly(BoundStatement statement, LogicalPlan plan) {
    assertDoesNotThrow(
        () -> PlanValidator.validate(stripped(plan), statement, Checkpoint.FLATTEN_FREE));
    for (Checkpoint checkpoint : List.of(Checkpoint.FACTORIZED, Checkpoint.PHYSICAL_MAPPING)) {
      assertDoesNotThrow(() -> PlanValidator.validate(plan, statement, checkpoint));
    }
    assertThrows(
        PlannerInvariantException.class,
        () -> PlanValidator.validate(plan, statement, Checkpoint.PLANNER_OUTPUT));
  }

  /** Query 5 with {@code limit} (and {@code skip}) recorded on its distinct. */
  private static LogicalPlan cappedQueryFive(OptionalLong skip, OptionalLong limit) {
    LogicalPlan reference = PlannerFixtures.benchmark(5);
    int distinctId = firstOf(reference, Distinct.class);
    Distinct distinct = (Distinct) reference.operator(distinctId);
    return PlanRewrites.replace(
        reference, distinctId, new Distinct(distinct.keys(), skip, limit, distinct.child()));
  }

  @Test
  void aDistinctCapIsARewriteShapeAndPrintsOnItsOwnLine() {
    BoundStatement statement = PlanEquivalenceTest.bound(5);
    LogicalPlan reference = Planner.plan(statement);
    LogicalPlan capped = cappedQueryFive(OptionalLong.empty(), OptionalLong.of(10));
    assertRewriteOnly(statement, capped);
    assertTrue(capped.explain().contains("  limit: limit=10\n"), capped.explain());
    assertTrue(!reference.explain().contains("limit:"), "unchanged plans print as before");
    assertEquals(
        reference.explain(),
        capped.explain().replace("  limit: limit=10\n", ""),
        "only the cap line differs");
    for (long seed = 1; seed <= PlanEquivalenceTest.SEEDS; seed++) {
      InMemoryGraph graph =
          InMemoryGraph.random(
              PlanEquivalenceTest.catalog(),
              seed * 7919 + 5,
              PlanEquivalenceTest.planted(statement));
      PlanEquivalenceTest.assertSameResult(
          PlanEquivalenceTest.part(statement).projectionBody(),
          NaiveMatcher.evaluate(statement, graph),
          LogicalPlanInterpreter.execute(capped, graph),
          "seed " + seed);
    }
  }

  @Test
  void aDistinctCapStopsAtSkipPlusLimitGroups() {
    LogicalPlan plan =
        PlannerFixtures.plan("MATCH (p:Person) RETURN DISTINCT p.lastName SKIP 1 LIMIT 1");
    int distinctId = firstOf(plan, Distinct.class);
    Distinct distinct = (Distinct) plan.operator(distinctId);
    LogicalPlan capped =
        PlanRewrites.replace(
            plan,
            distinctId,
            new Distinct(
                distinct.keys(), OptionalLong.of(1), OptionalLong.of(1), distinct.child()));
    InMemoryGraph graph = new InMemoryGraph(PlanEquivalenceTest.catalog());
    for (String name : List.of("A", "A", "B", "C", "D")) {
      graph.node("Person", "ID", (long) name.hashCode(), "lastName", name);
    }
    LogicalPlanInterpreter.Run run = LogicalPlanInterpreter.run(capped, graph);
    assertEquals(
        LogicalPlanInterpreter.execute(plan, graph), LogicalPlanInterpreter.execute(capped, graph));
    assertEquals(2, run.counters().rowsPerOperator()[distinctId], "skip + limit groups");
    assertEquals(3, run.counters().rowsPerOperator()[distinctId + 1], "A, A, B pulled; C, D not");
  }

  @Test
  void plannerOutputRejectsADistinctCapAndASkipNeedsALimit() {
    BoundStatement statement = PlanEquivalenceTest.bound(5);
    LogicalPlan capped = cappedQueryFive(OptionalLong.empty(), OptionalLong.of(10));
    assertThrows(
        PlannerInvariantException.class,
        () -> PlanValidator.validate(capped, statement, Checkpoint.PLANNER_OUTPUT));
    LogicalPlan skipOnly = cappedQueryFive(OptionalLong.of(3), OptionalLong.empty());
    for (Checkpoint checkpoint : List.of(Checkpoint.FACTORIZED, Checkpoint.PHYSICAL_MAPPING)) {
      PlannerInvariantException failure =
          assertThrows(
              PlannerInvariantException.class,
              () -> PlanValidator.validate(skipOnly, statement, checkpoint));
      assertTrue(failure.getMessage().contains("SKIP without LIMIT"), failure.getMessage());
    }
  }

  /** {@code MATCH (a:Person)-[k:knows]->(b:Person) RETURN COUNT(*)} with its count replaced. */
  private static LogicalPlan directCount(BoundStatement statement) {
    LogicalPlan flattenFree = stripped(Planner.plan(statement));
    int aggregateId = firstOf(flattenFree, Aggregate.class);
    Aggregate aggregate = (Aggregate) flattenFree.operator(aggregateId);
    Extend extend = (Extend) flattenFree.operator(firstOf(flattenFree, Extend.class));
    AggregateFunctionExpression count = aggregate.aggregates().getFirst();
    CountRelTable relCount = CountRelTable.of(extend, count).orElseThrow();
    return reconstructed(PlanRewrites.replace(flattenFree, aggregateId, relCount));
  }

  @Test
  void aDirectCountIsARewriteShapeThatCountsEdges() {
    BoundStatement statement =
        PlannerFixtures.bind("MATCH (a:Person)-[k:knows]->(b:Person) RETURN COUNT(*)");
    LogicalPlan plan = directCount(statement);
    assertRewriteOnly(statement, plan);
    assertTrue(plan.explain().contains("COUNT_REL_TABLE[COUNT_STAR()]"), plan.explain());
    assertTrue(plan.explain().contains("schema: g0(single){"), plan.explain());
    assertEquals("", plan.encodeJoin(), "a direct count is transparent in the join encoding");
    InMemoryGraph graph = new InMemoryGraph(PlanEquivalenceTest.catalog());
    InternalId ann = graph.node("Person", "ID", 1L);
    InternalId bob = graph.node("Person", "ID", 2L);
    InternalId cid = graph.node("Person", "ID", 3L);
    graph.edge("knows", ann, bob);
    graph.edge("knows", ann, cid);
    graph.edge("knows", cid, bob);
    graph.edge("hasInterest", ann, graph.node("Tag", "ID", 9L));
    assertEquals(List.of(List.of(3L)), LogicalPlanInterpreter.execute(plan, graph));
    assertEquals(0, LogicalPlanInterpreter.run(plan, graph).counters().edgesExpanded());
  }

  @Test
  void aDirectCountCannotCountBothDirections() {
    BoundStatement statement =
        PlannerFixtures.bind("MATCH (a:Person)-[k:knows]->(b:Person) RETURN COUNT(*)");
    CountRelTable count =
        (CountRelTable)
            directCount(statement).operator(firstOf(directCount(statement), CountRelTable.class));
    PlannerInvariantException failure =
        assertThrows(
            PlannerInvariantException.class,
            () ->
                new CountRelTable(
                    count.relTableIds(),
                    count.boundNodeTableIds(),
                    count.rel(),
                    count.boundNode(),
                    count.nbrNode(),
                    ExtendDirection.BOTH,
                    count.countExpression()));
    assertTrue(failure.getMessage().contains("BOTH"), failure.getMessage());
    BoundStatement undirected =
        PlannerFixtures.bind("MATCH (a:Person)-[k:knows]-(b:Person) RETURN COUNT(*)");
    LogicalPlan plan = stripped(Planner.plan(undirected));
    Extend extend = (Extend) plan.operator(firstOf(plan, Extend.class));
    Aggregate aggregate = (Aggregate) plan.operator(firstOf(plan, Aggregate.class));
    assertTrue(CountRelTable.of(extend, aggregate.aggregates().getFirst()).isEmpty());
  }

  @Test
  void aLimitOverAMultiMatchProbeExpandsFewerEdges() {
    InMemoryGraph graph = new InMemoryGraph(PlanEquivalenceTest.catalog());
    List<InternalId> people = new java.util.ArrayList<>();
    for (long i = 0; i < 6; i++) {
      people.add(graph.node("Person", "ID", i, "firstName", "P" + i));
    }
    for (InternalId from : people) {
      for (InternalId to : people) {
        if (!from.equals(to)) {
          graph.edge("knows", from, to);
        }
      }
    }
    String match = "MATCH (p:Person)-[:knows]->(q:Person) RETURN p.firstName, q.firstName";
    LogicalPlan limited = PlannerFixtures.plan(match + " LIMIT 1");
    LogicalPlan full = PlannerFixtures.plan(match);
    assertTrue(limited.encodeJoin().startsWith("HJ("), limited.encodeJoin());
    LogicalPlanInterpreter.Run limitedRun = LogicalPlanInterpreter.run(limited, graph);
    LogicalPlanInterpreter.Run fullRun = LogicalPlanInterpreter.run(full, graph);
    assertEquals(1, limitedRun.rows().size());
    assertEquals(30, fullRun.rows().size());
    assertEquals(30, fullRun.counters().edgesExpanded());
    assertTrue(
        limitedRun.counters().edgesExpanded() < fullRun.counters().edgesExpanded(),
        limitedRun.counters() + " vs " + fullRun.counters());
  }
}
