package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizedPlan;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerTrace;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.CardinalityEstimator;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.OptimizerRule;
import io.github.semyonsinchenko.ladybug4j.optimizer.spi.RuleContext;
import io.github.semyonsinchenko.ladybug4j.planner.PlanRewrites;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.SemiMaskTargets;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Accumulate;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.CountRelTable;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.Limit;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.RecursiveExtend;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalOperator.SemiMasker;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskPosition;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SemiMaskTargetType;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipDependency;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipDirection;
import io.github.semyonsinchenko.ladybug4j.planner.plan.SipInfo;
import java.util.ArrayList;
import java.util.List;
import java.util.Optional;
import java.util.OptionalLong;
import org.junit.jupiter.api.Test;

/** The optimizer delta scenarios of recursive extends (tasks 4.3, 4.4, 5.1, 5.2, 5.3). */
class RecursiveExtendOptimizerTest {

  private static <T extends LogicalOperator> List<T> all(LogicalOperator root, Class<T> type) {
    List<T> result = new ArrayList<>();
    collect(root, type, result);
    return result;
  }

  private static <T extends LogicalOperator> void collect(
      LogicalOperator operator, Class<T> type, List<T> out) {
    if (type.isInstance(operator)) {
      out.add(type.cast(operator));
    }
    for (LogicalOperator child : operator.children()) {
      collect(child, type, out);
    }
  }

  private static OptimizedPlan optimize(String query, PlannerStatistics statistics) {
    BoundStatement statement = PlannerFixtures.bind(query);
    return Optimizer.optimize(statement, Optional.of(statistics), statistics.snapshotId());
  }

  private static List<String> reasons(OptimizedPlan optimized, String pass) {
    for (OptimizerTrace.Entry entry : optimized.trace().entries()) {
      if (entry.name().equals(pass)) {
        return entry.reasons();
      }
    }
    return List.of();
  }

  private static PlannerStatistics statistics(long people, long knows) {
    return new StatisticsBuilder()
        .node("Person", people, "ID", people, "firstName", people)
        .rel("knows", knows, knows, 1, knows, 1)
        .build();
  }

  private static RecursiveExtend recursive(LogicalPlan plan) {
    return all(plan.root(), RecursiveExtend.class).getFirst();
  }

  private static HashJoin recursiveJoin(LogicalPlan plan) {
    RecursiveExtend extend = recursive(plan);
    HashJoin owner = null;
    for (HashJoin join : all(plan.root(), HashJoin.class)) {
      if (contains(join.probe(), extend)) {
        owner = join;
      }
    }
    return owner;
  }

  private static boolean contains(LogicalOperator root, LogicalOperator target) {
    if (root == target) {
      return true;
    }
    for (LogicalOperator child : root.children()) {
      if (contains(child, target)) {
        return true;
      }
    }
    return false;
  }

  // 4.4 Estimate formula.

  @Test
  void recursiveExtensionRateFollowsTheNativeFormula() {
    PlannerStatistics statistics = statistics(100, 50);
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (a:Person)-[:knows*1..3]->(b:Person) WHERE a.ID = 1 RETURN b.ID");
    CardinalityEstimator estimator =
        CardinalityEstimator.of(statement, statistics, CardinalityEstimator.Mode.PLANNING);
    RecursiveExtend extend = recursive(Planner.plan(statement));
    // one-hop rate 50 / 100 = 0.5; * max(3, 1) = 1.5; below the 50 relationship cap; * 100.
    assertEquals(1.5 * 100, estimator.extensionRate(extend), 1e-9);
  }

  @Test
  void recursiveExtensionRateIsCappedAtTheRelationshipCount() {
    PlannerStatistics statistics =
        new StatisticsBuilder()
            .node("Person", 10, "ID", 10, "firstName", 10)
            .rel("knows", 20, 20, 2, 20, 2)
            .build();
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (a:Person)-[:knows*1..30]->(b:Person) WHERE a.ID = 1 RETURN b.ID");
    CardinalityEstimator estimator =
        CardinalityEstimator.of(statement, statistics, CardinalityEstimator.Mode.PLANNING);
    RecursiveExtend extend = recursive(Planner.plan(statement));
    // 2 * 30 = 60 exceeds the 20-row relationship count, so the count caps it: 20 * 100.
    assertEquals(20.0 * 100, estimator.extensionRate(extend), 1e-9);
  }

