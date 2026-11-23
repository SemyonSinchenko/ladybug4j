package io.github.semyonsinchenko.ladybug4j.main.binder;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.ParameterExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.binder.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.binder.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import io.github.semyonsinchenko.ladybug4j.storage.InMemoryTables;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The binder-delta scenarios of change 124 over an in-memory catalog: timestamp property types,
 * literal conversion with native's offset rule, string constants compared with timestamps, common
 * types, explicit casts and their folding, aggregates, and timestamp parameters. The native
 * captures of the same behaviors are the {@code temporal-*} entries of the binder corpus; the
 * scenarios where Ladybug4j fails earlier than or beyond native are pinned only here.
 */
class TimestampBindingTest {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();

  /**
   * {@code Person} with a {@code TIMESTAMP} {@code creationDate}, as in the benchmark schema, and
   * {@code T} with the corpus schema's temporal properties.
   */
  private static final CatalogSnapshot CATALOG = catalog();

  private static CatalogSnapshot catalog() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "Person",
                "ID",
                property("ID", LogicalTypeId.INT64),
                property("firstName", LogicalTypeId.STRING),
                property("creationDate", LogicalTypeId.INT64))
            .node(
                "T",
                "id",
                property("id", LogicalTypeId.INT64),
                property("i64", LogicalTypeId.INT64),
                property("str", LogicalTypeId.STRING),
                property("d", LogicalTypeId.DATE),
                property("ts", LogicalTypeId.INT64),
                property("sec", LogicalTypeId.INT64),
                property("ms", LogicalTypeId.INT64),
                property("ns", LogicalTypeId.INT64),
                property("tz", LogicalTypeId.INT64))
            .build();
    catalog =
        InMemoryTables.withPropertyType(
            catalog, "Person", "creationDate", LogicalType.of(LogicalTypeId.TIMESTAMP));
    for (Map.Entry<String, LogicalTypeId> timestamp :
        Map.of(
                "ts", LogicalTypeId.TIMESTAMP,
                "sec", LogicalTypeId.TIMESTAMP_SEC,
                "ms", LogicalTypeId.TIMESTAMP_MS,
                "ns", LogicalTypeId.TIMESTAMP_NS,
                "tz", LogicalTypeId.TIMESTAMP_TZ)
            .entrySet()) {
      catalog =
          InMemoryTables.withPropertyType(
              catalog, "T", timestamp.getKey(), LogicalType.of(timestamp.getValue()));
    }
    return catalog;
  }

  private static BoundRegularQuery bind(String query) {
    return bind(query, ParameterValues.empty());
  }

  private static BoundRegularQuery bind(String query, ParameterValues parameters) {
    return (BoundRegularQuery)
        Binder.bind(
            BinderFixtures.parse(query), CATALOG, REGISTRY, TestConstants.evaluator(), parameters);
  }

  private static NormalizedQueryPart part(BoundRegularQuery query) {
    return query.singleQueries().getFirst().queryParts().getFirst();
  }

  private static List<BoundExpression> items(String query) {
    return part(bind(query)).projectionBody().projectionExpressions();
  }

  private static BoundExpression predicate(BoundRegularQuery query) {
    return ((BoundMatchClause) part(query).readingClauses().getFirst()).predicate().orElseThrow();
  }

  /** Each result column as {@code name : type}. */
  private static List<String> columns(String query) {
    List<String> out = new ArrayList<>();
    for (BoundStatementResult.Column column : bind(query).statementResult().columns()) {
      out.add(column.name() + " : " + column.type());
    }
    return out;
  }

  private static String failure(String query) {
    return assertThrows(BinderException.class, () -> bind(query), query).getMessage();
  }

  private static BoundValue.TimestampValue timestamp(BoundExpression expression) {
    return assertInstanceOf(
        BoundValue.TimestampValue.class,
        assertInstanceOf(LiteralExpression.class, expression).value());
  }

  @Test
  void timestampPropertyTypes() {
    assertEquals(
        List.of(
            "p.creationDate : TIMESTAMP",
            "n.sec : TIMESTAMP_SEC",
            "n.ms : TIMESTAMP_MS",
            "n.ns : TIMESTAMP_NS",
            "n.tz : TIMESTAMP_TZ"),
        columns("MATCH (p:Person), (n:T) RETURN p.creationDate, n.sec, n.ms, n.ns, n.tz"));
    for (BoundExpression item : items("MATCH (n:T) RETURN n.ts, n.sec, n.ms, n.ns, n.tz")) {
      assertEquals(PhysicalTypeId.INT64, item.type().physicalType());
    }
  }

  @Test
  void timestampComparisonBindsTheTimestampOverload() {
    BoundExpression comparison =
        predicate(
            bind("MATCH (p:Person) WHERE p.creationDate = timestamp('2012-01-01') RETURN p.ID"));
    ScalarFunctionExpression equals = assertInstanceOf(ScalarFunctionExpression.class, comparison);
    assertEquals(
        List.of(LogicalTypeId.TIMESTAMP, LogicalTypeId.TIMESTAMP),
        equals.overload().parameterTypes());
    assertInstanceOf(PropertyExpression.class, equals.children().get(0));
    assertEquals(1325376000000000L, timestamp(equals.children().get(1)).value());
    // < and > bind over timestamps, which are orderable leaves.
    assertEquals(
        "LESS_THAN(n.ts,n.ts)", items("MATCH (n:T) RETURN n.ts < n.ts").getFirst().render());
  }

  @Test
  void windowLiteral() {
    BoundExpression item = items("RETURN timestamp('2024-06-01 00:00:00.000001')").getFirst();
    assertEquals(
        new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP, 1717200000000001L), timestamp(item));
    assertEquals(LogicalType.of(LogicalTypeId.TIMESTAMP), item.type());
    assertEquals(
        List.of("TIMESTAMP(2024-06-01 00:00:00.000001) : TIMESTAMP"),
        columns("RETURN timestamp('2024-06-01 00:00:00.000001')"));
  }

  /**
   * Every timestamp type applies the UTC offset, beyond native, whose {@code TIMESTAMP} parser
   * ignores it and binds 0 for the first item (corpus entry {@code temporal-literal-offsets},
   * change 135.17 D14).
   */
  @Test
  void offsets() {
    String query =
        "RETURN timestamp('1970-01-01 00:00:00-10'),"
            + " CAST('1970-01-01 00:00:00-10' AS TIMESTAMP_TZ),"
            + " CAST('1970-01-01 00:00:00-10' AS TIMESTAMP),"
            + " CAST('1970-01-01 00:00:00-10', 'TIMESTAMP'),"
            + " CAST('1970-01-01 00:00:00-10' AS TIMESTAMP_SEC),"
            + " CAST('1970-01-01 00:00:00-10' AS TIMESTAMP_MS),"
            + " CAST('1970-01-01 00:00:00-10' AS TIMESTAMP_NS)";
    List<BoundExpression> items = items(query);
    assertEquals(
        new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP, 36_000_000_000L),
        timestamp(items.get(0)));
    assertEquals("1970-01-01 10:00:00", timestamp(items.get(0)).render());
    assertEquals(
        new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP_TZ, 36_000_000_000L),
        timestamp(items.get(1)));
    assertEquals("1970-01-01 10:00:00+00", timestamp(items.get(1)).render());
    assertEquals(
        new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP, 36_000_000_000L),
        timestamp(items.get(2)));
    assertEquals(
        new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP, 36_000_000_000L),
        timestamp(items.get(3)));
    assertEquals(
        new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP_SEC, 36_000L),
        timestamp(items.get(4)));
    assertEquals(
        new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP_MS, 36_000_000L),
        timestamp(items.get(5)));
    assertEquals(
        new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP_NS, 36_000_000_000_000L),
        timestamp(items.get(6)));
    // The column names stay native's.
    assertEquals(
        List.of(
            "TIMESTAMP(1970-01-01 00:00:00-10) : TIMESTAMP",
            "CAST(1970-01-01 00:00:00-10, TIMESTAMP_TZ) : TIMESTAMP_TZ"),
        columns(
            "RETURN timestamp('1970-01-01 00:00:00-10'),"
                + " CAST('1970-01-01 00:00:00-10' AS TIMESTAMP_TZ)"));
  }

  /** Native's offset forms, each applied to a TIMESTAMP (corpus temporal-literal-offset-forms). */
  @Test
  void offsetFormsApplyToTimestamp() {
    List<BoundExpression> items =
        items(
            "RETURN timestamp('2020-01-02T03:04:05+0130'), timestamp('2020-01-02"
                + " 03:04:05+01:30'), timestamp('2020-01-02T03:04:05Z+01'),"
                + " timestamp('2020-01-02 03:04:05-00:30'), timestamp('2020-01-02 03:04:05Z')");
    List<String> rendered = new ArrayList<>();
    for (BoundExpression item : items) {
      rendered.add(timestamp(item).render());
    }
    assertEquals(
        List.of(
            "2020-01-02 01:34:05",
            "2020-01-02 01:34:05",
            "2020-01-02 02:04:05",
            "2020-01-02 03:34:05",
            "2020-01-02 03:04:05"),
        rendered);
  }

  /**
   * A string constant compared with a TIMESTAMP folds by the same rule, so the offset moves it
   * (beyond native).
   */
  @Test
  void stringConstantComparedWithATimestampAppliesTheOffset() {
    ScalarFunctionExpression comparison =
        assertInstanceOf(
            ScalarFunctionExpression.class,
            predicate(
                bind(
                    "MATCH (p:Person) WHERE p.creationDate >= '2012-01-01 00:00:00+02' RETURN"
                        + " p.ID")));
    assertEquals(1325368800000000L, timestamp(comparison.children().get(1)).value());
  }

  /** An offset that moves a value out of the INT64 range fails, for TIMESTAMP too. */
  @Test
  void offsetOverflowFailsForTimestamp() {
    assertEquals(
        "Conversion exception: Error occurred during parsing TIMESTAMP. Given:"
            + " \"294247-01-10 04:00:54.775807-01\". Expected format:"
            + " (YYYY-MM-DD hh:mm:ss[.zzzzzz][+-TT[:tt]])",
        failure("RETURN timestamp('294247-01-10 04:00:54.775807-01')"));
  }

  @Test
  void nativeGrammar() {
    List<BoundExpression> items =
        items(
            "RETURN timestamp('2020/01/02T03:04:05.1234567Z'), CAST('2020-01-02' AS"
                + " TIMESTAMP_SEC), CAST('1970-01-01 00:00:00.0046' AS TIMESTAMP_MS),"
                + " CAST('2020-01-02' , 'TIMESTAMP_S')");
    assertEquals(1577934245123456L, timestamp(items.get(0)).value());
    assertEquals(1577923200L, timestamp(items.get(1)).value());
    assertEquals(
        new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP_MS, 4), timestamp(items.get(2)));
    assertEquals(
        new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP_SEC, 1577923200L),
        timestamp(items.get(3)));
  }

  @Test
  void invalidTimestamp() {
    assertEquals(
        "Conversion exception: Error occurred during parsing TIMESTAMP. Given: \"2020-01-01"
            + " 24:00:00\". Expected format: (YYYY-MM-DD hh:mm:ss[.zzzzzz][+-TT[:tt]])",
        failure("RETURN timestamp('2020-01-01 24:00:00')"));
    assertEquals(
        "Conversion exception: Error occurred during parsing TIMESTAMP_NS. Given: \"x\"."
            + " Expected format: (YYYY-MM-DD hh:mm:ss[.zzzzzz][+-TT[:tt]])",
        failure("RETURN CAST('x' AS TIMESTAMP_NS)"));
  }

  @Test
  void foldedTimestampCastConstant() {
    BoundExpression item = items("RETURN CAST(DATE('2020-01-02') AS TIMESTAMP_MS) AS t").getFirst();
    assertEquals(
        new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP_MS, 1577923200000L), timestamp(item));
    assertEquals(
        List.of("t : TIMESTAMP_MS"),
        columns("RETURN CAST(DATE('2020-01-02') AS TIMESTAMP_MS) AS t"));
    // Native's rounding: truncation toward zero to TIMESTAMP_MS, floor by day to DATE.
    List<BoundExpression> rounding =
        items(
            "RETURN CAST(CAST('1969-12-31 23:59:59.999999' AS TIMESTAMP) AS TIMESTAMP_MS),"
                + " CAST(CAST('1969-12-31 23:59:59.999999' AS TIMESTAMP) AS DATE)");
    assertEquals(0, timestamp(rounding.get(0)).value());
    assertEquals(
        new BoundValue.DateValue(-1),
        assertInstanceOf(LiteralExpression.class, rounding.get(1)).value());
  }

  /** Beyond native, which binds the wrapped value {@code 1677-09-21 00:25:26.290449}. */
  @Test
  void foldingOverflow() {
    assertEquals(
        "Overflow exception: Value 9223372800000000 * 1000 is not within INT64 range.",
        failure("RETURN CAST(CAST('2262-04-12' AS TIMESTAMP) AS TIMESTAMP_NS)"));
  }

  @Test
  void stringConstantComparedWithATimestamp() {
    ScalarFunctionExpression comparison =
        assertInstanceOf(
            ScalarFunctionExpression.class,
            predicate(bind("MATCH (p:Person) WHERE p.creationDate >= '2012-01-01' RETURN p.ID")));
    assertEquals(
        List.of(LogicalTypeId.TIMESTAMP, LogicalTypeId.TIMESTAMP),
        comparison.overload().parameterTypes());
    assertInstanceOf(PropertyExpression.class, comparison.children().get(0));
    BoundExpression constant = comparison.children().get(1);
    assertEquals(1325376000000000L, timestamp(constant).value());
    // The folded constant keeps native's name of the comparison's cast.
    assertEquals("CAST(2012-01-01, TIMESTAMP)", constant.alias());
    // TIMESTAMP_NS applies the offset.
    ScalarFunctionExpression ns =
        assertInstanceOf(
            ScalarFunctionExpression.class,
            predicate(bind("MATCH (n:T) WHERE n.ns > '2020-01-01 00:00:00+01' RETURN n.id")));
    assertEquals(
        new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP_NS, 1577833200000000000L),
        timestamp(ns.children().get(1)));
  }

  /** Earlier than native, which fails on the first evaluated row. */
  @Test
  void invalidStringConstantComparedWithATimestamp() {
    assertEquals(
        "Conversion exception: Error occurred during parsing TIMESTAMP. Given: \"x\". Expected"
            + " format: (YYYY-MM-DD hh:mm:ss[.zzzzzz][+-TT[:tt]])",
        failure("MATCH (p:Person) WHERE p.creationDate > 'x' RETURN p.ID"));
  }

  @Test
  void mixedComparisons() {
    assertEquals(
        List.of(
            "LESS_THAN(CAST(n.d, TIMESTAMP),n.ts)",
            "EQUALS(CAST(n.ns, TIMESTAMP),n.ts)",
            "LESS_THAN(CAST(n.sec, TIMESTAMP_MS),n.ms)",
            "GREATER_THAN(CAST(n.d, TIMESTAMP_TZ),n.tz)"),
        items("MATCH (n:T) RETURN n.d < n.ts, n.ns = n.ts, n.sec < n.ms, n.d > n.tz").stream()
            .map(BoundExpression::render)
            .toList());
  }

  @Test
  void timestampAgainstANumber() {
    assertEquals(
        "Binder exception: Type Mismatch: Cannot compare types TIMESTAMP and INT64",
        failure("MATCH (n:T) WHERE n.ts > n.i64 RETURN n.id"));
  }

  @Test
  void castOfAColumn() {
    assertEquals(
        List.of(
            "CAST(n.ts, DATE) : DATE",
            "CAST(n.ns, TIMESTAMP_MS) : TIMESTAMP_MS",
            "CAST(n.d, TIMESTAMP_SEC) : TIMESTAMP_SEC"),
        columns(
            "MATCH (n:T) RETURN CAST(n.ts AS DATE), CAST(n.ns AS TIMESTAMP_MS), CAST(n.d,"
                + " 'TIMESTAMP_S')"));
    ScalarFunctionExpression cast =
        assertInstanceOf(
            ScalarFunctionExpression.class,
            items("MATCH (n:T) RETURN CAST(n.sec AS TIMESTAMP)").getFirst());
    assertEquals(ScalarImplementation.CAST_TO_TIMESTAMP, cast.overload().scalarImplementation());
    // A cast to the argument's own type is the argument, as native names it.
    assertEquals(List.of("n.d : DATE"), columns("MATCH (n:T) RETURN CAST(n.d AS DATE)"));
  }

  @Test
  void noNumericCast() {
    assertEquals(
        "Conversion exception: Unsupported casting function from TIMESTAMP to INT64.",
        failure("MATCH (n:T) RETURN CAST(n.ts AS INT64)"));
    assertEquals(
        "Conversion exception: Unsupported casting function from INT64 to TIMESTAMP_MS.",
        failure("MATCH (n:T) RETURN CAST(n.i64 AS TIMESTAMP_MS)"));
  }

  @Test
  void timestampCastsThatStayUnsupported() {
    for (String query :
        List.of(
            "MATCH (p:Person) RETURN CAST(p.firstName AS TIMESTAMP)",
            "MATCH (p:Person) RETURN timestamp(p.firstName)",
            "MATCH (p:Person) RETURN CAST(p.creationDate AS STRING)",
            "MATCH (p:Person) WHERE p.creationDate > p.firstName RETURN p.ID")) {
      assertEquals(
          "LBJ-binder-unsupported-casts",
          assertThrows(UnsupportedFeatureException.class, () -> bind(query), query).diagnosticId());
    }
  }

  @Test
  void timestampAggregateTypes() {
    assertEquals(
        List.of(
            "MIN(n.ts) : TIMESTAMP",
            "MAX(n.ns) : TIMESTAMP_NS",
            "COUNT(n.tz) : INT64",
            "MIN(n.sec) : TIMESTAMP_SEC",
            "MAX(DISTINCT n.ms) : TIMESTAMP_MS"),
        columns(
            "MATCH (n:T) RETURN MIN(n.ts), MAX(n.ns), COUNT(n.tz), MIN(n.sec), MAX(DISTINCT"
                + " n.ms)"));
    for (String function : List.of("SUM", "AVG")) {
      assertTrue(
          failure("MATCH (n:T) RETURN " + function + "(n.ts)")
              .startsWith(
                  "Binder exception: Function "
                      + function
                      + " did not receive correct arguments:\nActual:   (TIMESTAMP)"));
    }
  }

  @Test
  void timestampPropertyIsReadable() {
    BoundExpression node = items("MATCH (p:Person) RETURN p").getFirst();
    LogicalType.StructTypeInfo fields =
        assertInstanceOf(LogicalType.StructTypeInfo.class, node.type().extraTypeInfo());
    assertTrue(
        fields.fields().stream()
            .anyMatch(
                field ->
                    field.name().equals("creationDate")
                        && field.type().equals(LogicalType.of(LogicalTypeId.TIMESTAMP))),
        node.type().toString());
  }

  @Test
  void timestampParameterInAComparison() {
    BoundRegularQuery query =
        bind(
            "MATCH (p:Person) WHERE p.creationDate > $t RETURN p.ID",
            ParameterValues.of(
                Map.of("t", new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP_TZ, 0))));
    ScalarFunctionExpression comparison =
        assertInstanceOf(ScalarFunctionExpression.class, predicate(query));
    assertEquals("GREATER_THAN(p.creationDate,CAST($t, TIMESTAMP))", comparison.render());
    ScalarFunctionExpression cast =
        assertInstanceOf(ScalarFunctionExpression.class, comparison.children().get(1));
    ParameterExpression parameter =
        assertInstanceOf(ParameterExpression.class, cast.children().getFirst());
    assertEquals(LogicalType.of(LogicalTypeId.TIMESTAMP_TZ), parameter.type());
  }

  @Test
  void timestampValuesAndParameterTypes() {
    assertThrows(
        IllegalArgumentException.class,
        () -> new BoundValue.IntegerValue(LogicalTypeId.TIMESTAMP, 0));
    assertThrows(
        IllegalArgumentException.class,
        () -> new BoundValue.TimestampValue(LogicalTypeId.INT64, 0));
    for (LogicalTypeId type :
        List.of(
            LogicalTypeId.TIMESTAMP,
            LogicalTypeId.TIMESTAMP_SEC,
            LogicalTypeId.TIMESTAMP_MS,
            LogicalTypeId.TIMESTAMP_NS,
            LogicalTypeId.TIMESTAMP_TZ)) {
      assertEquals(
          LogicalType.of(type), ParameterValues.typeOf(new BoundValue.TimestampValue(type, 1)));
    }
    assertEquals(
        "2262-04-11 23:47:16.854775",
        new BoundValue.TimestampValue(LogicalTypeId.TIMESTAMP_NS, Long.MAX_VALUE).render());
  }
}
