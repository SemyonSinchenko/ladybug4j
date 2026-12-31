package io.github.semyonsinchenko.ladybug4j.main.binder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundProjectionBody;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestSchemas;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Binding of {@code WITH} parts and star projections over the benchmark catalog. */
class WithBindingTest {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();

  private static BoundRegularQuery bind(String query) {
    return (BoundRegularQuery)
        Binder.bind(
            BinderFixtures.parse(query),
            TestSchemas.benchmark(),
            REGISTRY,
            TestConstants.evaluator());
  }

  private static List<NormalizedQueryPart> parts(String query) {
    return bind(query).singleQueries().getFirst().queryParts();
  }

  private static BinderException failure(String query) {
    return assertThrows(BinderException.class, () -> bind(query), query);
  }

  private static void fails(String query, String message, String spanText) {
    BinderException failure = failure(query);
    assertEquals(message, failure.getMessage(), query);
    assertEquals(spanText, failure.span().textOf(query), query);
  }

  private static List<String> columns(String query) {
    return bind(query).statementResult().columns().stream()
        .map(column -> column.name() + ":" + column.type())
        .toList();
  }

  private static List<String> uniqueNames(List<BoundExpression> expressions) {
    return expressions.stream().map(BoundExpression::uniqueName).toList();
  }

  @Test
  void boundParts() {
    List<NormalizedQueryPart> parts =
        parts(
            "MATCH (a:Person) WITH a, a.firstName AS name WHERE name = 'Jan' "
                + "MATCH (a)-[:knows]->(b:Person) RETURN b.ID");
    assertEquals(2, parts.size());
    NormalizedQueryPart first = parts.get(0);
    assertEquals(1, first.readingClauses().size());
    // Like native, the node expands to its ID and read properties next to the aliased item.
    assertEquals(
        List.of("a._ID", "a.firstName", "a.firstName as name"),
        first.projectionBody().projectionExpressions().stream()
            .map(
                e -> {
                  PropertyExpression property = (PropertyExpression) e;
                  return property.rawVariableName()
                      + "."
                      + property.propertyName()
                      + (property.alias() == null ? "" : " as " + property.alias());
                })
            .toList());
    BoundExpression predicate = first.projectionBodyPredicate().orElseThrow();
    assertEquals(LogicalTypeId.BOOL, predicate.type().id());
    assertEquals(1, parts.get(1).readingClauses().size());
    assertTrue(parts.get(1).projectionBodyPredicate().isEmpty());
    assertEquals(1, parts.get(1).projectionBody().projectionExpressions().size());
  }

  @Test
  void matchesMergeOnlyInsideAPart() {
    List<NormalizedQueryPart> parts =
        parts(
            "MATCH (a:Person) MATCH (a)-[:knows]->(b:Person) WITH a "
                + "MATCH (a)-[:studyAt]->(o:Organisation) RETURN o.name");
    BoundMatchClause first = (BoundMatchClause) parts.get(0).readingClauses().getFirst();
    assertEquals(1, parts.get(0).readingClauses().size());
    assertEquals(2, first.collection().graphs().getFirst().nodes().size());
    BoundMatchClause second = (BoundMatchClause) parts.get(1).readingClauses().getFirst();
    assertEquals(1, parts.get(1).readingClauses().size());
    assertEquals(
        List.of("a", "o"),
        second.collection().graphs().getFirst().nodes().stream()
            .map(NodeExpression::variableName)
            .toList());
  }

  @Test
  void variableDroppedByWith() {
    fails(
        "MATCH (a:Person)-[:knows]->(b:Person) WITH a RETURN b.ID",
        "Binder exception: Variable b is not in scope.",
        "b");
  }

  @Test
  void whereSeesOnlyProjectedNames() {
    fails(
        "MATCH (a:Person) WITH a.firstName AS name WHERE a.ID = 1 RETURN name",
        "Binder exception: Variable a is not in scope.",
        "a");
  }

