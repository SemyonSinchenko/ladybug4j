package io.github.semyonsinchenko.ladybug4j.expression;

import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.call;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.ref;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.function.kernel.ArithmeticFlavor;
import io.github.semyonsinchenko.ladybug4j.function.kernel.VectorArithmetic;
import java.util.ArrayList;
import java.util.List;
import java.util.SplittableRandom;
import java.util.function.IntPredicate;
import java.util.stream.IntStream;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;

/**
 * The vector arithmetic flavor of the interpreter's dense loops, forced on in this module's test
 * JVM whatever the host's species width, agrees with the per-row loops (an {@code INDEXED}
 * selection of the same rows, which never runs the flavor): values bit for bit, validity, and the
 * first error. Batches have sliced bases, tails, every null rate from none to all, and garbage
 * values that overflow in null and unselected lanes.
 */
class VectorArithmeticFlavorTest {

  private static final int ROWS = 1_000;

  @Test
  void theFlavorIsOnInThisTestJvm() {
    assertTrue(ArithmeticFlavor.VECTOR, "the test task sets " + VectorArithmetic.FORCE_PROPERTY);
  }

  @ParameterizedTest
  @CsvSource({
    "INT64, +, ALL, 0, 0",
    "INT64, +, BITMASK, 10, 3",
    "INT64, +, ALL, 100, 0",
    "INT64, -, ALL, 10, 5",
    "INT64, -, BITMASK, 0, 0",
    "INT64, *, ALL, 0, 1",
    "INT64, *, ALL, 10, 0",
    "INT64, *, BITMASK, 10, 7",
    "DOUBLE, +, ALL, 0, 0",
    "DOUBLE, +, BITMASK, 10, 3",
    "DOUBLE, -, ALL, 10, 1",
    "DOUBLE, -, BITMASK, 100, 0",
    "DOUBLE, *, ALL, 10, 0",
    "DOUBLE, *, BITMASK, 0, 6"
  })
  void denseResultsMatchThePerRowLoops(
      LogicalTypeId type, String operator, SelectionForm form, int nullPercent, int base) {
    Long[][] columns = columns(type, form, nullPercent, base, -1, operator);
    assertEquals(
        evaluate(type, operator, SelectionForm.INDEXED, form, columns, base),
        evaluate(type, operator, form, form, columns, base));
  }

  @ParameterizedTest
  @CsvSource({
    "+, ALL, 700, 0",
    "+, BITMASK, 641, 3",
    "-, ALL, 999, 0",
    "*, ALL, 131, 5",
    "*, BITMASK, 900, 0"
  })
  void aRealOverflowAfterGarbageLanesRaisesThePerRowError(
      String operator, SelectionForm form, int failing, int base) {
    Long[][] columns = columns(LogicalTypeId.INT64, form, 10, base, failing, operator);
    ExpressionEvaluationException dense =
        assertThrows(
            ExpressionEvaluationException.class,
            () -> evaluate(LogicalTypeId.INT64, operator, form, form, columns, base));
    ExpressionEvaluationException perRow =
        assertThrows(
            ExpressionEvaluationException.class,
            () ->
                evaluate(
                    LogicalTypeId.INT64, operator, SelectionForm.INDEXED, form, columns, base));
    assertEquals(perRow.getMessage(), dense.getMessage());
  }

  /** Every row for {@code ALL}; otherwise about two rows of three. */
  private static IntPredicate selectedRows(SelectionForm form) {
    return form == SelectionForm.ALL ? row -> true : row -> row % 3 != 1;
  }

  /**
   * Two columns of {@code base + ROWS} raw 64-bit values (a {@code DOUBLE}'s bits), null with the
   * given rate among the logical rows, with overflowing garbage in the rows before the base and in
   * every row {@code form} skips; row {@code failing}, when non-negative, holds a real overflow.
   * Null rows get the same garbage under their validity bit when evaluated.
   */
  private static Long[][] columns(
      LogicalTypeId type,
      SelectionForm form,
      int nullPercent,
      int base,
      int failing,
      String operator) {
    SplittableRandom random = new SplittableRandom(81L * nullPercent + base + failing);
    Long[][] columns = new Long[2][base + ROWS];
    for (int column = 0; column < 2; column++) {
      for (int at = 0; at < base + ROWS; at++) {
        int row = at - base;
        if (row < 0 || (!selectedRows(form).test(row) && row != failing)) {
          columns[column][at] = garbage(type, operator, column);
        } else if (random.nextInt(100) < nullPercent) {
          columns[column][at] = null;
        } else {
          columns[column][at] = value(type, random);
        }
      }
    }
    if (failing >= 0) {
      columns[0][base + failing] = garbage(type, operator, 0);
      columns[1][base + failing] = garbage(type, operator, 1);
    }
    return columns;
  }

  /** A value that overflows {@code INT64} with the other column's garbage. */
  private static long garbage(LogicalTypeId type, String operator, int column) {
    long value = type == LogicalTypeId.INT64 ? Long.MAX_VALUE : Double.doubleToRawLongBits(1e308);
    return column == 1 && operator.equals("-") ? -value : value;
  }

  private static long value(LogicalTypeId type, SplittableRandom random) {
    if (type == LogicalTypeId.INT64) {
      return random.nextInt(4) == 0
          ? random.nextLong(-3_000_000_000L, 3_000_000_000L)
          : random.nextLong(-1_000_000, 1_000_000);
    }
    double value =
        switch (random.nextInt(12)) {
          case 0 -> Double.NaN;
          case 1 -> Double.POSITIVE_INFINITY;
          case 2 -> -0.0;
          default -> (random.nextDouble() - 0.5) * 1e6;
        };
    return Double.doubleToRawLongBits(value);
  }

  /**
   * Evaluates {@code left operator right} in {@code form} over the logical rows {@code rowsOf}
   * selects and returns their raw results, or null for a null result.
   */
  private static List<Long> evaluate(
      LogicalTypeId type,
      String operator,
      SelectionForm form,
      SelectionForm rowsOf,
      Long[][] columns,
      int base) {
    int[] positions = IntStream.range(0, ROWS).filter(selectedRows(rowsOf)).toArray();
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(base + ROWS);
      for (int column = 0; column < 2; column++) {
        ValueVector vector =
            TestVectors.integers(
                batch.chunk(chunk).state(), batch.governor, batch.scope, 8, columns[column]);
        vector.setBaseAndCount(base, ROWS);
        for (int row = 0; row < ROWS; row++) {
          if (columns[column][base + row] == null) {
            vector
                .view()
                .data()
                .set(
                    NativeLayouts.LE_LONG,
                    (long) (base + row) << 3,
                    garbage(type, operator, column));
          }
        }
        batch.add(chunk, vector);
      }
      batch.select(chunk, form, positions, ROWS);
      ExpressionEvaluator evaluator =
          batch.evaluator(call(operator, ref(type, chunk, 0), ref(type, chunk, 1)));
      evaluator.evaluate();
      ValueVector result = evaluator.resultVector();
      List<Long> results = new ArrayList<>();
      for (int position : positions) {
        results.add(
            result.isNull(position)
                ? null
                : type == LogicalTypeId.INT64
                    ? result.getLong(position)
                    : Double.doubleToRawLongBits(result.getDouble(position)));
      }
      return results;
    }
  }
}
