package io.github.semyonsinchenko.ladybug4j.function;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/**
 * Identity of the per-value implementation in {@code function.scalar} an overload evaluates with.
 * Stable codes are explicit Java-side identities, never ordinals.
 */
public enum ScalarImplementation implements StableCode {
  /** Registered only so resolution and diagnostics match native; binding to it is unsupported. */
  UNIMPLEMENTED(0),

  EQUALS(10),
  NOT_EQUALS(11),
  LESS_THAN(12),
  LESS_THAN_EQUALS(13),
  GREATER_THAN(14),
  GREATER_THAN_EQUALS(15),
  /** Three-valued conjunction. */
  AND(20),

  IS_NOT_NULL(30),
  /** Byte-string containment through {@code StringKernels}. */
  CONTAINS(40),

  /** {@code DateParser} string-to-date conversion. */
  TO_DATE(50),

  /** Accumulated by the aggregate operators of later stages; no per-value function. */
  AGGREGATE(60);

  private final int stableCode;

  ScalarImplementation(int stableCode) {
    this.stableCode = stableCode;
  }

  @Override
  public int stableCode() {
    return stableCode;
  }

  @Override
  public String stableName() {
    return name();
  }
}
