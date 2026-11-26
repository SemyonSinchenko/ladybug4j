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

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExecutionParameters;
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
 * Change 124, design D6: timestamp values run in {@code long} slots and {@code DATE} values in
 * {@code int} slots, the temporal casts' unit conversions are inlined like any other definition,
 * the logical type (and so the unit) is part of the stage cache key, and timestamp constants live
 * in typed slots, never in the source. Every generated result, null, selection and first error
 * equals the scalar evaluators'.
 */
class TimestampStageTest {

  private static final List<LogicalTypeId> TEMPORAL =
      List.of(
          LogicalTypeId.DATE,
          LogicalTypeId.TIMESTAMP,
          LogicalTypeId.TIMESTAMP_SEC,
          LogicalTypeId.TIMESTAMP_MS,
          LogicalTypeId.TIMESTAMP_NS,
          LogicalTypeId.TIMESTAMP_TZ);

  private static final List<String> COMPARISONS =
      List.of(
          "EQUALS",
          "NOT_EQUALS",
          "LESS_THAN",
          "LESS_THAN_EQUALS",
          "GREATER_THAN",
          "GREATER_THAN_EQUALS");

  /** {@code 2024-06-01 00:00:00} in µs, as {@code timestamp('2024-06-01 00:00:00')} folds. */
  private static final long JUNE_2024_MICROS = 1_717_200_000_000_000L;

  private static final LogicalType DATE = LogicalType.of(LogicalTypeId.DATE);
  private static final LogicalType TIMESTAMP = LogicalType.of(LogicalTypeId.TIMESTAMP);

  /**
   * Spec scenario "Mixed-unit filter": {@code n.d < n.ts AND n.ns >= n.ts} compares at native's
   * common type {@code TIMESTAMP}, casting {@code d} and {@code ns}, and the projection is {@code
   * CAST(n.ns AS DATE)}; both run generated with the cast definitions inlined, and a {@code DATE}
   * beyond the {@code TIMESTAMP} range fails at the same row as the scalar evaluators.
   */
  @Test
  void mixedUnitFilterAndProjectionRunGenerated() {
    ExpressionDescription d = TestRegions.ref(DATE, 0, 0);
    ExpressionDescription ts = TestRegions.ref(TIMESTAMP, 0, 1);
    ExpressionDescription ns = TestRegions.ref(LogicalType.of(LogicalTypeId.TIMESTAMP_NS), 0, 2);
    ExpressionStageRegion region =
        region(
            filter(
                1,
                TestRegions.call(
                    "AND",
                    LogicalType.BOOL,
                    TestRegions.call(
                        "LESS_THAN", LogicalType.BOOL, TestRegions.cast(d, TIMESTAMP), ts),
                    TestRegions.call(
                        "GREATER_THAN_EQUALS",
                        LogicalType.BOOL,
                        TestRegions.cast(ns, TIMESTAMP),
                        ts)),
                0),
            projection(2, computed(TestRegions.cast(ns, DATE), 0, 3, false)));
    RegionCompilation compiled = TestStages.compile(region);
    int casts = 0;
    for (StageIR.Node node : compiled.ir.nodes()) {
      if (node.kernel() != null && node.kernel().implementation().isTemporalCast()) {
        casts++;
        assertEquals(
            node.logicalType().id() == LogicalTypeId.DATE
                ? PhysicalTypeId.INT32
                : PhysicalTypeId.INT64,
            node.physicalType(),
            StageIR.name(node));
      }
    }
    assertEquals(3, casts, "the casts of d, ns and the projected ns");
    // Each cast is a call of its definition method in the fused run (change 151.1).
    List<String> invoked = ClassShapes.invoked(ClassShapes.bytes(compiled, "Probe"));
    for (StageIR.Node node : compiled.ir.nodes()) {
      if (node.kernel() != null && node.kernel().implementation().isTemporalCast()) {
        String definition = node.kernel().definition().reference();
        assertTrue(invoked.contains(definition), definition + " not called: " + invoked);
      }
    }
    for (String cast : List.of("castDateToMicros", "castNanosToMicros", "castNanosToDate")) {
      assertTrue(invoked.contains("TimestampDefinitions." + cast), cast + ": " + invoked);
    }
    List<RegionHarness.ChunkSpec> chunks =
        List.of(
            new RegionHarness.ChunkSpec(
                false,
                List.of(
                    LogicalTypeId.DATE,
                    LogicalTypeId.TIMESTAMP,
                    LogicalTypeId.TIMESTAMP_NS,
                    LogicalTypeId.DATE),
                List.of(3),
                false));
    // Day 19875 is 2024-06-01; -1 ns is 1970-01-01 as a DATE, -1001 ns is -1 µs.
    Object[] ds = {19874, 19875, null, -1, 0, 19876, 19874, 0};
    Object[] tss = {
      JUNE_2024_MICROS, JUNE_2024_MICROS, JUNE_2024_MICROS, -1L, 0L, null, JUNE_2024_MICROS, -1L
    };
    Object[] nss = {
      JUNE_2024_MICROS * 1000 + 999,
      JUNE_2024_MICROS * 1000,
      JUNE_2024_MICROS * 1000,
      -1L,
      -1001L,
      0L,
      null,
      -999L
    };
    for (SelectionForm form : SelectionForm.values()) {
      assertSameAsScalar(region, chunks, form, new Object[][] {ds, tss, nss, null}, null);
    }
    // A DATE of 200000000 days leaves the TIMESTAMP range at row 2.
    Object[] overflowing = {19874, 0, 200_000_000, 1};
    Object[] small = {1L, 1L, 1L, 1L};
    assertSameAsScalar(
        region,
        chunks,
        SelectionForm.ALL,
        new Object[][] {overflowing, small, small, null},
        "Value 200000000 * 86400000000 is not within INT64 range.");
  }

