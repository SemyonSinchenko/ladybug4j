package io.github.semyonsinchenko.ladybug4j.binder;

import java.util.List;
import java.util.Objects;

/**
 * Native {@code BoundRegularQuery}: the bound single queries of one {@code QUERY} statement. The
 * supported subset has exactly one single query (no {@code UNION}).
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public record BoundRegularQuery(
    List<NormalizedSingleQuery> singleQueries,
    BoundStatementResult statementResult,
    BindingDependencies dependencies,
    ParameterSignature parameterSignature,
    boolean valueDependent)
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
}
