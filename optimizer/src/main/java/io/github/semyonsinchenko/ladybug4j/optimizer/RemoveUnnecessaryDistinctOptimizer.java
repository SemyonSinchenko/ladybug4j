package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyInfo;
import io.github.semyonsinchenko.ladybug4j.planner.Factorization;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Distinct;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Limit;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.MultiplicityReducer;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.NodeLabelFilter;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;

/**
 * Native {@code RemoveUnnecessaryDistinctOptimizer}, after factorization: a distinct whose every
 * key is a primary key or an internal ID, over a chain of non-multiplying single-child operators
 * (projection, filter, multiplicity reducer, limit, flatten, node-label filter) ending at a node
 * scan, already sees each key once and is bypassed. The plan is then re-factorized so no flatten
 * remains that only the distinct needed.
 */
final class RemoveUnnecessaryDistinctOptimizer extends NativePass {

  @Override
  public String nativeName() {
    return "RemoveUnnecessaryDistinctOptimizer";
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, PassContext context) {
    LogicalOperator result =
        PlanRewrites.transformUp(
            root,
            operator -> {
              if (!(operator instanceof Distinct distinct)) {
                return operator;
              }
              for (BoundExpression key : distinct.keys()) {
                if (!(key instanceof PropertyExpression property)
                    || !(property.isInternalId() || primaryKey(property))) {
                  return operator;
                }
              }
              if (!multiplicityOne(distinct.child())) {
                return operator;
              }
              context.reason(
                  Describe.operator(distinct) + ": keys are unique over a scan; removed");
              return distinct.child();
            });
    return result == root ? root : Factorization.reconstruct(Factorization.strip(result));
  }

  private static boolean primaryKey(PropertyExpression property) {
    for (PropertyInfo info : property.infos()) {
      if (!info.primaryKey()) {
        return false;
      }
    }
    return true;
  }

  /** Native {@code isChildMultiplicityOne}. */
  private static boolean multiplicityOne(LogicalOperator operator) {
    LogicalOperator current = operator;
    while (true) {
      switch (current) {
        case ScanNodeTable ignored -> {
          return true;
        }
        case Projection ignored -> current = current.children().getFirst();
        case Filter ignored -> current = current.children().getFirst();
        case MultiplicityReducer ignored -> current = current.children().getFirst();
        case Limit ignored -> current = current.children().getFirst();
        case Flatten ignored -> current = current.children().getFirst();
        case NodeLabelFilter ignored -> current = current.children().getFirst();
        default -> {
          return false;
        }
      }
    }
  }
}
