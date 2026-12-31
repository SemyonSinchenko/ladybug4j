package io.github.semyonsinchenko.ladybug4j.main.expression;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.codegen.CodegenOptions;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryPool;
import io.github.semyonsinchenko.ladybug4j.main.Database;
import io.github.semyonsinchenko.ladybug4j.main.DatabaseOptions;
import io.github.semyonsinchenko.ladybug4j.main.MainContracts;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.main.client.ClientSession;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.processor.ExecutionOptions;
import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Path;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.StringJoiner;
import java.util.TreeMap;
import org.apache.arrow.c.ArrowArrayStream;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.memory.RootAllocator;
import org.apache.arrow.vector.FieldVector;
import org.apache.arrow.vector.PeriodDuration;
import org.apache.arrow.vector.ValueVector;
import org.apache.arrow.vector.VectorSchemaRoot;
import org.apache.arrow.vector.complex.DenseUnionVector;
import org.apache.arrow.vector.complex.FixedSizeListVector;
import org.apache.arrow.vector.complex.ListVector;
import org.apache.arrow.vector.complex.StructVector;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * End to end over the native fixtures {@code interval-db} and {@code interval-empty-db}: real
 * queries through the client session and the Arrow C stream, with 1 and 3 workers in interpreted,
 * eager and adaptive execution. Expected values come from the fixture's recorded values and from
 * exact integer references in this class, never from the interval kernels.
 */
@Timeout(300)
class IntervalQueriesTest {

  private static final long DAY = 86_400_000_000L;
  private static final long NANOS_LIMIT = Long.MAX_VALUE / 1000;

  private record Config(CodegenOptions.Mode mode, int threads) {}

  private record Open(Database database, ClientSession session) {}

  private static final List<Config> CONFIGS = new ArrayList<>();

  static {
    for (CodegenOptions.Mode mode :
        List.of(
            CodegenOptions.Mode.INTERPRETED,
            CodegenOptions.Mode.EAGER,
            CodegenOptions.Mode.ADAPTIVE)) {
      for (int threads : new int[] {1, 3}) {
        CONFIGS.add(new Config(mode, threads));
      }
    }
  }

  private static final Map<Config, Open> VALUES = new LinkedHashMap<>();
  private static final Map<Config, Open> EMPTY = new LinkedHashMap<>();
  private static List<Map<String, Object>> rows;
  private static List<Map<String, Object>> relationships;
  private static List<Long> exportableIds;
  private static String exportableList;

  private static Path fixture(String name) {
    return NativeFixtures.path("node-scan").resolve(name);
  }

  private static Open open(Path path, Config config) {
    DatabaseOptions options =
        DatabaseOptions.defaults()
            .withExecution(ExecutionOptions.withThreads(config.threads()))
            .withCodegen(
                CodegenOptions.defaults()
                    .withMode(config.mode())
                    .withAdaptiveTimeBudget(java.time.Duration.ZERO));
    Database database = Database.open(path, options);
    return new Open(database, ClientSession.over(database));
  }

  @BeforeAll
  @SuppressWarnings("unchecked")
  static void openFixtures() {
    Map<String, Object> values =
        (Map<String, Object>)
            BinderFixtures.MiniJson.parse(fixture("interval-db").resolve("expected-values.json"));
    Map<String, Object> tables = (Map<String, Object>) values.get("tables");
    rows = (List<Map<String, Object>>) ((Map<String, Object>) tables.get("N")).get("rows");
    relationships = new ArrayList<>();
    for (List<Object> edge :
        (List<List<Object>>) ((Map<String, Object>) tables.get("R")).get("rows")) {
      Map<String, Object> relationship = new LinkedHashMap<>();
      relationship.put("src", number(edge.get(0)));
      relationship.put("dst", number(edge.get(1)));
      relationship.put("i", edge.get(2));
      relationships.add(relationship);
    }
    exportableIds = new ArrayList<>();
    for (Map<String, Object> row : rows) {
      if (exportable(row.get("i"))
          && exportable(row.get("li"))
          && exportable(row.get("ai"))
          && exportable(row.get("si"))
          && exportable(row.get("mi"))
          && exportable(row.get("ui"))) {
        exportableIds.add(number(row.get("id")));
      }
    }
    assertTrue(exportableIds.size() > 100 && exportableIds.size() < rows.size());
    StringJoiner list = new StringJoiner(",", "[", "]");
    exportableIds.forEach(id -> list.add(Long.toString(id)));
    exportableList = list.toString();
    for (Config config : CONFIGS) {
      VALUES.put(config, open(fixture("interval-db").resolve("interval-db"), config));
      EMPTY.put(config, open(fixture("interval-empty-db").resolve("interval-empty-db"), config));
    }
  }

  @AfterAll
  static void closeFixtures() {
    for (Map<Config, Open> opened : List.of(VALUES, EMPTY)) {
      for (Open open : opened.values()) {
        open.session().close();
        open.database().close();
      }
      opened.clear();
    }
  }

  // JSON values

  private static long number(Object value) {
    return value instanceof BigInteger big ? big.longValueExact() : ((Number) value).longValue();
  }

  /** Whether every interval below {@code value} has a time part that fits nanoseconds. */
  @SuppressWarnings("unchecked")
  private static boolean exportable(Object value) {
    if (value == null) {
      return true;
    }
    if (isInterval(value)) {
      long micros = number(((List<Object>) value).get(2));
      return micros >= -NANOS_LIMIT && micros <= NANOS_LIMIT;
    }
    if (value instanceof List<?> list) {
      return list.stream().allMatch(IntervalQueriesTest::exportable);
    }
    if (value instanceof Map<?, ?> map) {
      return map.values().stream().allMatch(IntervalQueriesTest::exportable);
    }
    return true;
  }

