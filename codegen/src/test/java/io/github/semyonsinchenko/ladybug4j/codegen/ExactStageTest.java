package io.github.semyonsinchenko.ladybug4j.codegen;

import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.computed;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.filter;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.projection;
import static io.github.semyonsinchenko.ladybug4j.codegen.TestRegions.region;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExecutionParameters;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionDescription;
import io.github.semyonsinchenko.ladybug4j.function.ScalarImplementation;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.RegionHarness;
import io.github.semyonsinchenko.ladybug4j.processor.StageBindings;
import java.math.BigInteger;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Change 123, design D6: decimals in generated stages run in their physical integer with the
 * precision bound and rescaling factor compiled in, 128-bit values as two words in slots of their
 * own, and exact numeric constants live in typed slots, never in the source.
 */
class ExactStageTest {

  private static final LogicalType D92 = LogicalType.decimal(9, 2);
  private static final LogicalType D93 = LogicalType.decimal(9, 3);
  private static final LogicalType D94 = LogicalType.decimal(9, 4);
  private static final LogicalType D114 = LogicalType.decimal(11, 4);
  private static final LogicalType D125 = LogicalType.decimal(12, 5);
  private static final LogicalType INT128 = LogicalType.of(LogicalTypeId.INT128);

  /**
   * Spec scenario "Decimal filter and projection": {@code d > e} compares both operands cast to
   * {@code DECIMAL(11, 4)}, and {@code d + e} adds them cast to {@code DECIMAL(12, 5)}, native's
   * sum type; both run in 32- and 64-bit slots, and the comparison's rescaling of {@code d}
   * multiplies by the constant 100.
   */
  @Test
  void decimalFilterAndProjectionRunInTheirPhysicalIntegers() {
    ExpressionDescription d = TestRegions.ref(D92, 0, 0);
    ExpressionDescription e = TestRegions.ref(D94, 0, 1);
    ExpressionStageRegion region =
        region(
            filter(
                1,
                TestRegions.call(
                    "GREATER_THAN",
                    LogicalType.BOOL,
                    TestRegions.cast(d, D114),
                    TestRegions.cast(e, D114)),
                0),
            projection(
                2,
                computed(
                    TestRegions.call(
                        "+", D125, TestRegions.cast(d, D125), TestRegions.cast(e, D125)),
                    0,
                    2,
                    false),
                computed(TestRegions.call("NEGATE", D92, d), 0, 3, false)));
    RegionCompilation compiled = TestStages.compile(region);
    StageIR ir = compiled.ir;
    byte[] bytes = ClassShapes.bytes(compiled, "Probe");
    for (StageIR.Node node : ir.nodes()) {
      assertFalse(
          node.physicalType()
              == io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId.INT128,
          "no 128-bit value: " + StageIR.name(node));
      if (node.kernel() != null
          && node.kernel().implementation() == ScalarImplementation.DECIMAL_UPSCALE
          && ir.nodes().get(node.inputs().getFirst()).logicalType().equals(D92)
          && node.logicalType().equals(D114)) {
        assertEquals(100L, ir.constants(node)[0], StageIR.name(node));
      }
    }
    for (StageIR.Slot slot : ir.slots()) {
      assertNotEquals(StageIR.SlotType.INT128, slot.type());
    }
    assertTrue(
        ClassShapes.loadedIntegers(bytes).contains(100L),
        "the rescaling factor 100 is a constant of the stage");
    List<RegionHarness.ChunkSpec> chunks =
        List.of(
            new RegionHarness.ChunkSpec(
                false,
                List.of(
                    LogicalTypeId.INT32,
                    LogicalTypeId.INT32,
                    LogicalTypeId.INT64,
                    LogicalTypeId.INT32),
                List.of(2, 3),
                false));
    Object[] ds = {12345, -1, null, 99999999, -99999999, 0, 5};
    Object[] es = {1, 99999999, 7, -99999999, null, 0, -5};
    for (SelectionForm form : SelectionForm.values()) {
      assertSameAsScalar(region, chunks, form, new Object[][] {ds, es, null, null});
    }
  }

