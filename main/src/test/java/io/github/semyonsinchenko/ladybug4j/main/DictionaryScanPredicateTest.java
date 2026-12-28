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
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;
import java.util.function.Predicate;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Node-scan string predicates evaluated once per dictionary value: native string segments keep a
 * deduplicated dictionary, so a predicate over one string column can run on each referenced entry
 * once and keep rows by their entry. The rows, in every code generation mode and worker count,
 * equal the rows the predicate keeps when applied in Java to the column's values; the profile shows
 * whether the dictionary path ran.
 */
class DictionaryScanPredicateTest {

  /** A predicate over one string property, as Cypher over {@code n.<column>} and in Java. */
  private record Case(String where, Predicate<String> keeps) {}

  @Test
  @Timeout(300)
  void lowCardinalityNamesRunOncePerDictionaryValue() {
    Path database = NativeFixtures.midScaleDatabase();
    Map<Long, String> names = values(database, "Person", "ID", "firstName");
    String common = mostCommon(names);
    List<Case> cases =
        List.of(
            new Case("n.firstName = '" + common + "'", common::equals),
            new Case("n.firstName <> '" + common + "'", value -> !common.equals(value)),
            new Case("n.firstName STARTS WITH 'A'", value -> value.startsWith("A")),
            new Case("n.firstName CONTAINS 'an'", value -> value.contains("an")),
            new Case("n.firstName < 'M'", value -> value.compareTo("M") < 0));
    for (Case scenario : cases) {
      long dictionaryValues = 0;
      for (String query : shapes("Person", "ID", scenario.where())) {
        dictionaryValues += compare(database, names, query, scenario.keeps());
      }
      assertTrue(dictionaryValues > 0, scenario.where() + " never took the dictionary path");
    }
  }

  @Test
  @Timeout(300)
  void aNullTestReadsValidityNotTheDictionary() {
    // A null test keeps rows by the column's null chunk alone: no dictionary entry is evaluated.
    Path database = NativeFixtures.midScaleDatabase();
    Map<Long, String> names = values(database, "Person", "ID", "firstName");
    long dictionaryValues = 0;
    for (String query : shapes("Person", "ID", "n.firstName IS NOT NULL")) {
      dictionaryValues += compare(database, names, query, value -> true);
    }
    assertEquals(0, dictionaryValues, "a null test evaluated dictionary values");
  }

  @Test
  @Timeout(300)
  void aPredicateThatMayRaiseRunsOncePerDictionaryValue() {
    // LOWER may raise (invalid UTF-8); its entries' errors are kept until a row references them.
    Path database = NativeFixtures.midScaleDatabase();
    Map<Long, String> names = values(database, "Person", "ID", "firstName");
    String common = mostCommon(names);
    long dictionaryValues = 0;
    for (String query :
        shapes(
            "Person",
            "ID",
            "lower(n.firstName) = '" + common.toLowerCase(java.util.Locale.ROOT) + "'")) {
      dictionaryValues += compare(database, names, query, value -> value.equalsIgnoreCase(common));
    }
    assertTrue(dictionaryValues > 0, "LOWER never took the dictionary path");
  }

  @Test
  @Timeout(300)
  void mediumCardinalityValuesEvaluateOnlyTheirReferencedEntries() {
    // 2,000 distinct addresses over 300,000 comments: a 2,048-row window references about 1,300
    // entries spread over the whole dictionary, more than half its rows, so the window path
    // declines; the referenced entries alone are few enough, and later windows reuse them.
    Path database = NativeFixtures.midScaleDatabase();
    Map<Long, String> addresses = values(database, "Comment", "id", "locationIP");
    String common = mostCommon(addresses);
    List<Case> cases =
        List.of(
            new Case("n.locationIP = '" + common + "'", common::equals),
            new Case("n.locationIP STARTS WITH '1'", value -> value.startsWith("1")),
            new Case(
                "lower(n.locationIP) CONTAINS '.1'",
                value -> value.toLowerCase(java.util.Locale.ROOT).contains(".1")));
    for (Case scenario : cases) {
      long dictionaryValues = 0;
      for (String query : shapes("Comment", "id", scenario.where())) {
        dictionaryValues += compare(database, addresses, query, scenario.keeps());
      }
      assertTrue(dictionaryValues > 0, scenario.where() + " never took the dictionary path");
    }
  }

