package io.github.semyonsinchenko.ladybug4j.main.client;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.main.Connection;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.main.QueryResult;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures.MiniJson;
import io.github.semyonsinchenko.ladybug4j.main.pipeline.PipelineFixture;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatch;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.apache.arrow.vector.types.pojo.ArrowType;
import org.apache.arrow.vector.types.pojo.Field;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Change 113, 114 and 115 compatibility: node, relationship, path value and WITH queries over the
 * native {@code graph-values-db} return, row for row, the native {@code v0.22.1} shell text the
 * committed {@code -m csv} captures hold; the tranche the changes leave out fails before any batch.
 */
@Timeout(300)
class GraphValueCompatibilityTest {

  private static final Path ROOT = PipelineFixture.fixture("csr-scan");
  private static Database database;
  private static Connection connection;

  @BeforeAll
  static void open() {
    database = Database.open(ROOT.resolve("graph-values-db/graph-values-db"));
    connection = database.connect();
  }

  @AfterAll
  static void close() {
    connection.close();
    database.close();
  }

  private static Map<?, ?> manifest() {
    return (Map<?, ?>) MiniJson.parse(ROOT.resolve("graph-values-db/queries.json"));
  }

  private static Map<?, ?> capture(String label) {
    for (Object capture : (List<?>) manifest().get("captures")) {
      if (((Map<?, ?>) capture).get("label").equals(label)) {
        return (Map<?, ?>) capture;
      }
    }
    throw new IllegalArgumentException("no capture " + label);
  }

  /** Every row of {@code query} in native shell text, with the batch count. */
  private static List<List<String>> rows(String query, int[] batches) {
    return rows(connection, query, batches);
  }

  /** Every row of {@code query} through {@code through} in native shell text. */
  private static List<List<String>> rows(Connection through, String query, int[] batches) {
    List<List<String>> out = new ArrayList<>();
    try (QueryResult result = through.query(query)) {
      for (ResultBatch next = result.next(); next != null; next = result.next()) {
        try (ResultBatch batch = next) {
          batches[0]++;
          for (int row = 0; row < batch.rowCount(); row++) {
            List<String> values = new ArrayList<>();
            for (int c = 0; c < batch.columnCount(); c++) {
              values.add(text(batch, row, c));
            }
            out.add(values);
          }
        }
      }
    }
    return out;
  }

  private static String text(ResultBatch batch, int row, int column) {
    if (batch.isNull(row, column)) {
      return null;
    }
    LogicalType type = batch.columnLogicalType(column);
    return switch (type.id()) {
      case NODE, REL, RECURSIVE_REL, LIST, ARRAY, STRUCT, MAP, UNION ->
          NativeValueText.render(batch.nestedView(column), row, type);
      case STRING -> batch.getString(row, column);
      case BOOL -> batch.getBoolean(row, column) ? "True" : "False";
      default -> String.valueOf(batch.getLong(row, column));
    };
  }

  /** {@code unordered}: rows that tie on the captured ORDER BY compare as a multiset. */
  private static int assertCaptured(String label, boolean unordered) {
    // The captured statement ends with the shell's semicolon.
    String statement = (String) capture(label).get("statement");
    return assertCaptured(label, statement.substring(0, statement.length() - 1), unordered);
  }

  /**
   * Runs {@code query} and compares its rows with the rows captured for {@code label}; returns the
   * number of result batches.
   */
  private static int assertCaptured(String label, String query, boolean unordered) {
    return assertCaptured(connection, label, query, unordered);
  }

  /** {@link #assertCaptured(String, String, boolean)} through {@code through}. */
  private static int assertCaptured(
      Connection through, String label, String query, boolean unordered) {
    Map<?, ?> capture = capture(label);
    List<?> expected =
        (List<?>)
            ((Map<?, ?>) MiniJson.parse(ROOT.resolve((String) capture.get("expectedRowsFile"))))
                .get("rows");
    List<List<String>> want = new ArrayList<>();
    for (Object row : expected) {
      List<String> values = new ArrayList<>();
      for (Object value : (List<?>) row) {
        values.add(value == null ? null : value.toString());
      }
      want.add(values);
    }
    int[] batches = {0};
    List<List<String>> actual = rows(through, query, batches);
    assertEquals(want.size(), actual.size(), label);
    if (unordered) {
      java.util.Comparator<List<String>> text = java.util.Comparator.comparing(Object::toString);
      want.sort(text);
      actual.sort(text);
    }
    for (int i = 0; i < want.size(); i++) {
      assertEquals(want.get(i), actual.get(i), label + " row " + i);
    }
    assertTrue(batches[0] > 0 || want.isEmpty(), label);
    return batches[0];
  }

