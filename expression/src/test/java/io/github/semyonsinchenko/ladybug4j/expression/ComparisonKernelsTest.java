package io.github.semyonsinchenko.ladybug4j.expression;

import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.call;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.literal;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.ref;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.string;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.function.testing.ExpressionCases;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

class ComparisonKernelsTest {

  private static final List<String> OPERATORS =
      List.of(
          "EQUALS",
          "NOT_EQUALS",
          "LESS_THAN",
          "LESS_THAN_EQUALS",
          "GREATER_THAN",
          "GREATER_THAN_EQUALS");

  @Test
  void everyComparisonEqualsTheNativeFixtureUnderEverySelectionForm() {
    Map<String, String[]> rows = new LinkedHashMap<>();
    for (String[] row : ExpressionCases.records("row")) {
      rows.put(row[0], row);
    }
    int checked = 0;
    for (LogicalTypeId type :
        List.of(
            LogicalTypeId.INT64, LogicalTypeId.DATE, LogicalTypeId.STRING, LogicalTypeId.BOOL)) {
      for (String operator : OPERATORS) {
        List<String[]> cases = new ArrayList<>();
        for (String[] record : ExpressionCases.records("compare")) {
          if (record[0].equals(type.name()) && record[1].equals(operator)) {
            cases.add(record);
          }
        }
        assertEquals(rows.size() * rows.size(), cases.size());
        int column = FixtureVectors.column(type);
        List<String> left = cases.stream().map(c -> rows.get(c[2])[column]).toList();
        List<String> right = cases.stream().map(c -> rows.get(c[3])[column]).toList();
        List<Boolean> expected = cases.stream().map(c -> ExpressionCases.truth(c[4])).toList();
        checked += checkEveryForm(type, operator, left, right, expected);
      }
    }
    assertTrue(checked > 4 * 6 * 81);
  }

  @Test
  void internalIdComparisonsEqualTheNativeFixture() {
    for (String operator : OPERATORS) {
      List<String[]> cases =
          ExpressionCases.records("compare-id").stream()
              .filter(c -> c[0].equals(operator))
              .toList();
      int rows = cases.size();
      try (Batch batch = new Batch()) {
        int chunk = batch.addChunk(rows);
        long[][] columns = new long[4][rows];
        for (int i = 0; i < rows; i++) {
          for (int c = 0; c < 4; c++) {
            columns[c][i] = Long.parseUnsignedLong(cases.get(i)[c + 1]);
          }
        }
        var state = batch.chunk(chunk).state();
        batch.add(
            chunk, TestVectors.ids(state, batch.governor, batch.scope, columns[0], columns[1]));
        batch.add(
            chunk, TestVectors.ids(state, batch.governor, batch.scope, columns[2], columns[3]));
        batch.chunk(chunk).selectAll(rows);
        ExpressionEvaluator evaluator =
            batch.evaluator(
                call(
                    operator,
                    ref(LogicalTypeId.INTERNAL_ID, chunk, 0),
                    ref(LogicalTypeId.INTERNAL_ID, chunk, 1)));
        evaluator.evaluate();
        for (int i = 0; i < rows; i++) {
          assertEquals(
              ExpressionCases.truth(cases.get(i)[5]),
              FixtureVectors.truth(evaluator.resultVector(), i),
              operator + " " + String.join(" ", cases.get(i)));
        }
      }
    }
  }

  /**
   * Native {@code internalID_t} compares {@code table_id_t} and {@code offset_t}, both {@code
   * uint64_t}: values with the top bit set order above small ones.
   */
  @Test
  void internalIdsOrderAsUnsignedAboveTheSignBit() {
    long[] leftTables = {-1L, 2L, 2L, Long.MIN_VALUE};
    long[] leftOffsets = {0L, Long.MIN_VALUE, 5L, 0L};
    long[] rightTables = {1L, 2L, 2L, Long.MAX_VALUE};
    long[] rightOffsets = {0L, 1L, 5L, -1L};
    Boolean[] lessThan = {false, false, false, false};
    Boolean[] greaterThan = {true, true, false, true};
    for (String operator : List.of("LESS_THAN", "GREATER_THAN")) {
      try (Batch batch = new Batch()) {
        int chunk = batch.addChunk(4);
        var state = batch.chunk(chunk).state();
        batch.add(
            chunk, TestVectors.ids(state, batch.governor, batch.scope, leftTables, leftOffsets));
        batch.add(
            chunk, TestVectors.ids(state, batch.governor, batch.scope, rightTables, rightOffsets));
        batch.chunk(chunk).selectAll(4);
        ExpressionEvaluator evaluator =
            batch.evaluator(
                call(
                    operator,
                    ref(LogicalTypeId.INTERNAL_ID, chunk, 0),
                    ref(LogicalTypeId.INTERNAL_ID, chunk, 1)));
        evaluator.evaluate();
        Boolean[] expected = operator.equals("LESS_THAN") ? lessThan : greaterThan;
        for (int row = 0; row < 4; row++) {
          assertEquals(
              expected[row], FixtureVectors.truth(evaluator.resultVector(), row), operator + row);
        }
      }
    }
  }

