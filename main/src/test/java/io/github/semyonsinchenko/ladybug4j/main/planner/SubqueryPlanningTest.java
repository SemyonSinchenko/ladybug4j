package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.SubqueryExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.plan.AccumulateType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinCondition;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Accumulate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CrossProduct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Distinct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ExpressionsScan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.Schema;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.TreeSet;
import org.junit.jupiter.api.Test;

/** Native {@code planSubquery} shapes from parsed queries. */
class SubqueryPlanningTest {

  private static final String NEGATED =
      "MATCH (a:Person)-[:knows]->(b:Person) WHERE NOT (b)-[:knows]->(a) RETURN COUNT(*)";
  private static final String PROJECTED_COUNT =
      "MATCH (a:Person) RETURN a.ID, COUNT { MATCH (a)-[:knows]->(b:Person) }";
  private static final String AGGREGATED =
      "MATCH (a:Person) RETURN SUM(COUNT { MATCH (a)-[:knows]->(b:Person) })";
  private static final String UNCORRELATED =
      "MATCH (a:Person) WHERE EXISTS { MATCH (b:Person) WHERE b.ID = 3 } RETURN a.ID";
  private static final String PROPERTY_CORRELATED =
      "MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE b.ID > a.ID } RETURN"
          + " a.ID";
  private static final String PROPERTY_CORRELATED_COUNT =
      "MATCH (a:Person) RETURN COUNT { MATCH (a)-[:knows]->(b:Person) WHERE b.ID > a.ID }";
  private static final String PATTERN =
      "MATCH (a:Person) WHERE (a)-[:knows]->(:Person) RETURN a.ID";
  private static final String NESTED =
      "MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE EXISTS { MATCH"
          + " (b)-[:knows]->(c:Person) } } RETURN a.ID";

  /** Every query of this class; each plans, with and without statistics. */
  static final List<String> PLANNED =
      List.of(
          NEGATED,
          PROJECTED_COUNT,
          AGGREGATED,
          UNCORRELATED,
          PROPERTY_CORRELATED,
          PROPERTY_CORRELATED_COUNT,
          PATTERN,
          NESTED,
          "MATCH (a:Person) WITH a, COUNT { MATCH (a)-[:knows]->(b:Person) } AS n WHERE n > 1"
              + " RETURN a.ID, n",
          "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN a.ID, EXISTS { MATCH"
              + " (b)-[:knows]->(c:Person) }");

  private static BoundRegularQuery bind(String query) {
    return (BoundRegularQuery) PlannerFixtures.bind(query);
  }

  private static LogicalPlan plan(String query) {
    return Planner.plan(bind(query));
  }

  private static <T> List<T> all(LogicalOperator root, Class<T> type) {
    List<T> result = new ArrayList<>();
    collect(root, type, result);
    return result;
  }

  private static <T> void collect(LogicalOperator operator, Class<T> type, List<T> out) {
    if (type.isInstance(operator)) {
      out.add(type.cast(operator));
    }
    for (LogicalOperator child : operator.children()) {
      collect(child, type, out);
    }
  }

  private static HashJoin join(LogicalPlan plan, JoinType type) {
    List<HashJoin> joins = new ArrayList<>();
    for (HashJoin join : all(plan.root(), HashJoin.class)) {
      if (join.joinType() == type) {
        joins.add(join);
      }
    }
    assertEquals(1, joins.size(), plan.explain());
    return joins.getFirst();
  }

  private static LogicalOperator belowFlattens(LogicalOperator operator) {
    LogicalOperator current = operator;
    while (current instanceof Flatten flatten) {
      current = flatten.child();
    }
    return current;
  }

  private static Set<String> scannedNodes(LogicalOperator operator) {
    Set<String> result = new TreeSet<>();
    for (ScanNodeTable scan : all(operator, ScanNodeTable.class)) {
      result.add(scan.node().variableName());
    }
    return result;
  }

  private static Set<String> keys(HashJoin join) {
    Set<String> result = new TreeSet<>();
    for (JoinCondition condition : join.conditions()) {
      result.add(condition.probeKey().render());
    }
    return result;
  }

  @Test
  void subqueriesArePlannedWithAndWithoutStatistics() {
    for (String query : PLANNED) {
      BoundStatement statement = bind(query);
      LogicalPlan plan = assertDoesNotThrow(() -> Planner.plan(statement), query);
      for (long seed = 1; seed <= 2; seed++) {
        InMemoryGraph graph =
            InMemoryGraph.random(
                PlanEquivalenceTest.catalog(), seed, PlanEquivalenceTest.planted(statement));
        LogicalPlan optimized =
            assertDoesNotThrow(
                () ->
                    Optimizer.optimize(
                            statement,
                            Optional.of(TestStatistics.of(graph)),
                            TestStatistics.SNAPSHOT)
                        .plan(),
                query);
        assertEquals(
            all(plan.root(), HashJoin.class).stream()
                .filter(join -> join.joinType() != JoinType.INNER)
                .map(HashJoin::joinType)
                .sorted()
                .toList(),
            all(optimized.root(), HashJoin.class).stream()
                .filter(join -> join.joinType() != JoinType.INNER)
                .map(HashJoin::joinType)
                .sorted()
                .toList(),
            query + "\n" + optimized.explain());
      }
    }
  }