  /**
   * Every capture {@code queries.json} lists returns the native shell text row for row. {@code
   * node-pq} compares as a multiset: its P and Q rows tie on the captured {@code ORDER BY n.id}; so
   * do the change-114 {@code path-*} captures, whose walks tie on their endpoints and length.
   */
  @Test
  void everyCapturedQueryReturnsTheNativeShellText() {
    List<?> captures = (List<?>) manifest().get("captures");
    List<String> compared = new ArrayList<>();
    for (Object entry : captures) {
      String label = (String) ((Map<?, ?>) entry).get("label");
      if (label.equals(NATIVE_DIVERGENCE)
          || label.equals(VALUE_KEYED_SUBQUERY)
          || label.equals(GQL_ACYCLIC)) {
        continue;
      }
      try {
        assertCaptured(label, unordered(label));
      } catch (RuntimeException failure) {
        throw new AssertionError("capture " + label + " failed", failure);
      }
      compared.add(label);
    }
    assertEquals(captures.size() - 3, compared.size());
    // node-s and rel-rated hold the scan-only leaves: DOUBLE, FLOAT, unsigned and narrow integers.
    assertTrue(compared.containsAll(List.of("node-p", "rel-knows", "node-s", "rel-rated")));
    assertTrue(
        compared.containsAll(
            List.of(
                "path-knows-zero",
                "path-recursive-rel",
                "path-likes-trail",
                "path-backward",
                "path-projection-lists",
                "path-quantifier-filter")));
  }

  /**
   * Captures whose rows may tie on their captured {@code ORDER BY}: {@code node-pq}, the change-114
   * paths, the change-115 WITH captures and the change-116 optional-match captures, whose
   * null-extended rows tie.
   */
  private static boolean unordered(String label) {
    return label.equals("node-pq")
        || label.startsWith("path-")
        || label.startsWith("with-")
        || label.startsWith("optional-")
        || label.startsWith("subquery-")
        || label.equals("return-star");
  }

  /**
   * The capture whose subquery is correlated through a property: native returns its rows, while
   * Ladybug4j fails at mapping, because value-keyed joins have no owning change yet (maintainer
   * decision of change 117).
   */
  private static final String VALUE_KEYED_SUBQUERY = "subquery-property-correlated";

  private static final List<String> SUBQUERY_CAPTURES =
      List.of(
          "subquery-exists-where",
          "subquery-exists-projection",
          "subquery-count-projection",
          "subquery-count-with-where",
          "subquery-correlated",
          "subquery-nested",
          "subquery-empty",
          "subquery-negated-pattern",
          "subquery-plain-pattern",
          "subquery-null-correlated-node",
          "subquery-lsqb-q8-shape",
          "subquery-lsqb-q9-shape");

  /**
   * Change 117 scenario "Captured subquery queries": every subquery capture runs through a {@code
   * Connection} of a database opened with 1 and with 3 workers and equals its capture as a
   * multiset.
   */
  @Test
  void subqueryCapturesAgreeWithOneAndThreeWorkers() {
    List<String> labels = new ArrayList<>();
    for (Object entry : (List<?>) manifest().get("captures")) {
      String label = (String) ((Map<?, ?>) entry).get("label");
      if (label.startsWith("subquery-") && !label.equals(VALUE_KEYED_SUBQUERY)) {
        labels.add(label);
      }
    }
    assertEquals(SUBQUERY_CAPTURES, labels);
    for (int threads : new int[] {1, 3}) {
      DatabaseOptions options =
          DatabaseOptions.defaults().withExecution(ExecutionOptions.withThreads(threads));
      try (Database workers =
              Database.open(ROOT.resolve("graph-values-db/graph-values-db"), options);
          Connection through = workers.connect()) {
        for (String label : labels) {
          String statement = (String) capture(label).get("statement");
          try {
            assertCaptured(through, label, statement.substring(0, statement.length() - 1), true);
          } catch (RuntimeException | AssertionError failure) {
            throw new AssertionError(
                "capture " + label + " with " + threads + " workers failed", failure);
          }
        }
      }
    }
  }

