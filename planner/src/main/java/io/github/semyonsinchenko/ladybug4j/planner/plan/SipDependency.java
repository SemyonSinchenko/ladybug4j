package io.github.semyonsinchenko.ladybug4j.planner.plan;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/** Native {@code planner::SIPDependency}: which join side's pipelines are built first. */
public enum SipDependency implements StableCode {
  NONE(0),
  PROBE_DEPENDS_ON_BUILD(1),
  BUILD_DEPENDS_ON_PROBE(2);

  private final int nativeCode;

  SipDependency(int nativeCode) {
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
