package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.CardinalityEstimator;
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
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Union;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Unwind;
import io.github.semyonsinchenko.ladybug4j.planner.plan.Schema;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.OptionalDouble;

/**
 * The join-order cost profile of the opt-in rule {@code BatchAndByteJoinCost}: a plan costs the
 * estimated nanoseconds of its extensions, joins and intersections, from per-batch, per-row and
 * per-byte constants, instead of native's sum of cardinalities.
 *
 * <p>Rows come from the estimator's rows twin ({@link CardinalityEstimator#rows}): final-mode
 * cardinalities, where every extension multiplies its rate, with planning's recursive-extension
 * estimate and non-native selectivities for {@code IS NOT NULL} and {@code <>}. Planning
 * cardinalities keep a chain of flat extensions at its input cardinality, which hides the work this
 * model exists to count. A group's tuples are the rows divided by the multipliers of the unflat
 * groups that hold none of the keys in question.
 *
 * <ul>
 *   <li>an extension runs about one batch per bound tuple, fewer for short lists (bound nodes share
 *       a batch: three below {@value #SHORT_LIST} neighbours each, two below {@value
 *       #MEDIUM_LIST}), plus one per {@value #BATCH_ROWS} neighbours, and reads and emits every
 *       neighbour;
 *   <li>a hash-join probe reads one key vector per probe tuple of its other groups, emits one batch
 *       per match when the build side carries columns beyond its keys, and copies those columns per
 *       match; its build stores one entry per build key tuple;
 *   <li>below an inner join whose build would mask its probe (the semi-mask optimizer's condition),
 *       a probe pipeline rooted at a scan of the key's node, or at a recursive extend whose output
 *       node is the key, costs only the build's share of that node domain; the search of a
 *       recursive extend keeps its full cost;
 *   <li>an intersection runs one batch per probe tuple and builds a table per relationship side;
 *   <li>scans, filters, projections and sinks cost nothing, as in native's formulas.
 * </ul>
 *
 * <p>The constants are medians of per-batch, per-row and per-byte operator time measured on AWS
 * c7i, SF1, interpreted, 1 worker; the list-packing thresholds are fitted to exact extension batch
 * counters at SF1. On exact counters the same form ranked forced-plan pairs in their measured
 * order; on estimates it does not reliably (the change design records the table), which is why the
 * profile is opt-in. The cost is a time estimate in nanoseconds, saturated at {@link
 * Long#MAX_VALUE}. Costs attached to the final plan stay native's (see {@code EstimateAttach}).
 *
 * <p>Lifetime: confined to one optimization, like its estimator.
 */
public final class BatchByteCostModel implements JoinOrderCostModel {

  /** Rows of one vector; an unflat group of more rows spans several batches. */
  static final int BATCH_ROWS = 2048;

  /** An extension's fixed cost per output batch, in nanoseconds. */
  static final double EXTEND_PER_BATCH = 605;

  /** Average neighbours per bound node below which about three bound nodes share a batch. */
  static final double SHORT_LIST = 2;

  /** Average neighbours per bound node below which about two bound nodes share a batch. */
  static final double MEDIUM_LIST = 8;

  /** An extension's cost per neighbour read and per neighbour emitted. */
  static final double EXTEND_PER_ROW = 31;

  /** A probe's (or an intersection's) fixed cost per output batch. */
  static final double PROBE_PER_BATCH = 423;

  /** A probe's cost per probe tuple, per match, and per eight payload bytes copied. */
  static final double PROBE_PER_ROW = 41;

  /** A build's cost per byte of its hash table. */
  static final double BUILD_PER_BYTE = 2.5;

  /** A hash-table entry's bytes besides its keys and payload: hash, chain link and directory. */
  static final int ENTRY_OVERHEAD_BYTES = 48;

  /** The assumed width of a variable-width value (offset plus a short string) in a table entry. */
  static final int VARIABLE_WIDTH_BYTES = 24;

