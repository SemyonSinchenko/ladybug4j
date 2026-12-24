package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.fail;

import io.github.semyonsinchenko.ladybug4j.binder.BoundExpression.PropertyExpression;
import io.github.semyonsinchenko.ladybug4j.binder.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.optimizer.CardinalityEstimator;
import io.github.semyonsinchenko.ladybug4j.optimizer.NativeCostModel;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerPass;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassContext;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.planner.CanonicalRetention;
import io.github.semyonsinchenko.ladybug4j.planner.CostBasedRetention;
import io.github.semyonsinchenko.ladybug4j.planner.EnumeratedPlans;
import io.github.semyonsinchenko.ladybug4j.planner.JoinOrderEnumerator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.Extend;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.HashJoin;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestFactory;

/**
 * The join shape the optimizer chooses for each of the 30 benchmark queries over the optimizer
 * fixture's statistics equals native {@code v0.22.1}'s recorded {@code EXPLAIN LOGICAL} plan
 * (optimizer manifest {@code benchmarkPlans}), primary-key lookup joins included (q01, q03, q07,
 * q17): the preorder of scans (with their variables), extensions, filters, joins, lookups,
 * intersections, cross products, aggregates, and limits. Projections, flattens, and SIP operators
 * are spliced out, because Ladybug4j makes native's implicit flattens explicit, and intersection
 * builds are compared in shape order, since native takes them in hash order. The Ladybug4j-only
 * existence rewrite, which native lacks, is left out of the compared optimization.
 *
 * <p>The same holds for the recorded workload shapes (manifest {@code shapePlans}: LSQB q6 and
 * temporal {@code b02_fan_in_window_ctl}, written over the fixture schema), whose join order
 * Ladybug4j once chose differently from native. LSQB q3 truncates at {@code MAX_NUM_SUBGRAPH} in
 * native too, where native keeps the subgraphs its hash container visits first; it is checked for
 * its property instead: no hash-join build holds a two-hop {@code knows}-only pattern.
 *
 * <p>Native breaks a join-order cost tie by its hash-container order, Ladybug4j by canonical
 * enumeration order. When the chosen shape differs, native's shape must therefore be an enumerated
 * plan of the query graph, cost-retained or canonical, whose planning cost equals the chosen
 * plan's.
 */
class BenchmarkNativePlanTest {

  private static final Set<String> COMPARED =
      Set.of(
          "SCAN_NODE_TABLE",
          "EXTEND",
          "FILTER",
          "HASH_JOIN",
          "QUERY_PRIMARY_KEY_LOOKUP",
          "INTERSECT",
          "CROSS_PRODUCT",
          "AGGREGATE",
          "COUNT_REL_TABLE",
          "LIMIT");

  /**
   * Queries whose native shape Ladybug4j does not enumerate for a reason outside the lookup join:
   * q30 intersects on native's node and build keys, but its probe starts at {@code creator}, which
   * the native cost formulas price below native's {@code post} start; see {@link
   * #q30IntersectsOnNativesNodeAndBuildKeys()}.
   */
  private static final Set<String> OUTSIDE_LOOKUP_SCOPE = Set.of("q30");

  /**
   * Recorded shapes whose whole plan the JVM-specific count-chain rewrite replaces (a keyless count
   * of a chain whose ends must differ); their join shape is compared with that rewrite left out.
   */
  private static final Set<String> COUNT_CHAIN_SHAPES = Set.of("lsqb-q6");

  /** Recorded shapes whose native enumeration truncates, checked for their property instead. */
  private static final Set<String> TRUNCATED_SHAPES = Set.of("lsqb-q3");

  /** A compared operator and its compared descendants. */
  private record Node(String step, List<Node> children) {

    void preorder(List<String> out) {
      out.add(step);
      List<Node> ordered = new ArrayList<>(children);
      if (step.equals("INTERSECT") && ordered.size() > 2) {
        List<Node> builds = new ArrayList<>(ordered.subList(1, ordered.size()));
        builds.sort(Comparator.comparing(node -> node.steps().toString()));
        ordered = new ArrayList<>(List.of(ordered.getFirst()));
        ordered.addAll(builds);
      }
      for (Node child : ordered) {
        child.preorder(out);
      }
    }

    List<String> steps() {
      List<String> out = new ArrayList<>();
      preorder(out);
      return out;
    }
  }

