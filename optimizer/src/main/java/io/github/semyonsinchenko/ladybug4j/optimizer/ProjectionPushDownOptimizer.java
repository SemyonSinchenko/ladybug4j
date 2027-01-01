package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.OperatorReads;
import io.github.semyonsinchenko.ladybug4j.planner.plan.AccumulateType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.JoinCondition;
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
import io.github.semyonsinchenko.ladybug4j.planner.plan.PushedPredicate;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * Native {@code ProjectionPushDownOptimizer} with the divergences below. Properties a scan or
 * extension reads but no operator above it uses are dropped; native keeps scan properties, so this
 * part is a Ladybug4j divergence. As native does, a hash join's build side gets a projection that
 * drops payload properties no operator above the join uses. Node internal IDs are schema entries
 * rather than listed properties, so joins, masks, and results keep them; a listed property, and the
 * internal ID of a relationship an extension binds, stays only while an operator above uses it
 * (reading a relationship value reads its ID, and relationship uniqueness does not span query
 * parts). Like native, the properties in use restart at every projection, which bounds what
 * operators above it can read.
 */
final class ProjectionPushDownOptimizer implements OptimizerRule {

  @Override
  public String name() {
    return "ProjectionPushDownOptimizer";
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    return prune(root, Set.of(), context);
  }

  /**
   * {@code operator} with the properties no operator in {@code used} reads dropped below it. The
   * first projection on each path from the top, and each branch of a union, is a result and keeps
   * every item; projections below it keep the items an operator above reads.
   */
  static LogicalOperator prune(LogicalOperator operator, Set<String> used, RuleContext context) {
    Set<String> rels = new HashSet<>();
    extendedRels(operator, rels);
    return prune(operator, used, context, true, rels);
  }

  /** The unique names of the relationships the extensions under {@code operator} bind. */
  private static void extendedRels(LogicalOperator operator, Set<String> out) {
    if (operator instanceof Extend extend) {
      out.add(extend.rel().uniqueName());
    }
    for (LogicalOperator child : operator.children()) {
      extendedRels(child, out);
    }
  }

  private static LogicalOperator prune(
      LogicalOperator operator,
      Set<String> used,
      RuleContext context,
      boolean result,
      Set<String> rels) {
    return switch (operator) {
      case ScanNodeTable scan -> {
        List<PropertyExpression> kept = kept(scan.properties(), used);
        if (kept.size() == scan.properties().size()) {
          yield scan;
        }
        context.reason(Describe.operator(scan) + ": reads " + names(kept));
        yield new ScanNodeTable(
            scan.node(),
            scan.tableIds(),
            kept,
            scan.scanType(),
            scan.primaryKeyScan(),
            hints(scan.pushedPredicates(), kept),
            scan.alternatives(),
            null);
      }
      case Extend extend -> {
        List<PropertyExpression> kept = kept(extend.properties(), used);
        LogicalOperator child = prune(extend.child(), used, context, result, rels);
        if (kept.size() == extend.properties().size() && child == extend.child()) {
          yield extend;
        }
        if (kept.size() != extend.properties().size()) {
          context.reason(Describe.operator(extend) + ": reads " + names(kept));
        }
        yield new Extend(
            extend.boundNode(),
            extend.nbrNode(),
            extend.rel(),
            extend.direction(),
            extend.extendFromSource(),
            kept,
            hints(extend.pushedPredicates(), kept),
            child,
            extend.alternatives(),
            null);
      }
      case Projection projection -> {
        List<BoundExpression> items =
            result ? projection.expressions() : read(projection, used, rels);
        if (items.size() != projection.expressions().size()) {
          context.reason(Describe.operator(projection) + ": projects " + names(items));
        }
        Set<String> inUse = new HashSet<>();
        for (BoundExpression expression : items) {
          OperatorReads.collect(expression, inUse);
        }
        LogicalOperator child = prune(projection.child(), inUse, context, false, rels);
        yield items.size() == projection.expressions().size()
            ? projection.withChildren(List.of(child))
            : new Projection(items, child);
      }
      case HashJoin join -> {
        Set<String> inUse = new HashSet<>(used);
        Set<String> buildKeys = new HashSet<>(used);
        for (JoinCondition condition : join.conditions()) {
          OperatorReads.collect(condition.probeKey(), inUse);
          OperatorReads.collect(condition.buildKey(), inUse);
          OperatorReads.collect(condition.buildKey(), buildKeys);
        }
        LogicalOperator probe = prune(join.probe(), inUse, context, result, rels);
        LogicalOperator build = prune(join.build(), inUse, context, result, rels);
        // Native projects no payload of a mark join's build side: it materializes none.
        yield join.withChildren(
            List.of(
                probe,
                join.joinType() == JoinType.MARK
                    ? build
                    : prunedPayload(join, build, buildKeys, context, rels)));
      }
      // Native visitAccumulate leaves a non-regular accumulate alone.
      case Accumulate accumulate when accumulate.accumulateType() != AccumulateType.REGULAR ->
          operator;
      case NodeLabelFilter _,
          LogicalOperator.Unwind _,
          Flatten _,
          Filter _,
          Aggregate _,
          Distinct _,
          OrderBy _,
          MultiplicityReducer _,
          Limit _,
          RecursiveExtend _,
          PathPropertyProbe _,
          Intersect _,
          LogicalOperator.Union _,
          CrossProduct _,
          SemiMasker _,
          Accumulate _,
          CountRelTable _,
          CountExtendChain _,
          CountAntiEdgeChain _,
          QueryPrimaryKeyLookup _,
          DummyScan _,
          TableFunctionCall _,
          ExpressionsScan _,
          EmptyResult _ -> {
        Set<String> inUse = new HashSet<>(used);
        for (BoundExpression expression : OperatorReads.expressions(operator)) {
          OperatorReads.collect(expression, inUse);
        }
        List<LogicalOperator> children = new ArrayList<>();
        for (LogicalOperator child : operator.children()) {
          children.add(
              prune(
                  child,
                  inUse,
                  context,
                  result || operator instanceof LogicalOperator.Union,
                  rels));
        }
        yield operator.withChildren(children);
      }
    };
  }

