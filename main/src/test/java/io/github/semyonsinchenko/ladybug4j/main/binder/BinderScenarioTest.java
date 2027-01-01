package io.github.semyonsinchenko.ladybug4j.main.binder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.binder.StaleBindingException;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BindingDependencies;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyInfo;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundProjectionBody;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.bound.QueryGraph;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestSchemas;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.model.Determinism;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.function.model.SideEffect;
import io.github.semyonsinchenko.ladybug4j.function.string.StringKernels;
import io.github.semyonsinchenko.ladybug4j.parser.Statement;
import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.parser.query.QueryPart;
import io.github.semyonsinchenko.ladybug4j.parser.query.RegularQuery;
import io.github.semyonsinchenko.ladybug4j.parser.query.SingleQuery;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Named binding behaviors of tasks 5.1-7.3 over the benchmark catalog. */
class BinderScenarioTest {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();

  private static BoundRegularQuery bind(String query) {
    return (BoundRegularQuery)
        Binder.bind(
            BinderFixtures.parse(query),
            TestSchemas.benchmark(),
            REGISTRY,
            TestConstants.evaluator());
  }

  private static BoundRegularQuery benchmark(int number) throws IOException {
    return bind(
        Files.readString(
            BinderFixtures.repositoryRoot()
                .resolve("benchmark/harness/workload/queries/q%02d.cypher".formatted(number))));
  }

  private static BoundMatchClause match(BoundRegularQuery query) {
    return (BoundMatchClause)
        query.singleQueries().get(0).queryParts().get(0).readingClauses().get(0);
  }

  private static BoundProjectionBody projection(BoundRegularQuery query) {
    return query.singleQueries().get(0).queryParts().get(0).projectionBody();
  }

  private static List<String> tables(List<CatalogEntry> entries) {
    return entries.stream().map(CatalogEntry::name).toList();
  }

  @Test
  void aHandBuiltUnionBindsLikeItsParsedText() {
    RegularQuery parsed = (RegularQuery) BinderFixtures.parse("MATCH (a:Person) RETURN a.ID");
    SingleQuery single = parsed.singleQueries().getFirst();
    RegularQuery union =
        new RegularQuery(
            List.of(single, single), List.of(false), parsed.parameters(), parsed.span());
    BoundRegularQuery bound =
        (BoundRegularQuery)
            Binder.bind(union, TestSchemas.benchmark(), REGISTRY, TestConstants.evaluator());
    assertEquals(2, bound.singleQueries().size());
    assertFalse(bound.unionAll());
    assertEquals(1, bound.statementResult().columns().size());
  }

  @Test
  void aHandBuiltWithPartBindsLikeItsParsedText() {
    String text = "MATCH (a:Person) WITH a, a.firstName AS name WHERE name = 'Jan' RETURN a.ID";
    RegularQuery parsed = (RegularQuery) BinderFixtures.parse(text);
    SingleQuery single = parsed.singleQueries().getFirst();
    QueryPart parsedPart = single.queryParts().getFirst();
    QueryPart part =
        new QueryPart(
            parsedPart.readingClauses(),
            parsedPart.withProjection(),
            parsedPart.withWhere(),
            parsedPart.span());
    RegularQuery handBuilt =
        new RegularQuery(
            List.of(
                new SingleQuery(
                    List.of(part), single.readingClauses(), single.returnClause(), single.span())),
            List.of(),
            parsed.parameters(),
            parsed.span());
    BoundStatement bound =
        Binder.bind(handBuilt, TestSchemas.benchmark(), REGISTRY, TestConstants.evaluator());
    assertEquals(2, ((BoundRegularQuery) bound).singleQueries().getFirst().queryParts().size());
    assertEquals(BoundStatementRenderer.render(bind(text)), BoundStatementRenderer.render(bound));
  }

  @Test
  void integerLiteralsBeyondInt64BindAsInt128Constants() {
    LiteralExpression above =
        (LiteralExpression)
            projection(bind("RETURN 9223372036854775808")).projectionExpressions().get(0);
    assertEquals(LogicalType.of(LogicalTypeId.INT128), above.type());
    assertEquals(new BoundValue.Int128Value(Long.MIN_VALUE, 0), above.value());
    assertEquals("_0_9223372036854775808", above.uniqueName());
    LiteralExpression minimum =
        (LiteralExpression)
            projection(bind("RETURN -170141183460469231731687303715884105728"))
                .projectionExpressions()
                .get(0);
    assertEquals(new BoundValue.Int128Value(0, Long.MIN_VALUE), minimum.value());
    assertEquals("_0_-170141183460469231731687303715884105728", minimum.uniqueName());
  }

  @Test
  void aReturnedInt128LiteralIsOneInt128Column() {
    BoundRegularQuery query = bind("RETURN 170141183460469231731687303715884105727 AS big");
    List<BoundStatementResult.Column> columns = query.statementResult().columns();
    assertEquals(1, columns.size());
    assertEquals("big", columns.get(0).name());
    assertEquals(LogicalType.of(LogicalTypeId.INT128), columns.get(0).type());
    assertEquals(
        new BoundValue.Int128Value(-1L, Long.MAX_VALUE),
        ((LiteralExpression) columns.get(0).expression()).value());
  }

  /** INT128 is a query type, so its constants are inputs like any other. */
  @Test
  void int128IsAnInput() {
    for (String query :
        new String[] {
          "RETURN 9223372036854775808 = 1",
          "MATCH (p:Person) WHERE p.ID < 9223372036854775808 RETURN p.ID",
          "MATCH (p:Person) RETURN p.ID ORDER BY 9223372036854775808",
          "RETURN DISTINCT 9223372036854775808 AS big",
          "RETURN COUNT(9223372036854775808)",
          "MATCH (p:Person) RETURN 9223372036854775808 AS big, COUNT(*)",
        }) {
      bind(query);
    }
  }

  @Test
  void uint128LiteralsBindAsUint128() {
    BoundRegularQuery query = bind("RETURN 170141183460469231731687303715884105728");
    BoundStatementResult.Column column = query.statementResult().columns().getFirst();
    assertEquals(LogicalType.of(LogicalTypeId.UINT128), column.type());
    assertEquals(
        new BoundValue.Uint128Value(0, Long.MIN_VALUE),
        ((LiteralExpression) column.expression()).value());
  }

