package io.github.semyonsinchenko.ladybug4j.parser.query;

import io.github.semyonsinchenko.ladybug4j.parser.SourceSpan;

/**
 * Native {@code ReadingClause}. {@code MATCH}, {@code UNWIND} (change 153) and in-query {@code
 * CALL} (change 157) transform; {@code LOAD FROM} fails as unsupported syntax.
 */
public sealed interface ReadingClause permits MatchClause, UnwindClause, CallClause {

  SourceSpan span();
}
