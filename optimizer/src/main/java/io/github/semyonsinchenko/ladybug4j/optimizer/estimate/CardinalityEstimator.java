package io.github.semyonsinchenko.ladybug4j.optimizer.estimate;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.LiteralExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ParameterExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyInfo;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.RelExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.ScalarFunctionExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundMatchClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundReadingClause;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundValue;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedQueryPart;
import io.github.semyonsinchenko.ladybug4j.binder.bound.NormalizedSingleQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.QueryGraph;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.model.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.optimizer.ClosureCycles;
import io.github.semyonsinchenko.ladybug4j.optimizer.NativeCostModel;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.DegreeMoments;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.DegreeSlot;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.DirectionStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.NodeTableStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.RelGroupStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics.ValueRange;
import io.github.semyonsinchenko.ladybug4j.planner.Factorization;
import io.github.semyonsinchenko.ladybug4j.planner.OperatorSchemas;
import io.github.semyonsinchenko.ladybug4j.planner.PredicateForms;
import io.github.semyonsinchenko.ladybug4j.planner.PredicateForms.OrderedComparison;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ExtendDirection;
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
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PlanEstimates;
import io.github.semyonsinchenko.ladybug4j.planner.plan.ScanNodeTableType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.Schema;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.HashSet;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.OptionalDouble;
import java.util.OptionalLong;
import java.util.Set;
import java.util.SortedSet;
import java.util.TreeSet;

/**
 * Port of the native {@code CardinalityEstimator} and {@code CostModel} of Ladybug {@code v0.22.1}
 * over immutable plans. Estimates are computed bottom-up and cached by operator identity for one
 * optimization: plans share subtree objects, and a subtree's estimate does not depend on where it
 * sits.
 *
 * <p>Two modes mirror the two native estimate sites:
 *
 * <ul>
 *   <li>{@link Mode#PLANNING}, the planner's {@code append*} estimates used for join-order choice,
 *       planner SIP prohibitions, and mid-pipeline decisions: an extension keeps its input
 *       cardinality and gives the neighbour group the extension rate as multiplier; a flatten
 *       multiplies by its group's multiplier, except the explicit flatten of an extension's bound
 *       group, which native performs inside the extension without changing cardinality (with degree
 *       moments, that flatten multiplies too; see {@link #extend}).
 *   <li>{@link Mode#FINAL}, native {@code CardinalityUpdater} after factorization reconstruction
 *       reset every multiplier to one: an extension estimates rate times input, and a literal limit
 *       its count. Costs in this mode apply the native cost formulas to these final cardinalities.
 *       Native keeps no such cost: its plan cost is the planner's, never updated after join order,
 *       and {@code EXPLAIN LOGICAL} prints cardinalities only. Final-plan costs are therefore a
 *       Ladybug4j divergence.
 * </ul>
 *
 * <p>Arithmetic follows native {@code cardinality_t}: products with doubles truncate, divisions are
 * integer divisions, and every estimate is at least one except a final literal {@code LIMIT 0},
 * which native {@code CardinalityUpdater::visitLimit} sets to its count. Unlike native, which wraps
 * on overflow, products, sums, and costs saturate at {@link Long#MAX_VALUE}; a quotient of an
 * overflowing product is computed exactly and then saturated.
 *
 * <p>Lifetime: confined to one optimization on one thread; not thread-safe.
 */
public final class CardinalityEstimator {

  /** Which native estimate site to mirror. */
  public enum Mode {
    PLANNING,
    FINAL
  }

  /** Native {@code PlannerKnobs::EQUALITY_PREDICATE_SELECTIVITY}. */
  static final double EQUALITY_SELECTIVITY = 0.01;

  /** Native {@code PlannerKnobs::NON_EQUALITY_PREDICATE_SELECTIVITY}. */
  static final double NON_EQUALITY_SELECTIVITY = 0.1;

  /** The share of rows a {@code IS NOT NULL} keeps in {@link #rows} estimates; not native. */
  static final double NOT_NULL_SELECTIVITY = 0.9;

  /** Native {@code PlannerKnobs::BUILD_PENALTY}. */
  public static final long BUILD_PENALTY = 2;

  /** Native {@code PlannerKnobs::SIP_RATIO}. */
  public static final long SIP_RATIO = 5;

  /** Native {@code ClientConfigDefault::RECURSIVE_PATTERN_FACTOR}. */
  static final double RECURSIVE_PATTERN_FACTOR = 100;

  /**
   * One operator's estimate, with the group multipliers of its output keyed by the unique names of
   * the in-scope expressions of each group whose multiplier differs from one.
   */
  private record Estimate(long cardinality, long cost, Map<String, Double> multipliers) {}

  private final PlannerStatistics statistics;

  /** Node domains by internal-ID unique name; {@link #rectifyDomain} lowers them. */
  private final Map<String, Long> nodeDomains;

  /** Outer cardinalities of correlated expressions; see {@link #rectifyCorrelated}. */
  private final Map<String, Long> outerCardinalities;

  private final Mode mode;
  private final Map<LogicalOperator, Estimate> cache = new IdentityHashMap<>();
  private final Map<LogicalOperator, Long> planningCardinalities = new IdentityHashMap<>();

  /*
   * Disclosed heuristics are recorded by expression identity and rendered only by heuristics(),
   * so estimation, including DP enumeration, builds no strings.
   */
  private final Set<BoundExpression> equalitiesWithoutDistinctCount =
      Collections.newSetFromMap(new IdentityHashMap<>());
  private final Set<PropertyExpression> propertiesWithoutHyperLogLog =
      Collections.newSetFromMap(new IdentityHashMap<>());

  /**
   * A {@link Mode#FINAL} estimator sharing this one's node domains and outer cardinalities, so
   * later rectifications reach it too; created on first use by {@link #rows}.
   */
  private CardinalityEstimator rowsEstimator;

  /**
   * Whether this is a {@link #rows} estimator: final formulas, but a recursive extension keeps its
   * planning estimate (rate times the build rows) instead of native's final one.
   */
  private final boolean rowsTwin;

  /**
   * Whether {@code IS NOT NULL} keeps {@link #NOT_NULL_SELECTIVITY} and {@code <>} one minus one
   * over the distinct count, as in {@link #rows} estimates, instead of native's 0.1; not native.
   */
  private final boolean predicateShares;

  /**
   * Whether an extension from a single bound node reads, per direction, the geometric mean of the
   * average and the maximum degree instead of the average; not native. See {@link #seedRate}.
   */
  private final boolean seedDegrees;

  /**
   * Whether extensions, single-key hash joins and recursive extensions read the statistics' degree
   * moments: a node reached through a relationship is weighted by its degree; not native. See
   * {@link #degreeCorrelation}.
   */
  private final boolean degreeMoments;

  /**
   * Whether a join closing a cycle reads the cycle's sampled count; not native. See {@link
   * ClosureCycles}.
   */
  private final boolean cycleCounts;

  /**
   * Whether a filter negating a single-edge pattern between two bound nodes keeps one minus the
   * edge's pair density instead of native's 0.1; not native. See {@link #negatedEdgeShare}.
   */
  private final boolean negatedEdges;

  /**
   * Whether planning costs an extension by the rows of its flattened bound group (on with degree
   * moments; not native). See {@link #extend}.
   */
  private final boolean rowCosts;

  /**
   * Whether planning with degree moments costs an extension by its live input rows only (not
   * native). See {@link #liveShare}.
   */
  private final boolean emptyLists;

  /** This estimator without row costs, for {@link #nativeTuples}; created on first use. */
  private CardinalityEstimator withoutRowCosts;

  private CardinalityEstimator(
      PlannerStatistics statistics, Map<String, Long> nodeDomains, Mode mode) {
    this(
        statistics,
        nodeDomains,
        new HashMap<>(),
        mode,
        false,
        false,
        false,
        false,
        false,
        false,
        false,
        false);
  }

  private CardinalityEstimator(
      PlannerStatistics statistics,
      Map<String, Long> nodeDomains,
      Map<String, Long> outerCardinalities,
      Mode mode,
      boolean rowsTwin,
      boolean predicateShares,
      boolean seedDegrees,
      boolean degreeMoments,
      boolean cycleCounts,
      boolean negatedEdges,
      boolean rowCosts,
      boolean emptyLists) {
    this.statistics = statistics;
    this.nodeDomains = nodeDomains;
    this.outerCardinalities = outerCardinalities;
    this.mode = mode;
    this.rowsTwin = rowsTwin;
    this.predicateShares = predicateShares;
    this.seedDegrees = seedDegrees;
    this.degreeMoments = degreeMoments;
    this.cycleCounts = cycleCounts;
    this.negatedEdges = negatedEdges;
    this.rowCosts = rowCosts;
    this.emptyLists = emptyLists;
  }

  /**
   * An estimator over {@code statistics} for the node domains of {@code statement}: native {@code
   * CardinalityEstimator::init} sums the table cardinalities of every query-graph node.
   */
  public static CardinalityEstimator of(
      BoundStatement statement, PlannerStatistics statistics, Mode mode) {
    Objects.requireNonNull(statistics, "statistics");
    Objects.requireNonNull(mode, "mode");
    Map<String, Long> domains = new HashMap<>();
    BoundRegularQuery query =
        switch (statement) {
          case BoundRegularQuery regular -> regular;
        };
    for (NormalizedSingleQuery single : query.singleQueries()) {
      for (NormalizedQueryPart part : single.queryParts()) {
        for (BoundReadingClause reading : part.readingClauses()) {
          if (!(reading instanceof BoundMatchClause clause)) {
            continue;
          }
          for (QueryGraph graph : clause.collection().graphs()) {
            for (NodeExpression node : graph.nodes()) {
              long domain = 0;
              for (PropertyInfo info : node.internalId().infos()) {
                NodeTableStatistics table = statistics.nodeTables().get(info.tableId());
                domain = add(domain, table == null ? 0 : table.cardinality());
              }
              domains.putIfAbsent(node.internalId().uniqueName(), domain);
            }
          }
        }
      }
    }
    return new CardinalityEstimator(statistics, domains, mode);
  }

  /**
   * An estimator in {@code mode} over this estimator's statistics and current node domains, with
   * empty caches: native {@code CardinalityUpdater} reads the domains planning rectified.
   */
  public CardinalityEstimator withMode(Mode mode) {
    CardinalityEstimator copy =
        new CardinalityEstimator(statistics, new HashMap<>(nodeDomains), mode);
    copy.outerCardinalities.putAll(outerCardinalities);
    return copy;
  }

