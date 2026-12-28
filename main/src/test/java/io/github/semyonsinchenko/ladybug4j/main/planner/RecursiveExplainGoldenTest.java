package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizedPlan;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerTrace;
import io.github.semyonsinchenko.ladybug4j.optimizer.estimate.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Optional;
import java.util.stream.Stream;
import org.junit.jupiter.api.DynamicTest;
import org.junit.jupiter.api.TestFactory;

/**
 * The reviewed explain goldens of the recursive extend (planner and optimizer delta): the plan
 * shape, the build-to-probe SIP trace, the pushed limit, and probe-to-build SIP over a recursive
 * probe. Run with {@code -Dladybug4j.updateGoldens=true} to rewrite them.
 */
class RecursiveExplainGoldenTest {

  static final Path GOLDENS = Path.of("src/test/resources/golden/planner/recursive");

  private static final String RECURSIVE_PLAN =
      "MATCH (a:Person)-[:knows* TRAIL 2..3 (r, n | WHERE n.ID > 1)]->(b:Person) RETURN b.ID";

  private static final String SIP =
      "MATCH (a:Person)-[:knows*1..2]->(b:Person) WHERE a.ID = 1 RETURN b.ID";

  private static final String LIMIT = SIP + " LIMIT 5";

  private static final String PROBE_TO_BUILD =
      "MATCH (a:Person)-[:knows*1..1 (r, n | WHERE n.ID > 1)]->(b:Person) RETURN a.firstName";

  private static PlannerStatistics standard() {
    return new StatisticsBuilder()
        .node("Person", 100, "ID", 100, "firstName", 100)
        .rel("knows", 50, 50, 1, 50, 1)
        .build();
  }

  private static PlannerStatistics sparse() {
    return new StatisticsBuilder()
        .node("Person", 10000, "ID", 10000, "firstName", 10000)
        .rel("knows", 10, 10, 1, 10, 1)
        .build();
  }

  static String planner(String query) {
    LogicalPlan plan = Planner.plan(PlannerFixtures.bind(query));
    return "encodeJoin " + plan.encodeJoin() + "\n" + plan.explain();
  }

  static String optimized(String query, PlannerStatistics statistics, String pass) {
    BoundStatement statement = PlannerFixtures.bind(query);
    OptimizedPlan optimized =
        Optimizer.optimize(statement, Optional.of(statistics), statistics.snapshotId());
    StringBuilder out = new StringBuilder();
    out.append("encodeJoin ").append(optimized.plan().encodeJoin()).append('\n');
    out.append(optimized.plan().explain());
    out.append("TRACE ").append(pass).append('\n');
    for (OptimizerTrace.Entry entry : optimized.trace().entries()) {
      if (entry.name().equals(pass)) {
        for (String reason : entry.reasons()) {
          out.append("  ").append(reason).append('\n');
        }
      }
    }
    return out.toString();
  }

  @TestFactory
  Stream<DynamicTest> explainMatchesItsGolden() {
    boolean update = Boolean.getBoolean("ladybug4j.updateGoldens");
    return Stream.of(
            new Case("plan", () -> planner(RECURSIVE_PLAN)),
            new Case("sip", () -> optimized(SIP, standard(), "HashJoinSIPOptimizer")),
            new Case("limit", () -> optimized(LIMIT, standard(), "LimitPushDownOptimizer")),
            new Case(
                "probe-to-build",
                () -> optimized(PROBE_TO_BUILD, sparse(), "HashJoinSIPOptimizer")))
        .map(
            test ->
                DynamicTest.dynamicTest(
                    test.name(),
                    () -> {
                      Path golden = GOLDENS.resolve(test.name() + ".logical");
                      String rendering = test.rendering().get();
                      if (update) {
                        Files.createDirectories(GOLDENS);
                        Files.writeString(golden, rendering);
                      }
                      assertTrue(Files.isRegularFile(golden), "missing golden " + golden);
                      assertEquals(Files.readString(golden), rendering);
                    }));
  }

  private record Case(String name, java.util.function.Supplier<String> rendering) {}
}
