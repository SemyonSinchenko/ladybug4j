package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.NodeExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundRegularQuery;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.CardinalityEstimator;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.CardinalityEstimator.Mode;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.CostBasedRetention;
import io.github.semyonsinchenko.ladybug4j.planner.EnumeratedPlans;
import io.github.semyonsinchenko.ladybug4j.planner.JoinOrderEnumerator;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.StatementPlanning;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.EmptyResult;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Filter;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.PhysicalAlternative.SemiMaskCandidate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipDirection;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;

/**
 * Ladybug4j step 0: native chooses join order inside its statistics-aware planner; the Ladybug4j
 * planner is statistics-free, so the optimizer re-plans. Each query graph is enumerated with
 * cost-aware retention under the native cost model, the cheapest complete plan wins with ties kept
 * in enumeration order, and the statement is assembled through the public planner assembly. Without
 * usable statistics the planner's reference join order stays. A graph that binds no table keeps its
 * empty result, as native {@code appendEmptyResult} does.
 *
 * <p>With the subplan trace on, the trace also lists every retained subplan of every enumerated
 * query graph with its planning cardinality and cost, for comparing join order with native's.
 */
final class JoinOrderStep implements OptimizerRule {

  /** Which nodes a match clause shares with the plan before it get domains capped by that plan. */
  enum CorrelatedDomains {
    /** Every such node, at the plan before's cardinality, as native {@code rectifyCardinality}. */
    CAPPED,
    /** None ({@link UncappedCorrelatedDomains}). */
    UNCAPPED,
    /**
     * Those of a clause whose capped plan the plan before masks by probe-to-build SIP ({@link
     * MaskedCorrelatedDomains}).
     */
    CAPPED_WHERE_MASKED
  }

  private final boolean traceSubplans;

  /**
   * Whether the aggregate keys that {@link AggregateKeysByNodeId} will replace are left out of the
   * enumerated scans and joined in above each chosen graph plan, so join order is chosen for the
   * internal IDs the rule groups by rather than for the key payloads.
   */
  private final boolean withholdAggregateKeys;

  /** Whether plans are costed by batches and bytes ({@link BatchByteCostModel}). */
  private final boolean batchesAndBytes;

  /**
   * Whether native's costs credit semi-masked probe pipelines their masked share ({@link
   * SemiMaskedNativeCostModel}); batches and bytes, which credit the same share, take precedence.
   */
  private final boolean semiMaskedShares;

  /**
   * Whether join-order estimates give {@code IS NOT NULL} and {@code <>} the shares of rows
   * estimates ({@link NotNullAndInequalityShares}).
   */
  private final boolean predicateShares;

  /**
   * Whether join-order estimates give an extension from a single bound node the seed degree ({@link
   * SeedDegreeEstimates}).
   */
  private final boolean seedDegrees;

  /** Whether join-order estimates read degree moments ({@link DegreeMomentEstimates}). */
  private final boolean degreeMoments;

  /** Whether join-order estimates read sampled cycle counts ({@link ClosureSampleEstimates}). */
  private final boolean cycleCounts;

  /**
   * Whether a greedy plan's cost bounds each graph's enumeration ({@link GreedyJoinOrderBound});
   * applied only under native's costs, whose plan cost is at least its children's.
   */
  private final boolean greedyBound;

  /** How a correlated match clause's node domains are capped; see {@link CorrelatedDomains}. */
  private final CorrelatedDomains correlatedDomains;

  /**
   * Whether native's costs count a two-key closing join's masked build at its share ({@link
   * MaskedClosingBuilds}).
   */
  private final boolean maskedClosingBuilds;

  /**
   * Whether native's costs price to-one extensions without the flatten ({@link
   * ToOneExtensionCosts}).
   */
  private final boolean toOneExtensions;

  /**
   * Whether join-order estimates keep a negated edge's pair density under its filter ({@link
   * NegatedEdgeDensity}).
   */
  private final boolean negatedEdges;

  /**
   * Whether join-order costs count only the input rows of an extension whose earlier lists from the
   * same bound node are not empty ({@link EmptyListCosts}; with degree moments only).
   */
  private final boolean emptyLists;

  /**
   * Whether cost ties are broken by {@link CanonicalTieOrder} instead of enumeration order ({@link
   * CanonicalJoinOrderTies}).
   */
  private final boolean canonicalTies;