  /** Raises a conversion error for exactly the addresses ending in 7. */
  private static final String ADDRESS_RAISES_FOR_7 =
      "CASE WHEN n.locationIP ENDS WITH '7' THEN CAST(n.locationIP AS DATE)"
          + " > date('2000-01-01')"
          + " ELSE n.locationIP < '5' END";

  @Test
  @Timeout(300)
  void aRowReferencingAFailingGatheredEntryRaisesTheRowPathError() {
    Path database = NativeFixtures.midScaleDatabase();
    String dictionary = "MATCH (n:Comment) WHERE " + ADDRESS_RAISES_FOR_7 + " RETURN n.id";
    String rows =
        "MATCH (n:Comment) WHERE "
            + ADDRESS_RAISES_FOR_7.replace("ENDS WITH '7'", "ENDS WITH '7' AND n.id > -1")
            + " RETURN n.id";
    for (CodegenOptions.Mode mode :
        List.of(CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER)) {
      try (Database db =
              CodegenModesTest.openMidScale(database, CodegenOptions.defaults().withMode(mode), 1);
          Connection connection = db.connect()) {
        String expected = failure(connection, rows);
        assertEquals(expected, failure(connection, dictionary), mode.toString());
      }
    }
  }

  @Test
  @Timeout(300)
  void gatheredEntriesNoKeptRowReferencesNeverRaise() {
    Path database = NativeFixtures.midScaleDatabase();
    Map<Long, String> addresses = values(database, "Comment", "id", "locationIP");
    assertTrue(addresses.values().stream().anyMatch(value -> value.endsWith("7")));
    long dictionaryValues = 0;
    for (String query :
        shapes("Comment", "id", "NOT n.locationIP ENDS WITH '7' AND " + ADDRESS_RAISES_FOR_7)) {
      dictionaryValues +=
          compare(
              database,
              addresses,
              query,
              value -> !value.endsWith("7") && value.compareTo("5") < 0);
    }
    assertTrue(dictionaryValues > 0, "the raising stage never took the dictionary path");
  }

  /** Raises a conversion error for exactly the names ending in 7 ({@code First007}, ...). */
  private static final String RAISES_FOR_7 =
      "CASE WHEN n.firstName ENDS WITH '7' THEN CAST(n.firstName AS DATE)"
          + " > date('2000-01-01')"
          + " ELSE n.firstName < 'First100' END";

  @Test
  @Timeout(300)
  void anEntryNoKeptRowReferencesNeverRaises() {
    // The first stage drops every row ending in 7; the second stage's dictionary windows still
    // cover those entries, whose evaluation raises, but no row references them.
    Path database = NativeFixtures.midScaleDatabase();
    Map<Long, String> names = values(database, "Person", "ID", "firstName");
    assertTrue(names.values().stream().anyMatch(name -> name != null && name.endsWith("7")));
    long dictionaryValues = 0;
    for (String query :
        shapes("Person", "ID", "NOT n.firstName ENDS WITH '7' AND " + RAISES_FOR_7)) {
      dictionaryValues +=
          compare(
              database,
              names,
              query,
              value -> !value.endsWith("7") && value.compareTo("First100") < 0);
    }
    assertTrue(dictionaryValues > 0, "the raising stage never took the dictionary path");
  }

