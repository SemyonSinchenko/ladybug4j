package io.github.semyonsinchenko.ladybug4j.planner.plan;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/** Native {@code planner::SemiMaskTargetType}: the operator a semi mask filters. */
public enum SemiMaskTargetType implements StableCode {
  SCAN_NODE(0),
  RECURSIVE_EXTEND_INPUT_NODE(2),
  RECURSIVE_EXTEND_OUTPUT_NODE(3),
  RECURSIVE_EXTEND_PATH_NODE(4),
  GDS_GRAPH_NODE(5),
  EXTEND_NBR_NODE(6);

  private final int nativeCode;

  SemiMaskTargetType(int nativeCode) {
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
