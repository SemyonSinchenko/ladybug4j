package io.github.semyonsinchenko.ladybug4j.expression;

import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.call;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.ref;
import static io.github.semyonsinchenko.ladybug4j.expression.Descriptions.string;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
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

/**
 * The {@code IS_NOT_NULL}, {@code IS_NULL}, {@code CONTAINS}, and {@code TO_DATE} kernels against
 * native fixtures.
 */
class ScalarKernelsTest {

  @Test
  void isNotNullEqualsTheNativeFixtureAndIsNeverNull() {
    List<String[]> rows = ExpressionCases.records("row");
    for (LogicalTypeId type :
        List.of(
            LogicalTypeId.INT64, LogicalTypeId.DATE, LogicalTypeId.STRING, LogicalTypeId.BOOL)) {
      try (Batch batch = new Batch()) {
        int chunk = batch.addChunk(rows.size());
        int column = FixtureVectors.column(type);
        FixtureVectors.add(batch, chunk, type, rows.stream().map(r -> r[column]).toList());
        batch.chunk(chunk).selectAll(rows.size());
        ExpressionEvaluator evaluator = batch.evaluator(call("IS_NOT_NULL", ref(type, chunk, 0)));
        evaluator.evaluate();
        for (String[] record : ExpressionCases.records("is-not-null")) {
          if (record[0].equals(type.name())) {
            int position = Integer.parseInt(record[1]);
            assertFalse(evaluator.resultVector().isNull(position));
            assertEquals(
                ExpressionCases.truth(record[2]),
                evaluator.resultVector().getBoolean(position),
                type + " row " + position);
          }
        }
      }
    }
  }

  @Test
  void isNullEqualsTheNativeFixtureAndIsNeverNull() {
    List<String[]> rows = ExpressionCases.records("row");
    for (LogicalTypeId type :
        List.of(
            LogicalTypeId.INT64, LogicalTypeId.DATE, LogicalTypeId.STRING, LogicalTypeId.BOOL)) {
      try (Batch batch = new Batch()) {
        int chunk = batch.addChunk(rows.size());
        int column = FixtureVectors.column(type);
        FixtureVectors.add(batch, chunk, type, rows.stream().map(r -> r[column]).toList());
        batch.chunk(chunk).selectAll(rows.size());
        ExpressionEvaluator evaluator = batch.evaluator(call("IS_NULL", ref(type, chunk, 0)));
        evaluator.evaluate();
        int checked = 0;
        for (String[] record : ExpressionCases.records("is-null")) {
          if (record[0].equals(type.name())) {
            int position = Integer.parseInt(record[1]);
            assertFalse(evaluator.resultVector().isNull(position));
            assertEquals(
                ExpressionCases.truth(record[2]),
                evaluator.resultVector().getBoolean(position),
                type + " row " + position);
            checked++;
          }
        }
        assertEquals(rows.size(), checked);
      }
    }
  }

