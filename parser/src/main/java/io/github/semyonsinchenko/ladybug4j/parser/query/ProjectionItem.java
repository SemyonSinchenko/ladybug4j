package io.github.semyonsinchenko.ladybug4j.parser.query;

import io.github.semyonsinchenko.ladybug4j.parser.SourceSpan;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedExpression;
import java.util.Objects;
import java.util.Optional;

/**
 * One projected expression and its explicit {@code AS} alias. Native stores the alias on the
 * expression; it lives here so parsed expressions stay immutable.
 */
public record ProjectionItem(ParsedExpression expression, Optional<String> alias, SourceSpan span) {

  public ProjectionItem {
    Objects.requireNonNull(expression, "expression");
    Objects.requireNonNull(alias, "alias");
    Objects.requireNonNull(span, "span");
  }
}
