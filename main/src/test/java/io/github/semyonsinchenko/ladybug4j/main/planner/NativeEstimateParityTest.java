package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;

import io.github.semyonsinchenko.ladybug4j.binder.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizedPlan;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerPass;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassContext;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.planner.CanonicalRetention;
import io.github.semyonsinchenko.ladybug4j.planner.JoinOrderEnumerator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator.ScanNodeTable;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperatorType;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.PlanEstimates;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/**
 * The final-plan estimates equal native {@code EXPLAIN LOGICAL} cardinalities for the fixture's
 * small queries (task 4.3). Native join-order ties and its trivial-node joins can pick another
 * shape than Ladybug4j's cost choice, so each query is optimized with native's join shape, found
 * among the enumerated plans by its operator signature, and then compared operator by operator.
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
          "LIMIT");

  /** One compared operator: type and, for a scan, its node variable. */
  private record Step(String operator, String variable, long cardinality) {}

  @SuppressWarnings("unchecked")
  @TestFactory
  Stream<DynamicTest> estimatesEqualNativeExplainLogical() {
    List<Map<String, Object>> estimates =
        (List<Map<String, Object>>)
            OptimizerFixtureDatabase.object(OptimizerFixtureDatabase.manifest(), "database")
                .get("estimates");
    return estimates.stream()
        .map(
            entry ->
                DynamicTest.dynamicTest(
                    (String) entry.get("name"),
                    () -> {
                      List<Step> expected = new ArrayList<>();
                      for (Map<String, Object> operator :
                          (List<Map<String, Object>>) entry.get("operators")) {
                        String name = (String) operator.get("operator");
                        if (!COMPARED.contains(name)) {
                          continue;
                        }
                        String variable = "";
                        for (String detail : (List<String>) operator.get("details")) {
                          if (detail.startsWith("Tables: ")) {
                            variable = detail.substring(8, detail.indexOf('.'));
                          }
                        }
                        expected.add(
                            new Step(
                                name,
                                variable,
                                ((Number) operator.get("cardinality")).longValue()));
                      }
                      assertEquals(expected, optimizedSteps((String) entry.get("query"), expected));
                    }));
  }

  /** The compared steps of the optimized plan whose shape matches {@code expected}. */
  private static List<Step> optimizedSteps(String query, List<Step> expected) {
    MemoryGovernor governor = new MemoryGovernor(256L << 20, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("estimate-parity", ScopeRole.QUERY);
        OptimizerFixtureDatabase database = OptimizerFixtureDatabase.open(governor, scope)) {
      BoundStatement statement = database.bind(query);
      PlannerStatistics statistics = database.collector.collect(statement);
      List<Step> found = null;
      for (LogicalOperator candidate :
          JoinOrderEnumerator.enumerate(statement, new CanonicalRetention()).getFirst().plans()) {
        List<OptimizerPass> passes = new ArrayList<>(PassSequence.nativeOrder().passes());
        passes.set(0, forced(candidate));
        OptimizedPlan optimized =
            Optimizer.optimize(
                statement,
                Optional.of(statistics),
                statistics.snapshotId(),
                PassSequence.of(passes));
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

  /** A join-order step that assembles {@code graphPlan} instead of choosing by cost. */
  private static OptimizerPass forced(LogicalOperator graphPlan) {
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
        return Planner.assemble(context.statement(), List.of(graphPlan)).root();
      }
    };
  }

  private static List<Step> steps(LogicalPlan plan) {
    PlanEstimates estimates = plan.estimates().orElseThrow();
    List<Step> result = new ArrayList<>();
    for (int id = 0; id < plan.operators().size(); id++) {
      LogicalOperator operator = plan.operator(id);
      LogicalOperatorType type = operator.type();
      if (!COMPARED.contains(type.printName())) {
        continue;
      }
      String variable =
          operator instanceof ScanNodeTable scan ? scan.node().internalId().rawVariableName() : "";
      result.add(new Step(type.printName(), variable, estimates.cardinality(id)));
    }
    return result;
  }

  private static List<String> shape(List<Step> steps) {
    List<String> result = new ArrayList<>();
    for (Step step : steps) {
      result.add(step.operator() + "(" + step.variable() + ")");
    }
    return result;
  }
}
