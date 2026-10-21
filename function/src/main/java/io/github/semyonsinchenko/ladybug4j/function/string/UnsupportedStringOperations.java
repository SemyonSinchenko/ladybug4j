package io.github.semyonsinchenko.ladybug4j.function.string;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import io.github.semyonsinchenko.ladybug4j.function.FunctionContracts;

/** Stable rejection boundary for deferred case, collation, and code-point string semantics. */
public final class UnsupportedStringOperations {
  private UnsupportedStringOperations() {}

  public static void reject(String operation) {
    Placeholder.fail(
        FunctionContracts.UNSUPPORTED_STRING_OPERATIONS,
        "case, collation, and code-point string operations are deferred: " + operation);
  }
}
