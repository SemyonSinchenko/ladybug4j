package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyInfo;
import io.github.semyonsinchenko.ladybug4j.planner.AccumulateType;
import io.github.semyonsinchenko.ladybug4j.planner.JoinType;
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
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.SemiMasker;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import io.github.semyonsinchenko.ladybug4j.planner.ScanNodeTableType;
import io.github.semyonsinchenko.ladybug4j.planner.SemiMaskKeyType;
import io.github.semyonsinchenko.ladybug4j.planner.SemiMaskPosition;
import io.github.semyonsinchenko.ladybug4j.planner.SemiMaskTargetType;
import io.github.semyonsinchenko.ladybug4j.planner.SipInfo;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/**
 * Native {@code HashJoinSIPOptimizer} for hash joins and intersections (design D5), bottom-up.
 *
 * <p>An inner hash join not marked {@code PROHIBIT} first tries build-to-probe SIP: when its build
 * side holds a filter or an index scan, or the probe cardinality divided by {@code SIP_RATIO}
 * exceeds the build's, semi maskers on the build root mask the probe side's plain scans of each key
 * node and the extensions whose neighbour is that node. Otherwise, unless the join is {@code
 * PROHIBIT_PROBE_TO_BUILD}, it tries probe-to-build: when the probe is not accumulated and holds a
 * filter, an index scan, or an extension, or is a node scan, and its cardinality is below the
 * build's, maskers on an accumulated probe mask the build side's scans and the extensions whose
 * cardinality reaches {@code MIN_EXTEND_OUTPUT_FOR_PROBE_TO_BUILD_SIP}. An intersection gets only
 * probe-to-build node-scan masks. Cardinalities are planner estimates of the current plan's
 * factorization reconstruction; without usable statistics only the structural build-to-probe rule
 * applies. The probe-to-build limit variant is not implemented (stage-14 correction).
 *
 * <p>Mask targets are derived from plan structure ({@link
 * io.github.semyonsinchenko.ladybug4j.planner.SemiMaskTargets}): every plain scan of the key node
 * and every extension to it in the opposite subtree that the masker names by relationship.
 */
final class HashJoinSipOptimizer extends NativePass {

  /** Native {@code MIN_EXTEND_OUTPUT_FOR_PROBE_TO_BUILD_SIP}. */
  static final long MIN_EXTEND_OUTPUT_FOR_PROBE_TO_BUILD_SIP = 10000;

  @Override
  public String nativeName() {
    return "HashJoinSIPOptimizer";
  }

  @Override
  public Status status() {
    return Status.PARTIAL;
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, PassContext context) {
    return PlanRewrites.transformUp(
        root,
        operator ->
            switch (operator) {
              case HashJoin join -> hashJoin(join, context);
              case Intersect intersect -> intersect(intersect, context);
              case ScanNodeTable _,
                  Extend _,
                  NodeLabelFilter _,
                  Flatten _,
                  Filter _,
                  Projection _,
                  Aggregate _,
                  Distinct _,
                  OrderBy _,
                  MultiplicityReducer _,
                  Limit _,
                  CrossProduct _,
                  SemiMasker _,
                  Accumulate _,
                  CountRelTable _,
                  DummyScan _,
                  EmptyResult _ ->
                  operator;
            });
  }

