package io.github.semyonsinchenko.ladybug4j.parser.query;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/** Native {@code common::QueryRelType} with its {@code v0.22.1} codes. */
public enum QueryRelType implements StableCode {
  NON_RECURSIVE(0),
  VARIABLE_LENGTH_WALK(1),
  VARIABLE_LENGTH_TRAIL(2),
  VARIABLE_LENGTH_ACYCLIC(3),
  SHORTEST(4),
  ALL_SHORTEST(5),
  WEIGHTED_SHORTEST(6),
  ALL_WEIGHTED_SHORTEST(7);

  private final int nativeCode;

  QueryRelType(int nativeCode) {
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
