package io.github.semyonsinchenko.ladybug4j.parser;

import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;

/**
 * Native {@code parser::Statement}: the root of one parsed statement.
 *
 * <p>This stage transforms only {@link StatementType#QUERY} statements, whose implementation is
 * {@link io.github.semyonsinchenko.ladybug4j.parser.query.RegularQuery}; every other statement type
 * fails with {@link UnsupportedSyntaxException}. Statements are immutable and safe to share between
 * threads.
 */
public interface Statement {

  StatementType statementType();

  /** The statement on the original input, excluding a terminating {@code ;}. */
  SourceSpan span();
}
