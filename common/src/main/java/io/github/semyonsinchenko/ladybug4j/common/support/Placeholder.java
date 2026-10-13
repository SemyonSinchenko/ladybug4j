package io.github.semyonsinchenko.ladybug4j.common.support;

/**
 * The shared rejection helper for every {@link SupportStatus#PLACEHOLDER} and unsupported {@link
 * SupportStatus#PARTIAL} path. It performs no allocation, file access, or state publication: it
 * only raises the stable {@link UnsupportedFeatureException} named by the entry.
 */
public final class Placeholder {

  private Placeholder() {}

  /** Raises the stable unsupported-feature error for {@code entry}. */
  public static void fail(SupportEntry entry) {
    fail(entry, null);
  }

  /**
   * Raises the stable unsupported-feature error for {@code entry}, appending {@code detail} to the
   * message without changing the diagnostic identifier.
   */
  public static void fail(SupportEntry entry, String detail) {
    if (entry.status() == SupportStatus.IMPLEMENTED) {
      throw new IllegalStateException(
          "implemented contracts must not fail as unsupported: " + entry.diagnosticId());
    }
    throw new UnsupportedFeatureException(entry, detail);
  }
}
