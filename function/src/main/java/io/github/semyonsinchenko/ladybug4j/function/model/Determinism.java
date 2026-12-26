package io.github.semyonsinchenko.ladybug4j.function.model;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/**
 * Whether equal inputs always produce equal results. Stable codes are explicit Java-side
 * identities, never ordinals.
 */
public enum Determinism implements StableCode {
  /** Equal inputs always produce equal results. */
  DETERMINISTIC(10),

  /** Results may differ between evaluations of equal inputs. */
  NON_DETERMINISTIC(20);

  private final int stableCode;

  Determinism(int stableCode) {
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
