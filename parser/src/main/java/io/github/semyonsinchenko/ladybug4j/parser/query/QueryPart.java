package io.github.semyonsinchenko.ladybug4j.parser.query;

import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedExpression;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Native {@code QueryPart}: reading clauses closed by a {@code WITH} projection and its optional
 * {@code WHERE}. Kept for the native shape; this stage rejects {@code WITH} and never builds one.
 */
public record QueryPart(
    List<ReadingClause> readingClauses,
    ProjectionBody withProjection,
    Optional<ParsedExpression> withWhere,
    SourceSpan span) {

  public QueryPart {
    readingClauses = List.copyOf(readingClauses);
    Objects.requireNonNull(withProjection, "withProjection");
    Objects.requireNonNull(withWhere, "withWhere");
    Objects.requireNonNull(span, "span");
  }
}
