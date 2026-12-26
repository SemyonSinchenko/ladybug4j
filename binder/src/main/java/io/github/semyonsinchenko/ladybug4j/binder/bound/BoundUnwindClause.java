package io.github.semyonsinchenko.ladybug4j.binder.bound;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.VariableExpression;
import java.util.Objects;

/**
 * Native {@code BoundUnwindClause}: the bound list expression and the variable each of its elements
 * binds, typed by the list's element type.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public record BoundUnwindClause(BoundExpression inExpression, VariableExpression outExpression)
    implements BoundReadingClause {

  public BoundUnwindClause {
    Objects.requireNonNull(inExpression, "inExpression");
    Objects.requireNonNull(outExpression, "outExpression");
  }
}
