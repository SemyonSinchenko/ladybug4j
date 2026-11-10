package io.github.semyonsinchenko.ladybug4j.codegen;

import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.call;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.computed;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.filter;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.literal;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.projection;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.ref;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.region;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.RegionHarness;
import io.github.semyonsinchenko.ladybug4j.processor.StageBindings;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Fused INT64 arithmetic: full-width results, fused filters, and failures equal to scalar. */
class ArithmeticStageTest {

  /** Chunk 0: INT64 x, INT64 y, and the INT64 output slot 2. */
  private static final List<RegionHarness.ChunkSpec> CHUNKS =
      List.of(
          new RegionHarness.ChunkSpec(
              false,
              List.of(LogicalTypeId.INT64, LogicalTypeId.INT64, LogicalTypeId.INT64),
              List.of(2),
              false));

  private static RegionHarness.Batch batch(SelectionForm form, Long[] x, Long[] y) {
    int[] positions = new int[x.length];
    for (int i = 0; i < positions.length; i++) {
      positions[i] = i;
    }
    return new RegionHarness.Batch(
        List.of(
            new RegionHarness.ChunkBatch(
                x.length, 0, form, positions, 0, new Object[][] {x, y, new Object[x.length]})));
  }

  private static void assertSameAsScalar(
      ExpressionStageRegion region, List<RegionHarness.Batch> batches, boolean failing) {
    boolean projects = region.steps().getFirst() instanceof ExpressionStageRegion.ProjectionStep;
    // A filter-only region writes no output slot; its snapshots record x at the selected rows.
    DataPos watched = projects ? new DataPos(0, 2) : new DataPos(0, 0);
    RegionHarness.Spec spec = new RegionHarness.Spec(region, CHUNKS, batches, List.of(watched));
    RegionCompilation compiled = TestStages.compile(region);
    RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, 1);
    RegionHarness.Run generated = RegionHarness.run(spec, TestStages.bind(compiled), 1);
    if (failing) {
      assertNotNull(scalar.failure());
      assertNotNull(generated.failure());
      assertEquals(scalar.failure().getMessage(), generated.failure().getMessage());
    } else {
      assertNull(scalar.failure(), () -> "scalar: " + scalar.failure());
      assertNull(generated.failure(), () -> "generated: " + generated.failure());
      assertEquals(scalar.snapshots(), generated.snapshots());
      assertTrue(generated.profile().get(QueryProfile.Metric.GENERATED_BATCHES, 1) > 0);
    }
  }

  @Test
  void projectedInt64ArithmeticKeepsAll64Bits() {
    Long[] x = {
      Long.MAX_VALUE - 4294967296L, Long.MIN_VALUE, -1L, 0L, 123456789012L, null, Long.MAX_VALUE / 3
    };
    Long[] y = new Long[x.length];
    ExpressionStageRegion region =
        region(
            projection(
                1,
                computed(
                    call(
                        "+",
                        ref(LogicalTypeId.INT64, 0, 0),
                        literal(LogicalTypeId.INT64, 4294967296L)),
                    0,
                    2,
                    false)));
    for (SelectionForm form : SelectionForm.values()) {
      assertSameAsScalar(region, List.of(batch(form, x, y)), false);
    }
  }

  @Test
  void arithmeticInsideAFilterSelectsAsScalarAndFailsAtTheSameRow() {
    ExpressionStageRegion region =
        region(
            Set.of(),
            filter(
                1,
                call(
                    "GREATER_THAN",
                    call("*", ref(LogicalTypeId.INT64, 0, 0), literal(LogicalTypeId.INT64, 3L)),
                    ref(LogicalTypeId.INT64, 0, 1)),
                0));
    Long[] x = {1L, 5L, -4L, null, 7L, 3074457345618258602L};
    Long[] y = {2L, 20L, -13L, 0L, null, 0L};
    for (SelectionForm form : SelectionForm.values()) {
      assertSameAsScalar(region, List.of(batch(form, x, y)), false);
    }
    // 3074457345618258603 * 3 overflows at row 4, after a valid row 3.
    Long[] overflowing = {1L, 2L, 3L, 4L, 3074457345618258603L, Long.MIN_VALUE};
    Long[] zeros = {0L, 0L, 0L, 0L, 0L, 0L};
    for (SelectionForm form : SelectionForm.values()) {
      assertSameAsScalar(region, List.of(batch(form, overflowing, zeros)), true);
    }
  }

  @Test
  void bothOutputsAgreeOnDivisionFailures() {
    ExpressionStageRegion region =
        region(
            projection(
                1,
                computed(
                    call("/", ref(LogicalTypeId.INT64, 0, 0), ref(LogicalTypeId.INT64, 0, 1)),
                    0,
                    2,
                    false)));
    Long[] x = {10L, Long.MIN_VALUE, 7L, null};
    Long[] zeroAt2 = {2L, 1L, 0L, 0L};
    Long[] overflowAt1 = {2L, -1L, 0L, 0L};
    assertSameAsScalar(region, List.of(batch(SelectionForm.ALL, x, zeroAt2)), true);
    assertSameAsScalar(region, List.of(batch(SelectionForm.ALL, x, overflowAt1)), true);
    Long[] safe = {2L, 1L, 7L, 0L};
    assertSameAsScalar(region, List.of(batch(SelectionForm.ALL, x, safe)), false);
  }

  /** The overflow scenario's six operations: the failing batch reaches no consumer. */
  @Test
  void eachOverflowFailsAndPublishesNothingOfItsBatch() {
    ExpressionDescription x = ref(LogicalTypeId.INT64, 0, 0);
    ExpressionDescription y = ref(LogicalTypeId.INT64, 0, 1);
    Object[][] cases = {
      {call("+", x, y), Long.MAX_VALUE, 1L, "Value 9223372036854775807 + 1 is"},
      {call("-", x, y), Long.MIN_VALUE, 1L, "Value -9223372036854775808 - 1 is"},
      {call("*", x, y), 4611686018427387904L, 2L, "Value 4611686018427387904 * 2 is"},
      {call("/", x, y), Long.MIN_VALUE, -1L, "Value -9223372036854775808 / -1 is"},
      {call("%", x, y), Long.MIN_VALUE, -1L, "Value -9223372036854775808 % -1 is"},
      {call("NEGATE", x), Long.MIN_VALUE, 0L, "Value -9223372036854775808 cannot be negated"}
    };
    for (Object[] c : cases) {
      ExpressionStageRegion region =
          region(projection(1, computed((ExpressionDescription) c[0], 0, 2, false)));
      RegionHarness.Spec spec =
          new RegionHarness.Spec(
              region,
              CHUNKS,
              List.of(
                  batch(SelectionForm.ALL, new Long[] {3L}, new Long[] {1L}),
                  batch(
                      SelectionForm.ALL,
                      new Long[] {5L, (Long) c[1]},
                      new Long[] {1L, (Long) c[2]})),
              List.of(new DataPos(0, 2)));
      RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, 1);
      RegionHarness.Run generated =
          RegionHarness.run(spec, TestStages.bind(TestStages.compile(region)), 1);
      for (RegionHarness.Run run : List.of(scalar, generated)) {
        assertNotNull(run.failure(), (String) c[3]);
        assertTrue(run.failure().getMessage().contains((String) c[3]), run.failure().getMessage());
        assertEquals(1, run.snapshots().size(), "only the first batch is published");
        assertEquals(0, run.outstandingBytes());
      }
      assertEquals(scalar.failure().getMessage(), generated.failure().getMessage());
      assertEquals(scalar.snapshots(), generated.snapshots());
    }
  }
}
