package io.github.semyonsinchenko.ladybug4j.codegen;

import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.call;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.computed;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.filter;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.literal;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.projection;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.ref;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.region;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.RegionHarness;
import java.util.List;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;

/** The adaptive hand-off, its counters, and its steady-state allocation. */
class AdaptiveRegionStateTest {

  /** Adaptive options whose budget no test run reaches. */
  private static CodegenOptions adaptive() {
    return CodegenOptions.defaults()
        .withMode(CodegenOptions.Mode.ADAPTIVE)
        .withAdaptiveTimeBudget(java.time.Duration.ofDays(1));
  }

  private static StageCompiler.Outcome outcome(RegionCompilation compilation) {
    return new StageCompiler.Outcome(compilation.factory, null, null, 0, 0, 0);
  }

  private static AdaptiveRegion adaptiveRegion(
      ExpressionStageRegion region, CodegenOptions options) {
    RegionCompilation compilation = RegionCompilation.analyze(null, region);
    compilation.key = StageCacheKey.of(compilation.ir, options);
    return new AdaptiveRegion(compilation, options);
  }

  /**
   * The scalar filter drops the first morsel's only batch and pulls again; the tap hands the next
   * morsel's first batch to the adopt-mode generated state, so no morsel has both paths.
   */
  @Test
  void handOffAtAMorselBoundaryRunsTheNextMorselsFirstBatchGenerated() {
    ExpressionStageRegion region =
        region(
            filter(
                1,
                call(
                    "GREATER_THAN",
                    ref(LogicalTypeId.INT64, 0, 0),
                    literal(LogicalTypeId.INT64, 5L)),
                0));
    CodegenOptions options = adaptive();
    RegionCompilation compiled = TestStages.compile(region, options);
    RegionHarness.Spec spec =
        new RegionHarness.Spec(
            region,
            GeneratedRegionStateTest.CHUNKS,
            GeneratedRegionStateTest.batches(51, 1),
            List.of());
    try (RegionHarness.Bench bench = RegionHarness.bench(spec, 0)) {
      AdaptiveRegion adaptive = adaptiveRegion(region, options);
      AdaptiveRegionStage stage =
          new AdaptiveRegionStage(adaptive, RegionHarness.plan(spec), options, null);
      OperatorLocalState state =
          stage.createLocalState(
              bench.worker(),
              new OperatorLocalState() {
                private int pull;

                @Override
                public boolean getNextTuple() {
                  if (pull == 2) {
                    return false;
                  }
                  bench.claimMorsel();
                  long value = pull == 0 ? 0L : 10L;
                  ValueVector values = bench.worker().chunk(0).vector(0);
                  for (int row = 0; row < 2048; row++) {
                    values.setLong(row, value);
                  }
                  bench.reselect();
                  pull++;
                  if (pull == 2) {
                    adaptive.finished(outcome(compiled), 0, StageCache.Status.HIT);
                    // A stage-cache hit of a class this process already warmed.
                    adaptive.demand().markWarm();
                  }
                  return true;
                }

                @Override
                public void close() {}
              });
      try {
        int produced = 0;
        while (state.getNextTuple()) {
          produced++;
        }
        assertEquals(1, produced, "one batch survives");
        assertEquals(1, bench.worker().profile().get(QueryProfile.Metric.GENERATED_BATCHES, 1));
        assertEquals(1, bench.worker().profile().get(QueryProfile.Metric.INTERPRETED_BATCHES, 1));
        assertEquals(1, bench.worker().profile().get(QueryProfile.Metric.SWITCHED_WORKERS, 1));
      } finally {
        state.close();
      }
      assertEquals(2, bench.morselCount(), "each pull claimed one morsel");
    }
  }

  /** An input of {@code morsels} one-batch morsels whose rows all pass {@code x > 5}. */
  private static OperatorLocalState passingMorsels(
      RegionHarness.Bench bench, int morsels, java.util.function.IntConsumer beforeMorsel) {
    return new OperatorLocalState() {
      private int pull;

      @Override
      public boolean getNextTuple() {
        if (pull == morsels) {
          return false;
        }
        beforeMorsel.accept(pull);
        bench.claimMorsel();
        ValueVector values = bench.worker().chunk(0).vector(0);
        for (int row = 0; row < 2048; row++) {
          values.setLong(row, 10L);
        }
        bench.reselect();
        pull++;
        return true;
      }

      @Override
      public void close() {}
    };
  }