  /**
   * An estimator in this one's mode sharing its statistics, node domains and outer cardinalities,
   * with empty caches and the given corrections, for join-order costs only: the final plan's
   * estimates stay native's. {@code predicateShares} gives {@code IS NOT NULL} and {@code <>} the
   * shares of {@link #rows} estimates; {@code seedDegrees} gives an extension from a single bound
   * node the degree of {@link #seedRate}. Its {@link #rows} estimates take the seed degree too.
   */
  public CardinalityEstimator withCorrections(boolean predicateShares, boolean seedDegrees) {
    return withCorrections(predicateShares, seedDegrees, false);
  }

  /**
   * {@link #withCorrections(boolean, boolean)}, and with {@code degreeMoments} the degree-moment
   * corrections of {@link #degreeCorrelation} and {@link #walkRate}, which apply where the
   * statistics hold moments for the node table.
   */
  public CardinalityEstimator withCorrections(
      boolean predicateShares, boolean seedDegrees, boolean degreeMoments) {
    return withCorrections(predicateShares, seedDegrees, degreeMoments, false);
  }

  /**
   * {@link #withCorrections(boolean, boolean, boolean)}, and with {@code cycleCounts} a hash join
   * or intersect that closes cycles scaled by their sampled closure ratios ({@link ClosureCycles}),
   * where the statistics hold the cycles' counts.
   */
  public CardinalityEstimator withCorrections(
      boolean predicateShares, boolean seedDegrees, boolean degreeMoments, boolean cycleCounts) {
    return withCorrections(predicateShares, seedDegrees, degreeMoments, cycleCounts, false);
  }

  /**
   * {@link #withCorrections(boolean, boolean, boolean, boolean)}, and with {@code negatedEdges} a
   * filter negating a single-edge pattern between two bound nodes estimated by {@link
   * #negatedEdgeShare}.
   */
  public CardinalityEstimator withCorrections(
      boolean predicateShares,
      boolean seedDegrees,
      boolean degreeMoments,
      boolean cycleCounts,
      boolean negatedEdges) {
    return new CardinalityEstimator(
        statistics,
        nodeDomains,
        outerCardinalities,
        mode,
        rowsTwin,
        predicateShares,
        seedDegrees,
        degreeMoments,
        cycleCounts,
        negatedEdges,
        degreeMoments,
        false);
  }

  /** This estimator with {@link #liveShare} costs for extensions under degree moments. */
  public CardinalityEstimator withEmptyLists() {
    return new CardinalityEstimator(
        statistics,
        nodeDomains,
        outerCardinalities,
        mode,
        rowsTwin,
        predicateShares,
        seedDegrees,
        degreeMoments,
        cycleCounts,
        negatedEdges,
        rowCosts,
        true);
  }

  /**
   * Native {@code rectifyCardinality}: the domain of a correlated node's internal ID becomes at
   * most the cardinality of the plan it correlates with, for every later estimate. Estimates
   * already made keep their values, as native stores them on the planned operators.
   */
  public void rectifyDomain(String nodeIdUniqueName, long cardinality) {
    nodeDomains.computeIfPresent(nodeIdUniqueName, (name, domain) -> Math.min(domain, cardinality));
  }

  /**
   * Records the cardinality of the plan before a correlated optional leg for one of its correlated
   * expressions: native sets the leg's expressions scan to it ({@code corrExprsCard}).
   */
  public void rectifyCorrelated(String expressionUniqueName, long cardinality) {
    outerCardinalities.merge(expressionUniqueName, cardinality, Math::min);
  }

  public Mode mode() {
    return mode;
  }

  /**
   * The cardinality of {@code operator} with native planning's flattens, where an extension keeps
   * its input below the bound group's flatten, also when this estimator costs rows: native's
   * cardinality-based heuristics (the lookup-join gate) read it. Every correction stays.
   */
  public long nativeTuples(LogicalOperator operator) {
    if (!rowCosts) {
      return cardinality(operator);
    }
    if (withoutRowCosts == null) {
      withoutRowCosts =
          new CardinalityEstimator(
              statistics,
              nodeDomains,
              outerCardinalities,
              mode,
              rowsTwin,
              predicateShares,
              seedDegrees,
              degreeMoments,
              cycleCounts,
              negatedEdges,
              false,
              emptyLists);
    }
    return withoutRowCosts.cardinality(operator);
  }

  /** The estimated cardinality of {@code operator}. */
  public long cardinality(LogicalOperator operator) {
    return estimate(operator).cardinality();
  }

  /** The native plan cost of {@code operator}'s subtree. */
  public long cost(LogicalOperator operator) {
    return estimate(operator).cost();
  }

  /**
   * The {@link Mode#PLANNING} cardinality native planning stored on a flatten-free operator: the
   * estimate of its factorization reconstruction, whose flattens native planning appended. Cached
   * by the identity of {@code flattenFree}, so repeated questions about one subtree reconstruct it
   * once.
   */
  public long planningCardinality(LogicalOperator flattenFree) {
    if (mode != Mode.PLANNING) {
      throw new IllegalStateException("planning cardinalities need a PLANNING estimator");
    }
    Long cached = planningCardinalities.get(flattenFree);
    if (cached != null) {
      return cached;
    }
    long cardinality = cardinality(Factorization.reconstruct(flattenFree));
    planningCardinalities.put(flattenFree, cardinality);
    return cardinality;
  }

  /**
   * The {@link Mode#PLANNING} cardinality of a join's probe root. For a recursive extend the probe
   * root is native's {@code PathPropertyProbe}, whose planning cardinality is the extension rate
   * times the build plan's cardinality ({@code append_extend.cpp:215-220}), not the rate times the
   * bound node's domain; SIP and limit pushdown read this value.
   */
  public long probeCardinality(LogicalOperator.HashJoin join) {
    LogicalOperator probe = join.probe();
    while (probe instanceof LogicalOperator.Flatten flatten) {
      probe = flatten.child();
    }
    if (probe instanceof LogicalOperator.RecursiveExtend extend) {
      return recursiveExtend(extend, planningCardinality(join.build())).cardinality();
    }
    return planningCardinality(join.probe());
  }

  /** The estimate table of every position of {@code plan}. */
  public PlanEstimates estimates(LogicalPlan plan) {
    PlanEstimates.Builder builder = PlanEstimates.builder(plan);
    List<LogicalOperator> operators = plan.operators();
    if (mode == Mode.PLANNING) {
      // A recursive extend's probe-root cardinality depends on the build plan of the join above it;
      // seed it so the operator's own estimate is the value native planning stores.
      for (LogicalOperator operator : operators) {
        if (operator instanceof LogicalOperator.HashJoin join) {
          LogicalOperator probe = join.probe();
          while (probe instanceof LogicalOperator.Flatten flatten) {
            probe = flatten.child();
          }
          if (probe instanceof LogicalOperator.RecursiveExtend extend) {
            cache.put(extend, recursiveExtend(extend, planningCardinality(join.build())));
          }
        }
      }
    }
    for (int id = 0; id < operators.size(); id++) {
      Estimate estimate = estimate(operators.get(id));
      builder.set(id, estimate.cardinality(), estimate.cost());
    }
    return builder.build();
  }

  /**
   * The rows {@code operator} produces with every group flattened: the {@link Mode#FINAL} estimate,
   * which multiplies each extension's rate into its input. A {@link Mode#PLANNING} cardinality
   * keeps an extension at its input below the bound group's flatten, as native planning does, so a
   * chain of flat extensions estimates one tuple however far it fans out.
   */
  public long rows(LogicalOperator operator) {
    return rowsEstimator().cardinality(operator);
  }

  /** {@link #hashJoinOutput} on the rows of {@code probe} and {@code build}, every group flat. */
  public long hashJoinRows(
      LogicalOperator probe, LogicalOperator build, List<PropertyExpression> keys) {
    return rowsEstimator().hashJoinOutput(probe, build, keys);
  }

  /** The node domain of {@code nodeId}, rectified for correlated clauses. */
  public long nodeDomain(PropertyExpression nodeId) {
    return domain(nodeId);
  }

  /**
   * The node domain of the query-graph node whose internal ID is named {@code nodeIdUniqueName},
   * rectified for correlated clauses; empty for a name that names no query-graph node of the
   * statement.
   */
  public OptionalLong nodeDomain(String nodeIdUniqueName) {
    Long domain = nodeDomains.get(nodeIdUniqueName);
    return domain == null ? OptionalLong.empty() : OptionalLong.of(domain);
  }

  private CardinalityEstimator rowsEstimator() {
    if (rowsTwin) {
      return this;
    }
    if (rowsEstimator == null) {
      rowsEstimator =
          new CardinalityEstimator(
              statistics,
              nodeDomains,
              outerCardinalities,
              Mode.FINAL,
              true,
              true,
              seedDegrees,
              degreeMoments,
              cycleCounts,
              negatedEdges,
              false,
              emptyLists);
    }
    return rowsEstimator;
  }

  /**
   * The rows each tuple of {@code operator}'s cardinality stands for in factorization group {@code
   * pos}: the extension rate a planning estimate gives an unflat neighbour group, or one.
   */
  public double groupMultiplier(LogicalOperator operator, int pos) {
    return multiplier(estimate(operator), operator.schema(), pos);
  }

  /**
   * Native {@code getJoinKeysFlatCardinality}: the tuples of {@code plan} with the groups of {@code
   * keys} flattened.
   */
  public long joinKeyTuples(LogicalOperator plan, List<PropertyExpression> keys) {
    return flatKeyCardinality(estimate(plan), plan.schema(), keys);
  }

  /**
   * Native {@code estimateHashJoin} over the unflattened {@code probe} and {@code build} plans: the
   * output of a hash-join candidate before the join is built.
   */
  public long hashJoinOutput(
      LogicalOperator probe, LogicalOperator build, List<PropertyExpression> keys) {
    return hashJoinOutput(cardinality(probe), joinKeyTuples(build, keys), keys);
  }

  /** The disclosed heuristics used so far, rendered now, sorted, one line each. */
  public SortedSet<String> heuristics() {
    SortedSet<String> result = new TreeSet<>();
    for (BoundExpression predicate : equalitiesWithoutDistinctCount) {
      result.add("equality " + predicate.render() + ": no distinct count, selectivity 0.01");
    }
    for (PropertyExpression property : propertiesWithoutHyperLogLog) {
      result.add(property.render() + ": no HyperLogLog, native counts 0 distinct values as 1");
    }
    return Collections.unmodifiableSortedSet(result);
  }

