package io.github.semyonsinchenko.ladybug4j.parser.query;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/**
 * Native {@code parser::ArrowDirection}: {@code <-}, {@code ->}, or undirected, with {@code
 * v0.21.1} codes.
 */
public enum ArrowDirection implements StableCode {
  LEFT(0),
  RIGHT(1),
  BOTH(2);

  private final int nativeCode;

  ArrowDirection(int nativeCode) {
    this.nativeCode = nativeCode;
  }

  @Override
  public int stableCode() {
    return nativeCode;
  }

  @Override
  public String stableName() {
    return name();
  }
}
