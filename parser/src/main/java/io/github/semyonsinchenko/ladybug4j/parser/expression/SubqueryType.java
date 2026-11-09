package io.github.semyonsinchenko.ladybug4j.parser.expression;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/** Native {@code common::SubqueryType} with its {@code v0.22.1} codes. */
public enum SubqueryType implements StableCode {
  COUNT(1),
  EXISTS(2);

  private final int nativeCode;

  SubqueryType(int nativeCode) {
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
