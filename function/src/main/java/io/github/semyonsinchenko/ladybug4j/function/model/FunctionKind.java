package io.github.semyonsinchenko.ladybug4j.function.model;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/**
 * Function-kind vocabulary mirroring native {@code src/include/function/function.h}, {@code
 * aggregate_function.h}, {@code rewrite_function.h}, and table function surfaces. Stable codes are
 * explicit Java-side identities, never ordinals and never unverified native numeric values; native
 * encodings are fixture-established only in later stages.
 */
public enum FunctionKind implements StableCode {
  SCALAR(10),
  AGGREGATE(20),
  TABLE(30),

  /** Native {@code RewriteFunction}: overloads but no return type and no kernel. */
  REWRITE(40);

  private final int stableCode;

  FunctionKind(int stableCode) {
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
