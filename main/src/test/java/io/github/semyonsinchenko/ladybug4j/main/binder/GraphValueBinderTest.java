package io.github.semyonsinchenko.ladybug4j.main.binder;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Change 113 design D2: node and relationship values bind with the complete native type, and the
 * tranche the change does not take fails at binding, after every native check.
 */
class GraphValueBinderTest {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();

  private static final LogicalType UUID = LogicalType.of(LogicalTypeId.UUID);

  private static CatalogSnapshot catalog() {
    CatalogSnapshot base =
        new TestCatalog()
            .node(
                "P",
                "id",
                property("id", LogicalTypeId.INT64),
                property("name", LogicalTypeId.STRING),
                property("age", LogicalTypeId.INT64),
                property("score", LogicalTypeId.INT32))
            .node(
                "Q",
                "id",
                property("id", LogicalTypeId.INT64),
                property("born", LogicalTypeId.DATE),
                property("name", LogicalTypeId.STRING))
            .node(
                "M",
                "id",
                property("id", LogicalTypeId.INT64),
                property("name", LogicalTypeId.INT64))
            // Test catalogs declare only decodable types; the unreadable property is retyped below.
            .node(
                "T",
                "id",
                property("id", LogicalTypeId.INT64),
                property("token", LogicalTypeId.INT64))
            .rel(
                "KNOWS",
                "P",
                "P",
                property("since", LogicalTypeId.DATE),
                property("w", LogicalTypeId.INT64))
            .rel("TAGGED", "P", "T")
            .build();
    return InMemoryTables.withPropertyType(base, "T", "token", UUID);
  }

  /** A benchmark-like {@code Person} whose {@code token} property is the catalog-only UUID. */
  private static CatalogSnapshot personCatalog() {
    CatalogSnapshot base =
        new TestCatalog()
            .node(
                "Person",
                "ID",
                property("ID", LogicalTypeId.INT64),
                property("firstName", LogicalTypeId.STRING),
                property("token", LogicalTypeId.INT64))
            .build();
    return InMemoryTables.withPropertyType(base, "Person", "token", UUID);
  }

  /**
   * Table IDs with gaps: nodes {@code A} 0, {@code B} 1, {@code C} 2; {@code R1} has table 3 and
   * group 4, {@code R2} table 5 and group 6.
   */
  private static CatalogSnapshot labelCatalog() {
    return new TestCatalog()
        .node("A", "id", property("id", LogicalTypeId.INT64))
        .node("B", "id", property("id", LogicalTypeId.INT64))
        .node("C", "id", property("id", LogicalTypeId.INT64))
        .rel("R1", "A", "A")
        .rel("R2", "A", "C")
        .build();
  }

  /** {@code LA.tags} and {@code LB.tags} have no common type; {@code U.u} holds a node member. */
  private static CatalogSnapshot oddPropertyCatalog() {
    CatalogSnapshot base =
        new TestCatalog()
            .node(
                "LA",
                "id",
                property("id", LogicalTypeId.INT64),
                property("tags", LogicalTypeId.INT64))
            .node(
                "LB",
                "id",
                property("id", LogicalTypeId.INT64),
                property("tags", LogicalTypeId.INT64))
            .node(
                "U", "id", property("id", LogicalTypeId.INT64), property("u", LogicalTypeId.INT64))
            .build();
    base = InMemoryTables.withPropertyType(base, "LA", "tags", LogicalType.list(LogicalType.INT64));
    base =
        InMemoryTables.withPropertyType(base, "LB", "tags", LogicalType.list(LogicalType.STRING));
    return InMemoryTables.withPropertyType(
        base,
        "U",
        "u",
        LogicalType.union(
            List.of(
                new LogicalType.StructField("a", LogicalType.INT64),
                new LogicalType.StructField("b", LogicalType.NODE))));
  }

  private static BoundRegularQuery bind(String query) {
    return bind(query, catalog());
  }

