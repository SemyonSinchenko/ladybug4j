package io.github.semyonsinchenko.ladybug4j.binder.bound;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.VariableExpression;
import java.util.List;
import java.util.Objects;
import java.util.Optional;

/**
 * Native {@code BoundUnwindClause}: the bound list expression and the variable each of its elements
 * binds, typed by the list's element type. An unwound {@code collect(n) AS name} list binds its
 * alias to {@code node} instead, a query node over the collected node's tables (native's
 * replacement node, whose internal ID is native's {@code idExpr}); {@code fields} then reads each
 * field of an element, in the element type's field order, from which the unwind computes the node's
 * internal ID and the properties the query reads.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public record BoundUnwindClause(
    BoundExpression inExpression,
    VariableExpression outExpression,
    Optional<NodeExpression> node,
    List<BoundExpression> fields)
    implements BoundReadingClause {

  public BoundUnwindClause {
    Objects.requireNonNull(inExpression, "inExpression");
    Objects.requireNonNull(outExpression, "outExpression");
    Objects.requireNonNull(node, "node");
    fields = List.copyOf(fields);
    if (node.isPresent() == fields.isEmpty()) {
      throw new IllegalArgumentException("an unwound node needs its element fields");
    }
  }

  public BoundUnwindClause(BoundExpression inExpression, VariableExpression outExpression) {
    this(inExpression, outExpression, Optional.empty(), List.of());
  }
}