  /**
   * Change 117 scenario "Null correlated node": the rows whose optional match null-extended the
   * subquery's correlated node get {@code False} and {@code 0}, as native returns (design P1).
   */
  @Test
  void nullCorrelatedNodeGetsFalseAndZero() {
    String statement = (String) capture("subquery-null-correlated-node").get("statement");
    List<List<String>> rows = rows(statement.substring(0, statement.length() - 1), new int[] {0});
    int nullExtended = 0;
    for (List<String> row : rows) {
      if (row.get(1) == null) {
        nullExtended++;
        assertEquals(List.of("False", "0"), row.subList(2, 4), row.toString());
      }
    }
    assertEquals(2, nullExtended, rows.toString());
  }

  /** The value-keyed subquery capture fails at mapping before any side effect. */
  @Test
  void aPropertyCorrelatedSubqueryFailsAtMapping() {
    String statement = (String) capture(VALUE_KEYED_SUBQUERY).get("statement");
    UnsupportedFeatureException failure =
        assertThrows(
            UnsupportedFeatureException.class,
            () -> rows(statement.substring(0, statement.length() - 1), new int[] {0}));
    assertEquals("LBJ-processor-hash-join", failure.diagnosticId());
  }

  /**
   * The one capture whose native rows are wrong: native {@code v0.22.1} masks the scan below the
   * WITH's {@code ORDER BY a.id LIMIT 30} with the join's semi mask and returns the first 30
   * persons that like a {@code Q}, not the likes of the first 30 persons (change 115 note I10,
   * {@code with-clause-native-facts.md}).
   */
  private static final String NATIVE_DIVERGENCE = "with-order-limit-match";

  /**
   * Ladybug4j returns the correct rows for {@link #NATIVE_DIVERGENCE}: the captured rows whose
   * person is among the first 30, which native's wrong answer contains.
   */
  @Test
  void aWithTopKKeepsItsRowsWhereNativeMasksBelowIt() {
    Map<?, ?> capture = capture(NATIVE_DIVERGENCE);
    List<?> nativeRows =
        (List<?>)
            ((Map<?, ?>) MiniJson.parse(ROOT.resolve((String) capture.get("expectedRowsFile"))))
                .get("rows");
    assertEquals(30, nativeRows.size(), "native returns 30 rows");
    List<List<String>> want = new ArrayList<>();
    for (Object row : nativeRows) {
      List<?> values = (List<?>) row;
      if (Long.parseLong(values.get(0).toString()) < 30) {
        want.add(List.of(values.get(0).toString(), values.get(1).toString()));
      }
    }
    assertEquals(6, want.size());
    String statement = (String) capture.get("statement");
    List<List<String>> actual = rows(statement.substring(0, statement.length() - 1), new int[] {0});
    assertEquals(want, actual);
  }

  /**
   * The ACYCLIC capture, kept as native evidence: native's rule never compares the last two nodes,
   * so it returns walks that end at an earlier node. GQL ACYCLIC (change 135.17, D12) keeps no
   * repeated node, so Ladybug4j returns exactly the captured rows whose {@code is_acyclic(p)} is
   * true.
   */
  private static final String GQL_ACYCLIC = "path-likes-acyclic";

