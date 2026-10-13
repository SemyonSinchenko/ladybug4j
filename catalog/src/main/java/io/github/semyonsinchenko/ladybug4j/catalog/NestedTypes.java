package io.github.semyonsinchenko.ladybug4j.catalog;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;

/**
 * Nested/structured types (native {@code STRUCT}, {@code LIST}, {@code MAP}, {@code UNION}) are
 * deferred; {@link #reject(String)} raises the stable diagnostic before any catalog mutation.
 */
public final class NestedTypes {

  private NestedTypes() {}

  /** Rejects a nested type with the stable diagnostic before any catalog mutation. */
  public static void reject(String typeName) {
    Placeholder.fail(CatalogContracts.NESTED_TYPES, "nested types are deferred: " + typeName);
  }
}