  JoinOrderStep() {
    this(
        false,
        false,
        false,
        false,
        false,
        false,
        false,
        false,
        false,
        CorrelatedDomains.CAPPED,
        false,
        false,
        false,
        false,
        false);
  }

  JoinOrderStep(
      boolean traceSubplans,
      boolean withholdAggregateKeys,
      boolean batchesAndBytes,
      boolean semiMaskedShares,
      boolean predicateShares,
      boolean seedDegrees,
      boolean degreeMoments,
      boolean cycleCounts,
      boolean greedyBound,
      CorrelatedDomains correlatedDomains,
      boolean maskedClosingBuilds,
      boolean toOneExtensions,
      boolean negatedEdges,
      boolean emptyLists,
      boolean canonicalTies) {
    this.traceSubplans = traceSubplans;
    this.withholdAggregateKeys = withholdAggregateKeys;
    this.batchesAndBytes = batchesAndBytes;
    this.semiMaskedShares = semiMaskedShares;
    this.predicateShares = predicateShares;
    this.seedDegrees = seedDegrees;
    this.degreeMoments = degreeMoments;
    this.cycleCounts = cycleCounts;
    this.greedyBound = greedyBound;
    this.correlatedDomains = correlatedDomains;
    this.maskedClosingBuilds = maskedClosingBuilds;
    this.toOneExtensions = toOneExtensions;
    this.negatedEdges = negatedEdges;
    this.emptyLists = emptyLists;
    this.canonicalTies = canonicalTies;
  }

  /** This step with the subplan trace on. */
  JoinOrderStep withSubplanTrace() {
    return new JoinOrderStep(
        true,
        withholdAggregateKeys,
        batchesAndBytes,
        semiMaskedShares,
        predicateShares,
        seedDegrees,
        degreeMoments,
        cycleCounts,
        greedyBound,
        correlatedDomains,
        maskedClosingBuilds,
        toOneExtensions,
        negatedEdges,
        emptyLists,
        canonicalTies);
  }

  /** This step withholding the keys {@link AggregateKeysByNodeId} replaces. */
  JoinOrderStep withheldAggregateKeys() {
    return new JoinOrderStep(
        traceSubplans,
        true,
        batchesAndBytes,
        semiMaskedShares,
        predicateShares,
        seedDegrees,
        degreeMoments,
        cycleCounts,
        greedyBound,
        correlatedDomains,
        maskedClosingBuilds,
        toOneExtensions,
        negatedEdges,
        emptyLists,
        canonicalTies);
  }

  /** This step costing plans by batches and bytes, for {@link BatchAndByteJoinCost}. */
  JoinOrderStep withBatchesAndBytes() {
    return new JoinOrderStep(
        traceSubplans,
        withholdAggregateKeys,
        true,
        semiMaskedShares,
        predicateShares,
        seedDegrees,
        degreeMoments,
        cycleCounts,
        greedyBound,
        correlatedDomains,
        maskedClosingBuilds,
        toOneExtensions,
        negatedEdges,
        emptyLists,
        canonicalTies);
  }

  /** This step crediting semi-masked probes in native's costs, for {@link SemiMaskedJoinCost}. */
  JoinOrderStep withSemiMaskedShares() {
    return new JoinOrderStep(
        traceSubplans,
        withholdAggregateKeys,
        batchesAndBytes,
        true,
        predicateShares,
        seedDegrees,
        degreeMoments,
        cycleCounts,
        greedyBound,
        correlatedDomains,
        maskedClosingBuilds,
        toOneExtensions,
        negatedEdges,
        emptyLists,
        canonicalTies);
  }

  /**
   * This step estimating null tests and inequalities by rows shares, for {@link
   * NotNullAndInequalityShares}.
   */
  JoinOrderStep withPredicateShares() {
    return new JoinOrderStep(
        traceSubplans,
        withholdAggregateKeys,
        batchesAndBytes,
        semiMaskedShares,
        true,
        seedDegrees,
        degreeMoments,
        cycleCounts,
        greedyBound,
        correlatedDomains,
        maskedClosingBuilds,
        toOneExtensions,
        negatedEdges,
        emptyLists,
        canonicalTies);
  }

