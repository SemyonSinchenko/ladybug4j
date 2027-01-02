package io.github.semyonsinchenko.ladybug4j.optimizer;

import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.implemented;
import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.partial;
import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.placeholder;

import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * The {@code optimizer} contract catalog: one support entry for every public contract type of this
 * module ({@link #contracts()}), one entry per native {@code v0.22.1} optimizer pass, named by its
 * native class, marked implemented, partial, or placeholder ({@link #passes()}), and one entry per
 * built-in opt-in rule ({@link #optInRules()}).
 */
public final class OptimizerContracts {

  private static final Set<StateOwnership> PLAN = Set.of(StateOwnership.IMMUTABLE_PLAN);
  private static final Set<StateOwnership> LOCAL = Set.of(StateOwnership.WORKER_LOCAL);

  /** The optimizer entry point. */
  public static final SupportEntry OPTIMIZER =
      implemented(
          "optimizer",
          "Optimizer",
          "LBJ-optimizer-optimizer",
          Set.of(),
          "plans one bound read statement and runs the native v0.22.1 pass order over it with "
              + "cost-based join order from an immutable statistics snapshot; validates at the "
              + "flatten-free, factorized, and before-physical-mapping checkpoints; no storage "
              + "access, no native memory, no mutation of its inputs");

  /** Ordered rewrite-pass sequence contract. */
  public static final SupportEntry PASS_SEQUENCE =
      implemented(
          "optimizer",
          "PassSequence",
          "LBJ-optimizer-pass-sequence",
          PLAN,
          "the 20 native Optimizer::optimize positions in native order, with join order and "
              + "planner SIP prohibitions first and the existence rewrite after top-k; a "
              + "database's configured sequence adds its opt-in and user rules before or after "
              + "named passes, with every checkpoint at its position");

  /** StatisticsProvider. */
  public static final SupportEntry STATISTICS_PROVIDER =
      implemented(
          "optimizer",
          "StatisticsProvider",
          "LBJ-optimizer-statistics-provider",
          Set.of(StateOwnership.IMMUTABLE_PLAN),
          "the planner statistics of a storage provider's tables, implemented by a storage handle"
              + " that has them; without it a database plans from empty statistics");

  /** The public optimizer rule interface. */
  public static final SupportEntry OPTIMIZER_RULE =
      implemented(
          "optimizer",
          "OptimizerRule",
          "LBJ-optimizer-rule",
          PLAN,
          "the one optimizer step interface (spi): every pass of the default sequence, the built-in"
              + " rules and plugin rules implement it; a named logical-plan rewrite reading only"
              + " the plan and a read-only context; configured rules are placed before or after a"
              + " pass and a throwing one fails the query with a planner error naming it; plugins"
              + " register explicitly or, when discovery is on, through ServiceLoader; unstable"
              + " like every 0.0.0.x API");

  /** The read-only context of a rule. */
  public static final SupportEntry RULE_CONTEXT =
      implemented(
          "optimizer",
          "RuleContext",
          "LBJ-optimizer-rule-context",
          LOCAL,
          "the bound statement, the usable statistics snapshot, and trace reason lines; no "
              + "storage, memory, governor or execution state");

  /** The rules of one database configuration. */
  public static final SupportEntry OPTIMIZER_RULES =
      implemented(
          "optimizer",
          "OptimizerRules",
          "LBJ-optimizer-rules",
          PLAN,
          "built-in opt-in rules switched on by name and user rule objects registered "
              + "explicitly, never discovered from the class path; unknown names, unknown anchors, "
              + "names used twice or equal to a pass fail before any query runs; an identity of "
              + "the configured rule set");

  /** Per-optimization pass inputs. */
  public static final SupportEntry PASS_CONTEXT =
      implemented(
          "optimizer",
          "PassContext",
          "LBJ-optimizer-pass-context",
          LOCAL,
          "statement, usable statistics (missing or stale disclosed), one identity-cached "
              + "planning estimator, and per-pass trace reasons of one optimization");

  /** The deterministic pass trace. */
  public static final SupportEntry OPTIMIZER_TRACE =
      implemented(
          "optimizer",
          "OptimizerTrace",
          "LBJ-optimizer-trace",
          PLAN,
          "statistics state, then every pass and configured rule in order with status or rule "
              + "origin and placement, changed or unchanged, and one reason per decision taken or "
              + "declined");

  /** The optimization result. */
  public static final SupportEntry OPTIMIZED_PLAN =
      implemented(
          "optimizer",
          "OptimizedPlan",
          "LBJ-optimizer-optimized-plan",
          PLAN,
          "a before-physical-mapping plan with per-operator estimates when statistics were "
              + "usable, and its trace");

  /** The statistics snapshot. */
  public static final SupportEntry PLANNER_STATISTICS =
      implemented(
          "optimizer",
          "PlannerStatistics",
          "LBJ-optimizer-planner-statistics",
          PLAN,
          "snapshot-tagged node-table cardinalities, distinct-value counts per property, "
              + "primary-key index mode (NATIVE, REBUILT, or SCAN with its reason), and "
              + "persisted min/max per column, and relationship rows, active bound nodes, maximum "
              + "and average degree per stored direction, each marked native or heuristic");

  /** The shape of a query-graph cycle, the key of a sampled cycle count. */
  public static final SupportEntry CYCLE_SHAPE =
      implemented(
          "optimizer",
          "CycleShape",
          "LBJ-optimizer-cycle-shape",
          PLAN,
          "simple cycles of up to six relationships of a query graph, keyed by node table,"
              + " relationship group and direction per position, one key for every rotation and"
              + " direction; a cycle has a shape only when each node has one table and each"
              + " relationship is directed, not recursive and of one group");

  /** The native cardinality estimator. */
  public static final SupportEntry CARDINALITY_ESTIMATOR =
      implemented(
          "optimizer",
          "CardinalityEstimator",
          "LBJ-optimizer-cardinality-estimator",
          LOCAL,
          "v0.22.1 CardinalityEstimator formulas in planner and CardinalityUpdater modes: node "
              + "domains, primary-key scans, equality 1/NDV or 0.01, ordered comparisons with a "
              + "literal by the persisted min/max range, other predicates 0.1, "
              + "extension rates from direction statistics, node-ID hash join, intersection, "
              + "flatten multipliers, aggregate key domains; truncating, saturating arithmetic");

  /** The native cost model. */
  public static final SupportEntry NATIVE_COST_MODEL =
      implemented(
          "optimizer",
          "NativeCostModel",
          "LBJ-optimizer-native-cost-model",
          LOCAL,
          "v0.22.1 CostModel: extend, hash join with build penalty, intersect, cross product, "
              + "and primary-key lookup join costs over planner estimates; feeds cost-based "
              + "join-order retention and the lookup-join conditions");

  public static final SupportEntry BATCH_BYTE_COST_MODEL =
      implemented(
          "optimizer",
          "BatchByteCostModel",
          "LBJ-optimizer-batch-byte-cost-model",
          LOCAL,
          "join-order cost profile of the opt-in rule BatchAndByteJoinCost: estimated extension,"
              + " probe, intersection and build nanoseconds from per-batch, per-row and per-byte"
              + " constants over final-mode row estimates, the operators of a semi-masked probe"
              + " pipeline at the build's share of the scanned node table, builds inside that"
              + " pipeline in full; not native");

  public static final SupportEntry SEMI_MASKED_NATIVE_COST_MODEL =
      implemented(
          "optimizer",
          "SemiMaskedNativeCostModel",
          "LBJ-optimizer-semi-masked-native-cost-model",
          LOCAL,
          "join-order cost profile of the opt-in rule SemiMaskedJoinCost: native's sum of"
              + " cardinalities with the operators of a semi-masked probe pipeline rooted at a scan"
              + " of the key's node at the build's share of that node table; builds inside the"
              + " pipeline and build penalties in full; not native");

  private OptimizerContracts() {}

  /** The entries of this module's public contract types. */
  public static List<SupportEntry> contracts() {
    return List.of(
        OPTIMIZER,
        PASS_SEQUENCE,
        OPTIMIZER_RULE,
        STATISTICS_PROVIDER,
        RULE_CONTEXT,
        OPTIMIZER_RULES,
        PASS_CONTEXT,
        OPTIMIZER_TRACE,
        OPTIMIZED_PLAN,
        PLANNER_STATISTICS,
        CYCLE_SHAPE,
        CARDINALITY_ESTIMATOR,
        NATIVE_COST_MODEL,
        BATCH_BYTE_COST_MODEL,
        SEMI_MASKED_NATIVE_COST_MODEL);
  }

  /** One entry per native optimizer pass, in native order of first appearance. */
  public static List<SupportEntry> passes() {
    return List.of(
        pass(
            "RemoveFactorizationRewriter",
            "strips every flatten before the rewrites (Factorization.strip)"),
        pass(
            "CorrelatedSubqueryUnnestSolver",
            "sets BUILD_DEPENDS_ON_PROBE and PROBE_TO_BUILD on every left, mark, count or other"
                + " hash join over an accumulate, whose build-side expressions scans read that"
                + " accumulate"),
        pass(
            "RemoveUnnecessaryJoinOptimizer",
            "drops a bare property-free scan on the build, then the probe, side of an inner join"
                + " whose kept side's keys an optional match cannot null; never a left, mark or"
                + " count join"),
        placeholder("optimizer", "UnwindDedupOptimizer", id("UnwindDedupOptimizer")),
        partialPass(
            "CountRelTableOptimizer",
            "first run: the anti-edge chain rewrite (COUNT_ANTI_EDGE_CHAIN) of a keyless COUNT(*)"
                + " over the LSQB q9 shape, the extend chain rewrite (COUNT_EXTEND_CHAIN) of a"
                + " keyless COUNT(*) over an unfiltered linear chain of two or more single-label"
                + " extensions (also two or three under an internal-ID inequality of its end nodes"
                + " of one table, counted as all paths minus the equal-end ones), and the basic"
                + " COUNT_REL_TABLE rewrite of a keyless COUNT(*) or"
                + " COUNT(rel._ID) over one unfiltered single-label extension from a property-free"
                + " scan; the trace names the condition that declined each chain rewrite"),
        placeholder(
            "optimizer", "ForeignJoinPushDownOptimizer", id("ForeignJoinPushDownOptimizer")),
        pass(
            "BoolFoldingOptimizer",
            "three-valued folding of NOT/AND/OR over literals: true filters removed, false or "
                + "null filters replaced by an empty result"),
        pass(
            "GroupKeyPredicatePushDownOptimizer",
            "moves the grouping-key conjuncts of a filter above projections over a keyed aggregate "
                + "below the aggregate"),
        partialPass(
            "FilterPushDownOptimizer",
            "pushes through filters, cross products other than optional ones, and extensions;"
                + " estimate-ordered re-application; primary-key scans by index mode; zone-map"
                + " hints"),
        partialPass(
            "ProjectionPushDownOptimizer",
            "drops unused scan and extension properties and hash-join build payload, including a"
                + " left or count join's, never a mark join's, which materializes none; keeps every"
                + " join condition's keys and an optional accumulate's subtree"),
        placeholder("optimizer", "OrderByPushDownOptimizer", id("OrderByPushDownOptimizer")),
        pass(
            "LimitPushDownOptimizer",
            "a literal limit passes multiplicity reducers, projections, and accumulates and "
                + "caps a distinct at skip + limit groups; a nested limit caps its count at the "
                + "outer skip + limit"),
        partialPass(
            "HashJoinSIPOptimizer",
            "build-to-probe and probe-to-build semi masks on recursive extends' input, else output,"
                + " nodes, else node scans and neighbour extensions, of inner hash joins,"
                + " probe-to-build masks of left, mark and count joins (none for a correlated"
                + " optional leg or subquery), probe-to-build node-scan masks of intersections, and"
                + " path masks of path-property build scans from the nodes on the emitted paths; no"
                + " mask below a limit, skip, limited order-by or capped distinct, where native"
                + " v0.22.1 masks and changes the kept rows"),
        pass(
            "TopKOptimizer",
            "folds a literal LIMIT over MULTIPLICITY_REDUCER [-> PROJECTION] -> ORDER_BY into the "
                + "order-by"),
        pass("FactorizationRewriter", "re-inserts flattens by the planner's flatten rules"),
        pass(
            "AggKeyDependencyOptimizer",
            "carries aggregate and distinct keys that other keys determine as payloads: properties"
                + " and values of a variable whose internal ID or single-table primary key is a"
                + " key, and collected lists whose group keys the keys determine"),
        pass(
            "RemoveUnnecessaryDistinctOptimizer",
            "removes a distinct of primary-key or internal-ID keys over a non-multiplying chain to "
                + "a node scan"),
        pass(
            "RemoveUnnecessaryOrderByOptimizer",
            "removes an order-by under a keyless aggregate, keeping a fused limit"),
        pass(
            "CardinalityUpdater",
            "estimate attach: final-plan cardinality and cost per operator, always run when "
                + "statistics are usable"));
  }

  /**
   * One entry per built-in rule, in registry order: on by default and switched off by name, or off
   * by default and switched on by name, in the database options.
   */
  public static List<SupportEntry> optInRules() {
    return List.of(
        implemented(
            "optimizer",
            "TimeRespectingOrderedSteps",
            "LBJ-optimizer-rule-time-respecting-ordered-steps",
            Set.of(),
            "opt-in rule, off by default, after TimeRespectingResultForm: marks each"
                + " time-respecting extend with an order or a gap, so its steps after the first"
                + " read only the edges of each bound node that can pass, through the temporal"
                + " adjacency when it is available; preserves results"),
        implemented(
            "optimizer",
            "GeneratedTopK",
            "LBJ-optimizer-rule-generated-top-k",
            Set.of(),
            "opt-in rule, off by default, after TimeRespectingResultForm: marks each top-k"
                + " order-by, so code generation builds the generated top-k stage for its sink;"
                + " chooses the backend only and preserves results"),
        implemented(
            "optimizer",
            "AggregateKeysByNodeId",
            "LBJ-optimizer-rule-aggregate-keys-by-node-id",
            Set.of(),
            "opt-in rule, off by default, before RemoveUnnecessaryJoinOptimizer: an aggregate"
                + " keyed by STRING properties of a single-table node groups by the node's"
                + " internal ID, joins the node table for the keys once per group, and merges"
                + " counts, integer sums, minima and maxima by the original keys; preserves"
                + " results"),
        implemented(
            "optimizer",
            "AggregateOptionalMatches",
            "LBJ-optimizer-rule-aggregate-optional-matches",
            Set.of(),
            "built-in rule, on by default, switched off by name, before"
                + " ProjectionPushDownOptimizer: an aggregate over a left join whose keys come from"
                + " the outer rows and whose counts, integer sums, minima and maxima read only"
                + " properties of variables the optional side binds, not COUNT(*) alone, aggregates"
                + " the optional side by the join keys first and merges the partial results above"
                + " the join, an unmatched outer row counting zero for a count and one for"
                + " COUNT(*); preserves results"),
        implemented(
            "optimizer",
            "CountExtendTrees",
            "LBJ-optimizer-rule-count-extend-trees",
            Set.of(),
            "opt-in rule, off by default, before ForeignJoinPushDownOptimizer: a keyless COUNT(*)"
                + " over a tree of single-table extensions with a node of three or more"
                + " extensions, and one-relationship OPTIONAL MATCHes on its nodes, is counted per"
                + " node offset from the most connected node, hops into leaves reading CSR list"
                + " lengths only; preserves results"),
        implemented(
            "optimizer",
            "AdaptiveConjunctOrder",
            "LBJ-optimizer-rule-adaptive-conjunct-order",
            Set.of(),
            "opt-in rule, off by default, after TimeRespectingResultForm: every run of adjacent"
                + " error-free filters that no scan or extend takes is evaluated as one filter"
                + " whose conjunct order follows the pass rates and costs observed per worker;"
                + " preserves results"),
        implemented(
            "optimizer",
            "BatchFlatMatches",
            "LBJ-optimizer-rule-batch-flat-matches",
            Set.of(),
            "opt-in rule, off by default, before FactorizationRewriter: an inner hash join whose"
                + " build keys may repeat, whose probe keys are flat and whose build adds no unflat"
                + " non-key group, puts its new build columns in one new unflat group and emits up"
                + " to a batch of a probe tuple's matches at once; preserves results"),
        implemented(
            "optimizer",
            "DistinctRecursiveWalks",
            "LBJ-optimizer-rule-distinct-recursive-walks",
            Set.of(),
            "opt-in rule, off by default, before FactorizationRewriter: a plain walk recursive"
                + " extend whose every consumer depends on the set of its rows only (DISTINCT, or"
                + " only DISTINCT, min and max aggregates) emits each source, destination and"
                + " length once instead of once per walk; preserves results"),
        implemented(
            "optimizer",
            "WeightedRecursiveWalks",
            "LBJ-optimizer-rule-weighted-recursive-walks",
            Set.of(),
            "built-in rule, on by default, switched off by name, before FactorizationRewriter: a"
                + " plain walk recursive extend without a limit, below only operators that honour"
                + " batch multiplicity (no LIMIT or SKIP, no cross product or union), emits each"
                + " source, destination and length once with its walk count as the multiplicity of"
                + " its batch instead of one row per walk; a hash join on such a path over a build"
                + " with weighted walks stores each build tuple once with its multiplicity as a"
                + " weight, which its flat-key probe emits as the multiplicity of each match;"
                + " preserves results"),
        implemented(
            "optimizer",
            "DegreeCounts",
            "LBJ-optimizer-rule-degree-counts",
            Set.of(),
            "opt-in rule, off by default, before FactorizationRewriter: an extension without"
                + " properties or pushed predicates below an aggregate, reached through projections"
                + " and filters only, whose neighbour and relationship nothing reads, reads each"
                + " bound node's degree from list lengths and emits it as the batch multiplicity"
                + " instead of decoding the neighbours; when every aggregate is distinct, the"
                + " extension instead keeps the bound nodes with a neighbour in full batches;"
                + " preserves results"),
        implemented(
            "optimizer",
            "TopKBoundaryFlatten",
            "LBJ-optimizer-rule-top-k-boundary-flatten",
            Set.of(),
            "built-in rule, on by default, switched off by name, after TimeRespectingResultForm: a"
                + " top-k whose first key is a property marks the first flatten of that property's"
                + " group in its pipeline, reached through projections, filters, flattens, extends,"
                + " semi maskers, node label filters and probe sides of joins; the flatten drops"
                + " rows whose key orders strictly after its worker's top-k boundary; preserves"
                + " results and order"),
        implemented(
            "optimizer",
            "SpreadFanOut",
            "LBJ-optimizer-rule-spread-fan-out",
            Set.of(),
            "opt-in rule, off by default, before FactorizationRewriter: the first extension of a"
                + " one-table primary-key seed, reached through filters, projections and node label"
                + " filters, below a further extension of the same pipeline and outside any subtree"
                + " a semi mask may target, is materialized with its neighbour flattened in an"
                + " accumulate whose scan hands out single-row slices to every worker; preserves"
                + " results"),
        implemented(
            "optimizer",
            "BatchAndByteJoinCost",
            "LBJ-optimizer-rule-batch-and-byte-join-cost",
            Set.of(),
            "opt-in rule, off by default, before JoinOrder: join order costs a plan by estimated"
                + " extension, probe and intersection batches, rows and hash-table bytes, from"
                + " final-mode row estimates with planning's recursive estimate, instead of"
                + " native's sum of cardinalities; the hash-join and lookup-join gates use the"
                + " same costs; costs attached to the final plan stay native's; preserves"
                + " results"),
        implemented(
            "optimizer",
            "SemiMaskedJoinCost",
            "LBJ-optimizer-rule-semi-masked-join-cost",
            Set.of(),
            "opt-in rule, off by default, before JoinOrder: join order costs a plan by native's"
                + " sum of cardinalities, except that the operators of a probe pipeline a build's"
                + " semi mask would prune, rooted at a scan of the key's node, count the build's"
                + " share of that node table, in the plans and in the hash-join gate; with"
                + " BatchAndByteJoinCost on, that profile costs join order; costs attached to the"
                + " final plan stay native's; preserves results"),
        implemented(
            "optimizer",
            "NotNullAndInequalityShares",
            "LBJ-optimizer-rule-not-null-and-inequality-shares",
            Set.of(),
            "opt-in rule, off by default, before JoinOrder: join order estimates its candidate"
                + " plans with IS NOT NULL keeping 0.9 of its input and <> keeping one minus one"
                + " over the property's distinct count, instead of native's 0.1; estimates attached"
                + " to the final plan stay native's; preserves results"),
        implemented(
            "optimizer",
            "SeedDegreeEstimates",
            "LBJ-optimizer-rule-seed-degree-estimates",
            Set.of(),
            "opt-in rule, off by default, before JoinOrder: join order estimates an extension"
                + " from a single bound node at sqrt(average * maxDegree) per direction, at least"
                + " the average, instead of the average; estimates attached to the final plan stay"
                + " native's; preserves results"),
        implemented(
            "optimizer",
            "DegreeMomentEstimates",
            "LBJ-optimizer-rule-degree-moment-estimates",
            Set.of(),
            "built-in rule, on by default, switched off by name, before JoinOrder: statistics"
                + " collection adds per node table the sums and pairwise products of its nodes'"
                + " degrees in the stored directions bound to it, from CSR headers; join order then"
                + " scales an extension from a node reached through a relationship, and a"
                + " single-key hash join whose sides reach or leave the key's node through"
                + " relationships, by the degree correlation, and estimates a recursive extension"
                + " over one node table as walks; a moment pass the memory budget or a limit denies"
                + " leaves the table without moments for that statement; estimates attached to the"
                + " final plan stay native's; preserves results"),
        implemented(
            "optimizer",
            "ClosureSampleEstimates",
            "LBJ-optimizer-rule-closure-sample-estimates",
            Set.of(),
            "built-in rule, on by default, switched off by name, before JoinOrder: statistics"
                + " collection samples, per simple cycle of up to six relationships in the"
                + " statement's query graphs, a bounded number of start nodes and counts the"
                + " cycle's matches from them; join order then scales a hash join on several node"
                + " keys, or an intersect of several builds, by the sampled count of each cycle it"
                + " closes over the cycle's independence estimate; a sample the memory budget or a"
                + " limit denies leaves the cycle without a count for that statement; estimates"
                + " attached to the final plan stay native's; preserves results"),
        implemented(
            "optimizer",
            "NegatedEdgeDensity",
            "LBJ-optimizer-rule-negated-edge-density",
            Set.of(),
            "built-in rule, on by default, switched off by name, before JoinOrder: join order"
                + " estimates a filter NOT(mark) whose mark join's build is one extension without"
                + " predicates between the join's two key nodes over a node scan as keeping 1 -"
                + " extensionRate / |neighbour tables| of its input, clamped to [0, 1], instead of"
                + " native's 0.1; estimates attached to the final plan stay native's; preserves"
                + " results"),
        implemented(
            "optimizer",
            "EmptyListCosts",
            "LBJ-optimizer-rule-empty-list-costs",
            Set.of(),
            "opt-in rule, off by default, before JoinOrder, effective with DegreeMomentEstimates:"
                + " join order costs an extension's input and output at the share of its input rows"
                + " whose unflat lists from earlier extensions of the same bound node are not"
                + " empty, each share the relationship statistics' active bound nodes over the"
                + " bound tables' cardinality, multiplied as if independent; cardinalities and"
                + " attached estimates are unchanged; preserves results"),
        implemented(
            "optimizer",
            "CanonicalJoinOrderTies",
            "LBJ-optimizer-rule-canonical-join-order-ties",
            Set.of(),
            "opt-in rule, off by default, before JoinOrder: join order breaks ties between plans"
                + " of equal cost by fewer estimated rows summed over the plan's operators, then by"
                + " the smaller join encoding, instead of by enumeration order, in subgraph"
                + " retention, the greedy pass and the final choice, and offers a hash join whose"
                + " candidate cost equals the subgraph's maximum cost; plan time only; preserves"
                + " results"),
        implemented(
            "optimizer",
            "GreedyJoinOrderBound",
            "LBJ-optimizer-rule-greedy-join-order-bound",
            Set.of(),
            "opt-in rule, off by default, before JoinOrder: under native's costs, each query graph"
                + " of at least seven variables without a recursive relationship is first planned"
                + " greedily, keeping the cheapest subgraph per level; join order then drops every"
                + " candidate costing more than the greedy plan and builds no join whose children"
                + " cost more together, and opens the hash-join and lookup-join gate of a subgraph"
                + " that lost a candidate; a bounded enumeration without a complete plan is rerun"
                + " unbounded; plan time only; preserves results"),
        implemented(
            "optimizer",
            "UncappedCorrelatedDomains",
            "LBJ-optimizer-rule-uncapped-correlated-domains",
            Set.of(),
            "opt-in rule, off by default, before JoinOrder: join order keeps the table domains of"
                + " the nodes a match clause shares with the plan before it instead of native's cap"
                + " at that plan's cardinality, which assumes the plan before masks the clause's"
                + " scans of those nodes; a correlated optional leg's expressions scan keeps its"
                + " native estimate; preserves results"),
        implemented(
            "optimizer",
            "MaskedCorrelatedDomains",
            "LBJ-optimizer-rule-masked-correlated-domains",
            Set.of(),
            "built-in rule, on by default, switched off by name, before JoinOrder: join order keeps"
                + " native's cap on the"
                + " domains of the nodes a match clause shares with the plan before it when the"
                + " clause's capped plan joins the plan before with probe-to-build SIP, which"
                + " masks the clause's scans; when only its uncapped plan is masked the cap goes"
                + " only if the plan before times SIP_RATIO is below the smallest correlated"
                + " domain; a clause masked neither way keeps its nodes' table domains;"
                + " a correlated optional leg stays capped; UncappedCorrelatedDomains, switched on,"
                + " takes precedence; preserves results"),
        implemented(
            "optimizer",
            "MaskedClosingBuilds",
            "LBJ-optimizer-rule-masked-closing-builds",
            Set.of(),
            "built-in rule, on by default, switched off by name, before JoinOrder: under native's"
                + " costs, a two-key cycle-closing inner hash join whose build is a bare scan of a"
                + " key node under extensions, to which the SIP optimizer would give probe-to-build"
                + " masks, and whose probe reads no earlier query part, counts its build cost and"
                + " build penalty at the share of the scanned node's domain the probe's flat key"
                + " tuples name, plus those tuples;"
                + " estimates attached to the final plan stay native's; preserves results"),
        implemented(
            "optimizer",
            "ToOneExtensions",
            "LBJ-optimizer-rule-to-one-extensions",
            Set.of(),
            "opt-in rule, off by default, before FactorizationRewriter: a directed extension"
                + " without pushed predicates or degree forms, whose relationship properties are"
                + " fixed-width, Boolean or internal IDs, and whose every scanned relationship"
                + " table declares ONE on the neighbour side or has a maximum degree of at most one"
                + " in the direction, at most one scanned table per bound node table, writes the"
                + " neighbour and the relationship properties into the bound group, which it keeps"
                + " unflat, and drops the bound nodes without a neighbour; a bound node with a"
                + " second neighbour fails the query; preserves results"),
        implemented(
            "optimizer",
            "ToOneExtensionCosts",
            "LBJ-optimizer-rule-to-one-extension-costs",
            Set.of(),
            "opt-in rule, off by default, before JoinOrder: the join-order step's native costs"
                + " price an extension that ToOneExtensions would mark by its output alone, without"
                + " native's input term; cardinalities and attached estimates stay native's;"
                + " preserves results"),
        implemented(
            "optimizer",
            "MergePassThroughMatches",
            "LBJ-optimizer-rule-merge-pass-through-matches",
            Set.of(),
            "built-in rule, on by default, switched off by name, before JoinOrder: before"
                + " planning, two plain MATCH"
                + " clauses adjacent in a part, or the last clause of a part and the first of the"
                + " next when the WITH between them keeps every row, has no predicate left after"
                + " the pass-through filter move and projects only node and relationship"
                + " variables, become one MATCH with both patterns and the AND of both predicates,"
                + " unless the later predicate can raise an error; preserves results"),
        implemented(
            "optimizer",
            "UnrollShortWalks",
            "LBJ-optimizer-rule-unroll-short-walks",
            Set.of(),
            "built-in rule, on by default, switched off by name, before JoinOrder: before planning,"
                + " a directed WALK variable-length relationship of a MATCH with equal bounds from"
                + " 1 to 4, no node predicate, a relationship predicate over the step's"
                + " relationship alone, and whose value, path and properties nothing reads becomes"
                + " a chain of plain relationships through fresh intermediate nodes, with the"
                + " relationship predicate once per step; ranges stay recursive; preserves the"
                + " result multiset"),
        implemented(
            "optimizer",
            "CorrelatedKeyMasks",
            "LBJ-optimizer-rule-correlated-key-masks",
            Set.of(),
            "built-in rule, on by default, switched off by name, after HashJoinSIPOptimizer: an"
                + " inner hash join left without SIP whose probe side is the expressions scan of a"
                + " correlated leg's keys accumulates the keys and masks the build side's scans and"
                + " extensions of each key node, whatever the planning cardinalities, as the"
                + " probe-to-build rule does for a qualified probe; preserves results"),
        implemented(
            "optimizer",
            "MultiTableRelCounts",
            "LBJ-optimizer-rule-multi-table-rel-counts",
            Set.of(),
            "built-in rule, on by default, switched off by name, before"
                + " ForeignJoinPushDownOptimizer: a keyless COUNT(*), count of the relationship ID"
                + " or constant SUM over the shape CountRelTableOptimizer's basic rewrite takes,"
                + " whose relationship spans several tables, becomes one COUNT_REL_TABLE over every"
                + " table whose ends belong to the pattern's node tables, summing their edge"
                + " counts; preserves results"));
  }

  /** One entry per Ladybug4j step of the default sequence that changes plans beyond native. */
  public static List<SupportEntry> defaultRules() {
    return List.of(
        implemented(
            "optimizer",
            "EmptyLimitFolding",
            "LBJ-optimizer-rule-empty-limit-folding",
            Set.of(),
            "Ladybug4j step, on by default, after BoolFoldingOptimizer: a LIMIT 0 (a literal or a"
                + " parameter that is 0 at bind), with or without SKIP, and its subtree become an"
                + " empty result of the limit's schema, so nothing below it runs; preserves"
                + " results"),
        implemented(
            "optimizer",
            "UniqueKeysByMultiplicity",
            "LBJ-optimizer-rule-unique-keys-by-multiplicity",
            Set.of(),
            "Ladybug4j step, on by default, before FactorizationRewriter: a hash join whose node-ID"
                + " build key comes from an extension over one relationship table declared ONE on"
                + " its bound side, out of unique bound nodes, keeps its probe key unflat and puts"
                + " every build column in the probe key's group; the build verifies the claim and"
                + " fails on data that breaks the declaration; preserves results"));
  }

  /** Every {@code optimizer} support entry in catalog order. */
  public static List<SupportEntry> all() {
    List<SupportEntry> all = new ArrayList<>(contracts());
    all.addAll(passes());
    all.addAll(defaultRules());
    all.addAll(optInRules());
    return List.copyOf(all);
  }

  /**
   * The native rules of a {@code PARTIAL} pass that this stage leaves as placeholders, keyed by
   * native pass name; empty for a pass that is not partial. Skipping each preserves results.
   */
  public static List<String> placeholderSubRules(String nativeName) {
    return switch (nativeName) {
      case "CountRelTableOptimizer" ->
          List.of(
              "reachable count",
              "active-bound count",
              "sorted-offset count",
              "second-run degree top-k");
      case "FilterPushDownOptimizer" ->
          List.of("cross-product-to-hash-join conversion", "primary-key range scan");
      case "ProjectionPushDownOptimizer" ->
          List.of("accumulate pruning", "order-by pruning", "intersect-build pruning");
      case "HashJoinSIPOptimizer" -> List.of("probe-to-build limit variant");
      default -> List.of();
    };
  }

  private static SupportEntry pass(String nativeName, String scope) {
    return implemented("optimizer", nativeName, id(nativeName), Set.of(), scope);
  }

  private static SupportEntry partialPass(String nativeName, String implementedScope) {
    return partial(
        "optimizer",
        nativeName,
        id(nativeName),
        Set.of(),
        implementedScope
            + "; placeholder sub-rules: "
            + String.join(", ", placeholderSubRules(nativeName)));
  }

  /** {@code LBJ-optimizer-pass-} and the kebab-case native class name. */
  static String id(String nativeName) {
    StringBuilder out = new StringBuilder("LBJ-optimizer-pass");
    for (int i = 0; i < nativeName.length(); i++) {
      char c = nativeName.charAt(i);
      boolean boundary =
          Character.isUpperCase(c)
              && (i == 0
                  || !Character.isUpperCase(nativeName.charAt(i - 1))
                  || (i + 1 < nativeName.length()
                      && Character.isLowerCase(nativeName.charAt(i + 1))));
      if (boundary) {
        out.append('-');
      }
      out.append(Character.toLowerCase(c));
    }
    return out.toString();
  }
}
