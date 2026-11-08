package io.github.semyonsinchenko.ladybug4j.main.binder;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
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
 * Change 114 design D3: path values, recursive relationship values, path functions, graph lists and
 * quantifiers bind with complete native types over an in-memory catalog, and the uses the tranche
 * does not take fail before planning with their stable diagnostics.
 */
class PathValueBinderTest {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();

  private static final List<String> P_FIELDS =
      List.of("_ID", "_LABEL", "id", "name", "age", "tags");
  private static final List<String> KNOWS_FIELDS =
      List.of("_SRC", "_DST", "_LABEL", "_ID", "since", "w");

  /**
   * {@code P} and {@code Q} nodes, {@code M} whose {@code name} is INT64, {@code KNOWS} P to P,
   * {@code LIKES} P to Q and {@code LIKED} Q to P, {@code OWNS} P to M, and a one-direction {@code
   * FWD}.
   */
  private static CatalogSnapshot catalog() {
    CatalogSnapshot base =
        new TestCatalog()
            .node(
                "P",
                "id",
                property("id", LogicalTypeId.INT64),
                property("name", LogicalTypeId.STRING),
                property("age", LogicalTypeId.INT64),
                property("tags", LogicalTypeId.STRING))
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
            .rel(
                "KNOWS",
                "P",
                "P",
                property("since", LogicalTypeId.DATE),
                property("w", LogicalTypeId.INT64))
            .rel("LIKES", "P", "Q", property("w", LogicalTypeId.INT64))
            .rel("LIKED", "Q", "P", property("at", LogicalTypeId.DATE))
            .rel("OWNS", "P", "M")
            .build();
    return InMemoryTables.withPropertyType(base, "P", "tags", LogicalType.list(LogicalType.STRING));
  }

  private static BoundRegularQuery bind(String query) {
    return (BoundRegularQuery)
        Binder.bind(BinderFixtures.parse(query), catalog(), REGISTRY, TestConstants.evaluator());
  }

  private static LogicalType column(String query, int index) {
    return bind(query).statementResult().columns().get(index).type();
  }

  private static String columnName(String query, int index) {
    return bind(query).statementResult().columns().get(index).name();
  }

  private static UnsupportedFeatureException unsupported(String query, String diagnostic) {
    UnsupportedFeatureException failure =
        assertThrows(UnsupportedFeatureException.class, () -> bind(query), query);
    assertEquals(diagnostic, failure.diagnosticId(), query + ": " + failure.getMessage());
    return failure;
  }

  private static List<String> fields(LogicalType type) {
    List<String> names = new ArrayList<>();
    for (LogicalType.StructField field :
        ((LogicalType.StructTypeInfo) type.extraTypeInfo()).fields()) {
      names.add(field.name());
    }
    return names;
  }

  private static LogicalType field(LogicalType type, String name) {
    for (LogicalType.StructField field :
        ((LogicalType.StructTypeInfo) type.extraTypeInfo()).fields()) {
      if (field.name().equals(name)) {
        return field.type();
      }
    }
    throw new AssertionError(name + " in " + type);
  }

  private static LogicalType element(LogicalType list) {
    return ((LogicalType.ListTypeInfo) list.extraTypeInfo()).child();
  }

  private static LogicalType nodes(LogicalType path) {
    return element(field(path, "_NODES"));
  }

  private static LogicalType rels(LogicalType path) {
    return element(field(path, "_RELS"));
  }

  @Test
  void recursiveRelationshipType() {
    LogicalType type = column("MATCH (a:P)-[e:KNOWS*1..2]->(b:P) RETURN e", 0);
    assertEquals(LogicalTypeId.RECURSIVE_REL, type.id());
    assertEquals(List.of("_NODES", "_RELS"), fields(type));
    assertEquals(LogicalTypeId.NODE, nodes(type).id());
    assertEquals(P_FIELDS, fields(nodes(type)));
    assertEquals(LogicalType.list(LogicalType.STRING), field(nodes(type), "tags"));
    assertEquals(LogicalTypeId.REL, rels(type).id());
    assertEquals(KNOWS_FIELDS, fields(rels(type)));
    assertEquals(LogicalType.DATE, field(rels(type), "since"));
  }

