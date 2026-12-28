package io.github.semyonsinchenko.ladybug4j.expression;

import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.call;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.cast;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.literal;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.ref;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import org.junit.jupiter.api.Test;

/**
 * The expression-evaluation scenario "A constant divisor other than 0 and -1 cannot raise": such an
 * integer {@code /} or {@code %} is error-free for {@link ExpressionDescription#mayRaise}, so an
 * {@code AND} or {@code OR} over it evaluates densely, while a zero, minus-one, column, parameter
 * or floating divisor keeps the short-circuit.
 */
class ConstantDivisorsTest {

  private static ExpressionDescription remainder(ExpressionDescription divisor) {
    return call("%", ref(LogicalTypeId.INT64, 0, 0), divisor);
  }

  private static ExpressionDescription.Function guarded(ExpressionDescription division) {
    return call(
        "AND",
        call("GREATER_THAN", ref(LogicalTypeId.INT64, 0, 1), literal(LogicalTypeId.INT64, 0L)),
        call("EQUALS", division, literal(LogicalTypeId.INT64, 0L)));
  }

  @Test
  void aConstantDivisorOtherThanZeroAndMinusOneCannotRaise() {
    for (long divisor : new long[] {2, 3, -2, 1, Long.MAX_VALUE, Long.MIN_VALUE}) {
      ExpressionDescription division = remainder(literal(LogicalTypeId.INT64, divisor));
      assertFalse(ExpressionDescription.mayRaise(division), "% " + divisor);
      assertFalse(ExpressionDescription.shortCircuits(guarded(division)), "% " + divisor);
      ExpressionDescription quotient =
          call("/", ref(LogicalTypeId.INT64, 0, 0), literal(LogicalTypeId.INT64, divisor));
      assertFalse(ExpressionDescription.mayRaise(quotient), "/ " + divisor);
    }
    ExpressionDescription int32 =
        call("%", ref(LogicalTypeId.INT32, 0, 0), literal(LogicalTypeId.INT32, 7));
    assertFalse(ExpressionDescription.mayRaise(int32));
  }

  @Test
  void aDivisorUnderAnIntegerCastKeepsTheConstantsRule() {
    ExpressionDescription widened =
        remainder(cast(literal(LogicalTypeId.INT32, 3), LogicalType.of(LogicalTypeId.INT64)));
    assertFalse(ExpressionDescription.mayRaise(widened));
    // A narrowing cast may fail itself, which its own kernel reports.
    ExpressionDescription narrowed =
        call(
            "%",
            ref(LogicalTypeId.INT32, 0, 0),
            cast(literal(LogicalTypeId.INT64, 3L), LogicalType.of(LogicalTypeId.INT32)));
    assertTrue(ExpressionDescription.mayRaise(narrowed));
  }

  @Test
  void zeroMinusOneAndNonConstantDivisorsMayRaise() {
    assertTrue(ExpressionDescription.mayRaise(remainder(literal(LogicalTypeId.INT64, 0L))));
    assertTrue(ExpressionDescription.mayRaise(remainder(literal(LogicalTypeId.INT64, -1L))));
    assertTrue(ExpressionDescription.mayRaise(remainder(literal(LogicalTypeId.INT64, null))));
    assertTrue(ExpressionDescription.mayRaise(remainder(ref(LogicalTypeId.INT64, 0, 1))));
    assertTrue(
        ExpressionDescription.mayRaise(
            remainder(
                new ExpressionDescription.Parameter(
                    LogicalType.of(LogicalTypeId.INT64), 0, Descriptions.source("$d")))));
    assertTrue(
        ExpressionDescription.shortCircuits(guarded(remainder(literal(LogicalTypeId.INT64, 0L)))));
    // The dividend still counts: a constant divisor does not make a failing operand safe.
    ExpressionDescription failingDividend =
        call(
            "%",
            call("%", ref(LogicalTypeId.INT64, 0, 0), ref(LogicalTypeId.INT64, 0, 1)),
            literal(LogicalTypeId.INT64, 2L));
    assertTrue(ExpressionDescription.mayRaise(failingDividend));
  }
}
