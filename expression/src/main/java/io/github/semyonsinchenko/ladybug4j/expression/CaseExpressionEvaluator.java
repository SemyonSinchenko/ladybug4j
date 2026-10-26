package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;

/**
 * The placeholder of native {@code CaseExpressionEvaluator} ({@code
 * src/include/expression_evaluator/case_evaluator.h}), evaluator family {@link
 * EvaluatorFamily#CASE_ELSE}: evaluating {@code CASE ... ELSE} expressions is deferred.
 */
public final class CaseExpressionEvaluator {

  private CaseExpressionEvaluator() {}

  /**
   * Rejects an evaluator for {@code source} with {@code LBJ-expression-case-else} before any buffer
   * is allocated; never returns.
   */
  public static UnsupportedFeatureException reject(SourceRef source) {
    throw Placeholder.fail(
        ExpressionContracts.CASE_ELSE_EVALUATOR,
        "CASE_ELSE evaluator for " + source.renderedText());
  }
}
