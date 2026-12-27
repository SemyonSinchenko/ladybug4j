package io.github.semyonsinchenko.ladybug4j.parser.expression;

import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import java.util.List;
import java.util.Objects;

/**
 * Native {@code ParsedVariableExpression}: {@code variableName} is unescaped, while the raw name
 * keeps the source text (including backticks).
 */
public record ParsedVariableExpression(String variableName, String rawName, SourceSpan span)
    implements ParsedExpression {

  public ParsedVariableExpression {
    Objects.requireNonNull(variableName, "variableName");
    Objects.requireNonNull(rawName, "rawName");
    Objects.requireNonNull(span, "span");
  }

  @Override
  public ExpressionType type() {
    return ExpressionType.VARIABLE;
  }

  @Override
  public List<ParsedExpression> children() {
    return List.of();
  }
}
