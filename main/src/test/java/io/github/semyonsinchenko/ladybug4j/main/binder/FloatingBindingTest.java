package io.github.semyonsinchenko.ladybug4j.main.binder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestSchemas;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * {@code FLOAT} and {@code DOUBLE} binding over the {@code float-types} catalog beyond the native
 * corpus, which pins names, types and native errors: the constants' exact bits, the bound overloads
 * and casts, and the stable diagnostics.
 */
class FloatingBindingTest {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();

  private static List<BoundExpression> items(String query) {
    return items(query, ParameterValues.empty());
  }

  private static List<BoundExpression> items(String query, ParameterValues parameters) {
    BoundRegularQuery bound =
        (BoundRegularQuery)
            Binder.bind(
                BinderFixtures.parse(query),
                TestSchemas.floatTypes(),
                REGISTRY,
                TestConstants.evaluator(),
                parameters);
    return bound
        .singleQueries()
        .get(0)
        .queryParts()
        .get(0)
        .projectionBody()
        .projectionExpressions();
  }

  private static BoundValue constant(BoundExpression expression) {
    return assertInstanceOf(LiteralExpression.class, expression).value();
  }

  @Test
  void doubleLiteralsHoldTheParsersValue() {
    List<BoundExpression> items = items("RETURN 1.5, .5, 1e3, -2.5E-3, 1e400, -0.0");
    assertEquals(new BoundValue.DoubleValue(1.5), constant(items.get(0)));
    assertEquals(new BoundValue.DoubleValue(0.5), constant(items.get(1)));
    assertEquals(new BoundValue.DoubleValue(1000.0), constant(items.get(2)));
    assertEquals(new BoundValue.DoubleValue(-2.5E-3), constant(items.get(3)));
    assertEquals(new BoundValue.DoubleValue(Double.POSITIVE_INFINITY), constant(items.get(4)));
    // Raw-bit equality keeps -0.0 apart from 0.0.
    assertEquals(new BoundValue.DoubleValue(-0.0), constant(items.get(5)));
    for (BoundExpression item : items) {
      assertEquals(LogicalTypeId.DOUBLE, item.type().id());
    }
  }

  @Test
  void constantCastsFoldToTypedConstants() {
    List<BoundExpression> items =
        items(
            "RETURN CAST(1.5 AS FLOAT) AS f, CAST(2.5 AS INT8) AS i, CAST(1e300 AS FLOAT),"
                + " CAST(170141183460469231731687303715884105727 AS DOUBLE),"
                + " CAST(9223372036854775808 AS FLOAT), to_double(1)");
    assertEquals(new BoundValue.FloatValue(1.5f), constant(items.get(0)));
    assertEquals(new BoundValue.IntegerValue(LogicalTypeId.INT8, 2), constant(items.get(1)));
    assertEquals(new BoundValue.FloatValue(Float.POSITIVE_INFINITY), constant(items.get(2)));
    assertEquals(new BoundValue.DoubleValue(0x1p127), constant(items.get(3)));
    assertEquals(new BoundValue.FloatValue(0x1p63f), constant(items.get(4)));
    assertEquals(new BoundValue.DoubleValue(1.0), constant(items.get(5)));
  }

  @Test
  void constantArithmeticFoldsWithNativesNaN() {
    List<BoundExpression> items = items("RETURN 0.0 / 0.0, 2 ^ 3, 9223372036854775808 * 1.5");
    BoundValue nan = constant(items.get(0));
    assertEquals(
        0xfff8000000000000L,
        Double.doubleToRawLongBits(((BoundValue.DoubleValue) nan).value()),
        "the x86-64 default NaN, which native prints as -nan");
    assertEquals(new BoundValue.DoubleValue(8.0), constant(items.get(1)));
    assertEquals(new BoundValue.DoubleValue(0x1p63 * 1.5), constant(items.get(2)));
  }

  @Test
  void anIntegerMeetsFloatAsFloat() {
    ScalarFunctionExpression sum =
        assertInstanceOf(
            ScalarFunctionExpression.class, items("MATCH (n:T) RETURN n.i64 + n.f").get(0));
    assertEquals(LogicalTypeId.FLOAT, sum.type().id());
    ScalarFunctionExpression cast =
        assertInstanceOf(ScalarFunctionExpression.class, sum.children().get(0));
    assertEquals(ScalarImplementation.CAST_TO_FLOAT, cast.overload().scalarImplementation());
  }

  @Test
  void powerBindsOverDoubleOperands() {
    ScalarFunctionExpression power =
        assertInstanceOf(
            ScalarFunctionExpression.class, items("MATCH (n:T) RETURN n.f ^ 2").get(0));
    assertEquals(ScalarImplementation.POWER, power.overload().scalarImplementation());
    assertEquals(
        List.of(LogicalTypeId.DOUBLE, LogicalTypeId.DOUBLE), power.overload().parameterTypes());
  }

  @Test
  void floatingParametersKeepTheirTypes() {
    List<BoundExpression> items =
        items(
            "RETURN $x, $y",
            ParameterValues.of(
                Map.of(
                    "x", new BoundValue.DoubleValue(1.5), "y", new BoundValue.FloatValue(0.25f))));
    assertEquals(LogicalTypeId.DOUBLE, items.get(0).type().id());
    assertEquals(LogicalTypeId.FLOAT, items.get(1).type().id());
  }

  @Test
  void outOfRangeFoldsFailWithNativesMessage() {
    BinderException failure =
        assertThrows(BinderException.class, () -> items("RETURN CAST(127.6 AS INT8)"));
    assertEquals(
        "Overflow exception: Value 127.600000 is not within INT8 range", failure.getMessage());
  }

  @Test
  void castsOutsideTheNumericTypesStayUnsupported() {
    for (String query :
        List.of(
            "RETURN CAST('1.5' AS DOUBLE)",
            "RETURN CAST(1.5 AS STRING)",
            "RETURN to_double('1.5')")) {
      assertEquals(
          "LBJ-binder-unsupported-casts",
          assertThrows(UnsupportedFeatureException.class, () -> items(query)).diagnosticId(),
          query);
    }
  }
}
