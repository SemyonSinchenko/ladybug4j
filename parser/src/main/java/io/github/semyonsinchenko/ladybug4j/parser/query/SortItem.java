package io.github.semyonsinchenko.ladybug4j.parser.query;

import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedExpression;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import java.util.Objects;

/** One {@code ORDER BY} key; ascending unless written {@code DESC} or {@code DESCENDING}. */
public record SortItem(ParsedExpression expression, boolean ascending, SourceSpan span) {

  public SortItem {
    Objects.requireNonNull(expression, "expression");
    Objects.requireNonNull(span, "span");
  }
}
