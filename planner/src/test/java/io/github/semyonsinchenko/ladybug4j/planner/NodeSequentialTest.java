package io.github.semyonsinchenko.ladybug4j.planner;

import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.comparison;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.int64;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.node;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.prop;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.rel;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ExtendDirection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Native {@code isNodeSequentialOnPlan}: the enumerator extends from the root scan node, and from a
 * node bound by an extension only when a filter sits below the outermost extension, including a
 * filter on the root scan.
 */
class NodeSequentialTest {

  private final NodeExpression a = node("_0_a", "a", 0);
  private final NodeExpression b = node("_2_b", "b", 1);
  private final NodeExpression c = node("_4_c", "c", 2);
  private final RelExpression ab = rel("_8_", a, b, 10);
  private final RelExpression bc = rel("_9_", b, c, 11);
  private final BoundExpression onA =
      comparison(ExpressionType.EQUALS, prop(a, "ID"), int64("_12_1", 1));
  private final BoundExpression onB =
      comparison(ExpressionType.EQUALS, prop(b, "ID"), int64("_13_1", 1));

  private static LogicalOperator scan(NodeExpression node) {
    return new ScanNodeTable(
        node,
        List.of(node.entries().getFirst().oid().value()),
        List.of(prop(node, "ID")),
        List.of());
  }

  private static LogicalOperator extend(
      LogicalOperator input, NodeExpression bound, NodeExpression nbr, RelExpression rel) {
    return FlattenRules.flattenChildren(
        new Extend(bound, nbr, rel, ExtendDirection.FWD, List.of(), input, List.of()));
  }

  @Test
  void theRootScanNodeIsSequential() {
    assertTrue(JoinOrderEnumerator.isNodeSequential(scan(a), a));
    assertTrue(JoinOrderEnumerator.isNodeSequential(extend(scan(a), a, b, ab), a));
    assertFalse(JoinOrderEnumerator.isNodeSequential(scan(a), b));
  }

  @Test
  void anUnfilteredChainIsNotContinued() {
    LogicalOperator oneHop = extend(scan(a), a, b, ab);
    assertFalse(JoinOrderEnumerator.isNodeSequential(oneHop, b));
    // A filter above the outermost extension does not count: the chain below it is unfiltered.
    assertFalse(JoinOrderEnumerator.isNodeSequential(new Filter(onB, oneHop), b));
  }

  @Test
  void aFilterInsideTheChainAllowsContinuingIt() {
    LogicalOperator filtered = new Filter(onB, extend(scan(a), a, b, ab));
    LogicalOperator twoHops = extend(filtered, b, c, bc);
    assertTrue(JoinOrderEnumerator.isNodeSequential(twoHops, c));
    assertTrue(JoinOrderEnumerator.isNodeSequential(twoHops, b));
    // A filter on the root scan is below the first extension, so a selective start counts too.
    assertTrue(JoinOrderEnumerator.isNodeSequential(extend(new Filter(onA, scan(a)), a, b, ab), b));
  }
}
