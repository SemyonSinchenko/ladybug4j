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
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.expression.DataPos;
import io.github.semyonsinchenko.ladybug4j.expression.ExpressionEvaluationException;
import io.github.semyonsinchenko.ladybug4j.processor.ExpressionStageRegion;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.RegionHarness;
import io.github.semyonsinchenko.ladybug4j.processor.StageBindings;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

/**
 * Flat predicates and projections, first errors, no partial publication, and cancellation of
 * generated regions, each against the scalar operators.
 */
class GeneratedRegionSemanticsTest {

  /** Chunk 0 as {@link GeneratedRegionStateTest#CHUNKS}, chunk 1 flat, chunk 2 owned output. */
  static final List<RegionHarness.ChunkSpec> WITH_OWNED =
      List.of(
          GeneratedRegionStateTest.CHUNKS.get(0),
          GeneratedRegionStateTest.CHUNKS.get(1),
          new RegionHarness.ChunkSpec(true, List.of(LogicalTypeId.BOOL), List.of(), true));

  private static List<RegionHarness.Batch> batches(
      List<RegionHarness.ChunkSpec> chunks, long seed) {
    Random random = new Random(seed);
    List<RegionHarness.Batch> batches = new ArrayList<>();
    for (int i = 0; i < 30; i++) {
      int rows = new int[] {700, 64, 2048}[i % 3];
      int base = rows + 5 <= RegionHarness.capacity() ? i % 2 * 5 : 0;
      batches.add(
          TestStages.batch(random, chunks, rows, base, SelectionForm.values()[i % 3], 70, 25));
    }
    return batches;
  }

  @Test
  void flatPredicatesAndFlatProjectionsEqualScalar() {
    ExpressionStageRegion region =
        region(
            Set.of(1, 2),
            filter(
                1,
                call(
                    "GREATER_THAN",
                    ref(LogicalTypeId.INT64, 1, 1),
                    literal(LogicalTypeId.INT64, 0L)),
                -1),
            projection(
                2,
                computed(
                    call("LESS_THAN", ref(LogicalTypeId.STRING, 1, 0), string("m")), 2, 0, true)),
            filter(
                3,
                call(
                    "AND",
                    ref(LogicalTypeId.BOOL, 2, 0),
                    call(
                        "GREATER_THAN",
                        ref(LogicalTypeId.INT64, 0, 0),
                        ref(LogicalTypeId.INT64, 1, 1))),
                0));
    RegionHarness.Spec spec =
        new RegionHarness.Spec(
            region, WITH_OWNED, batches(WITH_OWNED, 11), List.of(new DataPos(2, 0)));
    for (int threads : new int[] {1, 4}) {
      GeneratedRegionStateTest.assertEquivalent(spec, TestStages.compile(region), threads);
    }
  }

  private static ExpressionStageRegion dateRegion(long lengthBound) {
    // c.length > bound, then c.date > DATE(c.text): the conversion fails on unparsable text.
    return region(
        filter(
            1,
            call(
                "GREATER_THAN",
                ref(LogicalTypeId.INT64, 0, 0),
                literal(LogicalTypeId.INT64, lengthBound)),
            0),
        filter(
            2,
            call(
                "GREATER_THAN",
                ref(LogicalTypeId.DATE, 0, 2),
                call("DATE", ref(LogicalTypeId.STRING, 0, 1))),
            0));
  }

  /** One batch whose text is a date except at rows the INT64 column marks with {@code -1}. */
  private static RegionHarness.Batch dateBatch(SelectionForm form, int[] bad) {
    int rows = 300;
    Object[][] values = new Object[8][rows];
    for (int row = 0; row < rows; row++) {
      values[0][row] = (long) row;
      values[1][row] = "2010-01-0" + (row % 9 + 1);
      values[2][row] = row * 7;
    }
    for (int row : bad) {
      values[0][row] = -1L;
      values[1][row] = "not a date";
    }
    int[] positions = new int[rows / 2];
    for (int i = 0; i < positions.length; i++) {
      positions[i] = 2 * i + 1;
    }
    Object[][] flat = {new Object[8], new Object[8]};
    return new RegionHarness.Batch(
        List.of(
            new RegionHarness.ChunkBatch(rows, 0, form, positions, 0, values),
            new RegionHarness.ChunkBatch(8, 0, SelectionForm.ALL, new int[0], 0, flat)));
  }

