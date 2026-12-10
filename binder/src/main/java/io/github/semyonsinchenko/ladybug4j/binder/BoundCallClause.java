package io.github.semyonsinchenko.ladybug4j.binder;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.VariableExpression;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Native {@code BoundTableFunctionCall} of an in-query {@code CALL} (change 157): the upper-cased
 * function name, the output variables, the function's rows computed at binding from the catalog
 * snapshot and the constant arguments, and the clause's {@code WHERE} predicate. Each row holds one
 * bound value per output variable, in variable order.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public record BoundCallClause(
    String functionName,
    List<VariableExpression> columns,
    List<List<BoundValue>> rows,
    Optional<BoundExpression> predicate)
    implements BoundReadingClause {

  public BoundCallClause {
    Objects.requireNonNull(functionName, "functionName");
    columns = List.copyOf(columns);
    List<List<BoundValue>> copied = new java.util.ArrayList<>(rows.size());
    for (List<BoundValue> row : rows) {
      if (row.size() != columns.size()) {
        throw new IllegalArgumentException(
            "row of " + row.size() + " values for " + columns.size() + " columns");
      }
      copied.add(List.copyOf(row));
    }
    rows = List.copyOf(copied);
    Objects.requireNonNull(predicate, "predicate");
  }
}
