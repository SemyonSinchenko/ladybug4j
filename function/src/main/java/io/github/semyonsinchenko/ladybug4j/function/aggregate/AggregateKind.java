package io.github.semyonsinchenko.ladybug4j.function.aggregate;

import io.github.semyonsinchenko.ladybug4j.function.FunctionOverload;

/**
 * The implemented aggregate functions; {@code DISTINCT} is a property of the aggregate, not a kind.
 */
public enum AggregateKind {
  COUNT_STAR,
  COUNT,
  SUM,
  AVG,
  MIN,
  MAX;

  /**
   * The kind of a bound, implemented aggregate overload.
   *
   * @throws IllegalArgumentException for an overload that is not an implemented aggregate
   */
  public static AggregateKind of(FunctionOverload overload) {
    return switch (overload.scalarImplementation()) {
      case COUNT -> overload.parameterTypes().isEmpty() ? COUNT_STAR : COUNT;
      case SUM -> SUM;
      case AVG -> AVG;
      case MIN -> MIN;
      case MAX -> MAX;
      case UNIMPLEMENTED,
          EQUALS,
          NOT_EQUALS,
          LESS_THAN,
          LESS_THAN_EQUALS,
          GREATER_THAN,
          GREATER_THAN_EQUALS,
          AND,
          IS_NOT_NULL,
          CONTAINS,
          TO_DATE ->
          throw new IllegalArgumentException("not an implemented aggregate: " + overload);
    };
  }

  /** Whether a result is null when the aggregate saw no non-null argument. */
  public boolean nullable() {
    return switch (this) {
      case COUNT_STAR, COUNT -> false;
      case SUM, AVG, MIN, MAX -> true;
    };
  }
}
