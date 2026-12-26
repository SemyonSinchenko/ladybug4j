package io.github.semyonsinchenko.ladybug4j.binder.bound;

import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import java.util.List;
import java.util.Objects;

/**
 * Native {@code BoundStatementResult}: output columns in projection order, each named by its alias
 * or the native rendering of its bound expression, with logical type and nullability.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public record BoundStatementResult(List<Column> columns) {

  public BoundStatementResult {
    columns = List.copyOf(columns);
  }

  /** One output column. Native does not require column names to be unique in {@code RETURN}. */
  public record Column(
      String name, LogicalType type, boolean nullable, BoundExpression expression) {

    public Column {
      Objects.requireNonNull(name, "name");
      Objects.requireNonNull(type, "type");
      Objects.requireNonNull(expression, "expression");
    }
  }
}
