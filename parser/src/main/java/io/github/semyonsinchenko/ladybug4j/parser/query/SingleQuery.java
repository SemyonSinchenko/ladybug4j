package io.github.semyonsinchenko.ladybug4j.parser.query;

import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import java.util.List;
import java.util.Objects;

/**
 * Native {@code SingleQuery}: leading {@code WITH}-terminated query parts, then the reading clauses
 * and the return clause of the final part. This stage rejects {@code WITH} and updating clauses, so
 * {@code queryParts} is empty and the return clause is always present.
 */
public record SingleQuery(
    List<QueryPart> queryParts,
    List<ReadingClause> readingClauses,
    ReturnClause returnClause,
    SourceSpan span) {

  public SingleQuery {
    queryParts = List.copyOf(queryParts);
    readingClauses = List.copyOf(readingClauses);
    Objects.requireNonNull(returnClause, "returnClause");
    Objects.requireNonNull(span, "span");
  }
}
