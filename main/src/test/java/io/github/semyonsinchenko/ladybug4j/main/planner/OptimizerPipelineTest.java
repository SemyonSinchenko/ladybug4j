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
import java.util.function.UnaryOperator;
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

  /** A Ladybug4j test step named {@code name} that maps the root through {@code rewrite}. */
  private static OptimizerPass step(String name, UnaryOperator<LogicalOperator> rewrite) {
    return new OptimizerPass() {
      @Override
      public String nativeName() {
        return name;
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
        return rewrite.apply(root);
      }
    };
  }

  /** Reconstruct, then drop every flatten again: flatten-requiring inputs lose flatness. */
  private static LogicalOperator unflattened(LogicalOperator root) {
    return Factorization.strip(Factorization.reconstruct(root));
  }

  private static PlannerInvariantException failure(PassSequence sequence) {
    BoundStatement statement = PlanEquivalenceTest.bound(1);
    PlannerStatistics statistics =
        TestStatistics.of(BenchmarkOptimizationTest.graph(statement, 1, 1));
    // assertThrows: no plan, partial or complete, is returned.
    return assertThrows(
        PlannerInvariantException.class,
        () ->
            Optimizer.optimize(
                statement, Optional.of(statistics), TestStatistics.SNAPSHOT, sequence));
  }

  private static void assertNames(
      PlannerInvariantException failure, String pass, PlanValidator.Checkpoint checkpoint) {
    assertTrue(
        failure.getMessage().startsWith("optimizer pass " + pass + ": "), failure.getMessage());
    assertTrue(failure.getMessage().contains(checkpoint + " checkpoint"), failure.getMessage());
    assertTrue(
        failure.getCause() instanceof PlannerInvariantException cause
            && cause.getMessage().startsWith(checkpoint + " checkpoint"),
        "the validator failure is the cause");
  }

  @Test
  void theFactorizedCheckpointBelongsToItsPositionNotToThePass() {
    // The replacement carries no checkpoint of its own; the sequence validates after its slot.
    PassSequence replaced =
        PassSequence.nativeOrder()
            .replace(
                "FactorizationRewriter", step("BrokenFactorization", root -> unflattened(root)));
    assertNames(failure(replaced), "BrokenFactorization", PlanValidator.Checkpoint.FACTORIZED);

    PassSequence after =
        PassSequence.nativeOrder()
            .insertAfter("FactorizationRewriter", step("Unflatten", root -> unflattened(root)));
    assertNames(failure(after), "Unflatten", PlanValidator.Checkpoint.FACTORIZED);
  }

  @Test
  void theFlattenFreeCheckpointCatchesAPassBeforeFactorization() {
    PassSequence before =
        PassSequence.nativeOrder()
            .insertBefore("ExistenceRewriter", step("EarlyFlatten", Factorization::reconstruct));
    assertNames(failure(before), "EarlyFlatten", PlanValidator.Checkpoint.FLATTEN_FREE);
  }

  @Test
  void aFailureNamesTheLastPassThatChangedThePlan() {
    // The breaking pass runs before the factorization rewriter, which keeps the broken flatness;
    // unchanged passes in between do not take the blame.
    PassSequence sequence =
        PassSequence.nativeOrder()
            .insertAfter("FactorizationRewriter", step("Unflatten", root -> unflattened(root)))
            .insertAfter("Unflatten", step("Unchanged", root -> root));
    assertNames(failure(sequence), "Unflatten", PlanValidator.Checkpoint.FACTORIZED);
  }

  @Test
  void aPassFailureKeepsItsCause() {
    PlannerInvariantException thrown = new PlannerInvariantException("malformed rewrite");
    PassSequence sequence =
        PassSequence.nativeOrder()
            .insertBefore(
                "HashJoinSIPOptimizer",
                step(
                    "Throwing",
                    root -> {
                      throw thrown;
                    }));
    PlannerInvariantException failure = failure(sequence);
    assertEquals("optimizer pass Throwing: malformed rewrite", failure.getMessage());
    assertSame(thrown, failure.getCause());
  }

  @Test
  void optimizationLeavesItsInputsUnchanged() {
    for (int query = 1; query <= 30; query++) {
      BoundStatement statement = PlanEquivalenceTest.bound(query);
      InMemoryGraph graph = BenchmarkOptimizationTest.graph(statement, query, 2);
      PlannerStatistics statistics = TestStatistics.of(graph);
      String statementBefore = statement.toString();
      String referenceBefore = Planner.plan(statement).explain();
      List<LogicalOperator> graphPlans = Planner.referenceGraphPlans(statement);
      List<String> graphPlansBefore = new ArrayList<>();
      for (LogicalOperator plan : graphPlans) {
        graphPlansBefore.add(plan.toString());
      }
      OptimizerPass fixedOrder =
          step("JoinOrder", root -> Planner.assemble(statement, graphPlans).root());
      Optimizer.optimize(statement, Optional.of(statistics), TestStatistics.SNAPSHOT);
      Optimizer.optimize(
          statement,
          Optional.of(statistics),
          TestStatistics.SNAPSHOT,
          PassSequence.nativeOrder().replace("JoinOrder", fixedOrder));
      assertEquals(statementBefore, statement.toString(), "q" + query + " statement");
      assertEquals(referenceBefore, Planner.plan(statement).explain(), "q" + query + " reference");
      assertEquals(TestStatistics.of(graph), statistics, "q" + query + " statistics");
      for (int i = 0; i < graphPlans.size(); i++) {
        assertEquals(graphPlansBefore.get(i), graphPlans.get(i).toString(), "q" + query + " input");
      }
    }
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