  @SuppressWarnings("unchecked")
  @TestFactory
  Stream<DynamicTest> chosenPlansHaveNativeJoinShapes() {
    List<Map<String, Object>> plans =
        (List<Map<String, Object>>)
            OptimizerFixtureDatabase.object(NativeFixtures.optimizerManifest(), "database")
                .get("benchmarkPlans");
    assertEquals(30, plans.size());
    return plans.stream()
        .filter(entry -> !OUTSIDE_LOOKUP_SCOPE.contains((String) entry.get("name")))
        .map(
            entry ->
                DynamicTest.dynamicTest(
                    (String) entry.get("name"),
                    () -> {
                      Iterator<Map<String, Object>> operators =
                          ((List<Map<String, Object>>) entry.get("operators")).iterator();
                      List<Node> expected = nativeTree(operators);
                      assertFalse(operators.hasNext(), "one native plan tree");
                      String name = (String) entry.get("name");
                      assertNativeShape(
                          name,
                          PlannerFixtures.benchmarkQuery(Integer.parseInt(name.substring(1))),
                          steps(expected));
                    }));
  }

  @SuppressWarnings("unchecked")
  @TestFactory
  Stream<DynamicTest> chosenPlansHaveNativeJoinShapesForRecordedWorkloadShapes() {
    List<Map<String, Object>> plans =
        (List<Map<String, Object>>)
            OptimizerFixtureDatabase.object(NativeFixtures.optimizerManifest(), "database")
                .get("shapePlans");
    assertEquals(
        List.of("lsqb-q3", "lsqb-q6", "temporal-b02"),
        plans.stream().map(entry -> entry.get("name")).toList());
    return plans.stream()
        .map(
            entry ->
                DynamicTest.dynamicTest(
                    (String) entry.get("name"),
                    () -> {
                      Iterator<Map<String, Object>> operators =
                          ((List<Map<String, Object>>) entry.get("operators")).iterator();
                      List<Node> expected = nativeTree(operators);
                      assertFalse(operators.hasNext(), "one native plan tree");
                      String name = (String) entry.get("name");
                      String query = (String) entry.get("query");
                      if (TRUNCATED_SHAPES.contains(name)) {
                        assertNoKnowsOnlyBuild(name, query);
                      } else {
                        assertNativeShape(name, query, steps(expected));
                      }
                    }));
  }

  /** Q30 closes its triangle through native's intersection on c over creator and post. */
  @Test
  void q30IntersectsOnNativesNodeAndBuildKeys() {
    MemoryGovernor governor = new MemoryGovernor(256L << 20, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("benchmark-native-plan", ScopeRole.QUERY);
        OptimizerFixtureDatabase database = NativeFixtures.optimizerDatabase(governor, scope)) {
      BoundStatement statement = database.bind(PlannerFixtures.benchmarkQuery(30));
      PlannerStatistics statistics = database.collector.collect(statement);
      LogicalPlan chosen =
          Optimizer.optimize(statement, Optional.of(statistics), statistics.snapshotId()).plan();
      LogicalOperator.Intersect intersect = intersect(chosen.root());
      assertNotNull(intersect, chosen.explain());
      assertEquals("c._ID", intersect.intersectNodeId().render(), chosen.explain());
      Set<String> keys = new java.util.TreeSet<>();
      for (PropertyExpression key : intersect.keyNodeIds()) {
        keys.add(key.render());
      }
      assertEquals(Set.of("creator._ID", "post._ID"), keys, chosen.explain());
    }
  }

  private static LogicalOperator.Intersect intersect(LogicalOperator operator) {
    if (operator instanceof LogicalOperator.Intersect intersect) {
      return intersect;
    }
    for (LogicalOperator child : operator.children()) {
      LogicalOperator.Intersect found = intersect(child);
      if (found != null) {
        return found;
      }
    }
    return null;
  }

