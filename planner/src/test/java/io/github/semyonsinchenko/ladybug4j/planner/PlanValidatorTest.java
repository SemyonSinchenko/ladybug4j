package io.github.semyonsinchenko.ladybug4j.planner;

import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.comparison;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.int64;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.node;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.prop;
import static io.github.semyonsinchenko.ladybug4j.planner.TestExpressions.rel;
import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.binder.QueryGraph;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.CrossProduct;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.ScanNodeTable;
import java.util.List;
import org.junit.jupiter.api.Test;

class PlanValidatorTest {

  private final NodeExpression a = node("_0_a", "a", 0);
  private final NodeExpression b = node("_2_b", "b", 1);
  private final RelExpression ab = rel("_4_", a, b, 10);
  private final QueryGraph graph = new QueryGraph(List.of(a, b), List.of(ab));
  private final BoundExpression predicate =
      comparison(ExpressionType.EQUALS, prop(a, "ID"), int64("_6_1", 1));

  private LogicalOperator scanA() {
    return new Filter(
        predicate, new ScanNodeTable(a, List.of(0L), List.of(prop(a, "ID")), List.of()));
  }

  private LogicalOperator extended(LogicalOperator input) {
    return new Extend(a, b, ab, ExtendDirection.FWD, List.of(), new Flatten(0, input), List.of());
  }

  @Test
  void completePlanIsAccepted() {
    assertDoesNotThrow(
        () -> PlanValidator.validateGraphPlan(extended(scanA()), graph, List.of(predicate)));
  }

  @Test
  void missingRelationshipIsRejected() {
    assertThrows(
        PlannerInvariantException.class,
        () -> PlanValidator.validateGraphPlan(scanA(), graph, List.of(predicate)));
  }

  @Test
  void duplicatedConjunctIsRejected() {
    LogicalOperator twice = new Filter(predicate, extended(scanA()));
    assertThrows(
        PlannerInvariantException.class,
        () -> PlanValidator.validateGraphPlan(twice, graph, List.of(predicate)));
  }

  @Test
  void droppedConjunctIsRejected() {
    LogicalOperator unfiltered =
        extended(new ScanNodeTable(a, List.of(0L), List.of(prop(a, "ID")), List.of()));
    assertThrows(
        PlannerInvariantException.class,
        () -> PlanValidator.validateGraphPlan(unfiltered, graph, List.of(predicate)));
  }

  @Test
  void unflattenedGroupIsRejectedAtConstruction() {
    assertThrows(
        PlannerInvariantException.class,
        () -> new Extend(a, b, ab, ExtendDirection.FWD, List.of(), scanA(), List.of()));
  }

  @Test
  void neighbourPropertyJoinIsOneBinding() {
    LogicalOperator nbrScan = new ScanNodeTable(b, List.of(1L), List.of(prop(b, "ID")), List.of());
    LogicalOperator joined =
        PlanBuilder.hashJoin(extended(scanA()), nbrScan, List.of(b.internalId()), List.of());
    assertDoesNotThrow(() -> PlanValidator.validateGraphPlan(joined, graph, List.of(predicate)));
  }

  @Test
  void nodeRebindingWithoutAJoinIsRejected() {
    // The projection drops b from scope, so the schema alone cannot see the second binding.
    LogicalOperator narrowed = new Projection(List.of(prop(a, "ID")), extended(scanA()));
    LogicalOperator rebound =
        new CrossProduct(narrowed, new ScanNodeTable(b, List.of(1L), List.of(), List.of()));
    assertThrows(
        PlannerInvariantException.class,
        () -> PlanValidator.validateGraphPlan(rebound, graph, List.of(predicate)));
  }

  @Test
  void joinBuildMustBindItsKeyNode() {
    LogicalOperator build = new ScanNodeTable(b, List.of(1L), List.of(), List.of());
    assertThrows(
        PlannerInvariantException.class,
        () ->
            PlanValidator.validateGraphPlan(
                new HashJoin(List.of(a.internalId()), extended(scanA()), build, List.of()),
                graph,
                List.of(predicate)));
  }

  @Test
  void finalProjectionMustListTheResultColumnsInOrder() {
    BoundExpression aId = prop(a, "ID");
    BoundExpression bId = prop(b, "ID");
    LogicalOperator nbrScan = new ScanNodeTable(b, List.of(1L), List.of(prop(b, "ID")), List.of());
    LogicalOperator input =
        PlanBuilder.hashJoin(extended(scanA()), nbrScan, List.of(b.internalId()), List.of());
    LogicalOperator projection = new Projection(List.of(aId, bId), input);
    BoundStatementResult inOrder = new BoundStatementResult(List.of(column(aId), column(bId)));
    BoundStatementResult swapped = new BoundStatementResult(List.of(column(bId), column(aId)));
    BoundStatementResult missing = new BoundStatementResult(List.of(column(aId)));
    assertDoesNotThrow(() -> PlanValidator.requireResultColumns(projection, inOrder));
    assertThrows(
        PlannerInvariantException.class,
        () -> PlanValidator.requireResultColumns(projection, swapped));
    assertThrows(
        PlannerInvariantException.class,
        () -> PlanValidator.requireResultColumns(projection, missing));
  }

  private static BoundStatementResult.Column column(BoundExpression expression) {
    return new BoundStatementResult.Column(
        expression.render(), LogicalType.INT64, true, expression);
  }
}
