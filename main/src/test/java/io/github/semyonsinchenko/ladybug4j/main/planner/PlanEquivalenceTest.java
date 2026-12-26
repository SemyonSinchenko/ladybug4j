package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundProjectionBody;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundReadingClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.binder.bound.QueryGraph;
import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestSchemas;
import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryGraph.Planted;
import io.github.semyonsinchenko.ladybug4j.planner.CanonicalRetention;
import io.github.semyonsinchenko.ladybug4j.planner.EnumeratedPlans;
import io.github.semyonsinchenko.ladybug4j.planner.JoinOrderEnumerator;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RowReferenceEvaluator;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.stream.IntStream;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/** Reference plans and every enumerated alternative agree with direct evaluation (task 6). */
class PlanEquivalenceTest {

  /** Enough seeds that every benchmark query has both matching and non-matching graphs. */
  static final int SEEDS = 16;

  static Catalog catalog() {
    return TestSchemas.benchmark().catalog();
  }

  static BoundStatement bound(int query) {
    return PlannerFixtures.bind(PlannerFixtures.benchmarkQuery(query));
  }

  static NormalizedQueryPart part(BoundStatement statement) {
    return ((BoundRegularQuery) statement).singleQueries().getFirst().queryParts().getFirst();
  }

  // 6.1 Hand-checked cases.

  @Test
  void queryOneOnAHandBuiltGraph() {
    InMemoryGraph graph = new InMemoryGraph(catalog());
    InternalId glasgow = graph.node("Place", "ID", 1L, "name", "Glasgow");
    InternalId paris = graph.node("Place", "ID", 2L, "name", "Paris");
    InternalId napoleon = graph.node("Tag", "ID", 1L, "name", "Napoleon");
    InternalId other = graph.node("Tag", "ID", 2L, "name", "Other");
    InternalId ann = graph.node("Person", "ID", 1L, "firstName", "Ann", "lastName", "Lee");
    InternalId bob = graph.node("Person", "ID", 2L, "firstName", "Bob", "lastName", "Ray");
    InternalId cid = graph.node("Person", "ID", 3L, "firstName", "Cid", "lastName", "Moe");
    graph.edge("personIsLocatedIn", ann, glasgow);
    graph.edge("hasInterest", ann, napoleon);
    graph.edge("personIsLocatedIn", bob, glasgow);
    graph.edge("hasInterest", bob, other);
    graph.edge("personIsLocatedIn", cid, paris);
    graph.edge("hasInterest", cid, napoleon);
    List<List<Object>> expected = List.of(List.of(str("Ann"), str("Lee")));
    assertEquals(expected, NaiveMatcher.evaluate(bound(1), graph));
    assertEquals(expected, LogicalPlanInterpreter.execute(Planner.plan(bound(1)), graph));
  }

  @Test
  void queryElevenOnAHandBuiltGraph() {
    InMemoryGraph graph = new InMemoryGraph(catalog());
    InternalId a = graph.node("Organisation", "ID", 1L, "type", "company", "name", "A");
    InternalId b = graph.node("Organisation", "ID", 2L, "type", "university", "name", "B");
    InternalId c = graph.node("Organisation", "ID", 3L, "type", "company", "name", "C");
    InternalId p1 = graph.node("Person", "ID", 1L);
    InternalId p2 = graph.node("Person", "ID", 2L);
    InternalId p3 = graph.node("Person", "ID", 3L);
    graph.edge("workAt", p1, a);
    graph.edge("workAt", p2, a);
    graph.edge("workAt", p3, b);
    graph.edge("workAt", p1, b);
    graph.edge("workAt", p3, c);
    List<List<Object>> expected = List.of(List.of(2L, str("A")));
    assertEquals(expected, NaiveMatcher.evaluate(bound(11), graph));
    assertEquals(expected, LogicalPlanInterpreter.execute(Planner.plan(bound(11)), graph));
  }

