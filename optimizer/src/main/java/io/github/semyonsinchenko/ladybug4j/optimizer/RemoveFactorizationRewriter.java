package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.planner.Factorization;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;

/** Native {@code RemoveFactorizationRewriter}: every flatten is stripped before the rewrites. */
final class RemoveFactorizationRewriter extends NativePass {

  @Override
  public String nativeName() {
    return "RemoveFactorizationRewriter";
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, PassContext context) {
    return Factorization.strip(root);
  }
}
