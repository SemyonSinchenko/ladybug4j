package io.github.semyonsinchenko.ladybug4j.planner;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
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
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PlannerInvariantException;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ScanNodeTableType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskPosition;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskTargetType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipInfo;
import java.util.ArrayList;
import java.util.List;

/**
 * The operators a semi masker filters, derived from plan structure instead of native raw target
 * pointers, so a rewrite that rebuilds operators cannot leave a target stale.
 *
 * <p>The owning join is the nearest {@code HashJoin} or {@code Intersect} reached from the masker
 * through a chain of maskers: directly from the build root for {@code ON_BUILD}, or through an
 * {@code Accumulate} at the probe root for {@code ON_PROBE}. Flattens between that root and the
 * join are skipped: native {@code FactorizationRewriter} runs after SIP and appends the join's
 * flattens above the maskers or the accumulate. The targets lie in the opposite subtree: for {@code
 * SCAN_NODE}, every non-index scan of the key node; for {@code EXTEND_NBR_NODE}, every extension
 * whose neighbour is the key node and whose relationship the masker names. The recursive target
 * kinds resolve in native priority order: a recursive extend whose bound node is the key node
 * first, then one whose neighbour is it. {@code RECURSIVE_EXTEND_PATH_NODE} is not found in an
 * opposite subtree: its owner is the recursive extend directly above the masker, which is also the
 * target.
 */
public final class SemiMaskTargets {

  private SemiMaskTargets() {}

  /**
   * A resolved semi masker: the pre-order ID of its owning join, that join's SIP information, and
   * its target IDs in pre-order.
   */
  public record Resolution(int joinId, SipInfo sipInfo, List<Integer> targetIds) {
    public Resolution {
      targetIds = List.copyOf(targetIds);
    }
  }

  /**
   * The operator IDs of the targets of the semi masker at {@code maskerId}, in pre-order; empty
   * when the opposite subtree holds none or the target type is unsupported.
   *
   * @throws PlannerInvariantException when the operator is not a semi masker, the masker is not
   *     chained from a join root on the side its join's SIP position names, or its key is not a
   *     join node ID
   */
  public static List<Integer> resolve(LogicalPlan plan, int maskerId) {
    return resolve(plan.root(), maskerId);
  }

  /**
   * {@link #resolve(LogicalPlan, int)} over the subtree rooted at {@code root}, whose pre-order
   * positions are the operator IDs; the physical mapper resolves plan fragments this way.
   */
  public static List<Integer> resolve(LogicalOperator root, int maskerId) {
    return resolution(root, maskerId).targetIds();
  }

