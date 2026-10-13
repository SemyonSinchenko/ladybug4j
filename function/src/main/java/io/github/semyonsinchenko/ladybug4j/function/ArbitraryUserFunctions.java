package io.github.semyonsinchenko.ladybug4j.function;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;

/**
 * Arbitrary user-defined function registration is deferred; {@link #reject(String)} raises the
 * stable diagnostic before any registration state is created.
 */
public final class ArbitraryUserFunctions {

  private ArbitraryUserFunctions() {}

  /** Rejects a user-defined function with the stable diagnostic before any side effect. */
  public static void reject(String functionName) {
    Placeholder.fail(
        FunctionContracts.ARBITRARY_USER_FUNCTIONS,
        "arbitrary user-defined functions are deferred: " + functionName);
  }
}