  @Test
  void subqueryAccumulatesArePlannerOutput() {
    for (String query : List.of(PROPERTY_CORRELATED, PROPERTY_CORRELATED_COUNT)) {
      BoundRegularQuery statement = bind(query);
      LogicalPlan plan = Planner.plan(statement);
      assertEquals(1, all(plan.root(), Accumulate.class).size(), plan.explain());
      assertEquals(1, all(plan.root(), ExpressionsScan.class).size(), plan.explain());
      assertDoesNotThrow(
          () -> PlanValidator.validate(plan, statement, PlanValidator.Checkpoint.PLANNER_OUTPUT),
          query);
    }
  }

  @Test
  void subqueryPredicateInAMatch() {
    LogicalPlan plan = plan(NEGATED);
    HashJoin mark = join(plan, JoinType.MARK);
    Filter not = null;
    for (Filter filter : all(plan.root(), Filter.class)) {
      if (filter.predicate().expressionType() == ExpressionType.NOT) {
        not = filter;
      }
    }
    assertTrue(not != null, plan.explain());
    assertTrue(belowFlattens(not.child()) == mark, plan.explain());
    // The probe side binds both a and b: a by its scan, b by the extend.
    Schema probe = mark.probe().schema();
    for (BoundExpression id : List.of(mark.joinNodeIds().get(0), mark.joinNodeIds().get(1))) {
      assertTrue(probe.inScope(id), id.render() + "\n" + plan.explain());
    }
    assertEquals(
        not.predicate().children().getFirst().uniqueName(), mark.mark().uniqueName(), "the mark");
  }

  @Test
  void sharedNodesAreTheCorrelatedExpressions() {
    LogicalPlan plan = plan(NEGATED);
    HashJoin mark = join(plan, JoinType.MARK);
    assertEquals(Set.of("a._ID", "b._ID"), keys(mark));
    // Unnested: the build side is planned standalone, ID-only scan of one endpoint extended to the
    // other.
    assertTrue(all(mark.build(), ExpressionsScan.class).isEmpty(), plan.explain());
    assertFalse(belowFlattens(mark.probe()) instanceof Accumulate, plan.explain());
    List<Extend> extends_ = all(mark.build(), Extend.class);
    assertEquals(1, extends_.size(), plan.explain());
    ScanNodeTable scan = all(mark.build(), ScanNodeTable.class).getFirst();
    assertTrue(scan.properties().isEmpty(), plan.explain());
  }

  @Test
  void subqueryInAProjection() {
    LogicalPlan plan = plan(PROJECTED_COUNT);
    Projection top = assertInstanceOf(Projection.class, plan.root());
    HashJoin count = join(plan, JoinType.COUNT);
    assertTrue(containsSame(top, count), plan.explain());
    SubqueryExpression subquery = (SubqueryExpression) top.expressions().get(1);
    assertTrue(count.schema().inScope(subquery), plan.explain());
  }

  @Test
  void subqueryInsideAnAggregate() {
    LogicalPlan plan = plan(AGGREGATED);
    HashJoin count = join(plan, JoinType.COUNT);
    Aggregate sum = null;
    for (Aggregate aggregate : all(plan.root(), Aggregate.class)) {
      if (aggregate.aggregates().getFirst().overload().name().equals("SUM")) {
        sum = aggregate;
      }
    }
    assertTrue(sum != null && containsSame(sum, count), plan.explain());
    // Native plans the subquery again for the final projection, where it is out of scope, as an
    // uncorrelated cross product whose value nothing reads (upstream-defects.md). Ladybug4j reads
    // the aggregate's in-scope result instead.
    assertEquals(0, all(plan.root(), CrossProduct.class).size(), plan.explain());
  }

  @Test
  void uncorrelatedSubquery() {
    LogicalPlan plan = plan(UNCORRELATED);
    CrossProduct crossProduct = all(plan.root(), CrossProduct.class).getFirst();
    assertEquals(AccumulateType.REGULAR, crossProduct.accumulateType());
    assertEquals(Set.of("a"), scannedNodes(crossProduct.probe()), plan.explain());
    Projection exists = assertInstanceOf(Projection.class, belowFlattens(crossProduct.build()));
    assertEquals(ExpressionType.GREATER_THAN, exists.expressions().getFirst().expressionType());
    Aggregate aggregate = assertInstanceOf(Aggregate.class, belowFlattens(exists.child()));
    assertTrue(aggregate.keys().isEmpty());
    assertEquals("COUNT_STAR", aggregate.aggregates().getFirst().overload().name());
    Filter filtered = assertInstanceOf(Filter.class, belowFlattens(aggregate.child()));
    assertEquals(ExpressionType.EQUALS, filtered.predicate().expressionType());
  }

