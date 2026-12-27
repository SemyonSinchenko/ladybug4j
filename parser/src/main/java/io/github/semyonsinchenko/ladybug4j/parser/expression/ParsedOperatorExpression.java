package io.github.semyonsinchenko.ladybug4j.parser.expression;

import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import java.util.EnumSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;

/**
 * A native base {@code ParsedExpression} of an operator type: the boolean connectives, the six
 * comparisons, and the null tests. Binary connectives are left-deep, as native builds them.
 */
public record ParsedOperatorExpression(
    ExpressionType type, List<ParsedExpression> children, String rawName, SourceSpan span)
    implements ParsedExpression {

  private static final Set<ExpressionType> BINARY =
      EnumSet.of(
          ExpressionType.OR,
          ExpressionType.XOR,
          ExpressionType.AND,
          ExpressionType.EQUALS,
          ExpressionType.NOT_EQUALS,
          ExpressionType.GREATER_THAN,
          ExpressionType.GREATER_THAN_EQUALS,
          ExpressionType.LESS_THAN,
          ExpressionType.LESS_THAN_EQUALS);
  private static final Set<ExpressionType> UNARY =
      EnumSet.of(ExpressionType.NOT, ExpressionType.IS_NULL, ExpressionType.IS_NOT_NULL);

  public ParsedOperatorExpression {
    Objects.requireNonNull(type, "type");
    Objects.requireNonNull(rawName, "rawName");
    Objects.requireNonNull(span, "span");
    children = List.copyOf(children);
    int arity = BINARY.contains(type) ? 2 : UNARY.contains(type) ? 1 : -1;
    if (arity < 0) {
      throw new IllegalArgumentException("not an operator expression type: " + type);
    }
    if (children.size() != arity) {
      throw new IllegalArgumentException(type + " takes " + arity + " children");
    }
  }
}