  /**
   * This step estimating single-node extensions by seed degrees, for {@link SeedDegreeEstimates}.
   */
  JoinOrderStep withSeedDegrees() {
    return new JoinOrderStep(
        traceSubplans,
        withholdAggregateKeys,
        batchesAndBytes,
        semiMaskedShares,
        predicateShares,
        true,
        degreeMoments,
        cycleCounts,
        greedyBound,
        correlatedDomains,
        maskedClosingBuilds,
        toOneExtensions,
        negatedEdges,
        emptyLists,
        canonicalTies);
  }

  /** This step estimating with degree moments, for {@link DegreeMomentEstimates}. */
  JoinOrderStep withDegreeMoments() {
    return new JoinOrderStep(
        traceSubplans,
        withholdAggregateKeys,
        batchesAndBytes,
        semiMaskedShares,
        predicateShares,
        seedDegrees,
        true,
        cycleCounts,
        greedyBound,
        correlatedDomains,
        maskedClosingBuilds,
        toOneExtensions,
        negatedEdges,
        emptyLists,
        canonicalTies);
  }

  /** This step estimating with sampled cycle counts, for {@link ClosureSampleEstimates}. */
  JoinOrderStep withCycleCounts() {
    return new JoinOrderStep(
        traceSubplans,
        withholdAggregateKeys,
        batchesAndBytes,
        semiMaskedShares,
        predicateShares,
        seedDegrees,
        degreeMoments,
        true,
        greedyBound,
        correlatedDomains,
        maskedClosingBuilds,
        toOneExtensions,
        negatedEdges,
        emptyLists,
        canonicalTies);
  }

  /** This step bounding enumeration by a greedy plan's cost, for {@link GreedyJoinOrderBound}. */
  JoinOrderStep withGreedyBound() {
    return new JoinOrderStep(
        traceSubplans,
        withholdAggregateKeys,
        batchesAndBytes,
        semiMaskedShares,
        predicateShares,
        seedDegrees,
        degreeMoments,
        cycleCounts,
        true,
        correlatedDomains,
        maskedClosingBuilds,
        toOneExtensions,
        negatedEdges,
        emptyLists,
        canonicalTies);
  }

  /**
   * This step capping correlated nodes' domains as {@code domains} says, for {@link
   * UncappedCorrelatedDomains} and {@link MaskedCorrelatedDomains}.
   */
  JoinOrderStep withCorrelatedDomains(CorrelatedDomains domains) {
    return new JoinOrderStep(
        traceSubplans,
        withholdAggregateKeys,
        batchesAndBytes,
        semiMaskedShares,
        predicateShares,
        seedDegrees,
        degreeMoments,
        cycleCounts,
        greedyBound,
        domains,
        maskedClosingBuilds,
        toOneExtensions,
        negatedEdges,
        emptyLists,
        canonicalTies);
  }

  /** This step counting masked closing builds at their share, for {@link MaskedClosingBuilds}. */
  JoinOrderStep withMaskedClosingBuilds() {
    return new JoinOrderStep(
        traceSubplans,
        withholdAggregateKeys,
        batchesAndBytes,
        semiMaskedShares,
        predicateShares,
        seedDegrees,
        degreeMoments,
        cycleCounts,
        greedyBound,
        correlatedDomains,
        true,
        toOneExtensions,
        negatedEdges,
        emptyLists,
        canonicalTies);
  }

  /** This step costing to-one extensions by their output, for {@link ToOneExtensionCosts}. */
  JoinOrderStep withToOneExtensions() {
    return new JoinOrderStep(
        traceSubplans,
        withholdAggregateKeys,
        batchesAndBytes,
        semiMaskedShares,
        predicateShares,
        seedDegrees,
        degreeMoments,
        cycleCounts,
        greedyBound,
        correlatedDomains,
        maskedClosingBuilds,
        true,
        negatedEdges,
        emptyLists,
        canonicalTies);
  }

  /** This step estimating negated edges by their pair density, for {@link NegatedEdgeDensity}. */
  JoinOrderStep withNegatedEdges() {
    return new JoinOrderStep(
        traceSubplans,
        withholdAggregateKeys,
        batchesAndBytes,
        semiMaskedShares,
        predicateShares,
        seedDegrees,
        degreeMoments,
        cycleCounts,
        greedyBound,
        correlatedDomains,
        maskedClosingBuilds,
        toOneExtensions,
        true,
        emptyLists,
        canonicalTies);
  }

