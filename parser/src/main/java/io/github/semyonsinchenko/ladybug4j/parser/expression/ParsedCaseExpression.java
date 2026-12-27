package io.github.semyonsinchenko.ladybug4j.parser.expression;

import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Native {@code ParsedCaseExpression}: a simple {@code CASE x WHEN v THEN r … END} when {@link
 * #caseOperand()} is present, otherwise a searched {@code CASE WHEN c THEN r … END}. The raw name
 * is native {@code ctx.getText()}, whitespace included. {@link #children()} lists the operand, each
 * alternative's WHEN and THEN, and the ELSE, in that order, as native's children visitor collects
 * them.
 */
public record ParsedCaseExpression(
    Optional<ParsedExpression> caseOperand,
    List<Alternative> alternatives,
    Optional<ParsedExpression> elseExpression,
    String rawName,
    SourceSpan span)
    implements ParsedExpression {

  /** Native {@code ParsedCaseAlternative}: one {@code WHEN … THEN …} pair. */
  public record Alternative(ParsedExpression when, ParsedExpression then) {
    public Alternative {
      Objects.requireNonNull(when, "when");
      Objects.requireNonNull(then, "then");
    }
  }

  public ParsedCaseExpression {
    Objects.requireNonNull(caseOperand, "caseOperand");
    alternatives = List.copyOf(alternatives);
    Objects.requireNonNull(elseExpression, "elseExpression");
    Objects.requireNonNull(rawName, "rawName");
    Objects.requireNonNull(span, "span");
    if (alternatives.isEmpty()) {
      throw new IllegalArgumentException("a CASE needs an alternative");
    }
  }

  @Override
  public ExpressionType type() {
    return ExpressionType.CASE_ELSE;
  }

  @Override
  public List<ParsedExpression> children() {
    List<ParsedExpression> children = new ArrayList<>(2 * alternatives.size() + 2);
    caseOperand.ifPresent(children::add);
    for (Alternative alternative : alternatives) {
      children.add(alternative.when());
      children.add(alternative.then());
    }
    elseExpression.ifPresent(children::add);
    return List.copyOf(children);
  }
}
