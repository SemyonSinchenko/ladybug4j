package io.github.semyonsinchenko.ladybug4j.planner;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundProjectionBody;
import io.github.semyonsinchenko.ladybug4j.binder.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.binder.NormalizedSingleQuery;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.CrossProduct;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Distinct;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Limit;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.OrderBy;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/** Planning of parsed {@code WITH} queries (change 115, D4). */
class WithPlanningTest {

  private static BoundRegularQuery bind(String query) {
    return (BoundRegularQuery)
        Binder.bind(
            BinderFixtures.parse(query),
            BinderFixtures.benchmarkSnapshot(),
            FunctionRegistry.builtIn(),
            TestConstants.evaluator());
  }

  private static LogicalPlan plan(String query) {
    BoundRegularQuery statement = bind(query);
    LogicalPlan plan = Planner.plan(statement);
    assertDoesNotThrow(
        () -> PlanValidator.validate(plan, statement, PlanValidator.Checkpoint.PLANNER_OUTPUT));
    return plan;
  }

  private static LogicalOperator belowFlattens(LogicalOperator operator) {
    LogicalOperator current = operator;
    while (current instanceof Flatten flatten) {
      current = flatten.child();
    }
    return current;
  }

  /** The operators along first children (the probe side of a join), without flattens. */
  private static List<LogicalOperator> spine(LogicalOperator root) {
    List<LogicalOperator> result = new ArrayList<>();
    LogicalOperator current = belowFlattens(root);
    while (true) {
      result.add(current);
      if (current.children().isEmpty()) {
        return result;
      }
      current = belowFlattens(current.children().getFirst());
    }
  }

  private static List<String> kinds(List<LogicalOperator> operators) {
    return operators.stream().map(operator -> operator.getClass().getSimpleName()).toList();
  }

  private static <T extends LogicalOperator> List<T> collect(LogicalOperator root, Class<T> type) {
    List<T> result = new ArrayList<>();
    List<LogicalOperator> pending = new ArrayList<>(List.of(root));
    while (!pending.isEmpty()) {
      LogicalOperator operator = pending.removeLast();
      if (type.isInstance(operator)) {
        result.add(type.cast(operator));
      }
      pending.addAll(operator.children());
    }
    return result;
  }

  private static List<String> names(List<? extends BoundExpression> expressions) {
    return expressions.stream()
        .map(
            e ->
                e instanceof PropertyExpression property
                    ? property.rawVariableName() + "." + property.propertyName()
                    : e.render())
        .toList();
  }

  @Test
  void plainCarriedProjection() {
    LogicalPlan plan = plan("MATCH (a:Person) WITH a RETURN a.ID");
    List<LogicalOperator> spine = spine(plan.root());
    assertEquals(List.of("Projection", "Projection", "ScanNodeTable"), kinds(spine));
    assertEquals(List.of("a._ID", "a.ID"), names(((Projection) spine.get(1)).expressions()));
    assertTrue(plan.explain().indexOf("ACCUMULATE") < 0);
  }

  @Test
  void aggregatingWithWithPredicate() {
    String query =
        "MATCH (a:Person)-[:knows]->(b:Person) WITH a, COUNT(*) AS c WHERE c > 1 RETURN a.ID, c";
    LogicalPlan plan = plan(query);
    List<LogicalOperator> spine = spine(plan.root());
    assertEquals(
        List.of("Projection", "Filter", "Projection", "Aggregate", "Projection", "Extend"),
        kinds(spine.subList(0, 6)));
    BoundExpression predicate =
        bind(query)
            .singleQueries()
            .getFirst()
            .queryParts()
            .getFirst()
            .projectionBodyPredicate()
            .orElseThrow();
    assertEquals(predicate.uniqueName(), ((Filter) spine.get(1)).predicate().uniqueName());
    Aggregate aggregate = (Aggregate) spine.get(3);
    List<BoundExpression> grouping = new ArrayList<>(aggregate.keys());
    grouping.addAll(aggregate.payloads());
    assertEquals(List.of("a._ID", "a.ID"), names(grouping));
  }

  @Test
  void orderedAndLimitedWith() {
    LogicalPlan plan =
        plan(
            "MATCH (a:Person) WITH a ORDER BY a.ID LIMIT 3 "
                + "MATCH (a)-[:knows]->(b:Person) RETURN b.ID");
    HashJoin join = assertInstanceOf(HashJoin.class, spine(plan.root()).get(1));
    List<LogicalOperator> first = spine(join.probe());
    assertEquals(
        List.of(
            "Limit", "MultiplicityReducer", "Projection", "OrderBy", "Projection", "ScanNodeTable"),
        kinds(first));
    assertEquals(OptionalLong.of(3), ((Limit) first.get(0)).limit());
    assertEquals(List.of("a.ID"), names(((OrderBy) first.get(3)).keys()));
  }

