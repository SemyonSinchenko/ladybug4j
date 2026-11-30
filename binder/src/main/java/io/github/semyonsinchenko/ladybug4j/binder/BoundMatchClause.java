package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.parser.query.MatchClauseType;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Native {@code BoundMatchClause}: the pattern collection, the {@code BOOL} predicate combining
 * self-loop rewrites, inline property maps, and {@code WHERE} in native order, and the clause type.
 * Consecutive {@code MATCH} clauses are merged into one when every reading clause of the part is a
 * plain {@code MATCH}, as the native rewriter does; a part with an {@code OPTIONAL MATCH} keeps
 * every clause.
 *
 * <p>{@code timeRespecting} holds the time-respecting conditions the planner recognized over the
 * paths of the clause's recursive relationships, at most one per relationship (change 150); the
 * binder leaves it empty.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public record BoundMatchClause(
    QueryGraphCollection collection,
    Optional<BoundExpression> predicate,
    MatchClauseType matchClauseType,
    List<TimeRespectingCondition> timeRespecting)
    implements BoundReadingClause {

  public BoundMatchClause {
    Objects.requireNonNull(collection, "collection");
    Objects.requireNonNull(predicate, "predicate");
    Objects.requireNonNull(matchClauseType, "matchClauseType");
    timeRespecting = List.copyOf(timeRespecting);
  }

  /** A bound clause without recognized conditions. */
  public BoundMatchClause(
      QueryGraphCollection collection,
      Optional<BoundExpression> predicate,
      MatchClauseType matchClauseType) {
    this(collection, predicate, matchClauseType, List.of());
  }
}
