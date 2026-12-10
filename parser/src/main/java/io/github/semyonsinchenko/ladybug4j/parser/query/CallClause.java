package io.github.semyonsinchenko.ladybug4j.parser.query;

import io.github.semyonsinchenko.ladybug4j.parser.SourceSpan;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedExpression;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Native {@code InQueryCallClause}: {@code CALL function(arguments) [WHERE predicate] [YIELD
 * items]} (change 157). The grammar puts {@code WHERE} before {@code YIELD}.
 *
 * <p>Lifetime: immutable parse tree ({@code IMMUTABLE_PLAN}).
 */
public record CallClause(
    ParsedExpression function,
    Optional<ParsedExpression> where,
    List<YieldItem> yieldItems,
    SourceSpan span)
    implements ReadingClause {

  /** One {@code YIELD} item: {@code column} or {@code column AS alias}. */
  public record YieldItem(String column, Optional<String> alias) {

    public YieldItem {
      Objects.requireNonNull(column, "column");
      Objects.requireNonNull(alias, "alias");
    }
  }

  public CallClause {
    Objects.requireNonNull(function, "function");
    Objects.requireNonNull(where, "where");
    yieldItems = List.copyOf(yieldItems);
    Objects.requireNonNull(span, "span");
  }
}