  @Test
  void variableLengthPathTypeIsTheFieldUnionInFirstSeenOrder() {
    LogicalType type = column("MATCH p = (a:P)-[:LIKES|LIKED*1..2]->(b:Q) RETURN p", 0);
    assertEquals(
        List.of("_ID", "_LABEL", "id", "name", "age", "tags", "born"), fields(nodes(type)));
    assertEquals(LogicalType.DATE, field(nodes(type), "born"));
    assertEquals(List.of("_SRC", "_DST", "_LABEL", "_ID", "w", "at"), fields(rels(type)));
  }

  @Test
  void fixedAndMultiSegmentPaths() {
    LogicalType fixed = column("MATCH p = (a:P)-[r:KNOWS]->(b:P) RETURN p", 0);
    assertEquals(P_FIELDS, fields(nodes(fixed)));
    assertEquals(KNOWS_FIELDS, fields(rels(fixed)));
    assertEquals("p", columnName("MATCH p = (a:P)-[r:KNOWS]->(b:P) RETURN p", 0));
    String multi = "MATCH p = (a:P)-[:KNOWS]->(b:P)-[:LIKES*1..2]->(c:Q) RETURN p";
    LogicalType type = column(multi, 0);
    assertEquals("p", columnName(multi, 0));
    assertTrue(
        fields(nodes(type)).containsAll(List.of("age", "born")), fields(nodes(type)).toString());
    assertEquals(List.of("_SRC", "_DST", "_LABEL", "_ID", "since", "w"), fields(rels(type)));
  }

  @Test
  void conflictingFieldTypesFailOnlyWhenTheValueIsUsed() {
    UnsupportedFeatureException failure =
        unsupported("MATCH p = (a:P)-[:OWNS]->(b:M) RETURN p", "LBJ-binder-unsupported-types");
    assertTrue(
        failure.getMessage().contains("path p declares field name as STRING and INT64"),
        failure.getMessage());
    assertEquals(LogicalType.INT64, column("MATCH p = (a:P)-[:OWNS]->(b:M) RETURN length(p)", 0));
  }

  @Test
  void projectionListsRestrictTheElementValues() {
    LogicalType type =
        column(
            "MATCH (a:P)-[e:KNOWS*1..2 (r, n | WHERE n.age > 1 | {r.w}, {n.name})]->(b:P)"
                + " RETURN e",
            0);
    assertEquals(List.of("_ID", "_LABEL", "name"), fields(nodes(type)));
    assertEquals(List.of("_SRC", "_DST", "_LABEL", "_ID", "w"), fields(rels(type)));
    LogicalType bare =
        column("MATCH (a:P)-[e:KNOWS*1..2 (r, n | WHERE true | {}, {})]->(b:P) RETURN e", 0);
    assertEquals(List.of("_ID", "_LABEL"), fields(nodes(bare)));
    assertEquals(List.of("_SRC", "_DST", "_LABEL", "_ID"), fields(rels(bare)));
    BinderException item =
        assertThrows(
            BinderException.class,
            () -> bind("MATCH (a:P)-[e:KNOWS*1..2 (r, n | WHERE true | {1}, {})]->(b:P) RETURN e"));
    assertEquals(
        "Binder exception: Unsupported projection item 1 on recursive rel.", item.getMessage());
  }

  @Test
  void undirectedPathValuesAreUnsupportedButTheirLengthBinds() {
    for (String query :
        List.of(
            "MATCH p = (a:P)-[:KNOWS*1..2]-(b:P) RETURN p",
            "MATCH (a:P)-[e:KNOWS*1..2]-(b:P) RETURN rels(e)")) {
      UnsupportedFeatureException failure = unsupported(query, "LBJ-binder-unsupported-types");
      assertTrue(failure.getMessage().contains("undirected pattern"), failure.getMessage());
    }
    assertEquals(
        LogicalType.INT64, column("MATCH p = (a:P)-[:KNOWS*1..2]-(b:P) RETURN length(p)", 0));
  }

