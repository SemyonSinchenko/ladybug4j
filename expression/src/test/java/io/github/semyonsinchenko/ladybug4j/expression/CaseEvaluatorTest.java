package io.github.semyonsinchenko.ladybug4j.expression;

import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.call;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.literal;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.ref;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.string;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.junit.jupiter.api.Test;

/** The CASE evaluator: first match, selective branches, error order, types and selections. */
class CaseEvaluatorTest {

  private static final SourceRef SOURCE = new SourceRef(0, 4, 1, 0, "CASE");

  private static ExpressionDescription.Case caseOf(
      List<ExpressionDescription> whens,
      List<ExpressionDescription> thens,
      ExpressionDescription otherwise,
      LogicalType type) {
    return new ExpressionDescription.Case(whens, thens, otherwise, type, SOURCE);
  }

  private static ExpressionDescription int64(long value) {
    return literal(LogicalTypeId.INT64, value);
  }

  private static ExpressionDescription x(int chunk) {
    return ref(LogicalTypeId.INT64, chunk, 0);
  }

  private static String text(ValueVector vector, int row) {
    VectorView view = vector.view();
    if (!view.isValid(row)) {
      return null;
    }
    long start = view.utf8Start(row);
    byte[] bytes = new byte[(int) (view.utf8End(row) - start)];
    java.lang.foreign.MemorySegment.copy(
        view.data(), java.lang.foreign.ValueLayout.JAVA_BYTE, start, bytes, 0, bytes.length);
    return new String(bytes, StandardCharsets.UTF_8);
  }

  private static Long int64At(ValueVector vector, int row) {
    return vector.isNull(row) ? null : vector.getLong(row);
  }

  /** A chunk of {@code values} in the INT64 column 0, selected in {@code form}. */
  private static int chunk(Batch batch, Long[] values, SelectionForm form, int[] positions) {
    int chunk = batch.addChunk(values.length);
    batch.add(
        chunk, TestVectors.int64(batch.chunk(chunk).state(), batch.governor, batch.scope, values));
    batch.select(chunk, form, positions, values.length);
    return chunk;
  }

  private static int[] every(int rows) {
    return java.util.stream.IntStream.range(0, rows).toArray();
  }

  @Test
  void firstMatchWins() {
    Long[] values = {3L, -2L, -9L, null};
    for (SelectionForm form : SelectionForm.values()) {
      try (Batch batch = new Batch()) {
        int chunk = chunk(batch, values, form, every(4));
        ExpressionEvaluator evaluator =
            batch.evaluator(
                caseOf(
                    List.of(
                        call("GREATER_THAN", x(chunk), int64(0)),
                        call("GREATER_THAN", x(chunk), int64(-5))),
                    List.of(string("pos"), string("small")),
                    string("neg"),
                    LogicalType.STRING));
        evaluator.evaluate();
        assertFalse(evaluator.isResultFlat());
        assertEquals("pos", text(evaluator.resultVector(), 0), form.name());
        assertEquals("small", text(evaluator.resultVector(), 1), form.name());
        assertEquals("neg", text(evaluator.resultVector(), 2), form.name());
        assertEquals("neg", text(evaluator.resultVector(), 3), form.name());
      }
    }
  }

  /** Native bounds no alternative count; each string branch copies from its own source slot. */
  @Test
  void aStringCaseWithManyAlternativesTakesEachBranchValue() {
    Long[] values = {0L, 150L, 199L, 250L};
    try (Batch batch = new Batch()) {
      int chunk = chunk(batch, values, SelectionForm.ALL, null);
      List<ExpressionDescription> whens = new java.util.ArrayList<>();
      List<ExpressionDescription> thens = new java.util.ArrayList<>();
      for (int i = 0; i < 200; i++) {
        whens.add(call("EQUALS", x(chunk), int64(i)));
        thens.add(string("v" + i));
      }
      ExpressionEvaluator evaluator =
          batch.evaluator(caseOf(whens, thens, string("else"), LogicalType.STRING));
      evaluator.evaluate();
      assertEquals("v0", text(evaluator.resultVector(), 0));
      assertEquals("v150", text(evaluator.resultVector(), 1));
      assertEquals("v199", text(evaluator.resultVector(), 2));
      assertEquals("else", text(evaluator.resultVector(), 3));
    }
  }

