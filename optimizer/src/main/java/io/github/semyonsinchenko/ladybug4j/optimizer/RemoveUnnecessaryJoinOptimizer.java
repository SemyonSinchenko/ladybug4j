package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;

/**
 * Native {@code RemoveUnnecessaryJoinOptimizer}: an inner node-ID join whose build side, then whose
 * probe side, is a bare scan of no property only re-binds the key node, so that side is dropped.
 */
final class RemoveUnnecessaryJoinOptimizer extends NativePass {

  @Override
  public String nativeName() {
    return "RemoveUnnecessaryJoinOptimizer";
  }

  @Override
  public LogicalOperator apply(LogicalOperator root, PassContext context) {
    return PlanRewrites.transformUp(
        root,
        operator -> {
          if (!(operator instanceof HashJoin join)) {
            return operator;
          }
          if (join.build() instanceof ScanNodeTable scan && scan.properties().isEmpty()) {
            context.reason(Describe.operator(join) + ": build side is a bare scan; dropped");
            return join.probe();
          }
          if (join.probe() instanceof ScanNodeTable scan && scan.properties().isEmpty()) {
            context.reason(Describe.operator(join) + ": probe side is a bare scan; dropped");
            return join.build();
          }
          return operator;
        });
  }
}