  /**
   * Native {@code estimateFilter}: the cardinality of {@code predicate} over {@code input} rows.
   */
  public long filterCardinality(long input, BoundExpression predicate) {
    if (rowsTwin || predicateShares) {
      // Native gives a null test and an inequality the 0.1 of any non-equality predicate; rows
      // estimates keep most rows instead (no null counts are persisted).
      if (PredicateForms.isNotNullTest(predicate)) {
        return atLeastOne(truncate(input * NOT_NULL_SELECTIVITY));
      }
      if (PredicateForms.isInequality(predicate)) {
        OptionalLong distinct = distinctValues(comparedOperand(predicate));
        double equal =
            distinct.isPresent() ? 1.0 / Math.max(1, distinct.getAsLong()) : EQUALITY_SELECTIVITY;
        return atLeastOne(truncate(input * (1 - equal)));
      }
    }
    if (PredicateForms.isEquality(predicate)) {
      BoundExpression left = predicate.children().get(0);
      BoundExpression right = predicate.children().get(1);
      if (isPrimaryKey(left) || isPrimaryKey(right)) {
        return 1;
      }
      OptionalLong distinct = distinctValues(comparedOperand(predicate));
      if (distinct.isPresent()) {
        return atLeastOne(input / distinct.getAsLong());
      }
      equalitiesWithoutDistinctCount.add(predicate);
      return atLeastOne(truncate(input * EQUALITY_SELECTIVITY));
    }
    // An ordered comparison against a folded literal uses the column's persisted [min, max].
    double selectivity = rangeSelectivity(predicate, false);
    if (!Double.isNaN(selectivity)) {
      return atLeastOne(truncate(input * selectivity));
    }
    return atLeastOne(truncate(input * NON_EQUALITY_SELECTIVITY));
  }

  /**
   * Native {@code getRangeSelectivity}: for {@code property OP literal} with OP one of {@code <},
   * {@code <=}, {@code >}, {@code >=} (mirrored when the literal is on the left, CAST wrappers
   * stripped), the uniform fraction of the persisted range that satisfies OP, clamped to {@code [0,
   * 1]}; a single-valued column decides the predicate as 1 or 0. NaN when the rule does not apply.
   * Strict and non-strict comparisons share one formula, as natively.
   */
  private double rangeSelectivity(BoundExpression predicate, boolean withRelationships) {
    RangeBound bound = rangeBound(predicate);
    if (bound == null) {
      return Double.NaN;
    }
    // A literal without a physical value, such as an INTERVAL, reads no persisted range.
    if (Double.isNaN(bound.constant())) {
      return Double.NaN;
    }
    ValueRange range = range(bound.property(), withRelationships);
    if (range == null) {
      return Double.NaN;
    }
    double min = range.min();
    double max = range.max();
    double selectivity;
    if (min >= max) {
      boolean keeps =
          switch (bound.effective()) {
            case GREATER_THAN -> min > bound.constant();
            case GREATER_THAN_EQUALS -> min >= bound.constant();
            case LESS_THAN -> min < bound.constant();
            case LESS_THAN_EQUALS -> min <= bound.constant();
          };
      selectivity = keeps ? 1.0 : 0.0;
    } else if (bound.effective() == OrderedComparison.GREATER_THAN
        || bound.effective() == OrderedComparison.GREATER_THAN_EQUALS) {
      selectivity = (max - bound.constant()) / (max - min);
    } else {
      selectivity = (bound.constant() - min) / (max - min);
    }
    return cppMin(1.0, cppMax(0.0, selectivity));
  }

  /**
   * An ordered comparison of a single-label property with a literal ({@code property OP constant},
   * mirrored when the literal is on the left, CAST wrappers stripped); the constant is NaN for a
   * literal without a physical value.
   */
  private record RangeBound(
      PropertyExpression property, OrderedComparison effective, double constant) {}

  /** {@code predicate} as a {@link RangeBound}, or null when it is not one. */
  private static RangeBound rangeBound(BoundExpression predicate) {
    OrderedComparison op = PredicateForms.orderedComparison(predicate);
    if (op == null) {
      return null;
    }
    BoundExpression left = unwrapCast(predicate.children().get(0));
    BoundExpression right = unwrapCast(predicate.children().get(1));
    PropertyExpression property;
    LiteralExpression literal;
    OrderedComparison effective = op;
    if (isSingleLabelProperty(left) && right instanceof LiteralExpression rightLiteral) {
      property = (PropertyExpression) left;
      literal = rightLiteral;
    } else if (isSingleLabelProperty(right) && left instanceof LiteralExpression leftLiteral) {
      property = (PropertyExpression) right;
      literal = leftLiteral;
      effective = op.mirrored();
    } else {
      return null;
    }
    return new RangeBound(property, effective, literalToDouble(literal));
  }

  /** Integer literal types an {@code int64} value holds exactly, widened like native. */
  private static final Set<LogicalTypeId> RANGE_INTEGER_TYPES =
      EnumSet.of(
          LogicalTypeId.INT8,
          LogicalTypeId.INT16,
          LogicalTypeId.INT32,
          LogicalTypeId.INT64,
          LogicalTypeId.UINT8,
          LogicalTypeId.UINT16,
          LogicalTypeId.UINT32);

  /** {@code std::max(a, b)}, which returns {@code a} when either operand is NaN. */
  private static double cppMax(double a, double b) {
    return a < b ? b : a;
  }

  /** {@code std::min(a, b)}, which returns {@code a} when either operand is NaN. */
  private static double cppMin(double a, double b) {
    return b < a ? b : a;
  }

  /** Native {@code unwrapCast}: strips single-child functions whose name starts with CAST. */
  private static BoundExpression unwrapCast(BoundExpression expression) {
    BoundExpression current = expression;
    while (current instanceof ScalarFunctionExpression function
        && PredicateForms.isFunctionCall(function)
        && function.children().size() == 1
        && function.overload().name().startsWith("CAST")) {
      current = function.children().getFirst();
    }
    return current;
  }

  private static boolean isSingleLabelProperty(BoundExpression expression) {
    return expression instanceof PropertyExpression property && property.infos().size() == 1;
  }

  /**
   * Native {@code literalToDouble} over the literal types Ladybug4j binds: integers widened, {@code
   * FLOAT} and {@code DOUBLE} values, {@code DATE} as days, and every timestamp type as its stored
   * count in its own unit, as native's persisted column ranges are. NaN for a null literal or any
   * other type, which keeps the fixed selectivity, as native does for a type without a tracked
   * range.
   */
  private static double literalToDouble(LiteralExpression literal) {
    return switch (literal.value()) {
      case BoundValue.IntegerValue value ->
          !RANGE_INTEGER_TYPES.contains(literal.type().id())
              ? Double.NaN
              : value.type() == LogicalTypeId.UINT64
                  ? Double.parseDouble(Long.toUnsignedString(value.value()))
                  : (double) value.value();
      case BoundValue.DateValue value ->
          literal.type().id() == LogicalTypeId.DATE ? value.days() : Double.NaN;
      case BoundValue.DoubleValue value -> value.value();
      case BoundValue.FloatValue value -> value.value();
      // Native compares the raw stored count even when the column's unit differs.
      case BoundValue.TimestampValue value -> (double) value.value();
      case BoundValue.NullValue _,
          BoundValue.BooleanValue _,
          BoundValue.Int128Value _,
          BoundValue.Uint128Value _,
          BoundValue.DecimalValue _,
          // Native stores placeholder statistics for INTERVAL: no range estimate.
          BoundValue.IntervalValue _,
          BoundValue.StringValue _,
          BoundValue.BlobValue _,
          BoundValue.UuidValue _,
          BoundValue.StringListValue _,
          BoundValue.ListValue _ ->
          Double.NaN;
    };
  }

  /**
   * Native {@code getPropertyMinMax}: the persisted range of a single-label property of a node
   * table with statistics, or {@code null}.
   */
  private ValueRange range(PropertyExpression property, boolean withRelationships) {
    if (property.isInternalId()) {
      return null;
    }
    PropertyInfo info = property.infos().getFirst();
    if (!info.exists()) {
      return null;
    }
    NodeTableStatistics table = statistics.nodeTables().get(info.tableId());
    if (table != null) {
      return table.ranges().get(info.propertyId());
    }
    if (!withRelationships) {
      return null;
    }
    Map<Integer, ValueRange> relationship =
        statistics.relationshipPropertyRanges().get(info.tableId());
    return relationship == null ? null : relationship.get(info.propertyId());
  }

  /**
   * The fraction of rows {@code predicate} keeps by native's formulas, for ordering a scan's
   * predicate stages: {@code 1 / distinct values} or {@code 0.01} for an equality, the range
   * fraction for an ordered comparison of a property with a literal, and {@code 0.1} otherwise.
   * Relationship properties read their column ranges, which logical estimates never use. Records no
   * heuristic.
   */
  public double passFraction(BoundExpression predicate) {
    double fraction = statisticsPassFraction(predicate);
    if (!Double.isNaN(fraction)) {
      return fraction;
    }
    return PredicateForms.isEquality(predicate) ? EQUALITY_SELECTIVITY : NON_EQUALITY_SELECTIVITY;
  }

  /**
   * The pass fraction of {@code predicate} that the statistics give: one over the distinct count of
   * a property compared for equality, or the share of a property's persisted value range an ordered
   * comparison with a literal keeps. NaN when {@link #passFraction} falls back to a default
   * selectivity.
   */
  public double statisticsPassFraction(BoundExpression predicate) {
    if (PredicateForms.isEquality(predicate)) {
      for (BoundExpression side : predicate.children()) {
        if (side instanceof PropertyExpression property && property.infos().size() == 1) {
          PropertyInfo info = property.infos().getFirst();
          NodeTableStatistics table = statistics.nodeTables().get(info.tableId());
          PlannerStatistics.DistinctValues entry =
              table == null || !info.exists()
                  ? null
                  : table.distinctValues().get(info.propertyId());
          if (entry != null) {
            return 1.0 / atLeastOne(entry.estimate().orElse(1));
          }
        }
      }
      return Double.NaN;
    }
    return rangeSelectivity(predicate, true);
  }

  /**
   * The unique name of the property {@code predicate} bounds when it is an ordered comparison of a
   * single-label property with a literal of known physical value, or null: the key of its range
   * group.
   */
  public static String rangeGroupKey(BoundExpression predicate) {
    RangeBound bound = rangeBound(predicate);
    return bound == null || Double.isNaN(bound.constant()) ? null : bound.property().uniqueName();
  }

