package io.github.semyonsinchenko.ladybug4j.planner;

import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.implemented;
import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.partial;
import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.placeholder;

import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import java.util.List;
import java.util.Set;

/**
 * The {@code planner} contract catalog: exactly one support entry for every public contract type of
 * this module. The implemented entries claim unoptimized read-only planning of the binder's
 * benchmark subset only, plus the plan representation an optimizer rewrites; join-order choice by
 * cost and physical access selection belong to later stages.
 */
public final class PlannerContracts {

  private static final Set<StateOwnership> PLAN = Set.of(StateOwnership.IMMUTABLE_PLAN);

  /** The planner entry point. */
  public static final SupportEntry PLANNER =
      partial(
          "planner",
          "Planner",
          "LBJ-planner-planner",
          Set.of(),
          "deterministic statistics-free reference plans for MATCH ... [WHERE] queries with WITH"
              + " parts closed by RETURN, each part planned on the previous one with its"
              + " projection body and predicate filter, a later MATCH joined on the carried node"
              + " IDs with ID-only scans of the carried nodes (an uncorrelated one as a cross"
              + " product), including recursive extends planned as native's "
              + "appendRecursiveExtend, with path tracking and a path-property probe with its node"
              + " and relationship build sides exactly when a path value is used, OPTIONAL MATCH"
              + " planned as native planOptionalMatch (an OPTIONAL_ accumulate as the first clause,"
              + " an OPTIONAL_ cross product when uncorrelated, and a left join of an unnested or"
              + " an expressions-scan correlated leg; a primary-key lookup leg is unsupported),"
              + " EXISTS and COUNT subqueries planned as native planSubquery where a filter or"
              + " projection reads them (a MARK join for EXISTS, an aggregate and a COUNT join for"
              + " COUNT, over an unnested or an expressions-scan correlated subquery, and a cross"
              + " product when uncorrelated), and assembly of a complete plan from chosen"
              + " query-graph plans; cost-based join order"
              + " and access selection are optimizer scope");

  /** Native planning errors. */
  public static final SupportEntry PLANNER_EXCEPTION =
      implemented(
          "planner",
          "PlannerException",
          "LBJ-planner-exception",
          Set.of(),
          "native planner messages with their exception prefix");

  /** Natively plannable constructs the planner does not plan yet. */
  public static final SupportEntry UNSUPPORTED_PLANS =
      placeholder("planner", "UnsupportedPlans", "LBJ-planner-unsupported-plans");

  /** Join-order enumeration. */
  public static final SupportEntry JOIN_ORDER_ENUMERATOR =
      partial(
          "planner",
          "JoinOrderEnumerator",
          "LBJ-planner-join-order-enumerator",
          Set.of(),
          "native DP over base scans, INL extends, node-ID hash joins, primary-key lookup joins, "
              + "and WCOJ intersections with native limits and canonical or cost-based retention; "
              + "no estimator");

  /** Enumerated complete plans of one query graph. */
  public static final SupportEntry ENUMERATED_PLANS =
      implemented(
          "planner",
          "EnumeratedPlans",
          "LBJ-planner-enumerated-plans",
          PLAN,
          "complete plans in canonical order with per-level truncation counts");

  /** Retention seam of the enumerator. */
  public static final SupportEntry SUBGRAPH_PLAN_RETENTION =
      implemented(
          "planner",
          "SubgraphPlanRetention",
          "LBJ-planner-subgraph-plan-retention",
          Set.of(),
          "per-subgraph plan retention boundary over fingerprinted candidates");

  /** Statistics-free retention. */
  public static final SupportEntry CANONICAL_RETENTION =
      implemented(
          "planner",
          "CanonicalRetention",
          "LBJ-planner-canonical-retention",
          Set.of(),
          "distinct plans in canonical order, native cap of 17 per root join kind");

  /** Logical operator records. */
  public static final SupportEntry LOGICAL_OPERATOR =
      implemented(
          "planner",
          "LogicalOperator",
          "LBJ-planner-logical-operator",
          PLAN,
          "native-shaped scan, extend, label filter, flatten, filter, projection, aggregate,"
              + " distinct (with an optional pushed skip/limit cap), order-by, multiplicity"
              + " reducer, limit, hash join, intersect, cross product, dummy scan, empty result,"
              + " semi masker, accumulate, direct relationship count (COUNT_REL_TABLE), and count"
              + " chains (COUNT_EXTEND_CHAIN, COUNT_ANTI_EDGE_CHAIN) with native schema derivation"
              + " and copy-on-write children; checks run at checkpoints");

