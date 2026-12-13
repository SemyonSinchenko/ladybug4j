package io.github.semyonsinchenko.ladybug4j.expression;

import static io.github.semyonsinchenko.ladybug4j.common.testing.NativeErrors.assertSameOutcome;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.call;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.ref;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.testing.TestVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.SelectionForm;
import io.github.semyonsinchenko.ladybug4j.function.testing.ExpressionCases;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** The checked {@code INT64} arithmetic kernels against the native pair-table fixture. */
class ArithmeticKernelsTest {

  private static final Map<String, String> SYMBOLS =
      Map.of("ADD", "+", "SUBTRACT", "-", "MULTIPLY", "*", "DIVIDE", "/", "MODULO", "%");

  /** The fixture's pairs of one operator, in pair-table order, values and errors together. */
  private static List<String[]> pairs(String operator) {
    List<String[]> pairs = new ArrayList<>();
    for (String kind : List.of("arith", "arith-error")) {
      for (String[] record : ExpressionCases.records(kind)) {
        if (record[0].equals(operator)) {
          pairs.add(new String[] {kind, record[1], record[2], record[3]});
        }
      }
    }
    return pairs;
  }

  @Test
  void everyPairEqualsTheNativeValueOrError() {
    for (String operator : SYMBOLS.keySet()) {
      List<String[]> pairs = pairs(operator);
      assertEquals(100, pairs.size(), operator);
      List<Integer> valid = new ArrayList<>();
      for (int i = 0; i < pairs.size(); i++) {
        if (pairs.get(i)[0].equals("arith")) {
          valid.add(i);
        }
      }
      try (Batch batch = new Batch()) {
        int chunk = batch.addChunk(pairs.size());
        FixtureVectors.add(
            batch, chunk, LogicalTypeId.INT64, pairs.stream().map(p -> p[1]).toList());
        FixtureVectors.add(
            batch, chunk, LogicalTypeId.INT64, pairs.stream().map(p -> p[2]).toList());
        batch.select(
            chunk,
            SelectionForm.INDEXED,
            valid.stream().mapToInt(Integer::intValue).toArray(),
            pairs.size());
        ExpressionEvaluator evaluator =
            batch.evaluator(
                call(
                    SYMBOLS.get(operator),
                    ref(LogicalTypeId.INT64, chunk, 0),
                    ref(LogicalTypeId.INT64, chunk, 1)));
        evaluator.evaluate();
        for (int position : valid) {
          String[] pair = pairs.get(position);
          String label = operator + " " + pair[1] + " " + pair[2];
          if (ExpressionCases.isNull(pair[3])) {
            assertTrue(evaluator.resultVector().isNull(position), label);
          } else {
            assertEquals(
                ExpressionCases.int64(pair[3]), evaluator.resultVector().getLong(position), label);
          }
        }
      }
      for (String[] pair : pairs) {
        if (pair[0].equals("arith-error")) {
          assertSameOutcome(pair[3], failureOf(operator, pair[1], pair[2]).nativeMessage());
        }
      }
    }
  }

  @Test
  void negationEqualsTheNativeValueOrError() {
    for (String[] record : ExpressionCases.records("negate")) {
      try (Batch batch = new Batch()) {
        int chunk = batch.addChunk(1);
        FixtureVectors.add(batch, chunk, LogicalTypeId.INT64, List.of(record[0]));
        batch.chunk(chunk).selectAll(1);
        ExpressionEvaluator negate =
            batch.evaluator(call("NEGATE", ref(LogicalTypeId.INT64, chunk, 0)));
        negate.evaluate();
        if (ExpressionCases.isNull(record[1])) {
          assertTrue(negate.resultVector().isNull(0));
        } else {
          assertEquals(ExpressionCases.int64(record[1]), negate.resultVector().getLong(0));
        }
      }
    }
    for (String[] record : ExpressionCases.records("negate-error")) {
      try (Batch batch = new Batch()) {
        int chunk = batch.addChunk(1);
        FixtureVectors.add(batch, chunk, LogicalTypeId.INT64, List.of(record[0]));
        batch.chunk(chunk).selectAll(1);
        ExpressionEvaluator negate =
            batch.evaluator(call("NEGATE", ref(LogicalTypeId.INT64, chunk, 0)));
        assertSameOutcome(
            record[1],
            assertThrows(ExpressionEvaluationException.class, negate::evaluate).nativeMessage());
      }
    }
  }

