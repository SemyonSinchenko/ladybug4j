package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;

/**
 * Natively valid queries Ladybug4j does not bind yet: parsed operators outside the benchmark subset
 * (OR, XOR, NOT, IS NULL, STARTS WITH, ENDS WITH) and expression forms the native binder accepts
 * but Ladybug4j does not bind. {@link #reject(String)} raises the stable diagnostic instead of a
 * fabricated binder message.
 */
public final class UnsupportedExpressions {

  private UnsupportedExpressions() {}

  /** Throws the stable diagnostic for the construct described by {@code detail}; never returns. */
  public static UnsupportedFeatureException reject(String detail) {
    throw Placeholder.fail(BinderContracts.UNSUPPORTED_EXPRESSIONS, detail);
  }
}
