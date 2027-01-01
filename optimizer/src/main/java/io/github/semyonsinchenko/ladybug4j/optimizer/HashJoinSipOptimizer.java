package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.CardinalityEstimator;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.CorrelatedScans;
import io.github.semyonsinchenko.ladybug4j.planner.PlanBuilder;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import io.github.semyonsinchenko.ladybug4j.planner.SemiMaskTargets;
import io.github.semyonsinchenko.ladybug4j.planner.plan.AccumulateType;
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
import io.github.semyonsinchenko.ladybug4j.planner.plan.ScanNodeTableType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskKeyType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskPosition;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskTargetType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipInfo;
import java.util.ArrayList;
import java.util.List;
import java.util.TreeSet;

/**
 * Native {@code HashJoinSIPOptimizer} for hash joins and intersections, bottom-up.
 *
 * <p>An inner hash join not marked {@code PROHIBIT} first tries build-to-probe SIP: when its build
 * side holds a filter or an index scan, or the probe cardinality divided by {@code SIP_RATIO}
 * exceeds the build's, semi maskers on the build root mask the probe side's plain scans of each key
 * node and the extensions whose neighbour is that node. Otherwise, unless the join is {@code
 * PROHIBIT_PROBE_TO_BUILD}, it tries probe-to-build: when the probe is not accumulated and holds a
 * filter, an index scan, an extension or a constant limit, or is a node scan, and its cardinality
 * is below the build's, maskers on an accumulated probe mask the build side's scans and the
 * extensions whose cardinality reaches {@code MIN_EXTEND_OUTPUT_FOR_PROBE_TO_BUILD_SIP}. An
 * intersection gets only probe-to-build node-scan masks; one marked {@code PROHIBIT_PROBE_TO_BUILD}
 * gets build-to-probe masks after every other SIP decision. Cardinalities are planner estimates of
 * the current plan's factorization reconstruction; without usable statistics only the structural
 * build-to-probe rule applies. The probe-to-build limit variant is not implemented.
 *
 * <p>Mask targets are derived from plan structure ({@link
 * io.github.semyonsinchenko.ladybug4j.planner.SemiMaskTargets}): every plain scan of the key node
 * and every extension to it in the opposite subtree that the masker names by relationship. As
 * native {@code tryApplySemiMask}, recursive extends whose bound node is the key node are targeted
 * first as {@code RECURSIVE_EXTEND_INPUT_NODE}, then recursive extends whose neighbour is the key
 * node as {@code RECURSIVE_EXTEND_OUTPUT_NODE}; each kind is exclusive, and the extend's matching
 * mask flag is set, in both directions. A probe side may hold a recursive extend too: the mask only
 * drops build rows no probe row matches, so it keeps a pushed limit's rows.
 */
final class HashJoinSipOptimizer implements OptimizerRule {

  /** Native {@code MIN_EXTEND_OUTPUT_FOR_PROBE_TO_BUILD_SIP}. */
  static final long MIN_EXTEND_OUTPUT_FOR_PROBE_TO_BUILD_SIP = 10000;

  @Override
  public String name() {
    return "HashJoinSIPOptimizer";
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    LogicalOperator result = joinsAndIntersections(root, context);
    return intersectionsBuildToProbe(result, context);
  }

  private static LogicalOperator joinsAndIntersections(LogicalOperator root, RuleContext context) {
    return PlanRewrites.transformUp(
        root,
        operator ->
            switch (operator) {
              case HashJoin join -> hashJoin(join, context);
              case Intersect intersect -> intersect(intersect, context);
              case PathPropertyProbe probe -> pathPropertyProbe(probe, context);
              case ScanNodeTable _,
                  Extend _,
                  LogicalOperator.Unwind _,
                  RecursiveExtend _,
                  NodeLabelFilter _,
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
                  operator;
            });
  }

