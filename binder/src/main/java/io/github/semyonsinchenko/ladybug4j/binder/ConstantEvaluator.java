package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.function.model.Utf8ConstantPool;

/**
 * Bind-time evaluation of a constant expression that involves list values, as native {@code
 * ExpressionEvaluatorUtils::evaluateConstantExpression} does for {@code foldExpression}: the
 * expression runs through the execution engine's own evaluators, so a constant has exactly the
 * values and first errors it would have at execution. The binder owns no memory, so the caller
 * supplies the evaluator and its governed memory; constants without list values keep folding
 * through the scalar folder.
 *
 * <p>Lifetime: borrowed by one {@link Binder#bind} call; not retained by any bound statement.
 */
public interface ConstantEvaluator {

  /**
   * Evaluates {@code constant}, a tree of literals and non-lambda scalar functions.
   *
   * @return the value when the result type is one a literal holds ({@code BOOL}, {@code INT64},
   *     {@code DATE}, {@code STRING}, or a null of any type); {@code null} when the constant was
   *     evaluated but its nested value has no literal form, so the expression stays as bound
   * @throws io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException the native
   *     first error of the evaluation
   */
  BoundValue evaluate(BoundExpression constant, Utf8ConstantPool constants);
}
