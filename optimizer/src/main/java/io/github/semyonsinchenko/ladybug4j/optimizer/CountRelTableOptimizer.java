package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.AggregateFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.function.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.planner.ExtendDirection;
import io.github.semyonsinchenko.ladybug4j.planner.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.CountRelTable;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import io.github.semyonsinchenko.ladybug4j.planner.ScanNodeTableType;
import java.util.Optional;

/**
 * Native {@code CountRelTableOptimizer}, first run, basic rewrite only: a keyless aggregate of one
 * non-distinct {@code COUNT(*)} or {@code COUNT(rel._ID)} over {@code PROJECTION* -> EXTEND ->
 * SCAN_NODE_TABLE}, where the extension reads one single-label relationship in one direction and no
 * property but its ID, and the scan reads no property, becomes {@code COUNT_REL_TABLE} in place of
 * the aggregate. No filter can sit in that chain. The scan must also be a plain {@code SCAN}
 * without pushed predicates, as the native anti-edge and degree variants require; at the first run
 * native sees only plain scans. The anti-edge chain, extend chain, reachable, active-bound, and
 * sorted-offset count variants and the constant-{@code SUM} form are placeholder sub-rules,
 * reported in the trace when a keyless count declines; the trace names the anti-edge chain when the
 * count is over a negated mark join (change 117, P2).
 */
final class CountRelTableOptimizer extends NativePass {

  @Override
  public String nativeName() {
    return "CountRelTableOptimizer";
  }

  @Override
  public Status status() {
    return Status.PARTIAL;
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, PassContext context) {
    return PlanRewrites.transformUp(
        root,
        operator -> {
          if (!(operator instanceof Aggregate aggregate)
              || !aggregate.keys().isEmpty()
              || aggregate.aggregates().size() != 1) {
            return operator;
          }
          AggregateFunctionExpression count = aggregate.aggregates().getFirst();
          String name = count.overload().name();
          if (count.distinct() || (!name.equals("COUNT_STAR") && !name.equals("COUNT"))) {
            return operator;
          }
          String declined = decline(aggregate, count);
          if (declined == null) {
            Extend extend = extendBelow(aggregate);
            Optional<CountRelTable> relCount = CountRelTable.of(extend, count);
            if (relCount.isPresent()) {
              context.reason(
                  Describe.operator(aggregate) + ": COUNT_REL_TABLE of " + extend.rel().render());
              return relCount.get();
            }
            declined = "no inner relationship table matches the pattern's node tables";
          }
          context.reason(
              Describe.operator(aggregate)
                  + ": COUNT_REL_TABLE declined, "
                  + declined
                  + "; degree, chain, and reachable count rewrites are placeholders"
                  + (negatedMarkJoins(aggregate.child()) == 1
                      ? "; the anti-edge chain rewrite of a negated mark join is a placeholder"
                      : ""));
          return operator;
        });
  }

  /**
   * The mark joins below {@code operator} whose mark a filter above them negates: native's
   * anti-edge chain rewrite (LSQB q9) starts from exactly one.
   */
  private static int negatedMarkJoins(LogicalOperator operator) {
    int count = 0;
    if (operator instanceof LogicalOperator.Filter filter
        && filter.predicate() instanceof BoundExpression.ScalarFunctionExpression not
        && not.overload().scalarImplementation() == ScalarImplementation.NOT) {
      BoundExpression operand = filter.predicate().children().getFirst();
      LogicalOperator input = filter.child();
      while (input instanceof LogicalOperator.Flatten || input instanceof LogicalOperator.Filter) {
        input = input.children().getFirst();
      }
      if (input instanceof LogicalOperator.HashJoin join
          && join.joinType() == JoinType.MARK
          && join.mark().uniqueName().equals(operand.uniqueName())) {
        count++;
      }
    }
    for (LogicalOperator child : operator.children()) {
      count += negatedMarkJoins(child);
    }
    return count;
  }

  /** Why native {@code canOptimize} rejects the aggregate, or {@code null}. */
  private static String decline(Aggregate aggregate, AggregateFunctionExpression count) {
    LogicalOperator current = aggregate.child();
    while (current instanceof Projection) {
      current = current.children().getFirst();
    }
    if (!(current instanceof Extend extend)) {
      return "the input is not an extension below projections";
    }
    if (extend.direction() == ExtendDirection.BOTH) {
      return "the extension reads both directions";
    }
    if (extend.rel().internalId().infos().size() != 1) {
      return "the relationship is multi-labelled";
    }
    boolean countsRows =
        count.children().isEmpty()
            || (count.overload().name().equals("COUNT")
                && count.children().size() == 1
                && count.children().getFirst().equals(extend.rel().internalId()));
    if (!countsRows) {
      return "the count is neither COUNT(*) nor a count of the relationship ID";
    }
    for (PropertyExpression property : extend.properties()) {
      if (!property.equals(extend.rel().internalId())) {
        return "the extension reads relationship property " + property.render();
      }
    }
    LogicalOperator projected = aggregate.child();
    while (projected instanceof Projection projection) {
      for (BoundExpression expression : projection.expressions()) {
        if (!(expression instanceof AggregateFunctionExpression)
            && !(expression instanceof LiteralExpression)
            && !expression.equals(extend.rel().internalId())) {
          return "a projection computes " + expression.render();
        }
      }
      projected = projection.child();
    }
    if (!(extend.child() instanceof ScanNodeTable scan)) {
      return "the extension's input is not a node scan";
    }
    if (!scan.properties().isEmpty()) {
      return "the node scan reads properties";
    }
    if (scan.scanType() != ScanNodeTableType.SCAN) {
      return "the node scan is a " + scan.scanType() + ", not a plain scan";
    }
    if (!scan.pushedPredicates().isEmpty() || !extend.pushedPredicates().isEmpty()) {
      return "a scan carries pushed predicates";
    }
    return null;
  }

  private static Extend extendBelow(Aggregate aggregate) {
    LogicalOperator current = aggregate.child();
    while (current instanceof Projection) {
      current = current.children().getFirst();
    }
    return (Extend) current;
  }
}