  @Test
  void parameterizedPropertiesBindButEveryUseIsRejected() {
    var snapshot = TestSchemas.typedDecl();
    Binder.bind(
        BinderFixtures.parse("MATCH (t:T) RETURN t.id"),
        snapshot,
        REGISTRY,
        TestConstants.evaluator());
    // A list or array of query leaves binds with its complete type.
    for (String property : new String[] {"l", "a"}) {
      BoundStatement bound =
          Binder.bind(
              BinderFixtures.parse("MATCH (t:T) RETURN t." + property),
              snapshot,
              REGISTRY,
              TestConstants.evaluator());
      LogicalType type = bound.statementResult().columns().getFirst().type();
      assertEquals(
          property.equals("l")
              ? LogicalType.list(LogicalType.INT64)
              : LogicalType.array(LogicalType.STRING, 3),
          type,
          property);
    }
    // STRUCT, MAP and UNION, and lists holding them, bind with their complete types.
    for (String property : new String[] {"s", "m", "u", "n"}) {
      BoundStatement bound =
          Binder.bind(
              BinderFixtures.parse("MATCH (t:T) RETURN t." + property),
              snapshot,
              REGISTRY,
              TestConstants.evaluator());
      LogicalType type = bound.statementResult().columns().getFirst().type();
      LogicalType expected =
          switch (property) {
            case "s" ->
                LogicalType.struct(
                    List.of(
                        new LogicalType.StructField("a", LogicalType.INT64),
                        new LogicalType.StructField("b", LogicalType.STRING)));
            case "m" -> LogicalType.map(LogicalType.STRING, LogicalType.INT64);
            case "u" ->
                LogicalType.union(
                    List.of(
                        new LogicalType.StructField("x", LogicalType.INT64),
                        new LogicalType.StructField("y", LogicalType.STRING)));
            default ->
                LogicalType.list(
                    LogicalType.struct(
                        List.of(
                            new LogicalType.StructField(
                                "a", LogicalType.list(LogicalType.INT64)))));
          };
      assertEquals(expected, type, property);
    }
    // Decimals are query types, filtered and returned with their precision and scale.
    Binder.bind(
        BinderFixtures.parse("MATCH (t:T) WHERE t.d > 1 RETURN t.id"),
        snapshot,
        REGISTRY,
        TestConstants.evaluator());
    BoundStatement wide =
        Binder.bind(
            BinderFixtures.parse("MATCH (t:T) RETURN t.d38"),
            snapshot,
            REGISTRY,
            TestConstants.evaluator());
    assertEquals(LogicalType.decimal(38, 10), wide.statementResult().columns().getFirst().type());
  }

  @Test
  void bindingLeavesItsInputsUnchanged() throws IOException {
    List<String> texts = new ArrayList<>();
    for (int number = 1; number <= 30; number++) {
      texts.add(
          Files.readString(
              BinderFixtures.repositoryRoot()
                  .resolve("benchmark/harness/workload/queries/q%02d.cypher".formatted(number))));
    }
    // A binder error and an unsupported feature after part of the statement is bound.
    texts.add("MATCH (p:Person)-[:knows]->(f:Person) WHERE f.ID = 1 RETURN q.ID");
    texts.add("MATCH (p:Person)-[:knows]->(f:Person) WHERE f.ID = 1 OR f.ID = 2 RETURN p.ID");
    CatalogSnapshot snapshot = TestSchemas.benchmark();
    CatalogSnapshot before = TestSchemas.benchmark();
    for (String text : texts) {
      Statement statement = BinderFixtures.parse(text);
      try {
        Binder.bind(statement, snapshot, REGISTRY, TestConstants.evaluator());
      } catch (BinderException | UnsupportedFeatureException e) {
        assertTrue(texts.indexOf(text) >= 30, "benchmark query failed: " + e.getMessage());
      }
      assertEquals(BinderFixtures.parse(text), statement);
      assertEquals(before, snapshot);
      assertEquals(FunctionRegistry.builtIn().descriptors(), REGISTRY.descriptors());
    }
  }

  @Test
  void failedBindsPublishNothingAndLeaveLaterBindsUnaffected() {
    String valid = "MATCH (p:Person)-[:knows]->(f:Person) WHERE f.ID = 1 RETURN p.ID";
    String expected = BoundStatementRenderer.render(bind(valid));
    assertThrows(
        BinderException.class,
        () -> bind("MATCH (p:Person)-[:knows]->(f:Person) WHERE f.ID = 1 RETURN q.ID"));
    assertThrows(
        UnsupportedFeatureException.class,
        () ->
            bind(
                "MATCH (p:Person)-[:knows]->(f:Person) WHERE size([{a: f.ID}, {b: 2}]) > 0"
                    + " RETURN p.ID"));
    assertEquals(expected, BoundStatementRenderer.render(bind(valid)));
  }

  /** Native binds XOR as a boolean operator over its operands cast to BOOL. */
  @Test
  void xorBindsAsABooleanOperator() {
    BoundExpression predicate =
        match(bind("MATCH (p:Person) WHERE p.ID = 1 XOR p.ID = 2 RETURN p.ID"))
            .predicate()
            .orElseThrow();
    assertEquals(
        ScalarImplementation.XOR,
        assertInstanceOf(ScalarFunctionExpression.class, predicate)
            .overload()
            .scalarImplementation());
    assertEquals(2, predicate.children().size());
  }

  /** Native lowers the operators to the string functions. */
  @Test
  void startsWithAndEndsWithBindToTheirFunctions() {
    BoundExpression predicate =
        match(
                bind(
                    "MATCH (p:Person) WHERE p.firstName STARTS WITH \"A\" AND p.firstName ENDS"
                        + " WITH \"n\" RETURN p.ID"))
            .predicate()
            .orElseThrow();
    List<BoundExpression> conjuncts = predicate.children();
    assertEquals(
        ScalarImplementation.STARTS_WITH,
        assertInstanceOf(ScalarFunctionExpression.class, conjuncts.get(0))
            .overload()
            .scalarImplementation());
    assertEquals(
        ScalarImplementation.ENDS_WITH,
        assertInstanceOf(ScalarFunctionExpression.class, conjuncts.get(1))
            .overload()
            .scalarImplementation());
    assertEquals(LogicalType.BOOL, conjuncts.get(0).type());
  }

  /**
   * The binder scenario "A short constant list binds as comparisons": {@code x IN [c1, c2, c3]}
   * over non-null constants binds as an {@code OR} chain of {@code EQUALS} under the {@code
   * LIST_CONTAINS} name; a list with a null element or more than eight constants stays a {@code
   * LIST_CONTAINS} call.
   */
  @Test
  void aShortConstantListBindsAsComparisons() {
    BoundExpression shortList =
        match(bind("MATCH (p:Person) WHERE p.ID IN [1, 2, 3] RETURN p.ID"))
            .predicate()
            .orElseThrow();
    ScalarFunctionExpression or = assertInstanceOf(ScalarFunctionExpression.class, shortList);
    assertEquals(ExpressionType.OR, or.expressionType());
    assertTrue(or.uniqueName().startsWith("LIST_CONTAINS(LIST_CREATION("), or.uniqueName());
    assertEquals(ExpressionType.EQUALS, or.children().get(1).expressionType());
    assertEquals(ExpressionType.OR, or.children().get(0).expressionType());
    for (String list : List.of("[1, NULL]", "[1, 2, 3, 4, 5, 6, 7, 8, 9]")) {
      ScalarFunctionExpression contains =
          assertInstanceOf(
              ScalarFunctionExpression.class,
              match(bind("MATCH (p:Person) WHERE p.ID IN " + list + " RETURN p.ID"))
                  .predicate()
                  .orElseThrow());
      assertEquals(
          ScalarImplementation.LIST_CONTAINS, contains.overload().scalarImplementation(), list);
    }
  }

