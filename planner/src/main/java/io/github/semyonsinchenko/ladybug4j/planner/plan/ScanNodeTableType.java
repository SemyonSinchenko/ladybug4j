package io.github.semyonsinchenko.ladybug4j.planner.plan;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/**
 * Native {@code LogicalScanNodeTableType}. The planner emits {@code SCAN}; index scans are selected
 * after planning.
 */
public enum ScanNodeTableType implements StableCode {
  SCAN(0),
  PRIMARY_KEY_SCAN(1),
  SECONDARY_INDEX_SCAN(2);

  private final int nativeCode;

  ScanNodeTableType(int nativeCode) {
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
