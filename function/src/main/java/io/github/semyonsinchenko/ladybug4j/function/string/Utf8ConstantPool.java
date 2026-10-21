package io.github.semyonsinchenko.ladybug4j.function.string;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;

/** Shared process-local interning of immutable UTF-8 literal encodings. */
public final class Utf8ConstantPool {
  private static final ConcurrentMap<String, Utf8Constant> CONSTANTS = new ConcurrentHashMap<>();

  private Utf8ConstantPool() {}

  public static Utf8Constant encode(String literal) {
    if (literal == null) throw new IllegalArgumentException("literal");
    return CONSTANTS.computeIfAbsent(literal, Utf8Constant::new);
  }
}