  private static LogicalOperator hashJoin(HashJoin join, PassContext context) {
    String what = Describe.operator(join);
    if (join.joinType() != JoinType.INNER) {
      context.reason(what + ": SIP declined, " + join.joinType() + " join");
      return join;
    }
    if (join.sipInfo().position() == SemiMaskPosition.PROHIBIT) {
      context.reason(what + ": SIP declined, PROHIBIT");
      return join;
    }
    CardinalityEstimator estimator = context.planningEstimator().orElse(null);
    long probeCardinality = estimator == null ? -1 : estimator.planningCardinality(join.probe());
    long buildCardinality = estimator == null ? -1 : estimator.planningCardinality(join.build());

    boolean buildQualified = containsFilterOrIndexScan(join.build());
    boolean buildSmall =
        estimator != null && probeCardinality / CardinalityEstimator.SIP_RATIO > buildCardinality;
    if (buildQualified || buildSmall) {
      LogicalOperator build = join.build();
      for (PropertyExpression key : join.joinNodeIds()) {
        build = masked(key, build, join.probe(), false, estimator);
      }
      if (build != join.build()) {
        context.reason(
            what
                + ": BUILD_TO_PROBE, "
                + (buildQualified ? "the build side filters" : "the build side is small"));
        return new HashJoin(
            join.joinNodeIds(),
            join.joinType(),
            SipInfo.BUILD_TO_PROBE,
            join.probe(),
            build,
            join.alternatives(),
            null);
      }
      context.reason(what + ": build-to-probe SIP declined, no target on the probe side");
    }
    if (join.sipInfo().position() == SemiMaskPosition.PROHIBIT_PROBE_TO_BUILD) {
      context.reason(what + ": probe-to-build SIP declined, PROHIBIT_PROBE_TO_BUILD");
      return join;
    }
    if (!probeQualified(join.probe())) {
      context.reason(what + ": probe-to-build SIP declined, the probe side is not selective");
      return join;
    }
    if (estimator == null) {
      context.reason(what + ": probe-to-build SIP declined, " + context.statisticsState());
      return join;
    }
    if (probeCardinality >= buildCardinality) {
      context.reason(
          what
              + ": probe-to-build SIP declined, probe "
              + probeCardinality
              + " is not below build "
              + buildCardinality);
      return join;
    }
    LogicalOperator probe = join.probe();
    for (PropertyExpression key : join.joinNodeIds()) {
      probe = masked(key, probe, join.build(), true, estimator);
    }
    if (probe == join.probe()) {
      context.reason(what + ": probe-to-build SIP declined, no target on the build side");
      return join;
    }
    context.reason(
        what + ": PROBE_TO_BUILD, probe " + probeCardinality + " < build " + buildCardinality);
    return new HashJoin(
        join.joinNodeIds(),
        join.joinType(),
        SipInfo.PROBE_TO_BUILD,
        new Accumulate(AccumulateType.REGULAR, probe),
        join.build(),
        join.alternatives(),
        null);
  }

  private static LogicalOperator intersect(Intersect intersect, PassContext context) {
    String what = Describe.operator(intersect);
    SemiMaskPosition position = intersect.sipInfo().position();
    if (position == SemiMaskPosition.PROHIBIT
        || position == SemiMaskPosition.PROHIBIT_PROBE_TO_BUILD) {
      context.reason(what + ": SIP declined, " + position);
      return intersect;
    }
    if (!probeQualified(intersect.probe())) {
      context.reason(what + ": SIP declined, the probe side is not selective");
      return intersect;
    }
    LogicalOperator probe = intersect.probe();
    for (PropertyExpression key : intersect.keyNodeIds()) {
      List<Long> tables = null;
      for (LogicalOperator build : intersect.builds()) {
        List<Long> found = scanTables(key, build);
        if (found != null) {
          tables = found;
          break;
        }
      }
      if (tables != null) {
        probe =
            new SemiMasker(SemiMaskKeyType.NODE, SemiMaskTargetType.SCAN_NODE, key, tables, probe);
      }
    }
    if (probe == intersect.probe()) {
      context.reason(what + ": SIP declined, no build-side scan of a key node");
      return intersect;
    }
    context.reason(what + ": PROBE_TO_BUILD node-scan masks");
    return new Intersect(
        intersect.intersectNodeId(),
        intersect.keyNodeIds(),
        SipInfo.PROBE_TO_BUILD,
        new Accumulate(AccumulateType.REGULAR, probe),
        intersect.builds(),
        null);
  }

