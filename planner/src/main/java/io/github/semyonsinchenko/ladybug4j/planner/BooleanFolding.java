package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;

/**
 * Three-valued constant folding of {@code NOT}, {@code AND}, and {@code OR} over literal Boolean
 * and null operands, as an optimizer's boolean folding and plan validation both need it. Only a
 * predicate whose value is decided by its literals folds; anything else is {@link Value#UNKNOWN}.
 * Native {@code BoolFoldingOptimizer} treats null as false inside {@code AND} and {@code NOT}; this
 * folding keeps SQL three-valued logic, which only differs under a negation.
 */
public final class BooleanFolding {

  /** The folded value of a predicate. */
  public enum Value {
    TRUE,
    FALSE,
    NULL,
    UNKNOWN
  }

  private BooleanFolding() {}

  /** The value {@code predicate} has for every row, or {@link Value#UNKNOWN}. */
  public static Value fold(BoundExpression predicate) {
    if (predicate instanceof LiteralExpression literal) {
      return switch (literal.value()) {
        case BoundValue.BooleanValue bool -> bool.value() ? Value.TRUE : Value.FALSE;
        case BoundValue.NullValue ignored -> Value.NULL;
        case BoundValue.IntegerValue _,
            BoundValue.Int128Value _,
            BoundValue.Uint128Value _,
            BoundValue.DecimalValue _,
            BoundValue.DoubleValue _,
            BoundValue.FloatValue _,
            BoundValue.DateValue _,
            BoundValue.TimestampValue _,
            BoundValue.IntervalValue _,
            BoundValue.StringValue _,
            BoundValue.BlobValue _,
            BoundValue.UuidValue _,
            BoundValue.StringListValue _,
            BoundValue.ListValue _ ->
            Value.UNKNOWN;
      };
    }
    return switch (predicate.expressionType()) {
      case NOT -> {
        if (predicate.children().size() != 1) {
          yield Value.UNKNOWN;
        }
        yield switch (fold(predicate.children().getFirst())) {
          case TRUE -> Value.FALSE;
          case FALSE -> Value.TRUE;
          case NULL -> Value.NULL;
          case UNKNOWN -> Value.UNKNOWN;
        };
      }
      case AND -> combine(predicate, Value.FALSE, Value.TRUE);
      case OR -> combine(predicate, Value.TRUE, Value.FALSE);
      case XOR,
          EQUALS,
          NOT_EQUALS,
          GREATER_THAN,
          GREATER_THAN_EQUALS,
          LESS_THAN,
          LESS_THAN_EQUALS,
          IS_NULL,
          IS_NOT_NULL,
          PROPERTY,
          LITERAL,
          STAR,
          VARIABLE,
          PATH,
          PATTERN,
          PARAMETER,
          FUNCTION,
          AGGREGATE_FUNCTION,
          SUBQUERY,
          CASE_ELSE,
          GRAPH,
          LAMBDA,
          INVALID ->
          Value.UNKNOWN;
    };
  }

  /**
   * {@code AND} ({@code dominant = FALSE}) or {@code OR} ({@code dominant = TRUE}): a dominant
   * child decides, neutral children drop out, and otherwise any null makes the result null once
   * every child is literal.
   */
  private static Value combine(BoundExpression predicate, Value dominant, Value neutral) {
    if (predicate.children().isEmpty()) {
      return Value.UNKNOWN;
    }
    boolean unknown = false;
    boolean sawNull = false;
    for (BoundExpression child : predicate.children()) {
      Value value = fold(child);
      if (value == dominant) {
        return dominant;
      }
      unknown |= value == Value.UNKNOWN;
      sawNull |= value == Value.NULL;
    }
    if (unknown) {
      return Value.UNKNOWN;
    }
    return sawNull ? Value.NULL : neutral;
  }
}
