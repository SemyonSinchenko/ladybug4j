package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import java.util.EnumSet;
import java.util.Set;

/** Integer divisions whose constant divisor rules out every failure. */
final class ConstantDivisors {
  private ConstantDivisors() {}

  /**
   * Whether {@code function} is an integer {@code /} or {@code %} whose divisor is a constant other
   * than 0 and -1, which cannot fail: the only failures are a zero divisor and the minimum over -1.
   * The divisor may sit under integer casts, which keep a constant's value or fail themselves.
   */
  static boolean cannotFail(ExpressionDescription.Function function) {
    ScalarImplementation implementation = function.kernel().implementation();
    if ((implementation != ScalarImplementation.DIVIDE
            && implementation != ScalarImplementation.MODULO)
        || function.children().size() != 2
        || !INTEGER_TYPES.contains(function.type())) {
      return false;
    }
    ExpressionDescription divisor = function.children().get(1);
    while (divisor instanceof ExpressionDescription.Function cast
        && INTEGER_CASTS.contains(cast.kernel().implementation())
        && cast.children().size() == 1) {
      divisor = cast.children().get(0);
    }
    if (!(divisor instanceof ExpressionDescription.Literal literal)
        || !INTEGER_TYPES.contains(literal.type())
        || !(literal.value() instanceof Number value)) {
      return false;
    }
    long constant = value.longValue();
    return constant != 0 && constant != -1;
  }

  private static final Set<LogicalTypeId> INTEGER_TYPES =
      EnumSet.of(
          LogicalTypeId.INT64,
          LogicalTypeId.SERIAL,
          LogicalTypeId.INT32,
          LogicalTypeId.INT16,
          LogicalTypeId.INT8,
          LogicalTypeId.UINT64,
          LogicalTypeId.UINT32,
          LogicalTypeId.UINT16,
          LogicalTypeId.UINT8);

  private static final Set<ScalarImplementation> INTEGER_CASTS =
      EnumSet.of(
          ScalarImplementation.CAST_TO_INT64,
          ScalarImplementation.CAST_TO_INT32,
          ScalarImplementation.CAST_TO_INT16,
          ScalarImplementation.CAST_TO_INT8,
          ScalarImplementation.CAST_TO_UINT64,
          ScalarImplementation.CAST_TO_UINT32,
          ScalarImplementation.CAST_TO_UINT16,
          ScalarImplementation.CAST_TO_UINT8);
}
