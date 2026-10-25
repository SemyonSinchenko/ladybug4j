package io.github.semyonsinchenko.ladybug4j.parser.query;

import io.github.semyonsinchenko.ladybug4j.parser.SourceSpan;
import io.github.semyonsinchenko.ladybug4j.parser.Statement;
import io.github.semyonsinchenko.ladybug4j.parser.StatementType;
import java.util.List;
import java.util.Objects;

/**
 * Native {@code RegularQuery}: one or more single queries joined by {@code UNION}; {@code
 * isUnionAll.get(i)} tells whether single query {@code i + 1} joined with {@code UNION ALL}. This
 * stage rejects {@code UNION}, so a parsed query holds exactly one single query and no flags.
 */
public record RegularQuery(
    List<SingleQuery> singleQueries, List<Boolean> isUnionAll, SourceSpan span)
    implements Statement {

  public RegularQuery {
    singleQueries = List.copyOf(singleQueries);
    isUnionAll = List.copyOf(isUnionAll);
    Objects.requireNonNull(span, "span");
    if (singleQueries.isEmpty() || isUnionAll.size() != singleQueries.size() - 1) {
      throw new IllegalArgumentException("a regular query needs one union flag per extra query");
    }
  }

  @Override
  public StatementType statementType() {
    return StatementType.QUERY;
  }
}
