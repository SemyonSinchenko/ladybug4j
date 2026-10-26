package io.github.semyonsinchenko.ladybug4j.optimizer;

import io.github.semyonsinchenko.ladybug4j.planner.JoinType;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import io.github.semyonsinchenko.ladybug4j.planner.ScanNodeTableType;

/**
 * Native {@code RemoveUnnecessaryJoinOptimizer}: an inner node-ID join whose build side, then whose
 * probe side, is a bare plain scan of no property only re-binds the key node, so that side is
 * dropped. Native skips only {@code MARK} and {@code LEFT} joins and does not check the scan type,
 * because every scan is plain at its position; requiring {@code INNER} and {@code SCAN} keeps a
 * {@code COUNT} join or a primary-key scan, whose lookup filters rows, from being dropped.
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
          if (!(operator instanceof HashJoin join) || join.joinType() != JoinType.INNER) {
            return operator;
          }
          if (bare(join.build())) {
            context.reason(Describe.operator(join) + ": build side is a bare scan; dropped");
            return join.probe();
          }
          if (bare(join.probe())) {
            context.reason(Describe.operator(join) + ": probe side is a bare scan; dropped");
            return join.build();
          }
          return operator;
        });
  }

  private static boolean bare(LogicalOperator side) {
    return side instanceof ScanNodeTable scan
        && scan.scanType() == ScanNodeTableType.SCAN
        && scan.properties().isEmpty();
  }
}
