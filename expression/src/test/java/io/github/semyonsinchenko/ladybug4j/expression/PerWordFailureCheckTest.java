package io.github.semyonsinchenko.ladybug4j.expression;

import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.call;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.literal;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.ref;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import java.util.ArrayList;
import java.util.List;
import java.util.function.IntPredicate;
import java.util.stream.IntStream;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * The dense loops of throw-free fallible kernels, which evaluate every lane of a word and check the
 * error sink once per word: a failure on a null or unselected lane, whose bytes are arbitrary, is
 * discarded, and a failure on a selected valid lane raises the error the per-row loops raise (the
 * {@code INDEXED} form, which runs only per-row loops, is the reference), at the same row and in
 * the same order. Row counts are not a multiple of 64.
 */
class PerWordFailureCheckTest {

  private static final int ROWS = 300;

  /** Overflows when added to, subtracted from (as the left operand of a negative) or multiplied. */
  private static final long GARBAGE = Long.MAX_VALUE;

  private static Long value(int row) {
    return row % 5 == 2 ? null : (long) (row * 37 % 1009) - 500;
  }

  /** Every row for an {@code ALL} selection; otherwise two rows of three. */
  private static IntPredicate selectedRows(SelectionForm form) {
    return form == SelectionForm.ALL ? row -> true : row -> row % 3 != 1;
  }

  @ParameterizedTest
  @CsvSource({
    "ADD, ALL",
    "ADD, BITMASK",
    "SUBTRACT, ALL",
    "SUBTRACT, BITMASK",
    "MULTIPLY, ALL",
    "MULTIPLY, BITMASK"
  })
  void failuresOnNullAndUnselectedLanesAreDiscarded(String operation, SelectionForm form) {
    List<Long> dense = evaluate(operation, form, -1, false, false);
    List<Long> perRow = evaluate(operation, form, -1, false, true);
    assertEquals(perRow, dense);
    int nulls = 0;
    for (Long result : dense) {
      nulls += result == null ? 1 : 0;
    }
    assertTrue(nulls > 0, "the batch holds null rows");
  }

  @ParameterizedTest
  @CsvSource({
    "ADD, ALL",
    "ADD, BITMASK",
    "MULTIPLY, ALL",
    "MULTIPLY, BITMASK",
    "SUBTRACT, BITMASK"
  })
  void aConstantOperandOverflowsOnlyOnGarbageLanes(String operation, SelectionForm form) {
    assertEquals(
        evaluate(operation, form, -1, true, true), evaluate(operation, form, -1, true, false));
  }

  @ParameterizedTest
  @CsvSource({
    // A real failure after garbage failures in the same word and in earlier words.
    "ADD, ALL, 200",
    "ADD, BITMASK, 200",
    "MULTIPLY, ALL, 131",
    "MULTIPLY, BITMASK, 131",
    // The first row of a word, and the last row of the batch.
    "ADD, BITMASK, 192",
    "SUBTRACT, ALL, 299"
  })
  void aRealFailureRaisesThePerRowError(String operation, SelectionForm form, int failing) {
    ExpressionEvaluationException dense =
        assertThrows(
            ExpressionEvaluationException.class,
            () -> evaluate(operation, form, failing, false, false));
    ExpressionEvaluationException perRow =
        assertThrows(
            ExpressionEvaluationException.class,
            () -> evaluate(operation, form, failing, false, true));
    assertEquals(perRow.getMessage(), dense.getMessage());
    assertTrue(dense.getMessage().contains(Long.toString(GARBAGE)), dense.getMessage());
  }

  /**
   * Evaluates {@code operation} over a column and a second column (or the constant 7) with garbage
   * in every null and unselected lane, and the overflowing pair at row {@code failing} when it is
   * non-negative; returns the selected rows' results. The rows {@code form} selects are evaluated
   * in {@code form}, or for {@code perRow} as an {@code INDEXED} selection of the same rows.
   */
  private static List<Long> evaluate(
      String operation, SelectionForm form, int failing, boolean constant, boolean perRow) {
    Long[] left =
        IntStream.range(0, ROWS).mapToObj(PerWordFailureCheckTest::value).toArray(Long[]::new);
    Long[] right =
        IntStream.range(0, ROWS).mapToObj(row -> value((row * 7 + 3) % ROWS)).toArray(Long[]::new);
    IntPredicate selected = selectedRows(form);
    if (failing >= 0) {
      left[failing] = GARBAGE;
      right[failing] = operation.equals("SUBTRACT") ? -GARBAGE : GARBAGE;
    }
    int[] positions = IntStream.range(0, ROWS).filter(selected).toArray();
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(ROWS);
      ValueVector l =
          TestVectors.int64(batch.chunk(chunk).state(), batch.governor, batch.scope, left);
      ValueVector r =
          TestVectors.int64(batch.chunk(chunk).state(), batch.governor, batch.scope, right);
      for (int row = 0; row < ROWS; row++) {
        boolean garbage = !selected.test(row) || left[row] == null || right[row] == null;
        if (garbage && row != failing) {
          if (!selected.test(row) || left[row] == null) {
            write(l.view(), row, GARBAGE);
          }
          if (!selected.test(row) || right[row] == null) {
            write(r.view(), row, operation.equals("SUBTRACT") ? -GARBAGE : GARBAGE);
          }
        }
      }
      batch.add(chunk, l);
      batch.add(chunk, r);
      batch.select(chunk, perRow ? SelectionForm.INDEXED : form, positions, ROWS);
      ExpressionEvaluator evaluator =
          batch.evaluator(
              call(
                  switch (operation) {
                    case "ADD" -> "+";
                    case "SUBTRACT" -> "-";
                    default -> "*";
                  },
                  ref(LogicalTypeId.INT64, chunk, 0),
                  constant
                      ? literal(LogicalTypeId.INT64, 7L)
                      : ref(LogicalTypeId.INT64, chunk, 1)));
      evaluator.evaluate();
      ValueVector result = evaluator.resultVector();
      List<Long> results = new ArrayList<>();
      for (int position : positions) {
        results.add(result.isNull(position) ? null : result.getLong(position));
      }
      return results;
    }
  }

  private static void write(VectorView view, int row, long value) {
    view.data().set(NativeLayouts.LE_LONG, (view.base() + row) << 3, value);
  }
}