  @Test
  void aStringSizeComparedWithZeroBindsAsAnEmptyStringComparison() {
    for (String where :
        List.of(
            "size(p.firstName) = 0",
            "0 = size(p.firstName)",
            "size(p.firstName) <> 0",
            "size(p.firstName) > 0",
            "0 < size(p.firstName)")) {
      ScalarFunctionExpression test =
          assertInstanceOf(
              ScalarFunctionExpression.class,
              match(bind("MATCH (p:Person) WHERE " + where + " RETURN p.ID"))
                  .predicate()
                  .orElseThrow());
      assertTrue(
          test.expressionType() == ExpressionType.EQUALS
              || test.expressionType() == ExpressionType.NOT_EQUALS,
          where);
      assertEquals(
          where.contains("= 0") || where.startsWith("0 ="),
          test.expressionType() == ExpressionType.EQUALS,
          where);
      assertInstanceOf(PropertyExpression.class, test.children().get(0), where);
      assertTrue(test.uniqueName().contains("SIZE("), test.uniqueName());
    }
    ScalarFunctionExpression kept =
        assertInstanceOf(
            ScalarFunctionExpression.class,
            match(bind("MATCH (p:Person) WHERE size(p.firstName) = 1 RETURN p.ID"))
                .predicate()
                .orElseThrow());
    assertInstanceOf(ScalarFunctionExpression.class, kept.children().get(0));
  }

  @Test
  void notBindsAsNativeDoes() {
    BoundExpression predicate =
        match(bind("MATCH (p:Person) WHERE NOT p.ID > 3 RETURN p.ID")).predicate().orElseThrow();
    ScalarFunctionExpression not = assertInstanceOf(ScalarFunctionExpression.class, predicate);
    assertEquals(ExpressionType.NOT, not.expressionType());
    assertEquals(ScalarImplementation.NOT, not.overload().scalarImplementation());
    assertEquals(LogicalType.BOOL, not.type());
    BoundExpression comparison = not.children().get(0);
    assertEquals(ExpressionType.GREATER_THAN, comparison.expressionType());
    assertEquals("NOT(" + comparison.uniqueName() + ")", not.uniqueName());
    assertTrue(comparison.nullable());
    assertTrue(not.nullable());
  }

  @Test
  void notOverANonBooleanOperandFailsAsAnAndOperandDoes() {
    for (String operand : new String[] {"p.ID", "p.firstName", "\"x\"", "1"}) {
      RuntimeException not =
          assertThrows(
              RuntimeException.class,
              () -> bind("MATCH (p:Person) WHERE NOT " + operand + " RETURN p.ID"));
      RuntimeException and =
          assertThrows(
              RuntimeException.class,
              () -> bind("MATCH (p:Person) WHERE " + operand + " AND true RETURN p.ID"));
      assertEquals(and.getClass(), not.getClass(), operand);
      assertEquals(and.getMessage(), not.getMessage(), operand);
    }
  }

  @Test
  void expressionsAreEqualByUniqueName() {
    BoundRegularQuery query = bind("MATCH (c:Comment) WHERE c.ID = 1 RETURN c.ID");
    BoundExpression inWhere = match(query).predicate().orElseThrow().children().get(0);
    BoundExpression returned = projection(query).projectionExpressions().get(0);
    assertEquals(inWhere, returned);
    assertEquals(inWhere.hashCode(), returned.hashCode());
    assertEquals("_0_c.ID", returned.uniqueName());
    assertNotEquals(inWhere.span(), returned.span());
  }

  @Test
  void variablesResolveCaseInsensitively() {
    BoundRegularQuery query = bind("MATCH (p:Person) RETURN P.ID, p.id");
    List<BoundExpression> items = projection(query).projectionExpressions();
    assertEquals(items.get(0), items.get(1));
    // A property renders with the variable as declared, not as referenced.
    assertEquals("p.ID", query.statementResult().columns().get(0).name());
    assertEquals("p.ID", query.statementResult().columns().get(1).name());
  }

  @Test
  void labelsResolveToSortedTablesOrEveryNodeTable() {
    NodeExpression union =
        match(bind("MATCH (a:Tag:Person) RETURN a.ID")).collection().graphs().get(0).nodes().get(0);
    assertEquals(List.of("Person", "Tag"), tables(union.entries()));
    NodeExpression unlabelled =
        match(bind("MATCH (n) RETURN COUNT(*)")).collection().graphs().get(0).nodes().get(0);
    assertEquals(
        List.of("Comment", "Forum", "Organisation", "Person", "Place", "Post", "Tag", "Tagclass"),
        tables(unlabelled.entries()));
    NodeExpression person =
        match(bind("MATCH (p:person) RETURN p.ID")).collection().graphs().get(0).nodes().get(0);
    assertEquals(List.of("Person"), tables(person.entries()));
  }

  @Test
  void aLaterLabelNarrowsTheNodesIdAndProperties() {
    for (String query :
        new String[] {
          "MATCH (a), (a:Person) WHERE a.ID = 1 RETURN a.ID",
          "MATCH (a), (b:Person)-[:knows]->(a:Person) WHERE a.ID = 1 RETURN a.ID"
        }) {
      BoundRegularQuery bound = bind(query);
      NodeExpression a = match(bound).collection().graphs().get(0).nodes().get(0);
      assertEquals(List.of("Person"), tables(a.entries()), query);
      long person = a.entries().getFirst().oid().value();
      assertEquals(
          List.of(person),
          a.internalId().infos().stream().map(PropertyInfo::tableId).toList(),
          query);
      for (PropertyExpression property : a.properties()) {
        assertEquals(
            List.of(person),
            property.infos().stream().map(PropertyInfo::tableId).toList(),
            query + " " + property.propertyName());
      }
    }
    // A later labelled mention refreshes the scope, so the returned property reads Person only.
    PropertyExpression returned =
        (PropertyExpression)
            projection(bind("MATCH (a), (a:Person) WHERE a.ID = 1 RETURN a.ID"))
                .projectionExpressions()
                .getFirst();
    assertEquals(1, returned.infos().size());
  }

