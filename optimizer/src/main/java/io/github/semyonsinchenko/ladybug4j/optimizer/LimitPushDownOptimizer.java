package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Accumulate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CountAntiEdgeChain;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CountExtendChain;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CountRelTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CrossProduct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Distinct;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.DummyScan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.EmptyResult;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ExpressionsScan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Intersect;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Limit;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.MultiplicityReducer;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.NodeLabelFilter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.OrderBy;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.PathPropertyProbe;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.QueryPrimaryKeyLookup;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.RecursiveExtend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.SemiMasker;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.TableFunctionCall;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskPosition;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskTargetType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipInfo;
import java.util.ArrayList;
import java.util.List;
import java.util.OptionalLong;

/**
 * Native {@code LimitPushDownOptimizer} for read plans: from the root, a literal limit passes only
 * row-preserving operators (multiplicity reducer, projection, accumulate) and caps a distinct at
 * {@code skip + limit} groups, recorded on the distinct; the limit operator stays. A nested limit,
 * as a {@code WITH ... LIMIT} under a {@code RETURN ... LIMIT}, keeps its skip and caps its count
 * at the outer demand. A skip without a limit, or a cap whose sum overflows, records nothing.
 */
final class LimitPushDownOptimizer implements OptimizerRule {

  @Override
  public String name() {
    return "LimitPushDownOptimizer";
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    return push(root, OptionalLong.empty(), OptionalLong.empty(), context);
  }