  @Test
  void renamedNodeStaysANode() {
    String query =
        "MATCH (a:Organisation) WITH a AS k MATCH (k)-[:organisationIsLocatedIn]->(b:Place) "
            + "RETURN b.ID, k";
    List<NormalizedQueryPart> parts = parts(query);
    NodeExpression first =
        ((BoundMatchClause) parts.get(0).readingClauses().getFirst())
            .collection()
            .graphs()
            .getFirst()
            .nodes()
            .getFirst();
    NodeExpression reused =
        ((BoundMatchClause) parts.get(1).readingClauses().getFirst())
            .collection()
            .graphs()
            .getFirst()
            .nodes()
            .getFirst();
    assertEquals(first.uniqueName(), reused.uniqueName());
    // The carried projection holds the correlation key, the node's internal ID.
    assertTrue(
        uniqueNames(parts.get(0).projectionBody().projectionExpressions())
            .contains(first.internalId().uniqueName()));
    List<BoundStatementResult.Column> columns = bind(query).statementResult().columns();
    assertEquals("k", columns.get(1).name());
    assertEquals(LogicalTypeId.NODE, columns.get(1).type().id());
  }

  @Test
  void carriedNonNodeInAPattern() {
    fails(
        "MATCH (a:Person) WITH a.ID AS a MATCH (a)-[:knows]->(b:Person) RETURN b.ID",
        "Binder exception: Cannot bind a as node pattern.",
        "(a)");
  }

  @Test
  void orderByADroppedVariableWithoutAggregation() {
    NormalizedQueryPart first =
        parts("MATCH (a:Person) WITH a.ID AS id ORDER BY a.firstName LIMIT 3 RETURN id").get(0);
    PropertyExpression key =
        assertInstanceOf(
            PropertyExpression.class, first.projectionBody().orderByExpressions().getFirst());
    assertEquals("firstName", key.propertyName());
    assertEquals(3L, first.projectionBody().limit().orElseThrow());
  }

  @Test
  void unaliasedExpression() {
    String message = "Binder exception: Expression in WITH must be aliased (use AS).";
    fails("MATCH (a:Person) WITH a.ID RETURN 1", message, "a.ID");
    fails("MATCH (a:Person) WITH a, COUNT(*) RETURN a", message, "COUNT(*)");
    // The bind-time empty-needle rewrite keeps the call's rendering without
    // an alias, so the item stays unaliased.
    fails(
        "MATCH (a:Person) WITH a.firstName CONTAINS '' RETURN 1",
        message,
        "a.firstName CONTAINS ''");
    assertEquals(
        List.of("c:BOOL"), columns("MATCH (a:Person) WITH a.firstName CONTAINS '' AS c RETURN c"));
  }

  @Test
  void duplicateNames() {
    fails(
        "MATCH (a:Person) WITH a.ID AS x, a.firstName AS x RETURN x",
        "Binder exception: Multiple result columns with the same name x are not supported.",
        "a.firstName AS x");
    fails(
        "MATCH (a:Person) WITH *, a RETURN a",
        "Binder exception: Multiple result columns with the same name a are not supported.",
        "a");
    // The comparison is exact: names that differ only in case are distinct columns.
    assertEquals(2, parts("MATCH (a:Person) WITH a.ID AS x, a.ID AS X RETURN x").size());
  }

  @Test
  void orderByWithoutSkipOrLimit() {
    fails(
        "MATCH (a:Person) WITH a.ID AS id ORDER BY id RETURN id",
        "Binder exception: In WITH clause, ORDER BY must be followed by SKIP or LIMIT.",
        "ORDER BY id");
  }

  @Test
  void bodyErrorsComeFirst() {
    BinderException failure =
        failure("MATCH (a:Person) WITH SUM(COUNT(*)) AS s ORDER BY s RETURN s");
    assertTrue(failure.getMessage().endsWith("contains nested aggregation."), failure.getMessage());
  }

  @Test
  void starOverAnEmptyScope() {
    String message =
        "Binder exception: RETURN or WITH * is not allowed when there are no variables in scope.";
    fails("WITH * RETURN 1", message, "*");
    fails("RETURN *", message, "*");
  }

  @Test
  void returnKeepsDuplicateNames() {
    assertEquals(
        List.of("x:INT64", "x:STRING"),
        columns("MATCH (a:Person) RETURN a.ID AS x, a.firstName AS x"));
  }

