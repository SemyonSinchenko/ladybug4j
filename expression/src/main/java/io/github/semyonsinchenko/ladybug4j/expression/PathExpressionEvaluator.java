package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;

/**
 * The placeholder of native {@code PathExpressionEvaluator} ({@code
 * src/include/expression_evaluator/path_evaluator.h}), evaluator family {@link
 * EvaluatorFamily#PATH}: evaluating path expressions is deferred.
 */
public final class PathExpressionEvaluator {

  private PathExpressionEvaluator() {}

  /**
   * Rejects an evaluator for {@code source} with {@code LBJ-expression-path} before any buffer is
   * allocated; never returns.
   */
  public static UnsupportedFeatureException reject(SourceRef source) {
    throw Placeholder.fail(
        ExpressionContracts.PATH_EVALUATOR, "PATH evaluator for " + source.renderedText());
  }
}