  @Test
  void queryThirtyDetectsASelfReply() {
    for (boolean selfReply : List.of(true, false)) {
      InMemoryGraph graph = new InMemoryGraph(catalog());
      InternalId author = graph.node("Person", "ID", 1L);
      InternalId other = graph.node("Person", "ID", 2L);
      InternalId post = graph.node("Post", "ID", 1L);
      InternalId comment = graph.node("Comment", "ID", 1L);
      graph.edge("commentHasCreator", comment, author);
      graph.edge("replyOfPost", comment, post);
      graph.edge("postHasCreator", post, selfReply ? author : other);
      List<List<Object>> expected = List.of(List.of(selfReply));
      assertEquals(expected, NaiveMatcher.evaluate(bound(30), graph), "naive " + selfReply);
      assertEquals(
          expected,
          LogicalPlanInterpreter.execute(Planner.plan(bound(30)), graph),
          "plan " + selfReply);
      for (LogicalOperator alternative : alternatives(bound(30)).plans()) {
        assertEquals(
            selfReply ? 1 : 0,
            LogicalPlanInterpreter.rows(alternative, graph).size(),
            "alternative " + selfReply);
      }
    }
  }

  // 6.2 Seeded equivalence over every benchmark query.

  @TestFactory
  Stream<DynamicTest> referencePlansAndAlternativesMatchDirectEvaluation() {
    return IntStream.rangeClosed(1, 30)
        .mapToObj(
            query ->
                DynamicTest.dynamicTest(
                    "q%02d".formatted(query),
                    () -> {
                      BoundStatement statement = bound(query);
                      Map<String, List<Planted>> planted = planted(statement);
                      LogicalPlan reference = Planner.plan(statement);
                      EnumeratedPlans alternatives = alternatives(statement);
                      int matchingSeeds = 0;
                      for (long seed = 1; seed <= SEEDS; seed++) {
                        InMemoryGraph graph =
                            InMemoryGraph.random(catalog(), seed * 7919 + query, planted);
                        assertSameResult(
                            part(statement).projectionBody(),
                            NaiveMatcher.evaluate(statement, graph),
                            LogicalPlanInterpreter.execute(reference, graph),
                            "q" + query + " seed " + seed);
                        List<List<Object>> expectedBindings =
                            bindings(alternatives.graph(), naiveBindings(statement, graph));
                        matchingSeeds += expectedBindings.isEmpty() ? 0 : 1;
                        for (LogicalOperator alternative : alternatives.plans()) {
                          assertEquals(
                              sorted(expectedBindings),
                              sorted(
                                  bindings(
                                      alternatives.graph(),
                                      LogicalPlanInterpreter.rows(alternative, graph))),
                              "q" + query + " seed " + seed + " alternative");
                        }
                      }
                      assertTrue(matchingSeeds > 0, "q" + query + " never matched: vacuous test");
                    }));
  }

  @Test
  void aPlanThatDropsAFilterIsDetected() {
    BoundStatement statement = bound(20);
    Map<String, List<Planted>> planted = planted(statement);
    LogicalPlan reference = Planner.plan(statement);
    LogicalPlan broken = new LogicalPlan(dropFirstFilter(reference.root()), reference.result());
    assertNotEquals(reference.explain(), broken.explain());
    boolean detected = false;
    for (long seed = 1; seed <= 20 && !detected; seed++) {
      InMemoryGraph graph = InMemoryGraph.random(catalog(), seed, planted);
      detected =
          !NaiveMatcher.evaluate(statement, graph)
              .equals(LogicalPlanInterpreter.execute(broken, graph));
    }
    assertTrue(detected, "dropping a filter must change some result");
  }

  // Helpers.

  static EnumeratedPlans alternatives(BoundStatement statement) {
    return JoinOrderEnumerator.enumerate(statement, new CanonicalRetention()).getFirst();
  }

  private static RowReferenceEvaluator.Str str(String text) {
    return new RowReferenceEvaluator.Str(text.getBytes(StandardCharsets.UTF_8));
  }

