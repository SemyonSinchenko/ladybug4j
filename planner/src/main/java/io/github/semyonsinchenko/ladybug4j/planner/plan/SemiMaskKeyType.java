package io.github.semyonsinchenko.ladybug4j.planner.plan;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/**
 * Native {@code planner::SemiMaskKeyType}: the vector a semi masker collects offsets from. Only
 * {@code NODE} is supported.
 */
public enum SemiMaskKeyType implements StableCode {
  NODE(0),
  PATH(1),
  NODE_ID_LIST(2);

  private final int nativeCode;

  SemiMaskKeyType(int nativeCode) {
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