  private static void assertNativeShape(String name, String query, List<String> expected) {
    MemoryGovernor governor = new MemoryGovernor(256L << 20, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("benchmark-native-plan", ScopeRole.QUERY);
        OptimizerFixtureDatabase database = NativeFixtures.optimizerDatabase(governor, scope)) {
      BoundStatement statement = database.bind(query);
      PlannerStatistics statistics = database.collector.collect(statement);
      PassSequence passes = PassSequence.nativeOrder().replace("ExistenceRewriter", IDENTITY);
      if (COUNT_CHAIN_SHAPES.contains(name)) {
        passes = passes.replace("CountRelTableOptimizer", IDENTITY);
      }
      LogicalPlan chosen =
          Optimizer.optimize(statement, Optional.of(statistics), statistics.snapshotId(), passes)
              .plan();
      List<String> actual = steps(tree(chosen.root()));
      if (actual.equals(expected)) {
        return;
      }
      String label = "%s %s\n%s".formatted(name, actual, chosen.explain());
      NativeCostModel model =
          new NativeCostModel(
              CardinalityEstimator.of(statement, statistics, CardinalityEstimator.Mode.PLANNING));
      List<EnumeratedPlans> costed =
          JoinOrderEnumerator.enumerate(statement, new CostBasedRetention(model), model);
      List<EnumeratedPlans> all =
          JoinOrderEnumerator.enumerate(statement, new CanonicalRetention(), model);
      assertEquals(1, all.size(), "a tie is only compared for one query graph: " + label);
      long chosenCost = Long.MAX_VALUE;
      for (LogicalOperator plan : costed.getFirst().plans()) {
        chosenCost = Math.min(chosenCost, model.cost(plan));
      }
      // Canonical retention caps each root kind, so the cost-retained plans are searched too.
      List<LogicalOperator> candidates = new ArrayList<>(costed.getFirst().plans());
      candidates.addAll(all.getFirst().plans());
      for (LogicalOperator plan : candidates) {
        LogicalPlan forced =
            Optimizer.optimize(
                    statement,
                    Optional.of(statistics),
                    statistics.snapshotId(),
                    passes.replace("JoinOrder", NativeEstimateParityTest.forced(List.of(plan))))
                .plan();
        if (steps(tree(forced.root())).equals(expected)) {
          assertEquals(chosenCost, model.cost(plan), "native's shape is not a cost tie: " + label);
          return;
        }
      }
      fail("no enumerated plan has native's shape " + expected + ": " + label);
    }
  }

  private static void assertNoKnowsOnlyBuild(String name, String query) {
    MemoryGovernor governor = new MemoryGovernor(256L << 20, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("benchmark-native-plan", ScopeRole.QUERY);
        OptimizerFixtureDatabase database = NativeFixtures.optimizerDatabase(governor, scope)) {
      BoundStatement statement = database.bind(query);
      PlannerStatistics statistics = database.collector.collect(statement);
      LogicalPlan chosen =
          Optimizer.optimize(statement, Optional.of(statistics), statistics.snapshotId()).plan();
      assertNoKnowsOnlyBuild(name, chosen.root(), chosen);
    }
  }

  private static void assertNoKnowsOnlyBuild(
      String name, LogicalOperator operator, LogicalPlan plan) {
    if (operator instanceof HashJoin join) {
      List<String> rels = new ArrayList<>();
      relTables(join.build(), rels);
      boolean knowsOnly = rels.size() >= 2 && rels.stream().allMatch("knows"::equals);
      assertFalse(
          knowsOnly, name + ": a build holds a knows-only path " + rels + "\n" + plan.explain());
    }
    for (LogicalOperator child : operator.children()) {
      assertNoKnowsOnlyBuild(name, child, plan);
    }
  }

  private static void relTables(LogicalOperator operator, List<String> out) {
    if (operator instanceof Extend extend) {
      out.add(extend.rel().entries().getFirst().name());
    }
    for (LogicalOperator child : operator.children()) {
      relTables(child, out);
    }
  }

  /** A stand-in for a Ladybug4j-only pass that leaves the plan unchanged. */
  private static final OptimizerPass IDENTITY =
      new OptimizerPass() {
        @Override
        public String nativeName() {
          return "ExistenceRewriter";
        }

        @Override
        public boolean isNative() {
          return false;
        }

        @Override
        public Status status() {
          return Status.IMPLEMENTED;
        }

        @Override
        public LogicalOperator apply(LogicalOperator root, PassContext context) {
          return root;
        }
      };

  @SuppressWarnings("unchecked")
  private static List<Node> nativeTree(Iterator<Map<String, Object>> operators) {
    Map<String, Object> operator = operators.next();
    int arity = ((Number) operator.get("children")).intValue();
    List<Node> children = new ArrayList<>();
    for (int i = 0; i < arity; i++) {
      children.addAll(nativeTree(operators));
    }
    String name = (String) operator.get("operator");
    if (!COMPARED.contains(name)) {
      return children;
    }
    String variable = "";
    for (String detail : (List<String>) operator.get("details")) {
      if (detail.startsWith("Tables: ")) {
        variable = detail.substring(8, detail.indexOf('.'));
      }
    }
    return List.of(new Node(name + "(" + variable + ")", List.copyOf(children)));
  }

  private static List<Node> tree(LogicalOperator operator) {
    List<Node> children = new ArrayList<>();
    for (LogicalOperator child : operator.children()) {
      children.addAll(tree(child));
    }
    String name = operator.type().printName();
    if (!COMPARED.contains(name)) {
      return children;
    }
    String variable =
        operator instanceof ScanNodeTable scan ? scan.node().internalId().rawVariableName() : "";
    return List.of(new Node(name + "(" + variable + ")", List.copyOf(children)));
  }

  private static List<String> steps(List<Node> roots) {
    List<String> result = new ArrayList<>();
    for (Node root : roots) {
      root.preorder(result);
    }
    return result;
  }
}
