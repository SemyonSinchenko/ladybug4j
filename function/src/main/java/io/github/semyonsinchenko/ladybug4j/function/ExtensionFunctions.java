package io.github.semyonsinchenko.ladybug4j.function;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;

/**
 * Loadable extension functions (native {@code src/extension}) are deferred; {@link #reject(String)}
 * raises the stable diagnostic before any extension load or registration.
 */
public final class ExtensionFunctions {

  private ExtensionFunctions() {}

  /** Rejects an extension function with the stable diagnostic before any side effect. */
  public static void reject(String functionName) {
    Placeholder.fail(
        FunctionContracts.EXTENSION_FUNCTIONS, "extension functions are deferred: " + functionName);
  }
}