  @Test
  void containsEqualsTheNativeFixtureIncludingEmptyAndOverLengthNeedles() {
    Map<String, String> strings = new LinkedHashMap<>();
    for (String[] row : ExpressionCases.records("row")) {
      strings.put(row[0], row[3]);
    }
    // A beyond-native record holds native's false and Ladybug4j's true for an empty needle
    // (change 135.17, D4); the expected value is the last field of both kinds.
    List<String[]> cases = new ArrayList<>(ExpressionCases.records("contains"));
    cases.addAll(ExpressionCases.records("contains-beyond-native"));
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(cases.size());
      FixtureVectors.add(
          batch, chunk, LogicalTypeId.STRING, cases.stream().map(c -> strings.get(c[0])).toList());
      FixtureVectors.add(
          batch, chunk, LogicalTypeId.STRING, cases.stream().map(c -> strings.get(c[1])).toList());
      batch.chunk(chunk).selectAll(cases.size());
      ExpressionEvaluator contains =
          batch.evaluator(
              call(
                  "CONTAINS",
                  ref(LogicalTypeId.STRING, chunk, 0),
                  ref(LogicalTypeId.STRING, chunk, 1)));
      contains.evaluate();
      boolean sawEmptyNeedle = false;
      for (int i = 0; i < cases.size(); i++) {
        String[] record = cases.get(i);
        assertEquals(
            ExpressionCases.truth(record[record.length - 1]),
            FixtureVectors.truth(contains.resultVector(), i),
            String.join(" ", cases.get(i)));
        sawEmptyNeedle |= "".equals(ExpressionCases.text(strings.get(cases.get(i)[1])));
      }
      assertTrue(sawEmptyNeedle);
    }
    // The stage-08 byte-string edge cases: an empty needle, contained in every value beyond
    // native (change 135.17, D4), and a needle longer than the value.
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(3);
      batch.add(
          chunk,
          TestVectors.strings(
              batch.chunk(chunk).state(), batch.governor, batch.scope, "abc", "", "ab"));
      batch.chunk(chunk).selectAll(3);
      ExpressionEvaluator empty =
          batch.evaluator(call("CONTAINS", ref(LogicalTypeId.STRING, chunk, 0), string("")));
      ExpressionEvaluator longer =
          batch.evaluator(call("CONTAINS", ref(LogicalTypeId.STRING, chunk, 0), string("abcd")));
      empty.evaluate();
      longer.evaluate();
      for (int row = 0; row < 3; row++) {
        assertTrue(empty.resultVector().getBoolean(row));
        assertFalse(longer.resultVector().getBoolean(row));
      }
    }
  }

  @Test
  void validDatesAndNullsConvertAsNative() {
    List<String[]> cases = ExpressionCases.records("to-date");
    try (Batch batch = new Batch()) {
      int chunk = batch.addChunk(cases.size());
      FixtureVectors.add(
          batch, chunk, LogicalTypeId.STRING, cases.stream().map(c -> c[0]).toList());
      batch.chunk(chunk).selectAll(cases.size());
      ExpressionEvaluator toDate =
          batch.evaluator(call("TO_DATE", ref(LogicalTypeId.STRING, chunk, 0)));
      toDate.evaluate();
      ValueVector result = toDate.resultVector();
      boolean sawNull = false;
      for (int i = 0; i < cases.size(); i++) {
        Integer expected = ExpressionCases.int32(cases.get(i)[1]);
        if (expected == null) {
          assertTrue(result.isNull(i));
          sawNull = true;
        } else {
          assertEquals(expected, result.getInt(i), ExpressionCases.text(cases.get(i)[0]));
        }
      }
      assertTrue(sawNull);
    }
  }

  @Test
  void everyInvalidDateFailsWithItsNativeMessage() {
    for (String[] record : ExpressionCases.records("to-date-error")) {
      try (Batch batch = new Batch()) {
        int chunk = batch.addChunk(3);
        batch.add(
            chunk,
            TestVectors.utf8(
                batch.chunk(chunk).state(),
                batch.governor,
                batch.scope,
                null,
                "2020-01-01".getBytes(java.nio.charset.StandardCharsets.UTF_8),
                ExpressionCases.bytes(record[0])));
        batch.chunk(chunk).selectAll(3);
        ExpressionEvaluator toDate =
            batch.evaluator(call("TO_DATE", ref(LogicalTypeId.STRING, chunk, 0)));
        ExpressionEvaluationException failure =
            assertThrows(ExpressionEvaluationException.class, toDate::evaluate);
        assertEquals(record[1], failure.nativeMessage());
        assertEquals(2, failure.row());
      }
    }
  }

  @Test
  void theFirstErrorIsTheLowestSelectedPositionInEverySelectionForm() {
    List<String> values = new ArrayList<>();
    for (String[] record : ExpressionCases.records("to-date-error")) {
      values.add(record[0]);
    }
    String expected = ExpressionCases.records("to-date-first-error").get(0)[0];
    for (SelectionForm form : SelectionForm.values()) {
      for (int skip : new int[] {0, 1}) {
        try (Batch batch = new Batch()) {
          int chunk = batch.addChunk(values.size() + 2);
          List<String> fields =
              new ArrayList<>(List.of(ExpressionCases.NULL, "323032302d30312d3031"));
          fields.addAll(values);
          FixtureVectors.add(batch, chunk, LogicalTypeId.STRING, fields);
          int[] positions =
              java.util.stream.IntStream.range(
                      skip == 0 || form == SelectionForm.ALL ? 0 : 3, fields.size())
                  .toArray();
          batch.select(chunk, form, positions, fields.size());
          ExpressionEvaluator toDate =
              batch.evaluator(call("TO_DATE", ref(LogicalTypeId.STRING, chunk, 0)));
          ExpressionEvaluationException failure =
              assertThrows(ExpressionEvaluationException.class, toDate::evaluate);
          int first = positions[0] <= 2 ? 2 : positions[0];
          assertEquals(first, failure.row(), form + " skip " + skip);
          String message = first == 2 ? expected : messageOf(values.get(first - 2));
          assertEquals(message, failure.nativeMessage(), form + " skip " + skip);
        }
      }
    }
  }

  private static String messageOf(String hex) {
    for (String[] record : ExpressionCases.records("to-date-error")) {
      if (record[0].equals(hex)) {
        return record[1];
      }
    }
    throw new AssertionError(hex);
  }
}
