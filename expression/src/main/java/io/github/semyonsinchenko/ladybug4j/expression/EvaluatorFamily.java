package io.github.semyonsinchenko.ladybug4j.expression;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/**
 * Native {@code evaluator::EvaluatorType} of Ladybug {@code v0.21.1} with its {@code uint8} codes.
 * {@link #LITERAL}, {@link #REFERENCE}, and {@link #FUNCTION} evaluators are implemented; every
 * other family is a placeholder whose evaluator creation fails with {@code LBJ-expression-<family>}
 * before any buffer is allocated.
 */
public enum EvaluatorFamily implements StableCode {
  CASE_ELSE(0),
  FUNCTION(1),
  LAMBDA_PARAM(2),
  LIST_LAMBDA(3),
  LITERAL(4),
  PATH(5),
  NODE_REL(6),
  REFERENCE(8);

  private final int nativeCode;

  EvaluatorFamily(int nativeCode) {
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
