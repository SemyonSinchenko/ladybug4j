package io.github.semyonsinchenko.ladybug4j.parser.query;

import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;

/**
 * Native {@code ReadingClause}. {@code MATCH}, {@code UNWIND} and in-query {@code CALL} transform;
 * {@code LOAD FROM} fails as unsupported syntax.
 */
public sealed interface ReadingClause permits MatchClause, UnwindClause, CallClause {

  SourceSpan span();
}
