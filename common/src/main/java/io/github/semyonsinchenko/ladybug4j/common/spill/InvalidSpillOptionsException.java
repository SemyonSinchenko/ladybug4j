package io.github.semyonsinchenko.ladybug4j.common.spill;

/**
 * A spill directory that names a regular file or cannot be created, written or cleaned when the
 * database opens; nothing was created and no database file was opened.
 */
public final class InvalidSpillOptionsException extends IllegalArgumentException {

  InvalidSpillOptionsException(String message) {
    super(message);
  }

  InvalidSpillOptionsException(String message, Throwable cause) {
    super(message, cause);
  }
}