  /** Native operator type vocabulary. */
  public static final SupportEntry LOGICAL_OPERATOR_TYPE =
      implemented(
          "planner",
          "LogicalOperatorType",
          "LBJ-planner-logical-operator-type",
          Set.of(),
          "all 63 v0.22.1 operator types with native ordinals and print names");

  /** The logical plan root. */
  public static final SupportEntry LOGICAL_PLAN =
      implemented(
          "planner",
          "LogicalPlan",
          "LBJ-planner-logical-plan",
          PLAN,
          "operator tree, result columns, positional operator IDs, and optional estimates");

  /** Factorization schema. */
  public static final SupportEntry SCHEMA =
      implemented(
          "planner",
          "Schema",
          "LBJ-planner-schema",
          PLAN,
          "factorization groups and in-scope expressions per operator");

  /** One factorization group. */
  public static final SupportEntry FACTORIZATION_GROUP =
      implemented(
          "planner",
          "FactorizationGroup",
          "LBJ-planner-factorization-group",
          PLAN,
          "group expressions with flat and single-state flags; no cardinality multiplier");

  /** Physical alternative annotations. */
  public static final SupportEntry PHYSICAL_ALTERNATIVE =
      implemented(
          "planner",
          "PhysicalAlternative",
          "LBJ-planner-physical-alternative",
          PLAN,
          "primary-key lookup, packed extend, intersect, semi-mask, existence, and direct-count "
              + "candidates; selection is optimizer scope");

  /** Extend direction vocabulary. */
  public static final SupportEntry EXTEND_DIRECTION =
      implemented(
          "planner",
          "ExtendDirection",
          "LBJ-planner-extend-direction",
          Set.of(),
          "native FWD, BWD, BOTH codes");

  /** Join type vocabulary. */
  public static final SupportEntry JOIN_TYPE =
      implemented(
          "planner",
          "JoinType",
          "LBJ-planner-join-type",
          Set.of(),
          "native codes; every kind is representable and supported: INNER, LEFT, MARK with its"
              + " mark expression, and COUNT");

  /** Hash-join conditions. */
  public static final SupportEntry JOIN_CONDITION =
      implemented(
          "planner",
          "JoinCondition",
          "LBJ-planner-join-condition",
          Set.of(),
          "native probe/build key pairs; node-ID pairs map, value pairs of optional legs and"
              + " subqueries correlated through a non-ID expression are planned and fail at"
              + " mapping");

  /** Expressions-scan links of correlated optional legs and subqueries. */
  public static final SupportEntry CORRELATED_SCANS =
      implemented(
          "planner",
          "CorrelatedScans",
          "LBJ-planner-correlated-scans",
          Set.of(),
          "native CorrelatedSubqueryUnnestSolver links: each expressions scan in the build side of"
              + " a hash join of any type reads the accumulate on its probe side");

  /** Scan type vocabulary. */
  public static final SupportEntry SCAN_NODE_TABLE_TYPE =
      implemented(
          "planner",
          "ScanNodeTableType",
          "LBJ-planner-scan-node-table-type",
          Set.of(),
          "native codes; the planner emits SCAN, rewrites choose PRIMARY_KEY_SCAN and "
              + "SECONDARY_INDEX_SCAN");

  /** Semi-mask target vocabulary. */
  public static final SupportEntry SEMI_MASK_TARGET_TYPE =
      implemented(
          "planner",
          "SemiMaskTargetType",
          "LBJ-planner-semi-mask-target-type",
          Set.of(),
          "native codes; SCAN_NODE and EXTEND_NBR_NODE targets are supported");

  /** Checkpoint validation. */
  public static final SupportEntry PLAN_VALIDATOR =
      implemented(
          "planner",
          "PlanValidator",
          "LBJ-planner-plan-validator",
          Set.of(),
          "flatten-free, planner-output, factorized, and physical-mapping checkpoints over "
              + "scope, flatness, coverage, conjuncts, result columns, and rewrite fields; after a "
              + "rewrite, conjuncts folded to true may be absent and an empty result may replace "
              + "a clause with a conjunct folded to false or null");

