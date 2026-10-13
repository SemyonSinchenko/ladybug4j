package io.github.semyonsinchenko.ladybug4j.binder;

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
}