  @Test
  void guardedDivisionNeverDividesByZero() {
    Long[] values = {1L, 0L, 5L};
    for (SelectionForm form : SelectionForm.values()) {
      try (Batch batch = new Batch()) {
        int chunk = chunk(batch, values, form, every(3));
        ExpressionEvaluator evaluator =
            batch.evaluator(
                caseOf(
                    List.of(call("EQUALS", x(chunk), int64(0))),
                    List.of(int64(0)),
                    call("/", int64(10), x(chunk)),
                    LogicalType.INT64));
        evaluator.evaluate();
        assertEquals(10L, int64At(evaluator.resultVector(), 0));
        assertEquals(0L, int64At(evaluator.resultVector(), 1));
        assertEquals(2L, int64At(evaluator.resultVector(), 2));
      }
    }
  }

  @Test
  void missingElseIsNull() {
    try (Batch batch = new Batch()) {
      int chunk = chunk(batch, new Long[] {1L, -1L}, SelectionForm.ALL, null);
      ExpressionEvaluator evaluator =
          batch.evaluator(
              caseOf(
                  List.of(call("GREATER_THAN", x(chunk), int64(0))),
                  List.of(int64(7)),
                  literal(LogicalTypeId.INT64, null),
                  LogicalType.INT64));
      evaluator.evaluate();
      assertEquals(7L, int64At(evaluator.resultVector(), 0));
      assertNull(int64At(evaluator.resultVector(), 1));
    }
  }

  @Test
  void caseAsAFilterKeepsOnlyTrueRowsInOrder() {
    Long[] values = {5L, -1L, 0L, 2L, null, -3L, 9L};
    for (SelectionForm form : SelectionForm.values()) {
      try (Batch batch = new Batch()) {
        int chunk = chunk(batch, values, form, every(values.length));
        ExpressionEvaluator filter =
            batch.evaluator(
                caseOf(
                    List.of(
                        call("GREATER_THAN", x(chunk), int64(0)),
                        call("LESS_THAN", x(chunk), int64(0))),
                    List.of(literal(LogicalTypeId.BOOL, true), literal(LogicalTypeId.BOOL, null)),
                    literal(LogicalTypeId.BOOL, false),
                    LogicalType.BOOL));
        assertTrue(filter.select(batch.chunk(chunk)));
        assertArrayEquals(
            new int[] {0, 3, 6},
            TestVectors.positions(batch.chunk(chunk).state().selection()),
            form.name());
      }
    }
  }

  /**
   * The first alternative's THEN fails at row 9; the ELSE would fail at row 2. The row reference
   * evaluates the THEN's rows before the ELSE's, so row 9 is reported (change 135.15, design D2).
   */
  @Test
  void anEarlierBranchWinsOverAnEarlierRow() {
    Long[] values = new Long[12];
    for (int i = 0; i < values.length; i++) {
      values[i] = (long) i + 1;
    }
    values[9] = 0L;
    values[2] = -2L;
    assertFirstError(values, 9, "Runtime exception: Divide by zero.");
    // Without the zero divisor the ELSE's overflow at row 2 is the first error.
    values[9] = 10L;
    assertFirstError(
        values, 2, "Overflow exception: Value -2 * 9223372036854775807 is not within INT64 range.");
  }

  private static void assertFirstError(Long[] values, int row, String message) {
    try (Batch batch = new Batch()) {
      int chunk = chunk(batch, values, SelectionForm.ALL, null);
      // WHEN x >= 0: THEN 10 / x fails where x = 0 (row 9); ELSE x * 9223372036854775807 fails at
      // row 2, the only negative row.
      ExpressionEvaluator evaluator =
          batch.evaluator(
              caseOf(
                  List.of(call("GREATER_THAN_EQUALS", x(chunk), int64(0))),
                  List.of(call("/", int64(10), x(chunk))),
                  call("*", x(chunk), int64(Long.MAX_VALUE)),
                  LogicalType.INT64));
      ExpressionEvaluationException failure =
          assertThrows(ExpressionEvaluationException.class, evaluator::evaluate);
      assertEquals(row, failure.row());
      assertEquals(message, failure.nativeMessage());
      SelectionVector selection = batch.chunk(chunk).state().selection();
      assertEquals(SelectionForm.ALL, selection.form());
      assertEquals(values.length, selection.selectedCount());
    }
  }

