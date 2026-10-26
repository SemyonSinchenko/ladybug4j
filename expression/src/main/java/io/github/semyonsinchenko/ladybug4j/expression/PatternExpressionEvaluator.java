package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;

/**
 * The placeholder of native {@code PatternExpressionEvaluator} ({@code
 * src/include/expression_evaluator/pattern_evaluator.h}), evaluator family {@link
 * EvaluatorFamily#NODE_REL}: evaluating node and relationship pattern expressions is deferred.
 */
public final class PatternExpressionEvaluator {

  private PatternExpressionEvaluator() {}

  /**
   * Rejects an evaluator for {@code source} with {@code LBJ-expression-node-rel} before any buffer
   * is allocated; never returns.
   */
  public static UnsupportedFeatureException reject(SourceRef source) {
    throw Placeholder.fail(
        ExpressionContracts.NODE_REL_EVALUATOR, "NODE_REL evaluator for " + source.renderedText());
  }
}