  /**
   * The fraction of the column range inside the intersection of {@code predicates}, ordered
   * comparisons of one property ({@link #rangeGroupKey}), or NaN without a range for it.
   */
  public double rangeGroupPassFraction(List<BoundExpression> predicates) {
    double low = Double.NEGATIVE_INFINITY;
    double high = Double.POSITIVE_INFINITY;
    ValueRange range = null;
    for (BoundExpression predicate : predicates) {
      RangeBound bound = rangeBound(predicate);
      range = range(bound.property(), true);
      switch (bound.effective()) {
        case GREATER_THAN, GREATER_THAN_EQUALS -> low = Math.max(low, bound.constant());
        case LESS_THAN, LESS_THAN_EQUALS -> high = Math.min(high, bound.constant());
      }
    }
    if (range == null) {
      return Double.NaN;
    }
    if (range.min() >= range.max()) {
      return range.min() >= low && range.min() <= high ? 1.0 : 0.0;
    }
    double kept = Math.min(high, range.max()) - Math.max(low, range.min());
    return cppMin(1.0, cppMax(0.0, kept / (range.max() - range.min())));
  }

  /**
   * Native {@code getExtensionRate} of a recursive extension: the one-hop rate times the upper
   * bound (at least 1), capped at the relationship count, times the recursive pattern factor.
   */
  public double extensionRate(RecursiveExtend extend) {
    // The outer recursive relationship's internal ID carries no table infos, so read its
    // catalog table IDs through the recursive info.
    List<PropertyInfo> rels = new ArrayList<>();
    for (long tableId : extend.recursive().relTableIds()) {
      rels.add(new PropertyInfo(tableId, false, false, -1));
    }
    List<PropertyInfo> bound = extend.boundNode().internalId().infos();
    double oneHop =
        switch (extend.direction()) {
          case FWD -> oneHopRate(rels, bound, ExtendDirection.FWD);
          case BWD -> oneHopRate(rels, bound, ExtendDirection.BWD);
          case BOTH ->
              oneHopRate(rels, bound, ExtendDirection.FWD)
                  + oneHopRate(rels, bound, ExtendDirection.BWD);
        };
    double rate = oneHop * Math.max(extend.recursive().upperBound(), 1);
    rate = Math.min(rate, relationshipCount(extend));
    return rate * RECURSIVE_PATTERN_FACTOR;
  }

  /**
   * Native {@code getNumRels}: the total rows of the relationship's inner tables. Statistics record
   * one row count per stored direction; a relationship stored in both directions is counted once,
   * so the larger direction count is the group's total.
   */
  private double relationshipCount(RecursiveExtend extend) {
    long rows = 0;
    for (long tableId : extend.recursive().relTableIds()) {
      RelGroupStatistics group = statistics.relGroups().get(tableId);
      if (group == null) {
        continue;
      }
      long forward = group.forward().map(DirectionStatistics::numRows).orElse(0L);
      long backward = group.backward().map(DirectionStatistics::numRows).orElse(0L);
      rows = add(rows, Math.max(forward, backward));
    }
    return atLeastOne(rows);
  }

  /** Native {@code getExtensionRate} of a non-recursive extension. */
  public double extensionRate(Extend extend) {
    List<PropertyInfo> rels = extend.rel().internalId().infos();
    List<PropertyInfo> bound = extend.boundNode().internalId().infos();
    return switch (extend.direction()) {
      case FWD -> oneHopRate(rels, bound, ExtendDirection.FWD);
      case BWD -> oneHopRate(rels, bound, ExtendDirection.BWD);
      case BOTH ->
          oneHopRate(rels, bound, ExtendDirection.FWD)
              + oneHopRate(rels, bound, ExtendDirection.BWD);
    };
  }

  /**
   * Native {@code getExtendFanoutUncertainty}: the worst {@code maxDegree / max(avgDegree, 1)} over
   * the extension's relationship groups and directions, at least 1, or empty (fail closed) when a
   * direction has no statistics or an inner table has no relationship in it.
   */
  public OptionalDouble extendFanoutUncertainty(Extend extend) {
    double worst = 1.0;
    boolean sawStatistics = false;
    for (PropertyInfo info : extend.rel().internalId().infos()) {
      RelGroupStatistics group = statistics.relGroups().get(info.tableId());
      for (ExtendDirection direction : storageDirections(extend.direction())) {
        Optional<DirectionStatistics> stats =
            group == null
                ? Optional.empty()
                : direction == ExtendDirection.FWD ? group.forward() : group.backward();
        if (stats.isEmpty() || stats.get().maxDegreeRatio() == 0) {
          return OptionalDouble.empty();
        }
        sawStatistics = true;
        worst = Math.max(worst, stats.get().maxDegreeRatio());
      }
    }
    return sawStatistics ? OptionalDouble.of(worst) : OptionalDouble.empty();
  }

  private static List<ExtendDirection> storageDirections(ExtendDirection direction) {
    return switch (direction) {
      case FWD -> List.of(ExtendDirection.FWD);
      case BWD -> List.of(ExtendDirection.BWD);
      case BOTH -> List.of(ExtendDirection.FWD, ExtendDirection.BWD);
    };
  }

  /** Native {@code multiply}: the truncated product, at least one. */
  static long multiply(double rate, long cardinality) {
    return atLeastOne(truncate(rate * cardinality));
  }

  // Estimation.

  private Estimate estimate(LogicalOperator operator) {
    Estimate cached = cache.get(operator);
    if (cached != null) {
      return cached;
    }
    Estimate result =
        switch (operator) {
          case ScanNodeTable scan ->
              new Estimate(
                  // Native keeps the node domain for a secondary index scan.
                  scan.scanType() == ScanNodeTableType.PRIMARY_KEY_SCAN
                      ? 1
                      : atLeastOne(domain(scan.node().internalId())),
                  0,
                  Map.of());
          case Filter filter -> {
            Estimate child = estimate(filter.child());
            double negatedShare = negatedEdges ? negatedEdgeShare(filter) : Double.NaN;
            yield new Estimate(
                Double.isNaN(negatedShare)
                    ? filterCardinality(child.cardinality(), filter.predicate())
                    : atLeastOne(truncate(child.cardinality() * negatedShare)),
                add(child.cost(), scannedRows(filter)),
                child.multipliers());
          }
          case Flatten flatten -> {
            Estimate child = estimate(flatten.child());
            long cardinality =
                mode == Mode.PLANNING
                    ? atLeastOne(
                        truncate(
                            child.cardinality()
                                * multiplier(child, flatten.child().schema(), flatten.groupPos())))
                    : child.cardinality();
            yield new Estimate(cardinality, child.cost(), child.multipliers());
          }
          case Extend extend -> extend(extend);
          // Native estimates an unwind at its child's cardinality.
          case LogicalOperator.Unwind unwind -> estimate(unwind.child());
          case RecursiveExtend extend -> recursiveExtend(extend);
          // One row in, one row out: the probe adds the path value to each extended row.
          case PathPropertyProbe probe -> estimate(probe.child());
          case HashJoin join -> hashJoin(join);
          case Intersect intersect -> intersect(intersect);
          case CrossProduct crossProduct -> crossProduct(crossProduct);
          // A union's rows are its children's rows, and its cost theirs.
          case LogicalOperator.Union union -> {
            long cardinality = 0;
            long cost = 0;
            for (LogicalOperator child : union.children()) {
              Estimate estimate = estimate(child);
              cardinality = add(cardinality, estimate.cardinality());
              cost = add(cost, estimate.cost());
            }
            yield new Estimate(atLeastOne(cardinality), cost, Map.of());
          }
          case Aggregate aggregate -> {
            Estimate child = estimate(aggregate.child());
            yield new Estimate(aggregate(aggregate, child.cardinality()), child.cost(), Map.of());
          }
          case Limit limit -> {
            // Native LogicalLimit copies its child's cardinality when planned and only
            // CardinalityUpdater sets a literal limit's count. Planning caps the child's
            // estimate at the limit instead, so SIP and later joins see the rows a limit keeps.
            Estimate child = estimate(limit.child());
            long cardinality =
                limit.limit().isEmpty()
                    ? child.cardinality()
                    : mode == Mode.FINAL
                        ? limit.limit().getAsLong()
                        : atLeastOne(Math.min(child.cardinality(), limit.limit().getAsLong()));
            yield new Estimate(cardinality, child.cost(), carried(child, limit));
          }
          case QueryPrimaryKeyLookup lookup -> lookup(lookup);
          case CountRelTable ignored -> new Estimate(1, 0, Map.of());
          case CountExtendChain ignored -> new Estimate(1, 0, Map.of());
          case CountAntiEdgeChain ignored -> new Estimate(1, 0, Map.of());
          case DummyScan ignored -> new Estimate(1, 0, Map.of());
          case TableFunctionCall call -> new Estimate(Math.max(1, call.rows().size()), 0, Map.of());
          case ExpressionsScan scan -> new Estimate(expressionsScan(scan), 0, Map.of());
          case EmptyResult ignored -> new Estimate(1, 0, Map.of());
          case NodeLabelFilter _,
              Projection _,
              Distinct _,
              OrderBy _,
              MultiplicityReducer _,
              SemiMasker _,
              Accumulate _ -> {
            // Native visitOperatorDefault: a single-child operator keeps its child's estimate.
            Estimate child = estimate(operator.children().getFirst());
            yield new Estimate(child.cardinality(), child.cost(), carried(child, operator));
          }
        };
    cache.put(operator, result);
    return result;
  }

  /** The recorded outer cardinality of the scan's expressions, or one when none is recorded. */
  private long expressionsScan(ExpressionsScan scan) {
    long result = Long.MAX_VALUE;
    for (BoundExpression expression : scan.expressions()) {
      Long outer = outerCardinalities.get(expression.uniqueName());
      if (outer != null) {
        result = Math.min(result, outer);
      }
    }
    return result == Long.MAX_VALUE ? 1 : atLeastOne(result);
  }