  /** An input of one morsel of {@code batches} batches whose rows all pass {@code x > 5}. */
  private static OperatorLocalState oneMorsel(
      RegionHarness.Bench bench, int batches, java.util.function.IntConsumer beforeBatch) {
    return new OperatorLocalState() {
      private int pull;

      @Override
      public boolean getNextTuple() {
        if (pull == batches) {
          return false;
        }
        beforeBatch.accept(pull);
        if (pull == 0) {
          bench.claimMorsel();
        }
        ValueVector values = bench.worker().chunk(0).vector(0);
        for (int row = 0; row < 2048; row++) {
          values.setLong(row, 10L);
        }
        bench.reselect();
        pull++;
        return true;
      }

      @Override
      public void close() {}
    };
  }

  private static ExpressionStageRegion passingFilter() {
    return region(
        filter(
            1,
            call("GREATER_THAN", ref(LogicalTypeId.INT64, 0, 0), literal(LogicalTypeId.INT64, 5L)),
            0));
  }

  /** A published class that is not warm yet is warmed on dry evaluations; no morsel runs it. */
  @Test
  void aColdStageIsWarmedOnDryEvaluationsAndRunsNoMorsel() {
    ExpressionStageRegion region = passingFilter();
    CodegenOptions options = adaptive();
    RegionCompilation compiled = TestStages.compile(region, options);
    RegionHarness.Spec spec =
        new RegionHarness.Spec(
            region,
            GeneratedRegionStateTest.CHUNKS,
            GeneratedRegionStateTest.batches(51, 1),
            List.of());
    try (RegionHarness.Bench bench = RegionHarness.bench(spec, 0)) {
      AdaptiveRegion adaptive = adaptiveRegion(region, options);
      adaptive.finished(outcome(compiled), 0, StageCache.Status.MISS);
      AdaptiveRegionStage stage =
          new AdaptiveRegionStage(adaptive, RegionHarness.plan(spec), options, null);
      OperatorLocalState state =
          stage.createLocalState(bench.worker(), passingMorsels(bench, 4, pull -> {}));
      try {
        int produced = 0;
        while (state.getNextTuple()) {
          produced++;
        }
        var profile = bench.worker().profile();
        assertEquals(4, produced);
        assertEquals(0, profile.get(QueryProfile.Metric.GENERATED_BATCHES, 1));
        assertEquals(4, profile.get(QueryProfile.Metric.INTERPRETED_BATCHES, 1));
        assertTrue(profile.get(QueryProfile.Metric.WARMUP_RUNS, 1) > 0, "warmed");
      } finally {
        state.close();
      }
    }
  }

  /** The warm-up runs of four one-batch morsels over a cold stage whose key spent one second. */
  private static long warmUpRunsOfFourMorsels(CodegenOptions options) {
    ExpressionStageRegion region = passingFilter();
    RegionCompilation compiled = TestStages.compile(region, options);
    RegionHarness.Spec spec =
        new RegionHarness.Spec(
            region,
            GeneratedRegionStateTest.CHUNKS,
            GeneratedRegionStateTest.batches(51, 1),
            List.of());
    try (RegionHarness.Bench bench = RegionHarness.bench(spec, 0)) {
      AdaptiveRegion adaptive = adaptiveRegion(region, options);
      adaptive.finished(outcome(compiled), 0, StageCache.Status.MISS);
      // Earlier executions' interpreted time: a warm-up share of 250 s. The harness measures with
      // the system clock, so the share is far more than the quanta need: under the share rule the
      // boundary stops because the class is warm, however slow a loaded machine runs them.
      adaptive.demand().addNanos(1_000_000_000_000L);
      AdaptiveRegionStage stage =
          new AdaptiveRegionStage(adaptive, RegionHarness.plan(spec), options, null);
      OperatorLocalState state =
          stage.createLocalState(bench.worker(), passingMorsels(bench, 4, pull -> {}));
      try {
        int produced = 0;
        while (state.getNextTuple()) {
          produced++;
        }
        assertEquals(4, produced);
        return bench.worker().profile().get(QueryProfile.Metric.WARMUP_RUNS, 1);
      } finally {
        state.close();
      }
    }
  }

