package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;

/**
 * Native {@code LambdaParamEvaluator} ({@code
 * src/include/expression_evaluator/lambda_evaluator.h}), evaluator family {@link
 * EvaluatorFamily#LAMBDA_PARAM}: a lambda variable reads the element vector its enclosing {@link
 * ListLambdaEvaluator} fills for each child batch, in the lambda's element domain. It owns nothing.
 */
public final class LambdaParamEvaluator implements ExpressionEvaluator {

  private final ExpressionDescription.LambdaVariable description;
  private final ValueVector elements;

  LambdaParamEvaluator(ExpressionDescription.LambdaVariable description, ValueVector elements) {
    this.description = description;
    this.elements = elements;
  }

  @Override
  public ValueVector resultVector() {
    return elements;
  }

  @Override
  public DataChunk ownedResultChunk() {
    return null;
  }

  @Override
  public boolean isResultFlat() {
    return false;
  }

  @Override
  public void evaluate() {}

  @Override
  public boolean select(DataChunk chunk) {
    return Selections.select(elements, false, chunk, description.source());
  }

  @Override
  public void close() {}
}
