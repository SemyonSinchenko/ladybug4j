package io.github.semyonsinchenko.ladybug4j.main.binder;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.BinderException;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ParameterExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestSchemas;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The interval binding scenarios over the catalog of {@code interval-types-schema-only-db}: folded
 * constants with their fields, null arguments, casts, the operator overloads, aggregates and
 * parameters. The native captures of the same queries are the {@code interval-*} entries of the
 * binder corpus.
 */
class IntervalBindingTest {

  private static final LogicalType INTERVAL = LogicalType.of(LogicalTypeId.INTERVAL);

  private static BoundRegularQuery bind(String query, ParameterValues parameters) {
    return (BoundRegularQuery)
        Binder.bind(
            BinderFixtures.parse(query),
            TestSchemas.intervalTypes(),
            FunctionRegistry.builtIn(),
            TestConstants.evaluator(),
            parameters);
  }

  private static NormalizedQueryPart part(BoundRegularQuery query) {
    return query.singleQueries().getFirst().queryParts().getFirst();
  }

  private static List<BoundExpression> items(String query) {
    return part(bind(query, ParameterValues.empty())).projectionBody().projectionExpressions();
  }

  private static BoundValue.IntervalValue constant(BoundExpression expression) {
    assertEquals(INTERVAL, expression.type());
    return (BoundValue.IntervalValue) assertInstanceOf(LiteralExpression.class, expression).value();
  }

  private static String failure(String query) {
    return assertThrows(BinderException.class, () -> bind(query, ParameterValues.empty()))
        .getMessage();
  }

  private static String unsupported(String query) {
    return assertThrows(
            UnsupportedFeatureException.class, () -> bind(query, ParameterValues.empty()))
        .diagnosticId();
  }

  @Test
  void literalsFoldToTheirFieldsAndKeepNativesName() {
    List<BoundExpression> folded =
        items("RETURN interval('1 year 2 mons 3 days 04:05:06.5'), duration('1 day 2 hours')");
    assertEquals(new BoundValue.IntervalValue(14, 3, 14_706_500_000L), constant(folded.get(0)));
    assertEquals(new BoundValue.IntervalValue(0, 1, 7_200_000_000L), constant(folded.get(1)));
    assertEquals("1 year 2 months 3 days 04:05:06.5", constant(folded.get(0)).render());
    assertEquals("1 day 02:00:00", constant(folded.get(1)).render());
    assertTrue(folded.get(1).render().startsWith("TO_INTERVAL("), folded.get(1).render());
  }

  @Test
  void aCastOfATextConstantFolds() {
    List<BoundExpression> folded =
        items("RETURN interval('1 day') AS a, CAST('2 hours' AS INTERVAL) AS b");
    assertEquals(new BoundValue.IntervalValue(0, 1, 0), constant(folded.get(0)));
    assertEquals(new BoundValue.IntervalValue(0, 0, 7_200_000_000L), constant(folded.get(1)));
    LiteralExpression text =
        assertInstanceOf(
            LiteralExpression.class, items("RETURN CAST(interval('1 day') AS STRING)").getFirst());
    assertEquals(LogicalType.STRING, text.type());
    assertEquals("1 day", text.value().render());
  }

  @Test
  void aNullArgumentIsATypedNull() {
    LiteralExpression literal =
        assertInstanceOf(LiteralExpression.class, items("RETURN interval(NULL)").getFirst());
    assertEquals(INTERVAL, literal.type());
    assertTrue(literal.isNull());
  }

  @Test
  void negativeAndMalformedTextFailWithNativesMessage() {
    for (String text : List.of("-1 day", "1 day ago", "x")) {
      assertEquals(
          "Conversion exception: Error occurred during parsing interval. Given: \"" + text + "\".",
          failure("RETURN interval('" + text + "')"));
    }
    assertEquals(
        "Conversion exception: Error occurred during parsing interval. Given: \"x\".",
        failure("RETURN interval('1 day') = 'x'"));
  }

  @Test
  void castsNativeDoesNotDefineFailAndRunTimeStringCastsBind() {
    assertEquals(
        "Conversion exception: Unsupported casting function from INT64 to INTERVAL.",
        failure("RETURN CAST(1 AS INTERVAL)"));
    assertEquals(
        "Conversion exception: Unsupported casting function from DATE to INTERVAL.",
        failure("RETURN CAST(date('2020-01-01') AS INTERVAL)"));
    assertEquals(
        "Conversion exception: Unsupported casting function from INTERVAL to INT64.",
        failure("RETURN CAST(interval('1 day') AS INT64)"));
    assertEquals(INTERVAL, items("MATCH (n:T) RETURN CAST(n.s AS INTERVAL)").getFirst().type());
    assertEquals(
        LogicalType.STRING, items("MATCH (n:T) RETURN CAST(n.i AS STRING)").getFirst().type());
    assertEquals(INTERVAL, items("MATCH (n:T) RETURN interval(n.s)").getFirst().type());
  }

