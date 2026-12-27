package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.bound.UnboundLambdaBody;
import io.github.semyonsinchenko.ladybug4j.parser.expression.ParsedLambdaExpression;

/** The binder's own unbound lambda body: the parser node it binds later. */
record ParsedLambdaBody(ParsedLambdaExpression parsed) implements UnboundLambdaBody {

  /** The parser node of {@code body}, which only the binder creates. */
  static ParsedLambdaExpression of(UnboundLambdaBody body) {
    if (!(body instanceof ParsedLambdaBody parsedBody)) {
      throw new IllegalArgumentException("not a lambda body of this binder: " + body);
    }
    return parsedBody.parsed();
  }
}