  @Test
  void labelPruningNarrowsANodesIdAndEveryReadOfItsProperties() {
    BoundRegularQuery bound =
        bind(
            "MATCH (l:Place)<-[:personIsLocatedIn]-(p:Person)<-[:postHasCreator]-(post)"
                + " WHERE post.content CONTAINS 'x' RETURN post.creationDate");
    NodeExpression post =
        match(bound).collection().graphs().get(0).nodes().stream()
            .filter(node -> node.variableName().equals("post"))
            .findFirst()
            .orElseThrow();
    assertEquals(List.of("Post"), tables(post.entries()));
    long table = post.entries().getFirst().oid().value();
    assertEquals(
        List.of(table), post.internalId().infos().stream().map(PropertyInfo::tableId).toList());
    PropertyExpression content =
        (PropertyExpression) match(bound).predicate().orElseThrow().children().getFirst();
    assertEquals(List.of(table), content.infos().stream().map(PropertyInfo::tableId).toList());
    PropertyExpression returned =
        (PropertyExpression) projection(bound).projectionExpressions().getFirst();
    assertEquals(List.of(table), returned.infos().stream().map(PropertyInfo::tableId).toList());
  }

  @Test
  void labelPruningRepeatsUntilNothingChanges() {
    // One native pass leaves x at the destinations of every relationship group; the groups that
    // cannot start at a Person go in that pass, and the next narrows x to what remains.
    NodeExpression x =
        match(bind("MATCH (a:Person)-[r]->(x) RETURN count(*)"))
            .collection()
            .graphs()
            .get(0)
            .nodes()
            .get(1);
    assertEquals(
        Set.of("Person", "Tag", "Comment", "Post", "Organisation", "Place"),
        Set.copyOf(tables(x.entries())));
  }

  @Test
  void aWalkOfAtLeastOneStepPrunesItsEndpoints() {
    NodeExpression walked =
        match(bind("MATCH (a:Person)-[:knows*1..3]-(f) RETURN f.ID"))
            .collection()
            .graphs()
            .get(0)
            .nodes()
            .get(1);
    assertEquals(List.of("Person"), tables(walked.entries()));
    int everyTable = TestSchemas.benchmark().catalog().nodeTables().size();
    for (String query :
        List.of(
            "MATCH (a:Person)-[:knows*0..3]-(f) RETURN f.ID",
            "MATCH (a:Person) OPTIONAL MATCH (a)-[:knows*1..3]-(f) RETURN f.ID")) {
      BoundRegularQuery bound = bind(query);
      NodeExpression f = null;
      for (var clause : bound.singleQueries().getFirst().queryParts().getFirst().readingClauses()) {
        for (var graph : ((BoundMatchClause) clause).collection().graphs()) {
          for (NodeExpression node : graph.nodes()) {
            if (node.variableName().equals("f")) {
              f = node;
            }
          }
        }
      }
      assertEquals(everyTable, f.entries().size(), query);
    }
  }

  @Test
  void aNodePrunedToNoTableKeepsItsCreationInfos() {
    NodeExpression tag =
        match(bind("MATCH (a:Tag)-[:knows]->(b) RETURN b.ID"))
            .collection()
            .graphs()
            .get(0)
            .nodes()
            .get(0);
    assertEquals(List.of(), tables(tag.entries()));
    assertEquals(1, tag.internalId().infos().size());
  }

  @Test
  void reusedNodesFollowNativeLabelRules() {
    NodeExpression replaced =
        match(bind("MATCH (a), (a:Person) RETURN a.ID"))
            .collection()
            .graphs()
            .get(0)
            .nodes()
            .get(0);
    assertEquals(List.of("Person"), tables(replaced.entries()));
    // The property set stays the one of the creation-time tables, as native keeps it.
    assertTrue(replaced.properties().stream().anyMatch(p -> p.propertyName().equals("title")));
    NodeExpression kept =
        match(bind("MATCH (a:Person), (a) RETURN a.ID"))
            .collection()
            .graphs()
            .get(0)
            .nodes()
            .get(0);
    assertEquals(List.of("Person"), tables(kept.entries()));
  }

  @Test
  void anonymousPatternsGetFreshUniqueNames() throws IOException {
    QueryGraph graph = match(benchmark(14)).collection().graphs().get(0);
    assertEquals(
        List.of("_0_f", "_2_", "_6_"),
        graph.nodes().stream().map(NodeExpression::uniqueName).toList());
    assertEquals(
        List.of("_4_", "_10_"), graph.rels().stream().map(RelExpression::uniqueName).toList());
  }

  @Test
  void leftArrowsMakeTheRightNodeTheSource() throws IOException {
    RelExpression rel = match(benchmark(2)).collection().graphs().get(0).rels().get(0);
    assertEquals(List.of("postHasCreator"), tables(rel.entries()));
    assertEquals("_2_post", rel.srcNodeName());
    assertEquals("_0_p", rel.dstNodeName());
    assertEquals("_0_p", rel.leftNodeName());
    assertFalse(rel.undirected());
  }

  @Test
  void undirectedRelsCarryADirectionVariable() {
    RelExpression rel =
        match(bind("MATCH (a:Person)-[e:knows]-(b:Person) RETURN COUNT(e)"))
            .collection()
            .graphs()
            .get(0)
            .rels()
            .get(0);
    assertTrue(rel.undirected());
    assertEquals("_5__4_e_DIRECTION", rel.directionVariableName());
  }

  @Test
  void selfLoopsGetAFreshDestinationAndAnIdEquality() {
    BoundRegularQuery query = bind("MATCH (a:Person)-[:knows]->(a) RETURN a.ID");
    QueryGraph graph = match(query).collection().graphs().get(0);
    assertEquals(
        List.of("_0_a", "_4_a"), graph.nodes().stream().map(NodeExpression::uniqueName).toList());
    assertEquals("_4_a", graph.rels().get(0).dstNodeName());
    assertEquals("EQUALS(_0_a._ID,_4_a._ID)", match(query).predicate().orElseThrow().uniqueName());
  }

  @Test
  void patternPartsMergeIntoNativeOrderedGraphs() throws IOException {
    QueryGraph q1 = match(benchmark(1)).collection().graphs().get(0);
    assertEquals(1, match(benchmark(1)).collection().graphs().size());
    assertEquals(3, q1.nodes().size());
    assertEquals(2, q1.rels().size());
    assertEquals(1, match(benchmark(7)).collection().graphs().size());
    assertEquals(1, match(benchmark(22)).collection().graphs().size());
    assertEquals(4, match(benchmark(22)).collection().graphs().get(0).nodes().size());
    QueryGraph q30 = match(benchmark(30)).collection().graphs().get(0);
    assertEquals(1, match(benchmark(30)).collection().graphs().size());
    List<NodeExpression> creators =
        q30.nodes().stream().filter(node -> node.variableName().equals("creator")).toList();
    assertEquals(1, creators.size());
    String creator = creators.get(0).uniqueName();
    assertEquals(2, q30.rels().stream().filter(rel -> rel.dstNodeName().equals(creator)).count());
    List<QueryGraph> disconnected =
        match(bind("MATCH (a:Person), (b:Forum) RETURN a.ID, b.ID")).collection().graphs();
    assertEquals(2, disconnected.size());
    assertEquals("_0_a", disconnected.get(0).nodes().get(0).uniqueName());
    assertEquals("_2_b", disconnected.get(1).nodes().get(0).uniqueName());
  }

