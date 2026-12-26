package io.github.semyonsinchenko.ladybug4j.function.model;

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

  /** Kleene disjunction: true dominates, null only when no argument is true. */
  THREE_VALUED_OR(21),

  /** Never null; the result reports whether the argument is null. */
  NEVER_NULL_INPUT_SENSITIVE(30),

  /** Aggregate that skips null inputs and never returns null. */
  IGNORE_NULLS(40),

  /**
   * Never null; the definition reads its inputs' nulls itself, as list and array construction keeps
   * null arguments as null elements.
   */
  NEVER_NULL(50);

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