  @Test
  void returnStar() {
    List<BoundStatementResult.Column> columns =
        bind("MATCH (a:Organisation)-[:organisationIsLocatedIn]->(b:Place) RETURN *")
            .statementResult()
            .columns();
    assertEquals(
        List.of("a", "b"), columns.stream().map(BoundStatementResult.Column::name).toList());
    assertEquals(LogicalTypeId.NODE, columns.get(0).type().id());
    assertEquals(LogicalTypeId.NODE, columns.get(1).type().id());
  }

  @Test
  void starAfterWith() {
    assertEquals(
        List.of("id:INT64", "name:STRING"),
        columns("MATCH (a:Person) WITH a.ID AS id, a.firstName AS name RETURN *"));
  }

  @Test
  void partsPerWith() {
    String query =
        "MATCH (a:Person) WITH a WITH a, a.ID AS id WHERE id > 1 "
            + "MATCH (a)-[:knows]->(b:Person) RETURN b.ID, id";
    List<NormalizedQueryPart> parts = parts(query);
    assertEquals(3, parts.size());
    assertTrue(parts.get(0).projectionBodyPredicate().isEmpty());
    assertTrue(parts.get(1).projectionBodyPredicate().isPresent());
    assertTrue(parts.get(2).projectionBodyPredicate().isEmpty());
    assertEquals(List.of("b.ID:INT64", "id:INT64"), columns(query));
  }

  @Test
  void caseInsensitiveCarriedAlias() {
    NormalizedQueryPart last = parts("MATCH (p:Person) WITH p.ID AS Id RETURN ID").get(1);
    PropertyExpression id =
        assertInstanceOf(
            PropertyExpression.class, last.projectionBody().projectionExpressions().getFirst());
    assertEquals("ID", id.propertyName());
  }

  @Test
  void groupedCountCarried() {
    String query =
        "MATCH (a:Person)-[:knows]->(b:Person) WITH a, COUNT(*) AS c WHERE c > 1 RETURN a.ID, c";
    NormalizedQueryPart first = parts(query).get(0);
    BoundProjectionBody body = first.projectionBody();
    // Native groups by a and a._ID; the rewriter replaces a by its ID and the read a.ID.
    assertEquals(
        List.of("a._ID", "a.ID"),
        body.groupByExpressions().stream()
            .map(
                e ->
                    ((PropertyExpression) e).rawVariableName()
                        + "."
                        + ((PropertyExpression) e).propertyName())
            .toList());
    AggregateFunctionExpression count =
        assertInstanceOf(AggregateFunctionExpression.class, body.aggregateExpressions().getFirst());
    BoundExpression operand = first.projectionBodyPredicate().orElseThrow().children().get(0);
    assertEquals(count.uniqueName(), operand.uniqueName());
    assertEquals(List.of("a.ID:INT64", "c:INT64"), columns(query));
  }

  @Test
  void projectedAggregateInWhere() {
    NormalizedQueryPart first =
        parts(
                "MATCH (a:Person)-[:knows]->(b:Person) WITH a, b, COUNT(b) AS c "
                    + "WHERE COUNT(b) > 1 RETURN a.ID")
            .get(0);
    BoundProjectionBody body = first.projectionBody();
    assertEquals(1, body.aggregateExpressions().size());
    BoundExpression operand = first.projectionBodyPredicate().orElseThrow().children().get(0);
    assertInstanceOf(AggregateFunctionExpression.class, operand);
    assertEquals(body.aggregateExpressions().getFirst().uniqueName(), operand.uniqueName());
  }

  @Test
  void aggregateOverADroppedVariableInWhere() {
    String query =
        "MATCH (a:Person)-[:knows]->(b:Person) WITH a, COUNT(b) AS c "
            + "WHERE COUNT(b) > 1 RETURN a.ID";
    BinderException failure = failure(query);
    assertEquals("Binder exception: Variable b is not in scope.", failure.getMessage());
    assertEquals(query.lastIndexOf("b)"), failure.span().startOffset());
  }

  @Test
  void aggregateNotProjectedInWhere() {
    String query =
        "MATCH (a:Person)-[:knows]->(b:Person) WITH a, COUNT(b) AS c "
            + "WHERE COUNT(a) > 1 RETURN a.ID";
    fails(query, "Cannot evaluate expression with type AGGREGATE_FUNCTION.", "COUNT(a)");
  }

