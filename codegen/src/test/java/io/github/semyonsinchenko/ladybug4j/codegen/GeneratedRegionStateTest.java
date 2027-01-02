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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import io.github.semyonsinchenko.ladybug4j.processor.OperatorLocalState;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.RegionHarness;
import io.github.semyonsinchenko.ladybug4j.processor.StageBindings;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.junit.jupiter.params.provider.ValueSource;

/**
 * Processor-level equivalence of generated regions with the scalar operators they replace: the same
 * batches, selections and forms, projected values and validity, per-operator row counts, and no
 * leak, over every selection form, nulls, tails, and sliced bases, with 1 and 4 workers.
 */
class GeneratedRegionStateTest {

  /**
   * Chunk 0: INT64, STRING, DATE, BOOL, ID, ID, then the output slots BOOL, BOOL and STRING. Chunk
   * 1: flat.
   */
  static final List<RegionHarness.ChunkSpec> CHUNKS =
      List.of(
          new RegionHarness.ChunkSpec(
              false,
              List.of(
                  LogicalTypeId.INT64,
                  LogicalTypeId.STRING,
                  LogicalTypeId.DATE,
                  LogicalTypeId.BOOL,
                  LogicalTypeId.INTERNAL_ID,
                  LogicalTypeId.INTERNAL_ID,
                  LogicalTypeId.BOOL,
                  LogicalTypeId.BOOL,
                  LogicalTypeId.STRING),
              List.of(6, 7, 8),
              false),
          new RegionHarness.ChunkSpec(
              true, List.of(LogicalTypeId.STRING, LogicalTypeId.INT64), List.of(), false));

  static final QueryProfile.Metric[] COMPARED = {
    QueryProfile.Metric.OUTPUT_ROWS,
    QueryProfile.Metric.SELECTED_ROWS,
    QueryProfile.Metric.SCALAR_ROWS,
    QueryProfile.Metric.BATCHES
  };

  /** A region with two filters, two projections, strings, dates, and internal IDs. */
  static ExpressionStageRegion mixedRegion() {
    return region(
        Set.of(1),
        filter(
            1,
            call(
                "AND",
                call(
                    "GREATER_THAN",
                    ref(LogicalTypeId.INT64, 0, 0),
                    literal(LogicalTypeId.INT64, 100L)),
                call("NOT_EQUALS", ref(LogicalTypeId.STRING, 0, 1), string("Jamaica"))),
            0),
        projection(
            2,
            computed(
                call(
                    "AND",
                    call(
                        "LESS_THAN",
                        ref(LogicalTypeId.STRING, 0, 1),
                        ref(LogicalTypeId.STRING, 1, 0)),
                    call("IS_NOT_NULL", ref(LogicalTypeId.INTERNAL_ID, 0, 4))),
                0,
                6,
                false)),
        filter(
            3,
            call(
                "AND",
                call(
                    "EQUALS",
                    ref(LogicalTypeId.INTERNAL_ID, 0, 4),
                    ref(LogicalTypeId.INTERNAL_ID, 0, 5)),
                call(
                    "LESS_THAN_EQUALS",
                    ref(LogicalTypeId.INT64, 1, 1),
                    ref(LogicalTypeId.INT64, 0, 0))),
            0),
        projection(
            4,
            computed(
                call(
                    "GREATER_THAN_EQUALS",
                    ref(LogicalTypeId.BOOL, 0, 3),
                    literal(LogicalTypeId.BOOL, true)),
                0,
                7,
                false)));
  }

  static List<RegionHarness.Batch> batches(long seed, int count) {
    Random random = new Random(seed);
    List<RegionHarness.Batch> batches = new ArrayList<>();
    int[] rows = {2048, 1, 63, 64, 65, 70, 1000, 2047};
    SelectionForm[] forms = SelectionForm.values();
    for (int i = 0; i < count; i++) {
      int n = rows[i % rows.length];
      int base = i % 3 == 1 ? 3 : 0;
      if (n + base > RegionHarness.capacity()) {
        base = 0;
      }
      SelectionForm form = forms[i % forms.length];
      int selected = form == SelectionForm.ALL ? 100 : new int[] {5, 50, 95}[i % 3];
      batches.add(TestStages.batch(random, CHUNKS, n, base, form, selected, i % 4 == 0 ? 0 : 20));
    }
    return batches;
  }

  @ParameterizedTest
  @ValueSource(ints = {1, 4})
  @Timeout(120)
  void aMixedRegionEqualsTheScalarOperators(int threads) {
    ExpressionStageRegion region = mixedRegion();
    RegionHarness.Spec spec =
        new RegionHarness.Spec(
            region, CHUNKS, batches(21, 48), List.of(new DataPos(0, 6), new DataPos(0, 7)));
    assertEquivalent(spec, TestStages.compile(region), threads);
  }