  /**
   * Change 135.17 D12: the {@link #GQL_ACYCLIC} capture filtered to its {@code is_acyclic(p)} rows,
   * which drops native's {@code 0,0,2} and {@code 0,1000,3}, as a multiset, with 1 and 3 workers.
   */
  @Test
  void acyclicReturnsTheCapturedRowsThatAreAcyclic() {
    Map<?, ?> capture = capture(GQL_ACYCLIC);
    List<?> nativeRows =
        (List<?>)
            ((Map<?, ?>) MiniJson.parse(ROOT.resolve((String) capture.get("expectedRowsFile"))))
                .get("rows");
    List<List<String>> want = new ArrayList<>();
    List<String> dropped = new ArrayList<>();
    for (Object row : nativeRows) {
      List<String> values = new ArrayList<>();
      for (Object value : (List<?>) row) {
        values.add(value == null ? null : value.toString());
      }
      if (values.getLast().equals("True")) {
        want.add(values);
      } else {
        dropped.add(values.get(0) + "," + values.get(1) + "," + values.get(2));
      }
    }
    assertEquals(List.of("0,0,2", "0,1000,3"), dropped);
    java.util.Comparator<List<String>> text = java.util.Comparator.comparing(Object::toString);
    want.sort(text);
    String statement = (String) capture.get("statement");
    String query = statement.substring(0, statement.length() - 1);
    for (int threads : new int[] {1, 3}) {
      DatabaseOptions options =
          DatabaseOptions.defaults().withExecution(ExecutionOptions.withThreads(threads));
      try (Database workers =
              Database.open(ROOT.resolve("graph-values-db/graph-values-db"), options);
          Connection through = workers.connect()) {
        List<List<String>> actual = rows(through, query, new int[] {0});
        actual.sort(text);
        assertEquals(want, actual, threads + " workers");
      }
    }
  }

  /** Change 115: every WITH capture is among the compared captures. */
  @Test
  void withCapturesAreCompared() {
    List<String> labels = new ArrayList<>();
    for (Object entry : (List<?>) manifest().get("captures")) {
      labels.add((String) ((Map<?, ?>) entry).get("label"));
    }
    assertTrue(
        labels.containsAll(
            List.of(
                "with-carried-node-match",
                "with-aggregate-where",
                "with-group-key-predicate",
                "with-distinct",
                "with-two-parts",
                "with-node-value",
                "with-renamed-node",
                "with-star",
                "with-nested-limit",
                "return-star")),
        labels.toString());
  }

  /** Change 116: every optional-match capture is among the compared captures. */
  @Test
  void optionalCapturesAreCompared() {
    List<String> labels = new ArrayList<>();
    for (Object entry : (List<?>) manifest().get("captures")) {
      labels.add((String) ((Map<?, ?>) entry).get("label"));
    }
    assertTrue(
        labels.containsAll(
            List.of(
                "optional-first-empty",
                "optional-first-rows",
                "optional-correlated",
                "optional-where",
                "optional-unnested",
                "optional-chained",
                "optional-with-between",
                "optional-later-match",
                "optional-count",
                "optional-node-values",
                "optional-lsqb-q7-shape")),
        labels.toString());
  }

  /**
   * Change 116 scenario "Captured optional queries": every optional-match capture runs through a
   * {@code Connection} of a database opened with 1 and with 3 workers and equals its capture as a
   * multiset.
   */
  @Test
  void optionalCapturesAgreeWithOneAndThreeWorkers() {
    List<String> labels = new ArrayList<>();
    for (Object entry : (List<?>) manifest().get("captures")) {
      String label = (String) ((Map<?, ?>) entry).get("label");
      if (label.startsWith("optional-")) {
        labels.add(label);
      }
    }
    assertEquals(11, labels.size(), labels.toString());
    for (int threads : new int[] {1, 3}) {
      DatabaseOptions options =
          DatabaseOptions.defaults().withExecution(ExecutionOptions.withThreads(threads));
      try (Database workers =
              Database.open(ROOT.resolve("graph-values-db/graph-values-db"), options);
          Connection through = workers.connect()) {
        assertEquals(threads, workers.options().execution().maxThreads());
        for (String label : labels) {
          String statement = (String) capture(label).get("statement");
          try {
            assertCaptured(
                through, label, statement.substring(0, statement.length() - 1), unordered(label));
          } catch (RuntimeException | AssertionError failure) {
            throw new AssertionError(
                "capture " + label + " with " + threads + " workers failed", failure);
          }
        }
      }
    }
  }