  @Test
  void theFirstErrorOfTheWholeTableIsNatives() {
    List<String[]> pairs = pairs("DIVIDE");
    // Pairs come back grouped by kind; restore pair-table order from the operand table.
    List<String> left = new ArrayList<>();
    List<String> right = new ArrayList<>();
    int firstError = -1;
    List<String> values =
        List.of(
            "-9223372036854775808",
            "9223372036854775807",
            "0",
            "1",
            "-1",
            "2",
            "-2",
            "7",
            "-7",
            ExpressionCases.NULL);
    for (String l : values) {
      for (String r : values) {
        left.add(l);
        right.add(r);
        boolean fails =
            !ExpressionCases.isNull(l)
                && !ExpressionCases.isNull(r)
                && (r.equals("0") || (l.equals(values.get(0)) && r.equals("-1")));
        if (fails && firstError < 0) {
          firstError = left.size() - 1;
        }
      }
    }
    assertEquals(100, pairs.size());
    for (SelectionForm form : SelectionForm.values()) {
      try (Batch batch = new Batch()) {
        int chunk = batch.addChunk(left.size());
        FixtureVectors.add(batch, chunk, LogicalTypeId.INT64, left);
        FixtureVectors.add(batch, chunk, LogicalTypeId.INT64, right);
        int[] positions =
            form == SelectionForm.ALL
                ? null
                : java.util.stream.IntStream.range(0, left.size()).toArray();
        batch.select(chunk, form, positions, left.size());
        ExpressionEvaluator divide =
            batch.evaluator(
                call("/", ref(LogicalTypeId.INT64, chunk, 0), ref(LogicalTypeId.INT64, chunk, 1)));
        ExpressionEvaluationException failure =
            assertThrows(ExpressionEvaluationException.class, divide::evaluate);
        assertSameOutcome(
            ExpressionCases.records("arith-first-error").get(0)[0], failure.nativeMessage());
        assertEquals(firstError, failure.row(), form.name());
      }
    }
  }

  @Test
  void divisionTruncatesAndModuloTakesTheDividendSign() {
    Long[] dividends = {-7L, 7L, -7L, 7L};
    Long[] divisors = {2L, -2L, 2L, -2L};
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(4);
      var state = batch.chunk(chunk).state();
      batch.add(chunk, TestVectors.int64(state, batch.governor, batch.scope, dividends));
      batch.add(chunk, TestVectors.int64(state, batch.governor, batch.scope, divisors));
      batch.chunk(chunk).selectAll(4);
      ExpressionEvaluator divide =
          batch.evaluator(
              call("/", ref(LogicalTypeId.INT64, chunk, 0), ref(LogicalTypeId.INT64, chunk, 1)));
      ExpressionEvaluator modulo =
          batch.evaluator(
              call("%", ref(LogicalTypeId.INT64, chunk, 0), ref(LogicalTypeId.INT64, chunk, 1)));
      divide.evaluate();
      modulo.evaluate();
      assertEquals(-3, divide.resultVector().getLong(0));
      assertEquals(-3, divide.resultVector().getLong(1));
      assertEquals(-1, modulo.resultVector().getLong(2));
      assertEquals(1, modulo.resultVector().getLong(3));
    }
  }

  @Test
  void aNullOperandNeverRaises() {
    Long[] nulls = {null};
    for (String operator : List.of("/", "%", "+")) {
      try (Batch batch = new Batch()) {
        int chunk = batch.addChunk(1);
        var state = batch.chunk(chunk).state();
        batch.add(chunk, TestVectors.int64(state, batch.governor, batch.scope, nulls));
        batch.add(
            chunk,
            TestVectors.int64(
                state,
                batch.governor,
                batch.scope,
                new Long[] {operator.equals("+") ? Long.MAX_VALUE : 0L}));
        batch.chunk(chunk).selectAll(1);
        ExpressionEvaluator evaluator =
            batch.evaluator(
                call(
                    operator,
                    ref(LogicalTypeId.INT64, chunk, 0),
                    ref(LogicalTypeId.INT64, chunk, 1)));
        evaluator.evaluate();
        assertTrue(evaluator.resultVector().isNull(0), operator);
      }
    }
  }

  private static ExpressionEvaluationException failureOf(String operator, String l, String r) {
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(1);
      FixtureVectors.add(batch, chunk, LogicalTypeId.INT64, List.of(l));
      FixtureVectors.add(batch, chunk, LogicalTypeId.INT64, List.of(r));
      batch.chunk(chunk).selectAll(1);
      ExpressionEvaluator evaluator =
          batch.evaluator(
              call(
                  SYMBOLS.get(operator),
                  ref(LogicalTypeId.INT64, chunk, 0),
                  ref(LogicalTypeId.INT64, chunk, 1)));
      ExpressionEvaluationException failure =
          assertThrows(ExpressionEvaluationException.class, evaluator::evaluate);
      return failure;
    }
  }
}
