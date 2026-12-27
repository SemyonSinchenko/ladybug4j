package io.github.semyonsinchenko.ladybug4j.parser.expression;

import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import java.util.List;
import java.util.Objects;

/**
 * Native {@code ParsedLiteralExpression}. For a negated number literal the raw name is the unsigned
 * digits while the value and span include the sign, as native builds it.
 */
public record ParsedLiteralExpression(LiteralValue value, String rawName, SourceSpan span)
    implements ParsedExpression {

  public ParsedLiteralExpression {
    Objects.requireNonNull(value, "value");
    Objects.requireNonNull(rawName, "rawName");
    Objects.requireNonNull(span, "span");
  }

  @Override
  public ExpressionType type() {
    return ExpressionType.LITERAL;
  }

  @Override
  public List<ParsedExpression> children() {
    return List.of();
  }
}
