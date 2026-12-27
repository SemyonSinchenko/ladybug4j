package io.github.semyonsinchenko.ladybug4j.parser.expression;

import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import io.github.semyonsinchenko.ladybug4j.parser.model.SubqueryType;
import io.github.semyonsinchenko.ladybug4j.parser.query.PatternElement;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Native {@code ParsedSubqueryExpression}: {@code EXISTS { MATCH … }}, {@code COUNT { MATCH … }},
 * or a pattern expression, which native turns into an {@code EXISTS} subquery without a WHERE. Like
 * native, the pattern elements and the WHERE are held apart from the child list, which is empty, so
 * walkers that visit children do not bind the WHERE outside the subquery's scope. The raw name is
 * native {@code ctx.getText()} of the subquery or pattern. Join hints are rejected by the
 * transformer.
 */
public record ParsedSubqueryExpression(
    SubqueryType subqueryType,
    List<PatternElement> patternElements,
    Optional<ParsedExpression> where,
    String rawName,
    SourceSpan span)
    implements ParsedExpression {

  public ParsedSubqueryExpression {
    Objects.requireNonNull(subqueryType, "subqueryType");
    patternElements = List.copyOf(patternElements);
    Objects.requireNonNull(where, "where");
    Objects.requireNonNull(rawName, "rawName");
    Objects.requireNonNull(span, "span");
    if (patternElements.isEmpty()) {
      throw new IllegalArgumentException("a subquery needs a pattern element");
    }
  }

  @Override
  public ExpressionType type() {
    return ExpressionType.SUBQUERY;
  }

  @Override
  public List<ParsedExpression> children() {
    return List.of();
  }
}
