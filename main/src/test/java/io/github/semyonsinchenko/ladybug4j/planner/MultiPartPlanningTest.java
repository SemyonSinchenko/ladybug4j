package io.github.semyonsinchenko.ladybug4j.planner;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundProjectionBody;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedSingleQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.QueryGraph;
import io.github.semyonsinchenko.ladybug4j.binder.bound.QueryGraphCollection;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestSchemas;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.parser.model.MatchClauseType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CrossProduct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/**
 * Multi-part planning over hand-built normalized single queries: the binder still produces one
 * part, so the parts here are assembled from the graphs, predicates, and projections of bound
 * benchmark-schema statements. Expressions keep their unique names, so a node shared by two parts
 * is the same variable.
 */
class MultiPartPlanningTest {

  private static BoundRegularQuery bind(String query) {
    return (BoundRegularQuery)
        Binder.bind(
            BinderFixtures.parse(query),
            TestSchemas.benchmark(),
            FunctionRegistry.builtIn(),
            TestConstants.evaluator());
  }

  private static NormalizedQueryPart onlyPart(BoundRegularQuery query) {
    return query.singleQueries().getFirst().queryParts().getFirst();
  }

  private static BoundMatchClause onlyMatch(BoundRegularQuery query) {
    return (BoundMatchClause) onlyPart(query).readingClauses().getFirst();
  }

  private static BoundMatchClause match(List<QueryGraph> graphs, BoundExpression predicate) {
    return new BoundMatchClause(
        new QueryGraphCollection(graphs), Optional.ofNullable(predicate), MatchClauseType.MATCH);
  }

  private static BoundProjectionBody projecting(List<BoundExpression> expressions) {
    return new BoundProjectionBody(
        false,
        expressions,
        List.of(),
        List.of(),
        List.of(),
        List.of(),
        OptionalLong.empty(),
        OptionalLong.empty());
  }

  private static QueryGraph graphOf(BoundRegularQuery query, String variable) {
    for (QueryGraph graph : onlyMatch(query).collection().graphs()) {
      for (NodeExpression node : graph.nodes()) {
        if (node.variableName().equals(variable)) {
          return graph;
        }
      }
    }
    throw new AssertionError("no graph binds " + variable);
  }

  private static NodeExpression node(QueryGraph graph, String variable) {
    for (NodeExpression node : graph.nodes()) {
      if (node.variableName().equals(variable)) {
        return node;
      }
    }
    throw new AssertionError("graph does not bind " + variable);
  }

  /** The bound statement of {@code parts}, closed by {@code last}'s statement result. */
  private static BoundRegularQuery statement(BoundRegularQuery last, NormalizedQueryPart... parts) {
    NormalizedSingleQuery single =
        new NormalizedSingleQuery(
            List.of(parts), last.singleQueries().getFirst().statementResult());
    return new BoundRegularQuery(
        List.of(single),
        last.statementResult(),
        last.dependencies(),
        last.parameterSignature(),
        last.valueDependent());
  }

  private static <T extends LogicalOperator> List<T> collect(LogicalOperator root, Class<T> type) {
    List<T> found = new ArrayList<>();
    collect(root, type, found);
    return found;
  }

  private static <T extends LogicalOperator> void collect(
      LogicalOperator operator, Class<T> type, List<T> found) {
    if (type.isInstance(operator)) {
      found.add(type.cast(operator));
    }
    for (LogicalOperator child : operator.children()) {
      collect(child, type, found);
    }
  }

  /** The nearest operator below {@code operator} that is not a flatten. */
  private static LogicalOperator belowFlattens(LogicalOperator operator) {
    LogicalOperator current = operator;
    while (current instanceof Flatten flatten) {
      current = flatten.child();
    }
    return current;
  }

  private static boolean scans(LogicalOperator root, NodeExpression node) {
    for (ScanNodeTable scan : collect(root, ScanNodeTable.class)) {
      if (scan.node().uniqueName().equals(node.uniqueName())) {
        return true;
      }
    }
    return false;
  }

  private static LogicalPlan planAndValidate(BoundRegularQuery statement) {
    LogicalPlan plan = Planner.plan(statement);
    assertDoesNotThrow(
        () -> PlanValidator.validate(plan, statement, PlanValidator.Checkpoint.PLANNER_OUTPUT));
    return plan;
  }

  @Test
  void twoPartsThreadThePreviousPlanThroughACrossProduct() {
    BoundRegularQuery both = bind("MATCH (a:Person), (b:Person) RETURN b.ID");
    QueryGraph aGraph = graphOf(both, "a");
    QueryGraph bGraph = graphOf(both, "b");
    NodeExpression a = node(aGraph, "a");
    NormalizedQueryPart first =
        new NormalizedQueryPart(
            List.of(match(List.of(aGraph), null)),
            projecting(List.of(a.internalId())),
            Optional.empty());
    NormalizedQueryPart second =
        new NormalizedQueryPart(
            List.of(match(List.of(bGraph), null)),
            onlyPart(both).projectionBody(),
            Optional.empty());
    LogicalPlan plan = planAndValidate(statement(both, first, second));
    List<CrossProduct> joins = collect(plan.root(), CrossProduct.class);
    assertEquals(1, joins.size(), plan.toString());
    CrossProduct join = joins.getFirst();
    Projection firstProjection = (Projection) belowFlattens(join.probe());
    assertEquals(List.of(a.internalId()), firstProjection.expressions());
    assertTrue(scans(join.build(), node(bGraph, "b")), "the second graph is the build side");
    assertFalse(scans(join.build(), a), "the second graph is planned on its own");
    assertTrue(collect(plan.root(), HashJoin.class).isEmpty());
  }

