package io.github.semyonsinchenko.ladybug4j.binder;

import java.util.List;
import java.util.Objects;

/**
 * Native {@code BoundRegularQuery}: the bound single queries of one {@code QUERY} statement, joined
 * by {@code UNION ALL} when {@code unionAll} holds and by {@code UNION} otherwise (change 154); the
 * flag means nothing for one single query. The statement result is the first single query's
 * columns, each nullable when it is nullable in any single query.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public record BoundRegularQuery(
    List<NormalizedSingleQuery> singleQueries,
    BoundStatementResult statementResult,
    BindingDependencies dependencies,
    ParameterSignature parameterSignature,
    boolean valueDependent,
    boolean unionAll)
    implements BoundStatement {

  public BoundRegularQuery {
    singleQueries = List.copyOf(singleQueries);
    Objects.requireNonNull(statementResult, "statementResult");
    Objects.requireNonNull(dependencies, "dependencies");
    Objects.requireNonNull(parameterSignature, "parameterSignature");
    if (singleQueries.isEmpty()) {
      throw new IllegalArgumentException("a regular query needs a single query");
    }
  }

  /** A query of one single query, or of several joined by {@code UNION}. */
  public BoundRegularQuery(
      List<NormalizedSingleQuery> singleQueries,
      BoundStatementResult statementResult,
      BindingDependencies dependencies,
      ParameterSignature parameterSignature,
      boolean valueDependent) {
    this(singleQueries, statementResult, dependencies, parameterSignature, valueDependent, false);
  }
}