  private static boolean isInterval(Object value) {
    return value instanceof List<?> list
        && list.size() == 3
        && list.stream().allMatch(item -> item instanceof Number);
  }

  private record Fields(int months, int days, long micros) {
    static Fields of(Object json) {
      List<?> list = (List<?>) json;
      return new Fields((int) number(list.get(0)), (int) number(list.get(1)), number(list.get(2)));
    }

    BigInteger total() {
      return BigInteger.valueOf(months)
          .multiply(BigInteger.valueOf(30))
          .add(BigInteger.valueOf(days))
          .multiply(BigInteger.valueOf(DAY))
          .add(BigInteger.valueOf(micros));
    }

    /** The canonical spelling, computed exactly. */
    Fields canonical() {
      BigInteger[] parts = total().divideAndRemainder(BigInteger.valueOf(DAY));
      long wholeDays = parts[0].longValueExact();
      long rest = parts[1].longValueExact();
      long canonicalMonths =
          Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, wholeDays / 30));
      long left = wholeDays - 30 * canonicalMonths;
      long canonicalDays = Math.max(Integer.MIN_VALUE, Math.min(Integer.MAX_VALUE, left));
      long canonicalMicros = rest + (left - canonicalDays) * DAY;
      return new Fields((int) canonicalMonths, (int) canonicalDays, canonicalMicros);
    }

    String text() {
      return "[" + months + ", " + days + ", " + micros + "]";
    }
  }

  // Arrow values

  private static String render(Object value) {
    return switch (value) {
      case null -> "null";
      case PeriodDuration interval -> {
        long nanos = interval.getDuration().toNanos();
        assertEquals(0, nanos % 1000, "month_day_nano holds whole microseconds");
        yield "["
            + interval.getPeriod().toTotalMonths()
            + ", "
            + interval.getPeriod().getDays()
            + ", "
            + nanos / 1000
            + "]";
      }
      case List<?> list -> {
        StringJoiner out = new StringJoiner(", ", "[", "]");
        list.forEach(item -> out.add(render(item)));
        yield out.toString();
      }
      case Map<?, ?> map -> {
        StringJoiner out = new StringJoiner(", ", "{", "}");
        map.forEach((key, item) -> out.add(key + ": " + render(item)));
        yield out.toString();
      }
      default -> value.toString();
    };
  }

  /** The fixture's JSON form of a nested cell as {@link #render} prints its Arrow value. */
  @SuppressWarnings("unchecked")
  private static String expectedCell(String column, Object json) {
    if (json == null) {
      return "null";
    }
    return switch (column) {
      case "i" -> Fields.of(json).text();
      case "li", "ai" -> {
        StringJoiner out = new StringJoiner(", ", "[", "]");
        for (Object item : (List<Object>) json) {
          out.add(item == null ? "null" : Fields.of(item).text());
        }
        yield out.toString();
      }
      case "si" -> {
        Map<String, Object> struct = (Map<String, Object>) json;
        Object a = struct.get("a");
        yield "{a: "
            + (a == null ? "null" : Fields.of(a).text())
            + ", b: "
            + render(struct.get("b"))
            + "}";
      }
      case "mi" -> {
        StringJoiner out = new StringJoiner(", ", "[", "]");
        for (Object entry : (List<Object>) json) {
          List<Object> pair = (List<Object>) entry;
          out.add(
              "{KEY: "
                  + pair.get(0)
                  + ", VALUE: "
                  + (pair.get(1) == null ? "null" : Fields.of(pair.get(1)).text())
                  + "}");
        }
        yield out.toString();
      }
      case "ui" -> {
        Map<String, Object> union = (Map<String, Object>) json;
        Object member = union.containsKey("y") ? union.get("y") : union.get("x");
        yield isInterval(member) ? Fields.of(member).text() : render(member);
      }
      default -> throw new IllegalArgumentException(column);
    };
  }

  // Execution

  /** Every row of {@code query} through the Arrow C stream, as raw Arrow objects. */
  private static List<List<Object>> arrowRows(ClientSession session, String query, long parameters)
      throws IOException {
    long handle = session.prepare(query, parameters);
    try (BufferAllocator allocator = new RootAllocator();
        ArrowArrayStream stream = ArrowArrayStream.allocateNew(allocator)) {
      session.run(handle);
      session.exportStream(handle, stream.memoryAddress());
      List<List<Object>> out = new ArrayList<>();
      try (ArrowReader reader = Data.importArrayStream(allocator, stream)) {
        VectorSchemaRoot root = reader.getVectorSchemaRoot();
        while (reader.loadNextBatch()) {
          for (int row = 0; row < root.getRowCount(); row++) {
            List<Object> cells = new ArrayList<>();
            for (FieldVector vector : root.getFieldVectors()) {
              cells.add(cell(vector, row));
            }
            out.add(cells);
          }
        }
      }
      return out;
    } finally {
      session.closeResult(handle);
    }
  }

  /**
   * The value at {@code index}, read structurally: Arrow Java's nested {@code getObject} needs a
   * Jackson time module that is not on the test class path.
   */
  private static Object cell(ValueVector vector, int index) {
    if (vector instanceof DenseUnionVector union) {
      byte member = union.getTypeId(index);
      return cell(union.getVectorByType(member), union.getOffset(index));
    }
    if (vector.isNull(index)) {
      return null;
    }
    return switch (vector) {
      case FixedSizeListVector list -> {
        List<Object> out = new ArrayList<>();
        int size = list.getListSize();
        for (int k = 0; k < size; k++) {
          out.add(cell(list.getDataVector(), index * size + k));
        }
        yield out;
      }
      case ListVector list -> {
        List<Object> out = new ArrayList<>();
        for (int k = list.getElementStartIndex(index); k < list.getElementEndIndex(index); k++) {
          out.add(cell(list.getDataVector(), k));
        }
        yield out;
      }
      case StructVector struct -> {
        Map<String, Object> out = new LinkedHashMap<>();
        for (FieldVector child : struct.getChildrenFromFields()) {
          out.put(child.getName(), cell(child, index));
        }
        yield out;
      }
      default -> vector.getObject(index);
    };
  }

  private static List<String> rendered(ClientSession session, String query, long parameters)
      throws IOException {
    List<String> out = new ArrayList<>();
    for (List<Object> row : arrowRows(session, query, parameters)) {
      out.add(render(row));
    }
    return out;
  }

  private static void assertRows(String query, List<String> expected) throws IOException {
    List<String> sorted = new ArrayList<>(expected);
    sorted.sort(null);
    for (Config config : CONFIGS) {
      List<String> actual = rendered(VALUES.get(config).session(), query, 0);
      actual.sort(null);
      assertEquals(sorted, actual, config + ": " + query);
    }
  }

  private static void assertOrderedRows(String query, List<String> expected) throws IOException {
    for (Config config : CONFIGS) {
      assertEquals(
          expected, rendered(VALUES.get(config).session(), query, 0), config + ": " + query);
    }
  }

  /** The failure text of {@code query}, on every configuration the same. */
  private static void assertFails(String query, String message) {
    for (Config config : CONFIGS) {
      ClientSession session = VALUES.get(config).session();
      Exception failure =
          assertThrows(Exception.class, () -> arrowRows(session, query, 0), config + ": " + query);
      assertTrue(
          String.valueOf(failure.getMessage()).contains(message),
          config + ": " + query + " failed with " + failure.getMessage());
    }
  }

  private static List<Map<String, Object>> exportableRows() {
    Set<Long> ids = new LinkedHashSet<>(exportableIds);
    List<Map<String, Object>> out = new ArrayList<>();
    for (Map<String, Object> row : rows) {
      if (ids.contains(number(row.get("id")))) {
        out.add(row);
      }
    }
    return out;
  }

  private static String row(Object... cells) {
    StringJoiner out = new StringJoiner(", ", "[", "]");
    for (Object cell : cells) {
      out.add(String.valueOf(cell));
    }
    return out.toString();
  }

  // Scans and export

  @Test
  void topLevelAndNestedValuesKeepTheirSpellingThroughExport() throws IOException {
    List<String> expected = new ArrayList<>();
    for (Map<String, Object> value : exportableRows()) {
      expected.add(
          row(
              number(value.get("id")),
              expectedCell("i", value.get("i")),
              expectedCell("li", value.get("li")),
              expectedCell("ai", value.get("ai")),
              expectedCell("si", value.get("si")),
              expectedCell("mi", value.get("mi")),
              expectedCell("ui", value.get("ui"))));
    }
    assertRows(
        "MATCH (n:N) WHERE n.id IN "
            + exportableList
            + " RETURN n.id, n.i, n.li, n.ai, n.si, n.mi, n.ui",
        expected);
  }

  @Test
  void aNodeValueCarriesItsIntervalProperty() throws IOException {
    Map<Long, String> expected = new TreeMap<>();
    for (Map<String, Object> value : exportableRows()) {
      expected.put(number(value.get("id")), expectedCell("i", value.get("i")));
    }
    String query = "MATCH (n:N) WHERE n.id IN " + exportableList + " RETURN n";
    for (Config config : CONFIGS) {
      Map<Long, String> actual = new TreeMap<>();
      for (List<Object> cells : arrowRows(VALUES.get(config).session(), query, 0)) {
        Map<?, ?> node = (Map<?, ?>) cells.getFirst();
        actual.put(((Number) node.get("id")).longValue(), render(node.get("i")));
      }
      assertEquals(expected, actual, config.toString());
    }
  }

  @Test
  void relationshipPropertiesScanAndCompare() throws IOException {
    List<String> expected = new ArrayList<>();
    for (Map<String, Object> edge : relationships) {
      if (edge.get("i") != null
          && exportable(edge.get("i"))
          && Fields.of(edge.get("i")).total().compareTo(BigInteger.valueOf(DAY)) > 0) {
        expected.add(row(edge.get("src"), edge.get("dst"), Fields.of(edge.get("i")).text()));
      }
    }
    assertFalse(expected.isEmpty());
    StringJoiner sources = new StringJoiner(",", "[", "]");
    for (Map<String, Object> edge : relationships) {
      if (exportable(edge.get("i"))) {
        sources.add(Long.toString((Long) edge.get("src")));
      }
    }
    assertRows(
        "MATCH (a:N)-[t:R]->(b:N) WHERE a.id IN "
            + sources
            + " AND t.i > interval('1 day') RETURN a.id, b.id, t.i",
        expected);
  }

  @Test
  void aVisibleValueBeyondTheNanosecondRangeFailsTheExport() {
    assertFails("MATCH (n:N) RETURN n.i", MainContracts.ARROW_INTERVAL_RANGE);
    assertFails("MATCH (n:N) RETURN n.li", MainContracts.ARROW_INTERVAL_RANGE);
    assertFails("MATCH (n:N) RETURN n", MainContracts.ARROW_INTERVAL_RANGE);
  }

  @Test
  void theEmptyNestedFixtureScansAndExports() throws IOException {
    List<String> expected =
        List.of(
            "[0, [1, 0, 0], null, null, null]",
            "[1, [0, 30, 0], [], null, []]",
            "[2, null, null, null, null]",
            "[3, [0, 3, 14400000000], [], null, null]");
    String query = "MATCH (n:N) RETURN n.id, n.i, n.li, n.ai, n.mi ORDER BY n.id";
    for (Config config : CONFIGS) {
      assertEquals(expected, rendered(EMPTY.get(config).session(), query, 0), config.toString());
      assertEquals(
          List.of("[2]"),
          rendered(
              EMPTY.get(config).session(),
              "MATCH (n:N) WHERE n.i = interval('1 month') RETURN count(*)",
              0),
          config.toString());
    }
  }

  // Comparisons, grouping, order

  @Test
  void comparisonsFollowTheNormalizedRule() throws IOException {
    Fields oneMonth = new Fields(1, 0, 0);
    for (String[] operator :
        new String[][] {
          {"=", "0"}, {"<>", "1"}, {"<", "2"}, {"<=", "3"}, {">", "4"}, {">=", "5"}
        }) {
      List<String> expected = new ArrayList<>();
      for (Map<String, Object> value : rows) {
        if (value.get("i") != null
            && holds(operator[1], Fields.of(value.get("i")).total().compareTo(oneMonth.total()))) {
          expected.add(row(number(value.get("id"))));
        }
      }
      assertRows(
          "MATCH (n:N) WHERE n.i " + operator[0] + " interval('720 hours') RETURN n.id", expected);
    }
  }

  private static boolean holds(String operator, int compared) {
    return switch (operator) {
      case "0" -> compared == 0;
      case "1" -> compared != 0;
      case "2" -> compared < 0;
      case "3" -> compared <= 0;
      case "4" -> compared > 0;
      default -> compared >= 0;
    };
  }

  @Test
  void groupsAndDistinctShowOneCanonicalSpelling() throws IOException {
    Map<BigInteger, Long> counts = new TreeMap<>();
    Map<BigInteger, Fields> canonical = new TreeMap<>();
    long nulls = 0;
    for (Map<String, Object> value : exportableRows()) {
      if (value.get("i") == null) {
        nulls++;
        continue;
      }
      Fields fields = Fields.of(value.get("i"));
      counts.merge(fields.total(), 1L, Long::sum);
      canonical.put(fields.total(), fields.canonical());
    }
    List<String> groups = new ArrayList<>();
    List<String> distinct = new ArrayList<>();
    counts.forEach(
        (total, count) -> {
          groups.add(row(canonical.get(total).text(), count));
          distinct.add(row(canonical.get(total).text()));
        });
    groups.add(row("null", nulls));
    distinct.add(row("null"));
    String filter = "MATCH (n:N) WHERE n.id IN " + exportableList;
    assertRows(filter + " RETURN n.i, count(*)", groups);
    assertRows(filter + " RETURN DISTINCT n.i", distinct);
    assertRows(filter + " RETURN count(DISTINCT n.i)", List.of(row((long) counts.size())));
  }

  @Test
  void orderByUsesTheNormalizedOrderWithStableTies() throws IOException {
    List<Map<String, Object>> sorted = new ArrayList<>(exportableRows());
    Comparator<Map<String, Object>> byValue =
        Comparator.comparing(
            value -> value.get("i") == null ? null : Fields.of(value.get("i")).total(),
            Comparator.nullsLast(Comparator.naturalOrder()));
    sorted.sort(byValue.thenComparingLong(value -> number(value.get("id"))));
    List<String> expected = new ArrayList<>();
    for (Map<String, Object> value : sorted) {
      expected.add(row(number(value.get("id")), expectedCell("i", value.get("i"))));
    }
    assertOrderedRows(
        "MATCH (n:N) WHERE n.id IN " + exportableList + " RETURN n.id, n.i ORDER BY n.i, n.id",
        expected);
  }

  @Test
  void minMaxAndCountUseTheNormalizedOrder() throws IOException {
    Fields min = null;
    Fields max = null;
    long count = 0;
    for (Map<String, Object> value : exportableRows()) {
      if (value.get("i") == null) {
        continue;
      }
      Fields fields = Fields.of(value.get("i"));
      count++;
      min = min == null || fields.total().compareTo(min.total()) < 0 ? fields : min;
      max = max == null || fields.total().compareTo(max.total()) > 0 ? fields : max;
    }
    String filter = "MATCH (n:N) WHERE n.id IN " + exportableList;
    assertRows(
        filter + " RETURN MIN(n.i), MAX(n.i), COUNT(n.i), MIN(DISTINCT n.i), MAX(DISTINCT n.i)",
        List.of(
            row(
                min.canonical().text(),
                max.canonical().text(),
                count,
                min.canonical().text(),
                max.canonical().text())));
  }

  @Test
  void nestedGroupKeysCompareNormalizedAndShowTheCanonicalSpelling() throws IOException {
    Map<String, Long> counts = new TreeMap<>();
    Map<String, String> spelling = new TreeMap<>();
    for (Map<String, Object> value : exportableRows()) {
      Object list = value.get("li");
      String key;
      String canonical;
      if (list == null) {
        key = "null";
        canonical = "null";
      } else {
        StringJoiner keys = new StringJoiner(",");
        StringJoiner shown = new StringJoiner(", ", "[", "]");
        for (Object item : (List<?>) list) {
          keys.add(item == null ? "null" : Fields.of(item).total().toString());
          shown.add(item == null ? "null" : Fields.of(item).canonical().text());
        }
        key = keys.toString();
        canonical = shown.toString();
      }
      counts.merge(key, 1L, Long::sum);
      spelling.put(key, canonical);
    }
    List<String> expected = new ArrayList<>();
    counts.forEach((key, count) -> expected.add(row(spelling.get(key), count)));
    assertRows("MATCH (n:N) WHERE n.id IN " + exportableList + " RETURN n.li, count(*)", expected);
  }

  // Membership

  @Test
  void listAndMapFunctionsCompareNormalized() throws IOException {
    assertRows(
        "RETURN interval('24 hours') IN [interval('1 day')],"
            + " list_contains([interval('1 month')], interval('30 days')),"
            + " list_position([interval('2 days'), interval('1 day')], interval('24 hours')),"
            + " map_extract(map([interval('1 day'), interval('2 days'), interval('24 hours')],"
            + " [1, 2, 3]), interval('24 hours'))",
        List.of("[true, true, 2, [1, 3]]"));
    Fields oneMonth = new Fields(1, 0, 0);
    List<String> expected = new ArrayList<>();
    for (Map<String, Object> value : rows) {
      long position = 0;
      if (value.get("li") != null) {
        List<?> list = (List<?>) value.get("li");
        for (int k = 0; k < list.size() && position == 0; k++) {
          if (list.get(k) != null && Fields.of(list.get(k)).total().equals(oneMonth.total())) {
            position = k + 1;
          }
        }
        // Three-valued membership: a miss over a list with a null element is null.
        Object contains = position > 0 ? true : list.contains(null) ? "null" : false;
        expected.add(row(number(value.get("id")), contains, position));
      } else {
        expected.add(row(number(value.get("id")), "null", "null"));
      }
    }
    assertRows(
        "MATCH (n:N) RETURN n.id, list_contains(n.li, interval('30 days')),"
            + " list_position(n.li, interval('720 hours'))",
        expected);
  }

  // Operators

  @Test
  void everyOperatorOverColumnsAndConstants() throws IOException {
    assertRows(
        "MATCH (n:N) WHERE n.id = 7 RETURN n.i + interval('1 day'), n.i - interval('1 day'),"
            + " n.i * 2, -2 * n.i, n.i / 2, n.i / -1,"
            + " date('2020-01-31') + n.i, n.i + date('2020-01-31'), date('2020-03-31') - n.i,"
            + " timestamp('2020-01-31 12:00:00') + n.i,"
            + " n.i + timestamp('2020-01-31 12:00:00'),"
            + " timestamp('2020-03-31 12:00:00') - n.i",
        List.of(
            row(
                "[1, -1, 3]",
                "[1, -3, 3]",
                "[2, -4, 6]",
                "[-2, 4, -6]",
                "[0, 14, 1]",
                "[-1, 2, -3]",
                LocalDate.of(2020, 2, 27).toEpochDay(),
                LocalDate.of(2020, 2, 27).toEpochDay(),
                LocalDate.of(2020, 3, 2).toEpochDay(),
                "2020-02-27T12:00:00.000003",
                "2020-02-27T12:00:00.000003",
                "2020-03-02T11:59:59.999997")));
  }

  @Test
  void differencesOfDatesAndTimestamps() throws IOException {
    assertRows(
        "RETURN date('2020-03-01') - date('2020-01-01'),"
            + " timestamp('2020-01-02 00:00:01') - timestamp('2020-01-01 00:00:00'),"
            + " timestamp('2020-01-01') - timestamp('2020-01-02 00:00:01')",
        List.of(row(60L, "[0, 1, 1000000]", "[0, -1, -1000000]")));
  }

  // Parameters

  @Test
  void parametersReachEveryTierWithBothWords() throws IOException {
    for (Config config : CONFIGS) {
      ClientSession session = VALUES.get(config).session();
      for (int[] value : new int[][] {{1, -2, 3}, {0, 30, 0}, {-5, 0, -7}}) {
        long parameters = session.createParameters();
        session.setIntervalParameter(parameters, "p", value[0], value[1], value[2]);
        assertEquals(
            List.of(row("[" + value[0] + ", " + value[1] + ", " + value[2] + "]")),
            rendered(session, "RETURN $p", parameters),
            config.toString());
      }
      long parameters = session.createParameters();
      session.setIntervalParameter(parameters, "p", 0, 30, 0);
      List<String> expected = new ArrayList<>();
      BigInteger oneMonth = new Fields(1, 0, 0).total();
      for (Map<String, Object> value : rows) {
        if (value.get("i") != null && Fields.of(value.get("i")).total().equals(oneMonth)) {
          expected.add(row(number(value.get("id"))));
        }
      }
      List<String> actual = rendered(session, "MATCH (n:N) WHERE n.i = $p RETURN n.id", parameters);
      actual.sort(null);
      expected.sort(null);
      assertEquals(expected, actual, config.toString());
    }
  }

  // Errors

  @Test
  void everyErrorIsTheSameOnEveryTier() {
    assertFails(
        "MATCH (n:N) WHERE n.id = 13 RETURN n.i + interval('1 month')",
        "Value 178956970 years 7 months + 1 month is not within INTERVAL range.");
    assertFails("MATCH (n:N) WHERE n.id = 15 RETURN n.i * 2", "is not within INTERVAL range.");
    assertFails("MATCH (n:N) WHERE n.id = 7 RETURN n.i / 0", "Divide by zero");
    assertFails("MATCH (n:N) WHERE n.id = 12 RETURN n.i / -1", "is not within INTERVAL range.");
    assertFails("MATCH (n:N) WHERE n.id = 13 RETURN date('2020-01-01') + n.i", "Date out of range");
    assertFails(
        "MATCH (n:N) WHERE n.id = 15 RETURN date('2020-01-01') + n.i", "is not within DATE range.");
    assertFails(
        "MATCH (n:N) WHERE n.id = 16 RETURN timestamp('2020-01-01') + n.i",
        "is not within TIMESTAMP range.");
  }

  // Nested keys, top-k, membership over columns

  /** {@link #expectedCell} with every interval leaf in its canonical spelling. */
  @SuppressWarnings("unchecked")
  private static String canonicalCell(String column, Object json) {
    if (json == null) {
      return "null";
    }
    return switch (column) {
      case "ai" -> {
        StringJoiner out = new StringJoiner(", ", "[", "]");
        for (Object item : (List<Object>) json) {
          out.add(item == null ? "null" : Fields.of(item).canonical().text());
        }
        yield out.toString();
      }
      case "si" -> {
        Map<String, Object> struct = (Map<String, Object>) json;
        Object a = struct.get("a");
        yield "{a: "
            + (a == null ? "null" : Fields.of(a).canonical().text())
            + ", b: "
            + render(struct.get("b"))
            + "}";
      }
      case "mi" -> {
        StringJoiner out = new StringJoiner(", ", "[", "]");
        for (Object entry : (List<Object>) json) {
          List<Object> pair = (List<Object>) entry;
          out.add(
              "{KEY: "
                  + pair.get(0)
                  + ", VALUE: "
                  + (pair.get(1) == null ? "null" : Fields.of(pair.get(1)).canonical().text())
                  + "}");
        }
        yield out.toString();
      }
      case "ui" -> {
        Map<String, Object> union = (Map<String, Object>) json;
        Object member = union.containsKey("y") ? union.get("y") : union.get("x");
        yield isInterval(member) ? Fields.of(member).canonical().text() : render(member);
      }
      default -> throw new IllegalArgumentException(column);
    };
  }

  @Test
  void arrayStructMapAndUnionKeysGroupNormalized() throws IOException {
    for (String column : List.of("ai", "si", "mi", "ui")) {
      Map<String, Long> counts = new TreeMap<>();
      for (Map<String, Object> value : exportableRows()) {
        counts.merge(canonicalCell(column, value.get(column)), 1L, Long::sum);
      }
      List<String> expected = new ArrayList<>();
      counts.forEach((key, count) -> expected.add(row(key, count)));
      assertRows(
          "MATCH (n:N) WHERE n.id IN " + exportableList + " RETURN n." + column + ", count(*)",
          expected);
      List<String> distinct = new ArrayList<>();
      counts.keySet().forEach(key -> distinct.add(row(key)));
      assertRows(
          "MATCH (n:N) WHERE n.id IN " + exportableList + " RETURN DISTINCT n." + column, distinct);
    }
  }

  @Test
  void groupedMinAndMaxShowTheCanonicalSpelling() throws IOException {
    Map<Long, Fields> min = new TreeMap<>();
    Map<Long, Fields> max = new TreeMap<>();
    for (Map<String, Object> value : exportableRows()) {
      long group = number(value.get("id")) % 3;
      min.putIfAbsent(group, null);
      max.putIfAbsent(group, null);
      if (value.get("i") == null) {
        continue;
      }
      Fields fields = Fields.of(value.get("i"));
      Fields low = min.get(group);
      Fields high = max.get(group);
      min.put(group, low == null || fields.total().compareTo(low.total()) < 0 ? fields : low);
      max.put(group, high == null || fields.total().compareTo(high.total()) > 0 ? fields : high);
    }
    List<String> expected = new ArrayList<>();
    for (long group : min.keySet()) {
      expected.add(
          row(group, min.get(group).canonical().text(), max.get(group).canonical().text()));
    }
    assertRows(
        "MATCH (n:N) WHERE n.id IN " + exportableList + " RETURN n.id % 3, MIN(n.i), MAX(n.i)",
        expected);
  }

  @Test
  void descendingOrderAndTopKAgree() throws IOException {
    List<Map<String, Object>> sorted = new ArrayList<>(exportableRows());
    Comparator<Map<String, Object>> byValue =
        Comparator.comparing(
            value -> value.get("i") == null ? null : Fields.of(value.get("i")).total(),
            Comparator.nullsFirst(Comparator.<BigInteger>naturalOrder().reversed()));
    sorted.sort(byValue.thenComparingLong(value -> number(value.get("id"))));
    List<String> expected = new ArrayList<>();
    for (Map<String, Object> value : sorted) {
      expected.add(row(number(value.get("id")), expectedCell("i", value.get("i"))));
    }
    String query =
        "MATCH (n:N) WHERE n.id IN " + exportableList + " RETURN n.id, n.i ORDER BY n.i DESC, n.id";
    assertOrderedRows(query, expected);
    assertOrderedRows(query + " LIMIT 25", expected.subList(0, 25));
  }

  @Test
  void membershipOverColumnsComparesNormalized() throws IOException {
    BigInteger oneMonth = new Fields(1, 0, 0).total();
    BigInteger oneDay = new Fields(0, 1, 0).total();
    List<String> in = new ArrayList<>();
    for (Map<String, Object> value : rows) {
      if (value.get("i") != null) {
        BigInteger total = Fields.of(value.get("i")).total();
        if (total.equals(oneMonth) || total.equals(oneDay)) {
          in.add(row(number(value.get("id"))));
        }
      }
    }
    assertRows(
        "MATCH (n:N) WHERE n.i IN [interval('720 hours'), interval('24 hours')] RETURN n.id", in);
    List<String> extracted = new ArrayList<>();
    for (Map<String, Object> value : rows) {
      if (value.get("i") != null) {
        boolean equal = Fields.of(value.get("i")).total().equals(oneMonth);
        extracted.add(row(number(value.get("id")), equal ? "[1]" : "[]"));
      }
    }
    assertRows(
        "MATCH (n:N) WHERE n.i IS NOT NULL RETURN n.id,"
            + " map_extract(map([n.i], [1]), interval('30 days'))",
        extracted);
  }

  @Test
  void aStringConstantComparesAsAnInterval() throws IOException {
    BigInteger oneDay = new Fields(0, 1, 0).total();
    List<String> expected = new ArrayList<>();
    for (Map<String, Object> value : rows) {
      if (value.get("i") != null && Fields.of(value.get("i")).total().equals(oneDay)) {
        expected.add(row(number(value.get("id"))));
      }
    }
    assertRows("MATCH (n:N) WHERE n.i = '24 hours' RETURN n.id", expected);
    assertFails(
        "MATCH (n:N) WHERE n.i = 'x' RETURN n.id", "Error occurred during parsing interval.");
  }

  @Test
  void valuesCrossAWithAndListExtraction() throws IOException {
    assertRows(
        "MATCH (n:N) WHERE n.id = 7 WITH n.i AS x RETURN x + x, [x][1]",
        List.of(row("[2, -4, 6]", "[1, -2, 3]")));
    assertRows(
        "RETURN [interval('1 day'), interval('2 days')][2],"
            + " CAST(interval('1 day 02:00:00') AS STRING), CAST(NULL AS INTERVAL)",
        List.of(row("[0, 2, 0]", "1 day 02:00:00", "null")));
  }

  /** A folded constant must equal what the kernels compute for the same operands. */
  @Test
  void aFoldedConstantEqualsTheKernelsOverParameters() throws IOException {
    record Case(String constant, String overParameters, Object left, Object right) {}
    BoundedInterval monthDayHours = new BoundedInterval(1, 2, 3 * 3_600_000_000L);
    BoundedInterval fiveDays = new BoundedInterval(0, 5, 0);
    BoundedInterval oneMonth = new BoundedInterval(1, 0, 0);
    int january31 = (int) LocalDate.of(2020, 1, 31).toEpochDay();
    TimestampMicros january31Noon =
        new TimestampMicros(LocalDate.of(2020, 1, 31).toEpochDay() * DAY + DAY / 2);
    List<Case> cases =
        List.of(
            new Case(
                "interval('1 month 2 days 3 hours') + interval('5 days')",
                "$l + $r",
                monthDayHours,
                fiveDays),
            new Case(
                "interval('1 month 2 days 3 hours') - interval('5 days')",
                "$l - $r",
                monthDayHours,
                fiveDays),
            new Case("interval('1 month 2 days 3 hours') * 2", "$l * $r", monthDayHours, 2L),
            new Case("-3 * interval('5 days')", "$l * $r", -3L, fiveDays),
            new Case("interval('1 month 2 days 3 hours') / 2", "$l / $r", monthDayHours, 2L),
            new Case("interval('5 days') / -1", "$l / $r", fiveDays, -1L),
            new Case("date('2020-01-31') + interval('1 month')", "$l + $r", january31, oneMonth),
            new Case("interval('1 month') + date('2020-01-31')", "$l + $r", oneMonth, january31),
            new Case("date('2020-01-31') - interval('1 month')", "$l - $r", january31, oneMonth),
            new Case(
                "timestamp('2020-01-31 12:00:00') + interval('1 month')",
                "$l + $r",
                january31Noon,
                oneMonth),
            new Case(
                "timestamp('2020-01-31 12:00:00') - interval('1 month')",
                "$l - $r",
                january31Noon,
                oneMonth),
            new Case(
                "date('2020-01-31') - date('2020-01-01')",
                "$l - $r",
                january31,
                (int) LocalDate.of(2020, 1, 1).toEpochDay()),
            new Case(
                "timestamp('2020-01-31 12:00:00') - timestamp('2020-01-31 00:00:00')",
                "$l - $r",
                january31Noon,
                new TimestampMicros(LocalDate.of(2020, 1, 31).toEpochDay() * DAY)));
    for (Config config : CONFIGS) {
      ClientSession session = VALUES.get(config).session();
      for (Case value : cases) {
        long parameters = session.createParameters();
        bindParameter(session, parameters, "l", value.left());
        bindParameter(session, parameters, "r", value.right());
        assertEquals(
            rendered(session, "RETURN " + value.constant(), 0),
            rendered(session, "RETURN " + value.overParameters(), parameters),
            config + ": " + value.constant());
      }
    }
    assertFoldedErrorEqualsKernel(
        "interval('2147483647 days') + interval('1 day')",
        "$l + $r",
        new BoundedInterval(0, Integer.MAX_VALUE, 0),
        new BoundedInterval(0, 1, 0),
        "Value 2147483647 days + 1 day is not within INTERVAL range.");
    assertFoldedErrorEqualsKernel(
        "interval('1 day') / 0", "$l / $r", new BoundedInterval(0, 1, 0), 0L, "Divide by zero");
    assertFoldedErrorEqualsKernel(
        "date('2020-01-01') + interval('2147483647 days')",
        "$l + $r",
        (int) LocalDate.of(2020, 1, 1).toEpochDay(),
        new BoundedInterval(0, Integer.MAX_VALUE, 0),
        "is not within DATE range.");
  }

  private record BoundedInterval(int months, int days, long micros) {}

  private record TimestampMicros(long value) {}

  private static void bindParameter(
      ClientSession session, long parameters, String name, Object value) {
    switch (value) {
      case BoundedInterval interval ->
          session.setIntervalParameter(
              parameters, name, interval.months(), interval.days(), interval.micros());
      case Integer days -> session.setDateParameter(parameters, name, days);
      case Long number -> session.setInt64Parameter(parameters, name, number);
      case TimestampMicros timestamp ->
          session.setTimestampParameter(parameters, name, "TIMESTAMP", timestamp.value());
      default -> throw new IllegalArgumentException("parameter " + value);
    }
  }

  private static void assertFoldedErrorEqualsKernel(
      String constant, String overParameters, Object left, Object right, String message) {
    for (Config config : CONFIGS) {
      ClientSession session = VALUES.get(config).session();
      Exception folded =
          assertThrows(Exception.class, () -> arrowRows(session, "RETURN " + constant, 0));
      assertTrue(
          String.valueOf(folded.getMessage()).contains(message),
          config + ": " + constant + " failed with " + folded.getMessage());
      long parameters = session.createParameters();
      bindParameter(session, parameters, "l", left);
      bindParameter(session, parameters, "r", right);
      Exception kernel =
          assertThrows(
              Exception.class, () -> arrowRows(session, "RETURN " + overParameters, parameters));
      assertTrue(
          String.valueOf(kernel.getMessage()).contains(message),
          config + ": " + overParameters + " failed with " + kernel.getMessage());
    }
  }

  // Multi-batch export and cancellation over the bulk table

  private static final long BULK_ROWS = 131_080;

  private static final String BULK_QUERY =
      "MATCH (b:bulk) RETURN b.id, interval('1 day') * b.id, [interval('1 month') * b.id]";

  private static Open openBulk(Config config) {
    return open(NativeFixtures.bulkDatabase(), config);
  }

  @Test
  void aMultiBatchResultExportsTopLevelAndNestedValues() throws IOException {
    for (Config config : CONFIGS) {
      Open open = openBulk(config);
      try {
        long before = ClientSession.liveExportCount();
        long rowCount = 0;
        for (List<Object> cells : arrowRows(open.session(), BULK_QUERY, 0)) {
          long id = (Long) cells.get(0);
          assertEquals("[0, " + id + ", 0]", render(cells.get(1)), config.toString());
          assertEquals("[[" + id + ", 0, 0]]", render(cells.get(2)), config.toString());
          rowCount++;
        }
        assertEquals(BULK_ROWS, rowCount, config.toString());
        assertEquals(before, ClientSession.liveExportCount(), config.toString());
        assertEquals(
            0, open.database().memoryStatus().pool(MemoryPool.CLIENT_RESULTS).currentBytes());
      } finally {
        open.session().close();
        open.database().close();
      }
    }
  }

  /** Cancelled workers return the batches they still hold when they stop, within a bound. */
  private static void awaitNoClientBytes(Database database, String context) {
    long deadline = System.nanoTime() + java.util.concurrent.TimeUnit.SECONDS.toNanos(20);
    long bytes = database.memoryStatus().pool(MemoryPool.CLIENT_RESULTS).currentBytes();
    while (bytes != 0 && System.nanoTime() < deadline) {
      java.util.concurrent.locks.LockSupport.parkNanos(1_000_000);
      bytes = database.memoryStatus().pool(MemoryPool.CLIENT_RESULTS).currentBytes();
    }
    assertEquals(0, bytes, context);
  }

  @Test
  void aCancelledQueryReleasesItsExportedAndUnreadBatches() throws IOException {
    for (Config config : CONFIGS) {
      Open open = openBulk(config);
      try {
        long before = ClientSession.liveExportCount();
        long handle = open.session().prepare(BULK_QUERY, 0);
        boolean sawCancellation = false;
        long rowsRead = 0;
        try (BufferAllocator allocator = new RootAllocator();
            ArrowArrayStream stream = ArrowArrayStream.allocateNew(allocator)) {
          open.session().run(handle);
          open.session().exportStream(handle, stream.memoryAddress());
          try (ArrowReader reader = Data.importArrayStream(allocator, stream)) {
            assertTrue(reader.loadNextBatch(), config.toString());
            rowsRead = reader.getVectorSchemaRoot().getRowCount();
            assertTrue(rowsRead > 0 && rowsRead < BULK_ROWS, config.toString());
            open.session().cancel(handle);
            try {
              while (reader.loadNextBatch()) {
                rowsRead += reader.getVectorSchemaRoot().getRowCount();
              }
            } catch (IOException cancelled) {
              sawCancellation = true;
              assertTrue(
                  String.valueOf(cancelled.getMessage()).contains("LBJ-processor-cancelled")
                      || String.valueOf(cancelled.getMessage()).toLowerCase().contains("cancel"),
                  cancelled.toString());
            }
          }
        } finally {
          open.session().closeResult(handle);
        }
        assertTrue(sawCancellation, config + " read " + rowsRead + " rows after the cancel");
        assertEquals(before, ClientSession.liveExportCount(), config.toString());
        awaitNoClientBytes(open.database(), config.toString());
      } finally {
        open.session().close();
        open.database().close();
      }
    }
  }
}