  /**
   * Spec scenario "128-bit arithmetic generated": {@code big > 0} then {@code big * 3} and {@code
   * big + i64} over values with carries between the words; an overflowing row fails at the same row
   * as the scalar evaluators.
   */
  @Test
  void int128ArithmeticRunsGeneratedAndFailsAtTheSameRow() {
    ExpressionDescription big = TestRegions.ref(INT128, 0, 0);
    ExpressionDescription i64 = TestRegions.ref(LogicalType.INT64, 0, 1);
    ExpressionDescription three =
        new ExpressionDescription.Literal(INT128, new Int128(3, 0), TestRegions.source("3"));
    ExpressionDescription zero =
        new ExpressionDescription.Literal(INT128, new Int128(0, 0), TestRegions.source("0"));
    ExpressionStageRegion region =
        region(
            filter(1, TestRegions.call("GREATER_THAN", LogicalType.BOOL, big, zero), 0),
            projection(
                2,
                computed(TestRegions.call("*", INT128, big, three), 0, 2, false),
                computed(
                    TestRegions.call("+", INT128, big, TestRegions.cast(i64, INT128)),
                    0,
                    3,
                    false)));
    List<RegionHarness.ChunkSpec> chunks =
        List.of(
            new RegionHarness.ChunkSpec(
                false,
                List.of(
                    LogicalTypeId.INT128,
                    LogicalTypeId.INT64,
                    LogicalTypeId.INT128,
                    LogicalTypeId.INT128),
                List.of(2, 3),
                false));
    Object[] bigs = {
      new Int128(-1L, 0L),
      new Int128(-1L, -1L),
      null,
      new Int128(Long.MIN_VALUE, 0L),
      new Int128(7L, 1L),
      new Int128(-1L, 0x0FFF_FFFF_FFFF_FFFFL)
    };
    Object[] longs = {1L, 5L, 3L, Long.MAX_VALUE, Long.MIN_VALUE, -1L};
    for (SelectionForm form : SelectionForm.values()) {
      assertSameAsScalar(region, chunks, form, new Object[][] {bigs, longs, null, null});
    }
    // 2^126 * 3 overflows at row 2, after two valid rows.
    Object[] overflowing = {
      new Int128(1L, 0L), new Int128(0L, 1L), new Int128(0L, 1L << 62), new Int128(5L, 0L)
    };
    Object[] small = {1L, 2L, 3L, 4L};
    RegionHarness.Spec spec =
        new RegionHarness.Spec(
            region,
            chunks,
            List.of(batch(SelectionForm.ALL, new Object[][] {overflowing, small, null, null})),
            List.of(new DataPos(0, 2), new DataPos(0, 3)));
    RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, 1);
    RegionHarness.Run generated =
        RegionHarness.run(spec, TestStages.bind(TestStages.compile(region)), 1);
    assertNotNull(scalar.failure());
    assertNotNull(generated.failure());
    assertEquals(scalar.failure().getMessage(), generated.failure().getMessage());
    assertTrue(
        generated.failure().getMessage().contains("INT128 is out of range: cannot multiply."),
        generated.failure().getMessage());
  }

  /** Spec scenario "Precision and scale separate cache keys". */
  @Test
  void precisionAndScaleSeparateCacheKeys() {
    RegionCompilation[] compiled = new RegionCompilation[2];
    long[][] constants = new long[2][];
    LogicalType[] lefts = {D92, D93};
    for (int i = 0; i < 2; i++) {
      ExpressionDescription d = TestRegions.ref(lefts[i], 0, 0);
      ExpressionDescription e = TestRegions.ref(D94, 0, 1);
      // Native's sum types: DECIMAL(12, 5) and DECIMAL(11, 5).
      LogicalType result = i == 0 ? D125 : LogicalType.decimal(11, 5);
      compiled[i] =
          TestStages.compile(
              region(
                  projection(
                      1,
                      computed(
                          TestRegions.call(
                              "+",
                              result,
                              TestRegions.cast(d, result),
                              TestRegions.cast(e, result)),
                          0,
                          2,
                          false))));
      StageIR.Node upscale = compiled[i].ir.nodes().get(1);
      assertEquals(ScalarImplementation.DECIMAL_UPSCALE, upscale.kernel().implementation());
      constants[i] = compiled[i].ir.constants(upscale);
    }
    assertNotEquals(compiled[0].key, compiled[1].key);
    assertFalse(java.util.Arrays.equals(constants[0], constants[1]));
    // DECIMAL(9, 2) -> DECIMAL(12, 5) multiplies by 1000; DECIMAL(9, 3) -> DECIMAL(11, 5) by 100.
    assertEquals(1000L, constants[0][0]);
    assertEquals(100L, constants[1][0]);
  }

  /** Spec scenario "Exact numeric constants". */
  @Test
  void exactNumericConstantsLiveInSlots() {
    LogicalType d52 = LogicalType.decimal(5, 2);
    ExpressionDescription parameter =
        new ExpressionDescription.Parameter(INT128, 0, TestRegions.source("$p"));
    ExpressionDescription folded =
        new ExpressionDescription.Literal(d52, 12345, TestRegions.source("123.45"));
    ExpressionStageRegion region =
        region(
            Set.of(),
            filter(
                1,
                TestRegions.call(
                    "AND",
                    LogicalType.BOOL,
                    TestRegions.call(
                        "GREATER_THAN", LogicalType.BOOL, TestRegions.ref(INT128, 0, 0), parameter),
                    TestRegions.call(
                        "GREATER_THAN", LogicalType.BOOL, TestRegions.ref(d52, 0, 1), folded)),
                0));
    RegionCompilation compiled = TestStages.compile(region);
    List<StageIR.Slot> slots = compiled.ir.slots();
    assertEquals(new StageIR.Slot(StageIR.SlotType.INT128, null, 0), slots.get(0));
    assertEquals(new StageIR.Slot(StageIR.SlotType.INT, 12345), slots.get(1));
    Int128 twoTo100 = new Int128(0L, 1L << 36);
    ExecutionParameters parameters = ExecutionParameters.of(new Object[] {twoTo100});
    assertArrayEquals(
        new Object[] {twoTo100, 12345}, compiled.stage.slotValues(parameters).toArray());
    byte[] bytes = ClassShapes.bytes(compiled, "Probe");
    for (String text :
        List.of(
            "12345", "123.45", Long.toString(1L << 36), BigInteger.ONE.shiftLeft(100).toString())) {
      assertFalse(ClassShapes.poolValues(bytes).contains(text), text + " in the constant pool");
      assertFalse(
          String.join("\n", ClassShapes.poolTexts(bytes)).contains(text), text + " in the class");
    }
    for (long value : List.of(12345L, 1L << 36)) {
      assertFalse(ClassShapes.loadedIntegers(bytes).contains(value), value + " loaded");
    }
    List<RegionHarness.ChunkSpec> chunks =
        List.of(
            new RegionHarness.ChunkSpec(
                false, List.of(LogicalTypeId.INT128, LogicalTypeId.INT32), List.of(), false));
    Object[] bigs = {
      new Int128(0L, 1L << 36), new Int128(1L, 1L << 36), new Int128(-1L, -1L), null
    };
    Object[] decimals = {20000, 20000, 20000, 20000};
    RegionHarness.Spec spec =
        new RegionHarness.Spec(
            region,
            chunks,
            List.of(batch(SelectionForm.ALL, new Object[][] {bigs, decimals})),
            List.of(new DataPos(0, 0)));
    RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, 1, -1, parameters);
    RegionHarness.Run generated =
        RegionHarness.run(spec, TestStages.bind(compiled), 1, -1, parameters);
    assertNull(scalar.failure(), () -> "scalar: " + scalar.failure());
    assertNull(generated.failure(), () -> "generated: " + generated.failure());
    assertEquals(scalar.snapshots(), generated.snapshots());
    assertTrue(generated.profile().get(QueryProfile.Metric.GENERATED_BATCHES, 1) > 0);
  }

  private static void assertSameAsScalar(
      ExpressionStageRegion region,
      List<RegionHarness.ChunkSpec> chunks,
      SelectionForm form,
      Object[][] values) {
    RegionHarness.Spec spec =
        new RegionHarness.Spec(
            region,
            chunks,
            List.of(batch(form, values)),
            List.of(new DataPos(0, 2), new DataPos(0, 3)));
    RegionCompilation compiled = TestStages.compile(region);
    RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, 1);
    RegionHarness.Run generated = RegionHarness.run(spec, TestStages.bind(compiled), 1);
    assertNull(scalar.failure(), () -> "scalar: " + scalar.failure());
    assertNull(generated.failure(), () -> "generated: " + generated.failure());
    assertEquals(scalar.snapshots(), generated.snapshots(), form.toString());
    assertTrue(generated.profile().get(QueryProfile.Metric.GENERATED_BATCHES, 1) > 0);
  }

  /** One batch over the given value columns; a {@code null} column is an output slot. */
  private static RegionHarness.Batch batch(SelectionForm form, Object[][] values) {
    int rows = values[0].length;
    Object[][] filled = new Object[values.length][];
    for (int i = 0; i < values.length; i++) {
      filled[i] = values[i] == null ? new Object[rows] : values[i];
    }
    int[] positions = new int[(rows + 1) / 2];
    for (int i = 0; i < positions.length; i++) {
      positions[i] = 2 * i;
    }
    return new RegionHarness.Batch(
        List.of(new RegionHarness.ChunkBatch(rows, 0, form, positions, 0, filled)));
  }
}