  private static BoundRegularQuery bind(String query, CatalogSnapshot catalog) {
    return (BoundRegularQuery)
        Binder.bind(BinderFixtures.parse(query), catalog, REGISTRY, TestConstants.evaluator());
  }

  private static UnsupportedFeatureException unsupportedType(
      String query, CatalogSnapshot catalog) {
    UnsupportedFeatureException failure =
        assertThrows(UnsupportedFeatureException.class, () -> bind(query, catalog), query);
    assertEquals("LBJ-binder-unsupported-types", failure.diagnosticId(), query);
    return failure;
  }

  private static void assertDetail(String expected, Exception failure) {
    assertTrue(failure.getMessage().contains(expected), failure.getMessage());
  }

  private static List<String> fieldNames(LogicalType type) {
    LogicalType.StructTypeInfo struct = (LogicalType.StructTypeInfo) type.extraTypeInfo();
    List<String> names = new ArrayList<>();
    for (LogicalType.StructField field : struct.fields()) {
      names.add(field.name());
    }
    return names;
  }

  private static LogicalType fieldType(LogicalType type, String name) {
    LogicalType.StructTypeInfo struct = (LogicalType.StructTypeInfo) type.extraTypeInfo();
    for (LogicalType.StructField field : struct.fields()) {
      if (field.name().equals(name)) {
        return field.type();
      }
    }
    throw new IllegalArgumentException(name + " is not a field of " + type);
  }

  private static LogicalType columnType(String query) {
    return bind(query).statementResult().columns().getFirst().type();
  }

  @Test
  void singleLabelNodeValueHasTheCompleteNativeType() {
    BoundRegularQuery bound = bind("MATCH (n:P) RETURN n");
    assertEquals("n", bound.statementResult().columns().getFirst().name());
    LogicalType type = bound.statementResult().columns().getFirst().type();
    assertEquals(LogicalTypeId.NODE, type.id());
    assertEquals(List.of("_ID", "_LABEL", "id", "name", "age", "score"), fieldNames(type));
    assertEquals(LogicalType.INTERNAL_ID, fieldType(type, "_ID"));
    assertEquals(LogicalType.STRING, fieldType(type, "_LABEL"));
    assertEquals(LogicalType.INT64, fieldType(type, "id"));
    assertEquals(LogicalTypeId.INT32, fieldType(type, "score").id());
  }

  @Test
  void multiLabelNodeValueUnionsPropertiesInTableOrder() {
    // P is declared first, so its lower table ID fixes the property order.
    LogicalType type = columnType("MATCH (n:Q:P) RETURN n");
    assertEquals(LogicalTypeId.NODE, type.id());
    assertEquals(List.of("_ID", "_LABEL", "id", "name", "age", "score", "born"), fieldNames(type));
  }

  @Test
  void relationshipValuePutsSourceDestinationLabelAndIdFirst() {
    BoundRegularQuery bound = bind("MATCH (a:P)-[r:KNOWS]->(b:P) RETURN r");
    LogicalType type = bound.statementResult().columns().getFirst().type();
    assertEquals(LogicalTypeId.REL, type.id());
    assertEquals(List.of("_SRC", "_DST", "_LABEL", "_ID", "since", "w"), fieldNames(type));
    for (String field : List.of("_SRC", "_DST", "_ID")) {
      assertEquals(LogicalType.INTERNAL_ID, fieldType(type, field), field);
    }
  }

  @Test
  void reversedWrittenDirectionKeepsTheStoredSourceAndDestination() {
    BoundRegularQuery bound = bind("MATCH (b:P)<-[r:KNOWS]-(a:P) RETURN r");
    RelExpression rel =
        assertInstanceOf(
            RelExpression.class, bound.statementResult().columns().getFirst().expression());
    assertTrue(rel.srcNodeName().endsWith("_a"), rel.srcNodeName());
    assertTrue(rel.dstNodeName().endsWith("_b"), rel.dstNodeName());
    assertEquals(List.of("_SRC", "_DST", "_LABEL", "_ID", "since", "w"), fieldNames(rel.type()));
  }

