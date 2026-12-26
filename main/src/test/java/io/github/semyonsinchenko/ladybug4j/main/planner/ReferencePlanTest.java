package io.github.semyonsinchenko.ladybug4j.main.planner;

import static io.github.semyonsinchenko.ladybug4j.main.planner.PlannerFixtures.benchmark;
import static io.github.semyonsinchenko.ladybug4j.main.planner.PlannerFixtures.plan;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ExtendDirection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CrossProduct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Distinct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.DummyScan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Limit;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.MultiplicityReducer;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.OrderBy;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Reference-plan shapes of benchmark queries (tasks 3.1 to 3.3). */
class ReferencePlanTest {

  static <T extends LogicalOperator> List<T> all(LogicalPlan plan, Class<T> type) {
    List<T> result = new ArrayList<>();
    for (LogicalOperator operator : plan.operators()) {
      if (type.isInstance(operator)) {
        result.add(type.cast(operator));
      }
    }
    return result;
  }

  static ScanNodeTable scanOf(LogicalPlan plan, String rawVariable) {
    for (ScanNodeTable scan : all(plan, ScanNodeTable.class)) {
      if (scan.node().variableName().equals(rawVariable) && !scan.properties().isEmpty()) {
        return scan;
      }
    }
    throw new AssertionError("no property scan of " + rawVariable);
  }

  static List<String> names(List<? extends BoundExpression> expressions) {
    List<String> result = new ArrayList<>();
    for (BoundExpression expression : expressions) {
      result.add(expression.render());
    }
    return result;
  }

  /** The operator directly below {@code operator}. */
  static LogicalOperator below(LogicalOperator operator) {
    return operator.children().getFirst();
  }

  // Entry point.

  @Test
  void planningLeavesTheBoundStatementUnchanged() {
    for (int q = 1; q <= 30; q++) {
      BoundStatement bound = PlannerFixtures.bind(PlannerFixtures.benchmarkQuery(q));
      BoundStatement untouched = PlannerFixtures.bind(PlannerFixtures.benchmarkQuery(q));
      Planner.plan(bound);
      assertEquals(untouched, bound, "q" + q);
    }
  }

  @Test
  void finalProjectionListsTheResultColumnsInOrder() {
    LogicalPlan q1 = benchmark(1);
    Projection projection = assertInstanceOf(Projection.class, q1.root());
    assertEquals(List.of("p.firstName", "p.lastName"), names(projection.expressions()));
    List<BoundExpression> columns = new ArrayList<>();
    for (BoundStatementResult.Column column : q1.result().columns()) {
      columns.add(column.expression());
    }
    assertEquals(columns, projection.expressions());
    assertEquals(
        List.of("p.firstName", "p.lastName"),
        q1.result().columns().stream().map(BoundStatementResult.Column::name).toList());
  }

  // 3.1 Property collection and conjunct order.

  @Test
  void scansReadTheirPropertiesInFirstUseOrder() {
    assertEquals(
        List.of("p.firstName", "p.lastName"), names(scanOf(benchmark(1), "p").properties()));
    assertEquals(List.of("post.ID"), names(scanOf(benchmark(3), "post").properties()));
    assertEquals(
        List.of("person.firstName", "person.lastName"),
        names(scanOf(benchmark(3), "person").properties()));
    assertEquals(List.of("p.ID"), names(scanOf(benchmark(7), "p").properties()));
    assertEquals(List.of(".name"), names(scanOf(benchmark(14), "").properties()));
  }

  @Test
  void conjunctsFollowNativeOrderAndAreNotRepeated() {
    // Filters on one variable stack bottom-up in conjunct order.
    List<String> q2 = new ArrayList<>();
    for (Filter filter : all(benchmark(2), Filter.class)) {
      q2.add(filter.predicate().render());
    }
    assertEquals(
        List.of(
            "EQUALS(p.lastName,Zhang)", "EQUALS(p.firstName,Lei)", "CONTAINS(post.content,Zulu)"),
        q2);
    // The inline map of query 7 and its WHERE conjunct are each applied once.
    List<String> q7 = new ArrayList<>();
    for (Filter filter : all(benchmark(7), Filter.class)) {
      q7.add(filter.predicate().render());
    }
    q7.sort(null);
    assertEquals(List.of("EQUALS(p.ID,1786706544494)", "EQUALS(t.name,Jamaica)"), q7);
    assertEquals(1, all(benchmark(14), Filter.class).size());
  }

  // 3.2 Query graph planning.

  @Test
  void branchExtendsBothRelationshipsFromTheStartNode() {
    LogicalPlan q1 = benchmark(1);
    assertEquals(
        "HJ(pl._ID){HJ(t._ID){E(pl)E(t)S(p)}{Filter()S(t)}}{Filter()S(pl)}", q1.encodeJoin());
    for (Extend extend : all(q1, Extend.class)) {
      assertEquals("p", extend.boundNode().variableName());
      assertEquals(ExtendDirection.FWD, extend.direction());
    }
  }

  @Test
  void reverseArrowExtendsBackward() {
    Extend extend = all(benchmark(2), Extend.class).getFirst();
    assertEquals("p", extend.boundNode().variableName());
    assertEquals("post", extend.nbrNode().variableName());
    assertEquals(ExtendDirection.BWD, extend.direction());
    assertEquals("postHasCreator", extend.rel().entries().getFirst().name());
  }

