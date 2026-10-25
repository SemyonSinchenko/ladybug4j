package io.github.semyonsinchenko.ladybug4j.parser.query;

import io.github.semyonsinchenko.ladybug4j.parser.SourceSpan;

/**
 * Native {@code ReadingClause}. {@code MATCH} is the only reading clause this stage transforms;
 * {@code UNWIND}, in-query {@code CALL}, and {@code LOAD FROM} fail as unsupported syntax.
 */
public sealed interface ReadingClause permits MatchClause {

  SourceSpan span();
}