  @Test
  void freshAggregateInALaterProjection() {
    List<NormalizedQueryPart> parts =
        parts(
            "MATCH (a:Person)-[:knows]->(b:Person) WITH a, b, COUNT(*) AS c "
                + "RETURN a.ID, c, COUNT(b)");
    BoundProjectionBody last = parts.get(1).projectionBody();
    assertEquals(1, last.aggregateExpressions().size());
    assertEquals(2, last.groupByExpressions().size());
    assertEquals("c", last.groupByExpressions().get(1).alias());
  }

  @Test
  void aCollidingAggregateGetsAFreshUniqueName() {
    List<NormalizedQueryPart> parts =
        parts("MATCH (a:Person)-[:knows]->(b:Person) WITH a, b, COUNT(b) AS c RETURN c, COUNT(b)");
    String carried = parts.get(0).projectionBody().aggregateExpressions().getFirst().uniqueName();
    BoundProjectionBody last = parts.get(1).projectionBody();
    assertEquals(1, last.aggregateExpressions().size());
    String fresh = last.aggregateExpressions().getFirst().uniqueName();
    assertTrue(fresh.endsWith("_" + carried), fresh);
    // The carried column c is a grouping key, not an aggregate of the final part.
    assertEquals(carried, last.groupByExpressions().getFirst().uniqueName());
  }

  @Test
  void carriedAggregateInALaterOrderBy() {
    List<NormalizedQueryPart> parts =
        parts("MATCH (a:Person) WITH a, COUNT(*) AS c RETURN a.ID ORDER BY c");
    String count = parts.get(0).projectionBody().aggregateExpressions().getFirst().uniqueName();
    BoundProjectionBody last = parts.get(1).projectionBody();
    assertTrue(last.aggregateExpressions().isEmpty());
    assertEquals(List.of(count), uniqueNames(last.orderByExpressions()));
  }

  @Test
  void carriedAggregateInALaterOrderByOfAnAggregatingPart() {
    List<NormalizedQueryPart> parts =
        parts("MATCH (a:Person) WITH a, COUNT(*) AS c RETURN c, COUNT(a) AS n ORDER BY c");
    String count = parts.get(0).projectionBody().aggregateExpressions().getFirst().uniqueName();
    assertEquals(List.of(count), uniqueNames(parts.get(1).projectionBody().orderByExpressions()));
  }

  @Test
  void expressionOverACarriedAggregate() {
    List<NormalizedQueryPart> parts =
        parts("MATCH (a:Person) WITH a, COUNT(*) AS c WITH a, c + 1 AS d RETURN a.ID ORDER BY d");
    BoundExpression d =
        parts.get(1).projectionBody().projectionExpressions().stream()
            .filter(e -> "d".equals(e.alias()))
            .findFirst()
            .orElseThrow();
    assertEquals(
        List.of(d.uniqueName()), uniqueNames(parts.get(2).projectionBody().orderByExpressions()));
  }

  @Test
  void carriedAggregateInALaterWithPredicate() {
    List<NormalizedQueryPart> parts =
        parts("MATCH (a:Person) WITH a, COUNT(*) AS c WITH a, c WHERE c > 1 RETURN a.ID");
    String count = parts.get(0).projectionBody().aggregateExpressions().getFirst().uniqueName();
    BoundExpression operand =
        parts.get(1).projectionBodyPredicate().orElseThrow().children().get(0);
    assertEquals(count, operand.uniqueName());
    assertTrue(parts.get(1).projectionBody().aggregateExpressions().isEmpty());
  }

  @Test
  void carriedAggregateInALaterMatchPredicate() {
    List<NormalizedQueryPart> parts =
        parts(
            "MATCH (a:Person) WITH a, COUNT(*) AS c "
                + "MATCH (a)-[:knows]->(b:Person) WHERE c > 1 RETURN b.ID");
    String count = parts.get(0).projectionBody().aggregateExpressions().getFirst().uniqueName();
    BoundMatchClause match = (BoundMatchClause) parts.get(1).readingClauses().getFirst();
    assertEquals(count, match.predicate().orElseThrow().children().get(0).uniqueName());
  }

