package io.github.semyonsinchenko.ladybug4j.planner.plan;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/** Native {@code planner::SemiMaskPosition}: where a join's semi maskers sit. */
public enum SemiMaskPosition implements StableCode {
  NONE(0),
  ON_BUILD(1),
  ON_PROBE(2),
  PROHIBIT_PROBE_TO_BUILD(3),
  PROHIBIT(4);

  private final int nativeCode;

  SemiMaskPosition(int nativeCode) {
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