  /** Spec scenario "Units separate cache keys". */
  @Test
  void unitsSeparateCacheKeys() {
    List<RegionCompilation> compiled = new ArrayList<>();
    for (LogicalTypeId type : List.of(LogicalTypeId.TIMESTAMP_MS, LogicalTypeId.TIMESTAMP_SEC)) {
      ExpressionDescription x = TestRegions.ref(LogicalType.of(type), 0, 0);
      compiled.add(
          TestStages.compile(
              region(
                  filter(
                      1,
                      TestRegions.call(
                          "GREATER_THAN",
                          LogicalType.BOOL,
                          TestRegions.cast(x, TIMESTAMP),
                          timestampZero()),
                      0))));
    }
    assertNotEquals(compiled.get(0).key, compiled.get(1).key);
    assertTrue(compiled.get(0).ir.canonical().contains("INT64 TIMESTAMP_MS"));
    // Same-type comparisons, which share the INT64 kernel, still differ by the column's type.
    List<RegionCompilation> comparisons = new ArrayList<>();
    for (LogicalTypeId type : List.of(LogicalTypeId.TIMESTAMP_MS, LogicalTypeId.TIMESTAMP_SEC)) {
      ExpressionDescription x = TestRegions.ref(LogicalType.of(type), 0, 0);
      ExpressionDescription y = TestRegions.ref(LogicalType.of(type), 0, 1);
      comparisons.add(
          TestStages.compile(
              region(filter(1, TestRegions.call("LESS_THAN", LogicalType.BOOL, x, y), 0))));
    }
    assertNotEquals(comparisons.get(0).key, comparisons.get(1).key);
  }

