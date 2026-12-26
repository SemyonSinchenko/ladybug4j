package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import java.util.ArrayList;
import java.util.List;

/**
 * The Ladybug4j step, on by default before {@code FactorizationRewriter}, that judges a hash join's
 * build key unique through declared relationship multiplicity: it marks every non-mark hash join
 * whose node-ID build key the native analysis cannot prove unique but which comes from an extension
 * over one relationship table of multiplicity {@code ONE} on its bound side ({@code MANY_ONE}
 * extended from the destination, {@code ONE_MANY} from the source) out of unique bound nodes. The
 * factorization rewrite that follows then keeps the join's probe key unflat and places every build
 * column in the probe key's group, as native does for a scanned build. It runs after join ordering,
 * whose retained plans are keyed by group flatness, so it never changes the join order; the build
 * still verifies every unique-key claim against the data and fails a query whose data breaks the
 * declaration. It runs before {@link BatchFlatMatches}, which then leaves the marked joins alone.
 */
final class UniqueKeysByMultiplicity implements OptimizerRule {

  @Override
  public String name() {
    return "UniqueKeysByMultiplicity";
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    return mark(root, context);
  }

  private static LogicalOperator mark(LogicalOperator operator, RuleContext context) {
    LogicalOperator marked = operator;
    if (operator instanceof HashJoin join
        && join.joinType() != JoinType.MARK
        && !join.uniqueByMultiplicity()
        && join.buildKeysMayRepeatNatively()) {
      HashJoin unique = join.withUniqueByMultiplicity();
      if (!unique.buildKeysMayRepeat()) {
        context.reason(Describe.operator(join) + ": build key unique by multiplicity");
        marked = unique;
      }
    }
    List<LogicalOperator> children = new ArrayList<>();
    for (LogicalOperator child : marked.children()) {
      children.add(mark(child, context));
    }
    return marked.withChildren(children);
  }
}
