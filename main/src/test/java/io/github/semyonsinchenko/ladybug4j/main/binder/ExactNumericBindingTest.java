package io.github.semyonsinchenko.ladybug4j.main.binder;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.binder.BoundValue;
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
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The binder-delta scenarios of change 123 over an in-memory catalog: exact numeric property types,
 * literals, decimal type names, common types, decimal arithmetic result types, explicit casts and
 * folding, and the aggregates. The native captures of the same behaviors are the {@code exact-*}
 * entries of the binder corpus.
 */
class ExactNumericBindingTest {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();

  /** Node table {@code T} with the corpus schema's exact numeric properties. */
  private static final CatalogSnapshot CATALOG = catalog();

  private static CatalogSnapshot catalog() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "T",
                "id",
                property("id", LogicalTypeId.INT64),
                property("i64", LogicalTypeId.INT64),
                property("i32", LogicalTypeId.INT32),
                property("i8", LogicalTypeId.INT8),
                property("u64", LogicalTypeId.UINT64),
                property("dbl", LogicalTypeId.DOUBLE),
                property("h", LogicalTypeId.INT128),
                property("u", LogicalTypeId.UINT128),
                property("d", LogicalTypeId.INT64),
                property("d9", LogicalTypeId.INT64),
                property("a", LogicalTypeId.INT64),
                property("b", LogicalTypeId.INT64),
                property("c", LogicalTypeId.INT64),
                property("e", LogicalTypeId.INT64),
                property("g", LogicalTypeId.INT64),
                property("s2", LogicalTypeId.INT64))
            .build();
    for (Map.Entry<String, LogicalType> decimal :
        Map.of(
                "d", LogicalType.decimal(18, 3),
                "d9", LogicalType.decimal(9, 2),
                "a", LogicalType.decimal(10, 2),
                "b", LogicalType.decimal(6, 4),
                "c", LogicalType.decimal(12, 4),
                "e", LogicalType.decimal(20, 2),
                "g", LogicalType.decimal(38, 20),
                "s2", LogicalType.decimal(18, 2))
            .entrySet()) {
      catalog = InMemoryTables.withPropertyType(catalog, "T", decimal.getKey(), decimal.getValue());
    }
    return catalog;
  }

  private static BoundStatement bind(String query) {
    return Binder.bind(BinderFixtures.parse(query), CATALOG, REGISTRY, TestConstants.evaluator());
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

  @Test
  void exactNumericPropertyTypes() {
    assertEquals(
        List.of("n.h : INT128", "n.u : UINT128", "n.d : DECIMAL(18, 3)"),
        columns("MATCH (n:T) RETURN n.h, n.u, n.d"));
  }

  @Test
  void integerLiteralsBeyondInt64AndInt128() {
    assertEquals(
        List.of(
            "9223372036854775808 : INT128",
            "-170141183460469231731687303715884105728 : INT128",
            "170141183460469231731687303715884105728 : UINT128",
            "340282366920938463463374607431768211455 : UINT128"),
        columns(
            "RETURN 9223372036854775808, -170141183460469231731687303715884105728,"
                + " 170141183460469231731687303715884105728,"
                + " 340282366920938463463374607431768211455"));
  }

  @Test
  void foldedDecimalCastConstants() {
    BoundStatementResult result =
        bind("RETURN CAST(1.375 AS DECIMAL(5, 2)) AS d, CAST(-7 AS DECIMAL(4, 1)) AS e")
            .statementResult();
    assertEquals(
        new BoundValue.DecimalValue(138, 0, LogicalType.decimal(5, 2)),
        ((LiteralExpression) result.columns().get(0).expression()).value());
    assertEquals(
        new BoundValue.DecimalValue(-70, -1, LogicalType.decimal(4, 1)),
        ((LiteralExpression) result.columns().get(1).expression()).value());
    assertEquals("d", result.columns().get(0).name());
    assertEquals("e", result.columns().get(1).name());
  }

  @Test
  void castsOutsideTheNumericTypesStayUnsupported() {
    for (String query : List.of("RETURN CAST('1.5' AS DECIMAL(4, 1))", "RETURN to_int128('7')")) {
      assertEquals(
          "LBJ-binder-unsupported-casts",
          assertThrows(UnsupportedFeatureException.class, () -> bind(query), query).diagnosticId());
    }
  }

  @Test
  void aggregatesOverTheExactTypes() {
    assertEquals(
        List.of(
            "SUM(n.h) : INT128",
            "AVG(n.h) : DOUBLE",
            "MIN(n.h) : INT128",
            "MAX(n.h) : INT128",
            "SUM(n.u) : UINT128",
            "AVG(n.u) : DOUBLE",
            "MIN(n.u) : UINT128",
            "MAX(n.u) : UINT128",
            "SUM(n.u64) : UINT128"),
        columns(
            "MATCH (n:T) RETURN SUM(n.h), AVG(n.h), MIN(n.h), MAX(n.h), SUM(n.u), AVG(n.u),"
                + " MIN(n.u), MAX(n.u), SUM(n.u64)"));
    // COUNT over a decimal binds beyond native; SUM, AVG, MIN and MAX keep native's mismatch.
    assertEquals(
        List.of("COUNT(n.s2) : INT64", "COUNT(DISTINCT n.s2) : INT64"),
        columns("MATCH (n:T) RETURN COUNT(n.s2), COUNT(DISTINCT n.s2)"));
    for (String name : List.of("SUM", "AVG", "MIN", "MAX")) {
      assertEquals(
          true,
          failure("MATCH (n:T) RETURN " + name + "(n.s2)")
              .startsWith("Binder exception: Function " + name + " did not receive correct"),
          name);
    }
  }

  @Test
  void decimalTypeNames() {
    assertEquals(
        List.of(
            "CAST(1, DECIMAL(10, 2)) : DECIMAL(10, 2)",
            "CAST(1, DECIMAL(4, 1)) : DECIMAL(4, 1)",
            "CAST(1, DECIMAL(18, 3)) : DECIMAL(18, 3)"),
        columns("RETURN CAST(1 AS DECIMAL(10, 2)), CAST(1, 'NUMERIC(4,1)'), CAST(1 AS DECIMAL)"));
    assertEquals(
        "Binder exception: Precision of DECIMAL/NUMERIC must be a positive integer no greater"
            + " than 38",
        failure("RETURN CAST(1, 'DECIMAL(39, 0)')"));
    assertEquals(
        "Binder exception: Scale of DECIMAL/NUMERIC must be a nonnegative integer no greater than"
            + " the precision",
        failure("RETURN CAST(1, 'DECIMAL(5, 6)')"));
    assertEquals(
        "Binder exception: Only found 1 parameter for NUMERIC/DECIMAL type, expected 2",
        failure("RETURN CAST(1, 'DECIMAL(5)')"));
  }

  @Test
  void commonTypes() {
    assertEquals(
        List.of(
            "+(CAST(n.d9, DECIMAL(10, 3)),CAST(n.i32, DECIMAL(10, 3))) : DECIMAL(10, 3)",
            "EQUALS(CAST(n.a, DECIMAL(12, 4)),n.c) : BOOL",
            "EQUALS(CAST(n.a, DECIMAL(12, 2)),CAST(n.i32, DECIMAL(12, 2))) : BOOL",
            "EQUALS(CAST(n.g, DOUBLE),CAST(n.i64, DOUBLE)) : BOOL",
            "EQUALS(CAST(n.s2, DOUBLE),n.dbl) : BOOL",
            "EQUALS(CAST(n.s2, DOUBLE),CAST(n.h, DOUBLE)) : BOOL",
            "EQUALS(CAST(n.i64, INT128),n.h) : BOOL",
            "EQUALS(CAST(n.h, DOUBLE),CAST(n.u, DOUBLE)) : BOOL"),
        columns(
            "MATCH (n:T) RETURN n.d9 + n.i32, n.a = n.c, n.a = n.i32, n.g = n.i64, n.s2 = n.dbl,"
                + " n.s2 = n.h, n.i64 = n.h, n.h = n.u"));
    assertEquals(
        "Binder exception: Type Mismatch: Cannot compare types UINT128 and UINT64",
        failure("MATCH (n:T) RETURN n.u = n.u64"));
  }

  @Test
  void decimalArithmeticResultTypes() {
    assertEquals(
        List.of(
            "+(CAST(n.a, DECIMAL(13, 5)),CAST(n.b, DECIMAL(13, 5))) : DECIMAL(13, 5)",
            "-(CAST(n.a, DECIMAL(11, 3)),CAST(1, DECIMAL(11, 3))) : DECIMAL(11, 3)",
            "*(n.a,n.b) : DECIMAL(17, 6)",
            "%(CAST(n.a, DECIMAL(6, 4)),n.b) : DECIMAL(6, 4)",
            "NEGATE(n.a) : DECIMAL(10, 2)",
            "/(CAST(n.a, DOUBLE),CAST(n.b, DOUBLE)) : DOUBLE"),
        columns("MATCH (n:T) RETURN n.a + n.b, n.a - 1, n.a * n.b, n.a % n.b, -n.a, n.a / n.b"));
    assertEquals(
        "Overflow exception: Resulting precision of decimal multiplication greater than 38",
        failure("MATCH (n:T) RETURN n.e * n.e"));
  }

  @Test
  void explicitCastsAndFolding() {
    assertEquals(
        List.of(
            "CAST(n.i64, DECIMAL(20, 2)) : DECIMAL(20, 2)",
            "CAST(n.d, INT32) : INT32",
            "TO_INT128(n.u64) : INT128",
            "TO_UINT128(n.i8) : UINT128",
            "CAST(n.d, DOUBLE) : DOUBLE"),
        columns(
            "MATCH (n:T) RETURN CAST(n.i64 AS DECIMAL(20, 2)), CAST(n.d AS INT32),"
                + " to_int128(n.u64), to_uint128(n.i8), CAST(n.d, 'DOUBLE')"));
    assertEquals(
        "Overflow exception: To Decimal Cast Failed: 1000 is not in DECIMAL(4, 1) range",
        failure("RETURN CAST(1000 AS DECIMAL(4, 1))"));
    assertEquals(
        "Overflow exception: Cannot cast negative value to UINT128.",
        failure("RETURN CAST(-1 AS UINT128)"));
    assertEquals(
        "Overflow exception: Value 170141183460469231731687303715884105728 is not within INT128"
            + " range.",
        failure("RETURN CAST(170141183460469231731687303715884105728 AS INT128)"));
    assertEquals(
        "Catalog exception: function TO_DECIMAL does not exist.", failure("RETURN to_decimal(1)"));
    assertEquals(
        List.of("TO_INT64(CAST(n.d, DOUBLE)) : INT64"),
        columns("MATCH (n:T) RETURN to_int64(n.d)"));
  }
}