  /**
   * {@code node-p}'s 2500 rows cross the 2048-row vector capacity of the scan and the evaluator.
   * Its ORDER BY returns the sorted rows as one result batch, so the same rows without ORDER BY,
   * compared as a multiset, show values assembled and exported across result batches.
   */
  @Test
  void singleLabelNodeValuesAcrossResultBatches() {
    // One morsel per worker: several workers stream the small table in several batches.
    DatabaseOptions options =
        DatabaseOptions.defaults()
            .withExecution(ExecutionOptions.withThreads(4).withRowsPerWorker(1));
    int batches;
    try (Database workers =
            Database.open(ROOT.resolve("graph-values-db/graph-values-db"), options);
        Connection through = workers.connect()) {
      batches = assertCaptured(through, "node-p", "MATCH (n:P) RETURN n", true);
    }
    assertTrue(batches > 1, "MATCH (n:P) RETURN n crossed " + batches + " result batch(es)");
  }

  /** Native {@code std::to_string(double)} text, which {@code String.format("%f")} misses. */
  @Test
  void floatingPointTextIsTheExactPrintfForm() {
    double[] values = {
      5e-7, 1e23, -4e-7, -0.0, 0.0, 2.5e-6, 0.0000015, Double.MAX_VALUE, Double.MIN_VALUE, 1.5
    };
    String[] expected = {
      "0.000000",
      "99999999999999991611392.000000",
      "-0.000000",
      "-0.000000",
      "0.000000",
      "0.000003",
      "0.000002",
      new java.math.BigDecimal(Double.MAX_VALUE).toPlainString() + ".000000",
      "0.000000",
      "1.500000"
    };
    for (int i = 0; i < values.length; i++) {
      StringBuilder out = new StringBuilder();
      NativeValueText.appendFixed(out, values[i]);
      assertEquals(expected[i], out.toString(), Double.toString(values[i]));
    }
    double negativeNan = Double.longBitsToDouble(0xfff8000000000000L);
    StringBuilder out = new StringBuilder();
    NativeValueText.appendFixed(out, Double.NaN);
    out.append(' ');
    NativeValueText.appendFixed(out, negativeNan);
    out.append(' ');
    NativeValueText.appendFixed(out, Double.POSITIVE_INFINITY);
    out.append(' ');
    NativeValueText.appendFixed(out, Double.NEGATIVE_INFINITY);
    out.append(' ');
    NativeValueText.appendFixed(out, 16777217f);
    assertEquals("nan -nan inf -inf 16777216.000000", out.toString());
  }

  /**
   * The exported schema of {@code RETURN a, r} has native's child names, order and formats; only
   * the top-level graph value metadata is added (native exports none).
   */
  @Test
  void nodeAndRelationshipSchemaEqualsTheNativeCapture() {
    int compared = 0;
    for (Object entry : (List<?>) manifest().get("arrowSchemas")) {
      Map<?, ?> capture = (Map<?, ?>) entry;
      Map<?, ?> recorded = (Map<?, ?>) MiniJson.parse(ROOT.resolve((String) capture.get("file")));
      String statement = (String) recorded.get("query");
      List<String> names = new ArrayList<>();
      List<LogicalType> types = new ArrayList<>();
      try (QueryResult result = connection.query(statement.substring(0, statement.length() - 1))) {
        for (int c = 0; c < result.columnCount(); c++) {
          names.add(result.columnName(c));
          types.add(result.columnLogicalType(c));
        }
      }
      List<Field> fields = ArrowExport.schema(names, types).getFields();
      List<?> nativeFields = (List<?>) recorded.get("fields");
      assertEquals(nativeFields.size(), fields.size());
      for (int c = 0; c < fields.size(); c++) {
        assertEquals(tree((Map<?, ?>) nativeFields.get(c)), tree(fields.get(c)), names.get(c));
        assertEquals(graphValueMetadata(types.get(c)), fields.get(c).getMetadata());
        assertEquals(false, ((Map<?, ?>) nativeFields.get(c)).get("hasMetadata"));
      }
      compared++;
    }
    assertEquals(((List<?>) manifest().get("arrowSchemas")).size(), compared);
    assertTrue(
        compared >= 4, "schema-node-rel, schema-node-pq, schema-node-s-rated and schema-path");
  }