  @Test
  void recursiveProbeCostIsTheBuildCardinalityTimesOneThousand() {
    PlannerStatistics statistics = statistics(100, 50);
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (a:Person)-[:knows*1..2]->(b:Person) WHERE a.ID = 1 RETURN b.ID");
    LogicalPlan plan = Planner.plan(statement);
    CardinalityEstimator estimator =
        CardinalityEstimator.of(statement, statistics, CardinalityEstimator.Mode.PLANNING);
    HashJoin join = recursiveJoin(plan);
    assertNotNull(join);
    long build = estimator.cardinality(join.build());
    long output = estimator.cardinality(join);
    assertEquals(
        build * 1000 + estimator.cost(join.build()) + output + output + 2 * build,
        estimator.cost(join));
  }

  /**
   * F24: the recursive probe root's planning cardinality is the extension rate times the build
   * plan's cardinality, as native {@code appendRecursiveExtend} stores on its PathPropertyProbe,
   * not the rate times the bound node's domain. A filtered build therefore lowers the probe
   * estimate; the optimizer sees this after filter pushdown.
   */
  @Test
  void recursiveProbeCardinalityIsTheRateTimesTheBuild() {
    PlannerStatistics statistics = statistics(100, 50);
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (a:Person)-[:knows*1..3]->(b:Person) WHERE a.ID = 1 RETURN b.ID");
    OptimizedPlan optimized =
        optimize(
            "MATCH (a:Person)-[:knows*1..3]->(b:Person) WHERE a.ID = 1 RETURN b.ID", statistics);
    LogicalPlan plan = optimized.plan();
    HashJoin join = null;
    for (HashJoin candidate : all(plan.root(), HashJoin.class)) {
      LogicalOperator probe = candidate.probe();
      while (probe instanceof LogicalOperator.Flatten flatten) {
        probe = flatten.child();
      }
      if (probe instanceof RecursiveExtend) {
        join = candidate;
        break;
      }
    }
    assertNotNull(join, plan.explain());
    CardinalityEstimator estimator =
        CardinalityEstimator.of(statement, statistics, CardinalityEstimator.Mode.PLANNING);
    long build = estimator.cardinality(join.build());
    assertEquals(1, build, "the filtered build is one row\n" + plan.explain());
    long rate = (long) (1.5 * 100);
    assertEquals(rate * build, estimator.probeCardinality(join), plan.explain());
    // Without the filter the build is the whole 100-row node domain, far above the filtered one.
    BoundStatement unfiltered =
        PlannerFixtures.bind("MATCH (a:Person)-[:knows*1..3]->(b:Person) RETURN b.ID");
    OptimizedPlan unfilteredPlan =
        optimize("MATCH (a:Person)-[:knows*1..3]->(b:Person) RETURN b.ID", statistics);
    HashJoin unfilteredJoin =
        all(unfilteredPlan.plan().root(), HashJoin.class).stream()
            .filter(
                candidate -> {
                  LogicalOperator probe = candidate.probe();
                  while (probe instanceof LogicalOperator.Flatten flatten) {
                    probe = flatten.child();
                  }
                  return probe instanceof RecursiveExtend;
                })
            .findFirst()
            .orElseThrow(() -> new AssertionError(unfilteredPlan.plan().explain()));
    CardinalityEstimator unfilteredEstimator =
        CardinalityEstimator.of(unfiltered, statistics, CardinalityEstimator.Mode.PLANNING);
    assertTrue(
        unfilteredEstimator.probeCardinality(unfilteredJoin) > estimator.probeCardinality(join),
        unfilteredPlan.plan().explain());
  }

  // 5.1 SIP.

  @Test
  void recursiveInputNodeIsMasked() {
    OptimizedPlan optimized =
        optimize(
            "MATCH (a:Person)-[:knows*1..2]->(b:Person) WHERE a.ID = 1 RETURN b.ID",
            statistics(100, 50));
    LogicalPlan plan = optimized.plan();
    HashJoin join = recursiveJoin(plan);
    assertNotNull(join, plan.explain());
    assertEquals(SipInfo.BUILD_TO_PROBE, join.sipInfo(), plan.explain());
    SemiMasker masker =
        all(join.build(), SemiMasker.class).stream()
            .filter(m -> m.targetType() == SemiMaskTargetType.RECURSIVE_EXTEND_INPUT_NODE)
            .findFirst()
            .orElseThrow(() -> new AssertionError(plan.explain()));
    assertTrue(recursive(plan).inputNodeMasked(), plan.explain());
    assertEquals(
        List.of(recursive(plan)),
        SemiMaskTargets.resolve(plan, idOf(plan, masker)).stream().map(plan::operator).toList());
  }

