package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.planner.plan.FactorizationGroup;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PlannerInvariantException;
import io.github.semyonsinchenko.ladybug4j.planner.plan.Schema;
import java.util.ArrayList;
import java.util.List;

/**
 * Mutable working copy of a {@link Schema} with the native {@code Schema} mutators. Each operator's
 * schema rule builds one, then freezes it; the builder never escapes the rule.
 */
final class SchemaBuilder {

  private final List<List<BoundExpression>> expressions = new ArrayList<>();
  private final List<Boolean> flat = new ArrayList<>();
  private final List<Boolean> singleState = new ArrayList<>();
  private final List<Schema.ScopeEntry> scope = new ArrayList<>();

  SchemaBuilder() {}

  /** Native {@code Schema::copy}. */
  SchemaBuilder(Schema schema) {
    for (FactorizationGroup group : schema.groups()) {
      expressions.add(new ArrayList<>(group.expressions()));
      flat.add(group.flat());
      singleState.add(group.singleState());
    }
    scope.addAll(schema.scope());
  }

  int groupCount() {
    return expressions.size();
  }

  int createGroup() {
    expressions.add(new ArrayList<>());
    flat.add(false);
    singleState.add(false);
    return expressions.size() - 1;
  }

  boolean isFlat(int pos) {
    return flat.get(pos);
  }

  void flattenGroup(int pos) {
    if (flat.get(pos)) {
      throw new PlannerInvariantException("group " + pos + " is already flat");
    }
    flat.set(pos, true);
  }

  void setSingleState(int pos) {
    singleState.set(pos, true);
    flat.set(pos, true);
  }

  boolean inScope(BoundExpression expression) {
    return groupPos(expression) >= 0;
  }

  int groupPos(BoundExpression expression) {
    for (Schema.ScopeEntry entry : scope) {
      if (entry.expression().equals(expression)) {
        return entry.groupPos();
      }
    }
    return -1;
  }

  /** Native {@code insertToScope}: the expression already lives in group {@code pos}. */
  void insertToScope(BoundExpression expression, int pos) {
    if (inScope(expression)) {
      throw new PlannerInvariantException("already in scope: " + expression.uniqueName());
    }
    scope.add(new Schema.ScopeEntry(expression, pos));
  }

  void insertToScopeMayRepeat(BoundExpression expression, int pos) {
    if (!inScope(expression)) {
      insertToScope(expression, pos);
    }
  }

  void insertToGroupAndScope(BoundExpression expression, int pos) {
    insertToScope(expression, pos);
    expressions.get(pos).add(expression);
  }

  void insertToGroupAndScopeMayRepeat(BoundExpression expression, int pos) {
    if (!inScope(expression)) {
      insertToGroupAndScope(expression, pos);
    }
  }

  /** Native {@code clearExpressionsInScope}, which also forgets the name-to-group mapping. */
  void clearScope() {
    scope.clear();
  }

  Schema build() {
    List<FactorizationGroup> groups = new ArrayList<>(expressions.size());
    for (int i = 0; i < expressions.size(); i++) {
      groups.add(new FactorizationGroup(expressions.get(i), flat.get(i), singleState.get(i)));
    }
    return new Schema(groups, scope);
  }
}
