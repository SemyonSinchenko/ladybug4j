package io.github.semyonsinchenko.ladybug4j.parser.query;

import io.github.semyonsinchenko.ladybug4j.parser.SourceSpan;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedExpression;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Native {@code ProjectionBody}: items and order keys in source order; {@code SKIP} and {@code
 * LIMIT} stay unevaluated expressions.
 */
public record ProjectionBody(
    boolean distinct,
    List<ProjectionItem> items,
    List<SortItem> orderBy,
    Optional<ParsedExpression> skip,
    Optional<ParsedExpression> limit,
    SourceSpan span) {

  public ProjectionBody {
    items = List.copyOf(items);
    orderBy = List.copyOf(orderBy);
    Objects.requireNonNull(skip, "skip");
    Objects.requireNonNull(limit, "limit");
    Objects.requireNonNull(span, "span");
    if (items.isEmpty()) {
      throw new IllegalArgumentException("a projection needs an item");
    }
  }
}
