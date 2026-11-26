package io.github.semyonsinchenko.ladybug4j.main;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * Change 120 "Java connection parameters" and "Plans follow parameter types" over the committed
 * benchmark fixture.
 */
@Timeout(120)
class QueryParametersTest {

  private static final String BY_ID = "MATCH (p:Person) WHERE p.ID = $id RETURN p.ID";

  private static Database database;
  private static Connection connection;
  private static List<Long> ids;

  @BeforeAll
  static void open() {
    database =
        Database.open(
            NativeFixtures.benchmarkDatabase(),
            TestDatabases.options(2, 1L << 30, Duration.ofSeconds(20)));
    connection = database.connect();
    ids = new ArrayList<>();
    for (Object[] row :
        rows(connection.query("MATCH (p:Person) RETURN p.ID ORDER BY p.ID LIMIT 6"))) {
      ids.add((Long) row[0]);
    }
    assertEquals(6, ids.size());
  }

  @AfterAll
  static void close() {
    connection.close();
    database.close();
  }

  private static List<Object[]> rows(QueryResult result) {
    return QueryResults.materialize(result).rows();
  }

  private static List<Object> column(QueryResult result) {
    List<Object> values = new ArrayList<>();
    for (Object[] row : rows(result)) {
      values.add(row[0]);
    }
    return values;
  }

  private static QueryParameters id(long value) {
    return QueryParameters.empty().withInt64("id", value);
  }

  @Test
  void oneStatementManyValues() {
    PreparedStatement statement = connection.prepare(BY_ID, id(ids.get(0)));
    for (int i = 0; i < 3; i++) {
      assertEquals(
          List.of(ids.get(i)), column(connection.execute(statement, id(ids.get(i)))), "id " + i);
    }
    assertEquals(1, statement.plannings(), "all executions use the plan built at prepare");
  }

  @Test
  void prepareTimeValuesAreDefaults() {
    PreparedStatement statement = connection.prepare(BY_ID, id(ids.get(0)));
    assertEquals(List.of(ids.get(1)), column(connection.execute(statement, id(ids.get(1)))));
    assertEquals(List.of(ids.get(0)), column(connection.execute(statement)));
  }

  @Test
  void prepareWithoutValues() {
    PreparedStatement statement = connection.prepare(BY_ID);
    assertEquals(0, statement.plannings(), "no plan without values");
    BinderException explain = assertThrows(BinderException.class, statement::explain);
    assertEquals("Parameter id not found.", explain.getMessage());
    BinderException missing =
        assertThrows(BinderException.class, () -> connection.execute(statement));
    assertEquals("Parameter id not found.", missing.getMessage());
    assertEquals(List.of(ids.get(2)), column(connection.execute(statement, id(ids.get(2)))));
    assertEquals(1, statement.plannings());
    assertTrue(!statement.explain().isEmpty());
    BinderException query =
        assertThrows(BinderException.class, () -> connection.query("RETURN $a, $b"));
    assertEquals("Parameter a not found.", query.getMessage());
  }

  /** Change 121: a width change is a new parameter signature, so it plans again. */
  @Test
  void widthChangePlansAgain() {
    PreparedStatement statement =
        connection.prepare("RETURN $x", QueryParameters.empty().withInt64("x", 4));
    QueryResults.Rows int64 = QueryResults.materialize(connection.execute(statement));
    assertEquals(List.of(LogicalTypeId.INT64), int64.types());
    QueryResults.Rows int8 =
        QueryResults.materialize(
            connection.execute(statement, QueryParameters.empty().withInt8("x", -5)));
    assertEquals(List.of(LogicalTypeId.INT8), int8.types());
    assertEquals(-5L, int8.rows().getFirst()[0]);
    assertEquals(2, statement.plannings());
  }

  /** Change 122: an INT64 then a DOUBLE {@code $x} plans again over the DOUBLE comparison. */
  @Test
  void floatingTypeChangePlansAgain() {
    PreparedStatement statement =
        connection.prepare(
            "MATCH (a:Person) WHERE a.ID = $x RETURN a.ID",
            QueryParameters.empty().withInt64("x", 1));
    QueryResults.materialize(connection.execute(statement));
    QueryResults.Rows doubles =
        QueryResults.materialize(
            connection.execute(statement, QueryParameters.empty().withDouble("x", 1.5)));
    assertEquals(List.of(), doubles.rows(), "no INT64 ID equals 1.5");
    assertEquals(2, statement.plannings());
    QueryResults.Rows floats =
        QueryResults.materialize(
            connection.query(
                "RETURN $d, $f",
                QueryParameters.empty().withDouble("d", -0.0).withFloat("f", 0.25f)));
    assertEquals(List.of(LogicalTypeId.DOUBLE, LogicalTypeId.FLOAT), floats.types());
  }