  @Test
  void aggregateThatIsNotCarried() {
    fails(
        "MATCH (a:Person) RETURN a.ID ORDER BY COUNT(*)",
        "Cannot evaluate expression with type AGGREGATE_FUNCTION.",
        "COUNT(*)");
    // A carried aggregate does not cover a different one in the same later clause.
    fails(
        "MATCH (a:Person) WITH a, COUNT(*) AS c MATCH (a)-[:knows]->(b:Person) "
            + "WHERE c > COUNT(b) RETURN b.ID",
        "Cannot evaluate expression with type AGGREGATE_FUNCTION.",
        "COUNT(b)");
    // Rewritten in a later clause, an aggregate gets a fresh unique name, so native evaluates it.
    fails(
        "MATCH (a:Person) WITH a, COUNT(*) AS c MATCH (a)-[:knows]->(b:Person) "
            + "WHERE COUNT(*) > 1 RETURN b.ID",
        "Cannot evaluate expression with type AGGREGATE_FUNCTION.",
        "COUNT(*)");
  }

  @Test
  void carriedNodeValue() {
    List<NormalizedQueryPart> parts = parts("MATCH (a:Organisation) WITH a RETURN a");
    NodeExpression returned =
        assertInstanceOf(
            NodeExpression.class, parts.get(1).projectionBody().projectionExpressions().getFirst());
    Set<String> expected = new LinkedHashSet<>();
    expected.add(returned.internalId().uniqueName());
    returned.properties().forEach(property -> expected.add(property.uniqueName()));
    assertEquals(
        List.copyOf(expected), uniqueNames(parts.get(0).projectionBody().projectionExpressions()));
    assertTrue(expected.size() > 2);
  }

  @Test
  void onlyUsedProperties() {
    List<BoundExpression> carried =
        parts("MATCH (a:Person) WITH a RETURN a.ID")
            .get(0)
            .projectionBody()
            .projectionExpressions();
    assertEquals(
        List.of("_ID", "ID"),
        carried.stream().map(e -> ((PropertyExpression) e).propertyName()).toList());
  }

  @Test
  void propertiesReadInAnyPartAreCarried() {
    List<BoundExpression> carried =
        parts("MATCH (a:Person) WHERE a.gender = 'x' WITH a RETURN a.ID")
            .get(0)
            .projectionBody()
            .projectionExpressions();
    assertEquals(
        List.of("_ID", "gender", "ID"),
        carried.stream().map(e -> ((PropertyExpression) e).propertyName()).toList());
  }

  @Test
  void carriedRelationshipExpandsToItsEndpointsAndID() {
    List<NormalizedQueryPart> parts =
        parts("MATCH (a:Person)-[e:studyAt]->(b:Organisation) WITH e RETURN e.classYear");
    List<BoundExpression> carried = parts.get(0).projectionBody().projectionExpressions();
    assertEquals(
        List.of("a._ID", "b._ID", "e._ID", "e.classYear"),
        carried.stream()
            .map(
                e ->
                    ((PropertyExpression) e).rawVariableName()
                        + "."
                        + ((PropertyExpression) e).propertyName())
            .toList());
  }

  @Test
  void constantItemRemoved() {
    String query = "MATCH (a:Person) WITH a, 1 AS one RETURN a.ID, one";
    List<NormalizedQueryPart> parts = parts(query);
    assertTrue(
        parts.get(0).projectionBody().projectionExpressions().stream()
            .noneMatch(e -> e instanceof LiteralExpression));
    assertInstanceOf(
        LiteralExpression.class, parts.get(1).projectionBody().projectionExpressions().get(1));
    assertEquals(List.of("a.ID:INT64", "one:INT64"), columns(query));
  }

  @Test
  void constantItemKeptWhenThePartOrdersOrAggregates() {
    List<NormalizedQueryPart> ordered =
        parts("MATCH (a:Person) WITH a, 1 AS one ORDER BY a.ID LIMIT 2 RETURN a.ID, one");
    assertTrue(
        ordered.get(0).projectionBody().projectionExpressions().stream()
            .anyMatch(e -> e instanceof LiteralExpression));
    List<NormalizedQueryPart> aggregated =
        parts("MATCH (a:Person) WITH 1 AS one, COUNT(*) AS c RETURN one, c");
    assertTrue(
        aggregated.get(0).projectionBody().projectionExpressions().stream()
            .anyMatch(e -> e instanceof LiteralExpression));
  }

