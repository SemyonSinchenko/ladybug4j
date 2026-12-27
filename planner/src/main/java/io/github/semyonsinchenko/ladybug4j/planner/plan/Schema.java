package io.github.semyonsinchenko.ladybug4j.planner.plan;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.SortedSet;
import java.util.TreeSet;

/**
 * Native {@code planner::Schema}: the factorization groups an operator outputs and the expressions
 * in scope, each with the position of the group holding it. Groups keep every expression ever
 * written to them; the scope is what a consumer may read. As in native, a projection narrows the
 * scope without deleting groups, and group positions are looked up through the scope only.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}).
 */
public record Schema(List<FactorizationGroup> groups, List<ScopeEntry> scope) {

  /** One in-scope expression and the position of its group. */
  public record ScopeEntry(BoundExpression expression, int groupPos) {

    public ScopeEntry {
      Objects.requireNonNull(expression, "expression");
    }
  }

  public Schema {
    groups = List.copyOf(groups);
    scope = List.copyOf(scope);
    for (ScopeEntry entry : scope) {
      if (entry.groupPos() < 0 || entry.groupPos() >= groups.size()) {
        throw new IllegalArgumentException("scope entry outside the groups: " + entry);
      }
    }
  }

  /** Whether {@code expression} is in scope, compared by unique name. */
  public boolean inScope(BoundExpression expression) {
    return groupPos(expression) >= 0;
  }

  /** The group position of an in-scope expression, or {@code -1} when it is not in scope. */
  public int groupPos(BoundExpression expression) {
    return groupPos(expression.uniqueName());
  }

  /** The group position of the in-scope expression named {@code uniqueName}, or {@code -1}. */
  public int groupPos(String uniqueName) {
    for (ScopeEntry entry : scope) {
      if (entry.expression().uniqueName().equals(uniqueName)) {
        return entry.groupPos();
      }
    }
    return -1;
  }

  /** The group at {@code pos}. */
  public FactorizationGroup group(int pos) {
    return groups.get(pos);
  }

  /** The in-scope expressions in scope order. */
  public List<BoundExpression> expressionsInScope() {
    List<BoundExpression> result = new ArrayList<>(scope.size());
    for (ScopeEntry entry : scope) {
      result.add(entry.expression());
    }
    return result;
  }

  /** The in-scope expressions of group {@code pos} in scope order. */
  public List<BoundExpression> expressionsInScope(int pos) {
    List<BoundExpression> result = new ArrayList<>();
    for (ScopeEntry entry : scope) {
      if (entry.groupPos() == pos) {
        result.add(entry.expression());
      }
    }
    return result;
  }

  /**
   * Native {@code Schema::evaluable}: {@code expression} is a literal, in scope, or composed only
   * of evaluable children.
   */
  public boolean evaluable(BoundExpression expression) {
    return evaluable(expression, List.of());
  }

  /**
   * {@code lambdaVariables} are the unique names bound by the enclosing list lambdas. Any other
   * variable is evaluable only in scope: an UNWIND or WITH alias that a later operator produces is
   * not evaluable below it.
   */
  private boolean evaluable(BoundExpression expression, List<String> lambdaVariables) {
    if (expression instanceof BoundExpression.LiteralExpression || inScope(expression)) {
      return true;
    }
    if (expression instanceof BoundExpression.VariableExpression variable) {
      return lambdaVariables.contains(variable.uniqueName());
    }
    // A function without arguments, such as the empty list constructor, reads nothing.
    if (expression instanceof BoundExpression.ScalarFunctionExpression
        && expression.children().isEmpty()) {
      return true;
    }
    // A node or relationship value is assembled from its fields: the internal ID
    // and every property, and for a relationship the stored endpoints' internal IDs.
    if (expression instanceof BoundExpression.NodeExpression node) {
      return inScope(node.internalId()) && allInScope(node.properties());
    }
    if (expression instanceof BoundExpression.RelExpression rel && !rel.isRecursive()) {
      return inScope(rel.internalId())
          && allInScope(rel.properties())
          && (!rel.undirected() || inScope(rel.direction()))
          && groupPos(rel.srcNodeName() + "." + BoundExpression.PropertyExpression.INTERNAL_ID) >= 0
          && groupPos(rel.dstNodeName() + "." + BoundExpression.PropertyExpression.INTERNAL_ID)
              >= 0;
    }
    if (expression instanceof BoundExpression.LambdaExpression lambda
        && !lambda.variables().isEmpty()) {
      List<String> inner = new ArrayList<>(lambdaVariables);
      for (BoundExpression.VariableExpression variable : lambda.variables()) {
        inner.add(variable.uniqueName());
      }
      lambdaVariables = inner;
    }
    if (expression.children().isEmpty()) {
      return false;
    }
    for (BoundExpression child : expression.children()) {
      if (!evaluable(child, lambdaVariables)) {
        return false;
      }
    }
    return true;
  }

  private boolean allInScope(List<? extends BoundExpression> expressions) {
    for (BoundExpression expression : expressions) {
      if (!inScope(expression)) {
        return false;
      }
    }
    return true;
  }

  /** Native {@code getGroupsPosInScope}, ascending. */
  public SortedSet<Integer> groupsInScope() {
    SortedSet<Integer> result = new TreeSet<>();
    for (ScopeEntry entry : scope) {
      result.add(entry.groupPos());
    }
    return result;
  }
}
