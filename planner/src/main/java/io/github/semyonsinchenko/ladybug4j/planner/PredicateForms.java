package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.function.model.ErrorBehavior;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ExpressionType;
import java.util.EnumSet;
import java.util.List;
import java.util.Map;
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

  /** The byte widths of the signed integer types. */
  private static final Map<LogicalTypeId, Integer> SIGNED_WIDTHS =
      Map.of(
          LogicalTypeId.INT8, 1,
          LogicalTypeId.INT16, 2,
          LogicalTypeId.INT32, 4,
          LogicalTypeId.INT64, 8,
          LogicalTypeId.INT128, 16);

  /** The byte widths of the unsigned integer types. */
  private static final Map<LogicalTypeId, Integer> UNSIGNED_WIDTHS =
      Map.of(
          LogicalTypeId.UINT8, 1,
          LogicalTypeId.UINT16, 2,
          LogicalTypeId.UINT32, 4,
          LogicalTypeId.UINT64, 8);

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
    return isConstantOfType(operand, property.type());
  }

  /** Whether {@code operand} is a literal, or a cast of a literal to {@code type}. */
  public static boolean isConstantOfType(BoundExpression operand, LogicalType type) {
    if (operand instanceof LiteralExpression) {
      return true;
    }
    return operand instanceof BoundExpression.ScalarFunctionExpression function
        && isFunctionCall(function)
        && function.children().size() == 1
        && function.children().getFirst() instanceof LiteralExpression
        && function.overload().name().startsWith("CAST")
        && function.type().equals(type);
  }

  /**
   * Whether {@code operand} is {@code property} under a cast to a different type that keeps the
   * order of every value and never fails ({@link #widens}), such as the binder's {@code
   * CAST(n.risk, INT64)} for an {@code INT32} property compared with an integer literal. A
   * comparison of the cast with a constant is equivalent to one of the property with the constant
   * cast back to the property's type, which the physical mapper derives.
   */
  public static boolean isWideningCastOf(BoundExpression operand, PropertyExpression property) {
    return operand instanceof BoundExpression.ScalarFunctionExpression function
        && isFunctionCall(function)
        && function.children().size() == 1
        && property.equals(function.children().getFirst())
        && function.overload().name().startsWith("CAST")
        && widens(property.type(), function.type());
  }

  /**
   * Whether a cast from {@code from} to {@code to} is a strict widening that keeps order and never
   * fails, over a property type whose statistics a zone map reads exactly: a signed integer of at
   * most 64 bits to a wider signed integer; an unsigned integer of at most 32 bits to a wider
   * unsigned integer or to a wider signed one; a {@code DECIMAL} to a {@code DECIMAL} with no fewer
   * fraction and no fewer integer digits. {@code UINT64} is no source: its statistics above {@code
   * 2^63} do not order as the signed words zone maps compare.
   */
  public static boolean widens(LogicalType from, LogicalType to) {
    if (from.equals(to)) {
      return false;
    }
    if (from.extraTypeInfo() instanceof LogicalType.DecimalTypeInfo source
        && to.extraTypeInfo() instanceof LogicalType.DecimalTypeInfo target) {
      return target.scale() >= source.scale()
          && target.precision() - target.scale() >= source.precision() - source.scale();
    }
    int fromSigned = signedWidth(from.id());
    int fromUnsigned = unsignedWidth(from.id());
    int toSigned = signedWidth(to.id());
    int toUnsigned = unsignedWidth(to.id());
    if (fromSigned > 0 && fromSigned <= 8) {
      return toSigned > fromSigned;
    }
    if (fromUnsigned > 0 && fromUnsigned <= 4) {
      return toUnsigned > fromUnsigned || toSigned > fromUnsigned;
    }
    return false;
  }

  /** The byte width of a signed integer type, 0 for any other. */
  private static int signedWidth(LogicalTypeId id) {
    return SIGNED_WIDTHS.getOrDefault(id, 0);
  }

  /** The byte width of an unsigned integer type, 0 for any other. */
  private static int unsignedWidth(LogicalTypeId id) {
    return UNSIGNED_WIDTHS.getOrDefault(id, 0);
  }

  /** Whether {@code column} is the property or its widening cast and {@code constant} fits it. */
  private static boolean columnAndConstant(
      PropertyExpression property, BoundExpression column, BoundExpression constant) {
    if (property.equals(column)) {
      return isConstantOfType(constant, property);
    }
    return isWideningCastOf(column, property) && isConstantOfType(constant, column.type());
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
  /** Whether {@code predicate} is {@code x IS NOT NULL}. */
  public static boolean isNotNullTest(BoundExpression predicate) {
    return predicate.expressionType() == ExpressionType.IS_NOT_NULL;
  }

  /** Whether {@code predicate} is a two-operand {@code <>}. */
  public static boolean isInequality(BoundExpression predicate) {
    return predicate.expressionType() == ExpressionType.NOT_EQUALS
        && predicate.children().size() == 2;
  }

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
   * comparison of the property with a constant of its type ({@link #isConstantOfType}), or of the
   * property under a widening cast ({@link #isWideningCastOf}) with a constant of the cast's type,
   * in either operand order, or a null check of it. A comparison of mismatched exact types ({@link
   * #isKeyEquality}) is none, and so is a comparison of an {@code INTERVAL} property, whose
   * persisted statistics are native placeholders.
   */
  public static boolean isColumnPredicate(PropertyExpression property, BoundExpression conjunct) {
    List<BoundExpression> children = conjunct.children();
    if (COMPARISONS.contains(conjunct.expressionType())
        && children.size() == 2
        && !isMixedExactComparison(conjunct)
        && property.type().id() != LogicalTypeId.INTERVAL) {
      return columnAndConstant(property, children.get(0), children.get(1))
          || columnAndConstant(property, children.get(1), children.get(0));
    }
    if (conjunct.expressionType() == ExpressionType.IS_NULL
        || conjunct.expressionType() == ExpressionType.IS_NOT_NULL) {
      return children.size() == 1 && property.equals(children.getFirst());
    }
    return false;
  }
}