  /**
   * {@link #resolve(LogicalOperator, int)} with the owning join and its SIP information, so a
   * caller needs no second walk to find them.
   *
   * @throws PlannerInvariantException as {@link #resolve(LogicalPlan, int)}
   */
  public static Resolution resolution(LogicalOperator root, int maskerId) {
    List<LogicalOperator> operators = new ArrayList<>();
    preorder(root, operators);
    if (maskerId < 0
        || maskerId >= operators.size()
        || !(operators.get(maskerId) instanceof SemiMasker masker)) {
      throw new PlannerInvariantException("operator #" + maskerId + " is not a SEMI_MASKER");
    }
    int[] parent = new int[operators.size()];
    int[] size = new int[operators.size()];
    index(root, 0, -1, parent, size);

    if (masker.targetType() == SemiMaskTargetType.RECURSIVE_EXTEND_PATH_NODE) {
      int ownerId = parent[maskerId];
      if (ownerId < 0
          || !(operators.get(ownerId) instanceof RecursiveExtend extend)
          || extend.nodePredicateChild().orElse(null) != masker) {
        throw new PlannerInvariantException(
            "SEMI_MASKER targeting "
                + SemiMaskTargetType.RECURSIVE_EXTEND_PATH_NODE
                + " is not the child of its recursive extend");
      }
      return new Resolution(ownerId, SipInfo.NONE, List.of(ownerId));
    }

    int below = maskerId;
    int current = parent[maskerId];
    while (current >= 0 && operators.get(current) instanceof SemiMasker) {
      below = current;
      current = parent[current];
    }
    boolean accumulated = current >= 0 && operators.get(current) instanceof Accumulate;
    if (accumulated) {
      below = current;
      current = parent[current];
    }
    while (current >= 0 && operators.get(current) instanceof Flatten) {
      below = current;
      current = parent[current];
    }
    if (current < 0) {
      throw new PlannerInvariantException("SEMI_MASKER is not chained from a join root");
    }
    List<PropertyExpression> keys;
    SipInfo sipInfo;
    switch (operators.get(current)) {
      case HashJoin join -> {
        keys = join.joinNodeIds();
        sipInfo = join.sipInfo();
      }
      case Intersect intersect -> {
        keys = intersect.keyNodeIds();
        sipInfo = intersect.sipInfo();
      }
      case ScanNodeTable _,
          Extend _,
          RecursiveExtend _,
          PathPropertyProbe _,
          NodeLabelFilter _,
          LogicalOperator.Unwind _,
          Flatten _,
          Filter _,
          Projection _,
          Aggregate _,
          Distinct _,
          OrderBy _,
          MultiplicityReducer _,
          Limit _,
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
          EmptyResult _ ->
          throw new PlannerInvariantException("SEMI_MASKER is not chained from a join root");
    }
    SemiMaskPosition position = sipInfo.position();
    boolean onProbe = below == current + 1;
    if (onProbe != accumulated
        || position != (onProbe ? SemiMaskPosition.ON_PROBE : SemiMaskPosition.ON_BUILD)) {
      throw new PlannerInvariantException(
          "SEMI_MASKER on the "
              + (onProbe ? "probe" : "build")
              + " side of a join with "
              + position);
    }
    if (!keys.contains(masker.key())) {
      throw new PlannerInvariantException(
          "SEMI_MASKER key " + masker.key().uniqueName() + " is not a join node ID");
    }

    List<Integer> result = new ArrayList<>();
    int child = current + 1;
    for (int i = 0; i < operators.get(current).children().size(); i++) {
      boolean opposite = onProbe ? i > 0 : i == 0;
      if (opposite) {
        for (int id = child; id < child + size[child]; id++) {
          if (isTarget(operators.get(id), masker)) {
            result.add(id);
          }
        }
      }
      child += size[child];
    }
    return new Resolution(current, sipInfo, result);
  }

  /** {@code operator} below the flattens factorization appended above a SIP root. */
  static LogicalOperator belowFlattens(LogicalOperator operator) {
    LogicalOperator current = operator;
    while (current instanceof Flatten flatten) {
      current = flatten.child();
    }
    return current;
  }

  /**
   * Whether {@code operator} is a target kind of {@code masker}: a plain node scan of its key node,
   * an extension to its key node over a relationship it names, or a recursive extension bound to or
   * ending at its key node. Says nothing about the operator's side of the owning join.
   */
  public static boolean isTarget(LogicalOperator operator, SemiMasker masker) {
    return switch (masker.targetType()) {
      case SCAN_NODE ->
          operator instanceof ScanNodeTable scan
              && scan.scanType() == ScanNodeTableType.SCAN
              && scan.node().internalId().equals(masker.key());
      case EXTEND_NBR_NODE ->
          operator instanceof Extend extend
              && extend.nbrNode().internalId().equals(masker.key())
              && masker.targetRelNames().contains(extend.rel().uniqueName());
      case RECURSIVE_EXTEND_INPUT_NODE ->
          operator instanceof RecursiveExtend extend
              && extend.boundNode().internalId().equals(masker.key());
      case RECURSIVE_EXTEND_OUTPUT_NODE ->
          operator instanceof RecursiveExtend extend
              && extend.nbrNode().internalId().equals(masker.key());
      case RECURSIVE_EXTEND_PATH_NODE, GDS_GRAPH_NODE -> false;
    };
  }

  private static void preorder(LogicalOperator operator, List<LogicalOperator> out) {
    out.add(operator);
    for (LogicalOperator child : operator.children()) {
      preorder(child, out);
    }
  }

  /** Fills the parent and subtree size of every pre-order position; returns the next position. */
  private static int index(
      LogicalOperator operator, int id, int parentId, int[] parent, int[] size) {
    parent[id] = parentId;
    int next = id + 1;
    for (LogicalOperator child : operator.children()) {
      next = index(child, next, id, parent, size);
    }
    size[id] = next - id;
    return next;
  }
}
