package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertSame;

import io.github.semyonsinchenko.ladybug4j.binder.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.main.testing.NativeFixtures;
import io.github.semyonsinchenko.ladybug4j.optimizer.CardinalityEstimator;
import io.github.semyonsinchenko.ladybug4j.optimizer.NativeCostModel;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizedPlan;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerPass;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassContext;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.planner.CanonicalRetention;
import io.github.semyonsinchenko.ladybug4j.planner.EnumeratedPlans;
import io.github.semyonsinchenko.ladybug4j.planner.JoinOrderEnumerator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.PlanEstimates;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/**
 * The final-plan estimates equal native {@code EXPLAIN LOGICAL} cardinalities for the fixture's
 * small queries (task 4.3): scans, filters, a primary-key lookup, one- and two-hop extensions, hash
 * joins, an intersection, a cross product, an aggregate, a limit, and a direct count. Native
 * join-order ties and its trivial-node joins can pick another shape than Ladybug4j's cost choice,
 * so each query is optimized with native's join shape, found among the combinations of every query
 * graph's enumerated plans by its operator signature, and then compared operator by operator. The
 * enumeration offers the primary-key lookup joins native's conditions admit under the fixture's
 * statistics.
 */
class NativeEstimateParityTest {

  /**
   * Operators whose estimates are compared; projections, flattens, and SIP operators pass input.
   */
  private static final Set<String> COMPARED =
      Set.of(
          "SCAN_NODE_TABLE",
          "EXTEND",
          "FILTER",
          "HASH_JOIN",
          "INTERSECT",
          "CROSS_PRODUCT",
          "AGGREGATE",
          "COUNT_REL_TABLE",
          "LIMIT",
          "RECURSIVE_EXTEND");

  /** One compared operator: type and, for a scan, its node variable. */
  private record Step(String operator, String variable, long cardinality) {}

  /** A compared operator with its compared descendants; other operators are spliced out. */
  private record Node(Step step, List<Node> children) {

    /**
     * Preorder steps, with an intersection's builds sorted by their shape: native takes them from
     * an {@code unordered_set} of relationship positions, so their order is hash order, and the
     * intersection estimate does not depend on it.
     */
    void preorder(List<Step> out) {
      out.add(step);
      List<Node> ordered = new ArrayList<>(children);
      if (step.operator().equals("INTERSECT") && ordered.size() > 2) {
        List<Node> builds = new ArrayList<>(ordered.subList(1, ordered.size()));
        builds.sort(Comparator.comparing(node -> shape(node.steps()).toString()));
        ordered = new ArrayList<>(List.of(ordered.getFirst()));
        ordered.addAll(builds);
      }
      for (Node child : ordered) {
        child.preorder(out);
      }
    }

    List<Step> steps() {
      List<Step> out = new ArrayList<>();
      preorder(out);
      return out;
    }
  }

  @SuppressWarnings("unchecked")
  @TestFactory
  Stream<DynamicTest> estimatesEqualNativeExplainLogical() {
    List<Map<String, Object>> estimates =
        (List<Map<String, Object>>)
            OptimizerFixtureDatabase.object(NativeFixtures.optimizerManifest(), "database")
                .get("estimates");
    return estimates.stream()
        .map(
            entry ->
                DynamicTest.dynamicTest(
                    (String) entry.get("name"),
                    () -> {
                      Iterator<Map<String, Object>> operators =
                          ((List<Map<String, Object>>) entry.get("operators")).iterator();
                      List<Node> roots = nativeTree(operators);
                      assertFalse(operators.hasNext(), "one native plan tree");
                      List<Step> expected = steps(roots);
                      assertEquals(expected, optimizedSteps((String) entry.get("query"), expected));
                    }));
  }