  /** This step costing extensions by their live input rows, for {@link EmptyListCosts}. */
  JoinOrderStep withEmptyLists() {
    return new JoinOrderStep(
        traceSubplans,
        withholdAggregateKeys,
        batchesAndBytes,
        semiMaskedShares,
        predicateShares,
        seedDegrees,
        degreeMoments,
        cycleCounts,
        greedyBound,
        correlatedDomains,
        maskedClosingBuilds,
        toOneExtensions,
        negatedEdges,
        true,
        canonicalTies);
  }

  /** This step breaking cost ties canonically, for {@link CanonicalJoinOrderTies}. */
  JoinOrderStep withCanonicalTies() {
    return new JoinOrderStep(
        traceSubplans,
        withholdAggregateKeys,
        batchesAndBytes,
        semiMaskedShares,
        predicateShares,
        seedDegrees,
        degreeMoments,
        cycleCounts,
        greedyBound,
        correlatedDomains,
        maskedClosingBuilds,
        toOneExtensions,
        negatedEdges,
        emptyLists,
        true);
  }

  @Override
  public String name() {
    return "JoinOrder";
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, RuleContext context) {
    if (context.estimator().isEmpty()) {
      context.reason(context.statisticsState() + ": reference join order kept");
      return root;
    }
    CardinalityEstimator estimator = context.estimator().get();
    JoinOrderCostModel model = model(estimator, context);
    if (batchesAndBytes) {
      context.reason("join order costed by estimated batches and bytes");
    } else if (semiMaskedShares) {
      context.reason("join order costed with semi-masked probe pipelines at their masked share");
    } else if (maskedClosingBuilds) {
      context.reason("join order counts probe-masked closing builds at their masked share");
    }
    if (toOneExtensions && !batchesAndBytes && !semiMaskedShares) {
      context.reason("join order costs to-one extensions by their output");
    }
    if (predicateShares) {
      context.reason("join-order estimates keep 0.9 for IS NOT NULL and 1 - 1/distinct for <>");
    }
    if (seedDegrees) {
      context.reason("join-order estimates give single-node extensions the seed degree");
    }
    if (degreeMoments) {
      context.reason("join-order estimates weight nodes reached through relationships by degree");
    }
    if (cycleCounts) {
      context.reason("join-order estimates scale joins closing cycles by sampled cycle counts");
    }
    if (negatedEdges) {
      context.reason("join-order estimates keep one minus a negated edge's pair density");
    }
    // The bound prunes by plan cost, which needs a cost at least the children's: native's.
    boolean bounded = greedyBound && model instanceof NativeCostModel;
    if (bounded) {
      context.reason("join-order enumeration bounded by a greedy plan's cost");
    } else if (greedyBound) {
      context.reason("greedy join-order bound skipped: the cost profile credits masked shares");
    }
    StatementPlanning planning = StatementPlanning.of(context.statement());
    List<LogicalOperator> reference = Planner.referenceGraphPlans(planning);
    List<LogicalOperator> chosen = new ArrayList<>();
    Map<NodeExpression, List<PropertyExpression>> withheld =
        withholdAggregateKeys
            ? AggregateKeysByNodeId.withheldKeys(context.statement())
            : new LinkedHashMap<>();
    Set<String> withheldNames = new HashSet<>();
    withheld.forEach(
        (node, properties) -> {
          for (PropertyExpression property : properties) {
            withheldNames.add(property.uniqueName());
          }
        });
    if (!withheld.isEmpty()) {
      context.reason("aggregate keys withheld from join order: " + withheldNames);
    }
    if (context.statement() instanceof BoundRegularQuery query
        && query.singleQueries().size() == 1) {
      // Clause by clause: a clause's correlated nodes are estimated with their domains capped by
      // the plan before it, as native planRegularMatch and planOptionalMatch rectify them.
      for (int clause = 0; clause < Planner.clauseCount(planning); clause++) {
        Trial adopted = null;
        if (clause > 0) {
          boolean capDomains =
              switch (correlatedDomains) {
                case CAPPED -> true;
                case UNCAPPED -> false;
                case CAPPED_WHERE_MASKED -> {
                  adopted =
                      domainCapTrial(
                          context, planning, reference, chosen, withheld, clause, bounded);
                  yield adopted == null || adopted.capped();
                }
              };
          rectifyCorrelated(context, planning, estimator, chosen, clause, capDomains);
        }
        if (adopted != null) {
          // The trial enumerated the clause under the domains just set; its candidates are this
          // step's.
          choose(context, adopted.model(), reference, adopted.enumerated(), chosen, withheld);
          continue;
        }
        choose(
            context,
            model,
            reference,
            JoinOrderEnumerator.enumerateClause(
                planning, clause, retention(model), model, withheldNames, bounded),
            chosen,
            withheld);
      }
    } else {
      choose(
          context,
          model,
          reference,
          JoinOrderEnumerator.enumerate(planning, retention(model), model, withheldNames, bounded),
          chosen,
          withheld);
    }
    LogicalPlan assembled = Planner.assemble(planning, chosen);
    return assembled.root().equals(root) ? root : assembled.root();
  }

