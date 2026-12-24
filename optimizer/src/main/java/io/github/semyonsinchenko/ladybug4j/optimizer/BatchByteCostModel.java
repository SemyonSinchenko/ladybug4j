package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types;
import io.github.semyonsinchenko.ladybug4j.planner.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Accumulate;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Aggregate;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.CountAntiEdgeChain;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.CountExtendChain;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.CountRelTable;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.CrossProduct;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Distinct;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.DummyScan;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.EmptyResult;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.ExpressionsScan;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Flatten;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Intersect;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Limit;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.MultiplicityReducer;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.NodeLabelFilter;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.OrderBy;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.PathPropertyProbe;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Projection;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.QueryPrimaryKeyLookup;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.RecursiveExtend;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.SemiMasker;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.TableFunctionCall;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Union;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Unwind;
import io.github.semyonsinchenko.ladybug4j.planner.Schema;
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
 *       a probe pipeline rooted at a scan of the key's node costs only the build's share of that
 *       node domain;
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
    return estimator.cardinality(plan);
  }

  @Override
  public long hashJoinCandidateCost(
      LogicalOperator probe, LogicalOperator build, List<PropertyExpression> keys) {
    double output = estimator.hashJoinRows(probe, build, keys);
    return saturate(
        nanos(probe)
            + nanos(build)
            + probeNanos(probe, build, keys, output, true, 1)
            + buildNanos(build, keys, payloadWidth(build, probe.schema())));
  }

  @Override
  public OptionalDouble extendFanoutUncertainty(Extend extend) {
    return estimator.extendFanoutUncertainty(extend);
  }

  /**
   * The estimated nanoseconds of {@code plan}'s subtree. Below an inner hash join whose build the
   * semi-mask optimizer would let mask its probe side (a build with a filter or index scan, or one
   * {@code SIP_RATIO} times smaller than the probe), the probe side costs only its masked share.
   */
  public double nanos(LogicalOperator plan) {
    Double cached = costs.get(plan);
    if (cached != null) {
      return cached;
    }
    double total = own(plan);
    if (plan instanceof HashJoin join) {
      total += nanos(join.build()) + maskedShare(join) * nanos(join.probe());
    } else {
      for (LogicalOperator child : plan.children()) {
        total += nanos(child);
      }
    }
    costs.put(plan, total);
    return total;
  }

  /**
   * The share of {@code join}'s probe side a build-to-probe semi mask keeps: the build's key tuples
   * over the key's node domain, the smallest over the keys; one where no mask applies.
   */
  private double maskedShare(HashJoin join) {
    if (join.joinType() != JoinType.INNER || join.probe() instanceof RecursiveExtend) {
      return 1;
    }
    double probeTuples = tuples(join.probe(), join.joinNodeIds());
    double buildTuples = tuples(join.build(), join.joinNodeIds());
    if (!HashJoinSipOptimizer.containsFilterOrIndexScan(join.build())
        && !(probeTuples / CardinalityEstimator.SIP_RATIO > buildTuples)) {
      return 1;
    }
    ScanNodeTable scan = rootScan(join.probe());
    double share = 1;
    for (PropertyExpression key : join.joinNodeIds()) {
      if (scan != null && scan.node().internalId().uniqueName().equals(key.uniqueName())) {
        share = Math.min(share, buildTuples / Math.max(1, estimator.nodeDomain(key)));
      }
    }
    return share;
  }

  /**
   * The node scan a pipeline over {@code plan} starts from, through first children and probe sides;
   * a mask on its node prunes every operator above it. A mask on a node an extension reaches only
   * filters that extension's neighbours, so it is not counted.
   */
  private static ScanNodeTable rootScan(LogicalOperator plan) {
    LogicalOperator operator = plan;
    while (!(operator instanceof ScanNodeTable) && !operator.children().isEmpty()) {
      operator = operator.children().getFirst();
    }
    return operator instanceof ScanNodeTable scan ? scan : null;
  }

  /** The estimated nanoseconds of {@code operator} alone. */
  private double own(LogicalOperator operator) {
    return switch (operator) {
      case Extend extend -> extendNanos(extend);
      case HashJoin join -> joinNanos(join);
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

  private double joinNanos(HashJoin join) {
    List<PropertyExpression> keys = join.joinNodeIds();
    LogicalOperator probe = join.probe();
    while (probe instanceof Flatten flatten) {
      probe = flatten.child();
    }
    int payload = payloadWidth(join.build(), probe.schema());
    if (probe instanceof RecursiveExtend) {
      // One recursive search per build tuple, each emitting its share of the paths; the rows of
      // a recursive extension are only known in planning, from the build side.
      return EXTEND_PER_BATCH * tuples(join.build(), keys)
          + EXTEND_PER_ROW * estimator.cardinality(join)
          + buildNanos(join.build(), keys, payload);
    }
    boolean withPayload =
        switch (join.joinType()) {
          case INNER, LEFT -> true;
          // Existence and counts read no build column.
          case MARK, COUNT -> false;
        };
    double output = withPayload ? tuples(join, keys) : tuples(probe, keys);
    return probeNanos(probe, join.build(), keys, output, withPayload, maskedShare(join))
        + buildNanos(join.build(), keys, payload);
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

  private double intersectNanos(Intersect intersect) {
    double tuples = tuples(intersect.probe(), intersect.keyNodeIds());
    double output = estimator.rows(intersect);
    double builds = 0;
    for (LogicalOperator build : intersect.builds()) {
      builds +=
          BUILD_PER_BYTE
              * estimator.rows(build)
              * (ENTRY_OVERHEAD_BYTES + 2.0 * Types.PhysicalTypeId.INTERNAL_ID.width());
    }
    return PROBE_PER_BATCH * tuples + PROBE_PER_ROW * (tuples + output) + builds;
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