  private static LogicalOperator push(
      LogicalOperator operator, OptionalLong skip, OptionalLong limit, RuleContext context) {
    return switch (operator) {
      case Limit next -> nestedLimit(next, skip, limit, context);
      case MultiplicityReducer ignored -> descend(operator, skip, limit, context);
      case Projection ignored -> descend(operator, skip, limit, context);
      case Accumulate ignored -> descend(operator, skip, limit, context);
      case RecursiveExtend extend -> recursiveExtend(extend, skip, limit, context);
      // One row in, one row out: a limit reaches the tracking extend below.
      case PathPropertyProbe ignored -> descend(operator, skip, limit, context);
      case HashJoin join -> hashJoin(join, skip, limit, context);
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
        yield new Distinct(distinct.keys(), distinct.payloads(), skip, limit, distinct.child());
      }
      case ScanNodeTable _,
          LogicalOperator.Unwind _,
          Extend _,
          NodeLabelFilter _,
          Flatten _,
          Filter _,
          Aggregate _,
          OrderBy _,
          Intersect _,
          LogicalOperator.Union _,
          CrossProduct _,
          SemiMasker _,
          CountRelTable _,
          CountExtendChain _,
          CountAntiEdgeChain _,
          QueryPrimaryKeyLookup _,
          DummyScan _,
          TableFunctionCall _,
          ExpressionsScan _,
          EmptyResult _ ->
          operator;
    };
  }

  /**
   * Native {@code visitOperator(LIMIT)}: a limit seen above still needs its skip plus limit rows
   * from this one, so this limit keeps its own skip and at most that many rows. Without an upper
   * limit, or when the upper sum overflows, only this limit's own count applies.
   */
  private static LogicalOperator nestedLimit(
      Limit next, OptionalLong skip, OptionalLong limit, RuleContext context) {
    OptionalLong demand =
        limit.isPresent() && skip.orElse(0) < Long.MAX_VALUE - limit.getAsLong()
            ? OptionalLong.of(skip.orElse(0) + limit.getAsLong())
            : OptionalLong.empty();
    OptionalLong combined = demand;
    if (next.limit().isPresent()) {
      combined =
          OptionalLong.of(
              demand.isPresent()
                  ? Math.min(demand.getAsLong(), next.limit().getAsLong())
                  : next.limit().getAsLong());
    }
    if (demand.isPresent()) {
      context.reason(
          Describe.operator(next)
              + ": outer demand "
              + demand.getAsLong()
              + " combined to limit "
              + combined.getAsLong());
    }
    return descend(next, next.skip(), combined, context);
  }

  private static LogicalOperator descend(
      LogicalOperator operator, OptionalLong skip, OptionalLong limit, RuleContext context) {
    LogicalOperator child = operator.children().getFirst();
    LogicalOperator pushed = push(child, skip, limit, context);
    return pushed == child ? operator : PlanRewrites.replaceChild(operator, 0, pushed);
  }

  /** The direct shape: the join that would read the extend's sources back was removed. */
  private static LogicalOperator recursiveExtend(
      RecursiveExtend extend, OptionalLong skip, OptionalLong limit, RuleContext context) {
    if (limit.isEmpty()) {
      return extend;
    }
    long total = total(skip, limit);
    if (total < 0) {
      return extend;
    }
    context.reason(
        Describe.operator(extend)
            + ": limit "
            + total
            + " pushed into the recursive extend (join removed)");
    return withLimit(extend, total);
  }

  private static LogicalOperator hashJoin(
      HashJoin join, OptionalLong skip, OptionalLong limit, RuleContext context) {
    if (join.joinType() != JoinType.INNER || limit.isEmpty()) {
      return join;
    }
    long total = total(skip, limit);
    if (total < 0) {
      return join;
    }
    // Locate the join that owns the extend first, without tracing: a join without a recursive
    // extend below it is none of this pass's business.
    HashJoin target = null;
    RecursiveExtend extend = null;
    List<HashJoin> above = new ArrayList<>();
    LogicalOperator current = join;
    while (current instanceof HashJoin candidate) {
      LogicalOperator probe = unwrapFlattens(candidate.probe());
      if (probe instanceof RecursiveExtend recursive) {
        target = candidate;
        extend = recursive;
        break;
      }
      if (!(probe instanceof HashJoin next)) {
        return join;
      }
      above.add(candidate);
      current = next;
    }
    if (target == null) {
      return join;
    }
    // Every join strictly above the extend's own join must emit exactly one row per probe row, so
    // the extend's first N probe rows still produce N final rows.
    for (HashJoin between : above) {
      if (!uniqueKeyBuild(between.build())) {
        context.reason(
            Describe.operator(between)
                + ": limit not pushed into the recursive extend, a join between it and the limit"
                + " can drop probe rows");
        return join;
      }
    }
    if (!target.joinNodeIds().contains(extend.boundNode().internalId())
        || !masksInputNode(target, extend, context)) {
      context.reason(
          Describe.operator(target)
              + ": limit not pushed into the recursive extend, build-to-probe SIP does not mask"
              + " its input node");
      return join;
    }
    context.reason(
        Describe.operator(extend) + ": limit " + total + " pushed into the recursive extend");
    LogicalOperator newProbe = replace(target.probe(), extend, withLimit(extend, total));
    LogicalOperator replaced = target.withSides(target.sipInfo(), newProbe, target.build());
    return target == join ? replaced : replace(join, target, replaced);
  }

  private static LogicalOperator unwrapFlattens(LogicalOperator operator) {
    LogicalOperator current = operator;
    while (true) {
      if (current
          instanceof
          io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Flatten flatten) {
        current = flatten.child();
      } else if (current instanceof PathPropertyProbe probe) {
        current = probe.child();
      } else {
        return current;
      }
    }
  }

  /**
   * A plain node scan emits its node ID once, so an inner join keyed on it emits one row per probe
   * row. A filter or an index scan can drop a probe row and disqualifies the join.
   */
  private static boolean uniqueKeyBuild(LogicalOperator build) {
    LogicalOperator current = unwrapFlattens(build);
    return current instanceof ScanNodeTable scan
        && scan.scanType()
            == io.github.semyonsinchenko.ladybug4j.planner.plan.ScanNodeTableType.SCAN
        && scan.pushedPredicates().isEmpty();
  }

  /** {@code root} with the identical operator {@code target} replaced by {@code replacement}. */
  private static LogicalOperator replace(
      LogicalOperator root, LogicalOperator target, LogicalOperator replacement) {
    if (root == target) {
      return replacement;
    }
    List<LogicalOperator> children = root.children();
    LogicalOperator result = root;
    for (int i = 0; i < children.size(); i++) {
      LogicalOperator child = children.get(i);
      LogicalOperator rewritten = replace(child, target, replacement);
      if (rewritten != child) {
        result = PlanRewrites.replaceChild(result, i, rewritten);
      }
    }
    return result;
  }

  /** {@code skip + limit}, or {@code -1} when there is no limit or the sum overflows. */
  private static long total(OptionalLong skip, OptionalLong limit) {
    if (limit.isEmpty()) {
      return -1;
    }
    long skipped = skip.orElse(0);
    return skipped > Long.MAX_VALUE - limit.getAsLong() ? -1 : skipped + limit.getAsLong();
  }

  /**
   * Whether the join masks the extend's input node: already decided by a build-to-probe masker, or
   * the build-to-probe rule the SIP pass will apply next.
   */
  private static boolean masksInputNode(
      HashJoin join, RecursiveExtend extend, RuleContext context) {
    if (join.sipInfo().equals(SipInfo.BUILD_TO_PROBE)) {
      return hasInputMasker(join.build(), extend);
    }
    if (join.sipInfo().position() == SemiMaskPosition.PROHIBIT
        || join.sipInfo().position() == SemiMaskPosition.ON_PROBE) {
      return false;
    }
    return HashJoinSipOptimizer.buildToProbeQualifies(join, context);
  }

  private static boolean hasInputMasker(LogicalOperator operator, RecursiveExtend extend) {
    if (operator instanceof SemiMasker masker) {
      if (masker.targetType() == SemiMaskTargetType.RECURSIVE_EXTEND_INPUT_NODE
          && masker.key().equals(extend.boundNode().internalId())) {
        return true;
      }
    }
    for (LogicalOperator child : operator.children()) {
      if (hasInputMasker(child, extend)) {
        return true;
      }
    }
    return false;
  }

  private static RecursiveExtend withLimit(RecursiveExtend extend, long limit) {
    return new RecursiveExtend(
        extend.boundNode(),
        extend.nbrNode(),
        extend.rel(),
        extend.direction(),
        extend.nodePredicateChild(),
        OptionalLong.of(limit),
        extend.inputNodeMasked(),
        extend.outputNodeMasked(),
        extend.trackPath(),
        extend.timeRespecting(),
        extend.walkRows(),
        null);
  }
}
