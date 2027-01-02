package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.planner.CorrelatedScans;
import io.github.semyonsinchenko.ladybug4j.planner.Factorization;
import io.github.semyonsinchenko.ladybug4j.planner.FlattenRules;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator;
import io.github.semyonsinchenko.ladybug4j.planner.PlannerInvariantException;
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
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Native {@code planOptionalMatch} shapes from parsed queries. */
class OptionalMatchPlanningTest {

  /** Every query of this class that plans. */
  private static final List<String> PLANNED =
      List.of(
          "OPTIONAL MATCH (a:Person) WHERE a.ID < 0 RETURN COUNT(*)",
          "OPTIONAL MATCH (a:Person) RETURN a.ID",
          "MATCH (a:Person) OPTIONAL MATCH (b:Organisation) WHERE b.ID = 1 RETURN a.ID, b.ID",
          "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) OPTIONAL MATCH"
              + " (b)-[:knows]->(c:Person) RETURN COUNT(*)",
          "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN a.ID, b.ID",
          "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN b.ID",
          "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE b.ID > 3 RETURN a.ID,"
              + " b.ID",
          "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE a.ID = 933 RETURN"
              + " b.ID",
          "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE b.birthday >"
              + " a.birthday RETURN b.ID",
          "MATCH (a:Person) OPTIONAL MATCH (b:Person) WHERE b.ID > a.ID RETURN b.ID",
          "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) MATCH"
              + " (b)-[:knows]->(c:Person) RETURN c.ID");

  private static List<LogicalOperator> all(LogicalPlan plan, Class<?> type) {
    List<LogicalOperator> result = new ArrayList<>();
    for (LogicalOperator operator : plan.operators()) {
      if (type.isInstance(operator)) {
        result.add(operator);
      }
    }
    return result;
  }

  private static List<HashJoin> leftJoins(LogicalPlan plan) {
    List<HashJoin> result = new ArrayList<>();
    for (LogicalOperator operator : all(plan, HashJoin.class)) {
      if (((HashJoin) operator).joinType() == JoinType.LEFT) {
        result.add((HashJoin) operator);
      }
    }
    return result;
  }