  @Test
  void recursiveOutputNodeIsMasked() {
    OptimizedPlan optimized =
        optimize(
            "MATCH (a:Person)-[:knows*1..2]->(b:Person)"
                + " WHERE a.ID = 1 AND b.ID = 1 RETURN a.ID",
            statistics(100, 50));
    LogicalPlan plan = optimized.plan();
    boolean output =
        all(plan.root(), SemiMasker.class).stream()
            .anyMatch(m -> m.targetType() == SemiMaskTargetType.RECURSIVE_EXTEND_OUTPUT_NODE);
    assertTrue(output, plan.explain());
    assertTrue(
        all(plan.root(), RecursiveExtend.class).stream()
            .anyMatch(RecursiveExtend::outputNodeMasked),
        plan.explain());
  }

  @Test
  void probeToBuildMasksTheBuildSideOfARecursiveProbe() {
    OptimizedPlan optimized =
        optimize(
            "MATCH (a:Person)-[:knows*1..1 (r, n | WHERE n.ID > 1)]->(b:Person)"
                + " RETURN a.firstName",
            statistics(10000, 10));
    LogicalPlan plan = optimized.plan();
    HashJoin join = recursiveJoin(plan);
    assertEquals(SipInfo.PROBE_TO_BUILD, join.sipInfo(), plan.explain());
    assertInstanceOf(Accumulate.class, join.probe(), plan.explain());
    assertFalse(all(join.probe(), RecursiveExtend.class).isEmpty(), plan.explain());
    assertTrue(
        all(join.probe(), SemiMasker.class).stream()
            .anyMatch(m -> m.targetType() == SemiMaskTargetType.SCAN_NODE),
        plan.explain());
  }

  /**
   * The SIP scenario "Probe-to-build masks a recursive extend's sources": a recursive extend on the
   * build side that starts from the key node takes the probe side's masker as its input mask, as
   * native {@code tryApplySemiMask} gives recursive targets priority in both directions.
   */
  @Test
  void probeToBuildMasksTheSourcesOfARecursiveBuild() {
    OptimizedPlan optimized =
        optimize(
            "MATCH (a:Person) WHERE a.ID = 1 WITH a, a.firstName AS name"
                + " MATCH (a)-[:knows*1..2]->(b:Person) RETURN name, b.ID",
            statistics(100, 50));
    LogicalPlan plan = optimized.plan();
    RecursiveExtend extend = recursive(plan);
    assertTrue(extend.inputNodeMasked(), plan.explain());
    SemiMasker masker =
        all(plan.root(), SemiMasker.class).stream()
            .filter(m -> m.targetType() == SemiMaskTargetType.RECURSIVE_EXTEND_INPUT_NODE)
            .findFirst()
            .orElseThrow(() -> new AssertionError(plan.explain()));
    SemiMaskTargets.Resolution resolution =
        SemiMaskTargets.resolution(plan.root(), idOf(plan, masker));
    assertEquals(SipInfo.PROBE_TO_BUILD, resolution.sipInfo(), plan.explain());
    assertEquals(List.of(extend), resolution.targetIds().stream().map(plan::operator).toList());
  }

  // 5.2 Limit pushdown.

  @Test
  void limitReachesTheRecursiveExtend() {
    OptimizedPlan optimized =
        optimize(
            "MATCH (a:Person)-[:knows*1..3]->(b:Person) WHERE a.ID = 1 RETURN b.ID LIMIT 5",
            statistics(100, 50));
    LogicalPlan plan = optimized.plan();
    assertEquals(OptionalLong.of(5), recursive(plan).limit(), plan.explain());
    assertTrue(
        all(plan.root(), Limit.class).stream().anyMatch(l -> l.limit().equals(OptionalLong.of(5))),
        plan.explain());
    assertTrue(
        reasons(optimized, "LimitPushDownOptimizer").stream()
            .anyMatch(r -> r.contains("limit 5 pushed into the recursive extend")),
        String.join("\n", reasons(optimized, "LimitPushDownOptimizer")));
  }

  @Test
  void unsafeJoinKeepsTheLimitAbove() {
    BoundStatement statement =
        PlannerFixtures.bind(
            "MATCH (a:Person)-[:knows*1..3]->(b:Person) WHERE a.ID = 1 RETURN b.ID LIMIT 5");
    PassSequence sequence =
        PassSequence.nativeOrder().insertBefore("LimitPushDownOptimizer", new ProhibitSipPass());
    OptimizedPlan optimized =
        Optimizer.optimize(
            statement,
            Optional.of(statistics(100, 50)),
            statistics(100, 50).snapshotId(),
            sequence);
    assertTrue(recursive(optimized.plan()).limit().isEmpty(), optimized.plan().explain());
    assertTrue(
        reasons(optimized, "LimitPushDownOptimizer").stream()
            .anyMatch(r -> r.contains("build-to-probe SIP does not mask its input node")),
        "no reason; all:\n" + String.join("\n", reasons(optimized, "LimitPushDownOptimizer")));
  }