  @Test
  void theFirstConversionErrorIsTheScalarOneAndAnEarlierFilterShieldsLaterRows() {
    for (SelectionForm form : SelectionForm.values()) {
      // Rows 11, 41, and 201 hold bad dates; 11 and 201 are selected by every form.
      RegionHarness.Spec failing =
          new RegionHarness.Spec(
              dateRegion(-5L),
              GeneratedRegionStateTest.CHUNKS,
              List.of(dateBatch(form, new int[] {201, 41, 11})),
              List.of());
      RegionHarness.Run scalar = RegionHarness.run(failing, StageBindings.NONE, 1);
      RegionHarness.Run generated =
          RegionHarness.run(failing, TestStages.bind(TestStages.compile(failing.region())), 1);
      assertNotNull(scalar.failure(), form.name());
      assertNotNull(generated.failure(), form.name());
      ExpressionEvaluationException expected =
          assertInstanceOf(ExpressionEvaluationException.class, scalar.failure().getCause());
      ExpressionEvaluationException actual =
          assertInstanceOf(ExpressionEvaluationException.class, generated.failure().getCause());
      assertEquals(expected.row(), actual.row(), form.name());
      assertEquals(11, actual.row());
      assertEquals(expected.getMessage(), actual.getMessage());
      assertEquals(expected.source(), actual.source());
      assertEquals(scalar.failure().operatorId(), generated.failure().operatorId());
      assertEquals(2, generated.failure().operatorId(), "the conversion's filter fails");
      assertEquals(0, generated.outstandingBytes());
      assertEquals(0, generated.outstandingLeases());
      // The first filter rejects exactly the bad rows, so the conversion never sees them.
      RegionHarness.Spec shielded =
          new RegionHarness.Spec(
              dateRegion(-1L),
              GeneratedRegionStateTest.CHUNKS,
              List.of(dateBatch(form, new int[] {201, 41, 11})),
              List.of());
      assertNull(RegionHarness.run(shielded, StageBindings.NONE, 1).failure());
      RegionHarness.Run generatedShielded =
          RegionHarness.run(shielded, TestStages.bind(TestStages.compile(shielded.region())), 1);
      assertNull(generatedShielded.failure(), () -> String.valueOf(generatedShielded.failure()));
    }
  }

  /** Chunk 0: two STRING columns, a DATE, and a DATE output; chunk 1 flat STRING. */
  private static final List<RegionHarness.ChunkSpec> DATE_CHUNKS =
      List.of(
          new RegionHarness.ChunkSpec(
              false,
              List.of(
                  LogicalTypeId.STRING,
                  LogicalTypeId.STRING,
                  LogicalTypeId.DATE,
                  LogicalTypeId.DATE),
              List.of(3),
              false),
          new RegionHarness.ChunkSpec(true, List.of(LogicalTypeId.STRING), List.of(), false));

  private static RegionHarness.Batch twoDateBatch(
      int rows, int[] firstBad, int[] secondBad, SelectionForm form, boolean flatBad) {
    Object[][] values = new Object[4][rows];
    for (int row = 0; row < rows; row++) {
      values[0][row] = "2010-01-0" + (row % 9 + 1);
      values[1][row] = "2010-02-0" + (row % 9 + 1);
      values[2][row] = 100;
    }
    for (int row : firstBad) {
      values[0][row] = "not a date";
    }
    for (int row : secondBad) {
      values[1][row] = "not a date";
    }
    int[] positions = new int[rows];
    for (int i = 0; i < positions.length; i++) {
      positions[i] = i;
    }
    Object[][] flatValues = new Object[1][4];
    if (flatBad) {
      flatValues[0][0] = "not a date";
    }
    return new RegionHarness.Batch(
        List.of(
            new RegionHarness.ChunkBatch(rows, 0, form, positions, 0, values),
            new RegionHarness.ChunkBatch(4, 0, SelectionForm.ALL, new int[0], 0, flatValues)));
  }

