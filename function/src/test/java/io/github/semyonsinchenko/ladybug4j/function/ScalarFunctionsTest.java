package io.github.semyonsinchenko.ladybug4j.function;

import static io.github.semyonsinchenko.ladybug4j.function.scalar.ScalarFunctions.FALSE;
import static io.github.semyonsinchenko.ladybug4j.function.scalar.ScalarFunctions.NULL;
import static io.github.semyonsinchenko.ladybug4j.function.scalar.ScalarFunctions.TRUE;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.function.scalar.ScalarFunctions;
import io.github.semyonsinchenko.ladybug4j.function.string.Utf8Constant;
import io.github.semyonsinchenko.ladybug4j.function.string.Utf8ConstantPool;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;

/** Per-value semantics: truth tables, orderings, and native string fixtures (task 3.3). */
class ScalarFunctionsTest {

  private static final ScalarImplementation[] OPERATORS = {
    ScalarImplementation.EQUALS,
    ScalarImplementation.NOT_EQUALS,
    ScalarImplementation.LESS_THAN,
    ScalarImplementation.LESS_THAN_EQUALS,
    ScalarImplementation.GREATER_THAN,
    ScalarImplementation.GREATER_THAN_EQUALS
  };

  /** Expected results for orders -1, 0, 1, per operator in {@link #OPERATORS} order. */
  private static final boolean[][] BY_ORDER = {
    {false, true, false},
    {true, false, true},
    {true, false, false},
    {true, true, false},
    {false, false, true},
    {false, true, true}
  };

  /** The stage-08 native string edge rows ({@code fixtures/native-v49/string-kernels}). */
  private static final String[] EDGE_VALUES = {
    "", "ascii", "café", "漢字", "🙂", "aaaaaaaaaaaaaaaaaaaaaaaaaaaaab", "a".repeat(400)
  };

  @Test
  void threeValuedAndTruthTable() {
    byte[] values = {TRUE, FALSE, NULL};
    byte[][] expected = {
      {TRUE, FALSE, NULL},
      {FALSE, FALSE, FALSE},
      {NULL, FALSE, NULL}
    };
    for (int left = 0; left < 3; left++) {
      for (int right = 0; right < 3; right++) {
        assertEquals(
            expected[left][right],
            ScalarFunctions.and(values[left], values[right]),
            left + "," + right);
      }
    }
  }

  @Test
  void notTruthTable() {
    assertEquals(FALSE, ScalarFunctions.not(TRUE));
    assertEquals(TRUE, ScalarFunctions.not(FALSE));
    assertEquals(NULL, ScalarFunctions.not(NULL));
  }

  @Test
  void comparisonsFollowOrderAndPropagateNull() {
    for (int op = 0; op < OPERATORS.length; op++) {
      ScalarImplementation operator = OPERATORS[op];
      long[][] int64 = {{1, 2}, {5, 5}, {3, -3}};
      int[][] dates = {{-1, 0}, {7305, 7305}, {7306, 7305}};
      boolean[][] bools = {{false, true}, {true, true}, {true, false}};
      for (int order = 0; order < 3; order++) {
        boolean wanted = BY_ORDER[op][order];
        assertEquals(
            wanted, ScalarFunctions.compareInt64(operator, int64[order][0], int64[order][1]));
        assertEquals(
            wanted, ScalarFunctions.compareDate(operator, dates[order][0], dates[order][1]));
        assertEquals(
            wanted, ScalarFunctions.compareBool(operator, bools[order][0], bools[order][1]));
      }
      assertEquals(BY_ORDER[op][0], ScalarFunctions.compareInternalId(operator, 1, 9, 2, 0));
      assertEquals(BY_ORDER[op][1], ScalarFunctions.compareInternalId(operator, 2, 3, 2, 3));
      assertEquals(BY_ORDER[op][2], ScalarFunctions.compareInternalId(operator, 2, 4, 2, 3));
      // Unsigned native IDs: the all-bits table ID sorts after every other.
      assertEquals(BY_ORDER[op][2], ScalarFunctions.compareInternalId(operator, -1, 0, 2, 0));
      for (boolean leftNull : new boolean[] {false, true}) {
        for (boolean rightNull : new boolean[] {false, true}) {
          byte result =
              ScalarFunctions.result(
                  leftNull || rightNull, ScalarFunctions.compareInt64(operator, 1, 1));
          assertEquals(
              leftNull || rightNull ? NULL : BY_ORDER[op][1] ? TRUE : FALSE,
              result,
              operator.name());
        }
      }
    }
    assertThrows(
        IllegalArgumentException.class,
        () -> ScalarFunctions.compareInt64(ScalarImplementation.CONTAINS, 1, 2));
  }

