package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;

/**
 * The value of a constant {@code INTERVAL} expression for planning after binding: a literal, or a
 * constant function of literals such as {@code INTERVAL('6 hours')}, which the binder keeps as a
 * call, evaluated by the binder's own folder so the value equals every execution tier's.
 */
public final class IntervalConstants {

  private IntervalConstants() {}

  /**
   * The value of {@code expression}, or {@code null} when it is not a constant of type {@code
   * INTERVAL}, is null, or fails to evaluate (an execution then raises the same failure).
   */
  public static BoundValue.IntervalValue valueOf(BoundExpression expression) {
    if (expression.type().id() != LogicalTypeId.INTERVAL
        || !ExpressionBinder.isConstant(expression)) {
      return null;
    }
    try {
      return ConstantFolder.evaluate(expression) instanceof BoundValue.IntervalValue value
          ? value
          : null;
    } catch (RuntimeException failure) {
      return null;
    }
  }
}
