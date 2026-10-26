package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;

/**
 * A native pass this stage does not implement: it returns its input unchanged. Each is used only
 * where skipping it preserves results (design D5) and is disclosed as a placeholder in the support
 * output and the trace.
 */
final class PlaceholderPass implements OptimizerPass {

  private final String nativeName;

  private PlaceholderPass(String nativeName) {
    this.nativeName = nativeName;
  }

  static PlaceholderPass of(String nativeName) {
    return new PlaceholderPass(nativeName);
  }

  @Override
  public String nativeName() {
    return nativeName;
  }

  @Override
  public boolean isNative() {
    return true;
  }

  @Override
  public Status status() {
    return Status.PLACEHOLDER;
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, PassContext context) {
    return root;
  }
}
