package io.github.semyonsinchenko.ladybug4j.main;

/** Closing several resources in order and keeping the first failure. */
final class Closing {

  private Closing() {}

  /**
   * Closes {@code closeable} unless it is null and returns {@code primary}, or the close failure
   * when {@code primary} is null; a later failure is suppressed by the first.
   */
  static RuntimeException record(AutoCloseable closeable, RuntimeException primary) {
    if (closeable == null) {
      return primary;
    }
    try {
      closeable.close();
    } catch (Exception closeFailure) {
      RuntimeException runtime =
          closeFailure instanceof RuntimeException failure
              ? failure
              : new IllegalStateException(closeFailure);
      if (primary == null) {
        return runtime;
      }
      primary.addSuppressed(runtime);
    }
    return primary;
  }
}
