package io.github.semyonsinchenko.ladybug4j.parser.expression;

import io.github.semyonsinchenko.ladybug4j.parser.SourceSpan;
import java.util.List;
import java.util.Objects;

/**
 * Native {@code ParsedFunctionExpression}. Scalar and aggregate calls are both {@code FUNCTION} at
 * parse time. The name is as written, except native's fixed names: {@code COUNT} for any count
 * call, {@code COUNT_STAR} for {@code COUNT(*)}, and {@code CONTAINS}/{@code STARTS_WITH}/{@code
 * ENDS_WITH} for the string operators.
 */
public record ParsedFunctionExpression(
    String functionName,
    boolean distinct,
    List<ParsedExpression> children,
    String rawName,
    SourceSpan span)
    implements ParsedExpression {

  public ParsedFunctionExpression {
    Objects.requireNonNull(functionName, "functionName");
    Objects.requireNonNull(rawName, "rawName");
    Objects.requireNonNull(span, "span");
    children = List.copyOf(children);
  }

  @Override
  public ExpressionType type() {
    return ExpressionType.FUNCTION;
  }
}