  @Test
  void integerWidthValuesKeepTheirTypes() {
    QueryResults.Rows rows =
        QueryResults.materialize(
            connection.query(
                "RETURN $a, $b, $c, $d",
                QueryParameters.empty()
                    .withInt8("a", -128)
                    .withUInt16("b", 65535)
                    .withUInt64("c", -1L)
                    .withInt32("d", Integer.MIN_VALUE)));
    assertEquals(
        List.of(
            LogicalTypeId.INT8, LogicalTypeId.UINT16, LogicalTypeId.UINT64, LogicalTypeId.INT32),
        rows.types());
    Object[] row = rows.rows().getFirst();
    assertEquals(-128L, row[0]);
    assertEquals(65535L, row[1]);
    assertEquals(-1L, row[2], "UINT64 2^64 - 1 as its 64 bits");
    assertEquals((long) Integer.MIN_VALUE, row[3]);
  }

  @Test
  void outOfRangeIntegerValuesAreRejected() {
    QueryParameters values = QueryParameters.empty();
    assertThrows(IllegalArgumentException.class, () -> values.withInt8("x", 128));
    assertThrows(IllegalArgumentException.class, () -> values.withInt16("x", -32769));
    assertThrows(IllegalArgumentException.class, () -> values.withInt32("x", 1L << 31));
    assertThrows(IllegalArgumentException.class, () -> values.withUInt8("x", -1));
    assertThrows(IllegalArgumentException.class, () -> values.withUInt16("x", 65536));
    assertThrows(IllegalArgumentException.class, () -> values.withUInt32("x", 1L << 32));
  }

  /** Change 123: INT128 and explicit DECIMAL values keep their types and exact values. */
  @Test
  void exactNumericValuesKeepTheirTypes() {
    BigInteger min = BigInteger.ONE.shiftLeft(127).negate();
    QueryResults.Rows rows =
        QueryResults.materialize(
            connection.query(
                "RETURN $b, $d",
                QueryParameters.empty()
                    .withInt128("b", min)
                    .withDecimal("d", BigInteger.valueOf(-12345), 5, 2)));
    assertEquals(List.of(LogicalTypeId.INT128, LogicalTypeId.DECIMAL), rows.types());
    Object[] row = rows.rows().getFirst();
    assertEquals(min, row[0]);
    assertEquals(new BigDecimal("-123.45"), row[1]);
  }

