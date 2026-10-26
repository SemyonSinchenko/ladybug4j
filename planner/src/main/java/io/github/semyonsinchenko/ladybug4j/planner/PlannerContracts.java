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
 * benchmark subset only; join-order choice by cost and physical access selection belong to later
 * stages.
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
          "deterministic statistics-free reference plans for single-part MATCH ... [WHERE] "
              + "RETURN queries; cost-based join order and access selection are optimizer scope");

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
          "native DP over base scans, INL extends, node-ID hash joins, and WCOJ intersections "
              + "with native limits and canonical statistics-free retention; no cost model");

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
          "per-subgraph plan retention boundary; cost-based retention is optimizer scope");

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
          "native-shaped scan, extend, label filter, flatten, filter, projection, aggregate, "
              + "distinct, order-by, multiplicity reducer, limit, hash join, intersect, cross "
              + "product, dummy scan, and empty result with native factorization rules");

  /** Native operator type vocabulary. */
  public static final SupportEntry LOGICAL_OPERATOR_TYPE =
      implemented(
          "planner",
          "LogicalOperatorType",
          "LBJ-planner-logical-operator-type",
          Set.of(),
          "all 62 v0.21.1 operator types with native ordinals and print names");

  /** The logical plan root. */
  public static final SupportEntry LOGICAL_PLAN =
      implemented(
          "planner",
          "LogicalPlan",
          "LBJ-planner-logical-plan",
          PLAN,
          "unoptimized operator tree plus result columns");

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
          "native codes; only INNER joins are planned");

  /** Scan type vocabulary. */
  public static final SupportEntry SCAN_NODE_TABLE_TYPE =
      implemented(
          "planner",
          "ScanNodeTableType",
          "LBJ-planner-scan-node-table-type",
          Set.of(),
          "native codes; the planner emits SCAN only");

  /** Semi-mask target vocabulary. */
  public static final SupportEntry SEMI_MASK_TARGET_TYPE =
      implemented(
          "planner",
          "SemiMaskTargetType",
          "LBJ-planner-semi-mask-target-type",
          Set.of(),
          "native codes for semi-mask candidates");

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
        SCAN_NODE_TABLE_TYPE,
        SEMI_MASK_TARGET_TYPE,
        PLANNER_INVARIANT_EXCEPTION);
  }
}
