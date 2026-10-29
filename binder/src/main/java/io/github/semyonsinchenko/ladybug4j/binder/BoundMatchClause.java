package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.parser.query.MatchClauseType;
import java.util.Objects;
import java.util.Optional;

/**
 * Native {@code BoundMatchClause}: the pattern collection, the {@code BOOL} predicate combining
 * self-loop rewrites, inline property maps, and {@code WHERE} in native order, and the clause type.
 * Consecutive {@code MATCH} clauses are merged into one, as the native rewriter does.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public record BoundMatchClause(
    QueryGraphCollection collection,
    Optional<BoundExpression> predicate,
    MatchClauseType matchClauseType)
    implements BoundReadingClause {

  public BoundMatchClause {
    Objects.requireNonNull(collection, "collection");
    Objects.requireNonNull(predicate, "predicate");
    Objects.requireNonNull(matchClauseType, "matchClauseType");
  }
}