  /** Cost-based retention under {@code model}, breaking ties canonically when asked to. */
  private CostBasedRetention retention(JoinOrderCostModel model) {
    return new CostBasedRetention(model, canonicalTies ? new CanonicalTieOrder(model) : null);
  }

  /**
   * The join-order cost model over {@code estimator}. The corrected estimator only costs
   * candidates; correlated-domain rectification and every later estimate read the native one.
   */
  private JoinOrderCostModel model(CardinalityEstimator estimator, RuleContext context) {
    CardinalityEstimator costed =
        predicateShares || seedDegrees || degreeMoments || cycleCounts || negatedEdges
            ? estimator.withCorrections(
                predicateShares, seedDegrees, degreeMoments, cycleCounts, negatedEdges)
            : estimator;
    if (emptyLists && degreeMoments) {
      costed = costed.withEmptyLists();
    }
    return batchesAndBytes
        ? new BatchByteCostModel(costed)
        : semiMaskedShares
            ? new SemiMaskedNativeCostModel(costed)
            : new NativeCostModel(
                costed, maskedClosingBuilds, toOneExtensions ? context.statistics() : null);
  }

  /**
   * {@link MaskedCorrelatedDomains}: the trial planning of match clause {@code clause} whose
   * domains, capped or not, the step takes for it, or {@code null} when the clause keeps native's
   * cap without a trial. The cap estimates the clause's scans of its correlated nodes as if the
   * plan before masked them, which holds only when the clause's join with the plan before takes
   * probe-to-build SIP. The clause is planned on a copy of the estimator, and the passes that
   * decide that join's SIP run on a copy of the plan through it ({@link #trial}).
   *
   * <p>The cap stays when the plan before masks the capped plan. Otherwise the clause is planned
   * uncapped too, and the cap goes when the plan before does not mask that plan either: the clause
   * then reads its tables whatever its order, and the cap only misleads the order. When the plan
   * before masks the uncapped plan alone, the cap goes only for a selective mask: the plan before
   * is {@code SIP_RATIO} times smaller than the smallest correlated node domain, native's own test
   * of a side worth masking with. Pricing each plan under the domains its own SIP direction makes
   * true does not separate the two there: native costs do not read the domain of an extension's
   * neighbour, where such a mask lands, so the masked plan costs the same capped and uncapped. A
   * correlated optional leg keeps the cap: its correlated nodes come from an expressions scan of
   * the plan before, not from their tables.
   */
  private Trial domainCapTrial(
      RuleContext context,
      StatementPlanning planning,
      List<LogicalOperator> reference,
      List<LogicalOperator> chosen,
      Map<NodeExpression, List<PropertyExpression>> withheld,
      int clause,
      boolean bounded) {
    if (Planner.correlatedClauseNodeIds(planning, clause).isEmpty()) {
      return null;
    }
    if (!Planner.correlatedClauseExpressions(planning, clause).isEmpty()) {
      context.reason("clause " + clause + ": a correlated leg, its domains stay capped");
      return null;
    }
    Trial capped = trial(context, planning, reference, chosen, withheld, clause, bounded, true);
    if (capped.masked()) {
      context.reason("clause " + clause + ": the plan before masks its capped plan");
      return capped;
    }
    Trial uncapped = trial(context, planning, reference, chosen, withheld, clause, bounded, false);
    if (!uncapped.masked()) {
      context.reason(
          "clause " + clause + ": the plan before masks neither its capped nor its uncapped plan");
      return uncapped;
    }
    CardinalityEstimator estimator = context.estimator().orElseThrow();
    long outer = estimator.cardinality(Planner.clausePrefix(planning, chosen, clause));
    long domain = Long.MAX_VALUE;
    for (String nodeId : Planner.correlatedClauseNodeIds(planning, clause)) {
      domain = Math.min(domain, estimator.nodeDomain(nodeId).orElse(Long.MAX_VALUE));
    }
    boolean selective =
        CardinalityEstimator.saturatingMultiply(outer, CardinalityEstimator.SIP_RATIO) < domain;
    context.reason(
        "clause "
            + clause
            + ": the plan before masks its uncapped plan only, keeping "
            + outer
            + " of a domain of "
            + domain
            + (selective ? "; domains not capped" : "; domains capped"));
    return selective ? uncapped : capped;
  }

