package io.github.semyonsinchenko.ladybug4j.planner;

import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.comparison;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.int64;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.node;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.prop;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.rel;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ExtendDirection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PhysicalAlternative.PrimaryKeyLookupCandidate;
import java.util.List;
import org.junit.jupiter.api.Test;

class PlanPrinterTest {

  private final NodeExpression a = node("_0_a", "a", 0);
  private final NodeExpression b = node("_2_b", "b", 1);
  private final RelExpression ab = rel("_4_", a, b, 10);

  /** {@code PROJECTION -> HASH_JOIN(b){E(b) <- FLATTEN <- FILTER <- S(a)}{S(b)}}. */
  private LogicalPlan plan() {
    var key = comparison(ExpressionType.EQUALS, prop(a, "ID"), int64("_6_7", 7));
    LogicalOperator scanA =
        new Filter(
            key,
            new ScanNodeTable(
                a,
                List.of(0L),
                List.of(prop(a, "ID")),
                List.of(new PrimaryKeyLookupCandidate(prop(a, "ID"), int64("_6_7", 7)))));
    LogicalOperator probe =
        new Extend(a, b, ab, ExtendDirection.FWD, List.of(), new Flatten(0, scanA), List.of());
    LogicalOperator build = new ScanNodeTable(b, List.of(1L), List.of(prop(b, "name")), List.of());
    LogicalOperator join = new HashJoin(List.of(b.internalId()), probe, build, List.of());
    return new LogicalPlan(
        new Projection(List.of(prop(b, "name")), join), new BoundStatementResult(List.of()));
  }

  @Test
  void explainFollowsTheNativeLayoutWithIdsSchemasAndAlternatives() {
    assertEquals(
        """
        #0 PROJECTION[b.name]
          schema: g0(flat){} g1{_2_b.name} g2{}
        #1 HASH_JOIN[b._ID]
          schema: g0(flat){_0_a._ID,_0_a.ID} g1{_2_b._ID,_2_b.name} g2{}
        CHILD:
            #2 EXTEND[a-->b]
              schema: g0(flat){_0_a._ID,_0_a.ID} g1{_2_b._ID}
            #3 FLATTEN[]
              schema: g0(flat){_0_a._ID,_0_a.ID}
            #4 FILTER[EQUALS(a.ID,7)]
              schema: g0{_0_a._ID,_0_a.ID}
            #5 SCAN_NODE_TABLE[a._ID a.ID]
              schema: g0{_0_a._ID,_0_a.ID}
              alternatives: PrimaryKeyLookup(_0_a.ID=7)
        CHILD:
            #6 SCAN_NODE_TABLE[b._ID b.name]
              schema: g0{_2_b._ID,_2_b.name}
        """,
        plan().explain());
  }

  @Test
  void encodeJoinShowsOnlyJoinsExtendsScansAndFilters() {
    assertEquals("HJ(b._ID){E(b)Filter()S(a)}{S(b)}", plan().encodeJoin());
  }

  @Test
  void operatorIdsArePreOrderPositions() {
    List<LogicalOperator> operators = plan().operators();
    assertEquals(7, operators.size());
    assertEquals(LogicalOperatorType.PROJECTION, operators.get(0).type());
    assertEquals(LogicalOperatorType.SCAN_NODE_TABLE, operators.get(6).type());
  }

  @Test
  void structurallyEqualPlansPrintIdentically() {
    assertEquals(plan(), plan());
    assertEquals(plan().explain(), plan().explain());
  }
}
