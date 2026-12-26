package io.github.semyonsinchenko.ladybug4j.planner.plan;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/**
 * Native {@code planner::SIPDirection}. {@code FORCE_BUILD_TO_PROBE} is representable but
 * unsupported.
 */
public enum SipDirection implements StableCode {
  NONE(0),
  PROBE_TO_BUILD(1),
  BUILD_TO_PROBE(2),
  FORCE_BUILD_TO_PROBE(3);

  private final int nativeCode;

  SipDirection(int nativeCode) {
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