  /**
   * An extension: planning keeps the input cardinality below the bound group's flatten and gives
   * the neighbour group the rate; the final estimate is rate times input. Both cost {@code child
   * cost + child cardinality + rate-multiplied output}.
   *
   * <p>With degree moments, planning keeps the bound group's flatten (not native): the extension
   * then starts from, and is charged, the rows of every group flattened below it. Native's planning
   * cost charges a chain from one flat row about the sum of its per-hop rates, whatever it fans out
   * to, so a moment correction counted only on the hops that start from a flat group, and a chain
   * from a large unflat side looked cheap however many rows it built.
   */
  private Estimate extend(Extend extend) {
    LogicalOperator input = extend.child();
    if (mode == Mode.PLANNING && !rowCosts) {
      int boundGroup = extend.child().schema().groupPos(extend.boundNode().internalId());
      while (input instanceof Flatten flatten && flatten.groupPos() == boundGroup) {
        input = flatten.child();
      }
    }
    Estimate child = estimate(input);
    double rate = degreeMoments ? seededRate(extend) : Double.NaN;
    if (Double.isNaN(rate)) {
      rate =
          seedDegrees && boundRows(child, input, extend) < 2
              ? seedRate(extend)
              : extensionRate(extend);
      if (degreeMoments) {
        rate *= arrivalCorrelation(extend);
      }
    }
    long output = multiply(rate, child.cardinality());
    long cost;
    if (emptyLists && degreeMoments && mode == Mode.PLANNING) {
      // Only the input rows whose earlier lists are not empty reach the extension.
      cost = add(child.cost(), multiply(liveShare(extend), add(child.cardinality(), output)));
    } else {
      cost = add(add(child.cost(), child.cardinality()), output);
    }
    if (mode == Mode.FINAL) {
      return new Estimate(output, cost, Map.of());
    }
    Map<String, Double> multipliers = new HashMap<>(carried(child, extend));
    int nbrGroup = extend.schema().groupPos(extend.nbrNode().internalId());
    // A to-one extension writes its neighbour into the bound group, whose rows it scales by the
    // rate (at most one) instead of opening a group of its own.
    double groupRate =
        OperatorSchemas.toOne(extend.alternatives())
            ? rate
                * boundMultiplier(
                    child, input.schema(), input.schema().groupPos(extend.boundNode().internalId()))
            : rate;
    for (BoundExpression expression : extend.schema().expressionsInScope(nbrGroup)) {
      multipliers.put(expression.uniqueName(), groupRate);
    }
    return new Estimate(child.cardinality(), cost, Map.copyOf(multipliers));
  }

  /**
   * The share of {@code extend}'s input rows that reach it: a row whose list from an earlier
   * extension of the same bound node, still unflat in the input, is empty ends before the later
   * extensions of the chain run. Per such earlier extension the share of the bound nodes with a
   * relationship in its directions ({@link #activeShare}); the shares multiply as if independent,
   * and pushed predicates of the earlier extensions are not counted.
   */
  private double liveShare(Extend extend) {
    String bound = extend.boundNode().internalId().uniqueName();
    Schema input = extend.child().schema();
    double share = 1.0;
    LogicalOperator operator = extend.child();
    while (operator instanceof Extend || operator instanceof Flatten) {
      if (operator instanceof Extend earlier
          && earlier.boundNode().internalId().uniqueName().equals(bound)
          && !input.group(input.groupPos(earlier.nbrNode().internalId())).flat()) {
        share *= activeShare(earlier);
      }
      operator = operator.children().getFirst();
    }
    return share;
  }

  /**
   * The share of {@code extend}'s bound nodes with a relationship in its directions: the active
   * bound nodes of its relationship groups over the bound tables' cardinality, at most one (a
   * group's count sums its inner tables, and both directions add up). One without statistics.
   */
  private double activeShare(Extend extend) {
    long boundNodes = 0;
    for (PropertyInfo info : extend.boundNode().internalId().infos()) {
      NodeTableStatistics table = statistics.nodeTables().get(info.tableId());
      if (table == null) {
        return 1.0;
      }
      boundNodes = add(boundNodes, table.cardinality());
    }
    if (boundNodes == 0) {
      return 1.0;
    }
    long active = 0;
    for (PropertyInfo info : extend.rel().internalId().infos()) {
      RelGroupStatistics group = statistics.relGroups().get(info.tableId());
      if (group == null) {
        return 1.0;
      }
      for (ExtendDirection direction : storageDirections(extend.direction())) {
        Optional<DirectionStatistics> stats =
            direction == ExtendDirection.FWD ? group.forward() : group.backward();
        if (stats.isEmpty()) {
          return 1.0;
        }
        active = add(active, stats.get().numActiveBoundNodes());
      }
    }
    return Math.min(1.0, (double) active / boundNodes);
  }

  /**
   * The rows of the bound node's group below {@code extend}: the input's cardinality, times the
   * bound group's multiplier in planning, where an extension keeps its input cardinality.
   */
  private double boundRows(Estimate child, LogicalOperator input, Extend extend) {
    if (mode == Mode.FINAL) {
      return child.cardinality();
    }
    Schema schema = input.schema();
    return child.cardinality()
        * boundMultiplier(child, schema, schema.groupPos(extend.boundNode().internalId()));
  }

  /**
   * The multiplier of an extension's bound group in its input. With degree moments, planning keeps
   * the flatten of the bound group (whose cardinality already counts the group), so a flat bound
   * group carries no multiplier of its own.
   */
  private double boundMultiplier(Estimate child, Schema schema, int boundGroup) {
    if (rowCosts && schema.group(boundGroup).flat()) {
      return 1;
    }
    return multiplier(child, schema, boundGroup);
  }

  /**
   * The rate of an extension from a single bound node, such as a primary-key seed: per direction,
   * {@code sqrt(average * maxDegree)} of each relationship table, at least the average. A literal
   * seed is not a uniform draw (a seed is usually chosen for having neighbours), and its degree
   * lies between the average and the maximum; the geometric mean bounds the factor by which it can
   * be off at {@code sqrt(maxDegree / average)} on either side. A direction without statistics
   * keeps the average.
   */
  double seedRate(Extend extend) {
    List<PropertyInfo> rels = extend.rel().internalId().infos();
    List<PropertyInfo> bound = extend.boundNode().internalId().infos();
    return switch (extend.direction()) {
      case FWD -> seedRate(rels, bound, ExtendDirection.FWD);
      case BWD -> seedRate(rels, bound, ExtendDirection.BWD);
      case BOTH ->
          seedRate(rels, bound, ExtendDirection.FWD) + seedRate(rels, bound, ExtendDirection.BWD);
    };
  }

  private double seedRate(
      List<PropertyInfo> rels, List<PropertyInfo> bound, ExtendDirection direction) {
    double average = oneHopRate(rels, bound, direction);
    long maxDegree = 0;
    for (PropertyInfo info : rels) {
      RelGroupStatistics group = statistics.relGroups().get(info.tableId());
      if (group == null) {
        continue;
      }
      Optional<DirectionStatistics> stats =
          direction == ExtendDirection.FWD ? group.forward() : group.backward();
      if (stats.isPresent()) {
        maxDegree = Math.max(maxDegree, stats.get().maxDegree());
      }
    }
    return Math.max(average, Math.sqrt(average * maxDegree));
  }

  /**
   * A primary-key lookup join: one probe per flat outer row, costing {@code computeLookupJoinCost},
   * the outer cost plus the probes. Planning gives it the cardinality native {@code
   * tryPlanLookupJoin} sets, the outer side with every in-scope group flattened in ascending order,
   * also when factorization reconstruction flattened only the key's group; the final estimate
   * copies the child's, as native {@code CardinalityUpdater::visitOperatorDefault} does.
   */
  private Estimate lookup(QueryPrimaryKeyLookup lookup) {
    LogicalOperator input = lookup.child();
    Estimate child = estimate(input);
    long probes = child.cardinality();
    if (mode == Mode.PLANNING) {
      Schema schema = input.schema();
      for (int pos : schema.groupsInScope()) {
        if (!schema.group(pos).flat()) {
          probes = atLeastOne(truncate(probes * multiplier(child, schema, pos)));
        }
      }
    }
    return new Estimate(probes, add(child.cost(), probes), carried(child, lookup));
  }

  /**
   * A recursive extension without the bound plan in hand: its source rows are the bound node's
   * domain. The hash-join estimate below replaces that input with the join's build cardinality, as
   * native {@code appendRecursiveExtend} does; this form keeps the operator's own estimate
   * well-defined in the estimate table.
   */
  private Estimate recursiveExtend(RecursiveExtend extend) {
    if (mode == Mode.FINAL && !rowsTwin) {
      // Native CardinalityUpdater's default leaves an operator without one child unchanged, so
      // the final estimate keeps the planner's initial 1. The extension-rate formula is the
      // planning estimate and is tested through extensionRate and the planning join.
      return new Estimate(1, 0, Map.of());
    }
    long input = domain(extend.boundNode().internalId());
    return recursiveExtend(extend, input);
  }

  /**
   * Native {@code appendRecursiveExtend}: the extension rate times the bound plan's cardinality.
   * The source cost is charged by the join above it, where the bound plan's cardinality is known,
   * exactly as native sets the probe plan's cost just before appending that join.
   */
  private Estimate recursiveExtend(RecursiveExtend extend, long input) {
    double walks = degreeMoments ? walkRate(extend, input) : Double.NaN;
    double rate = Double.isNaN(walks) ? extensionRate(extend) : walks;
    long output = multiply(rate, input);
    return new Estimate(output, 0, Map.of());
  }

  /** Native {@code estimateHashJoin} for node-ID keys and {@code computeHashJoinCost}. */
  private Estimate hashJoin(HashJoin join) {
    Estimate build = estimate(join.build());
    boolean recursiveProbe =
        (mode == Mode.PLANNING || rowsTwin) && join.probe() instanceof RecursiveExtend;
    Estimate probe =
        recursiveProbe
            ? recursiveExtend((RecursiveExtend) join.probe(), build.cardinality())
            : estimate(join.probe());
    List<PropertyExpression> keys = join.joinNodeIds();
    long flatBuild = flatKeyCardinality(build, join.build().schema(), keys);
    // Native appendMarkJoin keeps the probe cardinality and costs the join with no output;
    // CardinalityUpdater estimates a mark join as any hash join.
    boolean plannedMark = mode == Mode.PLANNING && join.joinType() == JoinType.MARK;
    long output =
        recursiveProbe || plannedMark
            ? probe.cardinality()
            : closed(
                correlated(
                    hashJoinOutput(probe.cardinality(), flatBuild, keys),
                    join.build(),
                    join.probe(),
                    keys),
                join.probe(),
                join.build(),
                keys);
    long probeCost =
        recursiveProbe
            ? saturatingMultiply(build.cardinality(), NativeCostModel.RECURSIVE_EXTEND_SOURCE_COST)
            : probe.cost();
    long cost =
        add(
            add(add(add(probeCost, build.cost()), probe.cardinality()), plannedMark ? 0 : output),
            saturatingMultiply(BUILD_PENALTY, flatBuild));
    if (rowCosts && join.joinType() == JoinType.INNER && !recursiveProbe) {
      cost = Math.max(0, cost - maskedScanSavings(join, probe.cardinality(), flatBuild));
    }
    Map<String, Double> multipliers = new HashMap<>();
    Schema probeSchema = join.probe().schema();
    Schema buildSchema = join.build().schema();
    for (BoundExpression expression : join.schema().expressionsInScope()) {
      String name = expression.uniqueName();
      if (probeSchema.inScope(expression)) {
        put(multipliers, name, probe.multipliers().get(name));
        continue;
      }
      if (join.mark() != null && name.equals(join.mark().uniqueName())) {
        // The mark joins the first probe key's group.
        put(multipliers, name, multiplier(probe, probeSchema, join.schema().groupPos(expression)));
        continue;
      }
      int buildGroup = buildSchema.groupPos(expression);
      Integer probeKeyGroup = probeKeyGroup(buildSchema, probeSchema, keys, buildGroup);
      if (probeKeyGroup != null) {
        put(multipliers, name, multiplier(probe, probeSchema, probeKeyGroup));
      } else if (!buildSchema.group(buildGroup).flat()) {
        put(multipliers, name, build.multipliers().get(name));
      }
    }
    return new Estimate(output, cost, Map.copyOf(multipliers));
  }

