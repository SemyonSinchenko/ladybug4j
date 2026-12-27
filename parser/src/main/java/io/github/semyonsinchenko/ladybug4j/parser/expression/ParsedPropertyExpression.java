package io.github.semyonsinchenko.ladybug4j.parser.expression;

import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import java.util.List;
import java.util.Objects;

/**
 * Native {@code ParsedPropertyExpression}: property {@code propertyName} of {@code child}. The raw
 * name is the child's raw name followed by the lookup's source text.
 */
public record ParsedPropertyExpression(
    String propertyName, ParsedExpression child, String rawName, SourceSpan span)
    implements ParsedExpression {

  public ParsedPropertyExpression {
    Objects.requireNonNull(propertyName, "propertyName");
    Objects.requireNonNull(child, "child");
    Objects.requireNonNull(rawName, "rawName");
    Objects.requireNonNull(span, "span");
  }

  @Override
  public ExpressionType type() {
    return ExpressionType.PROPERTY;
  }

  @Override
  public List<ParsedExpression> children() {
    return List.of(child);
  }
}
