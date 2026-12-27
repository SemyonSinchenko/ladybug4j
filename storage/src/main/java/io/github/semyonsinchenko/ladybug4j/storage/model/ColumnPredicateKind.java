package io.github.semyonsinchenko.ladybug4j.storage.model;

/**
 * The comparison kind of a {@link ColumnPredicate}, carrying the native {@code ExpressionType} code
 * of its shape. The public predicate API takes the code; it is decoded here once, at construction.
 */
enum ColumnPredicateKind {
  EQUALS(ColumnPredicate.EQUALS),
  NOT_EQUALS(ColumnPredicate.NOT_EQUALS),
  GREATER_THAN(ColumnPredicate.GREATER_THAN),
  GREATER_THAN_EQUALS(ColumnPredicate.GREATER_THAN_EQUALS),
  LESS_THAN(ColumnPredicate.LESS_THAN),
  LESS_THAN_EQUALS(ColumnPredicate.LESS_THAN_EQUALS),
  IS_NULL(ColumnPredicate.IS_NULL),
  IS_NOT_NULL(ColumnPredicate.IS_NOT_NULL);

  private final int expressionType;

  ColumnPredicateKind(int expressionType) {
    this.expressionType = expressionType;
  }

  int expressionType() {
    return expressionType;
  }

  /** The comparison kind of {@code expressionType}, or {@code null} when it is not a comparison. */
  static ColumnPredicateKind comparison(int expressionType) {
    for (ColumnPredicateKind kind : values()) {
      if (kind.expressionType == expressionType && !kind.isNullTest()) {
        return kind;
      }
    }
    return null;
  }

  boolean isNullTest() {
    return switch (this) {
      case IS_NULL, IS_NOT_NULL -> true;
      case EQUALS, NOT_EQUALS, GREATER_THAN, GREATER_THAN_EQUALS, LESS_THAN, LESS_THAN_EQUALS ->
          false;
    };
  }
}