  @Test
  void aBranchFailingOnlyOnRowsItDoesNotProduceRaisesNothing() {
    Long[] values = {0L, 4L, 0L};
    try (Batch batch = new Batch()) {
      int chunk = chunk(batch, values, SelectionForm.ALL, null);
      ExpressionEvaluator evaluator =
          batch.evaluator(
              caseOf(
                  List.of(call("NOT_EQUALS", x(chunk), int64(0))),
                  List.of(call("/", int64(8), x(chunk))),
                  int64(-1),
                  LogicalType.INT64));
      evaluator.evaluate();
      assertEquals(-1L, int64At(evaluator.resultVector(), 0));
      assertEquals(2L, int64At(evaluator.resultVector(), 1));
      assertEquals(-1L, int64At(evaluator.resultVector(), 2));
    }
  }

  @Test
  void aFlatConditionSelectsAnUnflatBranchForEveryRow() {
    Long[] values = {4L, null, 6L};
    try (Batch batch = new Batch()) {
      int chunk = chunk(batch, values, SelectionForm.ALL, null);
      ExpressionEvaluator evaluator =
          batch.evaluator(
              caseOf(
                  List.of(literal(LogicalTypeId.BOOL, true)),
                  List.of(x(chunk)),
                  int64(0),
                  LogicalType.INT64));
      evaluator.evaluate();
      assertFalse(evaluator.isResultFlat());
      assertEquals(4L, int64At(evaluator.resultVector(), 0));
      assertNull(int64At(evaluator.resultVector(), 1));
      assertEquals(6L, int64At(evaluator.resultVector(), 2));
    }
  }

  @Test
  void onlyFlatInputsGiveAFlatResult() {
    try (Batch batch = new Batch()) {
      ExpressionEvaluator evaluator =
          batch.evaluator(
              caseOf(
                  List.of(literal(LogicalTypeId.BOOL, false), literal(LogicalTypeId.BOOL, null)),
                  List.of(int64(1), call("/", int64(1), int64(0))),
                  int64(3),
                  LogicalType.INT64));
      evaluator.evaluate();
      assertTrue(evaluator.isResultFlat());
      assertEquals(3L, evaluator.resultVector().getLong(0));
    }
  }

