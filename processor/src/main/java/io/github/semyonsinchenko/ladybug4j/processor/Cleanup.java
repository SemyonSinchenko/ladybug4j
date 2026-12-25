package io.github.semyonsinchenko.ladybug4j.processor;

/** Failure bookkeeping for cleanup paths that must close everything before rethrowing. */
public final class Cleanup {

  private Cleanup() {}

  /** Keeps the first failure as the primary one and attaches later ones as suppressed. */
  public static RuntimeException attach(RuntimeException primary, Throwable next) {
    RuntimeException runtime =
        next instanceof RuntimeException failure ? failure : new IllegalStateException(next);
    if (primary == null) {
      return runtime;
    }
    if (primary != next) {
      primary.addSuppressed(next);
    }
    return primary;
  }

  /** Closes {@code closeable}, recording a failure instead of throwing it. */
  public static RuntimeException close(AutoCloseable closeable, RuntimeException primary) {
    if (closeable == null) {
      return primary;
    }
    try {
      closeable.close();
    } catch (Exception | Error failure) {
      return attach(primary, failure);
    }
    return primary;
  }
}
