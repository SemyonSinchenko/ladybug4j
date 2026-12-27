package io.github.semyonsinchenko.ladybug4j.catalog.internal;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;

/**
 * Extension-provided types (native {@code src/extension} and its storage-extension surface) are
 * deferred; every entry point raises the stable diagnostic before any decode, catalog mutation, or
 * type publication. Diagnostics carry the enclosing entry name and a bounded byte range.
 */
public final class ExtensionTypes {

  private ExtensionTypes() {}

  /** Rejects an extension-provided type with the stable diagnostic before any catalog mutation. */
  public static void reject(String typeName) {
    Placeholder.fail(CatalogContracts.EXTENSION_TYPES, "extension types are deferred: " + typeName);
  }

  /**
   * Rejects a user-defined/extension type frame met while decoding {@code entryName}, reporting the
   * bounded undecoded byte range {@code [startOffset, endOffset)} of the reader's virtual stream.
   */
  public static void reject(String typeName, String entryName, long startOffset, long endOffset) {
    Placeholder.fail(
        CatalogContracts.EXTENSION_TYPES,
        "extension type "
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
