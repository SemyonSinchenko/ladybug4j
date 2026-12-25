package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.main.pipeline.PipelineFixture;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperator;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Predicate;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Relationship-scan string predicates evaluated on the stored bytes of a relationship property
 * (requirement "In-place evaluation of byte string scan predicates"): the rows, in interpreted and
 * eager mode at one and four workers, equal the rows the predicate keeps when applied in Java to
 * the property's values, and the relationship scan's profile counts values evaluated in place.
 */
class RelScanInPlacePredicateTest {

  /** A predicate over one string property, as Cypher over {@code k.note} and in Java. */
  private record Case(String where, Predicate<String> keeps) {}

  private static final Path CSR_SCAN = NativeFixtures.path("csr-scan/csr-scan-db/csr-scan-db");

  private static final Path GRAPH_VALUES =
      NativeFixtures.path("csr-scan/graph-values-db/graph-values-db");

  @Test
  @Timeout(300)
  void nearlyUniqueRelationshipValuesAreEvaluatedOnTheirStoredBytes() {
    // knows.note holds about 6,000 distinct ten-byte values over several dictionary data pages,
    // so some straddle a page boundary; the dictionary path declines unique values.
    List<Edge> values = values(CSR_SCAN, "MATCH ()-[k:knows]->() RETURN k.w, k.note");
    List<Case> cases =
        List.of(
            new Case("k.note STARTS WITH 'note-01'", value -> value.startsWith("note-01")),
            new Case("k.note ENDS WITH '7'", value -> value.endsWith("7")),
            new Case("k.note CONTAINS '12'", value -> value.contains("12")),
            new Case("k.note = 'note-04097'", "note-04097"::equals),
            new Case("'note-04097' = k.note", "note-04097"::equals),
            new Case("k.note <> 'note-04097'", value -> !"note-04097".equals(value)),
            new Case("k.note =~ 'note-02.*'", regex("note-02.*")),
            new Case("k.note =~ 'note-0[0-3].*5'", regex("note-0[0-3].*5")));
    for (Case scenario : cases) {
      long inPlace = 0;
      for (String query : shapes("MATCH (a:person)-[k:knows]->(b:person)", scenario.where())) {
        inPlace += compare(CSR_SCAN, values, query, scenario);
      }
      assertTrue(inPlace > 0, scenario.where() + " never ran on the stored bytes");
    }
  }

  @Test
  @Timeout(300)
  void nullRelationshipValuesNeverPass() {
    // LIKES.note is null on a quarter of the edges; a null never passes a byte-range stage,
    // including <>.
    List<Edge> values = values(GRAPH_VALUES, "MATCH ()-[k:LIKES]->() RETURN k.w, k.note");
    assertTrue(values.stream().anyMatch(edge -> edge.note() == null), "the fixture has null notes");
    List<Case> cases =
        List.of(
            new Case("k.note STARTS WITH 'pq1'", value -> value.startsWith("pq1")),
            new Case("k.note <> 'pq65'", value -> !"pq65".equals(value)),
            new Case("k.note =~ 'pq.*5'", regex("pq.*5")));
    for (Case scenario : cases) {
      for (String query : shapes("MATCH (a)-[k:LIKES]->(b)", scenario.where())) {
        compare(GRAPH_VALUES, values, query, scenario);
      }
    }
  }

  @Test
  @Timeout(300)
  void onlyRelationshipValuesThatCrossAPageOrSurviveAreCopied() {
    // The count shape copies string bytes only for values that straddle a dictionary data page
    // (evaluated on a copy) and for the survivors the scan still decodes; the decode path copies
    // every value of the column.
    long columnBytes = 0;
    for (Edge edge : values(CSR_SCAN, "MATCH ()-[k:knows]->() RETURN k.w, k.note")) {
      columnBytes += edge.note().getBytes(StandardCharsets.UTF_8).length;
    }
    try (Database db =
            CodegenModesTest.openMidScale(
                CSR_SCAN, CodegenOptions.defaults().withMode(CodegenOptions.Mode.INTERPRETED), 1);
        Connection connection = db.connect()) {
      PreparedStatement statement =
          connection.prepare(
              "MATCH (a:person)-[k:knows]->(b:person) WHERE k.note CONTAINS '999' RETURN count(*)");
      CodegenModesTest.Outcome outcome = CodegenModesTest.run(connection, statement);
      long copied =
          relScanMetric(statement.plan(), outcome.profile(), QueryProfile.Metric.BYTES_COPIED);
      assertTrue(
          relScanMetric(
                  statement.plan(),
                  outcome.profile(),
                  QueryProfile.Metric.PREDICATE_IN_PLACE_VALUES)
              > 0,
          statement.explain());
      assertTrue(copied * 10 < columnBytes, copied + " of " + columnBytes + " bytes copied");
    }
  }