  /**
   * Bags compare as sorted lists. Ordered results compare their order keys as sequences, and the
   * rows of each run of equal keys as bags. A skip or limit may cut a run of equal keys, so the run
   * at that boundary only needs equal keys.
   */
  static void assertSameResult(
      BoundProjectionBody body, List<List<Object>> naive, List<List<Object>> plan, String label) {
    if (body.orderByExpressions().isEmpty()) {
      assertEquals(sorted(naive), sorted(plan), label);
      return;
    }
    assertEquals(naive.size(), plan.size(), label);
    List<Integer> keyColumns = new ArrayList<>();
    for (BoundExpression key : body.orderByExpressions()) {
      keyColumns.add(body.projectionExpressions().indexOf(key));
    }
    for (int i = 0; i < naive.size(); i++) {
      assertEquals(keys(naive.get(i), keyColumns), keys(plan.get(i), keyColumns), label + " key");
    }
    int start = 0;
    while (start < naive.size()) {
      List<Object> runKey = keys(naive.get(start), keyColumns);
      int end = start + 1;
      while (end < naive.size() && keys(naive.get(end), keyColumns).equals(runKey)) {
        end++;
      }
      boolean cutBySkip = start == 0 && body.skip().isPresent();
      boolean cutByLimit = end == naive.size() && body.limit().isPresent();
      if (!cutBySkip && !cutByLimit) {
        assertEquals(
            sorted(naive.subList(start, end)),
            sorted(plan.subList(start, end)),
            label + " rows with order key " + runKey);
      }
      start = end;
    }
  }

  private static List<Object> keys(List<Object> row, List<Integer> keyColumns) {
    List<Object> result = new ArrayList<>(keyColumns.size());
    for (int column : keyColumns) {
      result.add(row.get(column));
    }
    return result;
  }

  static List<String> sorted(List<List<Object>> rows) {
    List<String> result = new ArrayList<>();
    for (List<Object> row : rows) {
      result.add(row.toString());
    }
    result.sort(null);
    return result;
  }

  static List<Map<String, Object>> naiveBindings(BoundStatement statement, InMemoryGraph graph) {
    BoundMatchClause clause = (BoundMatchClause) part(statement).readingClauses().getFirst();
    return NaiveMatcher.matches(clause, graph);
  }

  /** Every node's internal ID per row, in node order. */
  static List<List<Object>> bindings(QueryGraph graph, List<Map<String, Object>> rows) {
    List<List<Object>> result = new ArrayList<>();
    for (Map<String, Object> row : rows) {
      List<Object> ids = new ArrayList<>();
      for (NodeExpression node : graph.nodes()) {
        ids.add(row.get(node.internalId().uniqueName()));
      }
      result.add(ids);
    }
    return result;
  }

  private static LogicalOperator dropFirstFilter(LogicalOperator operator) {
    if (operator instanceof Filter filter) {
      return filter.child();
    }
    return switch (operator) {
      case LogicalOperator.Projection projection ->
          new LogicalOperator.Projection(
              projection.expressions(), dropFirstFilter(projection.child()));
      case LogicalOperator.Aggregate aggregate ->
          new LogicalOperator.Aggregate(
              aggregate.keys(),
              aggregate.aggregates(),
              dropFirstFilter(aggregate.child()),
              List.of());
      default ->
          throw new AssertionError("unexpected operator above the filter: " + operator.type());
    };
  }

  /** Constants the statement compares each property with, keyed by lower-cased property name. */
  static Map<String, List<Planted>> planted(BoundStatement statement) {
    Map<String, List<Planted>> result = new HashMap<>();
    for (BoundReadingClause reading : part(statement).readingClauses()) {
      BoundMatchClause clause = (BoundMatchClause) reading;
      clause.predicate().ifPresent(predicate -> collect(predicate, result));
    }
    return result;
  }

  private static void collect(BoundExpression expression, Map<String, List<Planted>> out) {
    List<BoundExpression> children = expression.children();
    if (children.size() == 2
        && children.get(0) instanceof PropertyExpression property
        && children.get(1) instanceof LiteralExpression literal) {
      Object value =
          switch (literal.value()) {
            case BoundValue.StringValue s ->
                new String(s.value().copyBytes(), StandardCharsets.UTF_8);
            case BoundValue.IntegerValue i -> i.value();
            case BoundValue.DateValue d -> new RowReferenceEvaluator.Date(d.days());
            default -> null;
          };
      Planted.Kind kind =
          switch (expression.expressionType()) {
            case EQUALS, NOT_EQUALS -> Planted.Kind.EQUAL;
            case FUNCTION -> Planted.Kind.CONTAIN;
            default -> Planted.Kind.NEAR;
          };
      if (value != null) {
        out.computeIfAbsent(
                property.propertyName().toLowerCase(Locale.ROOT), ignored -> new ArrayList<>())
            .add(new Planted(value, kind));
      }
    }
    for (BoundExpression child : children) {
      collect(child, out);
    }
  }
}
