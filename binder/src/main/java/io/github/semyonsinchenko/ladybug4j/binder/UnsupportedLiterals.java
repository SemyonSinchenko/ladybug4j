package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;

/**
 * Natively valid queries Ladybug4j does not bind yet: DOUBLE, INT128, and UINT128 literals. {@link
 * #reject(String)} raises the stable diagnostic instead of a fabricated binder message.
 */
public final class UnsupportedLiterals {

  private UnsupportedLiterals() {}

  /** Throws the stable diagnostic for the construct described by {@code detail}; never returns. */
  public static UnsupportedFeatureException reject(String detail) {
    throw Placeholder.fail(BinderContracts.UNSUPPORTED_LITERALS, detail);
  }
}