  /**
   * One quantum per boundary under the runs rule; under the share rule, the default, a boundary
   * spends the share that earlier executions' interpreted time bought.
   */
  @Test
  void theShareRuleSpendsTheCarriedShareAtOneBoundary() {
    assertEquals(CodegenOptions.WarmUp.SHARE, CodegenOptions.defaults().warmUp());
    long runs = warmUpRunsOfFourMorsels(adaptive().withWarmUp(CodegenOptions.WarmUp.RUNS));
    assertTrue(runs > 0 && runs <= 4 * 64, "one quantum per boundary: " + runs);
    long share = warmUpRunsOfFourMorsels(adaptive());
    assertTrue(share > 4 * 64, "quanta until warm or the share is spent: " + share);
  }

  /**
   * A class published while a long morsel runs interpreted is warmed at the warm-up points inside
   * the morsel; the morsel itself stays interpreted.
   */
  @Test
  void aClassPublishedInsideALongMorselIsWarmedWithinIt() {
    ExpressionStageRegion region = passingFilter();
    CodegenOptions options = adaptive();
    RegionCompilation compiled = TestStages.compile(region, options);
    RegionHarness.Spec spec =
        new RegionHarness.Spec(
            region,
            GeneratedRegionStateTest.CHUNKS,
            GeneratedRegionStateTest.batches(51, 1),
            List.of());
    try (RegionHarness.Bench bench = RegionHarness.bench(spec, 0)) {
      AdaptiveRegion adaptive = adaptiveRegion(region, options);
      adaptive.demand().addNanos(1_000_000_000_000L);
      int batches = HandOffTap.WARM_POINT_BATCHES + 2;
      AdaptiveRegionStage stage =
          new AdaptiveRegionStage(adaptive, RegionHarness.plan(spec), options, null);
      OperatorLocalState state =
          stage.createLocalState(
              bench.worker(),
              oneMorsel(
                  bench,
                  batches,
                  pull -> {
                    if (pull == 1) {
                      adaptive.finished(outcome(compiled), 0, StageCache.Status.MISS);
                    }
                  }));
      try {
        int produced = 0;
        while (state.getNextTuple()) {
          produced++;
        }
        var profile = bench.worker().profile();
        assertEquals(batches, produced);
        assertEquals(0, profile.get(QueryProfile.Metric.GENERATED_BATCHES, 1));
        assertTrue(profile.get(QueryProfile.Metric.WARMUP_RUNS, 1) > 0, "warmed inside the morsel");
      } finally {
        state.close();
      }
    }
  }

  /** A warm stage that measures slower than the interpreter hands the next morsel back. */
  @Test
  void aSlowerGeneratedPathSwitchesBackAtTheNextMorsel() {
    ExpressionStageRegion region = passingFilter();
    CodegenOptions options = adaptive();
    RegionCompilation compiled = TestStages.compile(region, options);
    RegionHarness.Spec spec =
        new RegionHarness.Spec(
            region,
            GeneratedRegionStateTest.CHUNKS,
            GeneratedRegionStateTest.batches(51, 1),
            List.of());
    try (RegionHarness.Bench bench = RegionHarness.bench(spec, 0)) {
      AdaptiveRegion adaptive = adaptiveRegion(region, options);
      adaptive.finished(outcome(compiled), 0, StageCache.Status.HIT);
      adaptive.demand().markWarm();
      AdaptiveRegionStage stage =
          new AdaptiveRegionStage(adaptive, RegionHarness.plan(spec), options, null);
      OperatorLocalState state =
          stage.createLocalState(
              bench.worker(),
              passingMorsels(
                  bench,
                  2,
                  pull -> {
                    if (pull == 1) {
                      // Measurements of other workers: generated is far slower per row.
                      adaptive.choice().add(AdaptiveRegion.GENERATED, 1_000_000_000L, 1);
                      adaptive.choice().add(AdaptiveRegion.INTERPRETED, 1, 1_000_000);
                    }
                  }));
      try {
        int produced = 0;
        while (state.getNextTuple()) {
          produced++;
        }
        var profile = bench.worker().profile();
        assertEquals(2, produced);
        assertEquals(1, profile.get(QueryProfile.Metric.GENERATED_BATCHES, 1));
        assertEquals(1, profile.get(QueryProfile.Metric.INTERPRETED_BATCHES, 1));
        // Other workers' measurements moved the shared preference; this worker followed it.
        assertTrue(adaptive.choice().preferred(AdaptiveRegion.INTERPRETED));
      } finally {
        state.close();
      }
    }
  }

