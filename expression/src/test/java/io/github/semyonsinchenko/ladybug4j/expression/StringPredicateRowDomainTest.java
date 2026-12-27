package io.github.semyonsinchenko.ladybug4j.expression;

import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.call;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.ref;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.string;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunkState;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.Compaction;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * The `function/strings` row-domain requirements over the build-time string kernels that queries
 * run: position-preserving projections, selection-refining filters, explicit counted compaction,
 * sliced inputs, selection-form equivalence and cancellation between batches.
 */
class StringPredicateRowDomainTest {

  @Test
  void sparseBitmaskProjectionWritesAtTheSelectedRows() {
    int rows = Limits.DEFAULT_VECTOR_CAPACITY;
    String[] values = new String[rows];
    for (int i = 0; i < rows; i++) values[i] = i == 700 ? "zzz" : "a" + i;
    values[2047] = null;
    for (String operator : List.of("EQUALS", "CONTAINS")) {
      try (Batch batch = new Batch()) {
        int chunk = batch.addChunk(rows);
        batch.add(chunk, strings(batch, chunk, values));
        batch.select(chunk, SelectionForm.BITMASK, new int[] {3, 700, 2047}, rows);
        SelectionVector selection = batch.chunk(chunk).state().selection();
        ExpressionEvaluator evaluator =
            batch.evaluator(call(operator, ref(LogicalTypeId.STRING, chunk, 0), string("a3")));
        evaluator.evaluate();
        ValueVector out = evaluator.resultVector();
        assertSame(selection, out.state().selection(), "the output keeps the input selection");
        assertTrue(out.getBoolean(3), operator);
        assertFalse(out.isNull(700), operator);
        assertFalse(out.getBoolean(700), operator);
        assertTrue(out.isNull(2047), "a null input row yields a null output row");
        assertEquals(0, batch.governor.metrics().snapshot().compactions());
      }
    }
  }

  @Test
  void everySelectionFormGivesTheSameRowsInTheInputDomain() {
    String[] values = {"xa", "alpha", "beta", null, "alphabet", "b"};
    int[] selected = {1, 2, 3, 4, 5};
    List<Boolean[]> results = new ArrayList<>();
    for (SelectionForm form : SelectionForm.values()) {
      try (Batch batch = new Batch()) {
        int chunk = batch.addChunk(values.length);
        batch.add(chunk, strings(batch, chunk, values));
        batch.select(chunk, form, selected, values.length);
        ExpressionEvaluator evaluator =
            batch.evaluator(call("CONTAINS", ref(LogicalTypeId.STRING, chunk, 0), string("alpha")));
        evaluator.evaluate();
        Boolean[] truths = new Boolean[values.length];
        ValueVector result = evaluator.resultVector();
        for (int row : selected) truths[row] = result.isNull(row) ? null : result.getBoolean(row);
        results.add(truths);
      }
    }
    Boolean[] expected = {null, true, false, null, true, false};
    for (Boolean[] truths : results) assertArrayEquals(expected, truths);
  }

