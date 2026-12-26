package io.github.semyonsinchenko.ladybug4j.binder.bound;

import java.util.List;
import java.util.Objects;

/**
 * Native {@code NormalizedSingleQuery}: the query parts of one single query and its result schema.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public record NormalizedSingleQuery(
    List<NormalizedQueryPart> queryParts, BoundStatementResult statementResult) {

  public NormalizedSingleQuery {
    queryParts = List.copyOf(queryParts);
    Objects.requireNonNull(statementResult, "statementResult");
  }
}
