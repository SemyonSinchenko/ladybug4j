package io.github.semyonsinchenko.ladybug4j.parser.query;

import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedExpression;
import io.github.semyonsinchenko.ladybug4j.parser.model.MatchClauseType;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Native {@code MatchClause}: comma-separated pattern elements in source order, the clause type
 * ({@code MATCH} or {@code OPTIONAL MATCH}), and the clause's own {@code WHERE} predicate. Join
 * hints are rejected by the transformer.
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
