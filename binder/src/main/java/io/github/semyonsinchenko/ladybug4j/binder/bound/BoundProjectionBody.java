package io.github.semyonsinchenko.ladybug4j.binder.bound;

import java.util.List;
import java.util.Objects;
import java.util.OptionalLong;

/**
 * Native {@code BoundProjectionBody}: projected expressions (with their aliases set), grouping keys
 * extended by node and relationship internal IDs, aggregates, order keys with their directions, and
 * the evaluated {@code SKIP}/{@code LIMIT} row counts. Grouping keys and aggregates are empty when
 * the projection does not aggregate.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public record BoundProjectionBody(
    boolean distinct,
    List<BoundExpression> projectionExpressions,
    List<BoundExpression> groupByExpressions,
    List<BoundExpression> aggregateExpressions,
    List<BoundExpression> orderByExpressions,
    List<Boolean> ascending,
    OptionalLong skip,
    OptionalLong limit) {

  public BoundProjectionBody {
    projectionExpressions = List.copyOf(projectionExpressions);
    groupByExpressions = List.copyOf(groupByExpressions);
    aggregateExpressions = List.copyOf(aggregateExpressions);
    orderByExpressions = List.copyOf(orderByExpressions);
    ascending = List.copyOf(ascending);
    Objects.requireNonNull(skip, "skip");
    Objects.requireNonNull(limit, "limit");
    if (ascending.size() != orderByExpressions.size()) {
      throw new IllegalArgumentException("one direction per order key");
    }
  }

  /** Whether the projection aggregates. */
  public boolean hasAggregates() {
    return !aggregateExpressions.isEmpty();
  }
}
