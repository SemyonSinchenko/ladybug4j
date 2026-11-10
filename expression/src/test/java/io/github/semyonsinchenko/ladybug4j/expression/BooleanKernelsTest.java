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
  void orEvaluatesBothOperands() {
    // true OR (1 / 0 = 1): native evaluates both children, so the division fails.
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(1);
      var state = batch.chunk(chunk).state();
      batch.add(chunk, TestVectors.bools(state, batch.governor, batch.scope, new Boolean[] {true}));
      batch.add(chunk, TestVectors.int64(state, batch.governor, batch.scope, new Long[] {0L}));
      batch.chunk(chunk).selectAll(1);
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
      assertEquals(
          "Runtime exception: Divide by zero.",
          assertThrows(ExpressionEvaluationException.class, or::evaluate).nativeMessage());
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
  void aRightSideErrorSurfacesEvenWhenTheLeftSideIsFalse() {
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