  @Test
  void containsFilterRefinesAnIndexedSelectionInPlace() {
    String[] values = {"xa", "b", "ab", "c", "aa", "d", null, "a"};
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(values.length);
      batch.add(chunk, strings(batch, chunk, values));
      batch.select(chunk, SelectionForm.INDEXED, new int[] {0, 1, 2, 4, 6, 7}, values.length);
      DataChunk input = batch.chunk(chunk);
      long dataAddress = input.vector(0).dataSnapshot().address();
      ExpressionEvaluator filter =
          batch.evaluator(call("CONTAINS", ref(LogicalTypeId.STRING, chunk, 0), string("a")));
      assertTrue(filter.select(input));
      SelectionVector refined = input.state().selection();
      assertEquals(SelectionForm.INDEXED, refined.form());
      assertArrayEquals(new int[] {0, 2, 4, 7}, TestVectors.positions(refined));
      assertEquals(4, input.rowCount());
      assertEquals(dataAddress, input.vector(0).dataSnapshot().address(), "no column bytes moved");
      assertEquals(0, batch.governor.metrics().snapshot().compactions());
    }
  }

  @Test
  void equalsFilterRefinesABitmaskSelectionInAscendingOrder() {
    int rows = 130;
    String[] values = new String[rows];
    for (int i = 0; i < rows; i++) values[i] = i % 4 == 0 ? "hit" : "miss" + i;
    values[64] = null;
    int[] selected = {0, 3, 4, 8, 63, 64, 65, 68, 128, 129};
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(rows);
      batch.add(chunk, strings(batch, chunk, values));
      batch.select(chunk, SelectionForm.BITMASK, selected, rows);
      DataChunk input = batch.chunk(chunk);
      ExpressionEvaluator filter =
          batch.evaluator(call("EQUALS", ref(LogicalTypeId.STRING, chunk, 0), string("hit")));
      assertTrue(filter.select(input));
      assertArrayEquals(
          new int[] {0, 4, 8, 68, 128}, TestVectors.positions(input.state().selection()));
      assertEquals(0, batch.governor.metrics().snapshot().compactions());
    }
  }

  @Test
  void aFilterOverAllNullOrEmptySelectionsKeepsNothing() {
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(4);
      batch.add(chunk, strings(batch, chunk, null, null, null, null));
      DataChunk input = batch.chunk(chunk);
      input.selectAll(4);
      ExpressionEvaluator filter =
          batch.evaluator(call("EQUALS", ref(LogicalTypeId.STRING, chunk, 0), string("alpha")));
      assertFalse(filter.select(input));
      assertEquals(0, input.state().selection().selectedCount());
      assertFalse(filter.select(input), "an empty selection keeps nothing");
      assertEquals(0, input.state().selection().selectedCount());
    }
  }

  @Test
  void aSlicedInputUsesItsTranslatedOffsets() {
    for (String operator : List.of("EQUALS", "CONTAINS")) {
      try (Batch batch = new Batch()) {
        int chunk = batch.addChunk(4);
        ValueVector values = strings(batch, chunk, "skip", "alpha", "bet", "skip");
        values.setBaseAndCount(1, 2);
        batch.add(chunk, values);
        batch.chunk(chunk).selectAll(2);
        ExpressionEvaluator evaluator =
            batch.evaluator(call(operator, ref(LogicalTypeId.STRING, chunk, 0), string("alpha")));
        evaluator.evaluate();
        assertTrue(evaluator.resultVector().getBoolean(0), operator);
        assertFalse(evaluator.resultVector().getBoolean(1), operator);
      }
    }
  }

  @Test
  void explicitCompactionOfAStringPredicateIsCounted() {
    String[] values = {"has-a", "none", "x", "has-a", "none", "x", null, "has-a"};
    int[] selected = {1, 3, 4, 6, 7};
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(values.length);
      batch.add(chunk, strings(batch, chunk, values));
      batch.select(chunk, SelectionForm.BITMASK, selected, values.length);
      SelectionVector selection = batch.chunk(chunk).state().selection();
      ExpressionEvaluator evaluator =
          batch.evaluator(call("CONTAINS", ref(LogicalTypeId.STRING, chunk, 0), string("a")));
      evaluator.evaluate();
      ValueVector sparse = evaluator.resultVector();
      assertEquals(0, batch.governor.metrics().snapshot().compactions(), "kernels never compact");
      try (ValueVector dense =
          ValueVector.allocate(
              VectorLayout.booleanLayout(true),
              values.length,
              DataChunkState.create(values.length, batch.governor, batch.scope),
              batch.governor,
              batch.scope)) {
        assertEquals(5, Compaction.compact(sparse, selection, dense, batch.governor.metrics()));
        MemoryMetrics.Snapshot snapshot = batch.governor.metrics().snapshot();
        assertEquals(1, snapshot.compactions());
        assertEquals(5, snapshot.compactedRows());
        for (int i = 0; i < selected.length; i++) {
          assertEquals(sparse.isNull(selected[i]), dense.isNull(i));
          if (!dense.isNull(i)) assertEquals(sparse.getBoolean(selected[i]), dense.getBoolean(i));
        }
        assertTrue(dense.isNull(3), "row 6 was null");
      }
      try (ValueVector compacted =
          ValueVector.allocate(
              VectorLayout.utf8(true),
              values.length,
              DataChunkState.create(values.length, batch.governor, batch.scope),
              batch.governor,
              batch.scope)) {
        Compaction.compact(
            batch.chunk(chunk).vector(0), selection, compacted, batch.governor.metrics());
        assertEquals(2, batch.governor.metrics().snapshot().compactions());
        assertEquals(
            "has-a",
            new String(
                compacted.utf8Bytes(1).toArray(ValueLayout.JAVA_BYTE), StandardCharsets.UTF_8));
        assertTrue(compacted.isNull(3));
      }
    }
  }

  @Test
  void aCancelledLoopStopsBetweenStringBatches() {
    int rows = 64;
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(rows);
      String[] values = new String[rows];
      for (int i = 0; i < rows; i++) values[i] = i % 3 == 0 ? "alpha" : "beta";
      batch.add(chunk, strings(batch, chunk, values));
      DataChunk input = batch.chunk(chunk);
      ExpressionEvaluator evaluator =
          batch.evaluator(call("CONTAINS", ref(LogicalTypeId.STRING, chunk, 0), string("lph")));
      int evaluated = 0;
      for (int round = 0; round < 10; round++) {
        if (evaluated >= 3) {
          break;
        }
        input.selectAll(rows);
        evaluator.evaluate();
        evaluated++;
        for (int row = 0; row < rows; row++) {
          assertEquals(row % 3 == 0, evaluator.resultVector().getBoolean(row));
        }
      }
      assertEquals(3, evaluated);
    }
  }

  private static ValueVector strings(Batch batch, int chunk, String... values) {
    return TestVectors.strings(batch.chunk(chunk).state(), batch.governor, batch.scope, values);
  }
}
