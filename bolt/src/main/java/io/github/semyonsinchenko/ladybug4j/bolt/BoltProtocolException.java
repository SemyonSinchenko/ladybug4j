package io.github.semyonsinchenko.ladybug4j.bolt;

/**
 * A client broke the Bolt protocol: malformed framing or PackStream, an unknown message, or a
 * message in a state that does not allow it. The connection answers with a {@code FAILURE} where
 * the protocol allows one and then closes.
 */
final class BoltProtocolException extends RuntimeException {

  BoltProtocolException(String message) {
    super(message, null, false, false);
  }
}