  /**
   * Change 123 "Decimal parameter types": a BigDecimal's own precision and scale; a change plans
   * again.
   */
  @Test
  void decimalParameterTypes() {
    PreparedStatement statement =
        connection.prepare(
            "RETURN $d", QueryParameters.empty().withDecimal("d", new BigDecimal("12.340")));
    List<String> types = new ArrayList<>();
    List<Object> values = new ArrayList<>();
    for (String text : List.of("12.340", "1E+3", "0.05")) {
      try (QueryResult result =
          connection.execute(
              statement, QueryParameters.empty().withDecimal("d", new BigDecimal(text)))) {
        types.add(result.columnLogicalType(0).toString());
        QueryResults.Rows rows = QueryResults.materialize(result);
        values.add(rows.rows().getFirst()[0]);
      }
    }
    assertEquals(List.of("DECIMAL(5, 3)", "DECIMAL(4, 0)", "DECIMAL(2, 2)"), types);
    assertEquals(
        List.of(new BigDecimal("12.340"), new BigDecimal("1000"), new BigDecimal("0.05")), values);
    assertEquals(3, statement.plannings(), "each precision and scale plans once");
    assertThrows(
        IllegalArgumentException.class,
        () -> QueryParameters.empty().withDecimal("d", new BigDecimal("1" + "0".repeat(38))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            QueryParameters.empty().withDecimal("d", new BigDecimal("0." + "0".repeat(38) + "1")));
  }

  /** Change 124 "Timestamp parameter types": each timestamp type is its own plan signature. */
  @Test
  void timestampParameterTypes() {
    PreparedStatement statement =
        connection.prepare(
            "RETURN $t",
            QueryParameters.empty()
                .withTimestamp("t", LocalDateTime.parse("1969-12-31T23:59:59.999999")));
    List<QueryParameters> values =
        List.of(
            QueryParameters.empty()
                .withTimestamp("t", LocalDateTime.parse("1969-12-31T23:59:59.999999")),
            QueryParameters.empty()
                .withTimestampMs("t", LocalDateTime.parse("2020-01-01T00:00:00.123")),
            QueryParameters.empty().withTimestampTz("t", Instant.parse("1970-01-01T00:00:00Z")));
    List<LogicalTypeId> types = new ArrayList<>();
    List<Object> counts = new ArrayList<>();
    for (QueryParameters value : values) {
      QueryResults.Rows rows = QueryResults.materialize(connection.execute(statement, value));
      types.addAll(rows.types());
      counts.add(rows.rows().getFirst()[0]);
    }
    assertEquals(
        List.of(LogicalTypeId.TIMESTAMP, LogicalTypeId.TIMESTAMP_MS, LogicalTypeId.TIMESTAMP_TZ),
        types);
    assertEquals(List.of(-1L, 1_577_836_800_123L, 0L), counts);
    assertEquals(3, statement.plannings(), "each timestamp type plans once");
  }

  /** Change 124 "Timestamp precision is not rounded" and the INT64 range of each unit. */
  @Test
  void timestampValuesAreNeverRoundedOrWrapped() {
    QueryParameters values = QueryParameters.empty();
    LocalDateTime nanosecond = LocalDateTime.parse("2020-01-01T00:00:00.000000001");
    LocalDateTime millisecond = LocalDateTime.parse("2020-01-01T00:00:00.001");
    IllegalArgumentException rejected =
        assertThrows(IllegalArgumentException.class, () -> values.withTimestamp("t", nanosecond));
    assertTrue(rejected.getMessage().startsWith("parameter t:"), rejected.getMessage());
    assertThrows(IllegalArgumentException.class, () -> values.withTimestampSec("t", millisecond));
    assertThrows(IllegalArgumentException.class, () -> values.withTimestampMs("t", nanosecond));
    assertThrows(
        IllegalArgumentException.class,
        () -> values.withTimestampTz("t", Instant.ofEpochSecond(0, 1)));
    assertThrows(
        IllegalArgumentException.class,
        () -> values.withTimestampNs("t", LocalDateTime.parse("2262-04-11T23:47:16.854775808")));
    assertThrows(
        IllegalArgumentException.class,
        () -> values.withTimestampNs("t", LocalDateTime.parse("1677-09-21T00:12:43.145224191")));
    assertThrows(
        IllegalArgumentException.class,
        () -> values.withTimestamp("t", LocalDateTime.parse("+294247-01-10T04:00:54.775808")));
    assertThrows(
        IllegalArgumentException.class, () -> values.withTimestamp("t", LogicalTypeId.DATE, 0));
    // Each unit's INT64 extremes, also those reached from a negative second with a fraction.
    assertEquals(
        values.withTimestamp("t", LogicalTypeId.TIMESTAMP_NS, Long.MIN_VALUE),
        values.withTimestampNs("t", LocalDateTime.parse("1677-09-21T00:12:43.145224192")));
    assertEquals(
        values.withTimestamp("t", LogicalTypeId.TIMESTAMP_NS, Long.MAX_VALUE),
        values.withTimestampNs("t", LocalDateTime.parse("2262-04-11T23:47:16.854775807")));
    assertEquals(
        values.withTimestamp("t", LogicalTypeId.TIMESTAMP, Long.MIN_VALUE),
        values.withTimestamp("t", LocalDateTime.parse("-290308-12-21T19:59:05.224192")));
    assertEquals(
        values.withTimestamp("t", LogicalTypeId.TIMESTAMP_MS, -1),
        values.withTimestampMs("t", LocalDateTime.parse("1969-12-31T23:59:59.999")));
    assertEquals(
        values.withTimestamp("t", LogicalTypeId.TIMESTAMP_SEC, -1),
        values.withTimestampSec("t", LocalDateTime.parse("1969-12-31T23:59:59")));
    assertEquals(
        values.withTimestamp("t", LogicalTypeId.TIMESTAMP_TZ, -1),
        values.withTimestampTz("t", Instant.parse("1969-12-31T23:59:59.999999Z")));
  }

  @Test
  void outOfRangeExactNumericValuesAreRejected() {
    QueryParameters values = QueryParameters.empty();
    assertThrows(
        IllegalArgumentException.class,
        () -> values.withInt128("x", BigInteger.ONE.shiftLeft(127)));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            values.withInt128(
                "x", BigInteger.ONE.shiftLeft(127).negate().subtract(BigInteger.ONE)));
    assertThrows(
        IllegalArgumentException.class, () -> values.withDecimal("x", BigInteger.ONE, 39, 0));
    assertThrows(
        IllegalArgumentException.class, () -> values.withDecimal("x", BigInteger.ONE, 5, 6));
    assertThrows(
        IllegalArgumentException.class,
        () -> values.withDecimal("x", BigInteger.valueOf(-100_000), 5, 2));
    values.withDecimal("x", BigInteger.valueOf(99_999), 5, 2);
  }

