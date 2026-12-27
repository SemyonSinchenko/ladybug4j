package io.github.semyonsinchenko.ladybug4j.processor;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PushedPredicate;
import io.github.semyonsinchenko.ladybug4j.storage.model.ColumnPredicate;
import java.util.List;
import java.util.Optional;
import org.junit.jupiter.api.Test;

/**
 * A pushed comparison of a timestamp property with a timestamp constant of the same type becomes a
 * storage column predicate over the stored {@code INT64} value, in either operand order; a constant
 * of another timestamp type, or a property side under a cast, pushes nothing.
 */
class TimestampColumnPredicateTest {

  private static final FunctionRegistry REGISTRY = FunctionRegistry.builtIn();
  private static final SourceSpan SPAN = new SourceSpan(0, 0, 1, 0);
  private static final long JUNE_FIRST_2024 = 1717200000000000L;

  private static PropertyExpression property(String name, LogicalTypeId type) {
    return new PropertyExpression(
        name,
        "_0_t",
        "t",
        LogicalType.of(type),
        List.of(new BoundExpression.PropertyInfo(1, true, false, 0)),
        "t." + name,
        SPAN);
  }

  private static LiteralExpression literal(LogicalTypeId type, long value) {
    BoundValue.TimestampValue timestamp = new BoundValue.TimestampValue(type, value);
    return new LiteralExpression(
        timestamp.render(), timestamp, LogicalType.of(type), timestamp.render(), SPAN);
  }

  private static ScalarFunctionExpression comparison(
      ExpressionType operator, BoundExpression left, BoundExpression right) {
    FunctionOverload overload =
        REGISTRY
            .lookup(operator.name())
            .orElseThrow()
            .matchScalar(List.of(left.type().id(), right.type().id()));
    return new ScalarFunctionExpression(
        operator, overload, List.of(left, right), LogicalType.BOOL, true, null, SPAN);
  }

  private static Optional<ColumnPredicate> pushed(PropertyExpression property, BoundExpression c) {
    return ColumnPredicateConversion.columnPredicate(new PushedPredicate(property, c));
  }

  /** Optimizer scenario "Window on an extension": both bounds become column predicates. */
  @Test
  void aSameTypeComparisonComparesTheStoredValue() {
    for (LogicalTypeId type :
        List.of(
            LogicalTypeId.TIMESTAMP,
            LogicalTypeId.TIMESTAMP_SEC,
            LogicalTypeId.TIMESTAMP_MS,
            LogicalTypeId.TIMESTAMP_NS,
            LogicalTypeId.TIMESTAMP_TZ)) {
      PropertyExpression ts = property("ts", type);
      ColumnPredicate atLeast =
          pushed(
                  ts,
                  comparison(
                      ExpressionType.GREATER_THAN_EQUALS, ts, literal(type, JUNE_FIRST_2024)))
              .orElseThrow();
      assertEquals(ColumnPredicate.GREATER_THAN_EQUALS, atLeast.expressionType(), type.name());
      assertEquals(JUNE_FIRST_2024, atLeast.constant(), type.name());
      // The constant on the left flips the operator.
      ColumnPredicate flipped =
          pushed(ts, comparison(ExpressionType.LESS_THAN, literal(type, -1L), ts)).orElseThrow();
      assertEquals(ColumnPredicate.GREATER_THAN, flipped.expressionType(), type.name());
      assertEquals(-1L, flipped.constant(), type.name());
      ColumnPredicate equal =
          pushed(ts, comparison(ExpressionType.EQUALS, ts, literal(type, Long.MIN_VALUE)))
              .orElseThrow();
      assertEquals(ColumnPredicate.EQUALS, equal.expressionType(), type.name());
      assertEquals(Long.MIN_VALUE, equal.constant(), type.name());
    }
  }

  /** A constant of another timestamp unit is never compared with the stored values. */
  @Test
  void aConstantOfAnotherTimestampTypePushesNothing() {
    PropertyExpression ns = property("ns", LogicalTypeId.TIMESTAMP_NS);
    LiteralExpression micros = literal(LogicalTypeId.TIMESTAMP, JUNE_FIRST_2024);
    ScalarFunctionExpression mixed =
        new ScalarFunctionExpression(
            ExpressionType.GREATER_THAN,
            comparison(ExpressionType.GREATER_THAN, micros, micros).overload(),
            List.of(ns, micros),
            LogicalType.BOOL,
            true,
            null,
            SPAN);
    assertTrue(pushed(ns, mixed).isEmpty());
  }

  /** Optimizer scenario "Cast property side": a DATE property cast to TIMESTAMP pushes nothing. */
  @Test
  void aCastPropertySidePushesNothing() {
    PropertyExpression date = property("d", LogicalTypeId.DATE);
    FunctionOverload cast =
        REGISTRY.lookup("CAST").orElseThrow().overloads().stream()
            .filter(
                overload ->
                    overload.parameterTypes().equals(List.of(LogicalTypeId.DATE))
                        && overload.returnType() == LogicalTypeId.TIMESTAMP)
            .findFirst()
            .orElseThrow();
    ScalarFunctionExpression castDate =
        new ScalarFunctionExpression(
            ExpressionType.FUNCTION,
            cast,
            List.of(date),
            LogicalType.of(LogicalTypeId.TIMESTAMP),
            true,
            null,
            SPAN);
    ScalarFunctionExpression compared =
        comparison(
            ExpressionType.GREATER_THAN_EQUALS,
            castDate,
            literal(LogicalTypeId.TIMESTAMP, JUNE_FIRST_2024));
    assertTrue(pushed(date, compared).isEmpty());
  }
}
