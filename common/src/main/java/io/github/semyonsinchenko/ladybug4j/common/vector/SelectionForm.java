package io.github.semyonsinchenko.ladybug4j.common.vector;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/**
 * The stable form of a {@link SelectionVector}: contiguous {@code ALL}, ordered unique {@code
 * INDEXED} positions, or ascending {@code BITMASK} positions.
 *
 * <p>Codes are explicit values, never ordinals, so declaration order can never change identity.
 */
public enum SelectionForm implements StableCode {
  ALL(1),
  INDEXED(2),
  BITMASK(3);

  private final int stableCode;

  SelectionForm(int stableCode) {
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
