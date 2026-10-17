package io.github.semyonsinchenko.ladybug4j.common.memory;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/**
 * The stable purpose of one native allocation, recorded by every {@link MemoryOwner} for
 * diagnostics and accounting.
 *
 * <p>Codes are explicit values, never ordinals, so declaration order can never change identity.
 */
public enum MemoryPurpose implements StableCode {
  DATA(1),
  VALIDITY(2),
  OFFSET(3),
  AUXILIARY(4),
  SELECTION(5),
  TABLE_ID(6),
  SCRATCH(7);

  private final int stableCode;

  MemoryPurpose(int stableCode) {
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