  @Test
  void nonEqualityOuterPropertyIsCorrelated() {
    LogicalPlan plan = plan(PROPERTY_CORRELATED);
    HashJoin mark = join(plan, JoinType.MARK);
    assertEquals(Set.of("a.ID", "a._ID"), keys(mark));
    Accumulate accumulate = assertInstanceOf(Accumulate.class, belowFlattens(mark.probe()));
    assertEquals(AccumulateType.REGULAR, accumulate.accumulateType());
    assertEquals(Set.of("a"), scannedNodes(accumulate));
    // The build side extends from a distinct over an expressions scan of the correlated
    // expressions to b, filtered on b.ID > a.ID.
    ExpressionsScan scan = all(mark.build(), ExpressionsScan.class).getFirst();
    assertEquals(
        Set.of("a.ID", "a._ID"),
        new TreeSet<>(scan.expressions().stream().map(BoundExpression::render).toList()));
    assertEquals(1, all(mark.build(), Distinct.class).size(), plan.explain());
    assertTrue(
        all(mark.build(), Filter.class).stream()
            .anyMatch(f -> f.predicate().expressionType() == ExpressionType.GREATER_THAN),
        plan.explain());
  }

  @Test
  void markSchema() {
    LogicalPlan plan = plan(PATTERN);
    HashJoin mark = join(plan, JoinType.MARK);
    Schema probe = mark.probe().schema();
    Schema schema = mark.schema();
    assertEquals(probe.expressionsInScope().size() + 1, schema.expressionsInScope().size());
    assertEquals(probe.groupPos(mark.joinNodeIds().getFirst()), schema.groupPos(mark.mark()));
    for (BoundExpression expression : mark.build().schema().expressionsInScope()) {
      if (!expression.uniqueName().equals(mark.joinNodeIds().getFirst().uniqueName())) {
        assertFalse(schema.inScope(expression), expression.uniqueName());
      }
    }
  }

  @Test
  void countJoinShape() {
    LogicalPlan plan = plan(PROJECTED_COUNT);
    HashJoin count = join(plan, JoinType.COUNT);
    Aggregate aggregate = assertInstanceOf(Aggregate.class, belowFlattens(count.build()));
    assertEquals(List.of("a._ID"), aggregate.keys().stream().map(BoundExpression::render).toList());
    AggregateFunctionExpression countStar = aggregate.aggregates().getFirst();
    assertEquals("COUNT_STAR", countStar.overload().name());
    Projection top = (Projection) plan.root();
    assertEquals(top.expressions().get(1).uniqueName(), countStar.uniqueName());
    Schema probe = count.probe().schema();
    assertTrue(probe.group(probe.groupPos(count.joinNodeIds().getFirst())).flat(), plan.explain());
  }

  @Test
  void countJoinOverAPropertyCorrelatedSubquery() {
    LogicalPlan plan = plan(PROPERTY_CORRELATED_COUNT);
    HashJoin count = join(plan, JoinType.COUNT);
    assertEquals(Set.of("a.ID", "a._ID"), keys(count));
    Aggregate aggregate = assertInstanceOf(Aggregate.class, belowFlattens(count.build()));
    assertEquals(
        Set.of("a.ID", "a._ID"),
        new TreeSet<>(aggregate.keys().stream().map(BoundExpression::render).toList()));
  }

  @Test
  void nestedExists() {
    LogicalPlan plan = plan(NESTED);
    List<HashJoin> marks =
        all(plan.root(), HashJoin.class).stream()
            .filter(join -> join.joinType() == JoinType.MARK)
            .toList();
    assertEquals(2, marks.size(), plan.explain());
    HashJoin outer = marks.getFirst();
    HashJoin inner = marks.get(1);
    assertTrue(containsSame(outer.build(), inner), plan.explain());
    assertEquals(Set.of("b._ID"), keys(inner));
    assertEquals(Set.of("a"), scannedNodes(inner.probe()), plan.explain());
    assertEquals(1, all(inner.probe(), Extend.class).size(), plan.explain());
  }

  private static boolean containsSame(LogicalOperator root, LogicalOperator target) {
    if (root == target) {
      return true;
    }
    for (LogicalOperator child : root.children()) {
      if (containsSame(child, target)) {
        return true;
      }
    }
    return false;
  }
}
