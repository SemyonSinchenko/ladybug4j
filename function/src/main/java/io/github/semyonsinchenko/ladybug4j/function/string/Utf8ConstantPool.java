package io.github.semyonsinchenko.ladybug4j.function.string;

import java.util.HashMap;
import java.util.Map;

/**
 * Interning of immutable UTF-8 literal encodings. The owner (a plan or one bind call) closes the
 * pool; constants it produced stay valid after closure because they are heap-backed and immutable.
 */
public final class Utf8ConstantPool implements AutoCloseable {
  private final Map<String, Utf8Constant> constants = new HashMap<>();
  private boolean closed;

  public synchronized Utf8Constant encode(String literal) {
    if (closed) throw new IllegalStateException("UTF-8 constant pool is closed");
    if (literal == null) throw new IllegalArgumentException("literal");
    return constants.computeIfAbsent(literal, Utf8Constant::new);
  }

  @Override
  public synchronized void close() {
    if (closed) return;
    closed = true;
    constants.clear();
  }
}
