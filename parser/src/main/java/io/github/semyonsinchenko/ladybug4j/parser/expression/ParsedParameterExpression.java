package io.github.semyonsinchenko.ladybug4j.parser.expression;

import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import java.util.List;
import java.util.Objects;

/**
 * Native {@code ParsedParameterExpression}: {@code name} is the raw text after {@code $}, so a
 * backquoted name keeps its backquotes, and the raw name is the whole atom text.
 */
public record ParsedParameterExpression(String name, String rawName, SourceSpan span)
    implements ParsedExpression {

  public ParsedParameterExpression {
    Objects.requireNonNull(name, "name");
    Objects.requireNonNull(rawName, "rawName");
    Objects.requireNonNull(span, "span");
  }

  @Override
  public ExpressionType type() {
    return ExpressionType.PARAMETER;
  }

  @Override
  public List<ParsedExpression> children() {
    return List.of();
  }
}