  @Test
  void orderingByAPathKeepsNativesMessage() {
    BinderException failure =
        assertThrows(
            BinderException.class,
            () -> bind("MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN p ORDER BY p"));
    assertEquals(
        "Binder exception: Cannot order by p. Order by RECURSIVE_REL is not supported.",
        failure.getMessage());
  }

  @Test
  void pathFunctionTypesAndNames() {
    String query =
        "MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN nodes(p), rels(p), relationships(p),"
            + " is_trail(p), is_acyclic(p)";
    BoundRegularQuery bound = bind(query);
    LogicalType path = column("MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN p", 0);
    List<String> names = new ArrayList<>();
    for (var column : bound.statementResult().columns()) {
      names.add(column.name());
    }
    assertEquals(List.of("NODES(p)", "RELS(p)", "RELS(p)", "IS_TRAIL(p)", "IS_ACYCLIC(p)"), names);
    assertEquals(field(path, "_NODES"), bound.statementResult().columns().get(0).type());
    assertEquals(field(path, "_RELS"), bound.statementResult().columns().get(1).type());
    assertEquals(field(path, "_RELS"), bound.statementResult().columns().get(2).type());
    assertEquals(LogicalType.BOOL, bound.statementResult().columns().get(3).type());
    assertEquals(LogicalType.BOOL, bound.statementResult().columns().get(4).type());
  }

  @Test
  void pathFunctionOverANonPathKeepsNativesMismatch() {
    BinderException failure =
        assertThrows(BinderException.class, () -> bind("MATCH (n:P) RETURN nodes(n.tags)"));
    assertTrue(
        failure
            .getMessage()
            .startsWith("Binder exception: Function NODES did not receive correct arguments:"),
        failure.getMessage());
    assertTrue(failure.getMessage().contains("(STRING[])"), failure.getMessage());
    assertTrue(failure.getMessage().contains("(RECURSIVE_REL)"), failure.getMessage());
  }

  @Test
  void propertyListsOfGraphLists() {
    String query =
        "MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN properties(rels(p), 'w'),"
            + " properties(nodes(p), '_ID'), properties(nodes(p), 'NAME')";
    assertEquals(LogicalType.list(LogicalType.INT64), column(query, 0));
    assertEquals(LogicalType.list(LogicalType.INTERNAL_ID), column(query, 1));
    assertEquals(LogicalType.list(LogicalType.STRING), column(query, 2));
    BinderException unknown =
        assertThrows(
            BinderException.class,
            () -> bind("MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN properties(nodes(p), 'nope')"));
    assertEquals("Binder exception: Invalid property name: nope.", unknown.getMessage());
    unsupported("MATCH (a:P) RETURN properties(a)", "LBJ-function-unsupported-builtin");
  }

  @Test
  void elementsOfAPath() {
    String query =
        "MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN nodes(p)[1], size(rels(p)),"
            + " list_filter(rels(p), r -> r.w > 3)";
    LogicalType path = column("MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN p", 0);
    assertEquals(nodes(path), column(query, 0));
    assertEquals(LogicalType.INT64, column(query, 1));
    assertEquals(field(path, "_RELS"), column(query, 2));
  }

  @Test
  void graphListOperationsOutsideTheTrancheAreUnsupported() {
    for (String call : List.of("list_contains(nodes(p), a)", "list_concat(rels(p), rels(p))")) {
      unsupported(
          "MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN " + call, "LBJ-binder-unsupported-types");
    }
  }

  @Test
  void lambdaParameterAndElementFields() {
    String query =
        "MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN list_transform(rels(p), r -> r.w),"
            + " (nodes(p)[1])._ID";
    assertEquals(LogicalType.list(LogicalType.INT64), column(query, 0));
    assertEquals(LogicalType.INTERNAL_ID, column(query, 1));
  }