  /**
   * The build side under a projection of its join keys and the payload used above the join, when
   * some payload property is not.
   */
  private static LogicalOperator prunedPayload(
      HashJoin join,
      LogicalOperator build,
      Set<String> used,
      RuleContext context,
      Set<String> rels) {
    List<BoundExpression> payload = build.schema().expressionsInScope();
    List<BoundExpression> kept = new ArrayList<>();
    for (BoundExpression expression : payload) {
      if (!prunable(expression, rels) || used.contains(expression.uniqueName())) {
        kept.add(expression);
      }
    }
    if (kept.size() == payload.size()) {
      return build;
    }
    context.reason(Describe.operator(join) + ": build payload projected to " + names(kept));
    return new Projection(kept, build);
  }

  /**
   * The items of a projection below the result that an operator above reads: a {@link #prunable}
   * item no operator in {@code used} reads is dropped, as an explicit {@code WITH} would not list
   * it; a projection keeps its rows whatever it lists, so only columns change. Other items stay.
   */
  private static List<BoundExpression> read(
      Projection projection, Set<String> used, Set<String> rels) {
    List<BoundExpression> kept = new ArrayList<>();
    for (BoundExpression expression : projection.expressions()) {
      if (!prunable(expression, rels) || used.contains(expression.uniqueName())) {
        kept.add(expression);
      }
    }
    return kept;
  }

  /**
   * Whether {@code expression} is a column only its readers need: a property other than an internal
   * ID, or the internal ID of a relationship in {@code rels}. A node's internal ID identifies its
   * rows for joins, masks and factorization, so it stays.
   */
  private static boolean prunable(BoundExpression expression, Set<String> rels) {
    return expression instanceof PropertyExpression property
        && (!property.isInternalId() || rels.contains(property.variableUniqueName()));
  }

  private static List<PropertyExpression> kept(
      List<PropertyExpression> properties, Set<String> used) {
    List<PropertyExpression> result = new ArrayList<>();
    for (PropertyExpression property : properties) {
      if (used.contains(property.uniqueName())) {
        result.add(property);
      }
    }
    return result;
  }

  private static List<PushedPredicate> hints(
      List<PushedPredicate> hints, List<PropertyExpression> kept) {
    List<PushedPredicate> result = new ArrayList<>();
    for (PushedPredicate hint : hints) {
      if (kept.contains(hint.property())) {
        result.add(hint);
      }
    }
    return result;
  }

  private static String names(List<? extends BoundExpression> expressions) {
    List<String> names = new ArrayList<>();
    for (BoundExpression expression : expressions) {
      names.add(expression.render());
    }
    return names.toString();
  }
}