  @Test
  void aValueNextToItsPropertiesBindsBothColumns() {
    BoundRegularQuery bound = bind("MATCH (n:P) RETURN n.name, n AS m");
    assertEquals(
        List.of("n.name", "m"),
        bound.statementResult().columns().stream().map(c -> c.name()).toList());
    assertEquals(LogicalType.STRING, bound.statementResult().columns().get(0).type());
    assertEquals(LogicalTypeId.NODE, bound.statementResult().columns().get(1).type().id());
    BoundExpression first = bound.statementResult().columns().getFirst().expression();
    assertInstanceOf(BoundExpression.PropertyExpression.class, first);
  }

  /**
   * Native {@code LabelFunction::rewriteFunc} ({@code src/function/pattern/label_function.cpp}):
   * one table gives {@code createLiteralExpression(name)}, several give {@code LABEL(_ID, list)}
   * whose list literal is indexed by table ID with {@code ''} for absent IDs (relationship table
   * OIDs map to the group name). A literal's unique name is {@code _<id>_<Value::toString()>}
   * ({@code Binder::getUniqueExpressionName}), a list renders as {@code [a,b]}, and the function's
   * unique name is {@code LABEL(<child unique names>)}. Native binds the left node, the right node,
   * then the relationship, each spending its variable ID and then its label literal ID.
   */
  @Test
  void theLabelExpressionIsNativeLabelRewrite() {
    NodeExpression single =
        assertInstanceOf(
            NodeExpression.class,
            bind("MATCH (n:B) RETURN n", labelCatalog())
                .statementResult()
                .columns()
                .get(0)
                .expression());
    assertEquals("_0_n", single.uniqueName());
    BoundExpression.LiteralExpression literal =
        assertInstanceOf(BoundExpression.LiteralExpression.class, single.label());
    assertEquals("_1_B", literal.uniqueName());
    assertEquals(LogicalType.STRING, literal.type());
    assertEquals("B", literal.value().render());

    NodeExpression multi =
        assertInstanceOf(
            NodeExpression.class,
            bind("MATCH (n:C:A) RETURN n", labelCatalog())
                .statementResult()
                .columns()
                .get(0)
                .expression());
    assertLabelFunction(multi.label(), "_0_n._ID", "_1_[A,,C]", "[A,,C]");

    RelExpression rel =
        assertInstanceOf(
            RelExpression.class,
            bind("MATCH (a:A)-[r]->(b) RETURN r", labelCatalog())
                .statementResult()
                .columns()
                .get(0)
                .expression());
    assertEquals("_4_r", rel.uniqueName());
    assertLabelFunction(rel.label(), "_4_r._ID", "_5_[,,,R1,,R2]", "[,,,R1,,R2]");
  }

  private static void assertLabelFunction(
      BoundExpression label, String internalId, String listUniqueName, String list) {
    BoundExpression.ScalarFunctionExpression function =
        assertInstanceOf(BoundExpression.ScalarFunctionExpression.class, label);
    assertEquals("LABEL", function.overload().name());
    assertEquals(LogicalType.STRING, function.type());
    assertEquals("LABEL(" + internalId + "," + listUniqueName + ")", function.uniqueName());
    assertEquals(2, function.children().size());
    assertEquals(internalId, function.children().get(0).uniqueName());
    BoundExpression.LiteralExpression labels =
        assertInstanceOf(BoundExpression.LiteralExpression.class, function.children().get(1));
    assertEquals(listUniqueName, labels.uniqueName());
    assertEquals(LogicalType.list(LogicalType.STRING), labels.type());
    assertEquals(list, labels.value().render());
  }

