package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.BoundStatementResult;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;

/**
 * Native {@code planner::LogicalPlan}: the unoptimized operator tree of one bound statement and the
 * result columns its root produces, in order.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}); safe to share between threads.
 */
public record LogicalPlan(LogicalOperator root, BoundStatementResult result) {

  public LogicalPlan {
    Objects.requireNonNull(root, "root");
    Objects.requireNonNull(result, "result");
  }

  /**
   * Every operator in pre-order; an operator's index is its stable operator ID, which depends only
   * on plan structure (root = 0, probe subtrees before build subtrees).
   */
  public List<LogicalOperator> operators() {
    List<LogicalOperator> out = new ArrayList<>();
    collect(root, out);
    return List.copyOf(out);
  }

  private static void collect(LogicalOperator operator, List<LogicalOperator> out) {
    out.add(operator);
    for (LogicalOperator child : operator.children()) {
      collect(child, out);
    }
  }

  /**
   * Deterministic explain text: the native {@code LogicalOperator::toString} layout with {@code
   * #id} prefixes, each operator followed by its schema (groups by in-scope unique name) and its
   * physical alternatives.
   */
  public String explain() {
    return PlanPrinter.explain(root);
  }

  /** Native {@code LogicalPlanUtil::encodeJoin}, for example {@code HJ(b._ID){E(b)S(a)}{S(b)}}. */
  public String encodeJoin() {
    return PlanPrinter.encodeJoin(root);
  }
}