  /**
   * With row costs, the rows a filter directly over a full node scan reads: the scan's domain,
   * which native costs leave free however few rows the filter keeps. Zero otherwise.
   */
  private long scannedRows(Filter filter) {
    if (!rowCosts
        || !(filter.child() instanceof ScanNodeTable scan)
        || scan.scanType() != ScanNodeTableType.SCAN
        || seeksByIndex(filter, scan)) {
      return 0;
    }
    return estimate(scan).cardinality();
  }

  /**
   * Whether filter pushdown will turn {@code scan} into an index seek: one table, and a conjunct of
   * {@code filter} equating a property of the scanned node to a literal or parameter, where that
   * property is the primary key or has a secondary index the statistics report usable.
   */
  private boolean seeksByIndex(Filter filter, ScanNodeTable scan) {
    if (scan.tableIds().size() != 1) {
      return false;
    }
    NodeTableStatistics table = statistics.nodeTables().get(scan.tableIds().getFirst());
    if (table == null) {
      return false;
    }
    for (BoundExpression conjunct : PredicateForms.conjuncts(filter.predicate())) {
      if (!PredicateForms.isKeyEquality(conjunct)) {
        continue;
      }
      for (int side = 0; side < 2; side++) {
        BoundExpression value = conjunct.children().get(1 - side);
        if (conjunct.children().get(side) instanceof PropertyExpression property
            && property.variableUniqueName().equals(scan.node().uniqueName())
            && (value instanceof LiteralExpression literal && !literal.isNull()
                || value instanceof ParameterExpression)
            && indexed(property, table)) {
          return true;
        }
      }
    }
    return false;
  }

  private static boolean indexed(PropertyExpression property, NodeTableStatistics table) {
    for (BoundExpression.PropertyInfo info : property.infos()) {
      if (!info.exists()) {
        continue;
      }
      if (info.primaryKey()) {
        return table.primaryKey().mode().isPresent();
      }
      for (PlannerStatistics.SecondaryIndex index : table.secondaryIndexes()) {
        if (index.propertyId() == info.propertyId() && index.mode().isPresent()) {
          return true;
        }
      }
    }
    return false;
  }

  /**
   * With row costs, what build-to-probe masks save on a hash join's probe: a filtered full scan of
   * a key node there reads only the masked rows, at most the build's flat key tuples. The SIP
   * optimizer masks the probe when the build holds a filter or an index scan or is small next to
   * the probe (the SIP optimizer's build-to-probe rule).
   */
  private long maskedScanSavings(HashJoin join, long probeCardinality, long flatBuild) {
    if (!filtersOrSeeks(join.build())
        && probeCardinality / SIP_RATIO <= estimate(join.build()).cardinality()) {
      return 0;
    }
    return maskedScanSavings(join.probe(), join.joinNodeIds(), flatBuild);
  }

  private static boolean filtersOrSeeks(LogicalOperator plan) {
    if (plan instanceof Filter
        || (plan instanceof ScanNodeTable scan && scan.scanType() != ScanNodeTableType.SCAN)) {
      return true;
    }
    for (LogicalOperator child : plan.children()) {
      if (filtersOrSeeks(child)) {
        return true;
      }
    }
    return false;
  }

  private long maskedScanSavings(
      LogicalOperator plan, List<PropertyExpression> keys, long flatBuild) {
    if (plan instanceof Filter filter
        && filter.child() instanceof ScanNodeTable scan
        && keys.contains(scan.node().internalId())) {
      long scanned = scannedRows(filter);
      return scanned - Math.min(scanned, flatBuild);
    }
    long savings = 0;
    for (LogicalOperator child : plan.children()) {
      savings = add(savings, maskedScanSavings(child, keys, flatBuild));
    }
    return savings;
  }

  /** Native {@code estimateHashJoin}: probe times flat build keys over the key domains. */
  private long hashJoinOutput(long probe, long flatBuild, List<PropertyExpression> keys) {
    long denominator = 1;
    for (PropertyExpression key : keys) {
      denominator = saturatingMultiply(denominator, domain(key));
    }
    long product = saturatingMultiply(probe, flatBuild);
    return atLeastOne(
        product != Long.MAX_VALUE && denominator != Long.MAX_VALUE
            ? product / atLeastOne(denominator)
            : exactQuotient(
                BigInteger.valueOf(probe).multiply(BigInteger.valueOf(flatBuild)),
                domainProduct(keys)));
  }

  /**
   * Native {@code planInnerHashJoin}'s candidate cost, read before the join is built: {@code
   * computeHashJoinCost} over the unflattened {@code probe} and {@code build} plans, with the
   * output estimated on them too. Appending the join flattens the inputs first, so the joined
   * plan's cost can exceed this one.
   */
  public long hashJoinCandidateCost(
      LogicalOperator probe, LogicalOperator build, List<PropertyExpression> keys) {
    Estimate probeEstimate = estimate(probe);
    Estimate buildEstimate = estimate(build);
    long flatBuild = flatKeyCardinality(buildEstimate, build.schema(), keys);
    long output =
        closed(
            correlated(
                hashJoinOutput(probeEstimate.cardinality(), flatBuild, keys), build, probe, keys),
            probe,
            build,
            keys);
    return add(
        add(
            add(add(probeEstimate.cost(), buildEstimate.cost()), probeEstimate.cardinality()),
            output),
        saturatingMultiply(BUILD_PENALTY, flatBuild));
  }

  /** The probe key group a build group merges into, or {@code null} for a materialized group. */
  private static Integer probeKeyGroup(
      Schema build, Schema probe, List<PropertyExpression> keys, int buildGroup) {
    for (PropertyExpression key : keys) {
      if (build.groupPos(key) == buildGroup && probe.groupPos(key) >= 0) {
        return probe.groupPos(key);
      }
    }
    return null;
  }

  /**
   * {@code output} times the closure ratios of the cycles a hash join on several keys closes, when
   * cycle counts are on; native's independent estimate otherwise. Not native.
   */
  private long closed(
      long output, LogicalOperator probe, LogicalOperator build, List<PropertyExpression> keys) {
    if (!cycleCounts || keys.size() < 2) {
      return output;
    }
    double ratio = ClosureCycles.hashJoinRatio(statistics, probe, build, keys);
    return ratio == 1.0 ? output : atLeastOne(truncate(Math.min(ratio * output, Long.MAX_VALUE)));
  }

  // Degree moments: not native.

  /**
   * The average degree, in {@code extend}'s direction, of the few nodes the bound node's equality
   * conjuncts pin it to ({@link PlannerStatistics.SeedDegrees}), when a filter below {@code extend}
   * applies every one of those conjuncts; NaN otherwise. The rows below are then those nodes, so
   * their exact degrees replace the table's average and its correlation with how they were reached.
   */
  private double seededRate(Extend extend) {
    PlannerStatistics.SeedDegrees seeds =
        statistics.seedDegrees().get(extend.boundNode().internalId().uniqueName());
    if (seeds == null || !filtersBelow(extend.child()).containsAll(seeds.predicates())) {
      return Double.NaN;
    }
    double sum = 0;
    for (DegreeSlot slot : slots(groups(extend.rel()), extend.direction(), false)) {
      Long degrees = seeds.degreeSums().get(slot);
      if (degrees == null) {
        return Double.NaN;
      }
      sum += degrees;
    }
    return sum / seeds.nodes();
  }

  /** The unique names of the conjuncts the filters of {@code plan} apply. */
  private static Set<String> filtersBelow(LogicalOperator plan) {
    Set<String> names = new HashSet<>();
    collectFilters(plan, names);
    return names;
  }

  private static void collectFilters(LogicalOperator plan, Set<String> names) {
    if (plan instanceof Filter filter) {
      for (BoundExpression conjunct : PredicateForms.conjuncts(filter.predicate())) {
        names.add(conjunct.uniqueName());
      }
    }
    for (LogicalOperator child : plan.children()) {
      collectFilters(child, names);
    }
  }

  /**
   * {@code output} times the {@link #degreeCorrelation} of a single node key's roles on the two
   * sides, when degree moments are on; native's independent estimate otherwise.
   */
  private long correlated(
      long output, LogicalOperator build, LogicalOperator probe, List<PropertyExpression> keys) {
    if (!degreeMoments || keys.size() != 1) {
      return output;
    }
    PropertyExpression key = keys.getFirst();
    double factor =
        degreeCorrelation(key, role(build, key.uniqueName()), role(probe, key.uniqueName()));
    return factor == 1.0 ? output : atLeastOne(truncate(factor * output));
  }

  /**
   * The rate of {@code extend} from a node whose rows below it are already weighted by a degree (it
   * was reached through a relationship, or an earlier extension left it) is the average rate times
   * the correlation of that degree with the departure degree, so that every plan of a pattern
   * estimates its rows alike.
   */
  private double arrivalCorrelation(Extend extend) {
    PropertyExpression bound = extend.boundNode().internalId();
    List<DegreeSlot> earlier = role(extend.child(), bound.uniqueName());
    if (earlier.isEmpty()) {
      return 1.0;
    }
    return degreeCorrelation(
        bound, earlier, slots(groups(extend.rel()), extend.direction(), false));
  }

  /**
   * How much more a node drawn by its degree in {@code a} carries in {@code b} than an average
   * node: {@code nodes * sum(d_a * d_b) / (sum(d_a) * sum(d_b))} over the key's node table, with
   * the degrees of several slots added. One when either role is empty, the key spans several node
   * tables, or a slot has no moments.
   */
  private double degreeCorrelation(
      PropertyExpression nodeId, List<DegreeSlot> a, List<DegreeSlot> b) {
    if (a.isEmpty() || b.isEmpty() || nodeId.infos().size() != 1) {
      return 1.0;
    }
    DegreeMoments moments = statistics.degreeMoments().get(nodeId.infos().getFirst().tableId());
    if (moments == null) {
      return 1.0;
    }
    int[] left = indexes(moments, a);
    int[] right = indexes(moments, b);
    if (left == null || right == null) {
      return 1.0;
    }
    double product = 0;
    for (int i : left) {
      for (int j : right) {
        product += moments.product(i, j);
      }
    }
    double sumLeft = sum(moments, left);
    double sumRight = sum(moments, right);
    if (sumLeft <= 0 || sumRight <= 0 || moments.nodes() == 0) {
      return 1.0;
    }
    return moments.nodes() * product / (sumLeft * sumRight);
  }

