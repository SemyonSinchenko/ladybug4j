package io.github.semyonsinchenko.ladybug4j.parser.query;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/** Native {@code common::MatchClauseType} with its {@code v0.22.1} codes. */
public enum MatchClauseType implements StableCode {
  MATCH(0),
  OPTIONAL_MATCH(1);

  private final int nativeCode;

  MatchClauseType(int nativeCode) {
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
