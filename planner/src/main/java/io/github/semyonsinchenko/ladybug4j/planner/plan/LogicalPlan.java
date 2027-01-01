package io.github.semyonsinchenko.ladybug4j.planner.plan;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatementResult;
import io.github.semyonsinchenko.ladybug4j.planner.PlannerInvariantException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;

/**
 * Native {@code planner::LogicalPlan}: the operator tree of one bound statement, the result columns
 * its root produces in order, and an optional side table of estimates.
 *
 * <p>Every operator position has a stable operator ID, its pre-order index: root = 0, probe
 * subtrees before build subtrees. IDs depend only on structure; one operator object may occupy
 * several positions, because plans share subtrees. Equality and hash code cover the root and the
 * result only, never the estimates.
 *
 * <p>Lifetime: immutable plan state ({@code IMMUTABLE_PLAN}); safe to share between threads.
 */
public final class LogicalPlan {

  private final LogicalOperator root;
  private final BoundStatementResult result;
  private final List<LogicalOperator> operators;
  private final Map<LogicalOperator, int[]> positions;
  private final PlanEstimates estimates;
  // The estimated pass fraction of each filter directly above a scan, by identity,
  // which orders the scan's predicate stages. Empty when the plan was not optimized with
  // statistics.
  private final Map<LogicalOperator, PassEstimate> passEstimates;

  /**
   * The estimated fraction of rows a filter's conjunct keeps, by native's selectivity formulas.
   * Ordered comparisons of one column against literals form one range group: they share {@code
   * rangeGroup} (-1 for none) and the fraction of their intersection. {@code fromStatistics} is
   * false when the fraction is a default selectivity rather than one the statistics give.
   */
  public record PassEstimate(double passFraction, int rangeGroup, boolean fromStatistics) {}

  public LogicalPlan(LogicalOperator root, BoundStatementResult result) {
    this(root, result, null, Map.of());
  }

  private LogicalPlan(
      LogicalOperator root,
      BoundStatementResult result,
      PlanEstimates estimates,
      Map<LogicalOperator, PassEstimate> passEstimates) {
    this.root = Objects.requireNonNull(root, "root");
    this.result = Objects.requireNonNull(result, "result");
    List<LogicalOperator> preOrder = new ArrayList<>();
    collect(root, preOrder);
    this.operators = List.copyOf(preOrder);
    Map<LogicalOperator, int[]> byObject = new IdentityHashMap<>();
    for (int id = 0; id < preOrder.size(); id++) {
      int[] previous = byObject.get(preOrder.get(id));
      int[] next = previous == null ? new int[1] : Arrays.copyOf(previous, previous.length + 1);
      next[next.length - 1] = id;
      byObject.put(preOrder.get(id), next);
    }
    this.positions = byObject;
    this.estimates = estimates;
    this.passEstimates = passEstimates;
  }

  private static void collect(LogicalOperator operator, List<LogicalOperator> out) {
    out.add(operator);
    for (LogicalOperator child : operator.children()) {
      collect(child, out);
    }
  }

  public LogicalOperator root() {
    return root;
  }

  public BoundStatementResult result() {
    return result;
  }

  /** Every operator position in pre-order; an operator's index is its operator ID. */
  public List<LogicalOperator> operators() {
    return operators;
  }

  /** The operator at {@code id}. */
  public LogicalOperator operator(int id) {
    if (id < 0 || id >= operators.size()) {
      throw new PlannerInvariantException(
          "no operator #" + id + " in a plan of " + operators.size());
    }
    return operators.get(id);
  }

  /**
   * The ID of {@code operator}, which must occupy exactly one position of this plan.
   *
   * @throws PlannerInvariantException for an operator that is not in the plan or that occupies
   *     several positions, naming them
   */
  public int operatorId(LogicalOperator operator) {
    int[] ids = positions.get(operator);
    if (ids == null) {
      throw new PlannerInvariantException(operator.type() + " is not an operator of this plan");
    }
    if (ids.length > 1) {
      throw new PlannerInvariantException(
          operator.type() + " occupies several positions " + Arrays.toString(ids));
    }
    return ids[0];
  }

  /**
   * The estimated cardinality of {@code operator}, or {@code -1} when this plan has no estimates or
   * the operator does not occupy exactly one position of it.
   */
  public long estimatedCardinality(LogicalOperator operator) {
    int[] ids = positions.get(operator);
    if (estimates == null || ids == null || ids.length != 1) {
      return -1;
    }
    return estimates.cardinality(ids[0]);
  }

  /** The estimates attached to this plan instance, if any. */
  public Optional<PlanEstimates> estimates() {
    return Optional.ofNullable(estimates);
  }

  /**
   * This plan with {@code estimates} attached; the root and result are the same objects.
   *
   * @throws PlannerInvariantException when the table is sized for a different plan
   */
  public LogicalPlan withEstimates(PlanEstimates estimates) {
    if (estimates.size() != operators.size()) {
      throw new PlannerInvariantException(
          "estimates for " + estimates.size() + " operators on a plan of " + operators.size());
    }
    return new LogicalPlan(root, result, estimates, passEstimates);
  }

  /** The pass estimate of {@code filter}, a filter of this plan, if the optimizer attached one. */
  public Optional<PassEstimate> passEstimate(LogicalOperator.Filter filter) {
    return Optional.ofNullable(passEstimates.get(filter));
  }

  /** This plan with the pass estimates of its filters, keyed by operator identity, attached. */
  public LogicalPlan withPassEstimates(Map<LogicalOperator.Filter, PassEstimate> estimates) {
    Map<LogicalOperator, PassEstimate> byIdentity = new IdentityHashMap<>();
    for (Map.Entry<LogicalOperator.Filter, PassEstimate> entry : estimates.entrySet()) {
      if (!positions.containsKey(entry.getKey())) {
        throw new PlannerInvariantException("a pass estimate for a filter outside the plan");
      }
      byIdentity.put(entry.getKey(), entry.getValue());
    }
    return new LogicalPlan(root, result, this.estimates, byIdentity);
  }

  /**
   * Deterministic explain text: the native {@code LogicalOperator::toString} layout with {@code
   * #id} prefixes, each operator followed by its schema (groups by in-scope unique name), its
   * physical alternatives, and its rewrite fields and estimates when set.
   */
  public String explain() {
    return PlanPrinter.explain(root, estimates);
  }

  /** Native {@code LogicalPlanUtil::encodeJoin}, for example {@code HJ(b._ID){E(b)S(a)}{S(b)}}. */
  public String encodeJoin() {
    return PlanPrinter.encodeJoin(root);
  }

  /** {@link #encodeJoin()} of the plan rooted at {@code root}. */
  public static String encodeJoin(LogicalOperator root) {
    return PlanPrinter.encodeJoin(root);
  }

  @Override
  public boolean equals(Object other) {
    return other instanceof LogicalPlan that
        && root.equals(that.root)
        && result.equals(that.result);
  }

  @Override
  public int hashCode() {
    return 31 * root.hashCode() + result.hashCode();
  }

  @Override
  public String toString() {
    return "LogicalPlan[" + encodeJoin() + "]";
  }
}