  /**
   * One trial planning of a correlated clause by {@link #domainCapTrial}: whether its domains were
   * capped, the cost model and the enumerated candidates of its graphs under those domains, and
   * whether the plan before masks its chosen plan.
   */
  private record Trial(
      boolean capped, JoinOrderCostModel model, List<EnumeratedPlans> enumerated, boolean masked) {}

  /**
   * Plans match clause {@code clause} on a copy of the estimator, its correlated nodes' domains
   * capped at the plan before's cardinality when {@code capDomains}, and runs the passes that
   * decide the SIP of the clause's join with the plan before ({@link PlannerSipProhibitions},
   * {@link RemoveFactorizationRewriter}, {@link HashJoinSipOptimizer}) on a copy of the plan
   * through the clause: whether that join takes probe-to-build SIP, so that the plan before masks
   * the clause.
   */
  private Trial trial(
      RuleContext context,
      StatementPlanning planning,
      List<LogicalOperator> reference,
      List<LogicalOperator> chosen,
      Map<NodeExpression, List<PropertyExpression>> withheld,
      int clause,
      boolean bounded,
      boolean capDomains) {
    CardinalityEstimator trial = context.estimator().orElseThrow().withMode(Mode.PLANNING);
    if (capDomains) {
      long outer = trial.cardinality(Planner.clausePrefix(planning, chosen, clause));
      for (String nodeId : Planner.correlatedClauseNodeIds(planning, clause)) {
        trial.rectifyDomain(nodeId, outer);
      }
    }
    RuleContext silent = new TrialContext(context, trial);
    JoinOrderCostModel model = model(trial, silent);
    List<LogicalOperator> trialChosen = new ArrayList<>(chosen);
    Set<String> withheldNames = new HashSet<>();
    withheld.forEach(
        (node, properties) -> {
          for (PropertyExpression property : properties) {
            withheldNames.add(property.uniqueName());
          }
        });
    List<EnumeratedPlans> enumerated =
        JoinOrderEnumerator.enumerateClause(
            planning, clause, retention(model), model, withheldNames, bounded);
    choose(silent, model, reference, enumerated, trialChosen, new LinkedHashMap<>(withheld));
    LogicalOperator plan = Planner.clausePlan(planning, trialChosen, clause);
    plan = new PlannerSipProhibitions().apply(plan, silent);
    plan = new RemoveFactorizationRewriter().apply(plan, silent);
    plan = new HashJoinSipOptimizer().apply(plan, silent);
    while (plan instanceof Filter filter) {
      plan = filter.child();
    }
    boolean masked =
        plan instanceof HashJoin join && join.sipInfo().direction() == SipDirection.PROBE_TO_BUILD;
    return new Trial(capDomains, model, enumerated, masked);
  }

  /**
   * The context of a trial planning in {@link #trial}: {@code context}'s inputs with {@code trial},
   * the trial's estimator copy, and no trace lines.
   */
  private record TrialContext(RuleContext context, CardinalityEstimator trial)
      implements RuleContext {

    @Override
    public BoundStatement statement() {
      return context.statement();
    }

    @Override
    public Optional<PlannerStatistics> statistics() {
      return context.statistics();
    }

    @Override
    public String statisticsState() {
      return context.statisticsState();
    }

    @Override
    public Optional<CardinalityEstimator> estimator() {
      return Optional.of(trial);
    }

    @Override
    public void reason(String reason) {}
  }

