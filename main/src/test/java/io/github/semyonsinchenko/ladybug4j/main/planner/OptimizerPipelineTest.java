package io.github.semyonsinchenko.ladybug4j.main.planner;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.binder.BoundStatement;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportStatus;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizedPlan;
import io.github.semyonsinchenko.ladybug4j.optimizer.Optimizer;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerContracts;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerPass;
import io.github.semyonsinchenko.ladybug4j.optimizer.OptimizerTrace;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassContext;
import io.github.semyonsinchenko.ladybug4j.optimizer.PassSequence;
import io.github.semyonsinchenko.ladybug4j.optimizer.PlannerStatistics;
import io.github.semyonsinchenko.ladybug4j.planner.Factorization;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalOperator;
import io.github.semyonsinchenko.ladybug4j.planner.LogicalPlan;
import io.github.semyonsinchenko.ladybug4j.planner.PlanValidator;
import io.github.semyonsinchenko.ladybug4j.planner.Planner;
import io.github.semyonsinchenko.ladybug4j.planner.PlannerInvariantException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * The optimizer pipeline (tasks 4.1, 7.1): the pass list follows the native order recorded in the
 * fixture manifest with one support entry per native pass, checkpoints name the pass that broke a
 * plan, unchanged passes keep the root object, and output is deterministic under repeated and
 * concurrent optimization.
 */
class OptimizerPipelineTest {

  private static final List<String> REQUIRED_PLACEHOLDERS =
      List.of(
          "CorrelatedSubqueryUnnestSolver",
          "UnwindDedupOptimizer",
          "ForeignJoinPushDownOptimizer",
          "GroupKeyPredicatePushDownOptimizer",
          "OrderByPushDownOptimizer",
          "AggKeyDependencyOptimizer");

  @SuppressWarnings("unchecked")
  @Test
  void passListMatchesTheNativeOrderOfTheManifest() {
    List<String> nativeOrder = (List<String>) OptimizerFixtureDatabase.manifest().get("passOrder");
    assertEquals(20, nativeOrder.size());
    assertEquals(nativeOrder, PassSequence.nativeOrder().nativePassNames());
    Map<String, SupportEntry> entries = new HashMap<>();
    for (SupportEntry entry : OptimizerContracts.passes()) {
      assertTrue(entries.put(entry.contract(), entry) == null, "one entry per pass");
    }
    assertEquals(new java.util.TreeSet<>(nativeOrder), new java.util.TreeSet<>(entries.keySet()));
    for (OptimizerPass pass : PassSequence.nativeOrder().passes()) {
      if (!pass.isNative()) {
        continue;
      }
      SupportStatus status = entries.get(pass.nativeName()).status();
      if (pass.status() == OptimizerPass.Status.IMPLEMENTED) {
        assertTrue(status != SupportStatus.PLACEHOLDER, pass.nativeName());
      } else if (!pass.nativeName().equals("CountRelTableOptimizer")) {
        // CountRelTableOptimizer runs twice: basic rewrite first, degree top-k placeholder second.
        assertEquals(SupportStatus.PLACEHOLDER, status, pass.nativeName());
      }
    }
    for (String placeholder : REQUIRED_PLACEHOLDERS) {
      assertEquals(SupportStatus.PLACEHOLDER, entries.get(placeholder).status(), placeholder);
      assertEquals("", entries.get(placeholder).supportedScope());
    }
  }

  @Test
  void placeholdersAndNoOpPassesReturnTheSameRoot() {
    BoundStatement statement = PlanEquivalenceTest.bound(2);
    LogicalOperator root = Factorization.strip(Planner.plan(statement).root());
    PassContext context = PassContext.create(statement, Optional.empty(), TestStatistics.SNAPSHOT);
    for (OptimizerPass pass : PassSequence.nativeOrder().passes()) {
      if (pass.status() == OptimizerPass.Status.PLACEHOLDER) {
        assertSame(root, pass.apply(root, context), pass.nativeName());
      }
    }
    OptimizedPlan optimized =
        Optimizer.optimize(statement, Optional.empty(), TestStatistics.SNAPSHOT);
    for (OptimizerTrace.Entry entry : optimized.trace().entries()) {
      if (entry.status() == OptimizerPass.Status.PLACEHOLDER) {
        assertFalse(entry.changed(), entry.name());
      }
    }
    assertTrue(
        optimized
            .trace()
            .render()
            .contains("4 CorrelatedSubqueryUnnestSolver PLACEHOLDER unchanged\n"),
        optimized.trace().render());
  }