  @Test
  void distinctWith() {
    LogicalPlan plan = plan("MATCH (a:Person)-[:knows]->(b:Person) WITH DISTINCT b RETURN b.ID");
    Distinct distinct = collect(plan.root(), Distinct.class).getFirst();
    List<BoundExpression> keys = new ArrayList<>(distinct.keys());
    keys.addAll(distinct.payloads());
    assertEquals(List.of("b._ID", "b.ID"), names(keys));
    assertInstanceOf(Projection.class, belowFlattens(distinct.child()));
  }

  @Test
  void carriedNodeRescannedById() {
    LogicalPlan plan =
        plan("MATCH (a:Person) WITH a MATCH (a)-[:knows]->(b:Person) RETURN a.ID, b.ID");
    HashJoin join = assertInstanceOf(HashJoin.class, spine(plan.root()).get(1));
    assertEquals(List.of("a._ID"), names(join.joinNodeIds()));
    // The probe side ends with the first part's projection, which carries a.ID.
    Projection carried = assertInstanceOf(Projection.class, belowFlattens(join.probe()));
    assertEquals(List.of("a._ID", "a.ID"), names(carried.expressions()));
    // The build side starts with an ID-only scan of a, extended to b.
    List<LogicalOperator> build = spine(join.build());
    ScanNodeTable scan = assertInstanceOf(ScanNodeTable.class, build.getLast());
    assertEquals("a", scan.node().variableName());
    assertTrue(scan.properties().isEmpty());
    assertInstanceOf(Extend.class, build.get(build.size() - 2));
    // a's properties are scanned once, in the first part.
    long scansOfA =
        collect(plan.root(), ScanNodeTable.class).stream()
            .filter(s -> s.node().variableName().equals("a") && !s.properties().isEmpty())
            .count();
    assertEquals(1, scansOfA);
  }

  @Test
  void aCorrelatedNodeWithAConstantEqualityIsScannedWithItsProperties() {
    LogicalPlan plan =
        plan("MATCH (a:Person) WITH a MATCH (a)-[:knows]->(b:Person) WHERE a.ID = 3 RETURN b.ID");
    HashJoin join = assertInstanceOf(HashJoin.class, spine(plan.root()).get(1));
    ScanNodeTable scan = assertInstanceOf(ScanNodeTable.class, spine(join.build()).getLast());
    assertEquals(List.of("a.ID"), names(scan.properties()));
  }

  @Test
  void reMatchingOnlyTheCarriedNode() {
    String query = "MATCH (a:Person) WITH a MATCH (a) RETURN a.ID";
    // Native planning keeps the only graph, an ID-only scan joined on a._ID ...
    HashJoin join =
        assertInstanceOf(HashJoin.class, collect(plan(query).root(), HashJoin.class).getFirst());
    assertTrue(((ScanNodeTable) belowFlattens(join.build())).properties().isEmpty());
    // ... and the optimizer removes the unnecessary join, as native EXPLAIN shows.
    LogicalOperator optimized = Optimizer.optimize(bind(query), Optional.empty(), 1L).plan().root();
    assertTrue(collect(optimized, HashJoin.class).isEmpty(), optimized.toString());
    assertTrue(collect(optimized, CrossProduct.class).isEmpty());
  }

  /** Native fails this query with an internal error; it is a cross product of the parts. */
  @Test
  void aCarriedNodeOnlyGraphBesideAnotherIsNotPlanned() {
    LogicalPlan plan =
        plan(
            "MATCH (a:Person) WITH a MATCH (a), (b:Person)-[:knows]->(c:Person) "
                + "RETURN a.ID, c.ID");
    // The (a) graph adds no scan: a is scanned only in the first part.
    assertEquals(
        1,
        collect(plan.root(), ScanNodeTable.class).stream()
            .filter(s -> s.node().variableName().equals("a"))
            .count());
    assertEquals(1, collect(plan.root(), CrossProduct.class).size());
    assertTrue(
        collect(plan.root(), HashJoin.class).stream()
            .noneMatch(j -> names(j.joinNodeIds()).contains("a._ID")));
  }

  @Test
  void outOfScopeCarriedProperty() {
    BoundRegularQuery statement = bind("MATCH (a:Person) WITH a RETURN a.ID");
    NormalizedSingleQuery single = statement.singleQueries().getFirst();
    NormalizedQueryPart first = single.queryParts().getFirst();
    PropertyExpression id =
        (PropertyExpression) first.projectionBody().projectionExpressions().get(0);
    // A first part that carries only a._ID, while the final part reads a.ID.
    NormalizedQueryPart narrowed =
        new NormalizedQueryPart(
            first.readingClauses(),
            new BoundProjectionBody(
                false,
                List.of(id),
                List.of(),
                List.of(),
                List.of(),
                List.of(),
                OptionalLong.empty(),
                OptionalLong.empty()),
            Optional.empty());
    BoundRegularQuery handBuilt =
        new BoundRegularQuery(
            List.of(
                new NormalizedSingleQuery(
                    List.of(narrowed, single.queryParts().get(1)), single.statementResult())),
            statement.statementResult(),
            statement.dependencies(),
            statement.parameterSignature(),
            statement.valueDependent());
    assertThrows(PlannerInvariantException.class, () -> Planner.plan(handBuilt));
  }
}
