package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;

/**
 * Natively valid queries Ladybug4j does not bind yet: expression operations over types whose
 * contract table support class is not {@code QUERY} ({@code common.contract.Types.LogicalTypeId}),
 * such as TIMESTAMP comparisons and node or relationship values. {@link #reject(String)} raises the
 * stable diagnostic instead of a fabricated binder message.
 */
public final class UnsupportedTypes {

  private UnsupportedTypes() {}

  /** Throws the stable diagnostic for the construct described by {@code detail}; never returns. */
  public static UnsupportedFeatureException reject(String detail) {
    throw Placeholder.fail(BinderContracts.UNSUPPORTED_TYPES, detail);
  }
}
