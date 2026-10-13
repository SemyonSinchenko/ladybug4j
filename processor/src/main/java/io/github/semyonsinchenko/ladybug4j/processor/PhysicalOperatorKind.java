package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/**
 * The named physical-operator vocabulary with explicit stable codes.
 *
 * <p>CSR expansion, index lookup, hash, aggregate, sort, and storage access stay visible physical
 * operators and are never classified as generated-stage operations; CSR expansion always ends a
 * straight-line generated block. The inventory grows with later stages. Codes are explicit values,
 * never ordinals.
 */
public enum PhysicalOperatorKind implements StableCode {
  CSR_EXPANSION(10),
  INDEX_LOOKUP(20),
  HASH(30),
  AGGREGATE(40),
  SORT(50),
  STORAGE_ACCESS(60);

  private final int stableCode;

  PhysicalOperatorKind(int stableCode) {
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
