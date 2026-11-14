package io.github.semyonsinchenko.ladybug4j.expression;

import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.call;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.literal;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.ref;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.Validity;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import java.lang.foreign.Arena;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

/**
 * The dense loops' readable-bitmap rule (change 124.11, design D1): a batch whose bitmaps are
 * padded through its last row runs a dense loop with padded word loads and stores, and a batch over
 * a foreign bitmap without padding runs the per-row loops; row counts are not a multiple of 64.
 */
class KernelLoopShapeTest {

  private static final int ROWS = 100;

  @Test
  void onlyBitmapsPaddedThroughTheLastRowAdmitTheDenseLoop() {
    Long[] values =
        IntStream.range(0, ROWS).mapToObj(KernelLoopShapeTest::value).toArray(Long[]::new);
    try (Batch batch = new Batch();
        Arena arena = Arena.ofConfined()) {
      int chunk = batch.addChunk(ROWS);
      ValueVector vector =
          TestVectors.int64(batch.chunk(chunk).state(), batch.governor, batch.scope, values);
      batch.add(chunk, vector);
      batch.select(chunk, SelectionForm.ALL, null, ROWS);
      SelectionVector selection = batch.chunk(chunk).state().selection();
      ExpressionEvaluator child = batch.evaluator(ref(LogicalTypeId.INT64, chunk, 0));
      child.evaluate();
      Operand operand = new Operand(child, null);
      operand.bind(selection.lastPosition());
      Operand[] operands = {operand};
      assertTrue(KernelLoops.wordsReadable(operands, 0, selection, null, false), "owned");

      // A foreign bitmap of exactly the rows' bytes: the last word load would leave it.
      MemorySegment foreign = arena.allocate((ROWS + 7) / 8);
      foreign.copyFrom(operand.validity.asSlice(0, foreign.byteSize()));
      operand.validity = foreign;
      assertFalse(KernelLoops.wordsReadable(operands, 0, selection, null, false), "foreign");
      operand.mayHaveNulls = false;
      assertTrue(
          KernelLoops.wordsReadable(operands, 0, selection, null, false),
          "a validity the loop never loads does not matter");
      // As a Boolean operand its values bitmap is loaded too.
      operand.data = foreign;
      assertFalse(KernelLoops.wordsReadable(operands, 1, selection, null, false), "values");
    }
  }

  @ParameterizedTest
  @EnumSource(
      value = SelectionForm.class,
      names = {"ALL", "BITMASK"})
  void aDenseLoopStoresEveryValidityWordAndKeepsTheNullsOfItsOwnRows(SelectionForm form) {
    Long[] values =
        IntStream.range(0, ROWS).mapToObj(KernelLoopShapeTest::value).toArray(Long[]::new);
    int[] positions = IntStream.range(0, ROWS).filter(i -> i % 3 != 1).toArray();
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(ROWS);
      batch.add(
          chunk,
          TestVectors.int64(batch.chunk(chunk).state(), batch.governor, batch.scope, values));
      ExpressionEvaluator evaluator = evaluator(batch, chunk, form, positions);
      // Twice: the second batch reuses the output, whose validity the first one wrote.
      evaluator.evaluate();
      evaluator.evaluate();
      ValueVector result = evaluator.resultVector();
      for (int position : positions) {
        Boolean expected = values[position] == null ? null : values[position] < 50;
        assertEquals(expected, truth(result, position), "row " + position);
      }
      // Bits past the last row stay zero in the padded output.
      assertEquals(
          0L, Validity.loadWord(result.view().validity(), ROWS) & 0xFFL, "publication tail");
      assertEquals(0, result.view().validity().get(ValueLayout.JAVA_BYTE, (ROWS + 7) / 8 + 1));
    }
  }

  private static Boolean truth(ValueVector result, int position) {
    return result.isNull(position) ? null : result.getBoolean(position);
  }

  private static Long value(int row) {
    return row % 7 == 3 ? null : (long) (row * 37 % 101);
  }

  private static ExpressionEvaluator evaluator(
      Batch batch, int chunk, SelectionForm form, int[] positions) {
    batch.select(chunk, form, positions, ROWS);
    return batch.evaluator(
        call("LESS_THAN", ref(LogicalTypeId.INT64, chunk, 0), literal(LogicalTypeId.INT64, 50L)));
  }
}