  @Test
  void filtersApplyOnlyOnceTheirVariablesAreBound() {
    LogicalPlan q9 = benchmark(9);
    for (Filter filter : all(q9, Filter.class)) {
      LogicalOperator child = below(filter);
      while (!(child instanceof ScanNodeTable)) {
        child = below(child);
      }
      String variable = ((ScanNodeTable) child).node().variableName();
      String predicate = filter.predicate().render();
      assertTrue(predicate.contains(variable + "."), predicate + " above the scan of " + variable);
    }
    assertEquals(2, all(q9, Filter.class).size());
  }

  @Test
  void singleNodeQueryIsAFilteredScan() {
    assertEquals("Filter()Filter()S(c)", benchmark(20).encodeJoin());
  }

  @Test
  void treePatternHasNoCycleJoin() {
    for (HashJoin join : all(benchmark(22), HashJoin.class)) {
      assertEquals(1, join.joinNodeIds().size());
    }
  }

  @Test
  void cycleClosesWithAJoinOnBothEndpointIds() {
    LogicalPlan q30 = benchmark(30);
    assertEquals("HJ(c._ID,creator._ID){E(creator)E(post)S(c)}{E(creator)S(c)}", q30.encodeJoin());
    HashJoin closing = all(q30, HashJoin.class).getFirst();
    assertEquals(List.of("c._ID", "creator._ID"), names(closing.joinNodeIds()));
    List<String> creators = new ArrayList<>();
    for (Extend extend : all(q30, Extend.class)) {
      if (extend.nbrNode().variableName().equals("creator")) {
        creators.add(extend.nbrNode().uniqueName());
      }
    }
    assertEquals(List.of("_2_creator", "_2_creator"), creators);
  }

  @Test
  void disconnectedGraphsJoinByCrossProductLeftFirst() {
    LogicalPlan plan =
        plan("MATCH (a:Person), (t:Tag) WHERE a.ID = t.ID AND t.name = 'x' RETURN a.ID, t.name");
    CrossProduct crossProduct = all(plan, CrossProduct.class).getFirst();
    assertEquals("CP(){S(a)}{Filter()S(t)}", plan.encodeJoin().replaceFirst("^Filter\\(\\)", ""));
    // The cross-graph conjunct is applied above the cross product.
    LogicalOperator above = plan.operators().get(plan.operators().indexOf(crossProduct) - 1);
    while (!(above instanceof Filter)) {
      above = plan.operators().get(plan.operators().indexOf(above) - 1);
    }
    assertEquals("EQUALS(a.ID,t.ID)", ((Filter) above).predicate().render());
  }

  // 3.3 Projection body.

  @Test
  void implicitGroupingThenOrderThenLimit() {
    LogicalPlan q11 = benchmark(11);
    assertEquals(
        List.of(
            LogicalOperatorType.LIMIT,
            LogicalOperatorType.MULTIPLICITY_REDUCER,
            LogicalOperatorType.PROJECTION,
            LogicalOperatorType.ORDER_BY,
            LogicalOperatorType.PROJECTION,
            LogicalOperatorType.AGGREGATE,
            LogicalOperatorType.PROJECTION),
        q11.operators().subList(0, 7).stream().map(LogicalOperator::type).toList());
    Aggregate aggregate = all(q11, Aggregate.class).getFirst();
    assertEquals(List.of("o.name"), names(aggregate.keys()));
    assertEquals(List.of("num_e"), names(aggregate.aggregates()));
    OrderBy orderBy = all(q11, OrderBy.class).getFirst();
    assertEquals(List.of(false), orderBy.ascending());
    assertEquals(1L, all(q11, Limit.class).getFirst().limit().getAsLong());
  }

  @Test
  void resultDistinctThenLimit() {
    LogicalPlan q5 = benchmark(5);
    Limit limit = assertInstanceOf(Limit.class, q5.root());
    assertEquals(10L, limit.limit().getAsLong());
    assertInstanceOf(MultiplicityReducer.class, below(limit));
    Distinct distinct = assertInstanceOf(Distinct.class, below(below(limit)));
    assertEquals(List.of("p.firstName", "p.lastName"), names(distinct.keys()));
  }

  @Test
  void countStarHasNoAggregateInput() {
    LogicalPlan q17 = benchmark(17);
    Aggregate aggregate = all(q17, Aggregate.class).getFirst();
    Projection input = assertInstanceOf(Projection.class, below(aggregate));
    assertEquals(List.of("t.name"), names(input.expressions()));
  }

  @Test
  void booleanAggregateComparisonIsAProjectionAboveTheAggregate() {
    LogicalPlan q30 = benchmark(30);
    Projection root = assertInstanceOf(Projection.class, q30.root());
    assertEquals(List.of("has_self_reply"), names(root.expressions()));
    assertEquals(
        "GREATER_THAN(COUNT(DISTINCT c.ID),0)", root.expressions().getFirst().renderInternal());
    Aggregate aggregate = assertInstanceOf(Aggregate.class, below(root));
    assertTrue(aggregate.keys().isEmpty());
    assertEquals(List.of("COUNT(DISTINCT c.ID)"), names(aggregate.aggregates()));
  }

  @Test
  void statementWithoutReadingClauseStartsFromADummyScan() {
    LogicalPlan plan = plan("RETURN 1 < 2");
    Projection root = assertInstanceOf(Projection.class, plan.root());
    assertInstanceOf(DummyScan.class, below(root));
  }

  @Test
  void scannedPropertiesNeverIncludeTheInternalId() {
    for (int q = 1; q <= 30; q++) {
      for (ScanNodeTable scan : all(benchmark(q), ScanNodeTable.class)) {
        for (PropertyExpression property : scan.properties()) {
          assertTrue(!property.isInternalId(), "q" + q);
        }
      }
    }
  }
}