  /**
   * Native {@code visitPathPropertyProbe}: a path mask over the build sides' plain scans of the
   * recursive node, filled from the nodes on the emitted paths, without a cost check. Beyond
   * native, it also filters the neighbours of the relationship build side's extension.
   */
  private static LogicalOperator pathPropertyProbe(PathPropertyProbe probe, RuleContext context) {
    String what = Describe.operator(probe);
    List<ScanNodeTable> targets = probe.pathMaskTargets();
    if (targets.isEmpty()) {
      context.reason(what + ": path mask declined, no build side scans the recursive node");
      return probe;
    }
    TreeSet<Long> tables = new TreeSet<>();
    for (ScanNodeTable scan : targets) {
      tables.addAll(scan.tableIds());
    }
    context.reason(
        what
            + ": path mask over "
            + tables
            + ", "
            + targets.size()
            + " build scans, "
            + probe.pathMaskExtends().size()
            + " build extensions");
    return probe.withPathMaskTables(List.copyOf(tables));
  }

  private static LogicalOperator hashJoin(HashJoin join, RuleContext context) {
    String what = Describe.operator(join);
    // Native skips an acc hash join: a correlated optional leg or subquery keeps the solver's SIP.
    // Native probe-to-build SIP checks no join type; build-to-probe needs an inner join below.
    if (CorrelatedScans.outerAccumulate(join) != null) {
      context.reason(what + ": SIP declined, correlated leg");
      return join;
    }
    if (join.sipInfo().position() == SemiMaskPosition.PROHIBIT) {
      context.reason(what + ": SIP declined, PROHIBIT");
      return join;
    }
    CardinalityEstimator estimator = context.estimator().orElse(null);
    long probeCardinality = estimator == null ? -1 : estimator.probeCardinality(join);
    long buildCardinality = estimator == null ? -1 : estimator.planningCardinality(join.build());

    boolean buildQualified = containsFilterOrIndexScan(join.build());
    boolean buildSmall =
        estimator != null && probeCardinality / CardinalityEstimator.SIP_RATIO > buildCardinality;
    // Native tryBuildToProbeHJSIP needs an inner join: a left, mark or count join keeps every
    // probe row.
    if (join.joinType() == JoinType.INNER && (buildQualified || buildSmall)) {
      LogicalOperator build = join.build();
      LogicalOperator probe = join.probe();
      for (PropertyExpression key : join.joinNodeIds()) {
        Masked masked = masked(key, build, probe, false, estimator);
        build = masked.from();
        probe = masked.to();
      }
      if (build != join.build() || probe != join.probe()) {
        context.reason(
            what
                + ": BUILD_TO_PROBE, "
                + (buildQualified ? "the build side filters" : "the build side is small"));
        return join.withSides(SipInfo.BUILD_TO_PROBE, probe, build);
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
    LogicalOperator build = join.build();
    for (PropertyExpression key : join.joinNodeIds()) {
      Masked masked = masked(key, probe, build, true, estimator);
      probe = masked.from();
      build = masked.to();
    }
    if (probe == join.probe()) {
      context.reason(what + ": probe-to-build SIP declined, no target on the build side");
      return join;
    }
    context.reason(
        what + ": PROBE_TO_BUILD, probe " + probeCardinality + " < build " + buildCardinality);
    return join.withSides(
        SipInfo.PROBE_TO_BUILD, new Accumulate(AccumulateType.REGULAR, probe), build);
  }

  /**
   * {@link CorrelatedKeyMasks}: an inner hash join without SIP whose probe side, below flattens and
   * a distinct, is the expressions scan of a correlated leg's keys gets the probe-to-build masks
   * the native probe qualification declines; {@code join} itself otherwise. No cardinality test
   * applies: the keys are distinct IDs of the correlated node, so the mask can only narrow the
   * build's scans, and their planning estimates are those of the capped correlated domain on both
   * sides.
   */
  static LogicalOperator maskFromCorrelatedKeys(HashJoin join, RuleContext context) {
    if (join.joinType() != JoinType.INNER
        || join.sipInfo().position() != SemiMaskPosition.NONE
        || CorrelatedScans.outerAccumulate(join) != null) {
      return join;
    }
    LogicalOperator keys = join.probe();
    while (keys instanceof Flatten || keys instanceof Distinct) {
      keys = keys.children().getFirst();
    }
    if (!(keys instanceof ExpressionsScan)) {
      return join;
    }
    String what = Describe.operator(join);
    CardinalityEstimator estimator = context.estimator().orElse(null);
    if (estimator == null) {
      context.reason(what + ": correlated key masks declined, " + context.statisticsState());
      return join;
    }
    LogicalOperator probe = join.probe();
    LogicalOperator build = join.build();
    for (PropertyExpression key : join.joinNodeIds()) {
      Masked masked = masked(key, probe, build, true, estimator);
      probe = masked.from();
      build = masked.to();
    }
    if (probe == join.probe()) {
      context.reason(what + ": correlated key masks declined, no target on the build side");
      return join;
    }
    context.reason(what + ": PROBE_TO_BUILD from the correlated keys");
    return join.withSides(
        SipInfo.PROBE_TO_BUILD, new Accumulate(AccumulateType.REGULAR, probe), build);
  }

  /**
   * {@link CorrelatedKeyMasks} for an intersection: one without SIP whose probe side, below
   * flattens and a distinct, is the expressions scan of a correlated leg's keys masks the builds'
   * plain scans of its key nodes from those keys, as {@link #maskFromCorrelatedKeys} does for a
   * hash join; {@code intersect} itself otherwise. The native probe qualification declines such a
   * probe, so without the rule every build scans its whole correlated table.
   */
  static LogicalOperator maskIntersectFromCorrelatedKeys(Intersect intersect, RuleContext context) {
    if (intersect.sipInfo().position() != SemiMaskPosition.NONE) {
      return intersect;
    }
    LogicalOperator keys = intersect.probe();
    while (keys instanceof Flatten || keys instanceof Distinct) {
      keys = keys.children().getFirst();
    }
    if (!(keys instanceof ExpressionsScan)) {
      return intersect;
    }
    String what = Describe.operator(intersect);
    if (context.estimator().isEmpty()) {
      context.reason(what + ": correlated key masks declined, " + context.statisticsState());
      return intersect;
    }
    Intersect masked = maskedIntersect(intersect);
    if (masked == null) {
      context.reason(what + ": correlated key masks declined, no build-side scan of a key node");
      return intersect;
    }
    context.reason(what + ": PROBE_TO_BUILD from the correlated keys");
    return masked;
  }

  /** Whether the build-to-probe rule applies, ignoring the target side. */
  static boolean buildToProbeQualifies(HashJoin join, RuleContext context) {
    if (join.joinType() != JoinType.INNER) {
      return false;
    }
    if (join.sipInfo().equals(SipInfo.BUILD_TO_PROBE)) {
      return true;
    }
    // PROHIBIT_PROBE_TO_BUILD only rules out the other direction; PROHIBIT rules out SIP.
    if (join.sipInfo().position() != SemiMaskPosition.NONE
        && join.sipInfo().position() != SemiMaskPosition.PROHIBIT_PROBE_TO_BUILD) {
      return false;
    }
    CardinalityEstimator estimator = context.estimator().orElse(null);
    if (containsFilterOrIndexScan(join.build())) {
      return true;
    }
    return estimator != null
        && estimator.probeCardinality(join) / CardinalityEstimator.SIP_RATIO
            > estimator.planningCardinality(join.build());
  }

  /** A semi-mask attempt: the masked side and the target side, whose recursive flags may change. */
  private record Masked(LogicalOperator from, LogicalOperator to) {}

  private static LogicalOperator intersect(Intersect intersect, RuleContext context) {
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
    Intersect masked = maskedIntersect(intersect);
    if (masked == null) {
      context.reason(what + ": SIP declined, no build-side scan of a key node");
      return intersect;
    }
    context.reason(what + ": PROBE_TO_BUILD node-scan masks");
    return masked;
  }

  /**
   * {@code intersect} with a node-scan masker on its probe side per key node that a build scans,
   * targeting the builds' plain scans of that node, or null when no build scans a key node.
   */
  private static Intersect maskedIntersect(Intersect intersect) {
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
      return null;
    }
    return new Intersect(
        intersect.intersectNodeId(),
        intersect.keyNodeIds(),
        SipInfo.PROBE_TO_BUILD,
        new Accumulate(AccumulateType.REGULAR, probe),
        intersect.builds(),
        null);
  }

  /**
   * Native {@code applyIntersectBuildToProbeSIP} of {@code v0.22.1}, after every other SIP
   * decision: bottom-up, each intersection marked {@code PROHIBIT_PROBE_TO_BUILD} puts, on build
   * {@code i}, a node-scan masker keyed by build {@code i}'s key node over the probe side's plain
   * scans of that node not yet masked by any masker in the plan, and becomes {@code
   * BUILD_TO_PROBE}. A masker whose candidates do not share table IDs is skipped, as native {@code
   * sanityCheckCandidates} does.
   *
   * <p>Divergence from native: maskers resolve their targets from plan structure, so one masker
   * covers every plain scan of its key node on the probe side. When native would mask only some of
   * those scans, because others already carry a mask, the build's masker is declined and the trace
   * says so.
   */
  private static LogicalOperator intersectionsBuildToProbe(
      LogicalOperator root, RuleContext context) {
    LogicalOperator current = root;
    int skipped = 0;
    while (true) {
      List<LogicalOperator> operators = new ArrayList<>();
      preorder(current, operators);
      List<Integer> pending = new ArrayList<>();
      postorderIntersections(current, 0, pending);
      if (skipped >= pending.size()) {
        return current;
      }
      int intersectId = pending.get(skipped);
      Intersect intersect = (Intersect) operators.get(intersectId);
      String what = Describe.operator(intersect);
      java.util.Set<Integer> masked = new java.util.HashSet<>();
      for (int id = 0; id < operators.size(); id++) {
        if (operators.get(id) instanceof SemiMasker) {
          masked.addAll(SemiMaskTargets.resolve(current, id));
        }
      }
      int probeStart = intersectId + 1;
      int probeEnd = probeStart + subtreeSize(intersect.probe());
      List<LogicalOperator> builds = new ArrayList<>(intersect.builds());
      boolean applied = false;
      for (int i = 0; i < builds.size(); i++) {
        PropertyExpression key = intersect.keyNodeIds().get(i);
        List<Integer> candidates = new ArrayList<>();
        for (int id = probeStart; id < probeEnd; id++) {
          if (operators.get(id) instanceof ScanNodeTable scan
              && scan.scanType() == ScanNodeTableType.SCAN
              && scan.node().internalId().equals(key)) {
            candidates.add(id);
          }
        }
        List<Integer> unmasked = new ArrayList<>(candidates);
        unmasked.removeAll(masked);
        if (unmasked.isEmpty()) {
          continue;
        }
        if (unmasked.size() != candidates.size()) {
          context.reason(
              what
                  + ": build-to-probe mask of "
                  + key.render()
                  + " declined, some probe scans are already masked");
          continue;
        }
        List<Long> tables = ((ScanNodeTable) operators.get(candidates.getFirst())).tableIds();
        boolean sameTables = true;
        for (int id : candidates) {
          sameTables &= ((ScanNodeTable) operators.get(id)).tableIds().equals(tables);
        }
        if (!sameTables) {
          continue;
        }
        masked.addAll(candidates);
        builds.set(
            i,
            new SemiMasker(
                SemiMaskKeyType.NODE, SemiMaskTargetType.SCAN_NODE, key, tables, builds.get(i)));
        applied = true;
      }
      if (!applied) {
        skipped++;
        continue;
      }
      context.reason(what + ": BUILD_TO_PROBE node-scan masks on the probe side");
      Intersect replacement =
          new Intersect(
              intersect.intersectNodeId(),
              intersect.keyNodeIds(),
              SipInfo.BUILD_TO_PROBE,
              intersect.probe(),
              builds,
              null);
      current = replaceAt(current, intersectId, replacement, new int[] {0});
    }
  }

  private static void preorder(LogicalOperator operator, List<LogicalOperator> out) {
    out.add(operator);
    for (LogicalOperator child : operator.children()) {
      preorder(child, out);
    }
  }

  /** Appends, in post-order, the IDs of intersections marked PROHIBIT_PROBE_TO_BUILD. */
  private static int postorderIntersections(LogicalOperator operator, int id, List<Integer> out) {
    int next = id + 1;
    for (LogicalOperator child : operator.children()) {
      next = postorderIntersections(child, next, out);
    }
    if (operator instanceof Intersect intersect
        && intersect.sipInfo().position() == SemiMaskPosition.PROHIBIT_PROBE_TO_BUILD) {
      out.add(id);
    }
    return next;
  }

  private static int subtreeSize(LogicalOperator operator) {
    int size = 1;
    for (LogicalOperator child : operator.children()) {
      size += subtreeSize(child);
    }
    return size;
  }

  /** {@code operator} with the operator at pre-order position {@code target} replaced. */
  private static LogicalOperator replaceAt(
      LogicalOperator operator, int target, LogicalOperator replacement, int[] next) {
    int id = next[0]++;
    if (id == target) {
      next[0] += subtreeSize(operator) - 1;
      return replacement;
    }
    LogicalOperator result = operator;
    List<LogicalOperator> children = operator.children();
    for (int i = 0; i < children.size(); i++) {
      LogicalOperator child = children.get(i);
      LogicalOperator rewritten = replaceAt(child, target, replacement, next);
      if (rewritten != child) {
        result = PlanRewrites.replaceChild(result, i, rewritten);
      }
    }
    return result;
  }

  /**
   * Native {@code tryApplySemiMask}: {@code from} under the masker for {@code key}'s highest
   * priority target kind, or {@code from} itself when {@code to} holds no target. Recursive input
   * nodes come first, then recursive output nodes, then plain scans and extensions. For
   * probe-to-build masks, extensions whose planner cardinality is below the native threshold are
   * dropped from the targets, as native {@code tryApplySemiMask} erases them from its candidates.
   */
  private static Masked masked(
      PropertyExpression key,
      LogicalOperator from,
      LogicalOperator to,
      boolean probeToBuild,
      CardinalityEstimator estimator) {
    List<RecursiveExtend> inputs = new ArrayList<>();
    collectRecursiveExtends(key, to, true, inputs);
    List<Long> inputTables = recursiveTables(inputs, true);
    if (inputTables != null) {
      return new Masked(
          new SemiMasker(
              SemiMaskKeyType.NODE,
              SemiMaskTargetType.RECURSIVE_EXTEND_INPUT_NODE,
              key,
              inputTables,
              from),
          markRecursive(to, key, true));
    }
    List<RecursiveExtend> outputs = new ArrayList<>();
    collectRecursiveExtends(key, to, false, outputs);
    List<Long> outputTables = recursiveTables(outputs, false);
    if (outputTables != null) {
      return new Masked(
          new SemiMasker(
              SemiMaskKeyType.NODE,
              SemiMaskTargetType.RECURSIVE_EXTEND_OUTPUT_NODE,
              key,
              outputTables,
              from),
          markRecursive(to, key, false));
    }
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
    return new Masked(result, to);
  }

  /**
   * The recursive extends under {@code root} whose bound (input) or neighbour node is {@code key}.
   */
  /**
   * Whether a mask below {@code operator} would change which rows it keeps: a limit or skip, an
   * order-by with a limit (top-k), and a distinct capped at a number of groups keep rows by
   * position, so filtering their input lets later rows take the places of masked ones. The target
   * search stops there. Native {@code HashJoinSIPOptimizer} at {@code v0.22.1} does not: under a
   * {@code WITH ... ORDER BY ... LIMIT} followed by a join, it masks the scan below the top-k and
   * returns other rows. An aggregate, an unlimited distinct or order-by stay transparent: the join
   * key survives them only as a grouping key, so a mask removes whole groups.
   */
  private static boolean keepsRowsByPosition(LogicalOperator operator) {
    if (operator instanceof Limit) {
      return true;
    }
    if (operator instanceof OrderBy orderBy) {
      return orderBy.skip().isPresent() || orderBy.limit().isPresent();
    }
    return operator instanceof Distinct distinct
        && (distinct.skip().isPresent() || distinct.limit().isPresent());
  }

  private static void collectRecursiveExtends(
      PropertyExpression key, LogicalOperator root, boolean input, List<RecursiveExtend> out) {
    if (root instanceof RecursiveExtend extend
        && (input
            ? extend.boundNode().internalId().equals(key)
            : extend.nbrNode().internalId().equals(key))) {
      out.add(extend);
    }
    if (keepsRowsByPosition(root)) {
      return;
    }
    for (LogicalOperator child : root.children()) {
      collectRecursiveExtends(key, child, input, out);
    }
  }

  /** Native {@code sanityCheckCandidates}: every candidate reads the same table IDs, or none. */
  private static List<Long> recursiveTables(List<RecursiveExtend> extends_, boolean input) {
    if (extends_.isEmpty()) {
      return null;
    }
    TreeSet<Long> first =
        new TreeSet<>(
            PlanBuilder.tableIds(
                (input ? extends_.getFirst().boundNode() : extends_.getFirst().nbrNode())
                    .entries()));
    for (RecursiveExtend extend : extends_) {
      TreeSet<Long> tables =
          new TreeSet<>(
              PlanBuilder.tableIds((input ? extend.boundNode() : extend.nbrNode()).entries()));
      if (!tables.equals(first)) {
        return null;
      }
    }
    return List.copyOf(first);
  }

  /** {@code root} with the recursive extends at {@code key} marked for the applied mask. */
  private static LogicalOperator markRecursive(
      LogicalOperator root, PropertyExpression key, boolean input) {
    return PlanRewrites.transformUp(
        root,
        operator -> {
          if (!(operator instanceof RecursiveExtend extend)) {
            return operator;
          }
          boolean matches =
              input
                  ? extend.boundNode().internalId().equals(key)
                  : extend.nbrNode().internalId().equals(key);
          if (!matches || (input ? extend.inputNodeMasked() : extend.outputNodeMasked())) {
            return operator;
          }
          return new RecursiveExtend(
              extend.boundNode(),
              extend.nbrNode(),
              extend.rel(),
              extend.direction(),
              extend.nodePredicateChild(),
              extend.limit(),
              input || extend.inputNodeMasked(),
              !input || extend.outputNodeMasked(),
              extend.trackPath(),
              extend.timeRespecting(),
              extend.walkRows(),
              null);
        });
  }

  /** The table IDs of the first plain scan of {@code key}'s node in {@code root}, or null. */
  private static List<Long> scanTables(PropertyExpression key, LogicalOperator root) {
    if (root instanceof ScanNodeTable scan
        && scan.scanType() == ScanNodeTableType.SCAN
        && scan.node().internalId().equals(key)) {
      return scan.tableIds();
    }
    if (keepsRowsByPosition(root)) {
      return null;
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
    if (keepsRowsByPosition(root)) {
      return;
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

  /**
   * The tables of the extension's neighbour node, from its entries as the plan validator and the
   * physical mapper read them: an unlabeled node's internal ID lists every node table while an
   * extension narrows its entries to the relationship's endpoints.
   */
  private static TreeSet<Long> neighbourTables(Extend extend) {
    return new TreeSet<>(PlanBuilder.tableIds(extend.nbrNode().entries()));
  }

  /**
   * The unique name of the node whose semi mask prunes every operator of a pipeline over {@code
   * plan}, or {@code null}: the node of the scan the pipeline starts from, through first children
   * and probe sides, or the neighbour node of a shortest-path recursive extend it starts from,
   * whose output mask keeps only the rows of the masked destinations (and, to one destination, runs
   * the bidirectional search). A mask on a node an extension reaches only filters that extension's
   * neighbours, so join-order cost profiles do not credit it. A walk's output mask is not credited
   * either: measured, the credit moved walks joined to a filtered destination to slower orders.
   */
  static String pipelineMaskedNode(LogicalOperator plan) {
    LogicalOperator operator = plan;
    while (!(operator instanceof ScanNodeTable)
        && !(operator instanceof RecursiveExtend)
        && !operator.children().isEmpty()) {
      operator = operator.children().getFirst();
    }
    if (operator instanceof ScanNodeTable scan) {
      return scan.node().internalId().uniqueName();
    }
    return operator instanceof RecursiveExtend recursive
            && recursive.rel().recursive().orElseThrow().search().shortest()
        ? recursive.nbrNode().internalId().uniqueName()
        : null;
  }

  /** Native {@code subPlanContainsFilter}: a filter or an index scan in the subtree. */
  static boolean containsFilterOrIndexScan(LogicalOperator root) {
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

  /** Whether a constant {@code LIMIT}, plain or top-k, lies under {@code root}. */
  private static boolean containsConstantLimit(LogicalOperator root) {
    if (root instanceof Limit limit && limit.limit().isPresent()) {
      return true;
    }
    for (LogicalOperator child : root.children()) {
      if (containsConstantLimit(child)) {
        return true;
      }
    }
    return false;
  }

  /**
   * Native {@code isProbeSideQualified}, which also takes a probe side under a constant limit: the
   * limit selects as a filter does, and the cardinality check still decides.
   */
  static boolean probeQualified(LogicalOperator probe) {
    if (probe instanceof Accumulate) {
      return false;
    }
    return containsFilterOrIndexScan(probe)
        || containsExtend(probe)
        || containsConstantLimit(probe)
        || probe instanceof ScanNodeTable;
  }
}
