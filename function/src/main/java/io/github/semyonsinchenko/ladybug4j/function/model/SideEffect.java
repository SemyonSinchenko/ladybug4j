package io.github.semyonsinchenko.ladybug4j.function.model;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/**
 * Whether evaluating an overload changes observable state. Stable codes are explicit Java-side
 * identities, never ordinals.
 */
public enum SideEffect implements StableCode {
  /** Evaluation changes no observable state. */
  NONE(10),

  /** Evaluation changes database or session state, as native sequence functions do. */
  MUTATES_STATE(20);

  private final int stableCode;

  SideEffect(int stableCode) {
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
