package io.github.semyonsinchenko.ladybug4j.main.planner;

import io.github.semyonsinchenko.ladybug4j.binder.Binder;
import io.github.semyonsinchenko.ladybug4j.binder.bound.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.binder.bound.ParameterValues;
import io.github.semyonsinchenko.ladybug4j.catalog.testing.TestSchemas;
import io.github.semyonsinchenko.ladybug4j.function.FunctionRegistry;
import io.github.semyonsinchenko.ladybug4j.main.binder.BinderFixtures;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerRules;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.plan.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.testing.TestConstants;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;

/** Binds and plans benchmark queries and ad-hoc statements against the benchmark catalog. */
final class PlannerFixtures {

  private PlannerFixtures() {}

  /**
   * The default rules without the join-order estimate rules that are on by default ({@code
   * DegreeMomentEstimates}, {@code ClosureSampleEstimates} and {@code NegatedEdgeDensity}), so a
   * test isolates the plan change of the one rule it switches on.
   */
  static OptimizerRules nativeEstimateRules() {
    return OptimizerRules.none()
        .withOptOut("DegreeMomentEstimates")
        .withOptOut("ClosureSampleEstimates")
        .withOptOut("NegatedEdgeDensity");
  }

  static String benchmarkQuery(int number) {
    try {
      return Files.readString(
          BinderFixtures.repositoryRoot()
              .resolve("benchmark/harness/workload/queries/q%02d.cypher".formatted(number)));
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static BoundStatement bind(String query) {
    return Binder.bind(
        BinderFixtures.parse(query),
        TestSchemas.benchmark(),
        FunctionRegistry.builtIn(),
        TestConstants.evaluator());
  }

  static LogicalPlan plan(String query) {
    return Planner.plan(bind(query));
  }

  static BoundStatement bind(String query, ParameterValues values) {
    return Binder.bind(
        BinderFixtures.parse(query),
        TestSchemas.benchmark(),
        FunctionRegistry.builtIn(),
        TestConstants.evaluator(),
        values);
  }

  static LogicalPlan plan(String query, ParameterValues values) {
    return Planner.plan(bind(query, values));
  }

  static LogicalPlan benchmark(int number) {
    return plan(benchmarkQuery(number));
  }
}