  private final CardinalityEstimator estimator;
  private final Map<LogicalOperator, Double> costs = new IdentityHashMap<>();

  public BatchByteCostModel(CardinalityEstimator estimator) {
    this.estimator = Objects.requireNonNull(estimator, "estimator");
    if (estimator.mode() != CardinalityEstimator.Mode.PLANNING) {
      throw new IllegalArgumentException("join order is costed with planning estimates");
    }
  }

  @Override
  public long cost(LogicalOperator plan) {
    return saturate(nanos(plan));
  }

  @Override
  public long cardinality(LogicalOperator plan) {
    return estimator.nativeTuples(plan);
  }

  @Override
  public long hashJoinCandidateCost(
      LogicalOperator probe, LogicalOperator build, List<PropertyExpression> keys) {
    double output = estimator.hashJoinRows(probe, build, keys);
    double share = maskedShare(probe, build, keys);
    return saturate(
        pipelineNanos(probe, share)
            + nanos(build)
            + probeNanos(probe, build, keys, output, true, share)
            + buildNanos(build, keys, payloadWidth(build, probe.schema())));
  }

  @Override
  public OptionalDouble extendFanoutUncertainty(Extend extend) {
    return estimator.extendFanoutUncertainty(extend);
  }

  /**
   * The estimated nanoseconds of {@code plan}'s subtree. Below an inner hash join whose build the
   * semi-mask optimizer would let mask its probe side (a build with a filter or index scan, or one
   * {@code SIP_RATIO} times smaller than the probe), the operators of the probe pipeline cost only
   * their masked share; the builds of joins inside that pipeline run in pipelines of their own,
   * which the mask does not reach, so they keep their full cost.
   */
  public double nanos(LogicalOperator plan) {
    Double cached = costs.get(plan);
    if (cached != null) {
      return cached;
    }
    double total = pipelineNanos(plan, 1);
    costs.put(plan, total);
    return total;
  }

  /**
   * The nanoseconds of {@code plan}'s subtree when the operators of the pipeline it ends, the chain
   * of first children and join probe sides, run for {@code share} of their rows. A hash join of
   * that chain costs its probe at the share and its build, a pipeline of its own, in full; its own
   * semi mask multiplies the share of the probe side below it.
   */
  private double pipelineNanos(LogicalOperator plan, double share) {
    if (plan instanceof HashJoin join) {
      double inner = share * maskedShare(join);
      // A mask on a recursive extend's output node filters the rows the search emits, not the
      // search: the join that runs it keeps its full cost, the operators above it the share.
      double probeShare = recursiveProbe(join) ? 1 : share;
      return probeShare * joinProbeNanos(join)
          + joinBuildNanos(join)
          + nanos(join.build())
          + pipelineNanos(join.probe(), inner);
    }
    double total = share * own(plan);
    if (plan instanceof Intersect intersect) {
      total += intersectBuildNanos(intersect);
    }
    List<LogicalOperator> children = plan.children();
    for (int i = 0; i < children.size(); i++) {
      // Only the first child continues this pipeline; an intersection's or cross product's other
      // inputs are built by pipelines of their own.
      total += i == 0 ? pipelineNanos(children.get(i), share) : nanos(children.get(i));
    }
    return total;
  }

  /**
   * The share of {@code join}'s probe side a build-to-probe semi mask keeps: the build's key tuples
   * over the key's node domain, the smallest over the keys; one where no mask applies.
   */
  private double maskedShare(HashJoin join) {
    if (join.joinType() != JoinType.INNER) {
      return 1;
    }
    return maskedShare(join.probe(), join.build(), join.joinNodeIds());
  }

