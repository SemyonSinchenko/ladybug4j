package io.github.semyonsinchenko.ladybug4j.expression;

import static io.github.semyonsinchenko.ladybug4j.common.testing.NativeErrors.assertSameOutcome;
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

  /** Nine rows with a null INT64, DATE and STRING at row 5 and null BOOLs at rows 4 and 7. */
  private static final Map<LogicalTypeId, Object[]> NULL_TEST_ROWS =
      Map.of(
          LogicalTypeId.INT64,
          new Long[] {0L, -1L, Long.MAX_VALUE, -Long.MAX_VALUE, 42L, null, 42L, 7L, -7L},
          LogicalTypeId.DATE,
          new Integer[] {0, -1, 11016, -25508, 106751, null, 7441, 1, -719162},
          LogicalTypeId.STRING,
          new String[] {
            "", "a", "ab", "abc", "b", null, "\u00e9", "abcdefghijklmnopqrstuvwxyz", "z"
          },
          LogicalTypeId.BOOL,
          new Boolean[] {true, false, true, false, null, true, false, null, true});

  private static int addNullTestColumn(Batch batch, int chunk, LogicalTypeId type) {
    var state = batch.chunk(chunk).state();
    Object[] values = NULL_TEST_ROWS.get(type);
    return batch.add(
        chunk,
        switch (type) {
          case INT64 -> TestVectors.int64(state, batch.governor, batch.scope, (Long[]) values);
          case DATE -> TestVectors.int32(state, batch.governor, batch.scope, (Integer[]) values);
          case STRING -> TestVectors.strings(state, batch.governor, batch.scope, (String[]) values);
          case BOOL -> TestVectors.bools(state, batch.governor, batch.scope, (Boolean[]) values);
          default -> throw new IllegalArgumentException(type.name());
        });
  }

  private static void assertNullTest(String function, boolean whenNull) {
    for (LogicalTypeId type :
        List.of(
            LogicalTypeId.INT64, LogicalTypeId.DATE, LogicalTypeId.STRING, LogicalTypeId.BOOL)) {
      Object[] values = NULL_TEST_ROWS.get(type);
      try (Batch batch = new Batch()) {
        int chunk = batch.addChunk(values.length);
        addNullTestColumn(batch, chunk, type);
        batch.chunk(chunk).selectAll(values.length);
        ExpressionEvaluator evaluator = batch.evaluator(call(function, ref(type, chunk, 0)));
        evaluator.evaluate();
        for (int position = 0; position < values.length; position++) {
          assertFalse(evaluator.resultVector().isNull(position), type + " row " + position);
          assertEquals(
              values[position] == null ? whenNull : !whenNull,
              evaluator.resultVector().getBoolean(position),
              type + " row " + position);
        }
      }
    }
  }

  @Test
  void isNotNullIsTrueExactlyForValuesAndIsNeverNull() {
    assertNullTest("IS_NOT_NULL", false);
  }

  @Test
  void isNullIsTrueExactlyForNullsAndIsNeverNull() {
    assertNullTest("IS_NULL", true);
  }

  @Test
  void containsEqualsTheNativeFixtureIncludingEmptyAndOverLengthNeedles() {
    Map<String, String> strings = new LinkedHashMap<>();
    for (String[] row : ExpressionCases.records("row")) {
      strings.put(row[0], row[3]);
    }
    // A beyond-native record holds native's false and Ladybug4j's true for an empty needle;
    // the expected value is the last field of both kinds.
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
    // The byte-string edge cases: an empty needle, contained in every value beyond
    // native, and a needle longer than the value.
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
        assertSameOutcome(record[1], failure.nativeMessage());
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
          assertSameOutcome(message, failure.nativeMessage(), form + " skip " + skip);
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
