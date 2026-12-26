package io.github.semyonsinchenko.ladybug4j.planner;

import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.comparison;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.int64;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.node;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.prop;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.rel;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.QueryGraph;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.planner.SubqueryGraph.QueryGraphContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperatorType;
import java.util.List;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

class SubqueryGraphTest {

  private final NodeExpression a = node("_0_a", "a", 0);
  private final NodeExpression b = node("_2_b", "b", 1);
  private final NodeExpression c = node("_4_c", "c", 2);
  private final RelExpression ab = rel("_6_", a, b, 10);
  private final RelExpression bc = rel("_8_", b, c, 11);

  /** a - b - c with b trivial (bit 1). */
  private final QueryGraphContext context =
      new QueryGraphContext(new QueryGraph(List.of(a, b, c), List.of(ab, bc)), 0b010);

  @Test
  void levelCountsSelectedNodesAndRels() {
    SubqueryGraph empty = SubqueryGraph.empty(context);
    assertEquals(0, empty.level());
    assertEquals(1, empty.withRel(0).level());
    assertTrue(empty.withRel(0).isSingleRel());
    assertTrue(empty.withNode(2).isSingleNode());
    assertEquals(3, empty.withNode(0).withRel(0).withRel(1).level());
  }

  @Test
  void relationshipsImplyTheirEndpoints() {
    SubqueryGraph rel = SubqueryGraph.empty(context).withRel(0);
    assertEquals(0b011, rel.allNodes());
    assertEquals(List.of(1), rel.connectedNodePositions(SubqueryGraph.empty(context).withRel(1)));
  }

  @Test
  void onlyTrivialNodesAreCoveredByImplication() {
    SubqueryGraph rel = SubqueryGraph.empty(context).withRel(0);
    assertFalse(rel.coversNode(0), "a has properties and needs its own bit");
    assertTrue(rel.coversNode(1), "b is trivial and implied by a-b");
    assertTrue(rel.containsAllVariables(Set.of("_2_b", "_6_")));
    assertFalse(rel.containsAllVariables(Set.of("_0_a")));
    assertFalse(context.complete(rel));
    SubqueryGraph all = SubqueryGraph.empty(context).withNode(0).withNode(2).withRel(0).withRel(1);
    assertTrue(context.complete(all));
  }

  @Test
  void canonicalOrderComparesRelationshipBitsFirst() {
    SubqueryGraph empty = SubqueryGraph.empty(context);
    TreeSet<SubqueryGraph> ordered =
        new TreeSet<>(
            List.of(empty.withRel(1), empty.withNode(2), empty.withRel(0), empty.withNode(0)));
    assertEquals(
        List.of(empty.withNode(0), empty.withNode(2), empty.withRel(0), empty.withRel(1)),
        List.copyOf(ordered));
  }

  @Test
  void canonicalRetentionDeduplicatesAndCapsEachRootKind() {
    CanonicalRetention retention = new CanonicalRetention();
    RetainedPlans retained = new RetainedPlans();
    for (int i = 0; i <= CanonicalRetention.MAX_NUM_PLANS; i++) {
      ScanNodeTable scan = new ScanNodeTable(a, List.of(0L), List.of(prop(a, "ID")), List.of());
      var predicate = comparison(ExpressionType.EQUALS, prop(a, "ID"), int64("_9_" + i, i));
      assertTrue(retention.offer(retained, candidate(new Filter(predicate, scan))));
    }
    assertEquals(17, retained.size());
    assertTrue(
        retention.offer(retained, candidate(retained.plans().getFirst())),
        "a duplicate is not truncation");
    ScanNodeTable another = new ScanNodeTable(a, List.of(0L), List.of(prop(a, "name")), List.of());
    assertFalse(
        retention.offer(retained, candidate(another)), "the 18th scan-rooted plan is rejected");
    assertEquals(
        LogicalOperatorType.SCAN_NODE_TABLE, CanonicalRetention.rootType(retained.plans().get(3)));
    assertFalse(retention.isFull(retained, LogicalOperatorType.HASH_JOIN));
  }

  private static SubgraphPlanRetention.Candidate candidate(LogicalOperator plan) {
    return new SubgraphPlanRetention.Candidate(plan, plan.hashCode(), 0);
  }
}
