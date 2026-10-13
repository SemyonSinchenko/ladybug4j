package io.github.semyonsinchenko.ladybug4j.catalog;

import io.github.semyonsinchenko.ladybug4j.common.support.Placeholder;

/**
 * Extension-provided types (native {@code src/extension} and its storage-extension surface) are
 * deferred; {@link #reject(String)} raises the stable diagnostic before any catalog mutation.
 */
public final class ExtensionTypes {

  private ExtensionTypes() {}

  /** Rejects an extension-provided type with the stable diagnostic before any catalog mutation. */
  public static void reject(String typeName) {
    Placeholder.fail(CatalogContracts.EXTENSION_TYPES, "extension types are deferred: " + typeName);
  }
}