  @Test
  void typeChangePlansAgain() {
    PreparedStatement statement =
        connection.prepare("RETURN $x", QueryParameters.empty().withInt64("x", 4));
    QueryResults.Rows int64 = QueryResults.materialize(connection.execute(statement));
    assertEquals(List.of(LogicalTypeId.INT64), int64.types());
    QueryResults.Rows string =
        QueryResults.materialize(
            connection.execute(statement, QueryParameters.empty().withString("x", "Grüße")));
    assertEquals(List.of(LogicalTypeId.STRING), string.types());
    assertEquals("Grüße", string.rows().getFirst()[0]);
    assertEquals(2, statement.plannings());
    QueryResults.Rows again =
        QueryResults.materialize(
            connection.execute(statement, QueryParameters.empty().withString("x", "b")));
    assertEquals("b", again.rows().getFirst()[0]);
    assertEquals(2, statement.plannings(), "the next STRING execution reuses that plan");
    QueryResults.Rows date =
        QueryResults.materialize(
            connection.execute(
                statement, QueryParameters.empty().withDate("x", LocalDate.of(2011, 1, 1))));
    assertEquals(List.of(LogicalTypeId.DATE), date.types());
    QueryResults.Rows nulled =
        QueryResults.materialize(
            connection.execute(statement, QueryParameters.empty().withNull("x")));
    assertEquals(List.of(LogicalTypeId.STRING), nulled.types());
    assertEquals(null, nulled.rows().getFirst()[0]);
  }

  @Test
  void typeChangeThatCannotBind() {
    PreparedStatement statement = connection.prepare(BY_ID, id(ids.get(0)));
    BinderException mismatch =
        assertThrows(
            BinderException.class,
            () -> connection.execute(statement, QueryParameters.empty().withBool("id", true)));
    assertEquals(
        "Binder exception: Type Mismatch: Cannot compare types INT64 and BOOL",
        mismatch.getMessage());
    assertEquals(List.of(ids.get(3)), column(connection.execute(statement, id(ids.get(3)))));
    assertEquals(1, statement.plannings(), "the failed type change published no plan");
  }

  @Test
  void parameterLimitPlansPerExecution() {
    PreparedStatement statement =
        connection.prepare(
            "MATCH (p:Person) RETURN p.ID ORDER BY p.ID LIMIT $n",
            QueryParameters.empty().withInt64("n", 2));
    assertEquals(2, rows(connection.execute(statement)).size());
    assertEquals(
        5, rows(connection.execute(statement, QueryParameters.empty().withInt64("n", 5))).size());
    assertEquals(3, statement.plannings(), "prepare and each execution plan");
  }

  @Test
  void reuseDoesNoPlanning() {
    PreparedStatement statement = connection.prepare(BY_ID, id(ids.get(0)));
    int before = statement.plannings();
    for (int i = 0; i < 4; i++) {
      connection.execute(statement, id(ids.get(i))).close();
    }
    assertEquals(before, statement.plannings());
  }

  @Test
  void invalidValuesAreRejectedWhenSet() {
    assertThrows(IllegalArgumentException.class, () -> QueryParameters.empty().withNull(""));
    assertThrows(
        IllegalArgumentException.class, () -> QueryParameters.empty().withString("s", "a\uD800"));
    assertEquals(
        QueryParameters.empty().withInt64("a", 2),
        QueryParameters.empty().withInt64("a", 1).withInt64("a", 2));
  }

  @Test
  void concurrentExecutionsWithTwoSignaturesOnTwoConnections() throws Exception {
    PreparedStatement statement =
        connection.prepare("RETURN $x", QueryParameters.empty().withInt64("x", 0));
    ExecutorService pool = Executors.newFixedThreadPool(2);
    try (Connection first = database.connect();
        Connection second = database.connect()) {
      Future<?> numbers =
          pool.submit(
              () -> {
                for (long i = 0; i < 40; i++) {
                  List<Object[]> result =
                      rows(first.execute(statement, QueryParameters.empty().withInt64("x", i)));
                  assertEquals(i, result.getFirst()[0]);
                }
              });
      Future<?> strings =
          pool.submit(
              () -> {
                for (int i = 0; i < 40; i++) {
                  List<Object[]> result =
                      rows(
                          second.execute(
                              statement, QueryParameters.empty().withString("x", "s" + i)));
                  assertEquals("s" + i, result.getFirst()[0]);
                }
              });
      numbers.get(60, TimeUnit.SECONDS);
      strings.get(60, TimeUnit.SECONDS);
    } finally {
      pool.shutdownNow();
      assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS));
    }
  }
}