  @Test
  @Timeout(300)
  void aRowReferencingAFailingEntryRaisesTheRowPathError() {
    Path database = NativeFixtures.midScaleDatabase();
    // Reading n.ID too keeps the second form off the dictionary path: the row path's error.
    String dictionary = "MATCH (n:Person) WHERE " + RAISES_FOR_7 + " RETURN n.ID";
    String rows =
        "MATCH (n:Person) WHERE "
            + RAISES_FOR_7.replace("ENDS WITH '7'", "ENDS WITH '7' AND n.ID > -1")
            + " RETURN n.ID";
    // One worker: with several, which morsel fails first depends on scheduling on both paths.
    for (CodegenOptions.Mode mode :
        List.of(CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER)) {
      try (Database db =
              CodegenModesTest.openMidScale(database, CodegenOptions.defaults().withMode(mode), 1);
          Connection connection = db.connect()) {
        String expected = failure(connection, rows);
        assertTrue(expected.contains("First"), expected);
        assertEquals(expected, failure(connection, dictionary), mode.toString());
      }
    }
  }

  /** The message of the error {@code query} raises; fails when it raises none. */
  private static String failure(Connection connection, String query) {
    PreparedStatement statement = connection.prepare(query);
    RuntimeException raised =
        org.junit.jupiter.api.Assertions.assertThrows(
            RuntimeException.class, () -> CodegenModesTest.run(connection, statement), query);
    Throwable cause = raised;
    while (cause.getCause() != null
        && !(cause
            instanceof
            io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluationException)) {
      cause = cause.getCause();
    }
    return cause.getMessage();
  }

  @Test
  @Timeout(300)
  void aGuardOverAnotherColumnRunsBeforeTheDictionaryStage() {
    Path database = NativeFixtures.midScaleDatabase();
    Map<Long, String> names = values(database, "Person", "ID", "firstName");
    String common = mostCommon(names);
    long median = new ArrayList<>(names.keySet()).get(names.size() / 2);
    String query =
        "MATCH (n:Person) WHERE n.ID > "
            + median
            + " AND n.firstName = '"
            + common
            + "' RETURN n.ID";
    Map<Long, String> upper = new TreeMap<>(names);
    upper.keySet().removeIf(id -> id <= median);
    compare(database, upper, query, common::equals);
  }

  @Test
  @Timeout(300)
  void nullsTakeThePredicatesOutcomeForNull() {
    Path database = NativeFixtures.path("node-scan/scan-db/scan-db");
    Map<Long, String> values = values(database, "person", "id", "s");
    assertTrue(values.containsValue(null), "the fixture has null strings");
    for (Case scenario :
        List.of(
            new Case("n.s IS NULL", value -> false),
            new Case("n.s IS NOT NULL", value -> true),
            new Case("n.s < 'm'", value -> value.compareTo("m") < 0))) {
      for (String query : shapes("person", "id", scenario.where())) {
        compareWithNulls(database, values, query, scenario);
      }
    }
  }

  @Test
  @Timeout(300)
  void nearlyUniqueValuesAcrossSegmentsDecodeTheRows() {
    Path database =
        NativeFixtures.path("node-scan/scan-multi-segment-string-db/scan-multi-segment-string-db");
    Map<Long, String> values = values(database, "ms", "id", "s");
    long dictionaryValues = 0;
    for (String query : shapes("ms", "id", "n.s STARTS WITH 'ab'")) {
      dictionaryValues += compare(database, values, query, value -> value.startsWith("ab"));
    }
    assertEquals(0, dictionaryValues, "unique values decode the rows");
  }