  /**
   * A batch handed to the other path keeps the multiplicity its source published with it: each
   * path's projection resets the multiplicity to its own last input's before it pulls, and the
   * replayed batch was pulled by the other path. An accumulated-table scan publishes a walk count
   * per batch, so a stale multiplicity changed counts over walk results.
   */
  @Test
  void aHandedOffBatchKeepsItsSourcesMultiplicityInBothDirections() {
    ExpressionStageRegion region =
        region(
            filter(
                1,
                call(
                    "GREATER_THAN",
                    ref(LogicalTypeId.INT64, 0, 0),
                    literal(LogicalTypeId.INT64, 5L)),
                0),
            projection(
                2,
                computed(
                    call(
                        "GREATER_THAN",
                        ref(LogicalTypeId.DATE, 0, 2),
                        literal(LogicalTypeId.DATE, 100)),
                    0,
                    6,
                    false)));
    CodegenOptions options = adaptive();
    RegionCompilation compiled = TestStages.compile(region, options);
    RegionHarness.Spec spec =
        new RegionHarness.Spec(
            region,
            GeneratedRegionStateTest.CHUNKS,
            GeneratedRegionStateTest.batches(51, 1),
            List.of());
    long[] multiplicities = {3, 5, 7};
    try (RegionHarness.Bench bench = RegionHarness.bench(spec, 0)) {
      AdaptiveRegion adaptive = adaptiveRegion(region, options);
      adaptive.finished(outcome(compiled), 0, StageCache.Status.HIT);
      adaptive.demand().markWarm();
      AdaptiveRegionStage stage =
          new AdaptiveRegionStage(adaptive, RegionHarness.plan(spec), options, null);
      OperatorLocalState state =
          stage.createLocalState(
              bench.worker(),
              passingMorsels(
                  bench,
                  3,
                  pull -> {
                    // Measurements of other workers move the preferred path before each morsel.
                    if (pull == 1) {
                      adaptive.choice().add(AdaptiveRegion.GENERATED, 1_000_000_000_000L, 1);
                    } else if (pull == 2) {
                      adaptive.choice().add(AdaptiveRegion.INTERPRETED, 1_000_000_000_000_000L, 1);
                    }
                    bench.worker().resultSet().setMultiplicity(multiplicities[pull]);
                  }));
      try {
        int produced = 0;
        while (state.getNextTuple()) {
          assertEquals(
              multiplicities[produced],
              bench.worker().resultSet().multiplicity(),
              "batch " + produced + " keeps its source's multiplicity");
          produced++;
        }
        var profile = bench.worker().profile();
        assertEquals(3, produced);
        assertEquals(2, profile.get(QueryProfile.Metric.GENERATED_BATCHES, 1));
        assertEquals(1, profile.get(QueryProfile.Metric.INTERPRETED_BATCHES, 1));
        assertEquals(1, profile.get(QueryProfile.Metric.SWITCHED_WORKERS, 1));
      } finally {
        state.close();
      }
    }
  }

  /**
   * The sink's update of a batch the region timed for its path choice counts for that batch's path,
   * since with fused aggregate arguments the two paths split their work between the region and the
   * sink differently.
   */
  @Test
  void theSinksUpdateOfATimedBatchCountsForItsPath() {
    ExpressionStageRegion region = passingFilter();
    CodegenOptions options = adaptive();
    RegionHarness.Spec spec =
        new RegionHarness.Spec(
            region,
            GeneratedRegionStateTest.CHUNKS,
            GeneratedRegionStateTest.batches(51, 1),
            List.of());
    try (RegionHarness.Bench bench = RegionHarness.bench(spec, 0)) {
      AdaptiveRegion adaptive = adaptiveRegion(region, options);
      AdaptiveRegionStage stage =
          new AdaptiveRegionStage(adaptive, RegionHarness.plan(spec), options, null);
      AdaptiveRegionState state =
          (AdaptiveRegionState)
              stage.createLocalState(bench.worker(), passingMorsels(bench, 3, pull -> {}));
      try {
        assertTrue(state.getNextTuple());
        assertEquals(-1, state.sinkStart(), "the warm-in batch is not timed for the choice");
        assertTrue(state.getNextTuple());
        long start = state.sinkStart();
        assertTrue(start >= 0, "the second batch is timed for the choice");
        // A sink update of one second on this batch of 2 048 rows.
        state.sinkEnd(start - 1_000_000_000L);
        while (state.getNextTuple()) {
          assertEquals(-1, state.sinkStart());
        }
        assertTrue(
            adaptive.choice().average(AdaptiveRegion.INTERPRETED) > 100_000,
            "the interpreted average includes the sink's update");
        assertTrue(
            adaptive.demand().nanos() < 1_000_000_000L,
            "the compile demand does not include the sink's update");
      } finally {
        state.close();
      }
    }
  }

