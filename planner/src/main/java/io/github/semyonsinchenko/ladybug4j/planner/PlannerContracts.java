package io.github.semyonsinchenko.ladybug4j.planner;

import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.placeholder;

import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import java.util.List;
import java.util.Set;

/**
 * The {@code planner} contract catalog: exactly one support entry for every public contract type of
 * this module.
 */
public final class PlannerContracts {

  /** Logical operator root contract. */
  public static final SupportEntry LOGICAL_OPERATOR =
      placeholder(
          "planner",
          "LogicalOperator",
          "LBJ-planner-logical-operator",
          Set.of(StateOwnership.IMMUTABLE_PLAN));

  /** Logical plan root contract. */
  public static final SupportEntry LOGICAL_PLAN =
      placeholder(
          "planner",
          "LogicalPlan",
          "LBJ-planner-logical-plan",
          Set.of(StateOwnership.IMMUTABLE_PLAN));

  private PlannerContracts() {}

  /** Every {@code planner} support entry in catalog order. */
  public static List<SupportEntry> all() {
    return List.of(LOGICAL_OPERATOR, LOGICAL_PLAN);
  }
}