  /** Copy-on-write rewrites. */
  public static final SupportEntry PLAN_REWRITES =
      implemented(
          "planner",
          "PlanRewrites",
          "LBJ-planner-plan-rewrites",
          Set.of(),
          "positional replacement and bottom-up transformation rebuilding only the changed path");

  /** Estimate side table. */
  public static final SupportEntry PLAN_ESTIMATES =
      implemented(
          "planner",
          "PlanEstimates",
          "LBJ-planner-plan-estimates",
          PLAN,
          "cardinality and cost per operator ID, outside plan equality; filled by the "
              + "optimizer's estimator");

  /** Estimate boundary of the lookup-join candidate. */
  public static final SupportEntry LOOKUP_JOIN_ESTIMATES =
      implemented(
          "planner",
          "LookupJoinEstimates",
          "LBJ-planner-lookup-join-estimates",
          Set.of(),
          "planning cardinality, cost, and extension fan-out uncertainty the native lookup-join "
              + "conditions read; the estimator is optimizer scope");

  /** Cost boundary of cost-based retention. */
  public static final SupportEntry PLAN_COST_MODEL =
      implemented(
          "planner",
          "PlanCostModel",
          "LBJ-planner-plan-cost-model",
          Set.of(),
          "plan cost boundary; the estimator is optimizer scope");

  /** Native cost-based retention. */
  public static final SupportEntry COST_BASED_RETENTION =
      implemented(
          "planner",
          "CostBasedRetention",
          "LBJ-planner-cost-based-retention",
          Set.of(),
          "one plan per factorization key, strictly cheaper replaces, native cap of 17");

  /** Retained plans of one subgraph. */
  public static final SupportEntry RETAINED_PLANS =
      implemented(
          "planner",
          "RetainedPlans",
          "LBJ-planner-retained-plans",
          Set.of(),
          "plans with fingerprints, factorization keys, and costs");

  /** Flatten strip and reconstruction. */
  public static final SupportEntry FACTORIZATION =
      implemented(
          "planner",
          "Factorization",
          "LBJ-planner-factorization",
          Set.of(),
          "strip and reconstruct flattens with the planner's flatten rules");

  /** Structural semi-mask target resolution. */
  public static final SupportEntry SEMI_MASK_TARGETS =
      implemented(
          "planner",
          "SemiMaskTargets",
          "LBJ-planner-semi-mask-targets",
          Set.of(),
          "scan and extend-neighbour targets of a masker chained from a join root");

  /** Hash-join and intersection SIP information. */
  public static final SupportEntry SIP_INFO =
      implemented(
          "planner",
          "SipInfo",
          "LBJ-planner-sip-info",
          PLAN,
          "native position, dependency, and direction; build-to-probe and probe-to-build forms");

  /** Semi-mask position vocabulary. */
  public static final SupportEntry SEMI_MASK_POSITION =
      implemented(
          "planner",
          "SemiMaskPosition",
          "LBJ-planner-semi-mask-position",
          Set.of(),
          "native codes");

  /** SIP dependency vocabulary. */
  public static final SupportEntry SIP_DEPENDENCY =
      implemented(
          "planner", "SipDependency", "LBJ-planner-sip-dependency", Set.of(), "native codes");

  /** SIP direction vocabulary. */
  public static final SupportEntry SIP_DIRECTION =
      implemented(
          "planner",
          "SipDirection",
          "LBJ-planner-sip-direction",
          Set.of(),
          "native codes; FORCE_BUILD_TO_PROBE is unsupported");

  /** Semi-mask key vocabulary. */
  public static final SupportEntry SEMI_MASK_KEY_TYPE =
      implemented(
          "planner",
          "SemiMaskKeyType",
          "LBJ-planner-semi-mask-key-type",
          Set.of(),
          "native codes; NODE keys are supported");

  /** The walk rows a plain walk extend emits. */
  public static final SupportEntry WALK_ROWS =
      implemented(
          "planner",
          "WalkRows",
          "LBJ-planner-walk-rows",
          Set.of(),
          "EVERY_WALK (one row per walk, the native default), DISTINCT (one row per level entry,"
              + " for consumers of the set of rows only) and WEIGHTED (one row per level entry"
              + " carrying its walk count as batch multiplicity)");