  /**
   * Native {@code rectifyCardinality} for the correlated nodes of match clause {@code clause}: each
   * node of its query graphs that the plan before binds gets a domain of at most that plan's
   * cardinality, unless {@code capDomains} is false ({@link CorrelatedDomains}), and a correlated
   * optional leg's expressions scan is estimated at it.
   */
  private static void rectifyCorrelated(
      RuleContext context,
      StatementPlanning planning,
      CardinalityEstimator estimator,
      List<LogicalOperator> chosen,
      int clause,
      boolean capDomains) {
    Set<String> correlated = Planner.correlatedClauseNodeIds(planning, clause);
    List<String> scanned = Planner.correlatedClauseExpressions(planning, clause);
    if (correlated.isEmpty() && scanned.isEmpty()) {
      return;
    }
    long outer = estimator.cardinality(Planner.clausePrefix(planning, chosen, clause));
    if (capDomains) {
      for (String nodeId : correlated) {
        estimator.rectifyDomain(nodeId, outer);
      }
    }
    for (String expression : scanned) {
      estimator.rectifyCorrelated(expression, outer);
    }
    context.reason(
        "clause "
            + clause
            + (capDomains || correlated.isEmpty()
                ? ": correlated node domains capped at " + outer
                : ": correlated node domains not capped"));
  }

  /**
   * Appends the cheapest enumerated plan of each graph, numbering graphs after {@code chosen}. The
   * first plan that binds a node of {@code withheld} joins that node's table for its withheld
   * properties on top; the node is then removed from {@code withheld}.
   */
  private void choose(
      RuleContext context,
      JoinOrderCostModel model,
      List<LogicalOperator> reference,
      List<EnumeratedPlans> enumerated,
      List<LogicalOperator> chosen,
      Map<NodeExpression, List<PropertyExpression>> withheld) {
    for (EnumeratedPlans plans : enumerated) {
      int graph = chosen.size();
      if (reference.get(graph) instanceof EmptyResult) {
        context.reason("graph " + graph + " binds no table: empty result kept");
        chosen.add(reference.get(graph));
        continue;
      }
      if (traceSubplans) {
        traceSubplans(context, model, graph, plans);
      }
      CanonicalTieOrder ties = canonicalTies ? new CanonicalTieOrder(model) : null;
      int best = 0;
      long bestCost = model.cost(plans.plans().getFirst());
      for (int i = 1; i < plans.plans().size(); i++) {
        long cost = model.cost(plans.plans().get(i));
        if (cost < bestCost
            || (ties != null
                && cost == bestCost
                && ties.compare(plans.plans().get(i), plans.plans().get(best)) < 0)) {
          best = i;
          bestCost = cost;
        }
      }
      LogicalOperator plan = plans.plans().get(best);
      context.reason(
          "graph "
              + graph
              + ": plan "
              + (best + 1)
              + " of "
              + plans.plans().size()
              + ", cost "
              + bestCost
              + ", "
              + new LogicalPlan(plan, context.statement().statementResult()).encodeJoin());
      if (plans.truncated()) {
        context.reason(
            "graph " + graph + ": enumeration truncated per level " + plans.truncatedPerLevel());
      }
      chosen.add(fetchWithheld(plan, withheld));
    }
  }

  /**
   * {@code plan} with a hash join, per node of {@code withheld} it binds, of the node's table for
   * its withheld properties; such nodes are removed from {@code withheld}.
   */
  private static LogicalOperator fetchWithheld(
      LogicalOperator plan, Map<NodeExpression, List<PropertyExpression>> withheld) {
    LogicalOperator result = plan;
    var entries = withheld.entrySet().iterator();
    while (entries.hasNext()) {
      var entry = entries.next();
      NodeExpression node = entry.getKey();
      if (!plan.schema().inScope(node.internalId())) {
        continue;
      }
      List<PropertyExpression> properties = entry.getValue();
      ScanNodeTable scan =
          new ScanNodeTable(
              node,
              List.of(properties.getFirst().infos().getFirst().tableId()),
              properties,
              List.of());
      result =
          new HashJoin(
              List.of(node.internalId()),
              result,
              scan,
              List.of(new SemiMaskCandidate(node.internalId())));
      entries.remove();
    }
    return result;
  }

  private static void traceSubplans(
      RuleContext context, JoinOrderCostModel model, int graph, EnumeratedPlans plans) {
    for (EnumeratedPlans.RetainedSubgraph subgraph : plans.retained()) {
      for (LogicalOperator plan : subgraph.plans()) {
        context.reason(
            "graph "
                + graph
                + " subplan level "
                + subgraph.level()
                + " nodes "
                + subgraph.nodes()
                + " rels "
                + subgraph.rels()
                + ": cardinality "
                + model.cardinality(plan)
                + ", cost "
                + model.cost(plan)
                + ", "
                + new LogicalPlan(plan, context.statement().statementResult()).encodeJoin());
      }
    }
  }
}