  @Test
  void constantItemsKeptWhenTheyAreAllADistinctPartProjects() {
    List<NormalizedQueryPart> all =
        parts("MATCH (a:Person) WITH DISTINCT 1 AS one RETURN count(one)");
    List<BoundExpression> keys = all.get(0).projectionBody().projectionExpressions();
    assertEquals(1, keys.size());
    assertInstanceOf(LiteralExpression.class, keys.getFirst());
    List<NormalizedQueryPart> mixed =
        parts("MATCH (a:Person) WITH DISTINCT a.ID AS id, 1 AS one RETURN id, one");
    assertTrue(
        mixed.get(0).projectionBody().projectionExpressions().stream()
            .noneMatch(e -> e instanceof LiteralExpression));
  }

  @Test
  void carriedRecursiveRelationship() {
    String carried = columns("MATCH (a:Person)-[e:knows*1..2]->(b:Person) WITH e RETURN e").get(0);
    assertTrue(carried.startsWith("e:RECURSIVE_REL"), carried);
    assertEquals(
        List.of("a.ID:INT64"),
        columns("MATCH p = (a:Person)-[:knows*1..2]->(b:Person) WITH * RETURN a.ID"));
  }

  @Test
  void carriedPathLength() {
    assertEquals(
        List.of("l:INT64"),
        columns("MATCH p = (a:Person)-[:knows*1..2]->(b:Person) WITH length(p) AS l RETURN l"));
  }

  @Test
  void aCarriedRecursiveRelationshipLeavesItsEndpointsOutOfScope() {
    fails(
        "MATCH (a:Person)-[e:knows*1..2]->(b:Person) WITH e RETURN a.ID",
        "Binder exception: Variable a is not in scope.",
        "a");
  }

  /**
   * Beyond native: native mutates the alias of the one shared node object, so both carried names
   * render {@code j}; Ladybug4j keeps each item's alias on its own copy.
   */
  @Test
  void itemsProjectingOneObjectKeepTheirOwnAliases() {
    assertEquals(
        List.of("k", "j"),
        bind("MATCH (a:Organisation) WITH a AS k, a AS j RETURN k, j")
            .statementResult()
            .columns()
            .stream()
            .map(BoundStatementResult.Column::name)
            .toList());
    assertEquals(
        List.of("x", "y"),
        bind("MATCH (a:Organisation) RETURN a AS x, a AS y").statementResult().columns().stream()
            .map(BoundStatementResult.Column::name)
            .toList());
    // Both names still refer to the one node: same unique name, properties through either.
    NormalizedQueryPart last =
        parts("MATCH (a:Organisation) WITH a AS k, a AS j RETURN k, j").get(1);
    List<BoundExpression> nodes = last.projectionBody().projectionExpressions();
    assertTrue(nodes.stream().allMatch(e -> e instanceof NodeExpression));
    assertEquals(2, nodes.size());
    assertEquals(nodes.get(0).uniqueName(), nodes.get(1).uniqueName());
    assertEquals(List.of("k", "j"), nodes.stream().map(BoundExpression::alias).toList());
    // A property column renders the name the query wrote; native renders the pattern variable.
    assertEquals(
        List.of("k.name:STRING", "j.name:STRING"),
        columns("MATCH (a:Organisation) WITH a AS k, a AS j RETURN k.name, j.name"));
    assertEquals(
        List.of("k.name:STRING"),
        columns(
            "MATCH (a:Organisation) WITH a AS k, a AS j WHERE k = j RETURN k.name ORDER BY"
                + " j.name"));
    assertEquals(
        List.of("n:STRING", "COUNT_STAR():INT64"),
        columns(
            "MATCH (a:Organisation) WITH a AS k, a AS j RETURN j.name AS n, count(*) ORDER BY n"));
  }

  @Test
  void aRenamedNodeKeepsItsAliasWhenAPatternAddsLabels() {
    assertEquals(
        "k",
        bind("MATCH (a:Organisation) WITH a AS k "
                + "MATCH (k:Organisation)-[:organisationIsLocatedIn]->(p:Place) RETURN k")
            .statementResult()
            .columns()
            .getFirst()
            .name());
  }
}
