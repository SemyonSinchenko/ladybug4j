package io.github.semyonsinchenko.ladybug4j.function;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;

/**
 * A native {@code v0.22.1} built-in function that Ladybug4j does not implement yet; {@link
 * #reject(String)} raises the stable diagnostic instead of the native "does not exist" error, which
 * would misreport a valid query (design D4).
 */
public final class UnsupportedBuiltin {

  private UnsupportedBuiltin() {}

  /** Rejects a natively known built-in function with the stable diagnostic; never returns. */
  public static UnsupportedFeatureException reject(String functionName) {
    throw Placeholder.fail(
        FunctionContracts.UNSUPPORTED_BUILTIN,
        "native built-in function " + functionName + " is not implemented");
  }
}