  @Test
  @Timeout(300)
  void nearlyUniqueValuesAreEvaluatedOnTheirStoredBytes() {
    // The dictionary path declines nearly unique values; a byte predicate then runs on the
    // dictionary data pages without copying, and rows equal the row path's. Short values
    // straddle page boundaries throughout the column, and about 1 % are null.
    Path database =
        NativeFixtures.path("node-scan/scan-multi-segment-string-db/scan-multi-segment-string-db");
    Map<Long, String> values = values(database, "ms", "id", "s");
    assertTrue(values.containsValue(null), "the fixture has null strings");
    String some = values.get(55744L);
    List<Case> cases =
        List.of(
            new Case("n.s STARTS WITH 'ab'", value -> value.startsWith("ab")),
            new Case("n.s ENDS WITH 'a'", value -> value.endsWith("a")),
            new Case("n.s CONTAINS 'jd'", value -> value.contains("jd")),
            new Case("n.s = '" + some + "'", some::equals),
            new Case("'" + some + "' = n.s", some::equals),
            new Case("n.s <> '" + some + "'", value -> !some.equals(value)),
            new Case("n.s =~ 'ab.*'", fullMatch("ab.*")),
            new Case("n.s =~ '.*j[a-d].*'", fullMatch(".*j[a-d].*")));
    for (Case scenario : cases) {
      long inPlace = 0;
      for (String query : shapes("ms", "id", scenario.where())) {
        inPlace +=
            compareWithNulls(
                database,
                values,
                query,
                new Case(query, scenario.keeps()),
                QueryProfile.Metric.PREDICATE_IN_PLACE_VALUES);
      }
      assertTrue(inPlace > 0, scenario.where() + " never ran on the stored bytes");
    }
  }

  @Test
  @Timeout(300)
  void onlyValuesThatCrossAPageAreCopied() {
    // The count shape projects nothing, so its scan copies string bytes only for the values that
    // straddle a dictionary data page and are evaluated on a copy; the row path copies them all
    // (841,799 bytes against 48,510 when this test was written, the rest being other decode
    // copies both paths make).
    Path database =
        NativeFixtures.path("node-scan/scan-multi-segment-string-db/scan-multi-segment-string-db");
    long columnBytes = 0;
    for (String value : values(database, "ms", "id", "s").values()) {
      columnBytes +=
          value == null ? 0 : value.getBytes(java.nio.charset.StandardCharsets.UTF_8).length;
    }
    try (Database db =
            CodegenModesTest.openMidScale(
                database, CodegenOptions.defaults().withMode(CodegenOptions.Mode.INTERPRETED), 1);
        Connection connection = db.connect()) {
      PreparedStatement statement =
          connection.prepare("MATCH (n:ms) WHERE n.s CONTAINS 'jd' RETURN count(*)");
      CodegenModesTest.Outcome outcome = CodegenModesTest.run(connection, statement);
      long copied =
          scanMetric(statement.plan(), outcome.profile(), QueryProfile.Metric.BYTES_COPIED);
      assertTrue(copied > 0, "no value crossed a page");
      assertTrue(copied * 10 < columnBytes, copied + " of " + columnBytes + " bytes copied");
    }
  }

  /**
   * Steady state of the in-place path: a guard on the id keeps 10 or 30 windows of nearly unique
   * strings for a byte predicate; the worker heap per extra window stays within the operators'
   * batch shell budget.
   */
  @Tag(AllocationBudget.TAG)
  @Test
  @Timeout(300)
  void theInPlacePathAllocatesNoHeapPerWindow() {
    Path database =
        NativeFixtures.path("node-scan/scan-multi-segment-string-db/scan-multi-segment-string-db");
    String shape = "MATCH (n:ms) WHERE n.id < %d AND n.s CONTAINS 'jd' RETURN count(*)";
    try (PipelineFixture fixture = PipelineFixture.open(database)) {
      PhysicalPlan few = fixture.map(shape.formatted(10 * 2048));
      PhysicalPlan many = fixture.map(shape.formatted(30 * 2048));
      long budget = (long) many.operatorCount() * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES;
      AllocationBudget.assertSteadyState(
          "in-place string stage worker heap per extra window",
          budget,
          5,
          () -> {
            PipelineFixture.Measured small = fixture.measure(few, 1);
            PipelineFixture.Measured large = fixture.measure(many, 1);
            assertTrue(
                scanMetric(
                        many, large.run().profile(), QueryProfile.Metric.PREDICATE_IN_PLACE_VALUES)
                    > 0,
                many.explain());
            return Math.max(0, (large.workerBytes() - small.workerBytes()) / 20);
          });
    }
  }

