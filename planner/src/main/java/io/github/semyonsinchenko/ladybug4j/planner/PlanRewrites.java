package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PlannerInvariantException;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;

/**
 * Copy-on-write rewrites of immutable plans. Only the operators on the path from a replaced
 * position to the root are rebuilt, with their schemas re-derived; every other subtree is reused as
 * the same object. Replacement is positional, since one operator object may occupy several
 * positions of a plan.
 */
public final class PlanRewrites {

  private PlanRewrites() {}

  /** {@code operator} with child {@code index} replaced by {@code child}. */
  public static LogicalOperator replaceChild(
      LogicalOperator operator, int index, LogicalOperator child) {
    List<LogicalOperator> children = new ArrayList<>(operator.children());
    if (index < 0 || index >= children.size()) {
      throw new PlannerInvariantException(operator.type() + " has no child " + index);
    }
    children.set(index, child);
    return operator.withChildren(children);
  }

  /**
   * {@code plan} with the subtree at {@code operatorId} replaced by {@code replacement}. The result
   * has no estimates.
   */
  public static LogicalPlan replace(LogicalPlan plan, int operatorId, LogicalOperator replacement) {
    plan.operator(operatorId);
    return new LogicalPlan(replaceAt(plan.root(), 0, operatorId, replacement), plan.result());
  }

  private static LogicalOperator replaceAt(
      LogicalOperator operator, int id, int target, LogicalOperator replacement) {
    if (id == target) {
      return replacement;
    }
    List<LogicalOperator> children = operator.children();
    int childId = id + 1;
    for (int i = 0; i < children.size(); i++) {
      int size = size(children.get(i));
      if (target < childId + size) {
        return replaceChild(operator, i, replaceAt(children.get(i), childId, target, replacement));
      }
      childId += size;
    }
    throw new PlannerInvariantException("no operator #" + target + " below #" + id);
  }

  private static int size(LogicalOperator operator) {
    int result = 1;
    for (LogicalOperator child : operator.children()) {
      result += size(child);
    }
    return result;
  }

  /**
   * Native {@code visitOperatorReplace} order: rewrites the children first, then applies {@code
   * rule} to the operator rebuilt over them. A subtree that the rule leaves as the same instance is
   * reused.
   */
  public static LogicalOperator transformUp(
      LogicalOperator root, UnaryOperator<LogicalOperator> rule) {
    List<LogicalOperator> children = root.children();
    List<LogicalOperator> rewritten = new ArrayList<>(children.size());
    for (LogicalOperator child : children) {
      rewritten.add(transformUp(child, rule));
    }
    return rule.apply(root.withChildren(rewritten));
  }
}