  /**
   * Steady state of the relationship in-place path: a guard on the source keeps one or three
   * high-degree sources of about 2,048 edges each; the worker heap per extra source stays within
   * the operators' batch shell budget.
   */
  @Tag(AllocationBudget.TAG)
  @Test
  @Timeout(300)
  void theRelationshipInPlacePathAllocatesNoHeapPerBatch() {
    String shape =
        "MATCH (a:person)-[k:knows]->(b:person) WHERE a.id >= 8 AND a.id < %d"
            + " AND k.note CONTAINS '12' RETURN count(*)";
    try (PipelineFixture fixture = PipelineFixture.open(CSR_SCAN)) {
      PhysicalPlan few = fixture.map(shape.formatted(9));
      PhysicalPlan many = fixture.map(shape.formatted(12));
      long budget = (long) many.operatorCount() * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES;
      AllocationBudget.assertSteadyState(
          "relationship in-place string stage worker heap per extra source",
          budget,
          5,
          () -> {
            PipelineFixture.Measured small = fixture.measure(few, 1);
            PipelineFixture.Measured large = fixture.measure(many, 1);
            assertTrue(
                relScanMetric(
                        many, large.run().profile(), QueryProfile.Metric.PREDICATE_IN_PLACE_VALUES)
                    > 0,
                many.explain());
            return Math.max(0, (large.workerBytes() - small.workerBytes()) / 2);
          });
    }
  }

  private static Predicate<String> regex(String pattern) {
    Pattern compiled = Pattern.compile(pattern, Pattern.DOTALL);
    return value -> compiled.matcher(value).matches();
  }

  /** The relationship-weight-projecting and counting shapes of {@code where}. */
  private static List<String> shapes(String match, String where) {
    return List.of(
        match + " WHERE " + where + " RETURN k.w", match + " WHERE " + where + " RETURN count(*)");
  }

  /**
   * Runs {@code query} in interpreted and eager mode at one and four workers and checks its rows
   * against {@code scenario}, a null value never passing. Returns the values the relationship scans
   * evaluated in place.
   */
  private static long compare(Path database, List<Edge> values, String query, Case scenario) {
    List<String> expectedWeights = new ArrayList<>();
    for (Edge edge : values) {
      if (edge.note() != null && scenario.keeps().test(edge.note())) {
        expectedWeights.add(edge.weight());
      }
    }
    List<String> expected = new ArrayList<>();
    if (query.endsWith("count(*)")) {
      expected.add(String.valueOf(expectedWeights.size()));
    } else {
      expected.addAll(expectedWeights);
      expected.sort(null);
    }
    long inPlace = 0;
    for (CodegenOptions.Mode mode :
        List.of(CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER)) {
      for (int threads : new int[] {1, 4}) {
        try (Database db =
                CodegenModesTest.openMidScale(
                    database, CodegenOptions.defaults().withMode(mode), threads);
            Connection connection = db.connect()) {
          PreparedStatement statement = connection.prepare(query);
          CodegenModesTest.Outcome outcome = CodegenModesTest.run(connection, statement);
          List<String> rows = new ArrayList<>(outcome.rows());
          rows.sort(null);
          assertEquals(expected, rows, query + " in " + mode + " at " + threads);
          inPlace +=
              relScanMetric(
                  statement.plan(),
                  outcome.profile(),
                  QueryProfile.Metric.PREDICATE_IN_PLACE_VALUES);
        }
      }
    }
    return inPlace;
  }

  private static long relScanMetric(
      PhysicalPlan plan, QueryProfile profile, QueryProfile.Metric metric) {
    long total = 0;
    for (var pipeline : plan.pipelines()) {
      for (PhysicalOperator operator : pipeline.operators()) {
        if (operator.type() == PhysicalOperatorType.SCAN_REL_TABLE) {
          total += profile.get(metric, operator.id());
        }
      }
    }
    return total;
  }

  /** One relationship's weight, rendered (it may be null), and string value. */
  private record Edge(String weight, String note) {}

  /** Every relationship's weight and string value from {@code query}. */
  private static List<Edge> values(Path database, String query) {
    List<Edge> values = new ArrayList<>();
    try (Database db = Database.open(database, DatabaseOptions.defaults());
        Connection connection = db.connect()) {
      for (String row : CodegenModesTest.run(connection, connection.prepare(query)).rows()) {
        int bar = row.indexOf('|');
        String value = row.substring(bar + 1);
        values.add(new Edge(row.substring(0, bar), value.equals("null") ? null : value));
      }
    }
    return values;
  }
}