  @Test
  void propertiesUseCatalogSpellingAndPerTableIds() {
    BoundRegularQuery query = bind("MATCH (p:Person) RETURN p.firstname, p.birthday");
    PropertyExpression first =
        (PropertyExpression) projection(query).projectionExpressions().get(0);
    assertEquals("firstName", first.propertyName());
    assertEquals(LogicalType.STRING, first.type());
    assertEquals(1, first.infos().size());
    assertEquals(1, first.infos().get(0).propertyId());
    assertTrue(first.infos().get(0).exists());
    PropertyExpression birthday =
        (PropertyExpression) projection(query).projectionExpressions().get(1);
    assertEquals(LogicalType.DATE, birthday.type());
    assertEquals("INT32", birthday.type().physicalType().name());
    PropertyExpression title =
        (PropertyExpression)
            projection(bind("MATCH (a:Person:Forum) RETURN a.title"))
                .projectionExpressions()
                .get(0);
    assertEquals(2, title.infos().size());
    assertFalse(title.infos().get(1).exists());
    assertTrue(title.infos().get(0).exists());
  }

  @Test
  void inlineMapsBecomeNativeOrderedEqualities() throws IOException {
    ScalarFunctionExpression q3 =
        (ScalarFunctionExpression) match(benchmark(3)).predicate().orElseThrow();
    assertEquals(ExpressionType.EQUALS, q3.expressionType());
    assertEquals(LogicalType.BOOL, q3.type());
    LiteralExpression id = (LiteralExpression) q3.children().get(1);
    assertEquals(LogicalType.INT64, id.type());
    assertEquals(BoundValue.IntegerValue.int64(962077547172L), id.value());
    ScalarFunctionExpression q7 =
        (ScalarFunctionExpression) match(benchmark(7)).predicate().orElseThrow();
    assertEquals(ExpressionType.AND, q7.expressionType());
    assertEquals("EQUALS(_0_p.ID,_2_1786706544494)", q7.children().get(0).uniqueName());
    assertEquals("EQUALS(_12_t.name,_20_Jamaica)", q7.children().get(1).uniqueName());
    assertEquals(
        "EQUALS(_6_.name,_8_Athlete)", match(benchmark(14)).predicate().orElseThrow().uniqueName());
  }

  @Test
  void aCountOfAPrunedNodesPrimaryKeyCountsItsInternalId() {
    AggregateFunctionExpression count =
        (AggregateFunctionExpression)
            projection(bind("MATCH (p:Person)-[:knows]->(f) RETURN count(DISTINCT f.ID)"))
                .aggregateExpressions()
                .get(0);
    assertEquals("COUNT(DISTINCT _2_f.ID)", count.uniqueName());
    assertEquals("COUNT(DISTINCT f.ID)", count.render());
    assertEquals("_2_f._ID", count.children().get(0).uniqueName());
    assertTrue(count.overload().distinct());
    assertEquals(LogicalTypeId.INTERNAL_ID, count.children().get(0).type().id());
  }

  @Test
  void aSubqueryInTheWhereLeavesTheClauseItsInlineMap() {
    BoundExpression predicate =
        match(
                bind(
                    "MATCH (p:Person {ID: 933})-[:knows*2..2]-(f:Person)"
                        + " WHERE NOT EXISTS { MATCH (f)-[:knows]-(p) } RETURN count(*)"))
            .predicate()
            .orElseThrow();
    assertEquals(ExpressionType.AND, predicate.expressionType());
    assertEquals("EQUALS(_0_p.ID,_2_933)", predicate.children().get(0).uniqueName());
    assertEquals(ExpressionType.NOT, predicate.children().get(1).expressionType());
  }

  @Test
  void stringConstantsAreValidatedPooledUtf8() {
    BoundRegularQuery query =
        bind(
            "MATCH (p:Person) WHERE p.firstName = \"Zoë 😀\" AND p.lastName = \"Zoë 😀\""
                + " RETURN p.ID");
    BoundExpression where = match(query).predicate().orElseThrow();
    LiteralExpression first = (LiteralExpression) where.children().get(0).children().get(1);
    LiteralExpression second = (LiteralExpression) where.children().get(1).children().get(1);
    BoundValue.StringValue value = (BoundValue.StringValue) first.value();
    assertTrue(
        java.util.Arrays.equals(
            "Zoë 😀".getBytes(StandardCharsets.UTF_8), value.value().copyBytes()));
    byte[] expected = "Zoë 😀".getBytes(StandardCharsets.UTF_8);
    assertEquals(
        StringKernels.hash(MemorySegment.ofArray(expected), 0, expected.length, null),
        value.value().nativeHash());
    assertSame(value.value(), ((BoundValue.StringValue) second.value()).value());
    assertNotEquals(first.uniqueName(), second.uniqueName());
    LiteralExpression nullLiteral =
        (LiteralExpression) projection(bind("RETURN NULL")).projectionExpressions().get(0);
    assertTrue(nullLiteral.isNull());
    assertEquals(LogicalType.STRING, nullLiteral.type());
    assertEquals("_0_NULL", nullLiteral.uniqueName());
  }

  @Test
  void dateLiteralsFoldToDayCounts() throws IOException {
    ScalarFunctionExpression q8 =
        (ScalarFunctionExpression) match(benchmark(8)).predicate().orElseThrow().children().get(0);
    LiteralExpression date = (LiteralExpression) q8.children().get(1);
    assertEquals(new BoundValue.DateValue(7305), date.value());
    assertEquals("TO_DATE(1990-01-01)", date.render());
    assertEquals(LogicalType.DATE, date.type());
  }

  @Test
  void nullabilityFollowsNullRules() throws IOException {
    BoundRegularQuery q12 = benchmark(12);
    BoundExpression where = match(q12).predicate().orElseThrow();
    assertTrue(where.nullable(), "AND over a nullable comparison");
    assertFalse(where.children().get(0).nullable(), "IS_NOT_NULL is never null");
    assertTrue(where.children().get(1).nullable(), "property comparison");
    BoundExpression count = projection(q12).projectionExpressions().get(0);
    assertFalse(count.nullable(), "COUNT is never null");
    assertFalse(projection(benchmark(21)).projectionExpressions().get(0).nullable());
    BoundRegularQuery literals = bind("RETURN 1, NULL, \"a\" CONTAINS NULL AS c");
    assertFalse(projection(literals).projectionExpressions().get(0).nullable());
    assertTrue(projection(literals).projectionExpressions().get(1).nullable());
    assertTrue(projection(literals).projectionExpressions().get(2).nullable());
    NodeExpression node = match(q12).collection().graphs().get(0).nodes().get(0);
    assertFalse(node.internalId().nullable());
    ScalarFunctionExpression contains =
        (ScalarFunctionExpression) match(benchmark(2)).predicate().orElseThrow().children().get(1);
    assertEquals(Determinism.DETERMINISTIC, contains.determinism());
    assertEquals(SideEffect.NONE, contains.sideEffect());
  }

