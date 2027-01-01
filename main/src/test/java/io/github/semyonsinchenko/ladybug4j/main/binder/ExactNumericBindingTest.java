package io.github.semyonsinchenko.ladybug4j.main.binder;

import static io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog.property;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogSnapshot;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestCatalog;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The exact numeric binding scenarios over an in-memory catalog: exact numeric property types,
 * literals, decimal type names, common types, decimal arithmetic result types, explicit casts and
 * folding, and the aggregates. The native captures of the same behaviors are the {@code exact-*}
 * entries of the binder corpus.
 */
class ExactNumericBindingTest {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();

  /** Node table {@code T} with the corpus schema's exact numeric properties. */
  private static final CatalogSnapshot CATALOG = catalog();

  private static CatalogSnapshot catalog() {
    return new TestCatalog()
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
            property("d", LogicalType.decimal(18, 3)),
            property("d4", LogicalType.decimal(4, 1)),
            property("d9", LogicalType.decimal(9, 2)),
            property("d38", LogicalType.decimal(38, 10)),
            property("a", LogicalType.decimal(10, 2)),
            property("b", LogicalType.decimal(6, 4)),
            property("c", LogicalType.decimal(12, 4)),
            property("e", LogicalType.decimal(20, 2)),
            property("g", LogicalType.decimal(38, 20)),
            property("s2", LogicalType.decimal(18, 2)))
        .build();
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
  void castsFromStringBind() {
    assertEquals(
        List.of(
            "CAST(1.25, DECIMAL(4, 1)) : DECIMAL(4, 1)",
            "TO_INT128(7) : INT128",
            "CAST(n.s2, STRING) : STRING"),
        columns(
            "MATCH (n:T) RETURN CAST('1.25' AS DECIMAL(4, 1)), to_int128('7'), CAST(n.s2 AS"
                + " STRING)"));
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
    // COUNT over a decimal binds beyond native, as SUM, AVG, MIN and MAX do
    // (decimalAggregateTypes).
    assertEquals(
        List.of("COUNT(n.s2) : INT64", "COUNT(DISTINCT n.s2) : INT64"),
        columns("MATCH (n:T) RETURN COUNT(n.s2), COUNT(DISTINCT n.s2)"));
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
            // Beyond native: native binds +(CAST(n.d9, DECIMAL(10, 3)),
            // CAST(n.i32, DECIMAL(10, 3))).
            "+(CAST(n.d9, DECIMAL(13, 2)),CAST(n.i32, DECIMAL(13, 2))) : DECIMAL(13, 2)",
            "EQUALS(CAST(n.a, DECIMAL(12, 4)),n.c) : BOOL",
            "EQUALS(CAST(n.a, DECIMAL(12, 2)),CAST(n.i32, DECIMAL(12, 2))) : BOOL",
            // Beyond native: exact operands whose native common type is
            // DOUBLE compare exactly; native binds EQUALS(CAST(n.g, DOUBLE),CAST(n.i64, DOUBLE)),
            // EQUALS(CAST(n.s2, DOUBLE),CAST(n.h, DOUBLE)) and EQUALS(CAST(n.h, DOUBLE),CAST(n.u,
            // DOUBLE)).
            "EQUALS(n.g,CAST(n.i64, INT128)) : BOOL",
            "EQUALS(CAST(n.s2, DOUBLE),n.dbl) : BOOL",
            "EQUALS(CAST(n.s2, DECIMAL(38, 2)),n.h) : BOOL",
            "EQUALS(CAST(n.i64, INT128),n.h) : BOOL",
            "EQUALS(n.h,n.u) : BOOL"),
        columns(
            "MATCH (n:T) RETURN n.d9 + n.i32, n.a = n.c, n.a = n.i32, n.g = n.i64, n.s2 = n.dbl,"
                + " n.s2 = n.h, n.i64 = n.h, n.h = n.u"));
    assertEquals(
        "Binder exception: Type Mismatch: Cannot compare types UINT128 and UINT64",
        failure("MATCH (n:T) RETURN n.u = n.u64"));
  }

  /**
   * Every exact pair native compares over {@code DOUBLE} binds the exact comparison overload over
   * operands cast exactly: a narrower integer to {@code INT128}, a narrower decimal to precision
   * 38; the result stays {@code BOOL}. Arithmetic common types do not change.
   */
  @Test
  void mismatchedExactComparisonsBindExactly() {
    assertEquals(
        List.of(
            "LESS_THAN(n.u,CAST(n.i64, INT128)) : BOOL",
            "GREATER_THAN_EQUALS(CAST(n.i8, INT128),n.u) : BOOL",
            "NOT_EQUALS(n.u,n.h) : BOOL",
            "LESS_THAN_EQUALS(CAST(n.d, DECIMAL(38, 3)),n.u) : BOOL",
            "GREATER_THAN(n.g,n.h) : BOOL",
            "EQUALS(n.g,CAST(5, DECIMAL(38, 0))) : BOOL",
            "EQUALS(CAST(n.u64, INT128),n.g) : BOOL",
            // Native's exact common types are unchanged.
            "GREATER_THAN(CAST(n.e, DECIMAL(38, 20)),n.g) : BOOL",
            "EQUALS(CAST(n.i8, DECIMAL(38, 20)),n.g) : BOOL"),
        columns(
            "MATCH (n:T) RETURN n.u < n.i64, n.i8 >= n.u, n.u <> n.h, n.d <= n.u, n.g > n.h,"
                + " n.g = CAST(5 AS DECIMAL(38, 0)), n.u64 = n.g, n.e > n.g, n.i8 = n.g"));
    // Arithmetic keeps native's overload matching: INT128 + UINT128 still has no overload.
    org.junit.jupiter.api.Assertions.assertTrue(
        failure("MATCH (n:T) RETURN n.h + n.u")
            .startsWith("Binder exception: Cannot match a built-in function for given function +"));
  }

  /**
   * An exact comparison of a {@code UINT128} primary key with an {@code INT128} constant is no
   * primary-key lookup candidate, since -1 as {@code INT128} has the words of the {@code UINT128}
   * maximum; a constant of the key's own type still is one.
   */
  @Test
  void mismatchedExactEqualityIsNoPrimaryKeyCandidate() {
    CatalogSnapshot catalog =
        new TestCatalog()
            .node(
                "P", "k", property("k", LogicalTypeId.UINT128), property("x", LogicalTypeId.INT64))
            .build();
    java.util.function.Function<String, String> plan =
        query ->
            io.github.semyonsinchenko.ladybug4j.planner.Planner.plan(
                    Binder.bind(
                        BinderFixtures.parse(query), catalog, REGISTRY, TestConstants.evaluator()))
                .explain();
    String mixed = plan.apply("MATCH (n:P) WHERE n.k = -1 RETURN n.x");
    org.junit.jupiter.api.Assertions.assertFalse(mixed.contains("PrimaryKeyLookup"), mixed);
    String own =
        plan.apply("MATCH (n:P) WHERE n.k = 340282366920938463463374607431768211455 RETURN n.x");
    org.junit.jupiter.api.Assertions.assertTrue(own.contains("PrimaryKeyLookup"), own);
  }

  /**
   * The exact comparison carries no alias, so an unaliased {@code WITH} item still fails the alias
   * check, as native's {@code DOUBLE} comparison does.
   */
  @Test
  void anUnaliasedExactComparisonInWithFails() {
    assertEquals(
        "Binder exception: Expression in WITH must be aliased (use AS).",
        failure("MATCH (n:T) WITH n.h = n.u RETURN 1"));
    assertEquals(
        "Binder exception: Expression in WITH must be aliased (use AS).",
        failure("MATCH (n:T) WITH n.u < n.i64 RETURN 1"));
    assertEquals(List.of("c : BOOL"), columns("MATCH (n:T) WITH n.h = n.u AS c RETURN c"));
  }

  /** Constant comparisons of mismatched exact types fold exactly. */
  @Test
  void mismatchedExactComparisonsFoldExactly() {
    BoundStatementResult result =
        bind("RETURN CAST(9007199254740993 AS UINT128) = 9007199254740992 AS a,"
                + " CAST(9007199254740993 AS UINT128) > 9007199254740992 AS b,"
                + " 170141183460469231731687303715884105728 >"
                + " 170141183460469231731687303715884105727 AS c, CAST(-1 AS INT128) < CAST(0 AS"
                + " UINT128) AS d, CAST(1.5 AS DECIMAL(38, 20)) > 1 AS e, CAST(1 AS DECIMAL(38,"
                + " 20)) = 1 AS f, CAST(340282366920938463463374607431768211455 AS UINT128) >"
                + " CAST(99999999999999999999999999999999999999 AS DECIMAL(38, 0)) AS g, CAST(0.1"
                + " AS DECIMAL(38, 38)) < CAST(1 AS DECIMAL(38, 0)) AS h")
            .statementResult();
    List<BoundValue> values = new ArrayList<>();
    for (BoundStatementResult.Column column : result.columns()) {
      values.add(((LiteralExpression) column.expression()).value());
    }
    assertEquals(
        List.of(
            new BoundValue.BooleanValue(false),
            new BoundValue.BooleanValue(true),
            new BoundValue.BooleanValue(true),
            new BoundValue.BooleanValue(true),
            new BoundValue.BooleanValue(true),
            new BoundValue.BooleanValue(true),
            new BoundValue.BooleanValue(true),
            new BoundValue.BooleanValue(true)),
        values);
  }

  /**
   * Beyond native, whose decimal {@code /} overload is commented out: Spark's quotient type with
   * precision loss allowed, over operands widened to {@code DECIMAL(38, s)}; an integer operand is
   * typed as for {@code *}; a floating operand keeps native's floating overloads.
   */
  @Test
  void decimalQuotientTypes() {
    assertEquals(
        List.of(
            "/(CAST(n.s2, DECIMAL(38, 2)),CAST(n.s2, DECIMAL(38, 2))) : DECIMAL(38, 20)",
            "/(n.d38,n.d38) : DECIMAL(38, 6)",
            "/(CAST(n.d4, DECIMAL(38, 1)),CAST(2, DECIMAL(38, 0))) : DECIMAL(9, 6)",
            "/(CAST(n.i64, DECIMAL(38, 0)),CAST(n.d4, DECIMAL(38, 1))) : DECIMAL(26, 6)",
            "/(CAST(n.d4, DOUBLE),n.dbl) : DOUBLE",
            "/(n.g,CAST(n.i8, DECIMAL(38, 0))) : DECIMAL(38, 20)"),
        columns(
            "MATCH (n:T) RETURN n.s2 / n.s2, n.d38 / n.d38, n.d4 / 2, n.i64 / n.d4, n.d4 / n.dbl,"
                + " n.g / n.i8"));
  }

  /**
   * Beyond native, which fails to bind them: {@code SUM} over {@code DECIMAL(p, s)} is {@code
   * DECIMAL(38, s)}, {@code AVG} is {@code DECIMAL(38, max(s, min(6, 38 - (p - s))))}, and {@code
   * MIN}/{@code MAX} keep the type; {@code COLLECT} lists the decimal type, as native does.
   */
  @Test
  void decimalAggregateTypes() {
    assertEquals(
        List.of(
            "SUM(n.s2) : DECIMAL(38, 2)",
            "AVG(n.s2) : DECIMAL(38, 6)",
            "MIN(n.d4) : DECIMAL(4, 1)",
            "MAX(DISTINCT n.d38) : DECIMAL(38, 10)",
            "SUM(DISTINCT n.d38) : DECIMAL(38, 10)",
            "AVG(n.d38) : DECIMAL(38, 10)",
            "AVG(n.d4) : DECIMAL(38, 6)",
            "AVG(n.g) : DECIMAL(38, 20)",
            "COLLECT(n.d9) : DECIMAL(9, 2)[]"),
        columns(
            "MATCH (n:T) RETURN SUM(n.s2), AVG(n.s2), MIN(n.d4), MAX(DISTINCT n.d38),"
                + " SUM(DISTINCT n.d38), AVG(n.d38), AVG(n.d4), AVG(n.g), COLLECT(n.d9)"));
  }

  /**
   * Beyond native: {@code +} and {@code -} add an integer digit, at most precision 18 over two
   * operands of precision at most 18; an integer column is typed {@code DECIMAL(d, 0)} with its
   * type's digit count and an integer constant with its value's; a product with an integer operand
   * that native binds is capped at precision 38. Native binds {@code +(CAST(n.a, DECIMAL(13,
   * 5)),CAST(n.b, DECIMAL(13, 5)))} and {@code -(CAST(n.a, DECIMAL(11, 3)),CAST(1, DECIMAL(11,
   * 3)))}.
   */
  @Test
  void decimalArithmeticResultTypes() {
    assertEquals(
        List.of(
            "+(CAST(n.a, DECIMAL(13, 4)),CAST(n.b, DECIMAL(13, 4))) : DECIMAL(13, 4)",
            "-(CAST(n.a, DECIMAL(11, 2)),CAST(1, DECIMAL(11, 2))) : DECIMAL(11, 2)",
            "*(n.a,n.b) : DECIMAL(17, 6)",
            "%(CAST(n.a, DECIMAL(38, 2)),CAST(n.b, DECIMAL(38, 4))) : DECIMAL(6, 4)",
            "NEGATE(n.a) : DECIMAL(10, 2)",
            "/(CAST(n.a, DECIMAL(38, 2)),CAST(n.b, DECIMAL(38, 4))) : DECIMAL(21, 9)"),
        columns("MATCH (n:T) RETURN n.a + n.b, n.a - 1, n.a * n.b, n.a % n.b, -n.a, n.a / n.b"));
    assertEquals(
        "Overflow exception: Resulting precision of decimal multiplication greater than 38",
        failure("MATCH (n:T) RETURN n.e * n.e"));
    // The precision-18 cap over two INT64-backed operands, and the precision-38 cap otherwise.
    assertEquals(
        List.of(
            "+(n.s2,n.s2) : DECIMAL(18, 2)",
            "-(n.d,CAST(n.s2, DECIMAL(18, 3))) : DECIMAL(18, 3)",
            "+(CAST(n.d4, DECIMAL(5, 1)),CAST(n.d4, DECIMAL(5, 1))) : DECIMAL(5, 1)",
            "+(CAST(n.e, DECIMAL(21, 2)),CAST(n.e, DECIMAL(21, 2))) : DECIMAL(21, 2)",
            "+(n.d38,n.d38) : DECIMAL(38, 10)",
            "-(n.g,CAST(n.s2, DECIMAL(38, 20))) : DECIMAL(38, 20)"),
        columns(
            "MATCH (n:T) RETURN n.s2 + n.s2, n.d - n.s2, n.d4 + n.d4, n.e + n.e, n.d38 + n.d38,"
                + " n.g - n.s2"));
    // An integer operand is DECIMAL(d, 0), d its type's digit count (INT128 and UINT128 capped
    // at 38); for + and - it is cast to the result type, for * to DECIMAL(d, 0).
    assertEquals(
        List.of(
            "+(CAST(n.d4, DECIMAL(5, 1)),CAST(n.i8, DECIMAL(5, 1))) : DECIMAL(5, 1)",
            "*(n.d4,CAST(n.i8, DECIMAL(3, 0))) : DECIMAL(8, 1)",
            "*(n.d4,CAST(n.i32, DECIMAL(10, 0))) : DECIMAL(15, 1)",
            "*(n.d4,CAST(n.i64, DECIMAL(19, 0))) : DECIMAL(24, 1)",
            "*(CAST(n.u64, DECIMAL(20, 0)),n.d4) : DECIMAL(25, 1)",
            "-(CAST(n.d4, DECIMAL(38, 1)),CAST(n.h, DECIMAL(38, 1))) : DECIMAL(38, 1)",
            "%(CAST(n.d4, DECIMAL(38, 1)),CAST(n.i64, DECIMAL(38, 0))) : DECIMAL(4, 1)"),
        columns(
            "MATCH (n:T) RETURN n.d4 + n.i8, n.d4 * n.i8, n.d4 * n.i32, n.d4 * n.i64, n.u64 * n.d4,"
                + " n.d4 - n.h, n.d4 % n.i64"));
    // A remainder's operands keep native's cast to the result type only when both have its
    // integer digits; otherwise they are widened as a quotient's are, where native's cast fails.
    assertEquals(
        List.of(
            "%(n.d4,n.d4) : DECIMAL(4, 1)",
            "%(CAST(n.a, DECIMAL(12, 4)),n.c) : DECIMAL(12, 4)",
            "%(CAST(n.e, DECIMAL(38, 2)),CAST(n.d4, DECIMAL(38, 1))) : DECIMAL(5, 2)",
            "%(n.d38,n.g) : DECIMAL(38, 20)"),
        columns("MATCH (n:T) RETURN n.d4 % n.d4, n.a % n.c, n.e % n.d4, n.d38 % n.g"));
    // A product whose integer operand's digits take it past precision 38 is capped at 38, where
    // native casts the integer to the decimal's type and binds; when native fails too (twice the
    // decimal's precision plus one past 38), binding fails with native's message.
    assertEquals(
        List.of(
            "*(n.d4,CAST(n.h, DECIMAL(38, 0))) : DECIMAL(38, 1)",
            "*(CAST(n.u64, DECIMAL(20, 0)),n.s2) : DECIMAL(38, 2)"),
        columns("MATCH (n:T) RETURN n.d4 * n.h, n.u64 * n.s2"));
    assertEquals(
        "Overflow exception: Resulting precision of decimal multiplication greater than 38",
        failure("MATCH (n:T) RETURN n.e * n.i64"));
  }

  /**
   * An integer constant takes its value's digit count, so the result stays INT64-backed where the
   * decimal is; an integer column takes its type's.
   */
  @Test
  void integerConstantsTakeTheirOwnDigits() {
    BoundStatementResult result =
        bind("MATCH (n:T) RETURN n.a + 1, n.a + n.i64, n.a * 100, n.s2 - 1234567890123456,"
                + " n.a + -7")
            .statementResult();
    List<String> types = new ArrayList<>();
    for (BoundStatementResult.Column column : result.columns()) {
      types.add(column.name() + " : " + column.type() + " " + column.type().physicalType());
    }
    assertEquals(
        List.of(
            "+(CAST(n.a, DECIMAL(11, 2)),CAST(1, DECIMAL(11, 2))) : DECIMAL(11, 2) INT64",
            "+(CAST(n.a, DECIMAL(22, 2)),CAST(n.i64, DECIMAL(22, 2))) : DECIMAL(22, 2) INT128",
            "*(n.a,CAST(100, DECIMAL(3, 0))) : DECIMAL(14, 2) INT64",
            "-(n.s2,CAST(1234567890123456, DECIMAL(18, 2))) : DECIMAL(18, 2) INT64",
            "+(CAST(n.a, DECIMAL(11, 2)),CAST(-7, DECIMAL(11, 2))) : DECIMAL(11, 2) INT64"),
        types);
  }

  /**
   * Constant folding goes through the same definitions as execution. Unsigned negation is checked;
   * INT128_MIN results, INT128-backed decimals cast to UINT128 and floating values rounding into an
   * integer range are answers where native fails.
   */
  @Test
  void checkedNegationAndExactAnswersFold() {
    BoundStatementResult result =
        bind("RETURN -CAST(0 AS UINT8) AS a, -CAST(0 AS UINT128) AS b,"
                + " -170141183460469231731687303715884105728 * 1 AS c,"
                + " -170141183460469231731687303715884105728 % -1 AS d,"
                + " -170141183460469231731687303715884105727 - 1 AS e,"
                + " CAST(CAST(2.5 AS DECIMAL(38, 10)) AS UINT128) AS f, CAST(-128.4 AS INT8) AS g,"
                + " CAST(-0.5 AS UINT32) AS h, CAST(-0.4 AS UINT128) AS i")
            .statementResult();
    List<String> values = new ArrayList<>();
    for (BoundStatementResult.Column column : result.columns()) {
      values.add(((LiteralExpression) column.expression()).value() + " : " + column.type());
    }
    assertEquals(
        List.of(
            "IntegerValue[type=UINT8, value=0] : UINT8",
            "Uint128Value[low=0, high=0] : UINT128",
            "Int128Value[low=0, high=-9223372036854775808] : INT128",
            "Int128Value[low=0, high=0] : INT128",
            "Int128Value[low=0, high=-9223372036854775808] : INT128",
            "Uint128Value[low=3, high=0] : UINT128",
            "IntegerValue[type=INT8, value=-128] : INT8",
            "IntegerValue[type=UINT32, value=0] : UINT32",
            "Uint128Value[low=0, high=0] : UINT128"),
        values);
    assertEquals(
        "Overflow exception: Value 0 - 5 is not within UINT8 range.",
        failure("RETURN -CAST(5 AS UINT8)"));
    assertEquals(
        "Overflow exception: Value 0 - 18446744073709551615 is not within UINT64 range.",
        failure("RETURN -CAST(18446744073709551615 AS UINT64)"));
    assertEquals(
        "Overflow exception: UINT128 is out of range: cannot subtract.",
        failure("RETURN -CAST(1 AS UINT128)"));
    assertEquals(
        "Overflow exception: INT128 is out of range: cannot negate INT128_MIN",
        failure("RETURN -170141183460469231731687303715884105728 * -1"));
    assertEquals(
        "Overflow exception: INT128 is out of range: cannot negate INT128_MIN",
        failure("RETURN -170141183460469231731687303715884105728 / -1"));
    assertEquals(
        "Overflow exception: INT128 is out of range: cannot subtract.",
        failure("RETURN -170141183460469231731687303715884105728 - 1"));
    assertEquals(
        "Overflow exception: Cannot cast negative value to UINT128.",
        failure("RETURN CAST(CAST(-0.5 AS DECIMAL(38, 10)) AS UINT128)"));
    assertEquals(
        "Overflow exception: Value -128.600000 is not within INT8 range",
        failure("RETURN CAST(-128.6 AS INT8)"));
  }

  /** The maintainer's examples fold, and overflow at the cap is checked. */
  @Test
  void decimalArithmeticFoldsWithTheAddedDigit() {
    BoundStatementResult result =
        bind("RETURN CAST(9.5 AS DECIMAL(2, 1)) + CAST(0.5 AS DECIMAL(2, 1)) AS a, CAST(1.5 AS"
                + " DECIMAL(4, 2)) * 100 AS b, CAST(-9.9 AS DECIMAL(2, 1)) - CAST(0.1 AS"
                + " DECIMAL(1, 1)) AS c, CAST(99.9 AS DECIMAL(3, 1)) + 1 AS d")
            .statementResult();
    List<String> values = new ArrayList<>();
    for (BoundStatementResult.Column column : result.columns()) {
      values.add(((LiteralExpression) column.expression()).value() + " : " + column.type());
    }
    assertEquals(
        List.of(
            new BoundValue.DecimalValue(100, 0, LogicalType.decimal(3, 1)) + " : DECIMAL(3, 1)",
            new BoundValue.DecimalValue(15000, 0, LogicalType.decimal(8, 2)) + " : DECIMAL(8, 2)",
            new BoundValue.DecimalValue(-100, -1, LogicalType.decimal(3, 1)) + " : DECIMAL(3, 1)",
            new BoundValue.DecimalValue(1009, 0, LogicalType.decimal(4, 1)) + " : DECIMAL(4, 1)"),
        values);
    assertEquals(
        "Overflow exception: Decimal Addition result is out of range",
        failure("RETURN CAST(999999999999999999 AS DECIMAL(18, 0)) + CAST(1 AS DECIMAL(18, 0))"));
    assertEquals(
        List.of("+(n.s2,n.s2) : DECIMAL(18, 2)"), columns("MATCH (n:T) RETURN n.s2 + n.s2"));
  }

  /**
   * Remainders of operands with unequal integer digits fold at the larger scale; native casts both
   * operands to the remainder type and fails with a decimal cast overflow for each of these.
   */
  @Test
  void decimalRemaindersFoldWithoutCastingToTheResultType() {
    BoundStatementResult result =
        bind("RETURN CAST(123.45 AS DECIMAL(5, 2)) % CAST(1000 AS DECIMAL(6, 0)) AS a,"
                + " CAST(99.99 AS DECIMAL(4, 2)) % CAST(100 AS DECIMAL(3, 0)) AS b,"
                + " CAST(123 AS DECIMAL(3, 0)) % CAST(1.5 AS DECIMAL(2, 1)) AS c,"
                + " CAST(12.345 AS DECIMAL(5, 3)) % CAST(0.1 AS DECIMAL(2, 1)) AS d,"
                + " CAST(7.5 AS DECIMAL(4, 2)) % 1000 AS e, 1000 % CAST(7.5 AS DECIMAL(4, 2)) AS f,"
                + " CAST(-7.5 AS DECIMAL(4, 2)) % CAST(2 AS DECIMAL(3, 0)) AS g")
            .statementResult();
    List<String> values = new ArrayList<>();
    for (BoundStatementResult.Column column : result.columns()) {
      values.add(((LiteralExpression) column.expression()).value() + " : " + column.type());
    }
    assertEquals(
        List.of(
            new BoundValue.DecimalValue(12345, 0, LogicalType.decimal(5, 2)) + " : DECIMAL(5, 2)",
            new BoundValue.DecimalValue(9999, 0, LogicalType.decimal(4, 2)) + " : DECIMAL(4, 2)",
            new BoundValue.DecimalValue(0, 0, LogicalType.decimal(2, 1)) + " : DECIMAL(2, 1)",
            new BoundValue.DecimalValue(45, 0, LogicalType.decimal(4, 3)) + " : DECIMAL(4, 3)",
            new BoundValue.DecimalValue(750, 0, LogicalType.decimal(4, 2)) + " : DECIMAL(4, 2)",
            new BoundValue.DecimalValue(250, 0, LogicalType.decimal(4, 2)) + " : DECIMAL(4, 2)",
            new BoundValue.DecimalValue(-150, -1, LogicalType.decimal(4, 2)) + " : DECIMAL(4, 2)"),
        values);
    assertEquals(
        "Runtime exception: Modulo by zero.",
        failure("RETURN CAST(7.5 AS DECIMAL(4, 2)) % CAST(0 AS DECIMAL(6, 0))"));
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