  /** Accumulate vocabulary. */
  public static final SupportEntry ACCUMULATE_TYPE =
      implemented(
          "planner",
          "AccumulateType",
          "LBJ-planner-accumulate-type",
          Set.of(),
          "native codes; REGULAR and OPTIONAL_ without a mark are supported");

  /** Index mode of a chosen primary-key scan. */
  public static final SupportEntry INDEX_ACCESS_MODE =
      implemented(
          "planner",
          "IndexAccessMode",
          "LBJ-planner-index-access-mode",
          Set.of(),
          "native or rebuilt index, re-checked by the physical mapper");

  /** Chosen primary-key scan. */
  public static final SupportEntry PRIMARY_KEY_SCAN =
      implemented(
          "planner",
          "PrimaryKeyScan",
          "LBJ-planner-primary-key-scan",
          PLAN,
          "single-table primary-key equality with a constant; range keys are not representable");

  /** Pushed scan and extend predicates. */
  public static final SupportEntry PUSHED_PREDICATE =
      implemented(
          "planner",
          "PushedPredicate",
          "LBJ-planner-pushed-predicate",
          PLAN,
          "zone-map hints in native column-predicate form, always also filtered");

  /** One hop of a count chain. */
  public static final SupportEntry COUNT_CHAIN_HOP =
      implemented(
          "planner",
          "CountChainHop",
          "LBJ-planner-count-chain-hop",
          PLAN,
          "one relationship table read in one direction keyed by the hop's from-node table");

  /** Three-valued constant folding of boolean connectives over literals. */
  public static final SupportEntry BOOLEAN_FOLDING =
      implemented(
          "planner",
          "BooleanFolding",
          "LBJ-planner-boolean-folding",
          java.util.Set.of(),
          "NOT, AND, and OR over literal BOOL and null operands with three-valued logic; any "
              + "other predicate is unknown; shared by optimizer boolean folding and validation");

  /** Native predicate shapes for modules above the planner. */
  public static final SupportEntry PREDICATE_FORMS =
      implemented(
          "planner",
          "PredicateForms",
          "LBJ-planner-predicate-forms",
          java.util.Set.of(),
          "equality comparisons (native estimateFilter) and column predicates (native "
              + "ColumnPredicateUtil::tryConvert: a comparison of a property with a literal in "
              + "either order, IS NULL, IS NOT NULL)");

  /** Internal planner defect. */
  public static final SupportEntry PLANNER_INVARIANT_EXCEPTION =
      implemented(
          "planner",
          "PlannerInvariantException",
          "LBJ-planner-invariant",
          Set.of(),
          "scope, flatness, and coverage violations are planner defects, not user diagnostics");

  private PlannerContracts() {}

  /** Every {@code planner} support entry in catalog order. */
  public static List<SupportEntry> all() {
    return List.of(
        PLANNER,
        PLANNER_EXCEPTION,
        UNSUPPORTED_PLANS,
        JOIN_ORDER_ENUMERATOR,
        ENUMERATED_PLANS,
        SUBGRAPH_PLAN_RETENTION,
        CANONICAL_RETENTION,
        LOGICAL_OPERATOR,
        LOGICAL_OPERATOR_TYPE,
        LOGICAL_PLAN,
        SCHEMA,
        FACTORIZATION_GROUP,
        PHYSICAL_ALTERNATIVE,
        EXTEND_DIRECTION,
        JOIN_TYPE,
        JOIN_CONDITION,
        CORRELATED_SCANS,
        SCAN_NODE_TABLE_TYPE,
        SEMI_MASK_TARGET_TYPE,
        PLAN_VALIDATOR,
        PLAN_REWRITES,
        PLAN_ESTIMATES,
        PLAN_COST_MODEL,
        LOOKUP_JOIN_ESTIMATES,
        COST_BASED_RETENTION,
        RETAINED_PLANS,
        FACTORIZATION,
        SEMI_MASK_TARGETS,
        SIP_INFO,
        SEMI_MASK_POSITION,
        SIP_DEPENDENCY,
        SIP_DIRECTION,
        SEMI_MASK_KEY_TYPE,
        WALK_ROWS,
        ACCUMULATE_TYPE,
        INDEX_ACCESS_MODE,
        PRIMARY_KEY_SCAN,
        PUSHED_PREDICATE,
        COUNT_CHAIN_HOP,
        BOOLEAN_FOLDING,
        PREDICATE_FORMS,
        PLANNER_INVARIANT_EXCEPTION);
  }
}
