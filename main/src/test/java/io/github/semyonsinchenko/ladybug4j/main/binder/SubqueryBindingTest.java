package io.github.semyonsinchenko.ladybug4j.main.binder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.SubqueryExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestSchemas;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.parser.Statement;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedSubqueryExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.SubqueryType;
import io.github.semyonsinchenko.ladybug4j.parser.query.MatchClause;
import io.github.semyonsinchenko.ladybug4j.parser.query.RegularQuery;
import io.github.semyonsinchenko.ladybug4j.parser.query.SingleQuery;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/** Binding of {@code EXISTS}/{@code COUNT} subqueries and pattern expressions. */
class SubqueryBindingTest {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();

  private static BoundStatement bindStatement(Statement parsed) {
    return Binder.bind(parsed, TestSchemas.benchmark(), REGISTRY, TestConstants.evaluator());
  }

  private static BoundRegularQuery bind(String query) {
    return (BoundRegularQuery) bindStatement(BinderFixtures.parse(query));
  }

  private static BoundMatchClause firstMatch(BoundRegularQuery query) {
    return (BoundMatchClause)
        query.singleQueries().getFirst().queryParts().getFirst().readingClauses().getFirst();
  }

  private static BoundExpression where(String query) {
    return firstMatch(bind(query)).predicate().orElseThrow();
  }

  private static BoundStatementResult.Column column(String query, int index) {
    return bind(query).statementResult().columns().get(index);
  }

  private static NodeExpression outerNode(BoundRegularQuery query, String variable) {
    return firstMatch(query).collection().graphs().stream()
        .flatMap(graph -> graph.nodes().stream())
        .filter(node -> node.variableName().equals(variable))
        .findFirst()
        .orElseThrow();
  }

  private static NodeExpression node(SubqueryExpression subquery, String variable) {
    return subquery.queryNodes().stream()
        .filter(node -> node.variableName().equals(variable))
        .findFirst()
        .orElseThrow();
  }

  @Test
  void existsSubquery() {
    String text =
        "MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE b.ID > 3 } RETURN"
            + " a.ID";
    BoundRegularQuery query = bind(text);
    SubqueryExpression exists =
        assertInstanceOf(SubqueryExpression.class, firstMatch(query).predicate().orElseThrow());
    assertEquals(SubqueryType.EXISTS, exists.subqueryType());
    assertEquals(ExpressionType.SUBQUERY, exists.expressionType());
    assertEquals(LogicalType.BOOL, exists.type());
    assertFalse(exists.nullable());
    assertEquals(outerNode(query, "a").uniqueName(), node(exists, "a").uniqueName());
    assertEquals(1, exists.queryRels().size());
    BoundExpression predicate = exists.predicate();
    assertEquals(ExpressionType.GREATER_THAN, predicate.expressionType());
    assertEquals("b.ID", predicate.children().get(0).render());
    // The projection is COUNT_STAR() > 0 under the subquery's name.
    ScalarFunctionExpression projection =
        assertInstanceOf(ScalarFunctionExpression.class, exists.projection());
    assertEquals(ExpressionType.GREATER_THAN, projection.expressionType());
    assertSame(exists.countStar(), projection.children().get(0));
    assertEquals(
        0L,
        ((io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue.IntegerValue)
                ((LiteralExpression) projection.children().get(1)).value())
            .value());
    assertEquals(exists.uniqueName(), projection.uniqueName());
    // Children follow native's visitor: every query node's internal ID, then the predicate.
    List<BoundExpression> children = exists.children();
    assertEquals(3, children.size());
    assertEquals(node(exists, "a").internalId(), children.get(0));
    assertEquals(node(exists, "b").internalId(), children.get(1));
    assertEquals(predicate, children.get(2));
  }

  @Test
  void uniqueNamesAreConsumedInNativeOrder() {
    SubqueryExpression exists =
        (SubqueryExpression)
            where("MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) } RETURN a.ID");
    int id = Integer.parseInt(exists.uniqueName().split("_")[1]);
    assertEquals("_" + id + "_EXISTS { MATCH (a)-[:knows]->(b:Person) }", exists.uniqueName());
    assertEquals("_" + (id + 1) + "_COUNT_STAR", exists.countStar().uniqueName());
    LiteralExpression zero = (LiteralExpression) exists.projection().children().get(1);
    assertEquals("_" + (id + 2) + "_0", zero.uniqueName());

    BoundStatementResult.Column count =
        column("MATCH (a:Person) RETURN COUNT { MATCH (a)-[:knows]->(b:Person) }", 0);
    SubqueryExpression subquery = (SubqueryExpression) count.expression();
    // Native renames the shared COUNT_STAR object, so the aggregate is the projection.
    assertEquals(subquery.uniqueName(), subquery.countStar().uniqueName());
    assertSame(subquery.countStar(), subquery.projection());
  }