  @Test
  void unreadableValuePropertyFailsNamingTheVariableAndType() {
    UnsupportedFeatureException failure =
        assertThrows(UnsupportedFeatureException.class, () -> bind("MATCH (t:T) RETURN t"));
    assertEquals("LBJ-binder-unsupported-types", failure.diagnosticId());
    assertDetail("t value used as projection: property token has unreadable type UUID", failure);
    // The property is still readable on its own.
    bind("MATCH (t:T) RETURN t.id");
  }

  @Test
  void personValueFailsOnItsUuidPropertyWhilePropertiesBind() {
    CatalogSnapshot people = personCatalog();
    UnsupportedFeatureException failure =
        assertThrows(
            UnsupportedFeatureException.class,
            () ->
                Binder.bind(
                    BinderFixtures.parse("MATCH (p:Person) RETURN p"),
                    people,
                    REGISTRY,
                    TestConstants.evaluator()));
    assertEquals("LBJ-binder-unsupported-types", failure.diagnosticId());
    assertDetail("p value used as projection: property token has unreadable type UUID", failure);
    Binder.bind(
        BinderFixtures.parse("MATCH (p:Person) RETURN p.firstName"),
        people,
        REGISTRY,
        TestConstants.evaluator());
  }

  @Test
  void aPropertyThatNeedsAPerTableCastFailsNamingIt() {
    UnsupportedFeatureException failure =
        assertThrows(UnsupportedFeatureException.class, () -> bind("MATCH (n:P:M) RETURN n"));
    assertEquals("LBJ-binder-unsupported-types", failure.diagnosticId());
    assertDetail(
        "n value used as projection: property name combines to STRING but table M declares"
            + " INT64, which would need a cast",
        failure);
  }

  @Test
  void aPropertyWithoutACommonTypeFails() {
    UnsupportedFeatureException failure =
        unsupportedType("MATCH (n:LA:LB) RETURN n", oddPropertyCatalog());
    assertDetail("n value used as projection: property tags has the type ANY", failure);
  }

  @Test
  void aStoredUnionWithANodeMemberFails() {
    CatalogSnapshot catalog = oddPropertyCatalog();
    assertDetail(
        "u value used as projection: property u has unreadable type",
        unsupportedType("MATCH (u:U) RETURN u", catalog));
    assertDetail(
        "graph value below another type", unsupportedType("MATCH (u:U) RETURN u", catalog));
    unsupportedType("MATCH (u:U) RETURN u.u", catalog);
    bind("MATCH (u:U) RETURN u.id", catalog);
  }

  /** Native binds {@code IS NOT NULL} over the value itself, so the value checks apply to it. */
  @Test
  void isNotNullOverAValueAppliesTheValueChecks() {
    bind("MATCH (n:P) WHERE n IS NOT NULL RETURN count(*)");
    bind("MATCH (a:P)-[r:KNOWS]->(b:P) WHERE r IS NOT NULL RETURN count(*)");
    assertDetail(
        "t value used as IS_NOT_NULL operand: property token has unreadable type UUID",
        unsupportedType("MATCH (t:T) WHERE t IS NOT NULL RETURN t.id", catalog()));
    assertDetail(
        "p value used as IS_NOT_NULL operand: property token has unreadable type UUID",
        unsupportedType(
            "MATCH (p:Person) WHERE p IS NOT NULL RETURN p.firstName", personCatalog()));
    assertDetail(
        "property name combines to STRING but table M declares INT64",
        unsupportedType("MATCH (n:P:M) WHERE n.id = 1 AND n IS NOT NULL RETURN n.id", catalog()));
    assertDetail(
        "t value used as IS_NOT_NULL operand: property token",
        unsupportedType("MATCH (t:T) RETURN t.id ORDER BY t IS NOT NULL", catalog()));
    assertDetail(
        "undirected relationship value r used as IS_NOT_NULL operand",
        unsupportedType("MATCH (a:P)-[r:KNOWS]-(b:P) WHERE r IS NOT NULL RETURN a.id", catalog()));
  }

