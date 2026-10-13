package io.github.semyonsinchenko.ladybug4j.optimizer;

import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.placeholder;

import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import java.util.List;
import java.util.Set;

/**
 * The {@code optimizer} contract catalog: exactly one support entry for every public contract type
 * of this module.
 */
public final class OptimizerContracts {

  /** Optimizer rewrite pass contract. */
  public static final SupportEntry OPTIMIZER_PASS =
      placeholder(
          "optimizer",
          "OptimizerPass",
          "LBJ-optimizer-pass",
          Set.of(StateOwnership.IMMUTABLE_PLAN));

  /** Ordered rewrite-pass sequence contract. */
  public static final SupportEntry PASS_SEQUENCE =
      placeholder(
          "optimizer",
          "PassSequence",
          "LBJ-optimizer-pass-sequence",
          Set.of(StateOwnership.IMMUTABLE_PLAN));

  private OptimizerContracts() {}

  /** Every {@code optimizer} support entry in catalog order. */
  public static List<SupportEntry> all() {
    return List.of(OPTIMIZER_PASS, PASS_SEQUENCE);
  }
}
