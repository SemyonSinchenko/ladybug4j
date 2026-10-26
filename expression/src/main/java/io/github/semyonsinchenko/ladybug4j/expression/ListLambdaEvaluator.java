package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;

/**
 * The placeholder of native {@code ListLambdaEvaluator} ({@code
 * src/include/expression_evaluator/lambda_evaluator.h}), evaluator family {@link
 * EvaluatorFamily#LIST_LAMBDA}: evaluating list lambda functions is deferred.
 */
public final class ListLambdaEvaluator {

  private ListLambdaEvaluator() {}

  /**
   * Rejects an evaluator for {@code source} with {@code LBJ-expression-list-lambda} before any
   * buffer is allocated; never returns.
   */
  public static UnsupportedFeatureException reject(SourceRef source) {
    throw Placeholder.fail(
        ExpressionContracts.LIST_LAMBDA_EVALUATOR,
        "LIST_LAMBDA evaluator for " + source.renderedText());
  }
}