  @Test
  void countSubquery() {
    BoundStatementResult.Column n =
        column("MATCH (a:Person) RETURN a.ID, COUNT { MATCH (a)-[:knows]->(b:Person) } AS n", 1);
    assertEquals("n", n.name());
    assertEquals(LogicalType.INT64, n.type());
    assertFalse(n.nullable());
    SubqueryExpression count = assertInstanceOf(SubqueryExpression.class, n.expression());
    assertEquals(SubqueryType.COUNT, count.subqueryType());
    AggregateFunctionExpression countStar =
        assertInstanceOf(AggregateFunctionExpression.class, count.projection());
    assertEquals("COUNT_STAR", countStar.overload().name());
    assertTrue(countStar.children().isEmpty());
  }

  @Test
  void patternExpressionBindsAsAnExistsSubquery() {
    SubqueryExpression exists =
        assertInstanceOf(
            SubqueryExpression.class,
            where("MATCH (a:Person) WHERE (a)-[:knows]->(:Person {ID: 3}) RETURN a.ID"));
    assertEquals(SubqueryType.EXISTS, exists.subqueryType());
    assertEquals(ExpressionType.EQUALS, exists.predicate().expressionType());
    assertEquals(
        "ID",
        ((BoundExpression.PropertyExpression) exists.predicate().children().get(0)).propertyName());
  }

  @Test
  void unknownVariableInsideASubquery() {
    String query =
        "MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE z.ID = 1 } RETURN"
            + " a.ID";
    BinderException failure = assertThrows(BinderException.class, () -> bind(query));
    assertEquals("Binder exception: Variable z is not in scope.", failure.getMessage());
    assertEquals("z", failure.span().textOf(query));
  }

  @Test
  void innerVariableDoesNotLeak() {
    BinderException failure =
        assertThrows(
            BinderException.class,
            () ->
                bind(
                    "MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) } RETURN"
                        + " b.ID"));
    assertEquals("Binder exception: Variable b is not in scope.", failure.getMessage());
  }

  @Test
  void nestedSubquerySeesTheEnclosingSubquery() {
    SubqueryExpression outer =
        (SubqueryExpression)
            where(
                "MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE EXISTS {"
                    + " MATCH (b)-[:knows]->(c:Person) WHERE c.ID <> a.ID } } RETURN a.ID");
    SubqueryExpression inner = assertInstanceOf(SubqueryExpression.class, outer.predicate());
    assertEquals(node(outer, "b").uniqueName(), node(inner, "b").uniqueName());
    // The inner predicate reads a of the query.
    assertEquals(
        node(outer, "a").uniqueName(),
        ((BoundExpression.PropertyExpression) inner.predicate().children().get(1))
            .variableUniqueName());
  }

  @Test
  void anInnerVariableNameIsReusableInASiblingSubquery() {
    BoundExpression predicate =
        where(
            "MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) } AND EXISTS { MATCH"
                + " (a)-[:likeComment]->(b:Comment) } RETURN a.ID");
    SubqueryExpression first = (SubqueryExpression) predicate.children().get(0);
    SubqueryExpression second = (SubqueryExpression) predicate.children().get(1);
    assertFalse(node(first, "b").uniqueName().equals(node(second, "b").uniqueName()));
    assertEquals("Comment", node(second, "b").entries().getFirst().name());
  }

  @Test
  void subqueriesAreNonNull() {
    BoundRegularQuery query =
        bind(
            "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) RETURN EXISTS { MATCH"
                + " (b)-[:knows]->(c:Person) }, COUNT { MATCH (b)-[:knows]->(c:Person) }");
    for (BoundStatementResult.Column column : query.statementResult().columns()) {
      assertFalse(column.nullable(), column.name());
      SubqueryExpression subquery = (SubqueryExpression) column.expression();
      assertTrue(node(subquery, "b").optional(), "b is nullable");
    }
    assertEquals(
        "EXISTS { MATCH (b)-[:knows]->(c:Person) }",
        query.statementResult().columns().get(0).name());
  }

  @Test
  void handBuiltSubquery() {
    String text =
        "MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(b:Person) WHERE b.ID > 3 } RETURN"
            + " a.ID";
    RegularQuery parsed = (RegularQuery) BinderFixtures.parse(text);
    SingleQuery single = parsed.singleQueries().getFirst();
    MatchClause match = (MatchClause) single.readingClauses().getFirst();
    ParsedSubqueryExpression subquery = (ParsedSubqueryExpression) match.where().orElseThrow();
    ParsedSubqueryExpression rebuilt =
        new ParsedSubqueryExpression(
            SubqueryType.EXISTS,
            List.copyOf(subquery.patternElements()),
            subquery.where(),
            subquery.rawName(),
            subquery.span());
    RegularQuery handBuilt =
        new RegularQuery(
            List.of(
                new SingleQuery(
                    single.queryParts(),
                    List.of(
                        new MatchClause(
                            match.patternElements(),
                            match.matchClauseType(),
                            Optional.of(rebuilt),
                            match.span())),
                    single.returnClause(),
                    single.span())),
            List.of(),
            parsed.parameters(),
            parsed.span());
    assertEquals(
        BoundStatementRenderer.render(bind(text)),
        BoundStatementRenderer.render(bindStatement(handBuilt)));
  }

  private static UnsupportedFeatureException unsupported(String query) {
    return assertThrows(UnsupportedFeatureException.class, () -> bind(query));
  }

