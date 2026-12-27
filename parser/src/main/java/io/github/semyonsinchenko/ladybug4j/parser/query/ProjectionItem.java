package io.github.semyonsinchenko.ladybug4j.parser.query;

import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedExpression;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import java.util.Objects;
import java.util.Optional;

/**
 * One projected expression and its explicit {@code AS} alias, or the star {@code *} of {@code
 * RETURN *} and {@code WITH *}. Native stores the alias on the expression; it lives here so parsed
 * expressions stay immutable.
 *
 * <p>A star item has no expression and no alias, and its span is the span of {@code *}. Native
 * records it as an {@code ExpressionType::STAR} expression; here it is a separate item kind,
 * because the binder expands it against the scope instead of binding it.
 */
public record ProjectionItem(
    Kind kind, Optional<ParsedExpression> expression, Optional<String> alias, SourceSpan span) {

  /** Whether the item projects one expression or expands the whole scope. */
  public enum Kind {
    EXPRESSION,
    STAR
  }

  public ProjectionItem {
    Objects.requireNonNull(kind, "kind");
    Objects.requireNonNull(expression, "expression");
    Objects.requireNonNull(alias, "alias");
    Objects.requireNonNull(span, "span");
    switch (kind) {
      case EXPRESSION -> {
        if (expression.isEmpty()) {
          throw new IllegalArgumentException("an expression item needs its expression");
        }
      }
      case STAR -> {
        if (expression.isPresent() || alias.isPresent()) {
          throw new IllegalArgumentException("a star item has no expression and no alias");
        }
      }
    }
  }

  public ProjectionItem(ParsedExpression expression, Optional<String> alias, SourceSpan span) {
    this(Kind.EXPRESSION, Optional.of(expression), alias, span);
  }

  public static ProjectionItem star(SourceSpan span) {
    return new ProjectionItem(Kind.STAR, Optional.empty(), Optional.empty(), span);
  }

  /** The projected expression of an {@link Kind#EXPRESSION} item. */
  public ParsedExpression requireExpression() {
    return expression.orElseThrow(() -> new IllegalStateException("a star item has no expression"));
  }
}