  /**
   * Native {@code tryApplySemiMask}: {@code from} under one masker per target kind for {@code key},
   * or {@code from} itself when {@code to} holds no target. For probe-to-build masks, extensions
   * whose planner cardinality is below the native threshold are dropped from the targets, as native
   * {@code tryApplySemiMask} erases them from its candidates.
   */
  private static LogicalOperator masked(
      PropertyExpression key,
      LogicalOperator from,
      LogicalOperator to,
      boolean probeToBuild,
      CardinalityEstimator estimator) {
    LogicalOperator result = from;
    List<Long> scanTables = scanTables(key, to);
    if (scanTables != null) {
      result =
          new SemiMasker(
              SemiMaskKeyType.NODE, SemiMaskTargetType.SCAN_NODE, key, scanTables, result);
    }
    List<Extend> extensions = new ArrayList<>();
    collectExtensions(key, to, extensions);
    if (probeToBuild) {
      extensions.removeIf(
          extend ->
              estimator.planningCardinality(extend) < MIN_EXTEND_OUTPUT_FOR_PROBE_TO_BUILD_SIP);
    }
    List<Long> extendTables = sameNeighbourTables(extensions);
    if (extendTables != null) {
      List<String> relNames = new ArrayList<>();
      for (Extend extend : extensions) {
        relNames.add(extend.rel().uniqueName());
      }
      result = new SemiMasker(SemiMaskKeyType.NODE, key, extendTables, relNames, result);
    }
    return result;
  }

  /** The table IDs of the first plain scan of {@code key}'s node in {@code root}, or null. */
  private static List<Long> scanTables(PropertyExpression key, LogicalOperator root) {
    if (root instanceof ScanNodeTable scan
        && scan.scanType() == ScanNodeTableType.SCAN
        && scan.node().internalId().equals(key)) {
      return scan.tableIds();
    }
    for (LogicalOperator child : root.children()) {
      List<Long> found = scanTables(key, child);
      if (found != null) {
        return found;
      }
    }
    return null;
  }

  private static void collectExtensions(
      PropertyExpression key, LogicalOperator root, List<Extend> out) {
    if (root instanceof Extend extend && extend.nbrNode().internalId().equals(key)) {
      out.add(extend);
    }
    for (LogicalOperator child : root.children()) {
      collectExtensions(key, child, out);
    }
  }

  /** Native {@code sanityCheckExtendCandidates}: every target reads the same neighbour tables. */
  private static List<Long> sameNeighbourTables(List<Extend> extensions) {
    if (extensions.isEmpty()) {
      return null;
    }
    TreeSet<Long> first = neighbourTables(extensions.getFirst());
    for (Extend extend : extensions) {
      if (!neighbourTables(extend).equals(first)) {
        return null;
      }
    }
    return List.copyOf(first);
  }

  private static TreeSet<Long> neighbourTables(Extend extend) {
    TreeSet<Long> tables = new TreeSet<>();
    for (PropertyInfo info : extend.nbrNode().internalId().infos()) {
      tables.add(info.tableId());
    }
    return tables;
  }

  /** Native {@code subPlanContainsFilter}: a filter or an index scan in the subtree. */
  private static boolean containsFilterOrIndexScan(LogicalOperator root) {
    if (root instanceof Filter
        || (root instanceof ScanNodeTable scan && scan.scanType() != ScanNodeTableType.SCAN)) {
      return true;
    }
    for (LogicalOperator child : root.children()) {
      if (containsFilterOrIndexScan(child)) {
        return true;
      }
    }
    return false;
  }

  private static boolean containsExtend(LogicalOperator root) {
    if (root instanceof Extend) {
      return true;
    }
    for (LogicalOperator child : root.children()) {
      if (containsExtend(child)) {
        return true;
      }
    }
    return false;
  }

  /** Native {@code isProbeSideQualified}. */
  private static boolean probeQualified(LogicalOperator probe) {
    if (probe instanceof Accumulate) {
      return false;
    }
    return containsFilterOrIndexScan(probe)
        || containsExtend(probe)
        || probe instanceof ScanNodeTable;
  }
}