  /**
   * Steady state of the dictionary path: a guard on the id keeps 10 or 30 windows of rows for the
   * name's dictionary stage; the worker heap per extra window stays within the operators' batch
   * shell budget.
   */
  @Tag(AllocationBudget.TAG)
  @Test
  @Timeout(300)
  void theDictionaryPathAllocatesNoHeapPerWindow() {
    Path database = NativeFixtures.midScaleDatabase();
    String common = mostCommon(values(database, "Person", "ID", "firstName"));
    assertSteadyDictionaryWindows(
        database,
        "MATCH (n:Person) WHERE n.ID < %d AND n.firstName = '" + common + "' RETURN count(*)");
  }

  /** The same for a stage whose first windows evaluate only their referenced entries. */
  @Tag(AllocationBudget.TAG)
  @Test
  @Timeout(300)
  void theReferencedEntriesPathAllocatesNoHeapPerWindow() {
    assertSteadyDictionaryWindows(
        NativeFixtures.midScaleDatabase(),
        "MATCH (n:Comment) WHERE n.id < %d AND lower(n.locationIP) CONTAINS '.1' RETURN count(*)");
  }

  /**
   * Steady state of the validity path: a guard on the id keeps 10 or 30 windows of rows for a null
   * test of the name, which reads its null chunk only; the worker heap per extra window stays
   * within the operators' batch shell budget.
   */
  @Tag(AllocationBudget.TAG)
  @Test
  @Timeout(300)
  void theValidityPathAllocatesNoHeapPerWindow() {
    String shape = "MATCH (n:Person) WHERE n.ID < %d AND n.firstName IS NOT NULL RETURN count(*)";
    try (PipelineFixture fixture = PipelineFixture.open(NativeFixtures.midScaleDatabase())) {
      PhysicalPlan few = fixture.map(shape.formatted(10 * 2048));
      PhysicalPlan many = fixture.map(shape.formatted(30 * 2048));
      long budget = (long) many.operatorCount() * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES;
      AllocationBudget.assertSteadyState(
          "validity stage worker heap per extra window",
          budget,
          5,
          () -> {
            PipelineFixture.Measured small = fixture.measure(few, 1);
            PipelineFixture.Measured large = fixture.measure(many, 1);
            assertEquals(0, dictionaryValues(many, large.run().profile()), many.explain());
            return Math.max(0, (large.workerBytes() - small.workerBytes()) / 20);
          });
    }
  }

  private static void assertSteadyDictionaryWindows(Path database, String shape) {
    try (PipelineFixture fixture = PipelineFixture.open(database)) {
      PhysicalPlan few = fixture.map(shape.formatted(10 * 2048));
      PhysicalPlan many = fixture.map(shape.formatted(30 * 2048));
      long budget = (long) many.operatorCount() * OperatorLocalState.BATCH_SHELL_BUDGET_BYTES;
      AllocationBudget.assertSteadyState(
          "dictionary stage worker heap per extra window",
          budget,
          5,
          () -> {
            PipelineFixture.Measured small = fixture.measure(few, 1);
            PipelineFixture.Measured large = fixture.measure(many, 1);
            assertTrue(dictionaryValues(many, large.run().profile()) > 0, many.explain());
            return Math.max(0, (large.workerBytes() - small.workerBytes()) / 20);
          });
    }
  }

  /** Java's full match of {@code pattern}, which agrees with RE2's on these ASCII patterns. */
  private static Predicate<String> fullMatch(String pattern) {
    java.util.regex.Pattern compiled =
        java.util.regex.Pattern.compile(pattern, java.util.regex.Pattern.DOTALL);
    return value -> compiled.matcher(value).matches();
  }

  /** The id-projecting and counting shapes of {@code where} over {@code table}. */
  private static List<String> shapes(String table, String id, String where) {
    String match = "MATCH (n:" + table + ") WHERE " + where;
    return List.of(match + " RETURN n." + id, match + " RETURN count(*)");
  }