  @Test
  void aggregatesAndImplicitGroupingKeys() throws IOException {
    BoundProjectionBody q11 = projection(benchmark(11));
    assertEquals(1, q11.aggregateExpressions().size());
    // v0.22.1 counts a single-table node's primary key by its internal ID, keeping the text.
    assertEquals("COUNT(DISTINCT _0_p._ID)", q11.aggregateExpressions().get(0).uniqueName());
    assertEquals("COUNT(DISTINCT p.ID)", q11.aggregateExpressions().get(0).renderInternal());
    assertTrue(((AggregateFunctionExpression) q11.aggregateExpressions().get(0)).distinct());
    assertEquals(
        List.of("_2_o.name"),
        q11.groupByExpressions().stream().map(BoundExpression::uniqueName).toList());
    BoundProjectionBody q17 = projection(benchmark(17));
    AggregateFunctionExpression star =
        (AggregateFunctionExpression) q17.aggregateExpressions().get(0);
    assertEquals("COUNT_STAR", star.overload().name());
    assertEquals(LogicalType.INT64, star.type());
    assertEquals(
        List.of("_6_t.name"),
        q17.groupByExpressions().stream().map(BoundExpression::uniqueName).toList());
    BoundProjectionBody q19 = projection(benchmark(19));
    assertEquals("COUNT(_0_c._ID)", q19.aggregateExpressions().get(0).uniqueName());
    assertEquals("COUNT(c.ID)", q19.aggregateExpressions().get(0).renderInternal());
    BoundProjectionBody q21 = projection(benchmark(21));
    ScalarFunctionExpression liked = (ScalarFunctionExpression) q21.projectionExpressions().get(0);
    assertEquals(ExpressionType.GREATER_THAN, liked.expressionType());
    assertInstanceOf(AggregateFunctionExpression.class, liked.children().get(0));
    assertEquals(LogicalType.INT64, liked.children().get(1).type());
    assertEquals(LogicalType.INT64, liked.children().get(0).type());
    assertEquals(LogicalType.BOOL, liked.type());
    assertTrue(q21.groupByExpressions().isEmpty());
    AggregateFunctionExpression likes = (AggregateFunctionExpression) liked.children().get(0);
    assertTrue(((PropertyExpression) likes.children().getFirst()).isInternalId(), likes.render());
    BoundProjectionBody nodeCount = projection(bind("MATCH (p:Person) RETURN COUNT(p)"));
    assertEquals("COUNT(_0_p._ID)", nodeCount.aggregateExpressions().get(0).uniqueName());
  }

  @Test
  void onlyASingleTablePrimaryKeyCountIsRewrittenToTheInternalId() {
    BoundProjectionBody nonKey = projection(bind("MATCH (p:Person) RETURN COUNT(p.firstName)"));
    assertEquals("COUNT(_0_p.firstName)", nonKey.aggregateExpressions().get(0).uniqueName());
    // An unlabeled node binds every node table, so its ID is not one table's key.
    BoundProjectionBody multi = projection(bind("MATCH (n) RETURN COUNT(n.ID)"));
    assertEquals("COUNT(_0_n.ID)", multi.aggregateExpressions().get(0).uniqueName());
    BoundProjectionBody key = projection(bind("MATCH (p:Person) RETURN COUNT(p.ID)"));
    assertEquals("COUNT(_0_p._ID)", key.aggregateExpressions().get(0).uniqueName());
    assertEquals("COUNT(p.ID)", key.projectionExpressions().get(0).render());
  }

  /** Scenario "Result types and nullability": native result types; only COUNT is non-null. */
  @Test
  void sumAvgMinMaxBindWithNativeResultTypesAndNullableResults() {
    BoundProjectionBody body =
        projection(
            bind(
                "MATCH (p:Person) RETURN SUM(p.ID), AVG(p.ID), MIN(p.birthday), MAX(p.firstName),"
                    + " COUNT(p.ID)"));
    List<LogicalTypeId> types = new ArrayList<>();
    List<Boolean> nullable = new ArrayList<>();
    for (BoundExpression aggregate : body.aggregateExpressions()) {
      types.add(aggregate.type().id());
      nullable.add(aggregate.nullable());
    }
    assertEquals(
        List.of(
            LogicalTypeId.INT128,
            LogicalTypeId.DOUBLE,
            LogicalTypeId.DATE,
            LogicalTypeId.STRING,
            LogicalTypeId.INT64),
        types);
    assertEquals(List.of(true, true, true, true, false), nullable);
    AggregateFunctionExpression distinct =
        (AggregateFunctionExpression)
            projection(bind("MATCH (p:Person) RETURN MIN(DISTINCT p.ID > 1)"))
                .aggregateExpressions()
                .get(0);
    assertTrue(distinct.distinct());
    assertEquals(LogicalTypeId.BOOL, distinct.type().id());
    assertFalse(
        projection(bind("MATCH (p:Person) RETURN COUNT(*)"))
            .aggregateExpressions()
            .get(0)
            .nullable());
  }

  /** Scenario "No native overload": the native argument-mismatch message. */
  @Test
  void sumOverStringAndMinOverNodeFailWithTheNativeMismatchMessage() {
    BinderException sum =
        assertThrows(BinderException.class, () -> bind("MATCH (p:Person) RETURN SUM(p.firstName)"));
    assertTrue(
        sum.getMessage()
            .startsWith(
                "Binder exception: Function SUM did not receive correct arguments:\n"
                    + "Actual:   (STRING)\n"
                    + "Expected: DISTINCT (INT128) -> INT128\n"),
        sum.getMessage());
    BinderException min =
        assertThrows(BinderException.class, () -> bind("MATCH (p:Person) RETURN MIN(p)"));
    assertTrue(
        min.getMessage()
            .startsWith(
                "Binder exception: Function MIN did not receive correct arguments:\n"
                    + "Actual:   (NODE)\n"),
        min.getMessage());
  }

