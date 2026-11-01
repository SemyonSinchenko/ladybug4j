package io.github.semyonsinchenko.ladybug4j.parser.expression;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/** Native {@code common::ExpressionType} with its {@code v0.22.1} {@code uint8} codes. */
public enum ExpressionType implements StableCode {
  OR(0),
  XOR(1),
  AND(2),
  NOT(3),
  EQUALS(10),
  NOT_EQUALS(11),
  GREATER_THAN(12),
  GREATER_THAN_EQUALS(13),
  LESS_THAN(14),
  LESS_THAN_EQUALS(15),
  IS_NULL(50),
  IS_NOT_NULL(51),
  PROPERTY(60),
  LITERAL(70),
  STAR(80),
  VARIABLE(90),
  PATH(91),
  PATTERN(92),
  PARAMETER(100),
  FUNCTION(110),
  AGGREGATE_FUNCTION(130),
  SUBQUERY(190),
  CASE_ELSE(200),
  GRAPH(210),
  LAMBDA(220),
  INVALID(255);

  private final int nativeCode;

  ExpressionType(int nativeCode) {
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
