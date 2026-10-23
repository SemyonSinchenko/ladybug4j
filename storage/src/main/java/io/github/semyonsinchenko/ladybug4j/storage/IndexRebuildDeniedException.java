package io.github.semyonsinchenko.ladybug4j.storage;

/** A rebuild admission failure; the store discloses SCAN rather than publishing partial bytes. */
final class IndexRebuildDeniedException extends RuntimeException {
  IndexRebuildDeniedException(String message, Throwable cause) {
    super(message, cause);
  }
}