  /** Scenario "Native overload over a type that is not QUERY": the unsupported-types diagnostic. */
  @Test
  void sumAndMinOverATypeThatIsNotQueryFailWithUnsupportedTypes() {
    // POINTER is a catalog-only type: its MIN and MAX overloads stay unimplemented (UUID, by
    // contrast, is a query type).
    CatalogSnapshot base =
        new TestCatalog()
            .node(
                "Person",
                "ID",
                TestCatalog.property("ID", LogicalTypeId.INT64),
                TestCatalog.property("token", LogicalTypeId.INT64))
            .rel("knows", "Person", "Person")
            .build();
    CatalogSnapshot catalog =
        InMemoryTables.withPropertyType(
            base, "Person", "token", LogicalType.of(LogicalTypeId.POINTER));
    for (String query :
        List.of(
            "MATCH (p:Person) RETURN MIN(p.token)",
            "MATCH (p:Person) RETURN MAX(DISTINCT p.token)",
            "MATCH (p:Person)-[k:knows]->(q:Person) RETURN MIN(q.token)")) {
      UnsupportedFeatureException failure =
          assertThrows(
              UnsupportedFeatureException.class,
              () ->
                  Binder.bind(
                      BinderFixtures.parse(query), catalog, REGISTRY, TestConstants.evaluator()),
              query);
      assertEquals("LBJ-binder-unsupported-types", failure.diagnosticId(), query);
    }
  }

  @Test
  void distinctOrderingAndRowCounts() throws IOException {
    BoundProjectionBody q5 = projection(benchmark(5));
    assertTrue(q5.distinct());
    assertEquals(2, q5.projectionExpressions().size());
    assertEquals(OptionalLong.of(10), q5.limit());
    assertEquals(OptionalLong.empty(), q5.skip());
    BoundProjectionBody q11 = projection(benchmark(11));
    assertEquals(List.of(false), q11.ascending());
    assertEquals(q11.aggregateExpressions().get(0), q11.orderByExpressions().get(0));
    assertEquals("num_e", q11.orderByExpressions().get(0).alias());
    assertEquals(OptionalLong.of(1), q11.limit());
    BoundProjectionBody q17 = projection(benchmark(17));
    assertEquals(
        "COUNT_STAR",
        ((AggregateFunctionExpression) q17.orderByExpressions().get(0)).overload().name());
    assertEquals(List.of(false), q17.ascending());
    assertEquals(OptionalLong.of(1), q17.limit());
    assertEquals(OptionalLong.empty(), q17.skip());
    BoundProjectionBody skip = projection(bind("MATCH (p:Person) RETURN p.ID SKIP 5 LIMIT 3"));
    assertEquals(OptionalLong.of(5), skip.skip());
    assertEquals(OptionalLong.of(3), skip.limit());
  }

  @Test
  void listFunctionsAddedByV0221BindOverListsOnly() {
    for (String name : List.of("LIST_MIN", "LIST_MAX", "LIST_SORT")) {
      bind("MATCH (p:Person) RETURN " + name + "([p.ID])");
      assertThrows(
          BinderException.class, () -> bind("MATCH (p:Person) RETURN " + name + "(p.ID)"), name);
    }
  }

  @Test
  void orderByAfterAggregationOrDistinctSeesAliasedItemsByTheirText() {
    BoundProjectionBody distinct =
        projection(bind("MATCH (a:Person) RETURN DISTINCT a.firstName AS n ORDER BY a.firstName"));
    assertEquals(distinct.projectionExpressions().get(0), distinct.orderByExpressions().get(0));
    BoundProjectionBody counted =
        projection(bind("MATCH (a:Person) RETURN COUNT(*) AS c ORDER BY COUNT(*)"));
    assertEquals(counted.aggregateExpressions().size(), 1);
    assertEquals(counted.projectionExpressions().get(0), counted.orderByExpressions().get(0));
    // A key written as an item's expression is that item, before p resolves to the alias of
    // COUNT(*); native bound p to the aggregate and failed the property lookup.
    BoundProjectionBody shadowed =
        projection(
            bind("MATCH (p:Person) RETURN p.firstName AS x, COUNT(*) AS p ORDER BY p.firstName"));
    assertEquals(shadowed.projectionExpressions().get(0), shadowed.orderByExpressions().get(0));
    // A bare name is the alias first, though an item is written as that name.
    BoundProjectionBody aliased =
        projection(bind("UNWIND [3, 1, 2] AS x RETURN x AS y, -x AS x ORDER BY x"));
    assertEquals(aliased.projectionExpressions().get(1), aliased.orderByExpressions().get(0));
  }

  @Test
  void statementResultsCarryNativeColumns() throws IOException {
    List<BoundStatementResult.Column> q1 = benchmark(1).statementResult().columns();
    assertEquals(
        List.of("p.firstName", "p.lastName"),
        q1.stream().map(BoundStatementResult.Column::name).toList());
    assertEquals(LogicalType.STRING, q1.get(0).type());
    assertTrue(q1.get(0).nullable());
    List<BoundStatementResult.Column> q22 = benchmark(22).statementResult().columns();
    assertEquals(1, q22.size());
    assertEquals("has_reply_comment", q22.get(0).name());
    assertEquals(LogicalType.BOOL, q22.get(0).type());
    BoundStatementResult.Column star =
        bind("MATCH (p:Person) RETURN COUNT(*)").statementResult().columns().get(0);
    assertEquals("COUNT_STAR()", star.name());
    assertEquals(LogicalType.INT64, star.type());
    assertFalse(star.nullable());
  }

  /** Native capture: the ID rewrite binds a pattern to its internal-ID property. */
  @Test
  void idBindsAPatternToItsInternalIdProperty() {
    BoundRegularQuery query = bind("MATCH (a:Person) RETURN id(a)");
    PropertyExpression id = (PropertyExpression) projection(query).projectionExpressions().get(0);
    assertTrue(id.isInternalId());
    assertEquals(LogicalType.of(LogicalTypeId.INTERNAL_ID), id.type());
    assertFalse(id.nullable());
    assertEquals("a._ID", id.render());
    BoundStatementResult.Column column = query.statementResult().columns().get(0);
    assertEquals("a._ID", column.name());
    assertEquals(LogicalType.of(LogicalTypeId.INTERNAL_ID), column.type());

    PropertyExpression aliased =
        (PropertyExpression)
            projection(bind("MATCH (a:Person) RETURN id(a) AS x")).projectionExpressions().get(0);
    assertEquals("x", aliased.render());
    NodeExpression node =
        match(bind("MATCH (a:Person) RETURN id(a) AS x"))
            .collection()
            .graphs()
            .get(0)
            .nodes()
            .get(0);
    assertNull(node.internalId().alias(), "the alias must not leak into the pattern");
  }

  @Test
  void idBindsARelationshipToItsInternalIdProperty() {
    BoundRegularQuery query = bind("MATCH (a:Person)-[r:knows]->(b:Person) RETURN id(r)");
    RelExpression rel = match(query).collection().graphs().get(0).rels().get(0);
    PropertyExpression id = (PropertyExpression) projection(query).projectionExpressions().get(0);
    assertTrue(id.isInternalId());
    assertEquals(rel.internalId(), id);
    assertEquals("r._ID", query.statementResult().columns().get(0).name());
    assertEquals(LogicalType.of(LogicalTypeId.INTERNAL_ID), id.type());
  }

