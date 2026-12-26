package io.github.semyonsinchenko.ladybug4j.main.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.function.model.FunctionOverload;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ExpressionType;
import java.util.List;

/**
 * Hand-built CAST wrappers. The binder emits no runtime cast over a property yet, so tests of the
 * native CAST rules build the wrapper around an already bound comparison.
 */
final class CastExpressions {

  private CastExpressions() {}

  /** {@code comparison} with its left operand wrapped in a {@code CAST_TO_INT64} call. */
  static ScalarFunctionExpression castLeftOperand(ScalarFunctionExpression comparison) {
    BoundExpression operand = comparison.children().get(0);
    FunctionOverload any = comparison.overload();
    FunctionOverload cast =
        new FunctionOverload(
            "CAST_TO_INT64",
            List.of(any.parameterTypes().getFirst()),
            any.parameterTypes().getFirst(),
            false,
            any.nullRule(),
            any.determinism(),
            any.sideEffect(),
            any.errorBehavior(),
            any.scalarImplementation(),
            any.vectorCapability(),
            any.codegenAbiVersion());
    BoundExpression wrapped =
        new ScalarFunctionExpression(
            ExpressionType.FUNCTION,
            cast,
            List.of(operand),
            operand.type(),
            true,
            null,
            operand.span());
    return new ScalarFunctionExpression(
        comparison.expressionType(),
        comparison.overload(),
        List.of(wrapped, comparison.children().get(1)),
        comparison.type(),
        comparison.nullable(),
        comparison.alias(),
        comparison.span());
  }
}