  @Test
  void aFilteredJoinDirectlyAboveTheExtendKeepsTheLimit() {
    // J1(probe=J2(probe=RE, build=Filter(Scan a)), build=Filter(Scan b)): J1's build can drop a
    // probe row, so the limit must stay above the extend.
    OptimizedPlan optimized =
        optimize(
            "MATCH (a:Person)-[:knows*1..3]->(b:Person) WHERE a.ID = 1 AND b.firstName = 'X' "
                + "RETURN b.ID LIMIT 5",
            statistics(100, 50));
    LogicalPlan plan = optimized.plan();
    assertTrue(recursive(plan).limit().isEmpty(), plan.explain());
    assertTrue(
        reasons(optimized, "LimitPushDownOptimizer").stream()
            .anyMatch(r -> r.contains("a join between it and the limit can drop probe rows")),
        "no reason; all:\n" + String.join("\n", reasons(optimized, "LimitPushDownOptimizer")));
  }

  @Test
  void removedJoinPushesTheLimit() {
    OptimizedPlan optimized =
        optimize(
            "MATCH (a:Person)-[:knows*1..3]->(b:Person) RETURN 1 LIMIT 5", statistics(100, 50));
    assertEquals(
        OptionalLong.of(5), recursive(optimized.plan()).limit(), optimized.plan().explain());
    assertTrue(
        reasons(optimized, "LimitPushDownOptimizer").stream()
            .anyMatch(r -> r.contains("join removed")),
        String.join("\n", reasons(optimized, "LimitPushDownOptimizer")));
  }

  // 5.3 Rewrites.

  @Test
  void countOverARecursivePatternIsNotRewritten() {
    BoundStatement statement =
        PlannerFixtures.bind("MATCH (a:Person)-[:knows*1..2]->(b:Person) RETURN count(*)");
    PlannerStatistics statistics = statistics(20, 40);
    LogicalPlan reference = Planner.plan(statement);
    OptimizedPlan optimized =
        Optimizer.optimize(statement, Optional.of(statistics), statistics.snapshotId());
    assertTrue(
        all(optimized.plan().root(), CountRelTable.class).isEmpty(), optimized.plan().explain());
    InMemoryGraph graph = new InMemoryGraph(PlanEquivalenceTest.catalog());
    List<io.github.semyonsinchenko.ladybug4j.common.compat.InternalId> ids = new ArrayList<>();
    for (int i = 0; i < 4; i++) {
      ids.add(graph.node("Person", "ID", (long) i, "firstName", "p" + i));
    }
    graph.edge("knows", ids.get(0), ids.get(1));
    graph.edge("knows", ids.get(1), ids.get(2));
    graph.edge("knows", ids.get(2), ids.get(0));
    assertEquals(
        LogicalPlanInterpreter.execute(reference, graph),
        LogicalPlanInterpreter.execute(optimized.plan(), graph));
    assertEquals(6L, LogicalPlanInterpreter.execute(optimized.plan(), graph).getFirst().getFirst());
  }

  /** Marks every recursive-extend join {@code PROHIBIT}, as a "SIP prohibited" run would. */
  private static final class ProhibitSipPass implements OptimizerRule {
    @Override
    public String name() {
      return "ProhibitSip";
    }

    @Override
    public LogicalOperator apply(LogicalOperator root, RuleContext context) {
      return PlanRewrites.transformUp(
          root,
          operator -> {
            if (operator instanceof HashJoin join
                && (join.probe() instanceof RecursiveExtend || containsRecursive(join.probe()))) {
              return new HashJoin(
                  join.joinNodeIds(),
                  join.joinType(),
                  new SipInfo(SemiMaskPosition.PROHIBIT, SipDependency.NONE, SipDirection.NONE),
                  join.probe(),
                  join.build(),
                  join.alternatives(),
                  null);
            }
            return operator;
          });
    }

    private static boolean containsRecursive(LogicalOperator operator) {
      if (operator instanceof RecursiveExtend) {
        return true;
      }
      for (LogicalOperator child : operator.children()) {
        if (containsRecursive(child)) {
          return true;
        }
      }
      return false;
    }
  }

  private static int idOf(LogicalPlan plan, LogicalOperator operator) {
    return plan.operatorId(operator);
  }
}