  /** The compared nodes of the native preorder subtree starting at {@code operators.next()}. */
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
    long cardinality = ((Number) operator.get("cardinality")).longValue();
    return List.of(new Node(new Step(name, variable, cardinality), List.copyOf(children)));
  }

  private static List<Step> steps(List<Node> roots) {
    List<Step> result = new ArrayList<>();
    for (Node root : roots) {
      root.preorder(result);
    }
    return result;
  }

  /** The compared steps of the optimized plan whose shape matches {@code expected}. */
  private static List<Step> optimizedSteps(String query, List<Step> expected) {
    MemoryGovernor governor = new MemoryGovernor(256L << 20, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("estimate-parity", ScopeRole.QUERY);
        OptimizerFixtureDatabase database = NativeFixtures.optimizerDatabase(governor, scope)) {
      BoundStatement statement = database.bind(query);
      PlannerStatistics statistics = database.collector.collect(statement);
      List<Step> found = null;
      for (List<LogicalOperator> candidate :
          combinations(
              JoinOrderEnumerator.enumerate(
                  statement,
                  new CanonicalRetention(),
                  new NativeCostModel(
                      CardinalityEstimator.of(
                          statement, statistics, CardinalityEstimator.Mode.PLANNING))))) {
        OptimizedPlan optimized =
            Optimizer.optimize(
                statement,
                Optional.of(statistics),
                statistics.snapshotId(),
                PassSequence.nativeOrder().replace("JoinOrder", forced(candidate)));
        List<Step> steps = steps(optimized.plan());
        if (shape(steps).equals(shape(expected))) {
          found = steps;
          break;
        }
      }
      assertNotNull(found, "no enumerated plan has native's shape " + shape(expected));
      return found;
    }
  }

  /** One enumerated plan per query graph, every combination, in enumeration order. */
  private static List<List<LogicalOperator>> combinations(List<EnumeratedPlans> graphs) {
    List<List<LogicalOperator>> result = List.of(List.of());
    for (EnumeratedPlans graph : graphs) {
      List<List<LogicalOperator>> next = new ArrayList<>();
      for (List<LogicalOperator> prefix : result) {
        for (LogicalOperator plan : graph.plans()) {
          List<LogicalOperator> combination = new ArrayList<>(prefix);
          combination.add(plan);
          next.add(List.copyOf(combination));
        }
      }
      result = next;
    }
    return result;
  }

  /** A join-order step that assembles {@code graphPlans} instead of choosing by cost. */
  static OptimizerPass forced(List<LogicalOperator> graphPlans) {
    return new OptimizerPass() {
      @Override
      public String nativeName() {
        return "JoinOrder";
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
        return Planner.assemble(context.statement(), graphPlans).root();
      }
    };
  }

  private static List<Step> steps(LogicalPlan plan) {
    int[] next = {0};
    List<Node> roots = tree(plan, plan.estimates().orElseThrow(), next);
    assertEquals(plan.operators().size(), next[0]);
    return steps(roots);
  }

  /** The compared nodes of the subtree at preorder position {@code next[0]}. */
  private static List<Node> tree(LogicalPlan plan, PlanEstimates estimates, int[] next) {
    int id = next[0]++;
    LogicalOperator operator = plan.operator(id);
    List<Node> children = new ArrayList<>();
    for (LogicalOperator child : operator.children()) {
      assertSame(child, plan.operator(next[0]), "preorder operator IDs");
      children.addAll(tree(plan, estimates, next));
    }
    LogicalOperatorType type = operator.type();
    if (!COMPARED.contains(type.printName())) {
      return children;
    }
    String variable =
        operator instanceof ScanNodeTable scan ? scan.node().internalId().rawVariableName() : "";
    return List.of(
        new Node(
            new Step(type.printName(), variable, estimates.cardinality(id)),
            List.copyOf(children)));
  }

  private static List<String> shape(List<Step> steps) {
    List<String> result = new ArrayList<>();
    for (Step step : steps) {
      result.add(step.operator() + "(" + step.variable() + ")");
    }
    return result;
  }
}
