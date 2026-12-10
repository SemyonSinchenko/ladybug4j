package io.github.semyonsinchenko.ladybug4j.parser.query;

import io.github.semyonsinchenko.ladybug4j.parser.SourceSpan;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedExpression;
import java.util.Objects;

/**
 * Native {@code UnwindClause}: {@code UNWIND expression AS alias} (change 153).
 *
 * <p>Lifetime: immutable parse tree ({@code IMMUTABLE_PLAN}).
 */
public record UnwindClause(ParsedExpression expression, String alias, SourceSpan span)
    implements ReadingClause {

  public UnwindClause {
    Objects.requireNonNull(expression, "expression");
    Objects.requireNonNull(alias, "alias");
    Objects.requireNonNull(span, "span");
  }
}