  /** {@link #maskedShare(HashJoin)} of an inner join of {@code probe} and {@code build}. */
  private double maskedShare(
      LogicalOperator probe, LogicalOperator build, List<PropertyExpression> keys) {
    if (probe instanceof RecursiveExtend) {
      return 1;
    }
    double probeTuples = tuples(probe, keys);
    double buildTuples = tuples(build, keys);
    if (!HashJoinSipOptimizer.containsFilterOrIndexScan(build)
        && !(probeTuples / CardinalityEstimator.SIP_RATIO > buildTuples)) {
      return 1;
    }
    String masked = HashJoinSipOptimizer.pipelineMaskedNode(probe);
    double share = 1;
    for (PropertyExpression key : keys) {
      if (key.uniqueName().equals(masked)) {
        share = Math.min(share, buildTuples / Math.max(1, estimator.nodeDomain(key)));
      }
    }
    return share;
  }

  /** The estimated nanoseconds of {@code operator} alone. */
  private double own(LogicalOperator operator) {
    return switch (operator) {
      case Extend extend -> extendNanos(extend);
      // A join's own cost is split into its probe and its build by pipelineNanos.
      case HashJoin _ -> 0;
      case Intersect intersect -> intersectNanos(intersect);
      case CrossProduct cross ->
          PROBE_PER_ROW
              * ((double) estimator.rows(cross.probe())
                  + estimator.rows(cross.build())
                  + estimator.rows(cross));
      // One lookup per flat outer row, about one extension batch each.
      case QueryPrimaryKeyLookup lookup -> EXTEND_PER_BATCH * estimator.rows(lookup);
      case ScanNodeTable _,
          Filter _,
          Flatten _,
          Unwind _,
          RecursiveExtend _,
          PathPropertyProbe _,
          Union _,
          Aggregate _,
          Limit _,
          CountRelTable _,
          CountExtendChain _,
          CountAntiEdgeChain _,
          DummyScan _,
          TableFunctionCall _,
          ExpressionsScan _,
          EmptyResult _,
          NodeLabelFilter _,
          Projection _,
          Distinct _,
          OrderBy _,
          MultiplicityReducer _,
          SemiMasker _,
          Accumulate _ ->
          0;
    };
  }

  /**
   * One batch per few bound tuples, each neighbour read and emitted once. Short lists share a batch
   * (bound nodes batched through flat extensions): exact counters at SF1 ran about three bound
   * nodes per batch below two neighbours each, two below eight, and one per bound node for longer
   * lists, plus one batch per {@value #BATCH_ROWS} neighbours.
   */
  private double extendNanos(Extend extend) {
    double bound = tuples(extend.child(), List.of(extend.boundNode().internalId()));
    double neighbours = tuples(extend, List.of(extend.nbrNode().internalId()));
    double degree = neighbours / Math.max(1, bound);
    double perBatch = degree < SHORT_LIST ? 3 : degree < MEDIUM_LIST ? 2 : 1;
    double batches = bound / perBatch + Math.ceil(neighbours / BATCH_ROWS);
    return EXTEND_PER_BATCH * batches + EXTEND_PER_ROW * 2 * neighbours;
  }

  /** The probe part of {@code join}: its probe pipeline's work, at the probe's full rows. */
  private double joinProbeNanos(HashJoin join) {
    List<PropertyExpression> keys = join.joinNodeIds();
    LogicalOperator probe = join.probe();
    while (probe instanceof Flatten flatten) {
      probe = flatten.child();
    }
    if (probe instanceof RecursiveExtend) {
      // One recursive search per build tuple, each emitting its share of the paths; the rows of
      // a recursive extension are only known in planning, from the build side.
      return EXTEND_PER_BATCH * tuples(join.build(), keys)
          + EXTEND_PER_ROW * estimator.cardinality(join);
    }
    boolean withPayload =
        switch (join.joinType()) {
          case INNER, LEFT -> true;
          // Existence and counts read no build column.
          case MARK, COUNT -> false;
        };
    double output = withPayload ? tuples(join, keys) : tuples(probe, keys);
    return probeNanos(probe, join.build(), keys, output, withPayload, maskedShare(join));
  }

  private static boolean recursiveProbe(HashJoin join) {
    LogicalOperator probe = join.probe();
    while (probe instanceof Flatten flatten) {
      probe = flatten.child();
    }
    return probe instanceof RecursiveExtend;
  }

