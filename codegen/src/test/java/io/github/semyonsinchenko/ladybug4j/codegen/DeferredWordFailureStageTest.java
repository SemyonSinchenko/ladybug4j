package io.github.semyonsinchenko.ladybug4j.codegen;

import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.call;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.filter;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.literal;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.ref;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.region;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * The word form of a filter over checked arithmetic whose definitions never throw: the dense loop
 * computes every lane of a word, null lanes over garbage included, and checks the error sink once
 * per word; a word that recorded a failure is re-run in the per-row form, which skips null rows and
 * fails at the first real failure. Against the scalar operators: garbage overflows under nulls, a
 * real overflow after a garbage one in the same word and in a later word, at the first row and the
 * last row of the batch, and a constant zero divisor.
 */
class DeferredWordFailureStageTest {

  private static final long OVERFLOWS_TIMES_3 = 3074457345618258603L;

  /** Chunk 0: INT64 x and INT64 y. */
  private static final List<RegionHarness.ChunkSpec> CHUNKS =
      List.of(
          new RegionHarness.ChunkSpec(
              false, List.of(LogicalTypeId.INT64, LogicalTypeId.INT64), List.of(), false));

  private static ExpressionDescription x() {
    return ref(LogicalTypeId.INT64, 0, 0);
  }

  private static ExpressionDescription y() {
    return ref(LogicalTypeId.INT64, 0, 1);
  }

  private static ExpressionDescription int64(long value) {
    return literal(LogicalTypeId.INT64, value);
  }

  /** {@code (x * 3 + y % divisor) % 2 = 1}. */
  private static ExpressionStageRegion region(long divisor) {
    return TestRegions.region(
        filter(
            1,
            call(
                "EQUALS",
                call(
                    "%",
                    call("+", call("*", x(), int64(3)), call("%", y(), int64(divisor))), int64(2)),
                int64(1)),
            0));
  }

  @Test
  void checkedArithmeticFiltersUseTheWordForm() {
    assertTrue(wordForm(region(7)));
    assertTrue(wordForm(region(0)));
    // A division by a column may divide by zero in the general overload: per-row form.
    assertFalse(
        wordForm(
            TestRegions.region(filter(1, call("GREATER_THAN", call("/", x(), y()), int64(0)), 0))));
  }

  @Test
  void garbageOverflowsUnderNullsAreDiscarded() {
    int rows = 200;
    Object[] x = values(rows, 11);
    Object[] y = values(rows, 12);
    for (int row : new int[] {0, 5, 63, 64, 130, rows - 1}) {
      x[row] = new RegionHarness.NullOver(OVERFLOWS_TIMES_3);
    }
    assertSameAsScalar(region(7), x, y, false);
  }

  @Test
  void aRealOverflowAfterAGarbageOneFailsAtItsRow() {
    int rows = 150;
    for (int[] at : new int[][] {{3, 9}, {3, 70}, {65, 66}, {10, 0}, {0, rows - 1}}) {
      Object[] x = values(rows, at[0] + 31L * at[1]);
      Object[] y = values(rows, at[1]);
      x[at[0]] = new RegionHarness.NullOver(Long.MAX_VALUE);
      x[at[1]] = OVERFLOWS_TIMES_3 + at[1];
      assertSameAsScalar(region(7), x, y, true);
    }
  }

  @Test
  void aZeroDivisorFailsAtTheFirstValidRow() {
    Object[] x = values(100, 5);
    Object[] y = values(100, 6);
    y[0] = new RegionHarness.NullOver(5L);
    y[1] = null;
    assertSameAsScalar(region(0), x, y, true);
  }

  @Test
  void seededBatchesWithNullsEqualScalar() {
    Random random = new Random(98);
    for (int i = 0; i < 12; i++) {
      int rows = new int[] {1, 63, 64, 65, 300, 2011}[i % 6];
      Object[] x = new Object[rows];
      Object[] y = new Object[rows];
      for (int row = 0; row < rows; row++) {
        x[row] = random.nextInt(100) < 20 ? null : (long) random.nextInt(1_000_000) - 500_000;
        y[row] = random.nextInt(100) < 20 ? null : random.nextLong();
        if (x[row] == null && random.nextBoolean()) {
          x[row] = new RegionHarness.NullOver(random.nextLong());
        }
      }
      assertSameAsScalar(region(7), x, y, false);
    }
  }

  private static Object[] values(int rows, long seed) {
    Random random = new Random(seed);
    Object[] values = new Object[rows];
    for (int row = 0; row < rows; row++) {
      values[row] = (long) random.nextInt(1_000_000) - 500_000;
    }
    return values;
  }

  private static void assertSameAsScalar(
      ExpressionStageRegion region, Object[] x, Object[] y, boolean failing) {
    RegionCompilation compiled = TestStages.compile(region);
    assertTrue(compiled.generated(), String.valueOf(compiled.fallback()));
    for (SelectionForm form : SelectionForm.values()) {
      List<Integer> kept = new ArrayList<>();
      for (int row = 0; row < x.length; row++) {
        if (form == SelectionForm.ALL || row % 3 != 1) {
          kept.add(row);
        }
      }
      RegionHarness.Batch batch =
          new RegionHarness.Batch(
              List.of(
                  new RegionHarness.ChunkBatch(
                      x.length,
                      0,
                      form,
                      kept.stream().mapToInt(Integer::intValue).toArray(),
                      0,
                      new Object[][] {x, y})));
      RegionHarness.Spec spec =
          new RegionHarness.Spec(region, CHUNKS, List.of(batch), List.of(new DataPos(0, 0)));
      RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, 1);
      RegionHarness.Run generated = RegionHarness.run(spec, TestStages.bind(compiled), 1);
      if (failing) {
        // Every row is selected under ALL; another form may leave the failing row unselected.
        if (form == SelectionForm.ALL) {
          assertNotNull(scalar.failure(), form.toString());
        }
        assertEquals(
            scalar.failure() == null ? null : scalar.failure().getMessage(),
            generated.failure() == null ? null : generated.failure().getMessage(),
            form.toString());
      } else {
        assertNull(scalar.failure(), () -> "scalar: " + scalar.failure());
        assertNull(generated.failure(), () -> "generated: " + generated.failure());
        assertEquals(scalar.snapshots(), generated.snapshots(), form.toString());
        assertEquals(
            scalar.profile().get(QueryProfile.Metric.SELECTED_ROWS, 1),
            generated.profile().get(QueryProfile.Metric.SELECTED_ROWS, 1),
            form.toString());
        assertTrue(generated.profile().get(QueryProfile.Metric.GENERATED_BATCHES, 1) > 0);
      }
    }
  }

  /** Whether the region's stage counts a step's rows once per word: only the word form does. */
  private static boolean wordForm(ExpressionStageRegion region) {
    return ClassShapes.invoked(ClassShapes.bytes(region)).contains("Long.bitCount");
  }
}
