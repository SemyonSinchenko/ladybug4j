package io.github.semyonsinchenko.ladybug4j.codegen;

import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.call;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.filter;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.literal;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.projection;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.ref;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.region;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.source;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.string;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.RegionHarness;
import io.github.semyonsinchenko.ladybug4j.processor.StageBindings;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

/**
 * A statement's code generation state: fallback reasons and their report, empty regions, bounded
 * lock waits, and compile failures recorded in the report and the execution profile.
 */
class StatementStagesTest {

  private static final ExpressionStageRegion INT64_FILTER =
      region(
          filter(
              1,
              call(
                  "GREATER_THAN", ref(LogicalTypeId.INT64, 0, 0), literal(LogicalTypeId.INT64, 0L)),
              0));

  private static RegionHarness.Spec spec(ExpressionStageRegion region) {
    return new RegionHarness.Spec(
        region, GeneratedRegionStateTest.CHUNKS, GeneratedRegionStateTest.batches(5, 6), List.of());
  }

  private static StatementStages prepare(CodegenOptions options, ExpressionStageRegion region) {
    return new CodegenBackend(options).prepare(RegionHarness.plan(spec(region)));
  }

  @Test
  void anUnsupportedNodeIsNamedInTheReportAndNothingIsBound() {
    ExpressionStageRegion region =
        region(
            filter(
                1,
                call(
                    "EQUALS",
                    new ExpressionDescription.Case(
                        List.of(
                            call(
                                "GREATER_THAN",
                                ref(LogicalTypeId.INT64, 0, 0),
                                literal(LogicalTypeId.INT64, 0L))),
                        List.of(string("a")),
                        string("b"),
                        LogicalType.STRING,
                        source("p")),
                    string("a")),
                0));
    // Spec scenario "String result falls back": prepared in eager mode.
    StatementStages stages =
        prepare(CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER), region);
    String report = stages.explain();
    assertTrue(
        report.contains("status UNSUPPORTED_NODE: n5 CASE (p): CASE result is not fixed-width"),
        report);
    assertEquals("UNSUPPORTED_NODE", stages.regionStatus().get(1));
    StageBindings bindings = stages.bindingsForExecution();
    assertTrue(bindings.isEmpty());
    assertEquals("UNSUPPORTED_NODE", bindings.reports().get(1).status());
  }

  /**
   * Spec scenario “Operation outside the pinned set”. The binder accepts only operations inside the
   * pinned coverage, so no query reaches this path; the region is built directly. An INTERNAL_ID
   * literal, the typed null of a cast, has a scalar layout but no generated-stage constant slot, so
   * its node is unsupported.
   */
  @Test
  void aRegionOutsideThePinnedCoverageRunsScalarInEagerMode() {
    ExpressionStageRegion region =
        region(
            filter(
                1,
                call(
                    "AND",
                    call(
                        "GREATER_THAN",
                        ref(LogicalTypeId.INT64, 0, 0),
                        literal(LogicalTypeId.INT64, 0L)),
                    call("IS_NULL", literal(LogicalTypeId.INTERNAL_ID, null))),
                0));
    StatementStages stages =
        prepare(CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER), region);
    String report = stages.explain();
    assertEquals("UNSUPPORTED_NODE", stages.regionStatus().get(1), report);
    assertTrue(
        report.contains(
            "status UNSUPPORTED_NODE: n3 UNSUPPORTED (null): placeholder"
                + " expression family or literal type"),
        report);
    StageBindings bindings = stages.bindingsForExecution();
    assertTrue(bindings.isEmpty());
    RegionHarness.Run eager = RegionHarness.run(spec(region), bindings, 1);
    assertEquals("UNSUPPORTED_NODE", eager.profile().codegenStatus(1));
    assertEquals(0, eager.profile().get(QueryProfile.Metric.GENERATED_BATCHES, 1));
    StageBindings interpreted =
        prepare(CodegenOptions.defaults().withMode(CodegenOptions.Mode.INTERPRETED), region)
            .bindingsForExecution();
    RegionHarness.Run scalar = RegionHarness.run(spec(region), interpreted, 1);
    assertFalse(scalar.snapshots().isEmpty());
    assertEquals(scalar.snapshots(), eager.snapshots());
  }

  @Test
  void aRegionEvaluatingNoExpressionStaysOnItsOperators() {
    ExpressionStageRegion region = region(projection(1));
    StatementStages stages = prepare(CodegenOptions.defaults(), region);
    assertEquals("EMPTY", stages.regionStatus().get(1));
    assertTrue(stages.bindingsForExecution().isEmpty());
    assertTrue(stages.explain().contains("status EMPTY: no expression is evaluated"));
  }

  @Test
  void aCompileFailureIsRecordedInTheReportAndTheProfile() {
    StatementStages stages =
        prepare(
            CodegenOptions.defaults()
                .withMode(CodegenOptions.Mode.EAGER)
                .withFault(CodegenOptions.Fault.COMPILE_FAILURE),
            INT64_FILTER);
    String report = stages.explain();
    assertTrue(report.contains("status COMPILE_FAILED: injected compile failure"), report);
    assertTrue(report.contains(" cache FAILED "), report);
    assertTrue(report.matches("(?s).*time compile \\d+\\.\\d{3} ms\n.*"), report);
    StageBindings bindings = stages.bindingsForExecution();
    assertTrue(bindings.isEmpty());
    assertTrue(bindings.reports().get(1).compileNanos() > 0);
    RegionHarness.Run run = RegionHarness.run(spec(INT64_FILTER), bindings, 1);
    QueryProfile profile = run.profile();
    assertEquals("COMPILE_FAILED", profile.codegenStatus(1));
    assertTrue(profile.codegenCompileNanos(1) > 0);
    assertEquals(0, profile.get(QueryProfile.Metric.GENERATED_BATCHES, 1));
    assertEquals(
        RegionHarness.run(spec(INT64_FILTER), StageBindings.NONE, 1).snapshots(), run.snapshots());
    assertTrue(
        profile.render(RegionHarness.plan(spec(INT64_FILTER))).contains("codegen=COMPILE_FAILED"));
  }

  @Test
  void adaptivePrepareRendersAndCompilesNothing() {
    CodegenOptions options = CodegenOptions.defaults().withMode(CodegenOptions.Mode.ADAPTIVE);
    CodegenBackend backend = new CodegenBackend(options);
    StatementStages stages = backend.prepare(RegionHarness.plan(spec(INT64_FILTER)));
    assertEquals(0, backend.cache().size(), "a cold prepare inserts no cache entry");
    assertEquals("NOT_COMPILED", stages.regionStatus().get(1));
    String report = stages.explain();
    assertTrue(
        report.contains("adaptive batches=0 interpretedMs=0.000 budgetMs=200.000 state=IDLE"),
        report);
    assertTrue(report.contains("cache NOT_COMPILED"), report);
    assertTrue(backend.close(Duration.ofSeconds(10)));
  }

  @Test
  void adaptivePreparePublishesAnAlreadyCachedStage() {
    CodegenOptions options = CodegenOptions.defaults().withMode(CodegenOptions.Mode.ADAPTIVE);
    CodegenBackend backend = new CodegenBackend(options);
    RegionCompilation region = RegionCompilation.analyze(null, INT64_FILTER);
    StageCacheKey key = StageCacheKey.of(region.ir, options);
    region.key = key;
    StageCompiler.Outcome outcome = region.emitAndDefine(options);
    assertNotNull(outcome.factory());
    backend.cache().getOrCompile(key, () -> outcome, options.compileTimeout());
    StatementStages stages = backend.prepare(RegionHarness.plan(spec(INT64_FILTER)));
    assertEquals("GENERATED", stages.regionStatus().get(1));
    StageBindings bindings = stages.bindingsForExecution();
    assertTrue(bindings.stageAt(1) != null);
    assertEquals("GENERATED", bindings.reports().get(1).status());
    assertTrue(stages.explain().contains("state=GENERATED"), stages.explain());
    assertTrue(backend.close(Duration.ofSeconds(10)));
  }

  @Test
  @Timeout(60)
  void waitsForAStatementCompilingElsewhereAreBounded() throws Exception {
    CodegenOptions options =
        new CodegenOptions(
            CodegenOptions.Mode.TIERED,
            0,
            16,
            CodegenOptions.HUGE_METHOD_LIMIT,
            Duration.ofMillis(200),
            false,
            CodegenOptions.Fault.NONE,
            CodegenOptions.DEFAULT_ADAPTIVE_TIME_BUDGET,
            1,
            16,
            CodegenOptions.WarmUp.RUNS,
            false);
    StatementStages stages = prepare(options, INT64_FILTER);
    CountDownLatch held = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    ExecutorService holder = Executors.newSingleThreadExecutor();
    try {
      Future<?> holding =
          holder.submit(
              () -> {
                stages.compileLock().lock();
                try {
                  held.countDown();
                  release.await(30, TimeUnit.SECONDS);
                } catch (InterruptedException e) {
                  Thread.currentThread().interrupt();
                } finally {
                  stages.compileLock().unlock();
                }
              });
      assertTrue(held.await(10, TimeUnit.SECONDS));
      long start = System.nanoTime();
      StageBindings scalar = stages.bindingsForExecution();
      assertTrue(scalar.isEmpty(), "the execution runs scalar instead of waiting");
      assertEquals("NOT_COMPILED", scalar.reports().get(1).status());
      IllegalStateException unavailable =
          assertThrows(IllegalStateException.class, stages::explain);
      assertTrue(unavailable.getMessage().contains("held its lock for more than"));
      assertThrows(IllegalStateException.class, stages::regionStatus);
      assertTrue(System.nanoTime() - start < TimeUnit.SECONDS.toNanos(10));
      release.countDown();
      holding.get(10, TimeUnit.SECONDS);
      StageBindings compiled = stages.bindingsForExecution();
      assertEquals("GENERATED", compiled.reports().get(1).status());
      assertTrue(compiled.stageAt(1) != null);
    } finally {
      release.countDown();
      holder.shutdownNow();
      assertTrue(holder.awaitTermination(10, TimeUnit.SECONDS));
    }
  }
}
