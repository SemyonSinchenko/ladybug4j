package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.planner.Factorization;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator;
import java.util.Optional;

/**
 * Native {@code FactorizationRewriter}: flattens are re-inserted only where an operator's flatten
 * rule needs them, including above the semi maskers and accumulates SIP placed.
 */
final class FactorizationRewriter extends NativePass {

  @Override
  public String nativeName() {
    return "FactorizationRewriter";
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, PassContext context) {
    return Factorization.reconstruct(root);
  }

  @Override
  public Optional<PlanValidator.Checkpoint> checkpoint() {
    return Optional.of(PlanValidator.Checkpoint.FACTORIZED);
  }
}