  @Test
  void aPassThroughProjectionBodyPredicateIsPlannedWithItsMatch() {
    BoundRegularQuery both = bind("MATCH (a:Person), (b:Person) WHERE a.ID > 5 RETURN b.ID");
    QueryGraph aGraph = graphOf(both, "a");
    BoundExpression predicate = onlyMatch(both).predicate().orElseThrow();
    BoundExpression aId = predicate.children().getFirst();
    NodeExpression a = node(aGraph, "a");
    NormalizedQueryPart first =
        new NormalizedQueryPart(
            List.of(match(List.of(aGraph), null)),
            projecting(List.of(a.internalId(), aId)),
            Optional.of(predicate));
    NormalizedQueryPart second =
        new NormalizedQueryPart(
            List.of(match(List.of(graphOf(both, "b")), null)),
            onlyPart(both).projectionBody(),
            Optional.empty());
    LogicalPlan plan = planAndValidate(statement(both, first, second));
    CrossProduct join = collect(plan.root(), CrossProduct.class).getFirst();
    Projection projection = (Projection) belowFlattens(join.probe());
    // No later part reads a.ID, so the WITH carries only a's internal ID.
    assertEquals(List.of(a.internalId()), projection.expressions());
    Filter filter = (Filter) belowFlattens(projection.child());
    assertEquals(predicate, filter.predicate());
  }

  @Test
  void aCorrelatedNodeJoinsOnItsInternalId() {
    BoundRegularQuery path = bind("MATCH (a:Person)-[:knows]->(c:Person) RETURN c.ID");
    QueryGraph pathGraph = onlyMatch(path).collection().graphs().getFirst();
    NodeExpression a = node(pathGraph, "a");
    QueryGraph aOnly = new QueryGraph(List.of(a), List.of());
    NormalizedQueryPart first =
        new NormalizedQueryPart(
            List.of(match(List.of(aOnly), null)),
            projecting(List.of(a.internalId())),
            Optional.empty());
    NormalizedQueryPart second =
        new NormalizedQueryPart(
            List.of(match(List.of(pathGraph), null)),
            onlyPart(path).projectionBody(),
            Optional.empty());
    LogicalPlan plan = planAndValidate(statement(path, first, second));
    assertTrue(collect(plan.root(), CrossProduct.class).isEmpty(), plan.toString());
    HashJoin join =
        collect(plan.root(), HashJoin.class).stream()
            .filter(j -> belowFlattens(j.probe()) instanceof Projection)
            .findFirst()
            .orElseThrow(() -> new AssertionError("no join over the first part: " + plan));
    assertEquals(List.of(a.internalId()), join.joinNodeIds());
    assertEquals(JoinType.INNER, join.joinType());
    assertTrue(scans(join.build(), node(pathGraph, "c")), "the new graph is the build side");
  }

  @Test
  void aPredicateOverThePreviousPlanIsPulledUpAboveTheJoin() {
    BoundRegularQuery both = bind("MATCH (a:Person), (b:Person) WHERE a.ID < b.ID RETURN b.ID");
    QueryGraph aGraph = graphOf(both, "a");
    BoundExpression predicate = onlyMatch(both).predicate().orElseThrow();
    BoundExpression aId = predicate.children().getFirst();
    NodeExpression a = node(aGraph, "a");
    NormalizedQueryPart first =
        new NormalizedQueryPart(
            List.of(match(List.of(aGraph), null)),
            projecting(List.of(a.internalId(), aId)),
            Optional.empty());
    NormalizedQueryPart second =
        new NormalizedQueryPart(
            List.of(match(List.of(graphOf(both, "b")), predicate)),
            onlyPart(both).projectionBody(),
            Optional.empty());
    LogicalPlan plan = planAndValidate(statement(both, first, second));
    CrossProduct join = collect(plan.root(), CrossProduct.class).getFirst();
    List<Filter> filters = collect(plan.root(), Filter.class);
    assertEquals(1, filters.size(), plan.toString());
    assertEquals(predicate, filters.getFirst().predicate());
    assertSame(join, belowFlattens(filters.getFirst().child()), "filtered above the join");
    assertTrue(collect(join.build(), Filter.class).isEmpty(), "not inside the new graph's plan");
  }

  @Test
  void planningInANewContextRestoresTheEnclosingContext() {
    BoundRegularQuery both = bind("MATCH (a:Person), (b:Person) RETURN b.ID");
    QueryGraph aGraph = graphOf(both, "a");
    NormalizedQueryPart first =
        new NormalizedQueryPart(
            List.of(match(List.of(aGraph), null)),
            projecting(List.of(node(aGraph, "a").internalId())),
            Optional.empty());
    NormalizedQueryPart second =
        new NormalizedQueryPart(
            List.of(match(List.of(graphOf(both, "b")), null)),
            onlyPart(both).projectionBody(),
            Optional.empty());
    BoundRegularQuery statement = statement(both, first, second);
    NormalizedSingleQuery single = statement.singleQueries().getFirst();
    Planner planner = new Planner(Planner.referenceGraphPlans(statement));
    planner.beginSingleQuery(single);
    LogicalOperator previous = planner.planQueryPart(first, null);
    PlanningContext enclosing = planner.context();
    List<PlanningContext.SubgraphPlan> before = enclosing.subgraphPlans();
    assertEquals(1, before.size(), "the first part's graph plan is recorded");
    planner.planQueryPart(second, previous);
    assertSame(enclosing, planner.context(), "the enclosing context is reinstalled");
    assertEquals(before, planner.context().subgraphPlans(), "and holds exactly its plans");

    PlanningContext saved = planner.enterNewContext();
    assertTrue(planner.context().subgraphPlans().isEmpty(), "a new context starts empty");
    planner.exitContext(saved);
    assertSame(enclosing, planner.context());
  }
}