  @Test
  void aCheckpointNamesThePassThatBrokeThePlan() {
    BoundStatement statement = PlanEquivalenceTest.bound(1);
    OptimizerPass broken =
        new OptimizerPass() {
          @Override
          public String nativeName() {
            return "BrokenFactorization";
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
            // Reconstruct, then drop every flatten again: flatten-requiring inputs lose flatness.
            return Factorization.strip(Factorization.reconstruct(root));
          }

          @Override
          public Optional<PlanValidator.Checkpoint> checkpoint() {
            return Optional.of(PlanValidator.Checkpoint.FACTORIZED);
          }
        };
    List<OptimizerPass> passes = new ArrayList<>();
    for (OptimizerPass pass : PassSequence.nativeOrder().passes()) {
      passes.add(pass.nativeName().equals("FactorizationRewriter") ? broken : pass);
    }
    PlannerInvariantException failure =
        assertThrows(
            PlannerInvariantException.class,
            () ->
                Optimizer.optimize(
                    statement, Optional.empty(), TestStatistics.SNAPSHOT, PassSequence.of(passes)));
    assertTrue(failure.getMessage().contains("BrokenFactorization"), failure.getMessage());
    assertTrue(failure.getMessage().contains("FACTORIZED checkpoint"), failure.getMessage());
  }

  @Test
  @Timeout(300)
  void outputIsDeterministicUnderRepeatedAndConcurrentRuns() throws Exception {
    ExecutorService executor = Executors.newFixedThreadPool(4);
    try {
      for (int query = 1; query <= 30; query++) {
        BoundStatement statement = PlanEquivalenceTest.bound(query);
        PlannerStatistics statistics =
            TestStatistics.of(BenchmarkOptimizationTest.graph(statement, query, 5));
        String expected =
            render(Optimizer.optimize(statement, Optional.of(statistics), TestStatistics.SNAPSHOT));
        assertEquals(
            expected,
            render(Optimizer.optimize(statement, Optional.of(statistics), TestStatistics.SNAPSHOT)),
            "q" + query + " repeated");
        List<Future<String>> runs = new ArrayList<>();
        for (int i = 0; i < 8; i++) {
          runs.add(
              executor.submit(
                  () ->
                      render(
                          Optimizer.optimize(
                              statement, Optional.of(statistics), TestStatistics.SNAPSHOT))));
        }
        for (Future<String> run : runs) {
          assertEquals(
              expected,
              run.get(Duration.ofSeconds(60).toMillis(), TimeUnit.MILLISECONDS),
              "q" + query + " concurrent");
        }
      }
    } finally {
      executor.shutdownNow();
      assertTrue(executor.awaitTermination(60, TimeUnit.SECONDS), "workers stopped");
    }
  }

  @Test
  void withoutStatisticsTheReferenceJoinOrderStays() {
    for (int query = 1; query <= 30; query++) {
      BoundStatement statement = PlanEquivalenceTest.bound(query);
      OptimizedPlan optimized =
          Optimizer.optimize(statement, Optional.empty(), TestStatistics.SNAPSHOT);
      LogicalPlan plan = optimized.plan();
      assertEquals(Planner.plan(statement).encodeJoin(), plan.encodeJoin());
      assertTrue(plan.estimates().isEmpty(), "q" + query + " carries no estimate");
      assertTrue(optimized.trace().render().startsWith("statistics missing\n"));
    }
  }

  private static String render(OptimizedPlan optimized) {
    return optimized.plan().explain() + optimized.trace().render();
  }
}