  /** The build part of {@code join}: its hash table, built by a pipeline of its own. */
  private double joinBuildNanos(HashJoin join) {
    LogicalOperator probe = join.probe();
    while (probe instanceof Flatten flatten) {
      probe = flatten.child();
    }
    return buildNanos(join.build(), join.joinNodeIds(), payloadWidth(join.build(), probe.schema()));
  }

  /**
   * A probe reads one key vector per probe tuple of its other groups (an unflat key group is probed
   * whole) and emits one batch per match when the build carries columns beyond its keys; it hashes
   * every key and copies the payload per match.
   */
  private double probeNanos(
      LogicalOperator probe,
      LogicalOperator build,
      List<PropertyExpression> keys,
      double output,
      boolean withPayload,
      double maskedShare) {
    double keysProbed = maskedShare * tuples(probe, keys);
    double vectors = maskedShare * tuples(probe, List.of());
    int payload = withPayload ? payloadWidth(build, probe.schema()) : 0;
    double batches = payload > 0 ? Math.max(vectors, output) : vectors;
    return PROBE_PER_BATCH * batches + PROBE_PER_ROW * (keysProbed + output + output * payload / 8);
  }

  /** One table entry per build key tuple, unflat payload groups stored as lists. */
  private double buildNanos(LogicalOperator build, List<PropertyExpression> keys, int payload) {
    return BUILD_PER_BYTE
        * tuples(build, keys)
        * (ENTRY_OVERHEAD_BYTES
            + (double) Types.PhysicalTypeId.INTERNAL_ID.width() * keys.size()
            + payload);
  }

  /** An intersection's probe work: one batch per probe tuple, its keys and its output. */
  private double intersectNanos(Intersect intersect) {
    double tuples = tuples(intersect.probe(), intersect.keyNodeIds());
    double output = estimator.rows(intersect);
    return PROBE_PER_BATCH * tuples + PROBE_PER_ROW * (tuples + output);
  }

  /** An intersection's tables, one per relationship side, each built by a pipeline of its own. */
  private double intersectBuildNanos(Intersect intersect) {
    double builds = 0;
    for (LogicalOperator build : intersect.builds()) {
      builds +=
          BUILD_PER_BYTE
              * estimator.rows(build)
              * (ENTRY_OVERHEAD_BYTES + 2.0 * Types.PhysicalTypeId.INTERNAL_ID.width());
    }
    return builds;
  }

  /**
   * The tuples of {@code plan} once the groups of {@code flattened} are flat: its rows with every
   * group flat, divided by the planning size of each other unflat group, which stays one vector per
   * tuple.
   */
  private double tuples(LogicalOperator plan, List<? extends BoundExpression> flattened) {
    Schema schema = plan.schema();
    double tuples = estimator.rows(plan);
    for (int pos : schema.groupsInScope()) {
      if (schema.group(pos).flat() || holdsAny(schema, pos, flattened)) {
        continue;
      }
      tuples /= Math.max(1, estimator.groupMultiplier(plan, pos));
    }
    return tuples;
  }

  private static boolean holdsAny(
      Schema schema, int pos, List<? extends BoundExpression> expressions) {
    for (BoundExpression expression : expressions) {
      if (schema.groupPos(expression) == pos) {
        return true;
      }
    }
    return false;
  }

  /** The bytes per entry of {@code build}'s columns that {@code probe} does not have. */
  static int payloadWidth(LogicalOperator build, Schema probe) {
    int width = 0;
    for (BoundExpression expression : build.schema().expressionsInScope()) {
      if (probe.inScope(expression)) {
        continue;
      }
      int fixed = expression.type().physicalType().width();
      width += fixed == Types.VARIABLE ? VARIABLE_WIDTH_BYTES : fixed;
    }
    return width;
  }

  private static long saturate(double nanos) {
    return nanos >= Long.MAX_VALUE ? Long.MAX_VALUE : Math.max(0, (long) nanos);
  }
}
