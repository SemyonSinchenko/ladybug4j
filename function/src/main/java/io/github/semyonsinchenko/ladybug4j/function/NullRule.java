package io.github.semyonsinchenko.ladybug4j.function;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/**
 * How an overload's result nullability follows its inputs. Stable codes are explicit Java-side
 * identities, never ordinals.
 */
public enum NullRule implements StableCode {
  /** Null when any argument is null. */
  PROPAGATE(10),

  /** Kleene conjunction: false dominates, null only when no argument is false. */
  THREE_VALUED_AND(20),

  /** Never null; the result reports whether the argument is null. */
  NEVER_NULL_INPUT_SENSITIVE(30),

  /** Aggregate that skips null inputs and never returns null. */
  IGNORE_NULLS(40);

  private final int stableCode;

  NullRule(int stableCode) {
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