  /**
   * Spec scenario "Timestamp constants": a column compared with {@code timestamp('2024-06-01
   * 00:00:00')} and with a {@code TIMESTAMP_TZ} parameter; both constants are {@code LONG} slots
   * holding the stored value, and the source holds neither value's text.
   */
  @Test
  void timestampConstantsLiveInSlots() {
    long parameterValue = 1_700_000_000_123_456L;
    ExpressionDescription folded =
        new ExpressionDescription.Literal(
            TIMESTAMP, JUNE_2024_MICROS, TestRegions.source("TIMESTAMP(2024-06-01 00:00:00)"));
    LogicalType tz = LogicalType.of(LogicalTypeId.TIMESTAMP_TZ);
    ExpressionDescription parameter =
        new ExpressionDescription.Parameter(tz, 0, TestRegions.source("$tz"));
    ExpressionStageRegion region =
        region(
            filter(
                1,
                TestRegions.call(
                    "AND",
                    LogicalType.BOOL,
                    TestRegions.call(
                        "GREATER_THAN_EQUALS",
                        LogicalType.BOOL,
                        TestRegions.ref(TIMESTAMP, 0, 0),
                        folded),
                    TestRegions.call(
                        "LESS_THAN", LogicalType.BOOL, TestRegions.ref(tz, 0, 1), parameter)),
                0));
    RegionCompilation compiled = TestStages.compile(region);
    List<StageIR.Slot> slots = compiled.ir.slots();
    assertEquals(new StageIR.Slot(StageIR.SlotType.LONG, JUNE_2024_MICROS), slots.get(0));
    assertEquals(new StageIR.Slot(StageIR.SlotType.LONG, null, 0), slots.get(1));
    ExecutionParameters parameters = ExecutionParameters.of(new Object[] {parameterValue});
    assertArrayEquals(
        new Object[] {JUNE_2024_MICROS, parameterValue},
        compiled.stage.slotValues(parameters).toArray());
    byte[] bytes = ClassShapes.bytes(compiled, "Probe");
    for (String text :
        List.of(
            Long.toString(JUNE_2024_MICROS),
            "2024-06-01",
            Long.toString(parameterValue),
            "1700000000")) {
      assertFalse(ClassShapes.poolValues(bytes).contains(text), text + " in the constant pool");
      assertFalse(
          String.join("\n", ClassShapes.poolTexts(bytes)).contains(text), text + " in the class");
    }
    for (long value : List.of(JUNE_2024_MICROS, parameterValue)) {
      assertFalse(ClassShapes.loadedIntegers(bytes).contains(value), value + " loaded");
    }
    List<RegionHarness.ChunkSpec> chunks =
        List.of(
            new RegionHarness.ChunkSpec(
                false,
                List.of(LogicalTypeId.TIMESTAMP, LogicalTypeId.TIMESTAMP_TZ),
                List.of(),
                false));
    Object[] tss = {
      JUNE_2024_MICROS - 1, JUNE_2024_MICROS, JUNE_2024_MICROS + 1, null, JUNE_2024_MICROS
    };
    Object[] tzs = {0L, parameterValue - 1, parameterValue, parameterValue - 1, null};
    RegionHarness.Spec spec =
        new RegionHarness.Spec(
            region,
            chunks,
            List.of(batch(SelectionForm.ALL, new Object[][] {tss, tzs})),
            List.of(new DataPos(0, 0)));
    RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, 1, -1, parameters);
    RegionHarness.Run generated =
        RegionHarness.run(spec, TestStages.bind(compiled), 1, -1, parameters);
    assertNull(scalar.failure(), () -> "scalar: " + scalar.failure());
    assertNull(generated.failure(), () -> "generated: " + generated.failure());
    assertEquals(scalar.snapshots(), generated.snapshots());
    assertTrue(generated.profile().get(QueryProfile.Metric.GENERATED_BATCHES, 1) > 0);
  }

  /**
   * Spec scenario "Timestamp tier differential", generated against scalar: seeded batches of {@code
   * DATE} and every timestamp type, with nulls, negative values with remainders below each unit,
   * and values whose conversion overflows, through every cast between two of the types (each in a
   * projection of its own, so its own first error is compared) and every comparison of each type
   * with itself, of each mixed pair at native's common type, over every selection form.
   */
  @Test
  void seededTemporalRegionsEqualScalar() {
    // Slots 0-5 and 6-11: two columns of each temporal type; 12 and 13: INT64 and DATE outputs.
    List<LogicalTypeId> types = new ArrayList<>(TEMPORAL);
    types.addAll(TEMPORAL);
    types.add(LogicalTypeId.INT64);
    types.add(LogicalTypeId.DATE);
    List<RegionHarness.ChunkSpec> chunks =
        List.of(new RegionHarness.ChunkSpec(false, types, List.of(12, 13), false));
    int failures = 0;
    int regions = 0;
    for (LogicalTypeId source : TEMPORAL) {
      for (LogicalTypeId target : TEMPORAL) {
        if (source == target) {
          continue;
        }
        // A timestamp result is written to the INT64 slot, which has its physical layout.
        DataPos output = new DataPos(0, target == LogicalTypeId.DATE ? 13 : 12);
        ExpressionStageRegion projection =
            region(
                projection(
                    1,
                    new ExpressionStageRegion.Computed(
                        TestRegions.cast(column(source, 0), LogicalType.of(target)),
                        output,
                        false)));
        failures +=
            differential(projection, chunks, output, source.ordinal() * 37L + target.ordinal());
        regions++;
      }
      for (String comparison : COMPARISONS) {
        ExpressionStageRegion region =
            region(
                filter(
                    1,
                    TestRegions.call(
                        comparison, LogicalType.BOOL, column(source, 0), column(source, 1)),
                    0));
        differential(region, chunks, new DataPos(0, 0), source.ordinal() * 41L + regions);
        regions++;
      }
    }
    for (LogicalTypeId[] pair : MIXED) {
      LogicalType common = LogicalType.of(pair[2]);
      for (String comparison : List.of("LESS_THAN", "EQUALS", "GREATER_THAN_EQUALS")) {
        ExpressionStageRegion region =
            region(
                filter(
                    1,
                    TestRegions.call(
                        comparison,
                        LogicalType.BOOL,
                        TestRegions.cast(column(pair[0], 0), common),
                        TestRegions.cast(column(pair[1], 1), common)),
                    0));
        failures +=
            differential(region, chunks, new DataPos(0, 0), pair[0].ordinal() * 43L + regions);
        regions++;
      }
    }
    assertEquals(30 + 36 + MIXED.size() * 3, regions);
    assertTrue(failures > 0, "no seeded batch overflowed");
  }

  /** Native's common types of the mixed pairs the expression fixture compares. */
  private static final List<LogicalTypeId[]> MIXED =
      List.of(
          new LogicalTypeId[] {
            LogicalTypeId.DATE, LogicalTypeId.TIMESTAMP, LogicalTypeId.TIMESTAMP
          },
          new LogicalTypeId[] {
            LogicalTypeId.DATE, LogicalTypeId.TIMESTAMP_NS, LogicalTypeId.TIMESTAMP_NS
          },
          new LogicalTypeId[] {
            LogicalTypeId.DATE, LogicalTypeId.TIMESTAMP_SEC, LogicalTypeId.TIMESTAMP_SEC
          },
          new LogicalTypeId[] {
            LogicalTypeId.DATE, LogicalTypeId.TIMESTAMP_TZ, LogicalTypeId.TIMESTAMP_TZ
          },
          new LogicalTypeId[] {
            LogicalTypeId.TIMESTAMP_MS, LogicalTypeId.TIMESTAMP_NS, LogicalTypeId.TIMESTAMP_NS
          },
          new LogicalTypeId[] {
            LogicalTypeId.TIMESTAMP_NS, LogicalTypeId.TIMESTAMP, LogicalTypeId.TIMESTAMP
          },
          new LogicalTypeId[] {
            LogicalTypeId.TIMESTAMP_SEC, LogicalTypeId.TIMESTAMP_MS, LogicalTypeId.TIMESTAMP_MS
          },
          new LogicalTypeId[] {
            LogicalTypeId.TIMESTAMP_TZ, LogicalTypeId.TIMESTAMP, LogicalTypeId.TIMESTAMP
          },
          new LogicalTypeId[] {
            LogicalTypeId.TIMESTAMP_TZ, LogicalTypeId.TIMESTAMP_NS, LogicalTypeId.TIMESTAMP_NS
          });

  /** {@code TIMESTAMP} zero, the literal the cache-key regions compare with. */
  private static ExpressionDescription timestampZero() {
    return TestRegions.literal(LogicalTypeId.TIMESTAMP, 0L);
  }

  /** Column {@code copy} (0 or 1) of {@code type} in the seeded chunk. */
  private static ExpressionDescription column(LogicalTypeId type, int copy) {
    return TestRegions.ref(
        LogicalType.of(type), 0, copy * TEMPORAL.size() + TEMPORAL.indexOf(type));
  }

  /**
   * Runs {@code region} over seeded batches in every selection form, scalar and generated, and
   * asserts equal snapshots of {@code watchedPosition} or equal first errors; returns the number of
   * runs that failed.
   */
  private static int differential(
      ExpressionStageRegion region,
      List<RegionHarness.ChunkSpec> chunks,
      DataPos watchedPosition,
      long seed) {
    RegionCompilation compiled = TestStages.compile(region);
    List<DataPos> watched = List.of(watchedPosition);
    int failures = 0;
    for (SelectionForm form : SelectionForm.values()) {
      Random random = new Random(seed * 3 + form.ordinal());
      List<RegionHarness.Batch> batches = new ArrayList<>();
      for (int i = 0; i < 4; i++) {
        batches.add(TestStages.batch(random, chunks, 70 + 61 * i, i, form, 60, 15));
      }
      RegionHarness.Spec spec = new RegionHarness.Spec(region, chunks, batches, watched);
      RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, 1);
      RegionHarness.Run generated = RegionHarness.run(spec, TestStages.bind(compiled), 1);
      if (scalar.failure() != null || generated.failure() != null) {
        assertNotNull(scalar.failure(), () -> "only generated failed: " + generated.failure());
        assertNotNull(generated.failure(), () -> "only scalar failed: " + scalar.failure());
        assertEquals(scalar.failure().getMessage(), generated.failure().getMessage(), form + "");
        failures++;
        continue;
      }
      assertEquals(scalar.snapshots(), generated.snapshots(), form.toString());
    }
    return failures;
  }

  private static void assertSameAsScalar(
      ExpressionStageRegion region,
      List<RegionHarness.ChunkSpec> chunks,
      SelectionForm form,
      Object[][] values,
      String failure) {
    RegionHarness.Spec spec =
        new RegionHarness.Spec(
            region, chunks, List.of(batch(form, values)), List.of(new DataPos(0, 3)));
    RegionCompilation compiled = TestStages.compile(region);
    RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, 1);
    RegionHarness.Run generated = RegionHarness.run(spec, TestStages.bind(compiled), 1);
    if (failure != null) {
      assertNotNull(scalar.failure());
      assertNotNull(generated.failure());
      assertEquals(scalar.failure().getMessage(), generated.failure().getMessage());
      assertTrue(
          generated.failure().getMessage().contains(failure), generated.failure().getMessage());
      return;
    }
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