  /**
   * The walk rate of a recursive extension over one node table: {@code d1 * r^(k - 1)} walks of
   * each length {@code k} in its bounds, where {@code d1} is the one-hop rate (the seed degree from
   * a single bound row with seed degrees on) and {@code r} the expected degree of a node reached by
   * one hop, from the moments, less the edge it arrived by when the walk goes both ways; at most
   * native's cap, the relationship count times the pattern factor. NaN, meaning native's rate,
   * without moments for the bound table.
   */
  private double walkRate(RecursiveExtend extend, long input) {
    PropertyExpression bound = extend.boundNode().internalId();
    List<PropertyInfo> nbr = extend.nbrNode().internalId().infos();
    if (bound.infos().size() != 1
        || nbr.size() != 1
        || nbr.getFirst().tableId() != bound.infos().getFirst().tableId()) {
      return Double.NaN;
    }
    List<Long> groups = extend.recursive().relTableIds();
    List<DegreeSlot> arrival = slots(groups, extend.direction(), true);
    List<DegreeSlot> departure = slots(groups, extend.direction(), false);
    DegreeMoments moments = statistics.degreeMoments().get(bound.infos().getFirst().tableId());
    if (moments == null) {
      return Double.NaN;
    }
    int[] left = indexes(moments, arrival);
    int[] right = indexes(moments, departure);
    if (left == null || right == null || sum(moments, left) <= 0) {
      return Double.NaN;
    }
    double product = 0;
    for (int i : left) {
      for (int j : right) {
        product += moments.product(i, j);
      }
    }
    double next = product / sum(moments, left);
    if (extend.direction() == ExtendDirection.BOTH) {
      next = Math.max(0, next - 1);
    }
    List<PropertyInfo> rels = new ArrayList<>();
    for (long tableId : groups) {
      rels.add(new PropertyInfo(tableId, false, false, -1));
    }
    List<PropertyInfo> boundInfos = bound.infos();
    double first = 0;
    for (ExtendDirection direction : storageDirections(extend.direction())) {
      first +=
          seedDegrees && input < 2
              ? seedRate(rels, boundInfos, direction)
              : oneHopRate(rels, boundInfos, direction);
    }
    int lower = extend.recursive().lowerBound();
    int upper = Math.max(extend.recursive().upperBound(), 1);
    double total = lower == 0 ? 1 : 0;
    double walks = first;
    for (int length = 1; length <= upper; length++) {
      if (length >= lower) {
        total += walks;
      }
      walks *= next;
    }
    // Native's rate is capped at the relationship count times the pattern factor; so is this one.
    return Math.min(total, relationshipCount(extend) * RECURSIVE_PATTERN_FACTOR);
  }

  /**
   * The degree slots that weight node {@code key}'s rows in {@code plan}: those of the extension
   * that reached it there, otherwise those of an extension from it, otherwise none.
   */
  private static List<DegreeSlot> role(LogicalOperator plan, String key) {
    List<DegreeSlot> arrival = arrival(plan, key);
    return arrival.isEmpty() ? departure(plan, key) : arrival;
  }

  /** The slots of the extension in {@code plan} whose neighbour is {@code key}, or none. */
  private static List<DegreeSlot> arrival(LogicalOperator plan, String key) {
    if (plan instanceof Extend extend && extend.nbrNode().internalId().uniqueName().equals(key)) {
      return slots(groups(extend.rel()), extend.direction(), true);
    }
    if (plan instanceof RecursiveExtend extend
        && extend.nbrNode().internalId().uniqueName().equals(key)) {
      return slots(extend.recursive().relTableIds(), extend.direction(), true);
    }
    for (LogicalOperator child : plan.children()) {
      List<DegreeSlot> found = arrival(child, key);
      if (!found.isEmpty()) {
        return found;
      }
    }
    return List.of();
  }

  /** The slots of the extension in {@code plan} bound on {@code key}, or none. */
  private static List<DegreeSlot> departure(LogicalOperator plan, String key) {
    if (plan instanceof Extend extend && extend.boundNode().internalId().uniqueName().equals(key)) {
      return slots(groups(extend.rel()), extend.direction(), false);
    }
    for (LogicalOperator child : plan.children()) {
      List<DegreeSlot> found = departure(child, key);
      if (!found.isEmpty()) {
        return found;
      }
    }
    return List.of();
  }

  private static List<Long> groups(RelExpression rel) {
    List<Long> groups = new ArrayList<>();
    for (PropertyInfo info : rel.internalId().infos()) {
      groups.add(info.tableId());
    }
    return groups;
  }

  /**
   * The slots of an extension over {@code groups} in {@code direction}, seen from the bound node
   * ({@code arrival} false) or from the neighbour ({@code arrival} true: the reverse direction).
   */
  private static List<DegreeSlot> slots(
      List<Long> groups, ExtendDirection direction, boolean arrival) {
    List<DegreeSlot> slots = new ArrayList<>();
    for (ExtendDirection stored : storageDirections(direction)) {
      ExtendDirection side =
          arrival
              ? (stored == ExtendDirection.FWD ? ExtendDirection.BWD : ExtendDirection.FWD)
              : stored;
      for (long group : groups) {
        slots.add(new DegreeSlot(group, side));
      }
    }
    return slots;
  }

  private static int[] indexes(DegreeMoments moments, List<DegreeSlot> slots) {
    int[] result = new int[slots.size()];
    for (int i = 0; i < result.length; i++) {
      result[i] = moments.indexOf(slots.get(i));
      if (result[i] < 0) {
        return null;
      }
    }
    return result;
  }

  private static double sum(DegreeMoments moments, int[] slots) {
    double total = 0;
    for (int slot : slots) {
      total += moments.sum(slot);
    }
    return total;
  }

  /** Native {@code getJoinKeysFlatCardinality}, unflat key groups in ascending position. */
  private long flatKeyCardinality(Estimate build, Schema schema, List<PropertyExpression> keys) {
    SortedSet<Integer> unflat = new TreeSet<>();
    for (PropertyExpression key : keys) {
      int pos = schema.groupPos(key);
      if (pos >= 0 && !schema.group(pos).flat()) {
        unflat.add(pos);
      }
    }
    long cardinality = build.cardinality();
    for (int pos : unflat) {
      cardinality = truncate(cardinality * multiplier(build, schema, pos));
    }
    return cardinality;
  }

  /** Native {@code estimateIntersect} and {@code computeIntersectCost}. */
  private Estimate intersect(Intersect intersect) {
    Estimate probe = estimate(intersect.probe());
    long filterLike = truncate(probe.cardinality() * NON_EQUALITY_SELECTIVITY);
    long denominator = 1;
    for (PropertyExpression key : intersect.keyNodeIds()) {
      denominator = saturatingMultiply(denominator, domain(key));
    }
    long numerator = probe.cardinality();
    long cost = add(probe.cost(), probe.cardinality());
    for (LogicalOperator build : intersect.builds()) {
      Estimate buildEstimate = estimate(build);
      numerator = saturatingMultiply(numerator, buildEstimate.cardinality());
      cost = add(cost, buildEstimate.cost());
    }
    long independent;
    if (numerator != Long.MAX_VALUE && denominator != Long.MAX_VALUE) {
      independent = numerator / atLeastOne(denominator);
    } else {
      BigInteger exact = BigInteger.valueOf(probe.cardinality());
      for (LogicalOperator build : intersect.builds()) {
        exact = exact.multiply(BigInteger.valueOf(estimate(build).cardinality()));
      }
      independent = exactQuotient(exact, domainProduct(intersect.keyNodeIds()));
    }
    Map<String, Double> multipliers = new HashMap<>();
    for (BoundExpression expression : intersect.probe().schema().expressionsInScope()) {
      put(multipliers, expression.uniqueName(), probe.multipliers().get(expression.uniqueName()));
    }
    long output = Math.min(filterLike, independent);
    if (cycleCounts) {
      Optional<Double> ratio =
          ClosureCycles.intersectRatio(
              statistics,
              intersect.probe(),
              intersect.builds(),
              intersect.keyNodeIds(),
              intersect.intersectNodeId());
      if (ratio.isPresent()) {
        output = closedIntersect(intersect, probe.cardinality(), ratio.get());
      }
    }
    return new Estimate(atLeastOne(output), cost, Map.copyOf(multipliers));
  }

  /**
   * An intersect's output when the closure ratios of its cycles are known: the probe times each
   * build's rate from its key, each build after the first meeting the intersect node with
   * probability one over its domain times the ratio, at most the probe times the smallest rate. A
   * build's rows are its flat cardinality times the multiplier of the intersect node's group: in
   * planning an extension keeps its input cardinality and carries its rate in that multiplier,
   * while the ratio's independence base counts every relationship. Not native.
   */
  private long closedIntersect(Intersect intersect, long probe, double ratio) {
    double rows = probe;
    double smallestRate = Double.POSITIVE_INFINITY;
    for (int i = 0; i < intersect.builds().size(); i++) {
      double rate =
          buildRows(intersect.builds().get(i), intersect.intersectNodeId())
              / atLeastOne(domain(intersect.keyNodeIds().get(i)));
      rows *= rate;
      smallestRate = Math.min(smallestRate, rate);
    }
    rows /=
        Math.pow(atLeastOne(domain(intersect.intersectNodeId())), intersect.builds().size() - 1);
    rows = Math.min(rows * ratio, probe * smallestRate);
    return truncate(Math.min(rows, Long.MAX_VALUE));
  }

  /** A build's rows: its cardinality times the multiplier of {@code nodeId}'s group. */
  private double buildRows(LogicalOperator build, PropertyExpression nodeId) {
    Estimate estimate = estimate(build);
    Schema schema = build.schema();
    int pos = schema.groupPos(nodeId);
    return pos < 0
        ? estimate.cardinality()
        : estimate.cardinality() * multiplier(estimate, schema, pos);
  }

