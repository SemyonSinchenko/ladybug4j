package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PathExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;

/**
 * Recursive-path binding: a deferred area of the binder.
 *
 * <p>Native counterpart: the recursive pattern surface of {@code src/include/binder}. {@link
 * #reject(String)} raises the stable unsupported-feature diagnostic before any binding work happens
 * and never returns fabricated results.
 */
public final class RecursivePath {

  private RecursivePath() {}

  /** Rejects recursive-path binding with its stable diagnostic. */
  public static void reject(String pattern) {
    Placeholder.fail(
        BinderContracts.RECURSIVE_PATH, "recursive path binding is deferred: " + pattern);
  }

  /**
   * Rejects any surviving path value in a bound expression tree: a named path or a recursive
   * relationship variable outside {@code length}. The walk runs after a projection item, {@code
   * WHERE} or {@code ORDER BY} expression is bound, so an error inside its children wins.
   */
  public static void requireNoPathValue(BoundExpression expression) {
    if (expression instanceof PathExpression
        || expression instanceof RelExpression rel && rel.isRecursive()) {
      reject(expression.render());
    }
    for (BoundExpression child : expression.children()) {
      requireNoPathValue(child);
    }
  }
}