  @Test
  void keysComparisonsAndAggregatesOverPathsAreUnsupported() {
    String match = "MATCH p = (a:P)-[:KNOWS*1..2]->(b:P)";
    for (String query :
        List.of(
            match + " RETURN DISTINCT p",
            match + " RETURN p, count(*)",
            match + " WHERE nodes(p)[1] = nodes(p)[2] RETURN b.id",
            match + "-[t:KNOWS]->(c:P) WHERE all(r IN rels(p) WHERE r <> t) RETURN c.id",
            match + " RETURN count(p)",
            match + " RETURN count(nodes(p))",
            match + " RETURN count(nodes(p)[1])",
            match + " RETURN nodes(p), count(*)",
            "MATCH (a:P)-[e:KNOWS*1..2]->(b:P) RETURN count(e)")) {
      unsupported(query, "LBJ-binder-unsupported-types");
    }
  }

  @Test
  void graphValuesOutsideTheTrancheKeepTheirDiagnostics() {
    unsupported("MATCH (n:P) RETURN [n]", "LBJ-binder-unsupported-types");
    unsupported("MATCH (n:P) RETURN {a: n}", "LBJ-binder-unsupported-types");
    unsupported("MATCH (a:P)-[r:KNOWS]-(b:P) RETURN r", "LBJ-binder-unsupported-types");
    unsupported("MATCH (n:P) RETURN collect(n)", "LBJ-function-unsupported-builtin");
  }

  @Test
  void aRecursiveVariableHoldsIntermediateNodesOnly() {
    String query = "MATCH (a:P)-[e:KNOWS*1..1]->(b:P) RETURN nodes(e), size(rels(e))";
    LogicalType e = column("MATCH (a:P)-[e:KNOWS*1..1]->(b:P) RETURN e", 0);
    assertEquals(field(e, "_NODES"), column(query, 0));
    assertEquals(LogicalType.INT64, column(query, 1));
  }

  @Test
  void quantifiersOverScalarsAndPaths() {
    assertEquals(LogicalType.BOOL, column("RETURN all(x IN [1,2] WHERE x > 0)", 0));
    BoundRegularQuery filtered =
        bind(
            "MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) WHERE any(r IN rels(p) WHERE r.w > 3)"
                + " RETURN b.id");
    assertEquals(LogicalType.INT64, filtered.statementResult().columns().get(0).type());
    unsupported(
        "MATCH (n:P) RETURN all(x IN n.tags WHERE n.age > 1)",
        "LBJ-binder-unsupported-expressions");
  }

  @Test
  void costOfARecursiveRelationshipKeepsNativesMessage() {
    BinderException failure =
        assertThrows(
            BinderException.class, () -> bind("MATCH (a:P)-[e:KNOWS*1..2]->(b:P) RETURN cost(e)"));
    assertEquals("Binder exception: Cost function is not defined for e", failure.getMessage());
  }

  /** Native reaches an unchecked cast for a named path, so {@code cost(p)} is not offered. */
  @Test
  void costOfANamedPathIsAnUnsupportedBuiltin() {
    unsupported(
        "MATCH p = (a:P)-[e:KNOWS*1..2]->(b:P) RETURN cost(p)", "LBJ-function-unsupported-builtin");
  }

  @Test
  void startAndEndNodeAreUnsupportedBuiltins() {
    unsupported(
        "MATCH (a:P)-[r:KNOWS]->(b:P) RETURN start_node(r)", "LBJ-function-unsupported-builtin");
    unsupported(
        "MATCH (a:P)-[r:KNOWS]->(b:P) RETURN end_node(r)", "LBJ-function-unsupported-builtin");
  }

  /** The binder delta's path-value exclusion: MIN and MAX over a path or a graph list. */
  @Test
  void minAndMaxOverPathsAndGraphListsAreUnsupportedTypes() {
    for (String function : new String[] {"min", "max"}) {
      for (String argument : new String[] {"p", "nodes(p)", "rels(p)"}) {
        unsupported(
            "MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN " + function + "(" + argument + ")",
            "LBJ-binder-unsupported-types");
      }
    }
  }
}