  @Test
  void recursiveRelationshipOrNamedPathInsideASubquery() {
    assertEquals(
        "LBJ-binder-unsupported-patterns",
        unsupported(
                "MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows*1..2]->(b:Person) } RETURN"
                    + " a.ID")
            .diagnosticId());
    assertEquals(
        "LBJ-binder-unsupported-patterns",
        unsupported(
                "MATCH (a:Person) WHERE EXISTS { MATCH p = (a)-[:knows]->(b:Person) } RETURN a.ID")
            .diagnosticId());
  }

  @Test
  void subqueryInAnOptionalWhere() {
    UnsupportedFeatureException failure =
        unsupported(
            "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE EXISTS { MATCH"
                + " (b)-[:knows]->(c:Person) } RETURN b.ID");
    assertEquals("LBJ-binder-unsupported-expressions", failure.diagnosticId());
    assertTrue(failure.getMessage().contains("OPTIONAL MATCH WHERE"), failure.getMessage());
    // A native error inside the subquery comes first.
    BinderException native_ =
        assertThrows(
            BinderException.class,
            () ->
                bind(
                    "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows]->(b:Person) WHERE EXISTS {"
                        + " MATCH (b)-[:knows]->(c:Person) WHERE z.ID = 1 } RETURN b.ID"));
    assertEquals("Binder exception: Variable z is not in scope.", native_.getMessage());
    // The optional clause's pattern itself still binds after a plain MATCH with a subquery.
    bind(
        "MATCH (a:Person) WHERE EXISTS { MATCH (a)-[:knows]->(c:Person) } OPTIONAL MATCH"
            + " (a)-[:knows]->(b:Person) RETURN b.ID");
  }

  @Test
  void subqueryInALambdaOrQuantifierBody() {
    for (String query :
        List.of(
            "MATCH (a:Person) RETURN list_filter([1, 2], x -> EXISTS { MATCH (a)-[:knows]->(b) })",
            "MATCH (a:Person) WHERE any(x IN [1, 2] WHERE COUNT { MATCH (a)-[:knows]->(b) } > x)"
                + " RETURN a.ID")) {
      UnsupportedFeatureException failure = unsupported(query);
      assertEquals("LBJ-binder-unsupported-expressions", failure.diagnosticId(), query);
      assertTrue(failure.getMessage().contains("lambda or quantifier body"), failure.getMessage());
    }
  }

  /**
   * Native fails this query with {@code a.ID has data type INT64 but REL was expected.}: the
   * anonymous relationship finds the unaliased {@code a.ID} item under the empty name. That
   * collision is a native defect Ladybug4j does not port.
   */
  @Test
  void subqueryInAnOrderByKey() {
    UnsupportedFeatureException failure =
        unsupported(
            "MATCH (a:Person) RETURN a.ID ORDER BY COUNT { MATCH (a)-[:knows]->(b:Person) }");
    assertEquals("LBJ-binder-unsupported-expressions", failure.diagnosticId());
    assertTrue(failure.getMessage().contains("ORDER BY key"), failure.getMessage());
    // Ordering by the alias of a projected subquery reads the projected column.
    BoundRegularQuery query =
        bind(
            "MATCH (a:Person) RETURN a.ID, COUNT { MATCH (a)-[:knows]->(b:Person) } AS n ORDER"
                + " BY n");
    var body = query.singleQueries().getFirst().queryParts().getLast().projectionBody();
    assertEquals(body.projectionExpressions().get(1), body.orderByExpressions().getFirst());
    // So does the subquery's text after an aggregation projects it.
    bind(
        "MATCH (a:Person) RETURN COUNT { MATCH (a)-[:knows]->(b:Person) }, count(*) ORDER BY"
            + " COUNT { MATCH (a)-[:knows]->(b:Person) }");
  }

  /** Native {@code bindQuery}'s union checks and their texts. */
  @Test
  void unionChecksUseNativeTexts() {
    BoundRegularQuery union =
        bind("MATCH (a:Person) RETURN a.ID UNION ALL MATCH (b:Person) RETURN b.ID");
    assertEquals(2, union.singleQueries().size());
    assertTrue(union.unionAll());
    String[][] cases = {
      {
        "MATCH (a:Person) RETURN a.ID UNION MATCH (b:Person) RETURN b.ID, b.firstName",
        "Binder exception: The number of columns to union/union all must be the same."
      },
      {
        "MATCH (a:Person) RETURN a.ID UNION MATCH (b:Person) RETURN b.firstName",
        "Binder exception: b.firstName has data type STRING but INT64 was expected."
      },
      {
        "MATCH (a:Person) RETURN a.ID UNION MATCH (b:Person) RETURN b.ID UNION ALL MATCH"
            + " (c:Person) RETURN c.ID",
        "Binder exception: Union and union all can not be used together."
      },
    };
    for (String[] c : cases) {
      RuntimeException failure = assertThrows(RuntimeException.class, () -> bind(c[0]), c[0]);
      assertEquals(c[1], failure.getMessage(), c[0]);
    }
  }
}