  @Test
  void aFlatLiteralIsComparedWithEverySelectedRow() {
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(6);
      batch.add(
          chunk,
          TestVectors.strings(
              batch.chunk(chunk).state(),
              batch.governor,
              batch.scope,
              "a",
              "ab",
              "",
              "é",
              null,
              "z"));
      batch.chunk(chunk).selectAll(6);
      ExpressionEvaluator lessThan =
          batch.evaluator(call("LESS_THAN", ref(LogicalTypeId.STRING, chunk, 0), string("ab")));
      lessThan.evaluate();
      ValueVector result = lessThan.resultVector();
      assertTrue(result.getBoolean(0));
      assertFalse(result.getBoolean(1));
      assertTrue(result.getBoolean(2));
      assertFalse(result.getBoolean(3));
      assertTrue(result.isNull(4));
      assertFalse(result.getBoolean(5));
      assertEquals(batch.chunk(chunk).state(), result.state());
      // The literal is the left operand here: the mirrored order.
      ExpressionEvaluator greaterThan =
          batch.evaluator(call("GREATER_THAN", string("ab"), ref(LogicalTypeId.STRING, chunk, 0)));
      greaterThan.evaluate();
      for (int row = 0; row < 6; row++) {
        assertEquals(
            FixtureVectors.truth(result, row),
            FixtureVectors.truth(greaterThan.resultVector(), row));
      }
    }
  }

  @Test
  void aFlatNullMakesEverySelectedRowNull() {
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(4);
      batch.add(
          chunk,
          TestVectors.int64(batch.chunk(chunk).state(), batch.governor, batch.scope, 1L, 2L, 3L));
      batch.chunk(chunk).selectAll(3);
      ExpressionEvaluator evaluator =
          batch.evaluator(
              call(
                  "EQUALS",
                  ref(LogicalTypeId.INT64, chunk, 0),
                  literal(LogicalTypeId.INT64, null)));
      evaluator.evaluate();
      for (int row = 0; row < 3; row++) {
        assertNull(FixtureVectors.truth(evaluator.resultVector(), row));
      }
    }
  }

  @Test
  void unselectedRowsWithCorruptOffsetsAreNeverRead() {
    for (SelectionForm form : List.of(SelectionForm.INDEXED, SelectionForm.BITMASK)) {
      try (Batch batch = new Batch()) {
        int chunk = batch.addChunk(6);
        ValueVector strings =
            TestVectors.strings(
                batch.chunk(chunk).state(),
                batch.governor,
                batch.scope,
                "a",
                "b",
                "x",
                "y",
                "b",
                "c");
        TestVectors.corruptOffsets(strings, 2);
        batch.add(chunk, strings);
        batch.select(chunk, form, new int[] {0, 1, 4, 5}, 6);
        ExpressionEvaluator evaluator =
            batch.evaluator(call("EQUALS", ref(LogicalTypeId.STRING, chunk, 0), string("b")));
        evaluator.evaluate();
        assertFalse(evaluator.resultVector().getBoolean(0));
        assertTrue(evaluator.resultVector().getBoolean(1));
        assertTrue(evaluator.resultVector().getBoolean(4));
        assertFalse(evaluator.resultVector().getBoolean(5));
      }
    }
  }

  @Test
  void aSelectedRowWithCorruptOffsetsFailsAndPublishesNothing() {
    for (SelectionForm form : SelectionForm.values()) {
      try (Batch batch = new Batch()) {
        int chunk = batch.addChunk(4);
        ValueVector strings =
            TestVectors.strings(
                batch.chunk(chunk).state(), batch.governor, batch.scope, "a", "b", "x", "y");
        TestVectors.corruptOffsets(strings, 2);
        batch.add(chunk, strings);
        batch.select(chunk, form, new int[] {0, 1, 2, 3}, 4);
        ExpressionEvaluator evaluator =
            batch.evaluator(call("EQUALS", ref(LogicalTypeId.STRING, chunk, 0), string("b")));
        IllegalStateException failure =
            assertThrows(IllegalStateException.class, evaluator::evaluate, form.toString());
        assertTrue(failure.getMessage().contains("of row 2"), failure.getMessage());
        assertEquals(0, evaluator.resultVector().count(), form.toString());
      }
    }
  }

  /** Evaluates the pairs under ALL, and under INDEXED and BITMASK selections of every third row. */
  private static int checkEveryForm(
      LogicalTypeId type,
      String operator,
      List<String> left,
      List<String> right,
      List<Boolean> expected) {
    int rows = left.size();
    int[] all = new int[rows];
    int[] thirds = new int[(rows + 2) / 3];
    for (int i = 0; i < rows; i++) {
      all[i] = i;
    }
    for (int i = 0; i < thirds.length; i++) {
      thirds[i] = 3 * i;
    }
    int checked = 0;
    for (SelectionForm form : SelectionForm.values()) {
      int[] positions = form == SelectionForm.ALL ? all : thirds;
      try (Batch batch = new Batch()) {
        int chunk = batch.addChunk(rows);
        FixtureVectors.add(batch, chunk, type, left);
        FixtureVectors.add(batch, chunk, type, right);
        batch.select(chunk, form, positions, rows);
        ExpressionEvaluator evaluator =
            batch.evaluator(call(operator, ref(type, chunk, 0), ref(type, chunk, 1)));
        evaluator.evaluate();
        for (int position : positions) {
          assertEquals(
              expected.get(position),
              FixtureVectors.truth(evaluator.resultVector(), position),
              type + " " + operator + " " + form + " pair " + position);
          checked++;
        }
      }
    }
    return checked;
  }
}
