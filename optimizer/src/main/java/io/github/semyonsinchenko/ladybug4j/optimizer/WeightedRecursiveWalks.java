package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule.Placement;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.RecursiveExtend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.WalkRows;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;

/**
 * The built-in opt-in rule that makes a plain walk extend emit each (source, destination, length)
 * once with its walk count as the multiplicity of its batch, instead of one row per walk, when
 * every operator above it honours batch multiplicity. Multiplicity is the native result-set factor
 * every sink already applies: an aggregate counts and sums with it, a hash-join build or an
 * accumulate stores the tuple that many times, a sort or top-k keeps the row with that weight, and
 * the result collector repeats the row. A hash join on such a path over a build with weighted walks
 * gets a weighted build ({@link LogicalOperator.HashJoin#weightedBuild}): the build stores each
 * tuple once with its count as a weight and the probe emits the weight as the multiplicity of each
 * match's batch, instead of storing and emitting equal copies. The operators in between transform a
 * batch without consuming its tuples, so the multiplicity reaches a sink unchanged and the result
 * equals the native one, while every operator below that sink handles one row per level entry
 * instead of one per walk.
 *
 * <p>The look from the root is an allow list. {@code LIMIT} and {@code SKIP} count tuples and may
 * end inside a batch, and a cross product or a union is not looked through; an operator kind added
 * later is never looked through by accident. A walk extend already marked distinct stays distinct,
 * and an extend with a pushed-down limit counts its walks, so it stays unmarked.
 */
final class WeightedRecursiveWalks implements OptimizerRule {

  @Override
  public String name() {
    return "WeightedRecursiveWalks";
  }

  @Override
  public Optional<Placement> placement() {
    return Optional.of(Placement.before("FactorizationRewriter"));
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    return mark(root, true, context);
  }

  /** {@code operator} with its walk extends marked; {@code weighted} is the path's property. */
  private static LogicalOperator mark(
      LogicalOperator operator, boolean weighted, RuleContext context) {
    return switch (operator) {
      case RecursiveExtend extend -> {
        LogicalOperator marked = extend;
        if (weighted
            && extend.plainWalk()
            && extend.walkRows() == WalkRows.EVERY_WALK
            && extend.limit().isEmpty()) {
          context.reason(Describe.operator(extend) + ": weighted walks");
          marked = extend.withWalkRows(WalkRows.WEIGHTED);
        }
        yield withChildren(marked, false, context);
      }
      case LogicalOperator.Filter _,
          LogicalOperator.Projection _,
          LogicalOperator.Flatten _,
          LogicalOperator.SemiMasker _,
          LogicalOperator.Extend _,
          LogicalOperator.Aggregate _,
          LogicalOperator.Distinct _,
          LogicalOperator.OrderBy _,
          LogicalOperator.Intersect _,
          LogicalOperator.NodeLabelFilter _,
          LogicalOperator.Accumulate _ ->
          withChildren(operator, weighted, context);
      case LogicalOperator.HashJoin join -> {
        LogicalOperator.HashJoin marked =
            (LogicalOperator.HashJoin) withChildren(join, weighted, context);
        if (weighted && carriesWalkCounts(marked.build())) {
          context.reason(Describe.operator(marked) + ": weighted build");
          marked = marked.withWeightedBuild();
        }
        yield marked;
      }
      case LogicalOperator.ScanNodeTable _,
          LogicalOperator.Unwind _,
          LogicalOperator.PathPropertyProbe _,
          LogicalOperator.MultiplicityReducer _,
          LogicalOperator.Limit _,
          LogicalOperator.Union _,
          LogicalOperator.CrossProduct _,
          LogicalOperator.CountRelTable _,
          LogicalOperator.CountExtendChain _,
          LogicalOperator.CountAntiEdgeChain _,
          LogicalOperator.QueryPrimaryKeyLookup _,
          LogicalOperator.DummyScan _,
          LogicalOperator.TableFunctionCall _,
          LogicalOperator.ExpressionsScan _,
          LogicalOperator.EmptyResult _ ->
          withChildren(operator, false, context);
    };
  }

  /**
   * Whether {@code operator}'s batches may carry a walk count: it is, or lies above, a weighted
   * walk extend. A hash-join build over it then stores each tuple once with the count as a weight.
   */
  private static boolean carriesWalkCounts(LogicalOperator operator) {
    if (operator instanceof RecursiveExtend extend && extend.walkRows() == WalkRows.WEIGHTED) {
      return true;
    }
    for (LogicalOperator child : operator.children()) {
      if (carriesWalkCounts(child)) {
        return true;
      }
    }
    return false;
  }

  private static LogicalOperator withChildren(
      LogicalOperator operator, boolean weighted, RuleContext context) {
    List<LogicalOperator> children = new ArrayList<>();
    for (LogicalOperator child : operator.children()) {
      children.add(mark(child, weighted, context));
    }
    return operator.withChildren(children);
  }
}