  @Test
  void idTakesPartInNativeComparisonMatching() {
    BoundRegularQuery query =
        bind("MATCH (a:Person)-[:knows]->(b:Person) WHERE id(a) <> id(b) RETURN count(*)");
    ScalarFunctionExpression comparison =
        (ScalarFunctionExpression) match(query).predicate().orElseThrow();
    assertEquals(ExpressionType.NOT_EQUALS, comparison.expressionType());
    assertEquals("NOT_EQUALS(_0_a._ID,_2_b._ID)", comparison.uniqueName());
    for (BoundExpression child : comparison.children()) {
      PropertyExpression id = (PropertyExpression) child;
      assertTrue(id.isInternalId());
      assertEquals(LogicalType.of(LogicalTypeId.INTERNAL_ID), id.type());
    }
  }

  @Test
  void idUsesTheNativeRewriteMismatchMessageAndCallSpan() {
    String[] queries = {"MATCH (a:Person) RETURN id(1)", "MATCH (a:Person) RETURN id(a, a)"};
    String[] actual = {"(INT64)", "(NODE,NODE)"};
    for (int i = 0; i < queries.length; i++) {
      String query = queries[i];
      String actualTypes = actual[i];
      BinderException failure = assertThrows(BinderException.class, () -> bind(query), query);
      assertEquals(
          "Binder exception: Function ID did not receive correct arguments:\n"
              + "Actual:   "
              + actualTypes
              + "\n"
              + "Expected: (NODE)\n"
              + "          (REL)\n"
              + "          (STRUCT)\n"
              + "\n",
          failure.getMessage(),
          query);
      int offset = query.indexOf(query.contains("id(1)") ? "id(1)" : "id(a, a)");
      assertEquals(offset, failure.span().startOffset(), query);
    }
  }

  @Test
  void idBindsItsChildrenBeforeTheOverloadMatch() {
    BinderException failure =
        assertThrows(BinderException.class, () -> bind("MATCH (a:Person) RETURN id(x)"));
    assertEquals("Binder exception: Variable x is not in scope.", failure.getMessage());
    // Native capture: the ORDER BY after an aggregation resets the scope, so the child fails.
    BinderException orderBy =
        assertThrows(
            BinderException.class,
            () -> bind("MATCH (a:Person) RETURN count(*) AS c ORDER BY id(a)"));
    assertEquals("Binder exception: Variable a is not in scope.", orderBy.getMessage());
  }

  @Test
  void otherRewriteFunctionsStayUnsupported() {
    for (String name : List.of("start_node(a)")) {
      UnsupportedFeatureException failure =
          assertThrows(
              UnsupportedFeatureException.class,
              () -> bind("MATCH (a:Person) RETURN " + name),
              name);
      assertEquals("LBJ-function-unsupported-builtin", failure.diagnosticId(), name);
    }
  }

  @Test
  void dependenciesRejectAnotherCatalogOrRegistry() {
    BindingDependencies dependencies = bind("MATCH (p:Person) RETURN p.ID").dependencies();
    dependencies.requireCompatible(TestSchemas.benchmark(), REGISTRY.version());
    dependencies.requireCompatible(TestSchemas.benchmark(), FunctionRegistry.builtIn().version());
    StaleBindingException catalog =
        assertThrows(
            StaleBindingException.class,
            () ->
                dependencies.requireCompatible(
                    new TestCatalog()
                        .node("Person", "ID", TestCatalog.property("ID", LogicalTypeId.INT64))
                        .build(),
                    REGISTRY.version()));
    assertEquals("LBJ-binder-stale-binding", catalog.diagnosticId());
    BindingDependencies otherRegistry =
        new BindingDependencies(dependencies.catalogVersion(), "another-registry");
    assertThrows(
        StaleBindingException.class,
        () -> otherRegistry.requireCompatible(TestSchemas.benchmark(), REGISTRY.version()));
  }

  /**
   * A constant empty needle is decided at bind time: {@code x CONTAINS ''} binds as {@code
   * IS_NOT_NULL(x) OR NULL}, true for a non-null and null for a null {@code x}, keeping the call's
   * unique name, nullability and column name. A parameter needle and a non-empty literal stay
   * calls; a constant haystack folds.
   */
  @Test
  void aConstantEmptyNeedleBindsAsANullPreservingTest() {
    BoundRegularQuery query =
        bind(
            "MATCH (p:Person) RETURN p.firstName CONTAINS '', p.firstName CONTAINS \"\" AS e,"
                + " p.firstName CONTAINS 'a', NOT p.firstName CONTAINS ''");
    List<BoundExpression> items = projection(query).projectionExpressions();
    ScalarFunctionExpression empty = assertInstanceOf(ScalarFunctionExpression.class, items.get(0));
    assertEquals(ExpressionType.OR, empty.expressionType());

    assertEquals("CONTAINS(p.firstName,)", empty.render());
    assertEquals(LogicalType.BOOL, empty.type());
    ScalarFunctionExpression notNull =
        assertInstanceOf(ScalarFunctionExpression.class, empty.children().get(0));
    assertEquals(ExpressionType.IS_NOT_NULL, notNull.expressionType());
    assertInstanceOf(PropertyExpression.class, notNull.children().get(0));
    LiteralExpression unknown = assertInstanceOf(LiteralExpression.class, empty.children().get(1));
    assertTrue(unknown.isNull());
    assertEquals(LogicalType.BOOL, unknown.type());
    // The call's unique name, whose needle ID the null literal reuses: no ID is consumed.
    assertEquals("CONTAINS(_0_p.firstName," + unknown.uniqueName() + ")", empty.uniqueName());
    assertEquals(ExpressionType.OR, items.get(1).expressionType());
    assertEquals("e", items.get(1).render());
    assertEquals(
        ScalarImplementation.CONTAINS,
        ((ScalarFunctionExpression) items.get(2)).overload().scalarImplementation());
    ScalarFunctionExpression negated = (ScalarFunctionExpression) items.get(3);
    assertEquals(ExpressionType.NOT, negated.expressionType());
    assertEquals("NOT(CONTAINS(p.firstName,))", negated.render());
    assertEquals(
        List.of(
            "CONTAINS(p.firstName,)",
            "e",
            "CONTAINS(p.firstName,a)",
            "NOT(CONTAINS(p.firstName,))"),
        query.statementResult().columns().stream().map(BoundStatementResult.Column::name).toList());
    // A filter predicate takes the same form.
    BoundExpression where =
        match(bind("MATCH (p:Person) WHERE p.firstName CONTAINS '' RETURN p.ID"))
            .predicate()
            .orElseThrow();
    assertEquals(ExpressionType.OR, where.expressionType());
    // A constant haystack folds to the literal.
    BoundExpression folded =
        projection(bind("RETURN 'abc' CONTAINS '' AS f")).projectionExpressions().get(0);
    assertEquals(
        new BoundValue.BooleanValue(true),
        assertInstanceOf(LiteralExpression.class, folded).value());
  }
}
