package io.github.semyonsinchenko.ladybug4j.parser.query;

import io.github.semyonsinchenko.ladybug4j.parser.Statement;
import io.github.semyonsinchenko.ladybug4j.parser.StatementType;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedParameterExpression;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Native {@code RegularQuery}: one or more single queries joined by {@code UNION}; {@code
 * isUnionAll.get(i)} tells whether single query {@code i + 1} joined with {@code UNION ALL}. This
 * stage rejects {@code UNION}, so a parsed query holds exactly one single query and no flags.
 *
 * <p>{@code parameters} holds the first occurrence of every parameter name of the statement,
 * including names inside subqueries, in source order. The binder checks them for missing values
 * before binding anything.
 */
public record RegularQuery(
    List<SingleQuery> singleQueries,
    List<Boolean> isUnionAll,
    List<ParsedParameterExpression> parameters,
    SourceSpan span)
    implements Statement {

  public RegularQuery {
    singleQueries = List.copyOf(singleQueries);
    isUnionAll = List.copyOf(isUnionAll);
    parameters = List.copyOf(parameters);
    Objects.requireNonNull(span, "span");
    if (singleQueries.isEmpty() || isUnionAll.size() != singleQueries.size() - 1) {
      throw new IllegalArgumentException("a regular query needs one union flag per extra query");
    }
  }

  /** The parameter names in source order of first occurrence, each once. */
  public List<String> parameterNames() {
    List<String> names = new ArrayList<>(parameters.size());
    for (ParsedParameterExpression parameter : parameters) {
      names.add(parameter.name());
    }
    return List.copyOf(names);
  }

  @Override
  public StatementType statementType() {
    return StatementType.QUERY;
  }
}
