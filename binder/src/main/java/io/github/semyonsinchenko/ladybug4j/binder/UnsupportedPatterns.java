package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;

/**
 * Natively valid queries Ladybug4j does not bind yet: pattern forms whose native binding order or
 * catalog context Ladybug4j cannot reproduce: several inline properties on one pattern, partitioned
 * tables, and attached-database labels. {@link #reject(String)} raises the stable diagnostic
 * instead of a fabricated binder message.
 */
public final class UnsupportedPatterns {

  private UnsupportedPatterns() {}

  /** Throws the stable diagnostic for the construct described by {@code detail}; never returns. */
  public static UnsupportedFeatureException reject(String detail) {
    throw Placeholder.fail(BinderContracts.UNSUPPORTED_PATTERNS, detail);
  }
}