  @Test
  void operatorsSelectTheirOwnImplementationAndResultType() {
    List<BoundExpression> bound =
        items(
            "MATCH (n:T) RETURN n.d + n.i, n.i + n.d, n.d - n.i, n.ts + n.i, n.i + n.ts, n.ts -"
                + " n.i, n.i + n.j, n.i - n.j, n.ts - n.ts, n.d - n.d, n.i / 2");
    assertEquals(
        List.of(
            LogicalTypeId.DATE,
            LogicalTypeId.DATE,
            LogicalTypeId.DATE,
            LogicalTypeId.TIMESTAMP,
            LogicalTypeId.TIMESTAMP,
            LogicalTypeId.TIMESTAMP,
            LogicalTypeId.INTERVAL,
            LogicalTypeId.INTERVAL,
            LogicalTypeId.INTERVAL,
            LogicalTypeId.INT64,
            LogicalTypeId.INTERVAL),
        bound.stream().map(expression -> expression.type().id()).toList());
    assertEquals(
        ScalarImplementation.TIMESTAMP_DIFF,
        ((ScalarFunctionExpression) bound.get(8)).overload().scalarImplementation());
    assertEquals(
        ScalarImplementation.DATE_DIFF,
        ((ScalarFunctionExpression) bound.get(9)).overload().scalarImplementation());
  }

  @Test
  void multiplicationBindsInBothOrdersAndNullStaysInt64() {
    assertEquals(
        new BoundValue.IntervalValue(0, 2, 0),
        constant(items("RETURN interval('1 day') * 2").getFirst()));
    assertEquals(
        new BoundValue.IntervalValue(0, 2, 0),
        constant(items("RETURN 2 * interval('1 day')").getFirst()));
    assertEquals(LogicalType.of(LogicalTypeId.INT64), items("RETURN NULL * 2").getFirst().type());
    assertTrue(failure("RETURN interval('1 day') * 1.5").startsWith("Binder exception: "));
  }

  @Test
  void dateAndInt64Bind() {
    assertEquals(LogicalType.DATE, items("RETURN date('2020-01-01') + 1").getFirst().type());
  }

  @Test
  void aggregatesTakeTheirNativeTypes() {
    List<BoundExpression> bound =
        items("MATCH (n:T) RETURN MIN(n.i), MAX(DISTINCT n.i), COUNT(n.i)");
    assertEquals(INTERVAL, bound.get(0).type());
    assertTrue(bound.get(0).nullable());
    assertEquals(INTERVAL, bound.get(1).type());
    assertEquals(LogicalType.of(LogicalTypeId.INT64), bound.get(2).type());
    assertFalse(bound.get(2).nullable());
    assertTrue(
        failure("MATCH (n:T) RETURN SUM(n.i)").contains("did not receive correct arguments"));
    assertTrue(
        failure("MATCH (n:T) RETURN AVG(n.i)").contains("did not receive correct arguments"));
  }

  @Test
  void aParameterHasTheIntervalTypeAndNeedsNoCast() {
    ParameterValues values = ParameterValues.of(Map.of("p", new BoundValue.IntervalValue(0, 1, 0)));
    BoundRegularQuery query = bind("MATCH (n:T) WHERE n.i > $p RETURN n.i", values);
    BoundExpression predicate =
        ((BoundMatchClause) part(query).readingClauses().getFirst()).predicate().orElseThrow();
    assertEquals(ExpressionType.GREATER_THAN, predicate.expressionType());
    assertInstanceOf(ParameterExpression.class, predicate.children().get(1));
    assertEquals(INTERVAL, predicate.children().get(1).type());
    assertEquals(INTERVAL, predicate.children().get(0).type());
  }

  @Test
  void aPropertyIsANullableIntervalAndANodeBindsWithIt() {
    BoundExpression property = items("MATCH (n:T) RETURN n.i").getFirst();
    assertEquals(INTERVAL, property.type());
    assertTrue(property.nullable());
    assertEquals(LogicalTypeId.NODE, items("MATCH (n:T) RETURN n").getFirst().type().id());
  }
}