  @Test
  void resultTypesAreCopiedWithNullsFromEveryBranch() {
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(4);
      var state = batch.chunk(chunk).state();
      batch.add(chunk, TestVectors.int64(state, batch.governor, batch.scope, 1L, -1L, null, 2L));
      batch.add(
          chunk, TestVectors.bools(state, batch.governor, batch.scope, true, null, false, null));
      batch.add(chunk, TestVectors.int32(state, batch.governor, batch.scope, 10, 11, null, 13));
      batch.add(
          chunk, TestVectors.strings(state, batch.governor, batch.scope, "a", null, "ccc", "dd"));
      batch.add(
          chunk,
          TestVectors.ids(
              state,
              batch.governor,
              batch.scope,
              new long[] {1, 2, 3, 4},
              new long[] {5, 6, 7, 8}));
      batch.chunk(chunk).selectAll(4);
      ExpressionDescription positive = call("GREATER_THAN", x(chunk), int64(0));
      // Rows 0 and 3 take the column, rows 1 and 2 the ELSE: a null literal for row 2's type, or
      // the column again for STRING so both branches carry strings from different vectors.
      ExpressionEvaluator bools =
          batch.evaluator(
              caseOf(
                  List.of(positive),
                  List.of(ref(LogicalTypeId.BOOL, chunk, 1)),
                  literal(LogicalTypeId.BOOL, false),
                  LogicalType.BOOL));
      ExpressionEvaluator dates =
          batch.evaluator(
              caseOf(
                  List.of(positive),
                  List.of(ref(LogicalTypeId.DATE, chunk, 2)),
                  literal(LogicalTypeId.DATE, null),
                  LogicalType.DATE));
      ExpressionEvaluator strings =
          batch.evaluator(
              caseOf(
                  List.of(positive),
                  List.of(string("then")),
                  ref(LogicalTypeId.STRING, chunk, 3),
                  LogicalType.STRING));
      ExpressionEvaluator ids =
          batch.evaluator(
              caseOf(
                  List.of(positive),
                  List.of(ref(LogicalTypeId.INTERNAL_ID, chunk, 4)),
                  literal(LogicalTypeId.INTERNAL_ID, null),
                  LogicalType.INTERNAL_ID));
      for (ExpressionEvaluator evaluator : List.of(bools, dates, strings, ids)) {
        evaluator.evaluate();
      }
      assertTrue(bools.resultVector().getBoolean(0));
      assertFalse(bools.resultVector().getBoolean(1));
      assertFalse(bools.resultVector().getBoolean(2));
      assertTrue(bools.resultVector().isNull(3));
      assertEquals(10, dates.resultVector().getInt(0));
      assertTrue(dates.resultVector().isNull(1));
      assertTrue(dates.resultVector().isNull(2));
      assertEquals(13, dates.resultVector().getInt(3));
      assertEquals("then", text(strings.resultVector(), 0));
      assertNull(text(strings.resultVector(), 1));
      assertEquals("ccc", text(strings.resultVector(), 2));
      assertEquals("then", text(strings.resultVector(), 3));
      VectorView idView = ids.resultVector().view();
      assertEquals(1, idView.tableIdAt(0));
      assertEquals(5, idView.offsetAt(0));
      assertTrue(ids.resultVector().isNull(1));
      assertEquals(4, idView.tableIdAt(3));
      assertEquals(8, idView.offsetAt(3));
    }
  }

  @Test
  void theOriginalSelectionIsRestoredBesideAnotherProjection() {
    Long[] values = {1L, 0L, 3L, 0L, 5L, 6L};
    for (SelectionForm form : SelectionForm.values()) {
      try (Batch batch = new Batch()) {
        int[] positions = {0, 1, 2, 4, 5};
        int chunk = chunk(batch, values, form, positions);
        SelectionVector before = batch.chunk(chunk).state().selection();
        int[] beforePositions = TestVectors.positions(before);
        ExpressionEvaluator guarded =
            batch.evaluator(
                caseOf(
                    List.of(call("EQUALS", x(chunk), int64(0))),
                    List.of(int64(0)),
                    call("/", int64(30), x(chunk)),
                    LogicalType.INT64));
        ExpressionEvaluator sibling = batch.evaluator(call("+", x(chunk), int64(1)));
        guarded.evaluate();
        sibling.evaluate();
        assertSame(before, batch.chunk(chunk).state().selection(), form.name());
        assertArrayEquals(beforePositions, TestVectors.positions(before), form.name());
        for (int position : positions) {
          assertEquals(values[position] + 1, int64At(sibling.resultVector(), position));
        }
        assertEquals(10L, int64At(guarded.resultVector(), 2));
        assertEquals(0L, int64At(guarded.resultVector(), 1));
        // A failing CASE restores the selection too.
        ExpressionEvaluator failing =
            batch.evaluator(
                caseOf(
                    List.of(call("EQUALS", x(chunk), int64(0))),
                    List.of(call("/", int64(1), x(chunk))),
                    int64(0),
                    LogicalType.INT64));
        assertThrows(ExpressionEvaluationException.class, failing::evaluate);
        assertSame(before, batch.chunk(chunk).state().selection(), form.name());
        assertArrayEquals(beforePositions, TestVectors.positions(before), form.name());
      }
    }
  }

  @Test
  void nestedCaseSeesOnlyItsBranchRows() {
    Long[] values = {0L, 2L, -4L, 0L};
    try (Batch batch = new Batch()) {
      int chunk = chunk(batch, values, SelectionForm.ALL, null);
      // CASE WHEN x <> 0 THEN CASE WHEN x > 0 THEN 10 / x ELSE -(10 / x) END ELSE 0 END
      ExpressionDescription inner =
          caseOf(
              List.of(call("GREATER_THAN", x(chunk), int64(0))),
              List.of(call("/", int64(10), x(chunk))),
              call("NEGATE", call("/", int64(10), x(chunk))),
              LogicalType.INT64);
      ExpressionEvaluator evaluator =
          batch.evaluator(
              caseOf(
                  List.of(call("NOT_EQUALS", x(chunk), int64(0))),
                  List.of(inner),
                  int64(0),
                  LogicalType.INT64));
      evaluator.evaluate();
      assertEquals(0L, int64At(evaluator.resultVector(), 0));
      assertEquals(5L, int64At(evaluator.resultVector(), 1));
      assertEquals(2L, int64At(evaluator.resultVector(), 2));
      assertEquals(0L, int64At(evaluator.resultVector(), 3));
    }
  }
}
