package io.github.semyonsinchenko.ladybug4j.planner.plan;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/** Native {@code common::ExtendDirection}: the direction an extension reads a relationship in. */
public enum ExtendDirection implements StableCode {
  FWD(0),
  BWD(1),
  BOTH(2);

  private final int nativeCode;

  ExtendDirection(int nativeCode) {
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