  @Test
  void graphValuesInsideOtherValuesAndUndirectedValuesStayUnsupported() {
    assertDetail(
        "LIST_CREATION over NODE: [n]", unsupportedType("MATCH (n:P) RETURN [n]", catalog()));
    assertDetail("STRUCT_PACK over NODE", unsupportedType("MATCH (n:P) RETURN {a: n}", catalog()));
    // Native list_contains takes the element type for an empty list, so only the graph value
    // argument stops it; a non-empty INT64 list keeps native's comparison error.
    assertDetail(
        "LIST_CONTAINS over NODE",
        unsupportedType("MATCH (n:P) RETURN list_contains([], n)", catalog()));
    assertDetail(
        "Binder exception: Cannot compare INT64 and NODE in list_contains function.",
        assertThrows(
            BinderException.class, () -> bind("MATCH (n:P) RETURN list_contains([1], n)")));
    assertDetail(
        "undirected relationship value r used as projection",
        unsupportedType("MATCH (a:P)-[r:KNOWS]-(b:P) RETURN r", catalog()));
    UnsupportedFeatureException collect =
        assertThrows(
            UnsupportedFeatureException.class, () -> bind("MATCH (n:P) RETURN collect(n)"));
    assertEquals("LBJ-function-unsupported-builtin", collect.diagnosticId());
  }

  @Test
  void orderingAndAggregatingOverValuesKeepNativeBehavior() {
    BinderException order =
        assertThrows(BinderException.class, () -> bind("MATCH (n:P) RETURN n ORDER BY n"));
    assertTrue(
        order.getMessage().contains("Cannot order by n. Order by NODE is not supported."),
        order.getMessage());
    BinderException relOrder =
        assertThrows(
            BinderException.class, () -> bind("MATCH ()-[r:KNOWS]->() RETURN r ORDER BY r"));
    assertTrue(
        relOrder.getMessage().contains("Order by REL is not supported."), relOrder.getMessage());
    BinderException min =
        assertThrows(BinderException.class, () -> bind("MATCH (n:P) RETURN min(n)"));
    assertTrue(min.getMessage().contains("Actual:   (NODE)"), min.getMessage());
    BinderException max =
        assertThrows(BinderException.class, () -> bind("MATCH (n:P) RETURN max(n)"));
    assertTrue(max.getMessage().contains("Actual:   (NODE)"), max.getMessage());
    assertTrue(
        max.getMessage().startsWith("Binder exception: Function MAX did not receive correct"),
        max.getMessage());
  }

  @Test
  void userLabelFunctionsStayUnsupported() {
    for (String name : List.of("label(n)", "labels(n)")) {
      UnsupportedFeatureException failure =
          assertThrows(UnsupportedFeatureException.class, () -> bind("MATCH (n:P) RETURN " + name));
      assertEquals("LBJ-function-unsupported-builtin", failure.diagnosticId(), name);
    }
  }

  @Test
  void groupedAndDistinctValuesBindWithTheirCompleteType() {
    BoundRegularQuery grouped = bind("MATCH (a:P)-[:KNOWS]->(b:P) RETURN b, count(*)");
    assertEquals(2, grouped.statementResult().columns().size());
    LogicalType value = grouped.statementResult().columns().getFirst().type();
    assertEquals(LogicalTypeId.NODE, value.id());
    assertEquals(List.of("_ID", "_LABEL", "id", "name", "age", "score"), fieldNames(value));
    // Native augments the grouping keys with the value's internal ID.
    assertTrue(
        grouped
            .singleQueries()
            .get(0)
            .queryParts()
            .get(0)
            .projectionBody()
            .groupByExpressions()
            .stream()
            .anyMatch(e -> e.type().id() == LogicalTypeId.INTERNAL_ID));
    BoundRegularQuery distinct = bind("MATCH (a:P)-[:KNOWS]->(b:P) RETURN DISTINCT b");
    assertEquals(
        List.of("_ID", "_LABEL", "id", "name", "age", "score"),
        fieldNames(distinct.statementResult().columns().getFirst().type()));
  }
}
