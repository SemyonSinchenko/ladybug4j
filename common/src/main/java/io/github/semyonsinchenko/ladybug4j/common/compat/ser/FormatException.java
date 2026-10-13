package io.github.semyonsinchenko.ladybug4j.common.compat.ser;

/**
 * The stable error type for malformed native-format input: truncated regions, impossible declared
 * lengths, out-of-range values, invalid tags, and malformed required UTF-8. Raised before any
 * out-of-bounds access or unbounded allocation; the message identifies the violated check without
 * embedding raw payload content.
 *
 * <p>Lifetime: stateless diagnostic ({@code IMMUTABLE_PLAN}).
 */
public class FormatException extends RuntimeException {

  public FormatException(String message) {
    super(message);
  }

  public FormatException(String message, Throwable cause) {
    super(message, cause);
  }
}
