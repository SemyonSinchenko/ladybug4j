package io.github.semyonsinchenko.ladybug4j.planner.plan;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/**
 * Native {@code common::AccumulateType}. Only {@code REGULAR} is supported; {@code OPTIONAL_}
 * serves optional match.
 */
public enum AccumulateType implements StableCode {
  REGULAR(0),
  OPTIONAL_(1);

  private final int nativeCode;

  AccumulateType(int nativeCode) {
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
