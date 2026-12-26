package io.github.semyonsinchenko.ladybug4j.main.binder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestSchemas;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Integer-width binding over the {@code int-widths} catalog beyond the native corpus, which pins
 * names, types, values and native errors: the bound shapes and the stable diagnostics.
 */
class IntegerWidthBindingTest {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();

  private static List<BoundExpression> items(String query) {
    BoundRegularQuery bound =
        (BoundRegularQuery)
            Binder.bind(
                BinderFixtures.parse(query),
                TestSchemas.intWidths(),
                REGISTRY,
                TestConstants.evaluator());
    return bound
        .singleQueries()
        .get(0)
        .queryParts()
        .get(0)
        .projectionBody()
        .projectionExpressions();
  }

  private static UnsupportedFeatureException rejected(String query) {
    return assertThrows(UnsupportedFeatureException.class, () -> items(query));
  }

  @Test
  void aNarrowColumnComparedWithALiteralCastsTheColumnNotTheLiteral() {
    ScalarFunctionExpression equals =
        assertInstanceOf(
            ScalarFunctionExpression.class, items("MATCH (n:T) RETURN n.i8 = 1").get(0));
    assertEquals(LogicalTypeId.INT64, equals.overload().parameterTypes().get(0));
    ScalarFunctionExpression cast =
        assertInstanceOf(ScalarFunctionExpression.class, equals.children().get(0));
    assertTrue(cast.isCast());
    assertEquals(ScalarImplementation.CAST_TO_INT64, cast.overload().scalarImplementation());
    assertEquals("CAST(n.i8, INT64)", cast.render());
    LiteralExpression literal = assertInstanceOf(LiteralExpression.class, equals.children().get(1));
    assertEquals(BoundValue.IntegerValue.int64(1), literal.value());
  }

  @Test
  void aSerialKeyComparedWithALiteralBindsOverAFoldedSerialConstant() {
    ScalarFunctionExpression equals =
        assertInstanceOf(
            ScalarFunctionExpression.class, items("MATCH (n:T) RETURN n.s = 5").get(0));
    LiteralExpression constant =
        assertInstanceOf(LiteralExpression.class, equals.children().get(1));
    assertEquals(new BoundValue.IntegerValue(LogicalTypeId.SERIAL, 5), constant.value());
    assertEquals("CAST(5, SERIAL)", constant.render());
  }

  @Test
  void castsOfOneColumnToDifferentTargetsAreDistinctExpressions() {
    List<BoundExpression> items =
        items("MATCH (n:T) RETURN CAST(n.id AS INT8), CAST(n.id AS INT16)");
    assertEquals(2, items.stream().map(BoundExpression::uniqueName).distinct().count());
  }

  @Test
  void aFoldedCastHoldsATypedConstant() {
    LiteralExpression literal =
        assertInstanceOf(LiteralExpression.class, items("RETURN CAST(200 AS UINT8) AS u").get(0));
    assertEquals(new BoundValue.IntegerValue(LogicalTypeId.UINT8, 200), literal.value());
    LiteralExpression unsigned =
        assertInstanceOf(
            LiteralExpression.class, items("RETURN to_uint64(18446744073709551615)").get(0));
    assertEquals("18446744073709551615", unsigned.value().render());
  }

  @Test
  void aUint64WithAnInt64CombinesToInt128() {
    // The INT128 common type is a query type, so both operands are cast to it.
    BoundStatement bound =
        Binder.bind(
            BinderFixtures.parse("MATCH (n:T) RETURN n.u64 + 1"),
            TestSchemas.intWidths(),
            REGISTRY,
            TestConstants.evaluator());
    assertEquals(
        LogicalType.of(LogicalTypeId.INT128), bound.statementResult().columns().getFirst().type());
  }

  @Test
  void anUnsignedSumIsUint128() {
    // UINT128 is a query type, so an unsigned sum binds.
    assertEquals(
        LogicalType.of(LogicalTypeId.UINT128),
        Binder.bind(
                BinderFixtures.parse("MATCH (n:T) RETURN SUM(n.u16)"),
                TestSchemas.intWidths(),
                REGISTRY,
                TestConstants.evaluator())
            .statementResult()
            .columns()
            .getFirst()
            .type());
  }

  @Test
  void castsOutsideTheIntegerTypesAreUnsupportedCasts() {
    for (String query :
        List.of(
            "RETURN CAST('1' AS INT8)",
            "RETURN CAST(1 AS STRING)",
            "RETURN CAST(1.5 AS STRING)",
            "RETURN to_int8('1')")) {
      assertEquals("LBJ-binder-unsupported-casts", rejected(query).diagnosticId(), query);
    }
  }

  @Test
  void anOutOfRangeConstantCastFailsWithNativesMessage() {
    BinderException e =
        assertThrows(BinderException.class, () -> items("RETURN CAST(-1 AS UINT32)"));
    assertEquals("Overflow exception: Value -1 is not within UINT32 range", e.getMessage());
  }
}