  /**
   * The top-level field metadata Ladybug4j adds: the kind of a node, relationship or path value; a
   * graph list carries it on its element field instead.
   */
  private static Map<String, String> graphValueMetadata(LogicalType type) {
    return switch (type.id()) {
      case NODE -> Map.of(ArrowExport.GRAPH_VALUE_METADATA, "node");
      case REL -> Map.of(ArrowExport.GRAPH_VALUE_METADATA, "rel");
      case RECURSIVE_REL -> Map.of(ArrowExport.GRAPH_VALUE_METADATA, "path");
      default -> Map.of();
    };
  }

  /** {@code name:format(children)} of a captured native field. */
  private static String tree(Map<?, ?> field) {
    StringBuilder out = new StringBuilder();
    out.append(field.get("name")).append(':').append(field.get("format")).append('(');
    for (Object child : (List<?>) field.get("children")) {
      out.append(tree((Map<?, ?>) child)).append(' ');
    }
    return out.append(')').toString();
  }

  /** The same rendering of an exported field, with the C Data format of its type. */
  private static String tree(Field field) {
    StringBuilder out = new StringBuilder();
    out.append(field.getName()).append(':').append(format(field.getType())).append('(');
    for (Field child : field.getChildren()) {
      out.append(tree(child)).append(' ');
    }
    return out.append(')').toString();
  }

  private static String format(ArrowType type) {
    return switch (type) {
      case ArrowType.Struct ignored -> "+s";
      case ArrowType.List ignored -> "+l";
      case ArrowType.Utf8 ignored -> "u";
      case ArrowType.LargeUtf8 ignored -> "U";
      case ArrowType.Bool ignored -> "b";
      case ArrowType.Date date -> "tdD";
      case ArrowType.Int integer ->
          switch (integer.getBitWidth()) {
            case 8 -> integer.getIsSigned() ? "c" : "C";
            case 16 -> integer.getIsSigned() ? "s" : "S";
            case 32 -> integer.getIsSigned() ? "i" : "I";
            case 64 -> integer.getIsSigned() ? "l" : "L";
            default -> throw new AssertionError("no format for " + type);
          };
      case ArrowType.FloatingPoint floating ->
          switch (floating.getPrecision()) {
            case SINGLE -> "f";
            case DOUBLE -> "g";
            case HALF -> "e";
          };
      default -> throw new AssertionError("no format for " + type);
    };
  }

  /**
   * A value with an unreadable property is covered over an in-memory catalog with a UUID property
   * by {@code GraphValueBinderTest}: this fixture has no catalog-only column.
   */
  @Test
  void outOfTrancheValuesFailBeforeAnyBatch() {
    for (String query :
        List.of(
            "MATCH (n:P:M) RETURN n",
            "MATCH (a:P)-[r:KNOWS]-(b:P) RETURN r",
            "MATCH (n:P) RETURN [n]",
            "MATCH p = (a:P)-[:KNOWS*1..2]-(b:P) RETURN p",
            "MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) RETURN DISTINCT p",
            "MATCH p = (a:P)-[:KNOWS*1..2]->(b:P) WHERE nodes(p)[1] = nodes(p)[2] RETURN b.id")) {
      UnsupportedFeatureException failure =
          assertThrows(UnsupportedFeatureException.class, () -> connection.query(query), query);
      assertEquals("LBJ-binder-unsupported-types", failure.diagnosticId(), query);
    }
    UnsupportedFeatureException collect =
        assertThrows(
            UnsupportedFeatureException.class,
            () -> connection.query("MATCH (n:P) RETURN collect(n)"));
    assertEquals("LBJ-function-unsupported-builtin", collect.diagnosticId());
  }

  @Test
  void orderingAndMinimumOverValuesKeepNativeErrors() {
    for (Object entry : (List<?>) manifest().get("refusals")) {
      Map<?, ?> refusal = (Map<?, ?>) entry;
      String statement = (String) refusal.get("statement");
      BinderException failure =
          assertThrows(
              BinderException.class,
              () -> connection.query(statement.substring(0, statement.length() - 1)),
              statement);
      String observation = (String) ((Map<?, ?>) refusal.get("oracle")).get("observation");
      String nativeText = observation.substring("Error: ".length());
      assertTrue(
          failure.getMessage().startsWith(nativeText), failure.getMessage() + " vs " + nativeText);
    }
  }
}