  private static long compare(
      Path database, Map<Long, String> values, String query, Predicate<String> keeps) {
    return compareWithNulls(database, values, query, new Case(query, keeps));
  }

  /**
   * Runs {@code query} in interpreted and eager mode at one and four workers and checks its rows
   * against {@code scenario}: a null value is kept only by {@code IS NULL}. Returns the dictionary
   * values the scans evaluated.
   */
  private static long compareWithNulls(
      Path database, Map<Long, String> values, String query, Case scenario) {
    return compareWithNulls(
        database, values, query, scenario, QueryProfile.Metric.PREDICATE_DICTIONARY_VALUES);
  }

  /** {@link #compareWithNulls} returning the scans' sum of {@code metric}. */
  private static long compareWithNulls(
      Path database,
      Map<Long, String> values,
      String query,
      Case scenario,
      QueryProfile.Metric metric) {
    boolean isNull = scenario.where().contains("IS NULL") && !scenario.where().contains("NOT");
    List<String> expectedIds = new ArrayList<>();
    for (Map.Entry<Long, String> row : values.entrySet()) {
      String value = row.getValue();
      if (value == null ? isNull : !isNull && scenario.keeps().test(value)) {
        expectedIds.add(String.valueOf(row.getKey()));
      }
    }
    expectedIds.sort(null);
    List<String> expected =
        query.endsWith("count(*)") ? List.of(String.valueOf(expectedIds.size())) : expectedIds;
    long dictionaryValues = 0;
    for (CodegenOptions.Mode mode :
        List.of(CodegenOptions.Mode.INTERPRETED, CodegenOptions.Mode.EAGER)) {
      for (int threads : new int[] {1, 4}) {
        try (Database db =
                CodegenModesTest.openMidScale(
                    database, CodegenOptions.defaults().withMode(mode), threads);
            Connection connection = db.connect()) {
          PreparedStatement statement = connection.prepare(query);
          CodegenModesTest.Outcome outcome = CodegenModesTest.run(connection, statement);
          assertEquals(expected, outcome.rows(), query + " in " + mode + " at " + threads);
          dictionaryValues += scanMetric(statement.plan(), outcome.profile(), metric);
        }
      }
    }
    return dictionaryValues;
  }

  private static long dictionaryValues(PhysicalPlan plan, QueryProfile profile) {
    return scanMetric(plan, profile, QueryProfile.Metric.PREDICATE_DICTIONARY_VALUES);
  }

  private static long scanMetric(
      PhysicalPlan plan, QueryProfile profile, QueryProfile.Metric metric) {
    long values = 0;
    for (var pipeline : plan.pipelines()) {
      for (PhysicalOperator operator : pipeline.operators()) {
        if (operator.type() == PhysicalOperatorType.SCAN_NODE_TABLE) {
          values += profile.get(metric, operator.id());
        }
      }
    }
    return values;
  }

  /** Every row's id and string value of {@code table}, by id. */
  private static Map<Long, String> values(Path database, String table, String id, String column) {
    Map<Long, String> values = new TreeMap<>();
    try (Database db = Database.open(database, DatabaseOptions.defaults());
        Connection connection = db.connect()) {
      PreparedStatement statement =
          connection.prepare("MATCH (n:" + table + ") RETURN n." + id + ", n." + column);
      for (String row : CodegenModesTest.run(connection, statement).rows()) {
        int bar = row.indexOf('|');
        String value = row.substring(bar + 1);
        values.put(Long.parseLong(row.substring(0, bar)), value.equals("null") ? null : value);
      }
    }
    return values;
  }

  private static String mostCommon(Map<Long, String> values) {
    Map<String, Integer> counts = new TreeMap<>();
    for (String value : values.values()) {
      if (value != null) {
        counts.merge(value, 1, Integer::sum);
      }
    }
    String best = null;
    for (Map.Entry<String, Integer> entry : counts.entrySet()) {
      if (best == null || entry.getValue() > counts.get(best)) {
        best = entry.getKey();
      }
    }
    return best;
  }
}
