package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;

/**
 * The placeholder of native {@code LambdaParamEvaluator} ({@code
 * src/include/expression_evaluator/lambda_evaluator.h}), evaluator family {@link
 * EvaluatorFamily#LAMBDA_PARAM}: evaluating lambda parameters is deferred.
 */
public final class LambdaParamEvaluator {

  private LambdaParamEvaluator() {}

  /**
   * Rejects an evaluator for {@code source} with {@code LBJ-expression-lambda-param} before any
   * buffer is allocated; never returns.
   */
  public static UnsupportedFeatureException reject(SourceRef source) {
    throw Placeholder.fail(
        ExpressionContracts.LAMBDA_PARAM_EVALUATOR,
        "LAMBDA_PARAM evaluator for " + source.renderedText());
  }
}
