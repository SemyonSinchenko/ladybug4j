package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Accumulate;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.CountRelTable;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.CrossProduct;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Distinct;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.DummyScan;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.EmptyResult;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Intersect;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Limit;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.MultiplicityReducer;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.NodeLabelFilter;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.OrderBy;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.QueryPrimaryKeyLookup;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.SemiMasker;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import java.util.OptionalLong;

/**
 * Native {@code LimitPushDownOptimizer} for read plans: from the root, a literal limit passes only
 * row-preserving operators (multiplicity reducer, projection, accumulate) and caps a distinct at
 * {@code skip + limit} groups, recorded on the distinct; the limit operator stays. A skip without a
 * limit, or a cap whose sum overflows, records nothing.
 */
final class LimitPushDownOptimizer extends NativePass {

  @Override
  public String nativeName() {
    return "LimitPushDownOptimizer";
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, PassContext context) {
    return push(root, OptionalLong.empty(), OptionalLong.empty(), context);
  }

  private static LogicalOperator push(
      LogicalOperator operator, OptionalLong skip, OptionalLong limit, PassContext context) {
    return switch (operator) {
      case Limit next -> descend(next, next.skip(), next.limit(), context);
      case MultiplicityReducer ignored -> descend(operator, skip, limit, context);
      case Projection ignored -> descend(operator, skip, limit, context);
      case Accumulate ignored -> descend(operator, skip, limit, context);
      case Distinct distinct -> {
        if (limit.isEmpty()) {
          yield distinct;
        }
        if (skip.orElse(0) > Long.MAX_VALUE - limit.getAsLong()) {
          context.reason(
              Describe.operator(distinct)
                  + ": cap declined, skip "
                  + skip.orElse(0)
                  + " + limit "
                  + limit.getAsLong()
                  + " overflows");
          yield distinct;
        }
        context.reason(
            Describe.operator(distinct)
                + ": capped at "
                + (skip.orElse(0) + limit.getAsLong())
                + " groups");
        yield new Distinct(distinct.keys(), skip, limit, distinct.child());
      }
      case ScanNodeTable _,
          Extend _,
          NodeLabelFilter _,
          Flatten _,
          Filter _,
          Aggregate _,
          OrderBy _,
          HashJoin _,
          Intersect _,
          CrossProduct _,
          SemiMasker _,
          CountRelTable _,
          QueryPrimaryKeyLookup _,
          DummyScan _,
          EmptyResult _ ->
          operator;
    };
  }

  private static LogicalOperator descend(
      LogicalOperator operator, OptionalLong skip, OptionalLong limit, PassContext context) {
    LogicalOperator child = operator.children().getFirst();
    LogicalOperator pushed = push(child, skip, limit, context);
    return pushed == child ? operator : PlanRewrites.replaceChild(operator, 0, pushed);
  }
}
