package io.github.semyonsinchenko.ladybug4j.parser.expression;

import io.github.semyonsinchenko.ladybug4j.parser.model.ExpressionType;
import io.github.semyonsinchenko.ladybug4j.parser.model.SourceSpan;
import java.util.List;
import java.util.Objects;

/**
 * Native {@code ParsedLambdaExpression}: the lambda argument {@code x -> body} or {@code (x, y) ->
 * body} of a list lambda function. Like native, the body is held apart from the child list, which
 * is empty, so walkers that visit children do not bind the body outside its lexical scope. The
 * variable names are as written, without backticks.
 */
public record ParsedLambdaExpression(
    List<String> variableNames, ParsedExpression body, String rawName, SourceSpan span)
    implements ParsedExpression {

  public ParsedLambdaExpression {
    variableNames = List.copyOf(variableNames);
    Objects.requireNonNull(body, "body");
    Objects.requireNonNull(rawName, "rawName");
    Objects.requireNonNull(span, "span");
    if (variableNames.isEmpty()) {
      throw new IllegalArgumentException("a lambda needs a variable");
    }
  }

  @Override
  public ExpressionType type() {
    return ExpressionType.LAMBDA;
  }

  @Override
  public List<ParsedExpression> children() {
    return List.of();
  }
}
