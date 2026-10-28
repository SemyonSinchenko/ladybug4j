package io.github.semyonsinchenko.ladybug4j.codegen;

import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.call;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.computed;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.filter;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.literal;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.projection;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.ref;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.region;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.string;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.testing.AllocationBudget;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.function.string.StringEncodingFact;
import io.github.semyonsinchenko.ladybug4j.function.string.StringKernelPolicy;
import io.github.semyonsinchenko.ladybug4j.function.string.TestStringPolicies;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.RegionHarness;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * Steady-state allocation of generated regions (design D14): per warmed batch, a generated filter,
 * a generated projection, and the string template allocate only the documented view shells and no
 * native memory. Measured on the calling thread with the JDK thread allocation counter.
 */
class GeneratedStageAllocationTest {

  /** Per-batch heap allowance of one region: its per-batch input and output view shells. */
  private static final long BUDGET = OperatorLocalState.BATCH_SHELL_BUDGET_BYTES;

  private static long perBatch(ExpressionStageRegion region, SelectionForm form) {
    return perBatch(region, form, null);
  }

  /**
   * Bytes per warmed batch of {@code region} over one 2048-row batch whose selection is reinstalled
   * before every pull, so a filter is measured on {@code form} rather than on the {@code INDEXED}
   * selection its first refinement leaves. With a {@code policy}, the string column is declared
   * ASCII and its constants compared under that policy.
   */
  private static long perBatch(
      ExpressionStageRegion region, SelectionForm form, StringKernelPolicy policy) {
    RegionCompilation compiled = TestStages.compile(region, SpeciesPolicy.current());
    GeneratedRegionStage stage = compiled.stage;
    if (policy != null) {
      StringEncodingFact[] facts = new StringEncodingFact[compiled.ir.columns().size()];
      java.util.Arrays.fill(facts, StringEncodingFact.ASCII);
      stage =
          new GeneratedRegionStage(
              compiled.ir,
              compiled.partition,
              compiled.stage.stage,
              CodegenOptions.DEFAULT_DENSE_THRESHOLD,
              policy,
              StringKernelPolicy.currentMachineFacts(),
              facts);
    }
    Random random = new Random(5);
    RegionHarness.Batch batch =
        TestStages.batch(random, GeneratedRegionStateTest.CHUNKS, 2048, 0, form, 60, 10);
    for (Object[] values : batch.chunks().getFirst().values()) {
      for (int row = 0; row < values.length; row++) {
        if (values[row] instanceof String text) {
          // An ASCII-declared column holds ASCII only.
          String stored = policy == null ? text : (text.matches("\\p{ASCII}*") ? text : "x");
          values[row] = stored.getBytes(StandardCharsets.UTF_8);
        }
      }
    }
    RegionHarness.Spec spec =
        new RegionHarness.Spec(region, GeneratedRegionStateTest.CHUNKS, List.of(batch), List.of());
    try (RegionHarness.Bench bench = RegionHarness.bench(spec, 0);
        GeneratedRegionState state =
            new GeneratedRegionState(stage, bench.worker(), bench.input(), true)) {
      // The first two batches fill the chunk's two reusable selection buffers, which the chunk
      // allocates lazily; the stage itself allocates all of its native memory at creation.
      bench.reselect();
      state.getNextTuple();
      bench.reselect();
      state.getNextTuple();
      long owners = bench.ownersAllocated();
      long bytes =
          AllocationBudget.bytesPerIteration(
              20_000,
              2_000,
              () -> {
                bench.reselect();
                if (!state.getNextTuple()) {
                  throw new AssertionError("the batch survives");
                }
              });
      assertEquals(owners, bench.ownersAllocated(), "no native allocation after the first batch");
      if (policy != null) {
        assertTrue(
            bench
                    .worker()
                    .profile()
                    .get(
                        io.github.semyonsinchenko.ladybug4j.processor.QueryProfile.Metric
                            .STRING_VECTOR_ROWS,
                        1)
                > 0,
            "the measured batches took the vector string path");
      }
      return bytes;
    }
  }

  @ParameterizedTest
  @EnumSource(SelectionForm.class)
  void aGeneratedFilterStaysWithinTheShellBudget(SelectionForm form) {
    long bytes =
        perBatch(
            region(
                filter(
                    1,
                    call(
                        "AND",
                        call(
                            "GREATER_THAN",
                            ref(LogicalTypeId.INT64, 0, 0),
                            literal(LogicalTypeId.INT64, -10_000L)),
                        call("IS_NOT_NULL", ref(LogicalTypeId.DATE, 0, 2))),
                    0)),
            form);
    assertTrue(bytes <= BUDGET, form + " filter: " + bytes + " bytes per batch");
  }

  @Test
  void aGeneratedProjectionStaysWithinTheShellBudget() {
    long bytes =
        perBatch(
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
                        false))),
            SelectionForm.ALL);
    assertTrue(bytes <= BUDGET, "projection: " + bytes + " bytes per batch");
  }

  @Test
  void theStringTemplateStaysWithinTheShellBudget() {
    long bytes =
        perBatch(
            region(
                projection(
                    1,
                    computed(
                        call("EQUALS", ref(LogicalTypeId.STRING, 0, 1), string("Jamaica")),
                        0,
                        6,
                        false),
                    computed(
                        call("CONTAINS", ref(LogicalTypeId.STRING, 0, 1), string("a")),
                        0,
                        7,
                        false))),
            SelectionForm.BITMASK);
    assertTrue(bytes <= BUDGET, "string template: " + bytes + " bytes per batch");
  }

  /** The stage-08 ASCII vector byte path, chosen by a vector-enabling policy, allocates nothing. */
  @Test
  void theAsciiVectorStringPathStaysWithinTheShellBudget() {
    StringKernelPolicy vector =
        TestStringPolicies.vectorFor(
            StringKernelPolicy.currentMachineFacts(), StringKernelPolicy.Operation.EQUALS);
    long bytes =
        perBatch(
            region(
                filter(
                    1, call("NOT_EQUALS", ref(LogicalTypeId.STRING, 0, 1), string("Jamaica")), 0)),
            SelectionForm.ALL,
            vector);
    assertTrue(bytes <= BUDGET, "ASCII vector string path: " + bytes + " bytes per batch");
  }
}