  private static void assertSameFirstError(
      ExpressionStageRegion region, RegionHarness.Batch batch) {
    RegionCompilation compiled = TestStages.compile(region);
    RegionHarness.Spec spec =
        new RegionHarness.Spec(region, DATE_CHUNKS, List.of(batch), List.of());
    for (int threads : new int[] {1, 4}) {
      RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, threads);
      RegionHarness.Run generated = RegionHarness.run(spec, TestStages.bind(compiled), threads);
      assertNotNull(scalar.failure(), threads + " workers");
      assertNotNull(generated.failure(), threads + " workers");
      ExpressionEvaluationException expected =
          assertInstanceOf(ExpressionEvaluationException.class, scalar.failure().getCause());
      ExpressionEvaluationException actual =
          assertInstanceOf(ExpressionEvaluationException.class, generated.failure().getCause());
      assertEquals(expected.row(), actual.row(), threads + " workers");
      assertEquals(expected.getMessage(), actual.getMessage(), threads + " workers");
      assertEquals(expected.source(), actual.source(), threads + " workers");
      assertEquals(
          scalar.failure().operatorId(), generated.failure().operatorId(), threads + " workers");
    }
  }

  /** {@code DATE(a) < DATE(flat)}: the unflat conversion is numbered before the flat prelude. */
  private static ExpressionStageRegion unflatThenFlatDates() {
    return region(
        Set.of(1),
        filter(
            1,
            call(
                "LESS_THAN",
                call("DATE", ref(LogicalTypeId.STRING, 0, 0)),
                call("DATE", ref(LogicalTypeId.STRING, 1, 0))),
            0));
  }

  @Test
  void aFlatFalliblePreludeDoesNotWinOverALowerUnflatNode() {
    for (SelectionForm form : SelectionForm.values()) {
      assertSameFirstError(
          unflatThenFlatDates(), twoDateBatch(300, new int[] {9}, new int[0], form, true));
    }
  }

  @Test
  void aFlatFalliblePreludeFailsAtItsOwnRowWhenItIsTheOnlyFailure() {
    for (SelectionForm form : SelectionForm.values()) {
      assertSameFirstError(
          unflatThenFlatDates(), twoDateBatch(300, new int[0], new int[0], form, true));
    }
  }

  /** {@code name(DATE(a) <op> d, DATE(b) < d)} as one filter over chunk 0. */
  private static ExpressionStageRegion shortCircuit(String name, String leftComparison) {
    return region(
        Set.of(1),
        filter(
            1,
            call(
                name,
                call(
                    leftComparison,
                    call("DATE", ref(LogicalTypeId.STRING, 0, 0)),
                    ref(LogicalTypeId.DATE, 0, 2)),
                call(
                    "LESS_THAN",
                    call("DATE", ref(LogicalTypeId.STRING, 0, 1)),
                    ref(LogicalTypeId.DATE, 0, 2))),
            0));
  }

  @Test
  void aDecidingLeftOperandShieldsTheFallibleRightOperandOfAFusedAndOrOr() {
    // Every valid date lies after the DATE column, so DATE(a) < d is false and DATE(a) > d true:
    // AND and OR decide every row by the left operand, and the bad right dates are never parsed.
    for (SelectionForm form : SelectionForm.values()) {
      for (String[] shape : new String[][] {{"AND", "LESS_THAN"}, {"OR", "GREATER_THAN"}}) {
        ExpressionStageRegion region = shortCircuit(shape[0], shape[1]);
        RegionHarness.Spec spec =
            new RegionHarness.Spec(
                region,
                DATE_CHUNKS,
                List.of(twoDateBatch(300, new int[0], new int[] {2, 9}, form, false)),
                List.of());
        RegionCompilation compiled = TestStages.compile(region);
        for (int threads : new int[] {1, 4}) {
          RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, threads);
          RegionHarness.Run generated = RegionHarness.run(spec, TestStages.bind(compiled), threads);
          assertNull(scalar.failure(), () -> shape[0] + " " + form + ": " + scalar.failure());
          assertNull(generated.failure(), () -> shape[0] + " " + form + ": " + generated.failure());
          assertEquals(scalar.snapshots(), generated.snapshots(), shape[0] + " " + form);
        }
      }
    }
  }

  @Test
  void anUndecidingLeftOperandLetsTheFusedRightOperandFailAtItsLowestNeededRow() {
    // DATE(a) > d is true wherever a parses, so AND needs its right operand at every row; the
    // left fails at row 9, the right at rows 2 and 5, and the right's row 2 is the first error.
    for (SelectionForm form : SelectionForm.values()) {
      assertSameFirstError(
          shortCircuit("AND", "GREATER_THAN"),
          twoDateBatch(300, new int[] {9}, new int[] {2, 5}, form, false));
    }
  }

  @Test
  void aFallibleFlatLeftOperandIsGeneratedAndFailsAtItsOwnRow() {
    ExpressionStageRegion region =
        region(
            Set.of(1),
            filter(
                1,
                call(
                    "AND",
                    call(
                        "LESS_THAN",
                        call("DATE", ref(LogicalTypeId.STRING, 1, 0)),
                        ref(LogicalTypeId.DATE, 0, 2)),
                    call(
                        "LESS_THAN",
                        call("DATE", ref(LogicalTypeId.STRING, 0, 0)),
                        ref(LogicalTypeId.DATE, 0, 2))),
                0));
    for (SelectionForm form : SelectionForm.values()) {
      // The flat conversion fails, and the left operand runs over every row of the AND.
      assertSameFirstError(region, twoDateBatch(300, new int[] {9}, new int[0], form, true));
      // A null flat date leaves every row undecided, so the right operand fails at row 9.
      assertSameFirstError(region, twoDateBatch(300, new int[] {9}, new int[0], form, false));
    }
  }

  @Test
  void aFallibleFlatRightOperandStaysScalarAndIsSkippedWhereTheLeftDecides() {
    // A flat node runs once per batch in a generated stage, outside the rows that need it.
    ExpressionStageRegion region =
        region(
            Set.of(1),
            filter(
                1,
                call(
                    "AND",
                    call(
                        "LESS_THAN",
                        call("DATE", ref(LogicalTypeId.STRING, 0, 0)),
                        ref(LogicalTypeId.DATE, 0, 2)),
                    call(
                        "LESS_THAN",
                        call("DATE", ref(LogicalTypeId.STRING, 1, 0)),
                        ref(LogicalTypeId.DATE, 0, 2))),
                0));
    AssertionError notGenerated =
        org.junit.jupiter.api.Assertions.assertThrows(
            AssertionError.class, () -> TestStages.compile(region));
    org.junit.jupiter.api.Assertions.assertTrue(
        notGenerated.getMessage().contains("CASE branch can fail outside the rows it produces"),
        notGenerated.getMessage());
    for (SelectionForm form : SelectionForm.values()) {
      RegionHarness.Spec decided =
          new RegionHarness.Spec(
              region,
              DATE_CHUNKS,
              List.of(twoDateBatch(300, new int[0], new int[0], form, true)),
              List.of());
      assertNull(RegionHarness.run(decided, StageBindings.NONE, 1).failure(), form.name());
    }
  }

  @Test
  void theEarlierFallibleNodeWinsOverAnEarlierRow() {
    // TO_DATE(a) fails only at row 9, TO_DATE(b) only at row 2; the left node is evaluated and
    // numbered first, so its row 9 error is the scalar first error.
    ExpressionStageRegion region =
        region(
            Set.of(1),
            filter(
                1,
                call(
                    "AND",
                    call(
                        "LESS_THAN",
                        call("DATE", ref(LogicalTypeId.STRING, 0, 0)),
                        ref(LogicalTypeId.DATE, 0, 2)),
                    call(
                        "LESS_THAN",
                        call("DATE", ref(LogicalTypeId.STRING, 0, 1)),
                        ref(LogicalTypeId.DATE, 0, 2))),
                0));
    for (SelectionForm form : SelectionForm.values()) {
      assertSameFirstError(region, twoDateBatch(300, new int[] {9}, new int[] {2}, form, false));
    }
  }

  @Test
  void aPredicateFailingAtOneRowRaisesEvenWhenItIsFalseEverywhereElse() {
    ExpressionStageRegion region =
        region(
            Set.of(1),
            filter(
                1,
                call(
                    "GREATER_THAN",
                    call("DATE", ref(LogicalTypeId.STRING, 0, 0)),
                    literal(LogicalTypeId.DATE, 10_000)),
                0));
    for (SelectionForm form : SelectionForm.values()) {
      assertSameFirstError(region, twoDateBatch(300, new int[] {5}, new int[0], form, false));
    }
  }

  @Test
  void aProjectionReportsItsLowestFailingRow() {
    ExpressionStageRegion region =
        region(
            Set.of(1),
            projection(1, computed(call("DATE", ref(LogicalTypeId.STRING, 0, 0)), 0, 3, false)));
    for (SelectionForm form : SelectionForm.values()) {
      assertSameFirstError(region, twoDateBatch(300, new int[] {4, 7}, new int[0], form, false));
    }
  }

  @Test
  void aFailedBatchPublishesNoSelectionAndNoProjectedRows() {
    ExpressionStageRegion region =
        region(
            projection(
                1,
                computed(
                    call(
                        "GREATER_THAN",
                        ref(LogicalTypeId.INT64, 0, 0),
                        literal(LogicalTypeId.INT64, 10L)),
                    0,
                    6,
                    false)),
            filter(
                2,
                call(
                    "GREATER_THAN",
                    ref(LogicalTypeId.INT64, 0, 0),
                    literal(LogicalTypeId.INT64, -5L)),
                0),
            filter(
                3,
                call(
                    "GREATER_THAN",
                    ref(LogicalTypeId.DATE, 0, 2),
                    call("DATE", ref(LogicalTypeId.STRING, 0, 1))),
                0));
    RegionCompilation compiled = TestStages.compile(region);
    RegionHarness.Spec spec =
        new RegionHarness.Spec(
            region,
            GeneratedRegionStateTest.CHUNKS,
            List.of(dateBatch(SelectionForm.BITMASK, new int[] {201})),
            List.of());
    try (RegionHarness.Bench bench = RegionHarness.bench(spec, 0);
        GeneratedRegionState state =
            new GeneratedRegionState(compiled.stage, bench.worker(), bench.input(), true)) {
      SelectionVector before = bench.worker().chunk(0).state().selection();
      assertEquals(SelectionForm.BITMASK, before.form());
      long selectedBefore = before.selectedCount();
      QueryExecutionException failure =
          assertThrows(QueryExecutionException.class, state::getNextTuple);
      assertInstanceOf(ExpressionEvaluationException.class, failure.getCause());
      assertEquals(3, failure.operatorId());
      SelectionVector after = bench.worker().chunk(0).state().selection();
      assertEquals(SelectionForm.BITMASK, after.form(), "the run's refinement is unpublished");
      assertEquals(selectedBefore, after.selectedCount());
      assertEquals(0, bench.worker().chunk(0).vector(6).count(), "no projected row is visible");
    }
  }

  @Test
  void aCancelledExecutionEvaluatesNoFurtherBatchAndLeaksNothing() {
    ExpressionStageRegion region = GeneratedRegionStateTest.mixedRegion();
    RegionCompilation compiled = TestStages.compile(region);
    RegionHarness.Spec spec =
        new RegionHarness.Spec(
            region,
            GeneratedRegionStateTest.CHUNKS,
            GeneratedRegionStateTest.batches(3, 40),
            List.of(new DataPos(0, 6)));
    for (int threads : new int[] {1, 4}) {
      RegionHarness.Run run = RegionHarness.run(spec, TestStages.bind(compiled), threads, 5);
      assertNotNull(run.failure());
      assertEquals(QueryExecutionException.CANCELLED, run.failure().diagnosticId());
      long evaluated = run.profile().get(QueryProfile.Metric.GENERATED_BATCHES, 1);
      // Batches 0 to 5, plus at most one in flight on each other worker: the harness hands out a
      // later batch only once the flag is raised, so a worker that checked the flag before it
      // rose holds one batch at most, however the threads are scheduled.
      assertTrue(evaluated <= 5 + threads, evaluated + " batches after cancelling at batch 5");
      if (threads == 1) {
        RegionHarness.Run scalar = RegionHarness.run(spec, StageBindings.NONE, 1, 5);
        assertEquals(
            scalar.profile().get(QueryProfile.Metric.SCALAR_ROWS, 1),
            run.profile().get(QueryProfile.Metric.SCALAR_ROWS, 1),
            "one worker evaluates exactly the rows the scalar operators evaluate before stopping");
      }
      assertEquals(0, run.outstandingBytes());
      assertEquals(0, run.outstandingLeases());
    }
  }

  /**
   * Garbage under null: null rows whose data bytes hold adversarial values give the results of
   * plain nulls, generated and scalar alike.
   */
  @Test
  void valuesUnderNullRowsDoNotInfluenceAnyResult() {
    ExpressionStageRegion region = GeneratedRegionStateTest.mixedRegion();
    List<DataPos> watched = List.of(new DataPos(0, 6), new DataPos(0, 7));
    List<RegionHarness.Batch> plain = GeneratedRegionStateTest.batches(41, 24);
    RegionHarness.Spec nulls =
        new RegionHarness.Spec(region, GeneratedRegionStateTest.CHUNKS, plain, watched);
    List<String> expected = RegionHarness.run(nulls, StageBindings.NONE, 1).snapshots();
    StageBindings bindings = TestStages.bind(TestStages.compile(region));
    for (int variant = 0; variant < 2; variant++) {
      RegionHarness.Spec garbage =
          new RegionHarness.Spec(
              region,
              GeneratedRegionStateTest.CHUNKS,
              withGarbage(plain, GeneratedRegionStateTest.CHUNKS, variant),
              watched);
      assertEquals(expected, RegionHarness.run(garbage, StageBindings.NONE, 1).snapshots());
      assertEquals(
          expected,
          RegionHarness.run(garbage, bindings, 1).snapshots(),
          "garbage variant " + variant);
    }
  }

  /** {@code batches} with every input null replaced by a null over an adversarial value. */
  private static List<RegionHarness.Batch> withGarbage(
      List<RegionHarness.Batch> batches, List<RegionHarness.ChunkSpec> chunks, int variant) {
    List<RegionHarness.Batch> result = new ArrayList<>();
    for (RegionHarness.Batch batch : batches) {
      List<RegionHarness.ChunkBatch> chunkBatches = new ArrayList<>();
      for (int c = 0; c < batch.chunks().size(); c++) {
        RegionHarness.ChunkBatch chunk = batch.chunks().get(c);
        RegionHarness.ChunkSpec spec = chunks.get(c);
        Object[][] values = new Object[chunk.values().length][];
        for (int slot = 0; slot < values.length; slot++) {
          values[slot] = chunk.values()[slot].clone();
          if (spec.outputSlots().contains(slot)) {
            continue;
          }
          for (int row = 0; row < values[slot].length; row++) {
            if (values[slot][row] == null) {
              values[slot][row] =
                  new RegionHarness.NullOver(garbage(spec.types().get(slot), variant, row));
            }
          }
        }
        chunkBatches.add(
            new RegionHarness.ChunkBatch(
                chunk.rows(),
                chunk.base(),
                chunk.form(),
                chunk.positions(),
                chunk.flatPosition(),
                values));
      }
      result.add(new RegionHarness.Batch(chunkBatches));
    }
    return result;
  }

  private static Object garbage(LogicalTypeId type, int variant, int row) {
    boolean first = (variant + row) % 2 == 0;
    return switch (type) {
      case INT64 -> first ? Long.MAX_VALUE : 101L;
      case DATE -> first ? Integer.MAX_VALUE : 0;
      case BOOL -> first;
      case STRING -> first ? "Jamaica" : "a";
      case INTERNAL_ID -> first ? new long[] {0, 0} : new long[] {2, 39};
      default -> throw new IllegalArgumentException(type.name());
    };
  }
}