  static void assertEquivalent(RegionHarness.Spec spec, RegionCompilation compiled, int threads) {
    RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, threads);
    RegionHarness.Run generated = RegionHarness.run(spec, TestStages.bind(compiled), threads);
    assertNull(scalar.failure(), () -> String.valueOf(scalar.failure()));
    assertNull(generated.failure(), () -> String.valueOf(generated.failure()));
    assertEquals(scalar.snapshots(), generated.snapshots());
    for (int operator : spec.region().operatorIds()) {
      for (QueryProfile.Metric metric : COMPARED) {
        assertEquals(
            scalar.profile().get(metric, operator),
            generated.profile().get(metric, operator),
            metric + " of #" + operator);
      }
    }
    int first = spec.region().operatorIds().getFirst();
    assertEquals(
        spec.batches().size(),
        generated.profile().get(QueryProfile.Metric.GENERATED_BATCHES, first));
    assertEquals(0, generated.outstandingBytes());
    assertEquals(0, generated.outstandingLeases());
    assertEquals(0, generated.copiedBytes(), "no stage-boundary copy");
    assertEquals(0, generated.compactions(), "no compaction");
  }

  /** The adopt path writes into the vectors the scalar projection installed, not its own. */
  @Test
  void adoptModeWritesIntoInstalledVectors() {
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
    RegionCompilation compiled = TestStages.compile(region);
    RegionHarness.Spec spec =
        new RegionHarness.Spec(region, CHUNKS, batches(31, 1), List.of(new DataPos(0, 6)));
    try (RegionHarness.Bench installBench = RegionHarness.bench(spec, 0);
        RegionHarness.Bench adoptBench = RegionHarness.bench(spec, 0)) {
      OperatorLocalState scalar = adoptBench.scalarState();
      try (GeneratedRegionState install =
              new GeneratedRegionState(
                  compiled.stage, installBench.worker(), installBench.input(4), true);
          GeneratedRegionState adopt =
              new GeneratedRegionState(
                  compiled.stage, adoptBench.worker(), adoptBench.input(4), true, true)) {
        assertTrue(install.getNextTuple());
        assertTrue(adopt.getNextTuple());
        assertSame(
            adoptBench.worker().chunk(0).vector(6),
            adopt.output(0),
            "the adopted output is the installed vector");
        DataChunk chunk = adoptBench.worker().chunk(0);
        SelectionCursor cursor = new SelectionCursor();
        cursor.reset(chunk.state().selection());
        int rows = 0;
        for (int row = cursor.next(); row >= 0; row = cursor.next()) {
          assertEquals(install.output(0).isNull(row), adopt.output(0).isNull(row));
          assertEquals(
              install.output(0).getBoolean(row), adopt.output(0).getBoolean(row), "row " + row);
          rows++;
        }
        assertTrue(rows > 0, "the batch has selected rows");
        adopt.close();
        // Closing the adopted state leaves the scalar projector's vector readable.
        chunk.vector(6).getBoolean(chunk.state().selection().start());
      } finally {
        scalar.close();
      }
    }
  }

  /**
   * A mismatched installed layout is rejected before the switch, leaving the worker interpreted.
   */
  @Test
  void adoptModeRejectsAMismatchedLayout() {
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
    RegionCompilation compiled = TestStages.compile(region);
    RegionHarness.Spec spec =
        new RegionHarness.Spec(region, CHUNKS, batches(33, 1), List.of(new DataPos(0, 6)));
    try (RegionHarness.Bench bench = RegionHarness.bench(spec, 0)) {
      DataChunk chunk = bench.worker().chunk(0);
      ValueVector wrong =
          ValueVector.allocate(
              VectorLayout.fixedWidth(8, true),
              chunk.capacity(),
              chunk.state(),
              bench.worker().governor(),
              bench.worker().scope());
      chunk.setVector(6, wrong);
      try {
        assertThrows(
            GeneratedRegionState.LayoutMismatch.class,
            () ->
                new GeneratedRegionState(
                    compiled.stage, bench.worker(), bench.input(4), true, true));
      } finally {
        wrong.close();
      }
    }
  }

  @Test
  void theGeneratedRowCounterEqualsTheSelectedInputRows() {
    ExpressionStageRegion region =
        region(
            filter(
                1,
                call(
                    "GREATER_THAN",
                    ref(LogicalTypeId.INT64, 0, 0),
                    literal(LogicalTypeId.INT64, 0L)),
                0));
    List<RegionHarness.Batch> batches = batches(7, 24);
    long selected = 0;
    for (RegionHarness.Batch batch : batches) {
      RegionHarness.ChunkBatch chunk = batch.chunks().getFirst();
      selected += chunk.form() == SelectionForm.ALL ? chunk.rows() : chunk.positions().length;
    }
    RegionHarness.Spec spec = new RegionHarness.Spec(region, CHUNKS, batches, List.of());
    RegionCompilation compiled = TestStages.compile(region);
    for (int threads : new int[] {1, 4}) {
      RegionHarness.Run run = RegionHarness.run(spec, TestStages.bind(compiled), threads);
      assertEquals(
          selected, run.profile().get(QueryProfile.Metric.GENERATED_ROWS, 1), threads + " workers");
    }
  }

  /**
   * The spec's one-run scenario: an {@code INT64} comparison, a string ordering, and a {@code DATE}
   * comparison under {@code AND}. The report shows one run containing every node, and the same
   * executions copy and compact nothing.
   */
  @Test
  void oneRunSharesBuffersWithNoCopyOrCompaction() {
    ExpressionStageRegion region =
        region(
            filter(
                1,
                call(
                    "AND",
                    call(
                        "AND",
                        call(
                            "GREATER_THAN",
                            ref(LogicalTypeId.INT64, 0, 0),
                            literal(LogicalTypeId.INT64, 10L)),
                        call("LESS_THAN", ref(LogicalTypeId.STRING, 0, 1), string("m"))),
                    call(
                        "GREATER_THAN",
                        ref(LogicalTypeId.DATE, 0, 2),
                        literal(LogicalTypeId.DATE, 100))),
                0));
    RegionHarness.Spec spec = new RegionHarness.Spec(region, CHUNKS, batches(17, 24), List.of());
    StatementStages stages =
        new CodegenBackend(CodegenOptions.defaults().withMode(CodegenOptions.Mode.EAGER))
            .prepare(RegionHarness.plan(spec));
    String report = stages.explain();
    assertTrue(report.matches("(?s).*run 0 rows d0 nodes \\d+.*"), report);
    assertTrue(!report.contains("scalar island") && !report.contains("vector block"), report);
    StageBindings bindings = stages.bindingsForExecution();
    for (int threads : new int[] {1, 4}) {
      RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, threads);
      RegionHarness.Run generated = RegionHarness.run(spec, bindings, threads);
      assertEquals(scalar.snapshots(), generated.snapshots());
      assertEquals(24, generated.profile().get(QueryProfile.Metric.GENERATED_BATCHES, 1));
      assertTrue(generated.profile().get(QueryProfile.Metric.GENERATED_ROWS, 1) > 0);
      assertEquals(0, generated.copiedBytes(), "no stage-boundary copy");
      assertEquals(0, generated.compactions(), "no compaction");
    }
  }

  /** A string-only domain reports its selected input rows as generated rows. */
  @Test
  void aStringOnlyDomainCountsItsSelectedInputRows() {
    ExpressionStageRegion region =
        region(filter(1, call("LESS_THAN", ref(LogicalTypeId.STRING, 0, 1), string("m")), 0));
    List<RegionHarness.Batch> batches = batches(9, 16);
    long selected = 0;
    for (RegionHarness.Batch batch : batches) {
      RegionHarness.ChunkBatch chunk = batch.chunks().getFirst();
      selected += chunk.form() == SelectionForm.ALL ? chunk.rows() : chunk.positions().length;
    }
    RegionHarness.Spec spec = new RegionHarness.Spec(region, CHUNKS, batches, List.of());
    RegionHarness.Run run = RegionHarness.run(spec, TestStages.bind(TestStages.compile(region)), 1);
    assertEquals(selected, run.profile().get(QueryProfile.Metric.GENERATED_ROWS, 1));
  }

  /**
   * A batch a flatten re-emits under every flat tuple: the generated region must publish the same
   * selection the scalar filter does for that tuple, and the input's own selection must be intact
   * before every pull.
   */
  @ParameterizedTest
  @EnumSource(SelectionForm.class)
  @Timeout(120)
  void aReEmittedBatchIsRestoredUnderEveryFlatTuple(SelectionForm form) {
    ExpressionStageRegion region =
        region(
            Set.of(1),
            filter(
                1,
                call("LESS_THAN", ref(LogicalTypeId.INT64, 0, 0), ref(LogicalTypeId.INT64, 1, 1)),
                0));
    RegionCompilation compiled = TestStages.compile(region);
    int[] flatPositions = {0, 1, 2, 3, 4, 5, 6, 7};
    RegionHarness.Batch batch = replayedBatch(form, flatPositions.length);
    RegionHarness.Spec spec = new RegionHarness.Spec(region, CHUNKS, List.of(batch), List.of());
    try (RegionHarness.Bench bench = RegionHarness.bench(spec, 0)) {
      DataChunk unflat = bench.worker().chunk(0);
      DataChunk flat = bench.worker().chunk(1);
      String original = selectionSnapshot(unflat);
      List<String> expected = new ArrayList<>();
      for (int position : flatPositions) {
        bench.reselect();
        flat.setFlatSingleValue(position);
        try (OperatorLocalState scalar = bench.scalarState(onePull())) {
          assertTrue(scalar.getNextTuple(), "the scalar filter keeps a row at flat " + position);
          expected.add(selectionSnapshot(unflat));
        }
      }
      bench.reselect();
      ReplayingInput input = new ReplayingInput(unflat, flat, flatPositions, original);
      try (GeneratedRegionState state =
          new GeneratedRegionState(compiled.stage, bench.worker(), input, true)) {
        List<String> actual = new ArrayList<>();
        while (state.getNextTuple()) {
          actual.add(selectionSnapshot(unflat));
        }
        assertEquals(expected, actual);
        assertEquals(flatPositions.length, input.pulls, "every flat tuple was pulled once");
      }
    }
  }

  /**
   * The scripted batch of the replay test: chunk 0 has INT64 values 0 to 15 at the given selection
   * form, and chunk 1 is flat with increasing INT64 thresholds, so every flat tuple keeps a
   * different set of chunk-0 rows.
   */
  private static RegionHarness.Batch replayedBatch(SelectionForm form, int flatValues) {
    int rows = 16;
    Object[][] values = new Object[8][];
    values[0] = new Object[rows];
    values[1] = new Object[rows];
    values[2] = new Object[rows];
    values[3] = new Object[rows];
    values[4] = new Object[rows];
    values[5] = new Object[rows];
    for (int row = 0; row < rows; row++) {
      values[0][row] = (long) row;
      values[1][row] = "s";
      values[2][row] = row;
      values[3][row] = Boolean.FALSE;
      values[4][row] = new long[] {0, row};
      values[5][row] = new long[] {1, row};
    }
    values[6] = new Object[0];
    values[7] = new Object[0];
    int[] positions = new int[rows / 2];
    for (int i = 0; i < positions.length; i++) {
      positions[i] = i * 2;
    }
    Object[][] flat = new Object[2][];
    flat[0] = new Object[flatValues];
    flat[1] = new Object[flatValues];
    for (int position = 0; position < flatValues; position++) {
      flat[0][position] = "flat";
      flat[1][position] = (long) (2 * position + 1);
    }
    return new RegionHarness.Batch(
        List.of(
            new RegionHarness.ChunkBatch(
                rows, 0, form, form == SelectionForm.ALL ? new int[0] : positions, 0, values),
            new RegionHarness.ChunkBatch(flatValues, 0, SelectionForm.ALL, new int[0], 0, flat)));
  }

  private static OperatorLocalState onePull() {
    return new OperatorLocalState() {
      private boolean pulled;

      @Override
      public boolean getNextTuple() {
        if (pulled) {
          return false;
        }
        pulled = true;
        return true;
      }

      @Override
      public void close() {}
    };
  }

  /** A textual snapshot of a selection's form, domain, and ordered positions. */
  private static String selectionSnapshot(DataChunk chunk) {
    SelectionVector selection = chunk.state().selection();
    StringBuilder out = new StringBuilder(selection.form().name());
    out.append('/').append(selection.domainCount()).append('/');
    SelectionCursor cursor = new SelectionCursor();
    cursor.reset(selection);
    boolean first = true;
    for (int position = cursor.next(); position >= 0; position = cursor.next()) {
      out.append(first ? "" : ",").append(position);
      first = false;
    }
    return out.toString();
  }

  /** Replays the one batch under the flat tuples and checks the restore before every pull. */
  private static final class ReplayingInput implements OperatorLocalState {
    private final DataChunk unflat;
    private final DataChunk flat;
    private final int[] flatPositions;
    private final String original;
    private int pulls;

    ReplayingInput(DataChunk unflat, DataChunk flat, int[] flatPositions, String original) {
      this.unflat = unflat;
      this.flat = flat;
      this.flatPositions = flatPositions;
      this.original = original;
    }

    @Override
    public boolean getNextTuple() {
      if (pulls > 0) {
        assertEquals(
            original, selectionSnapshot(unflat), "input selection restored before pull " + pulls);
      }
      if (pulls == flatPositions.length) {
        return false;
      }
      flat.setFlatSingleValue(flatPositions[pulls]);
      pulls++;
      return true;
    }

    @Override
    public void close() {}
  }
}
