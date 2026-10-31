package io.github.semyonsinchenko.ladybug4j.function;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCode;

/**
 * Which errors evaluating an overload can raise for well-typed inputs. Stable codes are explicit
 * Java-side identities, never ordinals.
 */
public enum ErrorBehavior implements StableCode {
  /** Evaluation cannot fail for well-typed inputs. */
  NEVER(10),

  /** Evaluation can fail with a native conversion error, as string-to-date parsing does. */
  CONVERSION(20),

  /** Evaluation can fail with a native overflow error, as an aggregate {@code SUM} does. */
  OVERFLOW(30);

  private final int stableCode;

  ErrorBehavior(int stableCode) {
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
