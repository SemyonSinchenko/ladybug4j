package io.github.semyonsinchenko.ladybug4j.expression;

import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.call;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.ref;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.string;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Random;
import java.util.function.IntPredicate;
import org.junit.jupiter.api.Test;

/**
 * Change 135.18: the generated kernels' per-row loops read their operands through per-batch local
 * copies of the operands' segments and bases, read each string's offsets once, read internal IDs
 * from their struct-of-arrays components, and write fixed-width results through the output's local
 * segment. Strings with nulls and out-of-line values, internal IDs, a fallible {@code INT64 +} with
 * nulls, and an {@code INT128 +} are evaluated over windows at misaligned bases, with a tail that
 * is not a whole word, under every selection form, in result and filter modes, against
 * hand-computed values.
 */
class PerRowOperandLoopsTest {

  private static final int BUFFER_ROWS = 200;

  @Test
  void perRowLoopsReadSlicedOperandsUnderEverySelectionForm() {
    Random random = new Random(13518);
    String[] strings = new String[BUFFER_ROWS];
    long[] tableIds = new long[BUFFER_ROWS];
    long[] offsets = new long[BUFFER_ROWS];
    long[] otherOffsets = new long[BUFFER_ROWS];
    Long[] left = new Long[BUFFER_ROWS];
    Long[] right = new Long[BUFFER_ROWS];
    long[] wideLow = new long[BUFFER_ROWS];
    long[] wideHigh = new long[BUFFER_ROWS];
    boolean[] wideNull = new boolean[BUFFER_ROWS];
    for (int i = 0; i < BUFFER_ROWS; i++) {
      strings[i] =
          i % 5 == 2
              ? null
              : switch (random.nextInt(4)) {
                case 0 -> "key";
                case 1 -> "a monkey well past twelve bytes";
                case 2 -> "";
                default -> "v" + random.nextInt(100);
              };
      tableIds[i] = random.nextInt(2);
      offsets[i] = random.nextInt(20);
      otherOffsets[i] = random.nextBoolean() ? offsets[i] : random.nextInt(20);
      left[i] = i % 7 == 1 ? null : (long) random.nextInt(1_000_000);
      right[i] = i % 11 == 4 ? null : (long) random.nextInt(1_000_000);
      wideLow[i] = random.nextLong();
      wideHigh[i] = random.nextInt(-5, 5);
      wideNull[i] = i % 9 == 6;
    }
    int checked = 0;
    for (int base : new int[] {0, 3, 64, 71}) {
      int rows = BUFFER_ROWS - base;
      for (SelectionForm form : SelectionForm.values()) {
        int[] positions = positions(form, rows);
        try (Batch batch = new Batch()) {
          int chunk = batch.addChunk(BUFFER_ROWS);
          var state = batch.chunk(chunk).state();
          List<ValueVector> vectors = new ArrayList<>();
          vectors.add(TestVectors.strings(state, batch.governor, batch.scope, strings));
          vectors.add(TestVectors.ids(state, batch.governor, batch.scope, tableIds, offsets));
          vectors.add(TestVectors.ids(state, batch.governor, batch.scope, tableIds, otherOffsets));
          vectors.add(TestVectors.int64(state, batch.governor, batch.scope, left));
          vectors.add(TestVectors.int64(state, batch.governor, batch.scope, right));
          ValueVector wide =
              ValueVector.allocate(
                  VectorLayout.fixedWidth(16, true),
                  BUFFER_ROWS,
                  state,
                  batch.governor,
                  batch.scope);
          for (int i = 0; i < BUFFER_ROWS; i++) {
            if (wideNull[i]) {
              wide.setNull(i);
            } else {
              wide.setInt128(i, wideLow[i], wideHigh[i]);
            }
          }
          vectors.add(wide);
          for (ValueVector vector : vectors) {
            // Every input is the window [base, BUFFER_ROWS) of its buffers.
            vector.setBaseAndCount(base, rows);
            batch.add(chunk, vector);
          }
          String where = "base " + base + " " + form;
          IntPredicate equalsKey = r -> "key".equals(strings[r]);
          IntPredicate containsEy = r -> strings[r].contains("ey");
          IntPredicate idsEqual = r -> offsets[r] == otherOffsets[r];
          List<ExpressionDescription> filters =
              List.of(
                  call("EQUALS", ref(LogicalTypeId.STRING, chunk, 0), string("key")),
                  call("CONTAINS", ref(LogicalTypeId.STRING, chunk, 0), string("ey")),
                  call(
                      "EQUALS",
                      ref(LogicalTypeId.INTERNAL_ID, chunk, 1),
                      ref(LogicalTypeId.INTERNAL_ID, chunk, 2)));
          List<IntPredicate> expected = List.of(equalsKey, containsEy, idsEqual);
          boolean[] stringNulls = stringNulls(strings);
          List<boolean[]> nulls = List.of(stringNulls, stringNulls, new boolean[0]);
          for (int f = 0; f < filters.size(); f++) {
            batch.select(chunk, form, positions, rows);
            ExpressionEvaluator evaluator = batch.evaluator(filters.get(f));
            evaluator.evaluate();
            List<Integer> survivors = new ArrayList<>();
            for (int position : positions) {
              int r = base + position;
              boolean isNull = nulls.get(f).length > 0 && nulls.get(f)[r];
              Boolean value = isNull ? null : expected.get(f).test(r);
              assertEquals(
                  value,
                  truth(evaluator.resultVector(), position),
                  where + " filter " + f + " row " + position);
              if (Boolean.TRUE.equals(value)) {
                survivors.add(position);
              }
              checked++;
            }
            // Filter mode: the same kernel writes the survivors in the pass that computes them.
            batch.select(chunk, form, positions, rows);
            ExpressionEvaluator filter = batch.evaluator(filters.get(f));
            filter.select(batch.chunk(chunk));
            assertArrayEquals(
                survivors.stream().mapToInt(Integer::intValue).toArray(),
                TestVectors.positions(batch.chunk(chunk).state().selection()),
                where + " survivors " + f);
          }
          batch.select(chunk, form, positions, rows);
          ExpressionEvaluator sum =
              batch.evaluator(
                  call(
                      "+", ref(LogicalTypeId.INT64, chunk, 3), ref(LogicalTypeId.INT64, chunk, 4)));
          sum.evaluate();
          ExpressionEvaluator wideSum =
              batch.evaluator(
                  call(
                      "+",
                      ref(LogicalTypeId.INT128, chunk, 5),
                      ref(LogicalTypeId.INT128, chunk, 5)));
          wideSum.evaluate();
          for (int position : positions) {
            int r = base + position;
            ValueVector out = sum.resultVector();
            if (left[r] == null || right[r] == null) {
              assertEquals(true, out.isNull(position), where + " + null row " + position);
            } else {
              assertEquals(false, out.isNull(position), where + " + row " + position);
              assertEquals(left[r] + right[r], out.getLong(position), where + " + row " + position);
            }
            ValueVector wideOut = wideSum.resultVector();
            if (wideNull[r]) {
              assertEquals(true, wideOut.isNull(position), where + " wide null row " + position);
            } else {
              BigInteger value =
                  BigInteger.valueOf(wideHigh[r])
                      .shiftLeft(64)
                      .add(new BigInteger(Long.toUnsignedString(wideLow[r])))
                      .shiftLeft(1);
              assertEquals(
                  value,
                  BigInteger.valueOf(wideOut.view().int128High(position))
                      .shiftLeft(64)
                      .add(
                          new BigInteger(
                              Long.toUnsignedString(wideOut.view().int128Low(position)))),
                  where + " wide row " + position);
            }
            checked += 2;
          }
        }
      }
    }
    assertEquals(true, checked > 5000, "checked " + checked);
  }

  /** All rows, or a sparse ascending subset that keeps the window's last row. */
  private static int[] positions(SelectionForm form, int rows) {
    List<Integer> positions = new ArrayList<>();
    for (int i = 0; i < rows; i++) {
      if (form == SelectionForm.ALL || i % 3 != 1 || i == rows - 1) {
        positions.add(i);
      }
    }
    return positions.stream().mapToInt(Integer::intValue).toArray();
  }

  private static boolean[] stringNulls(String[] strings) {
    boolean[] nulls = new boolean[strings.length];
    for (int i = 0; i < strings.length; i++) {
      nulls[i] = strings[i] == null;
    }
    return nulls;
  }

  private static Boolean truth(ValueVector result, int position) {
    return result.isNull(position) ? null : result.getBoolean(position);
  }
}
