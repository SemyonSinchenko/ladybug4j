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

  /** Optimizer rewrite pass contract. */
  public static final SupportEntry OPTIMIZER_PASS =
      implemented(
          "optimizer",
          "OptimizerPass",
          "LBJ-optimizer-pass",
          PLAN,
          "one native pass or Ladybug4j step mapping a plan root to a plan root; changed exactly "
              + "when it returns a different root; placeholders return their input");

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

  /** The public optimizer rule interface. */
  public static final SupportEntry OPTIMIZER_RULE =
      implemented(
          "optimizer",
          "OptimizerRule",
          "LBJ-optimizer-rule",
          PLAN,
          "a named logical-plan rewrite placed before or after a pass of the default sequence, "
              + "reading only the plan and a read-only context; built-in opt-in rules and user "
              + "rules share it; a throwing rule fails the query with a planner error naming it; "
              + "unstable like every 0.0.0.x API");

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
              + " constants over final-mode row estimates, semi-masked probes at the build's share"
              + " of the scanned node table; not native");

  private OptimizerContracts() {}

  /** The entries of this module's public contract types. */
  public static List<SupportEntry> contracts() {
    return List.of(
        OPTIMIZER,
        OPTIMIZER_PASS,
        PASS_SEQUENCE,
        OPTIMIZER_RULE,
        RULE_CONTEXT,
        OPTIMIZER_RULES,
        PASS_CONTEXT,
        OPTIMIZER_TRACE,
        OPTIMIZED_PLAN,
        PLANNER_STATISTICS,
        CARDINALITY_ESTIMATOR,
        NATIVE_COST_MODEL,
        BATCH_BYTE_COST_MODEL);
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
            "build-to-probe and probe-to-build semi masks on node scans and neighbour "
                + "extensions of inner hash joins, probe-to-build masks of left, mark and count "
                + "joins (none for a correlated optional leg or subquery), and probe-to-build "
                + "node-scan masks of "
                + "intersections; no mask below a limit, skip, limited order-by or capped "
                + "distinct, where native v0.22.1 masks and changes the kept rows"),
        pass(
            "TopKOptimizer",
            "folds a literal LIMIT over MULTIPLICITY_REDUCER [-> PROJECTION] -> ORDER_BY into the "
                + "order-by"),
        pass("FactorizationRewriter", "re-inserts flattens by the planner's flatten rules"),
        placeholder("optimizer", "AggKeyDependencyOptimizer", id("AggKeyDependencyOptimizer")),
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
                + " instead of decoding the neighbours; preserves results"),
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
                + " results"));
  }

  /** One entry per Ladybug4j step of the default sequence that changes plans beyond native. */
  public static List<SupportEntry> defaultRules() {
    return List.of(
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
              "constant-SUM count",
              "second-run degree top-k");
      case "FilterPushDownOptimizer" ->
          List.of("cross-product-to-hash-join conversion", "primary-key range scan");
      case "ProjectionPushDownOptimizer" ->
          List.of("accumulate pruning", "order-by pruning", "intersect-build pruning");
      case "HashJoinSIPOptimizer" -> List.of("probe-to-build limit variant", "path masks");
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
