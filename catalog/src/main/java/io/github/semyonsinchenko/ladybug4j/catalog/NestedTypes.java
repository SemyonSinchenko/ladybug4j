package io.github.semyonsinchenko.ladybug4j.catalog;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;

/**
 * Nested/structured types (native {@code STRUCT}, {@code LIST}, {@code MAP}, {@code UNION}, {@code
 * ARRAY}) are deferred; every entry point raises the stable diagnostic before any decode, catalog
 * mutation, or type publication. Diagnostics carry the enclosing entry name and a bounded byte
 * range so the rejection names exactly what stayed undecoded.
 */
public final class NestedTypes {

  private NestedTypes() {}

  /** Rejects a nested type with the stable diagnostic before any catalog mutation. */
  public static void reject(String typeName) {
    Placeholder.fail(CatalogContracts.NESTED_TYPES, "nested types are deferred: " + typeName);
  }

  /**
   * Rejects a nested type frame met while decoding {@code entryName}, reporting the bounded
   * undecoded byte range {@code [startOffset, endOffset)} of the reader's virtual stream.
   */
  public static void reject(String typeName, String entryName, long startOffset, long endOffset) {
    Placeholder.fail(
        CatalogContracts.NESTED_TYPES,
        "nested type "
            + typeName
            + " in entry "
            + entryName
            + " stays undecoded; frame bytes ["
            + startOffset
            + ", "
            + endOffset
            + ")");
  }
}
