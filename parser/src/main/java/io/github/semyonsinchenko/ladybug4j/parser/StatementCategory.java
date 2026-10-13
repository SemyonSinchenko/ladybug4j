package io.github.semyonsinchenko.ladybug4j.parser;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/**
 * Explicit categories for parsed statements. The supported read-only Cypher subset is the only
 * category with eventual behavior; every other category is rejected deterministically through
 * {@link UnsupportedStatements}.
 */
public enum StatementCategory implements StableCode {
  SUPPORTED(1),
  UNSUPPORTED_STATEMENT(2),
  BROAD_GQL(3);

  private final int stableCode;

  StatementCategory(int stableCode) {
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
