package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.binder.bound.PathSemantic;
import io.github.semyonsinchenko.ladybug4j.planner.CanonicalRetention;
import io.github.semyonsinchenko.ladybug4j.planner.EnumeratedPlans;
import io.github.semyonsinchenko.ladybug4j.planner.JoinOrderEnumerator;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ExtendDirection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.RecursiveExtend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PhysicalAlternative.IntersectCandidate;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The planner delta scenarios of the recursive extend (tasks 4.1, 4.2). */
class RecursiveExtendPlanTest {

  private static <T extends LogicalOperator> List<T> all(LogicalOperator root, Class<T> type) {
    List<T> result = new ArrayList<>();
    collect(root, type, result);
    return result;
  }

  private static <T extends LogicalOperator> void collect(
      LogicalOperator operator, Class<T> type, List<T> out) {
    if (type.isInstance(operator)) {
      out.add(type.cast(operator));
    }
    for (LogicalOperator child : operator.children()) {
      collect(child, type, out);
    }
  }

  private static LogicalPlan plan(String query) {
    BoundStatement statement = PlannerFixtures.bind(query);
    LogicalPlan plan = Planner.plan(statement);
    PlanValidator.validate(plan, statement, PlanValidator.Checkpoint.PLANNER_OUTPUT);
    return plan;
  }

  @Test
  void recursivePlan() {
    LogicalPlan plan =
        plan("MATCH (a:Person)-[:knows*1..2]->(b:Person) WHERE a.ID = 1 RETURN b.ID");
    RecursiveExtend extend = all(plan.root(), RecursiveExtend.class).getFirst();
    HashJoin join = null;
    for (HashJoin candidate : all(plan.root(), HashJoin.class)) {
      if (candidate.probe() == extend) {
        join = candidate;
      }
    }
    assertNotNull(join, plan.explain());
    assertEquals(JoinType.INNER, join.joinType());
    assertEquals(1, join.joinNodeIds().size());
    assertEquals("a", extend.boundNode().variableName());
    assertEquals("b", extend.nbrNode().variableName());
    assertEquals(ExtendDirection.FWD, extend.direction());
    assertEquals(1, extend.recursive().lowerBound());
    assertEquals(2, extend.recursive().upperBound());
    assertEquals(PathSemantic.WALK, extend.recursive().semantic());
    assertEquals(List.of("knows"), extend.rel().entries().stream().map(e -> e.name()).toList());
    assertTrue(extend.nodePredicateChild().isEmpty());
    assertFalse(extend.limit().isPresent());
    assertFalse(extend.inputNodeMasked());
    assertFalse(extend.outputNodeMasked());
    assertEquals(
        join.joinNodeIds().getFirst().uniqueName(), extend.boundNode().internalId().uniqueName());
    // No path-property probe above the extend in this change.
    assertTrue(
        plan.operators().stream()
            .noneMatch(
                o ->
                    o.type()
                        == io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperatorType
                            .PATH_PROPERTY_PROBE),
        plan.explain());
    // The build side binds the same node and applies a.ID = 1.
    assertNotNull(findScan(join.build(), "a"), plan.explain());
    List<Filter> buildFilters = all(join.build(), Filter.class);
    assertFalse(buildFilters.isEmpty(), plan.explain());
    assertTrue(
        buildFilters.stream().anyMatch(f -> f.predicate().render().contains("a.ID")),
        plan.explain());
  }

  @Test
  void nodePredicatePlan() {
    LogicalPlan plan =
        plan(
            "MATCH (a:Person)-[:knows* TRAIL 2..3 (r, n | WHERE n.ID > 1)]->(b:Person)"
                + " RETURN b.ID");
    RecursiveExtend extend = all(plan.root(), RecursiveExtend.class).getFirst();
    assertTrue(extend.recursive().nodePredicate().isPresent(), plan.explain());
    LogicalOperator child = extend.nodePredicateChild().orElseThrow();
    assertEquals(
        io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskTargetType
            .RECURSIVE_EXTEND_PATH_NODE,
        assertInstanceOf(
                io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.SemiMasker.class,
                child)
            .targetType());
    assertNotNull(findScan(child, "n"), plan.explain());
    assertFalse(all(child, Filter.class).isEmpty(), plan.explain());
  }

  @Test
  void explainShowsThePattern() {
    LogicalPlan plan =
        plan(
            "MATCH (a:Person)-[:studyAt* TRAIL 2..3 (r, n | WHERE r.classYear >"
                + " 1)]->(b:Organisation) RETURN b.ID");
    String explain = plan.explain();
    assertTrue(explain.contains("RECURSIVE_EXTEND["), explain);
    assertTrue(explain.contains("studyAt*2..3 TRAIL"), explain);
    assertTrue(explain.contains("WHERE"), explain);
  }

  @Test
  void recursiveRelationshipsInJoinEnumeration() {
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (x:Person)-[:knows]->(a:Person)-[:knows*1..2]->(b:Person) RETURN count(*)");
    List<EnumeratedPlans> graphs =
        JoinOrderEnumerator.enumerate(statement, new CanonicalRetention());
    assertFalse(graphs.isEmpty());
    int inspected = 0;
    for (EnumeratedPlans graph : graphs) {
      for (LogicalOperator candidate : graph.plans()) {
        inspected++;
        assertEquals(1, all(candidate, RecursiveExtend.class).size(), explain(candidate));
        RecursiveExtend extend = all(candidate, RecursiveExtend.class).getFirst();
        assertTrue(
            all(candidate, HashJoin.class).stream()
                .anyMatch(join -> unwrap(join.probe()) == extend),
            "the recursive relationship is not placed as a recursive extend under a hash join\n"
                + explain(candidate));
        assertTrue(
            all(
                    candidate,
                    io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Intersect
                        .class)
                .isEmpty(),
            "a recursive relationship entered an intersection\n" + explain(candidate));
        for (io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend fixed :
            all(
                candidate,
                io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend.class)) {
          assertFalse(fixed.rel().isRecursive(), "a recursive rel became a fixed extend");
        }
        for (HashJoin join : all(candidate, HashJoin.class)) {
          assertFalse(
              join.alternatives().stream().anyMatch(a -> a instanceof IntersectCandidate),
              "an intersection candidate was retained\n" + explain(candidate));
        }
        for (io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.QueryPrimaryKeyLookup
            lookup :
                all(
                    candidate,
                    io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator
                        .QueryPrimaryKeyLookup.class)) {
          assertTrue(
              all(lookup, RecursiveExtend.class).isEmpty(),
              "a recursive relationship entered a lookup join\n" + explain(candidate));
        }
      }
    }
    assertTrue(inspected > 1, "one candidate is not an enumeration");
  }

  private static LogicalOperator unwrap(LogicalOperator operator) {
    LogicalOperator current = operator;
    while (current
        instanceof
        io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Flatten flatten) {
      current = flatten.child();
    }
    return current;
  }

  private static String explain(LogicalOperator operator) {
    return new LogicalPlan(operator, new BoundStatementResult(List.of())).explain();
  }

  private static ScanNodeTable findScan(LogicalOperator root, String variable) {
    for (ScanNodeTable scan : all(root, ScanNodeTable.class)) {
      if (scan.node().variableName().equals(variable)) {
        return scan;
      }
    }
    return null;
  }
}
