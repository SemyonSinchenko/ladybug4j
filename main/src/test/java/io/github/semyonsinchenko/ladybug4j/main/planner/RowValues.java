package io.github.semyonsinchenko.ladybug4j.main.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RowReferenceEvaluator;
import java.util.Map;

/**
 * Row-at-a-time values and expression evaluation for the test interpreter and the naive matcher,
 * through the shared {@link RowReferenceEvaluator} oracle. Values are {@code Long} (INT64), {@link
 * RowReferenceEvaluator.Date}, {@code Boolean}, {@link RowReferenceEvaluator.Str} (UTF-8 bytes),
 * {@link io.github.semyonsinchenko.ladybug4j.common.compat.InternalId}, or {@code null}.
 */
final class RowValues {

  private RowValues() {}

  /** Normalizes a hand-written value: strings become byte strings. */
  static Object of(Object value) {
    return RowReferenceEvaluator.of(value);
  }

  /** Evaluates {@code expression} over a row keyed by unique name. */
  static Object evaluate(BoundExpression expression, Map<String, Object> row) {
    return RowReferenceEvaluator.evaluate(expression, row);
  }

  /** Whether a predicate value keeps a row: only a valid {@code true}. */
  static boolean keeps(Object value) {
    return RowReferenceEvaluator.keeps(value);
  }
}
