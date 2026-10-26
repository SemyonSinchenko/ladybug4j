package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ExpressionType;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;

/**
 * The native predicate shapes plan rewrites reason about, so modules above the planner classify
 * conjuncts without the parser's expression-type vocabulary: equality comparisons (native {@code
 * estimateFilter}), and column predicates (native {@code ColumnPredicateUtil::tryConvert}).
 */
public final class PredicateForms {

  private static final Set<ExpressionType> COMPARISONS =
      EnumSet.of(
          ExpressionType.EQUALS,
          ExpressionType.NOT_EQUALS,
          ExpressionType.GREATER_THAN,
          ExpressionType.GREATER_THAN_EQUALS,
          ExpressionType.LESS_THAN,
          ExpressionType.LESS_THAN_EQUALS);

  private PredicateForms() {}

  /** An {@code EQUALS} comparison of two operands. */
  public static boolean isEquality(BoundExpression predicate) {
    return predicate.expressionType() == ExpressionType.EQUALS && predicate.children().size() == 2;
  }

  /**
   * Whether {@code conjunct} converts to a storage column predicate on {@code property}: a
   * comparison of the property with a literal, in either operand order, or a null check of it.
   */
  public static boolean isColumnPredicate(PropertyExpression property, BoundExpression conjunct) {
    List<BoundExpression> children = conjunct.children();
    if (COMPARISONS.contains(conjunct.expressionType()) && children.size() == 2) {
      return (property.equals(children.get(0)) && children.get(1) instanceof LiteralExpression)
          || (property.equals(children.get(1)) && children.get(0) instanceof LiteralExpression);
    }
    if (conjunct.expressionType() == ExpressionType.IS_NULL
        || conjunct.expressionType() == ExpressionType.IS_NOT_NULL) {
      return children.size() == 1 && property.equals(children.getFirst());
    }
    return false;
  }
}
