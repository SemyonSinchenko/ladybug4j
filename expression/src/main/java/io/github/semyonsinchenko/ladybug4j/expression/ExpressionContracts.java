package io.github.semyonsinchenko.ladybug4j.expression;

import static io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry.placeholder;

import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import java.util.List;
import java.util.Set;

/**
 * The {@code expression} contract catalog: exactly one support entry for every public contract type
 * of this module.
 */
public final class ExpressionContracts {

  /** Scalar/vector evaluator-oracle contract. */
  public static final SupportEntry EXPRESSION_EVALUATOR =
      placeholder(
          "expression",
          "ExpressionEvaluator",
          "LBJ-expression-evaluator",
          Set.of(StateOwnership.WORKER_LOCAL));

  private ExpressionContracts() {}

  /** Every {@code expression} support entry in catalog order. */
  public static List<SupportEntry> all() {
    return List.of(EXPRESSION_EVALUATOR);
  }
}
