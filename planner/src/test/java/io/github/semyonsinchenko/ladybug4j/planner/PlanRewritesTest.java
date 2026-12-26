package io.github.semyonsinchenko.ladybug4j.planner;

import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.node;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.prop;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotSame;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PlanEstimates;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PlannerInvariantException;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Copy-on-write rewrites, positional operator IDs, and estimates. */
class PlanRewritesTest {

  private static final BoundStatementResult NO_RESULT = new BoundStatementResult(List.of());

  private final NodeExpression a = node("_0_a", "a", 0);
  private final NodeExpression b = node("_2_b", "b", 1);

  /** {@code PROJECTION -> HJ(a._ID){S(a)}{S(a)}} with one scan object at positions 2 and 3. */
  private LogicalPlan shared(ScanNodeTable scan) {
    return new LogicalPlan(
        new Projection(
            List.of(a.internalId()), new HashJoin(List.of(a.internalId()), scan, scan, List.of())),
        NO_RESULT);
  }

  private ScanNodeTable scanA() {
    return new ScanNodeTable(a, List.of(0L), List.of(), List.of());
  }

  @Test
  void sharedObjectIsReplacedAtOnePositionOnly() {
    ScanNodeTable scan = scanA();
    LogicalPlan plan = shared(scan);
    ScanNodeTable other = new ScanNodeTable(b, List.of(1L), List.of(), List.of());
    LogicalPlan rewritten = PlanRewrites.replace(plan, 3, other);
    assertSame(scan, rewritten.operator(2));
    assertSame(other, rewritten.operator(3));
    assertNotSame(plan.root(), rewritten.root());
    assertSame(scan, plan.operator(3), "the original plan is untouched");
  }

  @Test
  void ambiguousOrForeignOperatorsHaveNoId() {
    ScanNodeTable scan = scanA();
    LogicalPlan plan = shared(scan);
    PlannerInvariantException ambiguous =
        assertThrows(PlannerInvariantException.class, () -> plan.operatorId(scan));
    assertTrue(ambiguous.getMessage().contains("[2, 3]"), ambiguous.getMessage());
    assertThrows(PlannerInvariantException.class, () -> plan.operatorId(scanA()));
    assertEquals(1, plan.operatorId(plan.operator(1)));
    assertThrows(PlannerInvariantException.class, () -> plan.operator(4));
  }

  @Test
  void identicalChildrenRebuildNothing() {
    LogicalPlan plan = shared(scanA());
    assertSame(plan.root(), PlanRewrites.transformUp(plan.root(), operator -> operator));
    assertSame(plan.root(), plan.root().withChildren(plan.root().children()));
    assertThrows(PlannerInvariantException.class, () -> plan.root().withChildren(List.of()));
  }

  @Test
  void estimatesDoNotChangeEqualityAndPrintOnlyWhereSet() {
    LogicalPlan plan = shared(scanA());
    LogicalPlan one = plan.withEstimates(PlanEstimates.builder(plan).set(1, 4, 9).build());
    LogicalPlan two = plan.withEstimates(PlanEstimates.builder(plan).set(0, 1, 1).build());
    assertEquals(plan, one);
    assertEquals(one, two);
    assertEquals(one.hashCode(), two.hashCode());
    assertSame(plan.root(), one.root());
    assertNotEquals(plan.explain(), one.explain());
    assertEquals(
        plan.explain()
            .replace("\nCHILD:\n    #2", "\n  estimate: cardinality=4 cost=9\nCHILD:\n    #2"),
        one.explain());
  }

  @Test
  void estimatesRejectUnknownIdsNegativeValuesAndOtherPlans() {
    LogicalPlan plan = shared(scanA());
    PlanEstimates.Builder builder = PlanEstimates.builder(plan);
    assertThrows(PlannerInvariantException.class, () -> builder.set(4, 1, 1));
    assertThrows(PlannerInvariantException.class, () -> builder.set(-1, 1, 1));
    assertThrows(PlannerInvariantException.class, () -> builder.set(0, -1, 1));
    assertThrows(PlannerInvariantException.class, () -> builder.set(0, 1, -1));
    LogicalPlan smaller = new LogicalPlan(scanA(), NO_RESULT);
    assertThrows(PlannerInvariantException.class, () -> smaller.withEstimates(builder.build()));
    assertEquals(-1, builder.build().cardinality(0));
    PlanEstimates built = builder.build();
    for (int id : new int[] {-1, 4}) {
      assertThrows(PlannerInvariantException.class, () -> built.has(id));
      assertThrows(PlannerInvariantException.class, () -> built.cardinality(id));
      assertThrows(PlannerInvariantException.class, () -> built.cost(id));
    }
  }

  @Test
  void replaceChildRederivesTheSchema() {
    LogicalPlan plan = shared(scanA());
    ScanNodeTable withName = new ScanNodeTable(a, List.of(0L), List.of(prop(a, "name")), List.of());
    LogicalOperator join = PlanRewrites.replaceChild(plan.operator(1), 1, withName);
    assertNotEquals(plan.operator(1).schema(), join.schema());
    assertSame(plan.operator(2), join.children().getFirst());
  }
}
