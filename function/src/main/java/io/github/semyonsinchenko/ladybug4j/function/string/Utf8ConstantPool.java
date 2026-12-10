package io.github.semyonsinchenko.ladybug4j.function.string;

import java.util.HashMap;
import java.util.Map;

/**
 * Interning of immutable UTF-8 literal encodings. The owner (a plan or one bind call) closes the
 * pool; constants it produced stay valid after closure because they are heap-backed and immutable.
 */
public final class Utf8ConstantPool implements AutoCloseable {
  private final Map<String, Utf8Constant> constants = new HashMap<>();
  // BLOB constants by the hex of their bytes (change 158).
  private final Map<String, Utf8Constant> byteConstants = new HashMap<>();
  private boolean closed;

  public synchronized Utf8Constant encode(String literal) {
    if (closed) throw new IllegalStateException("UTF-8 constant pool is closed");
    if (literal == null) throw new IllegalArgumentException("literal");
    return constants.computeIfAbsent(literal, Utf8Constant::new);
  }

  /** The constant of {@code value}'s bytes, which need not be UTF-8 ({@code BLOB}, change 158). */
  public synchronized Utf8Constant encodeBytes(byte[] value) {
    if (closed) throw new IllegalStateException("UTF-8 constant pool is closed");
    if (value == null) throw new IllegalArgumentException("value");
    return byteConstants.computeIfAbsent(
        java.util.HexFormat.of().formatHex(value), hex -> new Utf8Constant(value));
  }

  @Override
  public synchronized void close() {
    if (closed) return;
    closed = true;
    constants.clear();
    byteConstants.clear();
  }
}