  /** A filter's and a projection's pull after the hand-off returns false without publishing. */
  @Test
  void aPullAfterTheHandOffPublishesAndFinalizesNothing() {
    ExpressionStageRegion filterRegion =
        region(
            filter(
                1,
                call(
                    "GREATER_THAN",
                    ref(LogicalTypeId.INT64, 0, 0),
                    literal(LogicalTypeId.INT64, 5L)),
                0));
    ExpressionStageRegion projectionRegion =
        region(
            projection(
                1,
                computed(
                    call(
                        "GREATER_THAN",
                        ref(LogicalTypeId.DATE, 0, 2),
                        literal(LogicalTypeId.DATE, 100)),
                    0,
                    6,
                    false)));
    for (ExpressionStageRegion region : List.of(filterRegion, projectionRegion)) {
      RegionHarness.Spec spec =
          new RegionHarness.Spec(
              region,
              GeneratedRegionStateTest.CHUNKS,
              GeneratedRegionStateTest.batches(71, 1),
              List.of());
      try (RegionHarness.Bench bench = RegionHarness.bench(spec, 0)) {
        OperatorLocalState scalar =
            bench.scalarState(
                new OperatorLocalState() {
                  @Override
                  public boolean getNextTuple() {
                    return false;
                  }

                  @Override
                  public void close() {}
                });
        try {
          assertTrue(!scalar.getNextTuple(), "a false input ends the operator");
          for (int operator : region.operatorIds()) {
            assertEquals(
                0,
                bench.worker().profile().get(QueryProfile.Metric.BATCHES, operator),
                "no batch was published");
          }
        } finally {
          scalar.close();
        }
      }
    }
  }

  /**
   * The tap and the scalar chain add no shared write or native allocation per steady-state batch.
   */
  @Tag("allocation")
  @Test
  void theInterpretedAndGeneratedPathsStayWithinTheShellBudget() {
    ExpressionStageRegion region =
        region(
            projection(
                1,
                computed(
                    call(
                        "GREATER_THAN",
                        ref(LogicalTypeId.DATE, 0, 2),
                        literal(LogicalTypeId.DATE, 100)),
                    0,
                    6,
                    false)));
    CodegenOptions options = adaptive();
    RegionCompilation compiled = TestStages.compile(region, options);
    RegionHarness.Spec spec =
        new RegionHarness.Spec(
            region,
            GeneratedRegionStateTest.CHUNKS,
            GeneratedRegionStateTest.batches(61, 1),
            List.of(new DataPos(0, 6)));
    try (RegionHarness.Bench bench = RegionHarness.bench(spec, 0)) {
      AdaptiveRegion adaptive = adaptiveRegion(region, options);
      AdaptiveRegionStage stage =
          new AdaptiveRegionStage(adaptive, RegionHarness.plan(spec), options, null);
      OperatorLocalState state = stage.createLocalState(bench.worker(), bench.input());
      try {
        bench.reselect();
        state.getNextTuple();
        bench.reselect();
        state.getNextTuple();
        long owners = bench.ownersAllocated();
        long interpreted =
            AllocationBudget.bytesPerIteration(
                2_000,
                10_000,
                () -> {
                  bench.reselect();
                  if (!state.getNextTuple()) {
                    throw new AssertionError("the batch survives");
                  }
                });
        assertTrue(
            interpreted <= OperatorLocalState.BATCH_SHELL_BUDGET_BYTES,
            interpreted + " bytes per interpreted batch");
        adaptive.finished(outcome(compiled), 0, StageCache.Status.HIT);
        adaptive.demand().markWarm();
        bench.claimMorsel();
        bench.reselect();
        state.getNextTuple();
        bench.reselect();
        state.getNextTuple();
        long generated =
            AllocationBudget.bytesPerIteration(
                2_000,
                10_000,
                () -> {
                  bench.claimMorsel();
                  bench.reselect();
                  if (!state.getNextTuple()) {
                    throw new AssertionError("the batch survives");
                  }
                });
        assertTrue(
            generated <= OperatorLocalState.BATCH_SHELL_BUDGET_BYTES,
            generated + " bytes per generated batch");
        assertEquals(owners, bench.ownersAllocated(), "no native allocation after the first batch");
      } finally {
        state.close();
      }
    }
  }
}
