package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.ErrorBehavior;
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

  /** The integer types of every width, {@code SERIAL}, the 128-bit types and {@code DECIMAL}. */
  private static final Set<LogicalTypeId> EXACT_NUMERICS =
      EnumSet.of(
          LogicalTypeId.INT64,
          LogicalTypeId.INT32,
          LogicalTypeId.INT16,
          LogicalTypeId.INT8,
          LogicalTypeId.UINT64,
          LogicalTypeId.UINT32,
          LogicalTypeId.UINT16,
          LogicalTypeId.UINT8,
          LogicalTypeId.SERIAL,
          LogicalTypeId.INT128,
          LogicalTypeId.UINT128,
          LogicalTypeId.DECIMAL);

  private PredicateForms() {}

  /** An ordered comparison operator, as native {@code getRangeSelectivity} distinguishes them. */
  public enum OrderedComparison {
    GREATER_THAN,
    GREATER_THAN_EQUALS,
    LESS_THAN,
    LESS_THAN_EQUALS;

    /** The operator with its operands swapped: {@code a > b} is {@code b < a}. */
    public OrderedComparison mirrored() {
      return switch (this) {
        case GREATER_THAN -> LESS_THAN;
        case GREATER_THAN_EQUALS -> LESS_THAN_EQUALS;
        case LESS_THAN -> GREATER_THAN;
        case LESS_THAN_EQUALS -> GREATER_THAN_EQUALS;
      };
    }
  }

  /** The ordered comparison of a two-operand {@code predicate}, or {@code null}. */
  public static OrderedComparison orderedComparison(BoundExpression predicate) {
    if (predicate.children().size() != 2) {
      return null;
    }
    ExpressionType type = predicate.expressionType();
    if (type == ExpressionType.GREATER_THAN) {
      return OrderedComparison.GREATER_THAN;
    }
    if (type == ExpressionType.GREATER_THAN_EQUALS) {
      return OrderedComparison.GREATER_THAN_EQUALS;
    }
    if (type == ExpressionType.LESS_THAN) {
      return OrderedComparison.LESS_THAN;
    }
    if (type == ExpressionType.LESS_THAN_EQUALS) {
      return OrderedComparison.LESS_THAN_EQUALS;
    }
    return null;
  }

  /** A named function call (native {@code ExpressionType::FUNCTION}). */
  public static boolean isFunctionCall(BoundExpression expression) {
    return expression.expressionType() == ExpressionType.FUNCTION;
  }

  /**
   * Whether {@code operand} is a literal, or a cast of a literal to {@code property}'s type, which
   * the binder inserts unfolded (for example {@code CAST(1000, INT128)} against an {@code INT128}
   * property); the cast is evaluated when the column predicate is built.
   */
  public static boolean isConstantOfType(BoundExpression operand, PropertyExpression property) {
    if (operand instanceof LiteralExpression) {
      return true;
    }
    return operand instanceof BoundExpression.ScalarFunctionExpression function
        && isFunctionCall(function)
        && function.children().size() == 1
        && function.children().getFirst() instanceof LiteralExpression
        && function.overload().name().startsWith("CAST")
        && function.type().equals(property.type());
  }

  /** Native {@code splitOnAND}: the conjuncts of a predicate in native order. */
  public static List<BoundExpression> conjuncts(BoundExpression predicate) {
    return PropertyCollector.splitOnAnd(predicate);
  }

  /**
   * Whether evaluating {@code expression} can never raise: every function it calls is declared
   * error-free, and a {@code CASE} only over such children. Only error-free conjuncts may move
   * ahead of the conjuncts applied before them (optimizer requirement "Only error-free conjuncts
   * move").
   */
  public static boolean errorFree(BoundExpression expression) {
    return switch (expression) {
      case PropertyExpression _, LiteralExpression _, BoundExpression.ParameterExpression _ -> true;
      case BoundExpression.ScalarFunctionExpression function ->
          function.overload().errorBehavior() == ErrorBehavior.NEVER
              && allErrorFree(function.children());
      case BoundExpression.CaseExpression caseExpression -> allErrorFree(caseExpression.children());
      case BoundExpression.NodeExpression _,
          BoundExpression.RelExpression _,
          BoundExpression.PathExpression _,
          BoundExpression.AggregateFunctionExpression _,
          BoundExpression.VariableExpression _,
          BoundExpression.LambdaExpression _,
          BoundExpression.SubqueryExpression _ ->
          false;
    };
  }

  private static boolean allErrorFree(List<BoundExpression> expressions) {
    for (BoundExpression expression : expressions) {
      if (!errorFree(expression)) {
        return false;
      }
    }
    return true;
  }

  /** An {@code EQUALS} comparison of two operands. */
  public static boolean isEquality(BoundExpression predicate) {
    return predicate.expressionType() == ExpressionType.EQUALS && predicate.children().size() == 2;
  }

  /**
   * Whether the equality may key an index lookup or a hash join: an {@code EQUALS} that is no
   * comparison of mismatched exact types. Those compare operands of different types, such as an
   * {@code INT128} with a {@code UINT128} or decimals at different scales, whose equal values
   * differ in their stored integers; native compares them over {@code DOUBLE} casts, so it never
   * keys a lookup or join by them either.
   */
  public static boolean isKeyEquality(BoundExpression predicate) {
    return isEquality(predicate) && !isMixedExactComparison(predicate);
  }

  /**
   * Whether {@code comparison}'s two operands are exact numerics of different types, which only the
   * exact comparisons bind; every other numeric comparison casts both operands to one type.
   */
  private static boolean isMixedExactComparison(BoundExpression comparison) {
    LogicalType left = comparison.children().get(0).type();
    LogicalType right = comparison.children().get(1).type();
    return !left.equals(right) && isExactNumeric(left) && isExactNumeric(right);
  }

  private static boolean isExactNumeric(LogicalType type) {
    return EXACT_NUMERICS.contains(type.id());
  }

  /**
   * Whether {@code conjunct} converts to a storage column predicate on {@code property}: a
   * comparison of the property with a constant of its type ({@link #isConstantOfType}), in either
   * operand order, or a null check of it. A comparison of mismatched exact types ({@link
   * #isKeyEquality}) is none, and so is a comparison of an {@code INTERVAL} property, whose
   * persisted statistics are native placeholders.
   */
  public static boolean isColumnPredicate(PropertyExpression property, BoundExpression conjunct) {
    List<BoundExpression> children = conjunct.children();
    if (COMPARISONS.contains(conjunct.expressionType())
        && children.size() == 2
        && !isMixedExactComparison(conjunct)
        && property.type().id() != LogicalTypeId.INTERVAL) {
      return (property.equals(children.get(0)) && isConstantOfType(children.get(1), property))
          || (property.equals(children.get(1)) && isConstantOfType(children.get(0), property));
    }
    if (conjunct.expressionType() == ExpressionType.IS_NULL
        || conjunct.expressionType() == ExpressionType.IS_NOT_NULL) {
      return children.size() == 1 && property.equals(children.getFirst());
    }
    return false;
  }
}