  /** Native {@code estimateCrossProduct}; the cost is probe plus build cardinality. */
  private Estimate crossProduct(CrossProduct crossProduct) {
    Estimate probe = estimate(crossProduct.probe());
    Estimate build = estimate(crossProduct.build());
    Map<String, Double> multipliers = new HashMap<>();
    Schema buildSchema = crossProduct.build().schema();
    for (BoundExpression expression : crossProduct.schema().expressionsInScope()) {
      String name = expression.uniqueName();
      if (crossProduct.probe().schema().inScope(expression)) {
        put(multipliers, name, probe.multipliers().get(name));
      } else if (!buildSchema.group(buildSchema.groupPos(expression)).flat()) {
        put(multipliers, name, build.multipliers().get(name));
      }
    }
    return new Estimate(
        atLeastOne(saturatingMultiply(probe.cardinality(), build.cardinality())),
        add(probe.cardinality(), build.cardinality()),
        Map.copyOf(multipliers));
  }

  /** Native {@code estimateAggregate}: the key-domain product bounded by the input. */
  private long aggregate(Aggregate aggregate, long input) {
    if (aggregate.keys().isEmpty()) {
      return 1;
    }
    double childCardinality = input;
    double product = 1.0;
    for (BoundExpression key : aggregate.keys()) {
      OptionalLong domain = groupKeyDomain(key);
      if (domain.isEmpty()) {
        return input;
      }
      product *= domain.getAsLong();
      if (product >= childCardinality) {
        return input;
      }
    }
    return atLeastOne(truncate(Math.min(product, childCardinality)));
  }

  /**
   * Native {@code getGroupKeyDomain}: node IDs by domain, single-label properties by count. The
   * native {@code LIST_CREATION} product rule is not ported: the binder rejects list creation, so
   * no group key can be one.
   */
  private OptionalLong groupKeyDomain(BoundExpression key) {
    Long domain = nodeDomains.get(key.uniqueName());
    if (domain != null) {
      return OptionalLong.of(domain);
    }
    if (key instanceof PropertyExpression) {
      return distinctValues(key);
    }
    return OptionalLong.empty();
  }

  /**
   * Native {@code getPropertyNumDistinct}: a single-label property of a table with statistics. A
   * column without HyperLogLog reports 0, raised to 1; no count at all is empty.
   */
  /**
   * The operand of a two-operand comparison whose distinct count prices it: native reads the left
   * one; a constant on the left (a literal or parameter) reads the right one instead, so {@code 'x'
   * = n.p} is priced as {@code n.p = 'x'}.
   */
  private static BoundExpression comparedOperand(BoundExpression comparison) {
    BoundExpression left = comparison.children().get(0);
    return left instanceof LiteralExpression || left instanceof ParameterExpression
        ? comparison.children().get(1)
        : left;
  }

  private OptionalLong distinctValues(BoundExpression expression) {
    if (!(expression instanceof PropertyExpression property) || property.infos().size() != 1) {
      return OptionalLong.empty();
    }
    PropertyInfo info = property.infos().getFirst();
    NodeTableStatistics table = statistics.nodeTables().get(info.tableId());
    if (table == null || !info.exists()) {
      return OptionalLong.empty();
    }
    PlannerStatistics.DistinctValues entry = table.distinctValues().get(info.propertyId());
    if (entry == null) {
      return OptionalLong.empty();
    }
    OptionalLong distinct = entry.estimate();
    if (distinct.isEmpty()) {
      propertiesWithoutHyperLogLog.add(property);
      return OptionalLong.of(1);
    }
    return OptionalLong.of(atLeastOne(distinct.getAsLong()));
  }

  /** Native {@code PropertyExpression::isPrimaryKey}: primary key on every bound table. */
  private static boolean isPrimaryKey(BoundExpression expression) {
    if (!(expression instanceof PropertyExpression property)) {
      return false;
    }
    for (PropertyInfo info : property.infos()) {
      if (!info.primaryKey()) {
        return false;
      }
    }
    return true;
  }

  /** Native {@code getOneHopExtensionRate}. */
  private double oneHopRate(
      List<PropertyInfo> rels, List<PropertyInfo> bound, ExtendDirection direction) {
    long boundNodes = 0;
    for (PropertyInfo info : bound) {
      NodeTableStatistics table = statistics.nodeTables().get(info.tableId());
      if (table != null) {
        boundNodes = add(boundNodes, table.cardinality());
      }
    }
    long rows = 0;
    boolean sawStatistics = false;
    boolean allUnique = true;
    for (PropertyInfo info : rels) {
      RelGroupStatistics group = statistics.relGroups().get(info.tableId());
      if (group == null) {
        continue;
      }
      Optional<DirectionStatistics> stats =
          direction == ExtendDirection.FWD ? group.forward() : group.backward();
      if (stats.isEmpty()) {
        continue;
      }
      sawStatistics = true;
      allUnique &= stats.get().boundKeysUnique();
      rows = add(rows, stats.get().numRows());
    }
    double rate = (double) rows / atLeastOne(boundNodes);
    return sawStatistics && allUnique ? Math.min(rate, 1) : rate;
  }

  /**
   * The share of rows a filter {@code NOT(mark)} keeps when its mark join's build is one extension
   * without predicates between the join's two key nodes over a node scan (below projections and
   * flattens): one minus the chance that two nodes of those tables are joined by the edge, {@code
   * extensionRate / |neighbour tables|}, clamped to {@code [0, 1]} (a negated edge between bound
   * nodes usually keeps almost every row; native keeps its fixed 0.1). {@code NaN} for any other
   * filter. Assumes independence: where the pattern before already correlates the two nodes, the
   * true share is lower.
   */
  private double negatedEdgeShare(Filter filter) {
    if (!(filter.predicate() instanceof ScalarFunctionExpression not)
        || not.overload().scalarImplementation() != ScalarImplementation.NOT) {
      return Double.NaN;
    }
    String mark = not.children().getFirst().uniqueName();
    LogicalOperator below = filter.child();
    while (below instanceof Filter || below instanceof Projection || below instanceof Flatten) {
      below = below.children().getFirst();
    }
    if (!(below instanceof HashJoin join)
        || join.joinType() != JoinType.MARK
        || join.mark() == null
        || !join.mark().uniqueName().equals(mark)
        || join.joinNodeIds().size() != 2
        || !join.valueConditions().isEmpty()) {
      return Double.NaN;
    }
    LogicalOperator build = join.build();
    while (build instanceof Projection projection) {
      build = projection.child();
    }
    if (!(build instanceof Extend extend) || !extend.pushedPredicates().isEmpty()) {
      return Double.NaN;
    }
    LogicalOperator scan = extend.child();
    while (scan instanceof Projection || scan instanceof Flatten) {
      scan = scan.children().getFirst();
    }
    String key0 = join.joinNodeIds().get(0).variableUniqueName();
    String key1 = join.joinNodeIds().get(1).variableUniqueName();
    String bound = extend.boundNode().uniqueName();
    String neighbour = extend.nbrNode().uniqueName();
    if (!(scan instanceof ScanNodeTable)
        || !((bound.equals(key0) && neighbour.equals(key1))
            || (bound.equals(key1) && neighbour.equals(key0)))) {
      return Double.NaN;
    }
    long neighbours = 0;
    for (PropertyInfo info : extend.nbrNode().internalId().infos()) {
      NodeTableStatistics table = statistics.nodeTables().get(info.tableId());
      neighbours = add(neighbours, table == null ? 0 : table.cardinality());
    }
    double density = extensionRate(extend) / atLeastOne(neighbours);
    return cppMin(1.0, cppMax(0.0, 1.0 - density));
  }

  /** The domain of a node internal ID: the summed cardinality of its tables. */
  private long domain(PropertyExpression nodeId) {
    Long domain = nodeDomains.get(nodeId.uniqueName());
    if (domain != null) {
      return domain;
    }
    long result = 0;
    for (PropertyInfo info : nodeId.infos()) {
      NodeTableStatistics table = statistics.nodeTables().get(info.tableId());
      result = add(result, table == null ? 0 : table.cardinality());
    }
    return result;
  }

  // Group multipliers.

  /** The multiplier of group {@code pos} of {@code schema}, the schema of {@code estimate}. */
  private static double multiplier(Estimate estimate, Schema schema, int pos) {
    for (BoundExpression expression : schema.expressionsInScope(pos)) {
      Double multiplier = estimate.multipliers().get(expression.uniqueName());
      if (multiplier != null) {
        return multiplier;
      }
    }
    return 1;
  }

  /**
   * The child's multipliers of the expressions {@code operator} keeps in scope. A sink that
   * re-groups its input (order-by, accumulate) gives flat payloads a new group of multiplier one,
   * as native {@code SinkOperatorUtil::mergeSchema} does.
   */
  private static Map<String, Double> carried(Estimate child, LogicalOperator operator) {
    if (child.multipliers().isEmpty()) {
      return Map.of();
    }
    boolean sink = operator instanceof OrderBy || operator instanceof Accumulate;
    Schema input = operator.children().getFirst().schema();
    Map<String, Double> result = new HashMap<>();
    for (BoundExpression expression : operator.schema().expressionsInScope()) {
      int pos = input.groupPos(expression);
      if (sink && pos >= 0 && input.group(pos).flat()) {
        continue;
      }
      put(result, expression.uniqueName(), child.multipliers().get(expression.uniqueName()));
    }
    return Map.copyOf(result);
  }

  private static void put(Map<String, Double> multipliers, String name, Double multiplier) {
    if (multiplier != null && multiplier != 1.0) {
      multipliers.put(name, multiplier);
    }
  }

  private BigInteger domainProduct(List<PropertyExpression> keys) {
    BigInteger product = BigInteger.ONE;
    for (PropertyExpression key : keys) {
      product = product.multiply(BigInteger.valueOf(domain(key)));
    }
    return product;
  }

  // cardinality_t arithmetic.

  /**
   * The integer quotient of products that overflow {@code long}, saturated. Only the overflow path
   * takes it: saturating each product first would divide the saturated value instead.
   */
  static long exactQuotient(BigInteger numerator, BigInteger denominator) {
    BigInteger quotient = numerator.divide(denominator.max(BigInteger.ONE));
    return quotient.bitLength() < Long.SIZE ? quotient.longValue() : Long.MAX_VALUE;
  }

  public static long atLeastOne(long value) {
    return value == 0 ? 1 : value;
  }

  /** A double estimate truncated toward zero; Java's narrowing saturates beyond the long range. */
  static long truncate(double value) {
    return (long) value;
  }

  static long add(long a, long b) {
    long sum = a + b;
    return ((a ^ sum) & (b ^ sum)) < 0 ? Long.MAX_VALUE : sum;
  }

  public static long saturatingMultiply(long a, long b) {
    long high = Math.multiplyHigh(a, b);
    long low = a * b;
    return high != 0 || low < 0 ? Long.MAX_VALUE : low;
  }
}
