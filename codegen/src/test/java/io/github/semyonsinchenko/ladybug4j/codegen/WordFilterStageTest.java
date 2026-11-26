package io.github.semyonsinchenko.ladybug4j.codegen;

import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.call;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.filter;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.literal;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.ref;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.region;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import io.github.semyonsinchenko.ladybug4j.processor.RegionHarness;
import io.github.semyonsinchenko.ladybug4j.processor.StageBindings;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * The word form of a filter run (change 135.16 cut 1): a filter over error-free, null-propagating
 * fixed-width nodes computes every row of a dense word without a validity or result branch and
 * applies the inputs' validity words once. Against the scalar operators over seeded batches of
 * every selection form, with nulls over garbage values, buffer bases that are not word-aligned,
 * partial tail words, a null constant and a second filter in the same run (which keeps the per-row
 * form).
 */
class WordFilterStageTest {

  private static final List<RegionHarness.ChunkSpec> CHUNKS =
      List.of(
          new RegionHarness.ChunkSpec(
              false,
              List.of(LogicalTypeId.DOUBLE, LogicalTypeId.INT64, LogicalTypeId.INT32),
              List.of(),
              false));

  private static ExpressionDescription x() {
    return ref(LogicalTypeId.DOUBLE, 0, 0);
  }

  private static ExpressionDescription w() {
    return ref(LogicalTypeId.INT64, 0, 1);
  }

  private static List<ExpressionStageRegion> wordRegions() {
    return List.of(
        region(filter(1, call("LESS_THAN", x(), literal(LogicalTypeId.DOUBLE, 0.0)), 0)),
        region(
            filter(
                1,
                call(
                    "GREATER_THAN",
                    call("+", call("*", x(), literal(LogicalTypeId.DOUBLE, 2.0)), x()),
                    literal(LogicalTypeId.DOUBLE, -100.0)),
                0)),
        region(filter(1, call("GREATER_THAN", w(), literal(LogicalTypeId.INT64, 0L)), 0)),
        region(filter(1, call("LESS_THAN", w(), literal(LogicalTypeId.INT64, null)), 0)));
  }

  private static List<RegionHarness.Batch> batches(long seed) {
    Random random = new Random(seed);
    List<RegionHarness.Batch> batches = new ArrayList<>();
    int[] rows = {1, 63, 64, 65, 300, 2048 - 37};
    for (int i = 0; i < 24; i++) {
      int count = rows[i % rows.length];
      int base = count + 37 <= RegionHarness.capacity() ? (i % 3) * 37 % 61 : 0;
      batches.add(
          TestStages.batch(
              random, CHUNKS, count, base, SelectionForm.values()[i % 3], 60, i % 4 * 15));
    }
    return batches;
  }

  @Test
  void wordFormFiltersEqualScalar() {
    int seed = 0;
    for (ExpressionStageRegion region : wordRegions()) {
      RegionCompilation compiled = TestStages.compile(region);
      assertTrue(compiled.generated(), String.valueOf(compiled.fallback()));
      RegionHarness.Spec spec = new RegionHarness.Spec(region, CHUNKS, batches(seed++), List.of());
      for (int threads : new int[] {1, 3}) {
        RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, threads);
        RegionHarness.Run generated = RegionHarness.run(spec, TestStages.bind(compiled), threads);
        assertNull(scalar.failure());
        assertNull(generated.failure());
        assertEquals(scalar.snapshots(), generated.snapshots(), region.toString());
        assertEquals(
            scalar
                .profile()
                .get(
                    io.github.semyonsinchenko.ladybug4j.processor.QueryProfile.Metric.SELECTED_ROWS,
                    1),
            generated
                .profile()
                .get(
                    io.github.semyonsinchenko.ladybug4j.processor.QueryProfile.Metric.SELECTED_ROWS,
                    1));
      }
    }
  }

  @Test
  void onlyAFilterOverPropagatingErrorFreeNodesUsesTheWordForm() {
    for (ExpressionStageRegion region : wordRegions()) {
      assertTrue(wordForm(region), region.toString());
    }
    ExpressionStageRegion threeValued =
        region(
            filter(
                1,
                call(
                    "OR",
                    call("LESS_THAN", x(), literal(LogicalTypeId.DOUBLE, 0.0)),
                    call("GREATER_THAN", w(), literal(LogicalTypeId.INT64, 0L))),
                0));
    assertFalse(wordForm(threeValued));
    // Checked INT64 addition may raise, so its filter keeps the per-row form.
    ExpressionStageRegion fallible =
        region(
            filter(
                1,
                call(
                    "GREATER_THAN",
                    call("+", w(), literal(LogicalTypeId.INT64, 1L)),
                    literal(LogicalTypeId.INT64, 0L)),
                0));
    assertFalse(wordForm(fallible));
  }

  @Test
  void twoFiltersInOneRunEqualScalar() {
    ExpressionStageRegion region =
        region(
            filter(1, call("LESS_THAN", x(), literal(LogicalTypeId.DOUBLE, 0.0)), 0),
            filter(2, call("GREATER_THAN", w(), literal(LogicalTypeId.INT64, 0L)), 0));
    RegionCompilation compiled = TestStages.compile(region);
    RegionHarness.Spec spec = new RegionHarness.Spec(region, CHUNKS, batches(99), List.of());
    RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, 1);
    RegionHarness.Run generated = RegionHarness.run(spec, TestStages.bind(compiled), 1);
    assertEquals(scalar.snapshots(), generated.snapshots());
  }

  /**
   * Whether the region's stage evaluates a word at a time: only the word form counts a step's rows
   * once per word with {@code Long.bitCount}; the per-row form counts each kept row.
   */
  private static boolean wordForm(ExpressionStageRegion region) {
    return ClassShapes.invoked(ClassShapes.bytes(region)).contains("Long.bitCount");
  }
}
