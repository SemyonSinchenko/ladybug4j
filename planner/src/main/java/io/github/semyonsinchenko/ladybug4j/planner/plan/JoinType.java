package io.github.semyonsinchenko.ladybug4j.planner.plan;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/**
 * Native {@code common::JoinType}. The read-only benchmark planner emits {@code INNER} joins only.
 */
public enum JoinType implements StableCode {
  INNER(0),
  LEFT(1),
  MARK(2),
  COUNT(3);

  private final int nativeCode;

  JoinType(int nativeCode) {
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
