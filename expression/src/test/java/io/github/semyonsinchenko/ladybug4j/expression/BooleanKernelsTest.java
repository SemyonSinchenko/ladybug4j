package io.github.semyonsinchenko.ladybug4j.expression;

import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.call;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.literal;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.ref;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionCursor;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.function.testing.ExpressionCases;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.Set;
import org.junit.jupiter.api.Test;

class BooleanKernelsTest {

  @Test
  void andFollowsTheNativeTruthTableForAllNineCombinations() {
    Map<String, String> bools = new LinkedHashMap<>();
    for (String[] row : ExpressionCases.records("row")) {
      bools.put(row[0], row[4]);
    }
    List<String[]> cases = ExpressionCases.records("and");
    List<String> left = cases.stream().map(c -> bools.get(c[0])).toList();
    List<String> right = cases.stream().map(c -> bools.get(c[1])).toList();
    Set<String> combinations = new HashSet<>();
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(cases.size());
      FixtureVectors.add(batch, chunk, LogicalTypeId.BOOL, left);
      FixtureVectors.add(batch, chunk, LogicalTypeId.BOOL, right);
      batch.chunk(chunk).selectAll(cases.size());
      ExpressionEvaluator and =
          batch.evaluator(
              call("AND", ref(LogicalTypeId.BOOL, chunk, 0), ref(LogicalTypeId.BOOL, chunk, 1)));
      and.evaluate();
      for (int i = 0; i < cases.size(); i++) {
        assertEquals(
            ExpressionCases.truth(cases.get(i)[2]),
            FixtureVectors.truth(and.resultVector(), i),
            String.join(" ", cases.get(i)));
        combinations.add(left.get(i) + "," + right.get(i));
      }
    }
    assertEquals(9, combinations.size());
  }

  @Test
  void orFollowsTheNativeTruthTableForAllNineCombinations() {
    Map<String, String> bools = new LinkedHashMap<>();
    for (String[] row : ExpressionCases.records("row")) {
      bools.put(row[0], row[4]);
    }
    List<String[]> cases = ExpressionCases.records("or");
    List<String> left = cases.stream().map(c -> bools.get(c[0])).toList();
    List<String> right = cases.stream().map(c -> bools.get(c[1])).toList();
    Set<String> combinations = new HashSet<>();
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(cases.size());
      FixtureVectors.add(batch, chunk, LogicalTypeId.BOOL, left);
      FixtureVectors.add(batch, chunk, LogicalTypeId.BOOL, right);
      batch.chunk(chunk).selectAll(cases.size());
      ExpressionEvaluator or =
          batch.evaluator(
              call("OR", ref(LogicalTypeId.BOOL, chunk, 0), ref(LogicalTypeId.BOOL, chunk, 1)));
      or.evaluate();
      for (int i = 0; i < cases.size(); i++) {
        assertEquals(
            ExpressionCases.truth(cases.get(i)[2]),
            FixtureVectors.truth(or.resultVector(), i),
            String.join(" ", cases.get(i)));
        combinations.add(left.get(i) + "," + right.get(i));
      }
    }
    assertEquals(9, combinations.size());
  }

  @Test
  void trueOrSkipsAFailingRightOperand() {
    // true OR (1 / 0 = 1): the true left decides the row, so the division is not evaluated there;
    // native evaluates both children and fails (change 135.15, D2).
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(2);
      var state = batch.chunk(chunk).state();
      batch.add(
          chunk, TestVectors.bools(state, batch.governor, batch.scope, new Boolean[] {true, null}));
      batch.add(chunk, TestVectors.int64(state, batch.governor, batch.scope, new Long[] {0L, 1L}));
      batch.chunk(chunk).selectAll(2);
      ExpressionEvaluator or =
          batch.evaluator(
              call(
                  "OR",
                  ref(LogicalTypeId.BOOL, chunk, 0),
                  call(
                      "EQUALS",
                      call(
                          "/",
                          literal(LogicalTypeId.INT64, 1L),
                          ref(LogicalTypeId.INT64, chunk, 1)),
                      literal(LogicalTypeId.INT64, 1L))));
      or.evaluate();
      assertEquals(true, FixtureVectors.truth(or.resultVector(), 0));
      assertEquals(true, FixtureVectors.truth(or.resultVector(), 1));
    }
  }

  @Test
  void andEvaluatesItsFallibleRightOperandOnTrueAndNullRowsInEverySelectionForm() {
    // Left false at rows 1 and 2, null at row 3, true at rows 0, 4 and 5; the right fails to
    // convert a date at rows 1, 3 and 5, so the first needed failure is row 3.
    Boolean[] left = {true, false, false, null, true, true};
    String[] dates = {"2020-01-01", "bad-1", "2020-01-02", "bad-3", "2020-01-03", "bad-5"};
    for (SelectionForm form : SelectionForm.values()) {
      try (Batch batch = new Batch()) {
        int chunk = batch.addChunk(left.length);
        var state = batch.chunk(chunk).state();
        batch.add(chunk, TestVectors.bools(state, batch.governor, batch.scope, left));
        batch.add(chunk, TestVectors.strings(state, batch.governor, batch.scope, dates));
        batch.select(chunk, form, new int[] {0, 1, 2, 3, 4, 5}, left.length);
        ExpressionEvaluator and =
            batch.evaluator(
                call(
                    "AND",
                    ref(LogicalTypeId.BOOL, chunk, 0),
                    call(
                        "EQUALS",
                        call("TO_DATE", ref(LogicalTypeId.STRING, chunk, 1)),
                        literal(LogicalTypeId.DATE, 0))));
        ExpressionEvaluationException failure =
            assertThrows(ExpressionEvaluationException.class, and::evaluate, form.name());
        assertEquals(3, failure.row(), form.name());
        assertTrue(failure.nativeMessage().contains("\"bad-3\""), failure.nativeMessage());
        assertEquals(0, and.resultVector().count());
        assertEquals(left.length, batch.chunk(chunk).state().selection().selectedCount());
      }
    }
  }

  @Test
  void aFalseOrNullLeftLeavesTheFallibleRightOperandUnevaluatedInEverySelectionForm() {
    // The right fails only at the rows where the left is false (AND) or true (OR).
    Boolean[] left = {false, true, null, false, true};
    String[] dates = {"bad-0", "2020-01-01", "1970-01-01", "bad-3", "1970-01-01"};
    Boolean[] andExpected = {false, false, null, false, true};
    for (SelectionForm form : SelectionForm.values()) {
      for (String name : List.of("AND", "OR")) {
        String[] input = dates.clone();
        if (name.equals("OR")) {
          input = new String[] {"1970-01-01", "bad-1", "2020-01-01", "1970-01-01", "bad-4"};
        }
        try (Batch batch = new Batch()) {
          int chunk = batch.addChunk(left.length);
          var state = batch.chunk(chunk).state();
          batch.add(chunk, TestVectors.bools(state, batch.governor, batch.scope, left));
          batch.add(chunk, TestVectors.strings(state, batch.governor, batch.scope, input));
          int[] positions = {0, 1, 2, 3, 4};
          batch.select(chunk, form, positions, left.length);
          ExpressionEvaluator evaluator =
              batch.evaluator(
                  call(
                      name,
                      ref(LogicalTypeId.BOOL, chunk, 0),
                      call(
                          "EQUALS",
                          call("TO_DATE", ref(LogicalTypeId.STRING, chunk, 1)),
                          literal(LogicalTypeId.DATE, 0))));
          evaluator.evaluate();
          Boolean[] actual = new Boolean[left.length];
          for (int row = 0; row < left.length; row++) {
            actual[row] = FixtureVectors.truth(evaluator.resultVector(), row);
          }
          Boolean[] expected =
              name.equals("AND") ? andExpected : new Boolean[] {true, true, null, true, true};
          assertArrayEquals(expected, actual, form + " " + name);
          // Filtering keeps exactly the true rows, and the selection is restored before that.
          ExpressionEvaluator filter =
              batch.evaluator(
                  call(
                      name,
                      ref(LogicalTypeId.BOOL, chunk, 0),
                      call(
                          "EQUALS",
                          call("TO_DATE", ref(LogicalTypeId.STRING, chunk, 1)),
                          literal(LogicalTypeId.DATE, 0))));
          filter.select(batch.chunk(chunk));
          Set<Integer> kept = new HashSet<>();
          SelectionCursor cursor = new SelectionCursor();
          cursor.reset(batch.chunk(chunk).state().selection());
          for (int position = cursor.next(); position >= 0; position = cursor.next()) {
            kept.add(position);
          }
          Set<Integer> wanted = new HashSet<>();
          for (int row = 0; row < expected.length; row++) {
            if (Boolean.TRUE.equals(expected[row])) {
              wanted.add(row);
            }
          }
          assertEquals(wanted, kept, form + " " + name);
        }
      }
    }
  }

  @Test
  void notMatchesTheNativeFixtureForTrueFalseAndNull() {
    Map<String, String> bools = new LinkedHashMap<>();
    for (String[] row : ExpressionCases.records("row")) {
      bools.put(row[0], row[4]);
    }
    List<String[]> cases = ExpressionCases.records("not");
    List<String> operands = cases.stream().map(c -> bools.get(c[0])).toList();
    assertEquals(Set.of("true", "false", ExpressionCases.NULL), new HashSet<>(operands));
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(cases.size());
      FixtureVectors.add(batch, chunk, LogicalTypeId.BOOL, operands);
      batch.chunk(chunk).selectAll(cases.size());
      ExpressionEvaluator not = batch.evaluator(call("NOT", ref(LogicalTypeId.BOOL, chunk, 0)));
      not.evaluate();
      for (int i = 0; i < cases.size(); i++) {
        assertEquals(
            ExpressionCases.truth(cases.get(i)[1]),
            FixtureVectors.truth(not.resultVector(), i),
            String.join(" ", cases.get(i)));
      }
    }
  }

  @Test
  void notAsAFilterKeepsOnlyTheFalseRowsInOrder() {
    // Operand values: false at 1, 4, 6; true at 0, 3, 7; null at 2, 5.
    Boolean[] operand = {true, false, null, true, false, null, false, true};
    for (SelectionForm form : SelectionForm.values()) {
      try (Batch batch = new Batch()) {
        int chunk = batch.addChunk(operand.length);
        batch.add(
            chunk,
            TestVectors.bools(batch.chunk(chunk).state(), batch.governor, batch.scope, operand));
        int[] positions = form == SelectionForm.ALL ? null : new int[] {0, 1, 2, 3, 4, 5, 6, 7};
        batch.select(chunk, form, positions, operand.length);
        ExpressionEvaluator filter =
            batch.evaluator(call("NOT", ref(LogicalTypeId.BOOL, chunk, 0)));
        assertTrue(filter.select(batch.chunk(chunk)));
        assertArrayEquals(
            new int[] {1, 4, 6},
            TestVectors.positions(batch.chunk(chunk).state().selection()),
            form.name());
      }
    }
  }

  @Test
  void notOverASlicedVectorReadsTheWindow() {
    Boolean[] operand = new Boolean[200];
    Random random = new Random(117);
    for (int i = 0; i < operand.length; i++) {
      operand[i] = random.nextInt(4) == 0 ? null : random.nextBoolean();
    }
    for (int base : new int[] {0, 3, 64, 71}) {
      int count = operand.length - base;
      try (Batch batch = new Batch()) {
        int chunk = batch.addChunk(operand.length);
        ValueVector vector =
            TestVectors.bools(batch.chunk(chunk).state(), batch.governor, batch.scope, operand);
        vector.setBaseAndCount(base, count);
        batch.add(chunk, vector);
        batch.chunk(chunk).setSelection(SelectionVector.all(0, count));
        ExpressionEvaluator not = batch.evaluator(call("NOT", ref(LogicalTypeId.BOOL, chunk, 0)));
        not.evaluate();
        for (int position = 0; position < count; position++) {
          Boolean value = operand[base + position];
          assertEquals(
              value == null ? null : !value,
              FixtureVectors.truth(not.resultVector(), position),
              "base " + base + " row " + position);
        }
      }
    }
  }

  @Test
  void wordAtATimeAndPerPositionEvaluationAgree() {
    Random random = new Random(18);
    int rows = 300;
    for (int base : new int[] {0, 3, 64, 71}) {
      Boolean[] left = new Boolean[rows];
      Boolean[] right = new Boolean[rows];
      for (int i = 0; i < rows; i++) {
        left[i] = random.nextInt(4) == 0 ? null : random.nextBoolean();
        right[i] = random.nextInt(4) == 0 ? null : random.nextBoolean();
      }
      int count = rows - base;
      int start = 5;
      int[] positions = new int[count - start - 3];
      for (int i = 0; i < positions.length; i++) {
        positions[i] = start + i;
      }
      Boolean[] words = andOver(left, right, base, count, null);
      Boolean[] perPosition = andOver(left, right, base, count, positions);
      for (int position : positions) {
        assertEquals(perPosition[position], words[position], "base " + base + " row " + position);
        Boolean l = left[base + position];
        Boolean r = right[base + position];
        Boolean expected =
            Boolean.FALSE.equals(l) || Boolean.FALSE.equals(r)
                ? Boolean.FALSE
                : l == null || r == null ? null : Boolean.TRUE;
        assertEquals(expected, words[position], "base " + base + " row " + position);
      }
    }
  }

  @Test
  void aFalseLeftSideSkipsAFailingRightSide() {
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(4);
      batch.add(
          chunk,
          TestVectors.strings(
              batch.chunk(chunk).state(), batch.governor, batch.scope, "2020-01-01", "1990-13-01"));
      batch.chunk(chunk).selectAll(2);
      ExpressionEvaluator and =
          batch.evaluator(
              call(
                  "AND",
                  call(
                      "EQUALS", literal(LogicalTypeId.INT64, 1L), literal(LogicalTypeId.INT64, 2L)),
                  call(
                      "EQUALS",
                      call("TO_DATE", ref(LogicalTypeId.STRING, chunk, 0)),
                      literal(LogicalTypeId.DATE, 0))));
      and.evaluate();
      assertEquals(false, FixtureVectors.truth(and.resultVector(), 0));
      assertEquals(false, FixtureVectors.truth(and.resultVector(), 1));
    }
  }

  @Test
  void aTrueLeftSideStillSurfacesTheRightSideErrorWithItsSource() {
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(4);
      batch.add(
          chunk,
          TestVectors.strings(
              batch.chunk(chunk).state(), batch.governor, batch.scope, "2020-01-01", "1990-13-01"));
      batch.chunk(chunk).selectAll(2);
      ExpressionEvaluator and =
          batch.evaluator(
              call(
                  "AND",
                  call(
                      "EQUALS", literal(LogicalTypeId.INT64, 1L), literal(LogicalTypeId.INT64, 1L)),
                  call(
                      "EQUALS",
                      call("TO_DATE", ref(LogicalTypeId.STRING, chunk, 0)),
                      literal(LogicalTypeId.DATE, 0))));
      ExpressionEvaluationException failure =
          assertThrows(ExpressionEvaluationException.class, and::evaluate);
      assertEquals(1, failure.row());
      assertEquals(
          "Conversion exception: Error occurred during parsing date. Given: \"1990-13-01\"."
              + " Expected format: (YYYY-MM-DD)",
          failure.nativeMessage());
      // The structured context names the failing TO_DATE, not the enclosing AND.
      assertEquals(new SourceRef(0, 13, 1, 0, "TO_DATE(c0.0)"), failure.source());
      assertEquals(0, and.resultVector().count());
    }
  }

  /**
   * {@code left AND right} over a window starting at buffer row {@code base}: under the contiguous
   * selection of the whole window when {@code positions} is null (the word path), else under an
   * indexed selection of {@code positions} (the per-position path).
   */
  private static Boolean[] andOver(
      Boolean[] left, Boolean[] right, int base, int count, int[] positions) {
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(left.length);
      var state = batch.chunk(chunk).state();
      ValueVector l = TestVectors.bools(state, batch.governor, batch.scope, left);
      ValueVector r = TestVectors.bools(state, batch.governor, batch.scope, right);
      l.setBaseAndCount(base, count);
      r.setBaseAndCount(base, count);
      batch.add(chunk, l);
      batch.add(chunk, r);
      if (positions == null) {
        batch.chunk(chunk).setSelection(SelectionVector.all(0, count));
      } else {
        batch.select(chunk, SelectionForm.INDEXED, positions, count);
      }
      ExpressionEvaluator and =
          batch.evaluator(
              call("AND", ref(LogicalTypeId.BOOL, chunk, 0), ref(LogicalTypeId.BOOL, chunk, 1)));
      and.evaluate();
      Boolean[] out = new Boolean[count];
      int last = positions == null ? count : positions[positions.length - 1] + 1;
      for (int position = 0; position < last; position++) {
        out[position] = FixtureVectors.truth(and.resultVector(), position);
      }
      return out;
    }
  }
}