  /**
   * IEEE comparisons: a NaN operand makes {@code <>} true and the other five false. Native's
   * negated {@code <} and {@code <=} would be true (change 135.17, D1, {@code beyond-native}).
   */
  @Test
  void floatingPointComparesAsIeee() {
    double nan = Double.NaN;
    // Rows: (left, right), then the expected result per operator in OPERATORS order.
    Object[][] rows = {
      {1.0, 2.0, false, true, true, true, false, false},
      {2.0, 2.0, true, false, false, true, false, true},
      {-0.0, 0.0, true, false, false, true, false, true},
      {nan, nan, false, true, false, false, false, false},
      {nan, 1.0, false, true, false, false, false, false},
      {1.0, nan, false, true, false, false, false, false},
      {nan, Double.NEGATIVE_INFINITY, false, true, false, false, false, false},
      {Double.POSITIVE_INFINITY, nan, false, true, false, false, false, false}
    };
    for (Object[] row : rows) {
      double left = (double) row[0];
      double right = (double) row[1];
      for (int op = 0; op < OPERATORS.length; op++) {
        boolean wanted = (boolean) row[2 + op];
        String label = left + " " + OPERATORS[op] + " " + right;
        assertEquals(wanted, ScalarFunctions.compareDouble(OPERATORS[op], left, right), label);
        assertEquals(
            wanted,
            ScalarFunctions.compareFloat(OPERATORS[op], (float) left, (float) right),
            label);
      }
    }
    assertThrows(
        IllegalArgumentException.class,
        () -> ScalarFunctions.compareDouble(ScalarImplementation.AND, 1, 2));
  }

  @Test
  void stringsCompareAsUnsignedBytesThenLength() {
    try (Utf8ConstantPool pool = new Utf8ConstantPool()) {
      String[][] lessThan = {
        {"a", "b"}, {"abc", "abd"}, {"ab", "abc"}, {"", "a"}, {"z", "é"}, {"B", "a"}
      };
      for (String[] pair : lessThan) {
        Utf8Constant left = pool.encode(pair[0]);
        Utf8Constant right = pool.encode(pair[1]);
        for (int op = 0; op < OPERATORS.length; op++) {
          assertEquals(BY_ORDER[op][0], ScalarFunctions.compareStrings(OPERATORS[op], left, right));
          assertEquals(BY_ORDER[op][2], ScalarFunctions.compareStrings(OPERATORS[op], right, left));
          assertEquals(BY_ORDER[op][1], ScalarFunctions.compareStrings(OPERATORS[op], left, left));
        }
      }
    }
  }

  @Test
  void stringEqualityAndContainsAgreeWithTheStageEightOracle() throws IOException {
    Path root =
        Path.of(System.getProperty("ladybug4j.rootDir", ".."))
            .toAbsolutePath()
            .normalize()
            .resolve("fixtures/native-v49/string-kernels");
    List<String> equals = Files.readAllLines(root.resolve("oracle-equals.jsonl"));
    List<String> contains = Files.readAllLines(root.resolve("oracle-contains.jsonl"));
    try (Utf8ConstantPool pool = new Utf8ConstantPool()) {
      Utf8Constant ascii = pool.encode("ascii");
      Utf8Constant empty = pool.encode("");
      for (int id = 0; id < EDGE_VALUES.length; id++) {
        Utf8Constant value = pool.encode(EDGE_VALUES[id]);
        assertEquals(
            equals.get(id).contains("\"eq\":true"),
            ScalarFunctions.compareStrings(ScalarImplementation.EQUALS, value, ascii),
            "equals row " + id);
        // Native's empty-needle result is false; every value contains it here (135.17, D4).
        assertTrue(contains.get(id).contains("\"empty\":false"), "native row " + id);
        assertTrue(ScalarFunctions.contains(value, empty), "empty-needle row " + id);
      }
    }
  }

  @Test
  void isNotNullIsNeverNull() {
    assertEquals(true, ScalarFunctions.isNotNull(false));
    assertEquals(false, ScalarFunctions.isNotNull(true));
  }

  @Test
  void foldedConstantRowsOfTheBinderOracleMatch() {
    List<String> andRow = BinderOracleRecords.entry("fold-and-truth-table").rows().get(0);
    byte[][] inputs = {
      {TRUE, TRUE},
      {TRUE, FALSE},
      {FALSE, FALSE},
      {NULL, FALSE},
      {NULL, TRUE},
      {NULL, NULL},
      {FALSE, NULL}
    };
    for (int i = 0; i < inputs.length; i++) {
      assertEquals(
          render(ScalarFunctions.and(inputs[i][0], inputs[i][1])), andRow.get(i), "AND " + i);
    }
    try (Utf8ConstantPool pool = new Utf8ConstantPool()) {
      // Native folds the empty needle to False (a beyond-native entry, change 135.17 D4);
      // Ladybug4j to True.
      BinderOracleRecords.Entry empty = BinderOracleRecords.entry("fold-contains-empty");
      assertEquals("beyond-native", empty.intent());
      List<String> containsRow = empty.rows().get(0);
      assertEquals(List.of("False", "False", "True"), containsRow);
      assertEquals(
          "True",
          render(
              ScalarFunctions.result(
                  false, ScalarFunctions.contains(pool.encode("abc"), pool.encode("")))));
      assertEquals(
          "True",
          render(
              ScalarFunctions.result(
                  false, ScalarFunctions.contains(pool.encode(""), pool.encode("")))));
      assertEquals(
          containsRow.get(2),
          render(
              ScalarFunctions.result(
                  false, ScalarFunctions.contains(pool.encode("aé"), pool.encode("é")))));
    }
  }

  private static String render(byte value) {
    return value == NULL ? null : value == TRUE ? "True" : "False";
  }
}
