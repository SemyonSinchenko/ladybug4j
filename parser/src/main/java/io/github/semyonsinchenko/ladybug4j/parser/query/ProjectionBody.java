package io.github.semyonsinchenko.ladybug4j.parser.query;

import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedExpression;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Native {@code ProjectionBody}: items and order keys in source order; {@code SKIP} and {@code
 * LIMIT} stay unevaluated expressions. {@code orderBySpan} covers {@code ORDER BY} through its last
 * key and is present exactly when there are order keys; native keeps no location for it, and the
 * binder reports the {@code WITH} ordering error there.
 */
public record ProjectionBody(
    boolean distinct,
    List<ProjectionItem> items,
    List<SortItem> orderBy,
    Optional<SourceSpan> orderBySpan,
    Optional<ParsedExpression> skip,
    Optional<ParsedExpression> limit,
    SourceSpan span) {

  public ProjectionBody {
    items = List.copyOf(items);
    orderBy = List.copyOf(orderBy);
    Objects.requireNonNull(orderBySpan, "orderBySpan");
    Objects.requireNonNull(skip, "skip");
    Objects.requireNonNull(limit, "limit");
    Objects.requireNonNull(span, "span");
    if (items.isEmpty()) {
      throw new IllegalArgumentException("a projection needs an item");
    }
    if (orderBy.isEmpty() == orderBySpan.isPresent()) {
      throw new IllegalArgumentException("an ORDER BY span exactly when there are order keys");
    }
  }
}
