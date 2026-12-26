package io.github.semyonsinchenko.ladybug4j.function.model;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/**
 * The execution form a later code-generation stage may use for an overload. Stable codes are
 * explicit Java-side identities, never ordinals.
 */
public enum VectorCapability implements StableCode {
  /** Evaluated value by value only. */
  SCALAR_ONLY(10),

  /** Has byte-string kernels over Arrow-layout string buffers. */
  BYTE_STRING_KERNEL(20),

  /** Maps onto primitive Vector API lanes. */
  PRIMITIVE_LANES(30),

  /**
   * Reads or writes {@code LIST}, {@code ARRAY}, {@code STRUCT}, {@code MAP}, or {@code UNION}
   * values through borrowed structural access: the batch loop is generated, and the fused stage ABI
   * has no form for it yet, so a fused region lowers it to an unsupported node with its
   * descriptor's reason. The evaluator resolves every type-dependent fact (child types, array
   * sizes, field names, union members, the extracted child) from the complete operand types per
   * evaluator, so no generated class or stage cache entry depends on them.
   */
  STRUCTURAL(40);

  private final int stableCode;

  VectorCapability(int stableCode) {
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
