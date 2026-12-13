package io.github.semyonsinchenko.ladybug4j.expression;

import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.call;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.literal;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.ref;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import org.junit.jupiter.api.Test;

class SelectTest {

  /** Row values: true at 1, 4, 6; false at 0, 3, 7; null at 2, 5. */
  private static final Long[] VALUES = {1L, 9L, null, 0L, 8L, null, 7L, 2L};

  private static final ExpressionDescription GREATER_THAN_FIVE =
      call("GREATER_THAN", ref(LogicalTypeId.INT64, 0, 0), literal(LogicalTypeId.INT64, 5L));

  @Test
  void nullAndFalseRowsAreDroppedInOrderAndTheFormIsKept() {
    for (SelectionForm form : SelectionForm.values()) {
      try (Batch batch = batchOf(VALUES)) {
        int[] positions = form == SelectionForm.ALL ? range(8) : new int[] {0, 1, 2, 4, 5, 6, 7};
        batch.select(0, form, positions, 8);
        DataChunk chunk = batch.chunk(0);
        ExpressionEvaluator filter = batch.evaluator(GREATER_THAN_FIVE);
        assertTrue(filter.select(chunk));
        SelectionVector refined = chunk.state().selection();
        assertEquals(
            form == SelectionForm.BITMASK ? SelectionForm.BITMASK : SelectionForm.INDEXED,
            refined.form());
        assertArrayEquals(new int[] {1, 4, 6}, TestVectors.positions(refined), form + "");
        assertEquals(3, chunk.rowCount());
        // Refinement is a selection over the same row domain; no vector data moved.
        assertEquals(9L, chunk.vector(0).getLong(1));
      }
    }
  }

  /**
   * Kernel-emitter scenario "One-pass filter loop": the generated {@code INT64} less-than kernel
   * over an unflat column and a flat constant writes the survivors in the pass that computes them,
   * so no Boolean result vector is written, and a 2048-row batch with a sliced tail agrees with the
   * rows.
   */
  @Test
  void aComparisonFilterWritesTheSurvivorsWithoutABooleanVector() {
    Long[] values = new Long[2048];
    for (int i = 0; i < values.length; i++) {
      values[i] = i % 17 == 0 ? null : (long) ((i * 7919) % 101);
    }
    for (int rows : new int[] {0, 1, 63, 2047}) {
      try (Batch batch = batchOf(values)) {
        batch.chunk(0).selectAll(rows);
        ExpressionEvaluator filter =
            batch.evaluator(
                call(
                    "LESS_THAN",
                    ref(LogicalTypeId.INT64, 0, 0),
                    literal(LogicalTypeId.INT64, 40L)));
        boolean any = filter.select(batch.chunk(0));
        int[] expected =
            java.util.stream.IntStream.range(0, rows)
                .filter(i -> values[i] != null && values[i] < 40)
                .toArray();
        assertEquals(expected.length > 0, any);
        assertArrayEquals(expected, TestVectors.positions(batch.chunk(0).state().selection()));
        assertEquals(0, filter.resultVector().count(), "no Boolean result vector is published");
      }
    }
  }

  @Test
  void aFilterThatKeepsNothingEmptiesTheSelectionAndReportsIt() {
    try (Batch batch = batchOf(VALUES)) {
      batch.chunk(0).selectAll(8);
      ExpressionEvaluator filter =
          batch.evaluator(
              call(
                  "GREATER_THAN",
                  ref(LogicalTypeId.INT64, 0, 0),
                  literal(LogicalTypeId.INT64, 50L)));
      assertFalse(filter.select(batch.chunk(0)));
      assertEquals(0, batch.chunk(0).state().selection().selectedCount());
      // An empty selection evaluates again without reading any row.
      assertFalse(filter.select(batch.chunk(0)));
    }
  }

  @Test
  void aFlatFilterReportsItsTruthAndLeavesTheSelectionAlone() {
    try (Batch batch = batchOf(VALUES)) {
      DataChunk chunk = batch.chunk(0);
      chunk.setFlatSingleValue(1);
      SelectionVector before = chunk.state().selection();
      ExpressionEvaluator filter = batch.evaluator(GREATER_THAN_FIVE);
      assertTrue(filter.isResultFlat());
      assertTrue(filter.select(chunk));
      assertSame(before, chunk.state().selection());
      assertArrayEquals(new int[] {1}, TestVectors.positions(chunk.state().selection()));
      chunk.setFlatSingleValue(2);
      assertFalse(filter.select(chunk));
    }
  }

  @Test
  void aChunkThatDoesNotOwnTheRowDomainIsRejected() {
    try (Batch batch = batchOf(VALUES)) {
      int other = batch.addChunk(8);
      batch.chunk(0).selectAll(8);
      ExpressionEvaluator filter = batch.evaluator(GREATER_THAN_FIVE);
      IllegalStateException failure =
          assertThrows(IllegalStateException.class, () -> filter.select(batch.chunk(other)));
      assertTrue(failure.getMessage().contains("planner invariant"), failure.getMessage());
    }
  }

  @Test
  void theSelectionIsUnchangedAfterAnEvaluationError() {
    for (SelectionForm form : SelectionForm.values()) {
      try (Batch batch = new Batch()) {
        int chunk = batch.addChunk(4);
        batch.add(
            chunk,
            TestVectors.strings(
                batch.chunk(chunk).state(),
                batch.governor,
                batch.scope,
                "2020-01-01",
                "2020-01-02",
                "bad",
                "2020-01-03"));
        int[] positions = form == SelectionForm.ALL ? range(4) : new int[] {0, 2, 3};
        batch.select(chunk, form, positions, 4);
        SelectionVector before = batch.chunk(chunk).state().selection();
        ExpressionEvaluator filter =
            batch.evaluator(
                call(
                    "GREATER_THAN",
                    call("TO_DATE", ref(LogicalTypeId.STRING, chunk, 0)),
                    literal(LogicalTypeId.DATE, 18262)));
        assertThrows(ExpressionEvaluationException.class, () -> filter.select(batch.chunk(chunk)));
        SelectionVector after = batch.chunk(chunk).state().selection();
        assertSame(before, after);
        assertEquals(form, after.form());
        assertArrayEquals(positions, TestVectors.positions(after));
      }
    }
  }

  private static Batch batchOf(Long[] values) {
    Batch batch = new Batch();
    int chunk = batch.addChunk(values.length);
    batch.add(
        chunk, TestVectors.int64(batch.chunk(chunk).state(), batch.governor, batch.scope, values));
    return batch;
  }

  private static int[] range(int count) {
    int[] out = new int[count];
    for (int i = 0; i < count; i++) {
      out[i] = i;
    }
    return out;
  }
}
