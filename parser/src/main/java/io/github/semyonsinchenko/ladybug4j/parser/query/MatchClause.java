package io.github.semyonsinchenko.ladybug4j.parser.query;

import io.github.semyonsinchenko.ladybug4j.parser.SourceSpan;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedExpression;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Native {@code MatchClause}: comma-separated pattern elements in source order and an optional
 * {@code WHERE} predicate. This stage rejects {@code OPTIONAL MATCH} and join hints, so the type is
 * always {@link MatchClauseType#MATCH}.
 */
public record MatchClause(
    List<PatternElement> patternElements,
    MatchClauseType matchClauseType,
    Optional<ParsedExpression> where,
    SourceSpan span)
    implements ReadingClause {

  public MatchClause {
    patternElements = List.copyOf(patternElements);
    Objects.requireNonNull(matchClauseType, "matchClauseType");
    Objects.requireNonNull(where, "where");
    Objects.requireNonNull(span, "span");
    if (patternElements.isEmpty()) {
      throw new IllegalArgumentException("a match clause needs a pattern element");
    }
  }
}
