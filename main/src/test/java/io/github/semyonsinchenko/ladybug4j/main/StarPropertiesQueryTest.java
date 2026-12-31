package io.github.semyonsinchenko.ladybug4j.main;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryQueries;
import io.github.semyonsinchenko.ladybug4j.main.planner.InMemoryStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.testing.InMemoryStorage;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Property star {@code a.*}, one-argument {@code PROPERTIES}, {@code OFFSET} and {@code ROWID}, and
 * the pattern comprehension diagnostic. The schema and data are those the change's design checked
 * on native {@code v0.22.1}: {@code Person(name STRING, age INT64)} with Alice 30 and Bob null,
 * {@code City(id INT64, label STRING)} with 1 X, and {@code Knows(Person -> Person, since INT64)}
 * with Alice to Bob 2020. Column names, types and values are native's; every mode and worker count
 * must agree.
 */
@Timeout(600)
class StarPropertiesQueryTest {

  private static final List<CodegenOptions.Mode> MODES =
      List.of(
          CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER, CodegenOptions.Mode.ADAPTIVE);

  private static final InMemoryStorage STORAGE = storage();
  private static final PlannerStatistics STATISTICS = InMemoryStatistics.of(STORAGE);

  private static InMemoryStorage storage() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "Person",
                "name",
                property("name", LogicalTypeId.STRING),
                property("age", LogicalTypeId.INT64))
            .node(
                "City",
                "id",
                property("id", LogicalTypeId.INT64),
                property("label", LogicalTypeId.STRING))
            .rel("Knows", "Person", "Person", property("since", LogicalTypeId.INT64))
            .build();
    InMemoryTables.Builder builder = InMemoryTables.builder(catalog);
    builder
        .column("Person", "name", "Alice", "Bob")
        .column("Person", "age", 30L, null)
        .column("City", "id", 1L)
        .column("City", "label", "X")
        .edge("Knows", 0, 1, 2020L);
    return InMemoryStorage.of(builder.build());
  }

  /** Asserts the column names, and the rows in order, of every mode and worker count. */
  private static void assertResult(String query, List<String> columns, List<String> expected) {
    for (CodegenOptions.Mode mode : MODES) {
      for (int threads : new int[] {1, 4}) {
        // Twice over one statement, so the adaptive mode also runs its compiled stage.
        List<InMemoryQueries.Outcome> runs =
            InMemoryQueries.executeRepeatedly(
                STORAGE,
                STATISTICS,
                query,
                QueryParameters.empty().toParameterValues(),
                ExecutionOptions.withThreads(threads),
                CodegenOptions.defaults().withMode(mode).withAdaptiveTimeBudget(Duration.ZERO),
                2);
        for (int run = 0; run < runs.size(); run++) {
          String context = query + " " + mode + " threads " + threads + " run " + run;
          assertEquals(columns, runs.get(run).plan().columnNames(), context);
          List<String> rows = new ArrayList<>();
          for (List<Object> row : runs.get(run).rows()) {
            rows.add(row.toString());
          }
          assertEquals(expected, rows, context);
        }
      }
    }
  }

  private static String bindingError(String query) {
    return assertThrows(BinderException.class, () -> InMemoryQueries.plan(STORAGE, query))
        .getMessage();
  }

  @Test
  void aPatternStarExpandsToItsPropertiesWithoutTheInternalId() {
    assertResult(
        "MATCH (a:Person) RETURN a.* ORDER BY a.name",
        List.of("a.name", "a.age"),
        List.of("[Alice, 30]", "[Bob, null]"));
    assertResult(
        "MATCH (a) RETURN a.* ORDER BY a.name, a.id",
        List.of("a.name", "a.age", "a.id", "a.label"),
        List.of("[Alice, 30, null, null]", "[Bob, null, null, null]", "[null, null, 1, X]"));
    assertResult(
        "MATCH (a:Person)-[r]->(b) RETURN r.*, b.*",
        List.of("r.since", "b.name", "b.age", "b.id", "b.label"),
        List.of("[2020, Bob, null, null, null]"));
    assertResult(
        "MATCH (a:Person)-[r]-(b) RETURN r.*", List.of("r.since"), List.of("[2020]", "[2020]"));
  }

  @Test
  void aStarExpandsInPlaceAndIgnoresItsAlias() {
    assertResult(
        "MATCH (a:Person) RETURN a.*, a.name AS n ORDER BY n",
        List.of("a.name", "a.age", "n"),
        List.of("[Alice, 30, Alice]", "[Bob, null, Bob]"));
    assertResult(
        "MATCH (a:Person) RETURN DISTINCT a.* ORDER BY a.name",
        List.of("a.name", "a.age"),
        List.of("[Alice, 30]", "[Bob, null]"));
    assertResult(
        "MATCH (a:Person) RETURN count(*), a.* ORDER BY a.name",
        List.of("COUNT_STAR()", "a.name", "a.age"),
        List.of("[1, Alice, 30]", "[1, Bob, null]"));
    assertResult(
        "MATCH (a:Person) RETURN a.* AS x ORDER BY a.name",
        List.of("a.name", "a.age"),
        List.of("[Alice, 30]", "[Bob, null]"));
  }

  @Test
  void aStructStarExtractsEveryField() {
    assertResult(
        "WITH {x: 1, y: 'b'} AS s RETURN s.*",
        List.of("STRUCT_EXTRACT(s,x)", "STRUCT_EXTRACT(s,y)"),
        List.of("[1, b]"));
  }

  @Test
  void aStarOutsideAProjectionListOrOverAnotherValueFailsAsNativeDoes() {
    assertTrue(
        bindingError("MATCH (a:Person) WITH a.* RETURN 1")
            .contains("Expression in WITH must be aliased (use AS)."));
    assertTrue(
        bindingError("WITH 1 AS one RETURN one.*")
            .contains("Cannot bind property for expression one with type LITERAL."));
    assertTrue(
        bindingError("MATCH (a:Person) RETURN a.name.*")
            .contains("Cannot bind property for expression a.name with type PROPERTY."));
    assertTrue(
        bindingError("MATCH (a:Person) WHERE a.* IS NULL RETURN a")
            .contains("Cannot bind a.* as a single property expression."));
  }

  @Test
  void propertiesOfAValueIsAStructOfItsNonInternalFields() {
    assertResult(
        "MATCH (a:Person) RETURN properties(a) ORDER BY a.name",
        List.of("PROPERTIES(a)"),
        List.of("[Struct[fields=[Alice, 30]]]", "[Struct[fields=[Bob, null]]]"));
    assertResult(
        "MATCH ()-[r]->() RETURN properties(r)",
        List.of("PROPERTIES(r)"),
        List.of("[Struct[fields=[2020]]]"));
    assertResult(
        "RETURN properties({x: 1, y: 'b'})",
        List.of("PROPERTIES(STRUCT_PACK(1,b))"),
        List.of("[Struct[fields=[1, b]]]"));
    assertResult(
        "MATCH (a:Person) RETURN properties(a).name ORDER BY a.name",
        List.of("STRUCT_EXTRACT(PROPERTIES(a),name)"),
        List.of("[Alice]", "[Bob]"));
    assertResult(
        "MATCH (a:Person) WITH properties(a) AS p RETURN p.* ORDER BY p.name",
        List.of("STRUCT_EXTRACT(p,name)", "STRUCT_EXTRACT(p,age)"),
        List.of("[Alice, 30]", "[Bob, null]"));
  }

  @Test
  void propertiesOfANullValueIsNull() {
    assertResult(
        "OPTIONAL MATCH (a:Person {name: 'Zed'}) RETURN properties(a)",
        List.of("PROPERTIES(a)"),
        List.of("[null]"));
  }

  @Test
  void propertiesKeepsNativesArgumentErrors() {
    for (String query :
        List.of(
            "RETURN properties()",
            "MATCH (a:Person) RETURN properties(a, 'name')",
            "MATCH p = (a)-[r]->(b) RETURN properties(p)")) {
      assertTrue(
          bindingError(query).contains("Function PROPERTIES did not receive correct arguments"),
          query);
    }
    // Native crashes on an untyped NULL argument.
    UnsupportedFeatureException untyped =
        assertThrows(
            UnsupportedFeatureException.class,
            () -> InMemoryQueries.plan(STORAGE, "RETURN properties(NULL)"));
    assertEquals("LBJ-function-unsupported-builtin", untyped.diagnosticId());
  }

  @Test
  void offsetAndRowIdReadTheInternalIdOffset() {
    assertResult(
        "MATCH (a:Person) RETURN offset(id(a)) ORDER BY a.name",
        List.of("OFFSET(a._ID)"),
        List.of("[0]", "[1]"));
    assertResult("MATCH ()-[r]->() RETURN offset(id(r))", List.of("OFFSET(r._ID)"), List.of("[0]"));
    assertResult(
        "MATCH (a:Person) RETURN a.rowid, rowid(a) ORDER BY a.name",
        List.of("a.rowid", "OFFSET(a._ID)"),
        List.of("[0, 0]", "[1, 1]"));
    assertResult("RETURN offset(NULL)", List.of("OFFSET()"), List.of("[null]"));
    assertTrue(
        bindingError("RETURN offset(1)")
            .contains("Function OFFSET did not receive correct arguments"));
  }

  @Test
  void aFailingListLiteralShapedLikeAPatternComprehensionIsUnsupported() {
    UnsupportedFeatureException failure =
        assertThrows(
            UnsupportedFeatureException.class,
            () -> InMemoryQueries.plan(STORAGE, "MATCH (a:Person) RETURN [(a)-->(b) | b.name]"));
    assertEquals("LBJ-binder-unsupported-expressions", failure.diagnosticId());
    assertTrue(failure.getMessage().contains("pattern comprehension"), failure.getMessage());
    // A list literal of the same shape that binds is ordinary arithmetic and bitwise OR.
    assertResult(
        "RETURN [(1)--(2) | 4]",
        List.of("LIST_CREATION(BITWISE_OR(-(1,NEGATE(2)),4))"),
        List.of("[[7]]"));
  }
}