  private static LogicalOperator belowFlattens(LogicalOperator operator) {
    LogicalOperator current = operator;
    while (current instanceof Flatten flatten) {
      current = flatten.child();
    }
    return current;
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

  private static boolean extendsTo(LogicalOperator root, String variable) {
    if (root instanceof Extend extend && extend.nbrNode().variableName().equals(variable)) {
      return true;
    }
    for (LogicalOperator child : root.children()) {
      if (extendsTo(child, variable)) {
        return true;
      }
    }
    return false;
  }

  private static List<String> names(List<? extends BoundExpression> expressions) {
    return expressions.stream().map(BoundExpression::uniqueName).toList();
  }

  private static boolean contains(LogicalOperator root, Class<?> type) {
    if (type.isInstance(root)) {
      return true;
    }
    for (LogicalOperator child : root.children()) {
      if (contains(child, type)) {
        return true;
      }
    }
    return false;
  }

  @Test
  void optionalMatchAsTheFirstClause() {
    LogicalPlan plan =
        PlannerFixtures.plan("OPTIONAL MATCH (a:Person) WHERE a.ID < 0 RETURN COUNT(*)");
    List<LogicalOperator> accumulates = all(plan, Accumulate.class);
    assertEquals(1, accumulates.size());
    Accumulate accumulate = (Accumulate) accumulates.getFirst();
    assertEquals(AccumulateType.OPTIONAL_, accumulate.accumulateType());
    Filter filter = assertInstanceOf(Filter.class, accumulate.child());
    assertEquals("a", ((ScanNodeTable) filter.child()).node().variableName());
    List<LogicalOperator> aggregates = all(plan, Aggregate.class);
    assertEquals(1, aggregates.size());
    // The aggregate reads the accumulate through native's empty projection of COUNT(*).
    LogicalOperator.Projection projection =
        assertInstanceOf(
            LogicalOperator.Projection.class,
            belowFlattens(((Aggregate) aggregates.getFirst()).child()),
            plan.explain());
    assertTrue(projection.expressions().isEmpty(), plan.explain());
    assertSame(accumulate, belowFlattens(projection.child()), plan.explain());
    assertTrue(all(plan, HashJoin.class).isEmpty());
  }

  /** Planner scenario "Optional accumulate expressions are nullable". */
  @Test
  void optionalAccumulateExpressionsAreNullable() {
    LogicalPlan plan = PlannerFixtures.plan("OPTIONAL MATCH (a:Person) RETURN a.ID");
    Accumulate accumulate = (Accumulate) all(plan, Accumulate.class).getFirst();
    assertEquals(AccumulateType.OPTIONAL_, accumulate.accumulateType());
    List<BoundExpression> expressions = accumulate.schema().expressionsInScope();
    assertFalse(expressions.isEmpty());
    for (BoundExpression expression : expressions) {
      assertTrue(expression.nullable(), expression.uniqueName());
    }
  }

  /**
   * Every build expression a left join adds to its probe's scope, other than a join key, is
   * nullable (planner requirement "Left hash join schema").
   */
  @Test
  void leftJoinBuildPayloadsAreNullable() {
    for (String query : PLANNED) {
      LogicalPlan plan = PlannerFixtures.plan(query);
      for (HashJoin left : leftJoins(plan)) {
        Set<String> notPayload = new HashSet<>();
        for (BoundExpression expression : left.probe().schema().expressionsInScope()) {
          notPayload.add(expression.uniqueName());
        }
        for (JoinCondition condition : left.conditions()) {
          notPayload.add(condition.probeKey().uniqueName());
          notPayload.add(condition.buildKey().uniqueName());
        }
        for (BoundExpression expression : left.schema().expressionsInScope()) {
          if (!notPayload.contains(expression.uniqueName())) {
            assertTrue(
                expression.nullable(),
                query + ": " + expression.uniqueName() + "\n" + plan.explain());
          }
        }
      }
    }
  }

  @Test
  void uncorrelatedOptionalLeg() {
    LogicalPlan plan =
        PlannerFixtures.plan(
            "MATCH (a:Person) OPTIONAL MATCH (b:Organisation) WHERE b.ID = 1 RETURN a.ID, b.ID");
    CrossProduct crossProduct = (CrossProduct) all(plan, CrossProduct.class).getFirst();
    assertEquals(AccumulateType.OPTIONAL_, crossProduct.accumulateType());
    assertEquals("a", ((ScanNodeTable) belowFlattens(crossProduct.probe())).node().variableName());
    Filter filter = (Filter) crossProduct.build();
    assertEquals("b", ((ScanNodeTable) filter.child()).node().variableName());
  }

  @Test
  void optionalClausesPlanInOrder() {
    LogicalPlan plan =
        PlannerFixtures.plan(
            "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) OPTIONAL MATCH"
                + " (b)-[:knows]->(c:Person) RETURN COUNT(*)");
    List<HashJoin> lefts = leftJoins(plan);
    assertEquals(2, lefts.size());
    HashJoin outer = lefts.getFirst();
    assertEquals(List.of("_2_b._ID"), names(outer.joinNodeIds()));
    HashJoin first = lefts.get(1);
    assertEquals(List.of("_0_a._ID"), names(first.joinNodeIds()));
    assertTrue(containsSame(outer.probe(), first), "the first leg's left join is in the probe");
    assertFalse(containsSame(outer.build(), first));
  }

  @Test
  void commonShapeIsCorrelated() {
    LogicalPlan plan =
        PlannerFixtures.plan(
            "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN a.ID, b.ID");
    HashJoin left = leftJoins(plan).getFirst();
    Accumulate accumulate = (Accumulate) belowFlattens(left.probe());
    assertEquals(AccumulateType.REGULAR, accumulate.accumulateType());
    assertEquals(List.of("_0_a._ID"), names(left.joinNodeIds()));
    assertTrue(left.valueConditions().isEmpty());
    ExpressionsScan scan = (ExpressionsScan) all(plan, ExpressionsScan.class).getFirst();
    assertEquals(List.of("_0_a._ID"), names(scan.expressions()));
    assertEquals(accumulate, CorrelatedScans.link(plan.root()).get(scan));
  }

  @Test
  void expressionsScanBuildSide() {
    LogicalPlan plan =
        PlannerFixtures.plan(
            "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN a.ID, b.ID");
    HashJoin left = leftJoins(plan).getFirst();
    // Native starts the leg at a distinct over the expressions scan and joins the relationship
    // scan from an ID-only scan of a, since nothing extends from the expressions scan.
    List<LogicalOperator> distincts = all(plan, Distinct.class);
    assertEquals(1, distincts.size());
    Distinct distinct = (Distinct) distincts.getFirst();
    assertEquals(List.of("_0_a._ID"), names(distinct.keys()));
    assertInstanceOf(ExpressionsScan.class, belowFlattens(distinct.child()));
    assertTrue(contains(left.build(), Distinct.class));
    assertFalse(contains(left.probe(), ExpressionsScan.class));
  }

  @Test
  void whereStaysInTheLeg() {
    LogicalPlan plan =
        PlannerFixtures.plan(
            "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE b.ID > 3 RETURN a.ID,"
                + " b.ID");
    HashJoin left = leftJoins(plan).getFirst();
    List<LogicalOperator> filters = all(plan, Filter.class);
    assertEquals(1, filters.size());
    assertTrue(((Filter) filters.getFirst()).predicate().render().contains("b.ID"));
    assertTrue(containsSame(left.build(), filters.getFirst()), plan.explain());
  }

  @Test
  void constantFilteredCorrelatedNodeUnnests() {
    LogicalPlan plan =
        PlannerFixtures.plan(
            "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE a.ID = 933 RETURN"
                + " b.ID");
    HashJoin left = leftJoins(plan).getFirst();
    assertInstanceOf(ScanNodeTable.class, belowFlattens(left.probe()));
    assertTrue(all(plan, ExpressionsScan.class).isEmpty());
    assertTrue(all(plan, Accumulate.class).isEmpty());
  }

  @Test
  void unnestedLeftJoin() {
    LogicalPlan plan =
        PlannerFixtures.plan(
            "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE a.ID = 933 RETURN"
                + " b.ID");
    HashJoin left = leftJoins(plan).getFirst();
    assertEquals(List.of("_0_a._ID"), names(left.joinNodeIds()));
    // The correlated a carries a constant predicate, so it is scanned with its properties and
    // filtered in the leg; no filter above the join reads the leg.
    assertEquals("a", ((ScanNodeTable) belowFlattens(left.probe())).node().variableName());
    assertTrue(extendsTo(left.build(), "b"), plan.explain());
    List<LogicalOperator> filters = all(plan, Filter.class);
    assertEquals(1, filters.size());
    Filter filter = (Filter) filters.getFirst();
    assertTrue(containsSame(left.build(), filter), plan.explain());
    assertEquals("a", ((ScanNodeTable) belowFlattens(filter.child())).node().variableName());
  }

  /**
   * Planner scenario "Shared node": the correlated expressions, read off the expressions scan and
   * the accumulate the planner builds from them, are {@code a._ID}.
   */
  @Test
  void sharedNode() {
    LogicalPlan plan =
        PlannerFixtures.plan(
            "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN b.ID");
    List<LogicalOperator> scans = all(plan, ExpressionsScan.class);
    assertEquals(1, scans.size());
    assertEquals(List.of("_0_a._ID"), names(((ExpressionsScan) scans.getFirst()).expressions()));
    HashJoin left = leftJoins(plan).getFirst();
    assertEquals(List.of("_0_a._ID"), names(left.joinNodeIds()));
    assertTrue(left.valueConditions().isEmpty());
  }

  /**
   * A constant an earlier {@code WITH} projected, here a parameter, is no correlated expression:
   * the leg's expressions scan and left join carry only the shared node, and the filter on the
   * constant stays in the leg.
   */
  @Test
  void aProjectedConstantIsNoCorrelatedExpression() {
    LogicalPlan plan =
        PlannerFixtures.plan(
            "WITH $k AS k MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE b.ID > k"
                + " RETURN a.ID, b.ID",
            ParameterValues.of(
                Map.of("k", new BoundValue.IntegerValue(Types.LogicalTypeId.INT64, 3))));
    List<LogicalOperator> scans = all(plan, ExpressionsScan.class);
    assertEquals(1, scans.size());
    assertEquals(List.of("_0_a._ID"), names(((ExpressionsScan) scans.getFirst()).expressions()));
    HashJoin left = leftJoins(plan).getFirst();
    assertEquals(List.of("_0_a._ID"), names(left.joinNodeIds()));
    assertTrue(left.valueConditions().isEmpty(), plan.explain());
    List<LogicalOperator> filters = all(plan, Filter.class);
    assertEquals(1, filters.size());
    assertTrue(containsSame(left.build(), filters.getFirst()), plan.explain());
  }

  /**
   * Planner scenario "Outer property in the WHERE". The scenario's own query, {@code b.ID = a.ID},
   * is a primary-key lookup leg and fails ({@link #primaryKeyLookupLeg}); a non-equality on the
   * same properties has the same correlated expressions and plans as a correlated leg. Its
   * correlated expressions are {@code a.ID}: the expressions scan reads only that property, the leg
   * shares no node, and the left join is keyed on {@code a.ID} with itself.
   */
  @Test
  void outerPropertyInTheWhere() {
    LogicalPlan plan =
        PlannerFixtures.plan(
            "MATCH (a:Person) OPTIONAL MATCH (b:Person) WHERE b.ID > a.ID RETURN b.ID");
    List<LogicalOperator> scans = all(plan, ExpressionsScan.class);
    assertEquals(1, scans.size());
    ExpressionsScan scan = (ExpressionsScan) scans.getFirst();
    assertEquals(List.of("_0_a.ID"), names(scan.expressions()));
    HashJoin left = leftJoins(plan).getFirst();
    assertTrue(left.joinNodeIds().isEmpty(), "the leg shares no node");
    List<String> conditions = new ArrayList<>();
    for (JoinCondition condition : left.conditions()) {
      conditions.add(condition.probeKey().uniqueName() + "=" + condition.buildKey().uniqueName());
    }
    assertEquals(List.of("_0_a.ID=_0_a.ID"), conditions);
    Accumulate accumulate = assertInstanceOf(Accumulate.class, belowFlattens(left.probe()));
    assertEquals(AccumulateType.REGULAR, accumulate.accumulateType());
    assertSame(accumulate, CorrelatedScans.link(plan.root()).get(scan));
    // Native: a distinct and the filter sit in the leg.
    assertTrue(contains(left.build(), Distinct.class), plan.explain());
    List<LogicalOperator> filters = all(plan, Filter.class);
    assertEquals(1, filters.size());
    assertTrue(containsSame(left.build(), filters.getFirst()), plan.explain());
  }

  @Test
  void nonEqualityCorrelationKeysOnAProperty() {
    LogicalPlan plan =
        PlannerFixtures.plan(
            "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE b.birthday >"
                + " a.birthday RETURN b.ID");
    HashJoin left = leftJoins(plan).getFirst();
    List<String> conditions = new ArrayList<>();
    for (JoinCondition condition : left.conditions()) {
      conditions.add(condition.probeKey().uniqueName() + "=" + condition.buildKey().uniqueName());
    }
    assertEquals(List.of("_0_a.birthday=_0_a.birthday", "_0_a._ID=_0_a._ID"), conditions);
    assertInstanceOf(Accumulate.class, belowFlattens(left.probe()));
  }

  @Test
  void primaryKeyLookupLeg() {
    UnsupportedFeatureException failure =
        assertThrows(
            UnsupportedFeatureException.class,
            () ->
                PlannerFixtures.plan(
                    "MATCH (a:Person) OPTIONAL MATCH (b:Person) WHERE b.ID = a.ID RETURN b.ID"));
    assertEquals("LBJ-planner-unsupported-plans", failure.diagnosticId());
    assertTrue(failure.getMessage().contains("optional match primary-key lookup"));
  }

  @Test
  void matchAfterAnOptionalMatch() {
    LogicalPlan plan =
        PlannerFixtures.plan(
            "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) MATCH"
                + " (b)-[:knows]->(c:Person) RETURN c.ID");
    HashJoin root = (HashJoin) all(plan, HashJoin.class).getFirst();
    assertEquals(JoinType.INNER, root.joinType());
    assertEquals(List.of("_2_b._ID"), names(root.joinNodeIds()));
    assertTrue(contains(root.probe(), HashJoin.class));
    assertEquals(JoinType.LEFT, leftJoins(plan).getFirst().joinType());
  }

  @Test
  void optionalMatchAccumulatesArePlannerOutput() {
    for (String query :
        List.of(
            "OPTIONAL MATCH (a:Person) RETURN a.ID",
            "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN a.ID, b.ID")) {
      LogicalPlan plan = PlannerFixtures.plan(query);
      PlanValidator.validate(
          plan, PlannerFixtures.bind(query), PlanValidator.Checkpoint.PLANNER_OUTPUT);
    }
    // The first-clause plan with its OPTIONAL_ accumulate turned REGULAR: a REGULAR accumulate
    // that is not a correlated left join's probe child is rewrite shape. The factorized
    // checkpoint accepts the same plan, so only the planner-output rule rejects it.
    String query = "OPTIONAL MATCH (a:Person) RETURN a.ID";
    LogicalPlan optional = PlannerFixtures.plan(query);
    LogicalPlan regular =
        new LogicalPlan(
            PlanRewrites.transformUp(
                optional.root(),
                operator ->
                    operator instanceof Accumulate accumulate
                        ? new Accumulate(AccumulateType.REGULAR, accumulate.child())
                        : operator),
            optional.result());
    Accumulate rewritten = (Accumulate) all(regular, Accumulate.class).getFirst();
    assertEquals(AccumulateType.REGULAR, rewritten.accumulateType());
    assertDoesNotThrow(
        () ->
            PlanValidator.validate(
                regular, PlannerFixtures.bind(query), PlanValidator.Checkpoint.FACTORIZED));
    PlannerInvariantException failure =
        assertThrows(
            PlannerInvariantException.class,
            () ->
                PlanValidator.validate(
                    regular, PlannerFixtures.bind(query), PlanValidator.Checkpoint.PLANNER_OUTPUT));
    assertTrue(
        failure.getMessage().contains("ACCUMULATE: rewrite-only shape in planner output"),
        failure.getMessage());
  }

  /**
   * Planner scenario "Seeded-chain accumulate is planner output", its rejected half: a REGULAR
   * accumulate under an inner join whose build side has no expressions scan is rewrite shape.
   */
  @Test
  void anInnerJoinsAccumulateWithoutAnExpressionsScanIsRewriteShape() {
    String query = "MATCH (a:Person) WITH a MATCH (a)-[:knows]->(b:Person) RETURN b.ID";
    LogicalPlan plain = PlannerFixtures.plan(query);
    LogicalPlan accumulated =
        new LogicalPlan(
            PlanRewrites.transformUp(
                plain.root(),
                operator ->
                    operator instanceof HashJoin join && join.joinType() == JoinType.INNER
                        ? FlattenRules.flattenChildren(
                            join.withChildren(
                                List.of(
                                    new Accumulate(AccumulateType.REGULAR, join.probe()),
                                    join.build())))
                        : operator),
            plain.result());
    assertFalse(all(accumulated, Accumulate.class).isEmpty());
    PlannerInvariantException failure =
        assertThrows(
            PlannerInvariantException.class,
            () ->
                PlanValidator.validate(
                    accumulated,
                    PlannerFixtures.bind(query),
                    PlanValidator.Checkpoint.PLANNER_OUTPUT));
    assertTrue(
        failure.getMessage().contains("ACCUMULATE: rewrite-only shape in planner output"),
        failure.getMessage());
  }

  /**
   * Planner scenario "Correlated accumulate keeps its flattens": the second leg of a chain is
   * correlated on {@code b}, which the first leg's left join leaves unflat. The leg's outer
   * accumulate carries {@code b}'s internal ID as a flat expression, so the planner flattens its
   * group below the accumulate, and stripping and reconstructing the plan flattens it again, as
   * native {@code FactorizationRewriter::visitAccumulate} does.
   */
  @Test
  void aCorrelatedLegsAccumulateKeepsItsFlattensThroughStripAndReconstruct() {
    LogicalPlan plan =
        PlannerFixtures.plan(
            "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) "
                + "OPTIONAL MATCH (b)-[:knows]->(c:Person) RETURN a.ID, b.ID, c.ID");
    Accumulate correlated = null;
    for (LogicalOperator operator : all(plan, Accumulate.class)) {
      if (!((Accumulate) operator).flatExpressions().isEmpty()) {
        correlated = (Accumulate) operator;
      }
    }
    assertTrue(correlated != null, plan.explain());
    for (BoundExpression expression : correlated.flatExpressions()) {
      LogicalOperator child = correlated.child();
      assertTrue(
          child.schema().group(child.schema().groupPos(expression)).flat(),
          expression.render() + " is flat below the accumulate\n" + plan.explain());
    }
    LogicalOperator roundTrip = Factorization.reconstruct(Factorization.strip(plan.root()));
    assertEquals(plan.root(), roundTrip, plan.explain());
  }
}
