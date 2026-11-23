package io.github.semyonsinchenko.ladybug4j.function.kernel;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.function.scalar.DateParser;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.function.string.StringKernels;
import io.github.semyonsinchenko.ladybug4j.function.testing.ExpressionCases;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.jupiter.api.Test;

/** Every per-value definition against the native expression fixtures. */
class DefinitionsTest {

  @Test
  void comparisonsEqualTheNativeFixture() {
    Map<String, String[]> rows = new LinkedHashMap<>();
    for (String[] row : ExpressionCases.records("row")) {
      rows.put(row[0], row);
    }
    int checked = 0;
    for (String[] record : ExpressionCases.records("compare")) {
      String type = record[0];
      String operator = record[1];
      String[] left = rows.get(record[2]);
      String[] right = rows.get(record[3]);
      Boolean expectedValue = ExpressionCases.truth(record[4]);
      if (expectedValue == null) {
        // Null propagation is the emitter's rule; the definitions see only valid values.
        continue;
      }
      boolean expected = expectedValue;
      boolean actual =
          switch (type) {
            case "INT64" ->
                compareInt64(
                    operator, ExpressionCases.int64(left[1]), ExpressionCases.int64(right[1]));
            case "DATE" ->
                compareInt32(
                    operator, ExpressionCases.int32(left[2]), ExpressionCases.int32(right[2]));
            case "STRING" ->
                compareString(
                    operator, ExpressionCases.bytes(left[3]), ExpressionCases.bytes(right[3]));
            case "BOOL" ->
                compareBool(
                    operator, ExpressionCases.truth(left[4]), ExpressionCases.truth(right[4]));
            default -> throw new AssertionError("unexpected fixture type " + type);
          };
      assertEquals(expected, actual, String.join(" ", record));
      checked++;
    }
    assertTrue(checked > 1000);
  }

  @Test
  void internalIdComparisonsEqualTheNativeFixture() {
    int checked = 0;
    for (String[] record : ExpressionCases.records("compare-id")) {
      String operator = record[0];
      long leftTable = Long.parseUnsignedLong(record[1]);
      long leftOffset = Long.parseUnsignedLong(record[2]);
      long rightTable = Long.parseUnsignedLong(record[3]);
      long rightOffset = Long.parseUnsignedLong(record[4]);
      boolean expected = ExpressionCases.truth(record[5]);
      boolean actual =
          switch (operator) {
            case "EQUALS" ->
                ComparisonDefinitions.equalsInternalId(
                    leftTable, leftOffset, rightTable, rightOffset);
            case "NOT_EQUALS" ->
                ComparisonDefinitions.notEqualsInternalId(
                    leftTable, leftOffset, rightTable, rightOffset);
            case "LESS_THAN" ->
                ComparisonDefinitions.lessThanInternalId(
                    leftTable, leftOffset, rightTable, rightOffset);
            case "LESS_THAN_EQUALS" ->
                ComparisonDefinitions.lessThanEqualsInternalId(
                    leftTable, leftOffset, rightTable, rightOffset);
            case "GREATER_THAN" ->
                ComparisonDefinitions.greaterThanInternalId(
                    leftTable, leftOffset, rightTable, rightOffset);
            case "GREATER_THAN_EQUALS" ->
                ComparisonDefinitions.greaterThanEqualsInternalId(
                    leftTable, leftOffset, rightTable, rightOffset);
            default -> throw new AssertionError("unexpected operator " + operator);
          };
      assertEquals(expected, actual, String.join(" ", record));
      checked++;
    }
    assertTrue(checked > 800);
  }

  @Test
  void andFollowsTheNativeThreeValuedTruthTable() {
    Map<String, String> bools = new LinkedHashMap<>();
    for (String[] row : ExpressionCases.records("row")) {
      bools.put(row[0], row[4]);
    }
    for (String[] record : ExpressionCases.records("and")) {
      Boolean left = ExpressionCases.truth(bools.get(record[0]));
      Boolean right = ExpressionCases.truth(bools.get(record[1]));
      boolean leftValue = left != null && left;
      boolean rightValue = right != null && right;
      boolean value = BooleanDefinitions.and(leftValue, rightValue);
      boolean valid =
          (left != null && right != null)
              || (left != null && !leftValue)
              || (right != null && !rightValue);
      Boolean expected = ExpressionCases.truth(record[2]);
      if (expected == null) {
        assertFalse(valid, String.join(" ", record));
      } else {
        assertTrue(valid, String.join(" ", record));
        assertEquals(expected, value, String.join(" ", record));
      }
    }
  }

  @Test
  void orFollowsTheThreeValuedTruthTable() {
    Boolean[] values = {Boolean.TRUE, Boolean.FALSE, null};
    for (Boolean left : values) {
      for (Boolean right : values) {
        boolean leftValue = left != null && left;
        boolean rightValue = right != null && right;
        boolean value = BooleanDefinitions.or(leftValue, rightValue);
        boolean valid =
            (left != null && right != null)
                || (left != null && leftValue)
                || (right != null && rightValue);
        Boolean expected =
            Boolean.TRUE.equals(left) || Boolean.TRUE.equals(right)
                ? Boolean.TRUE
                : left == null || right == null ? null : Boolean.FALSE;
        String label = left + " OR " + right;
        if (expected == null) {
          assertFalse(valid, label);
        } else {
          assertTrue(valid, label);
          assertEquals(expected, value, label);
        }
      }
    }
  }

  @Test
  void isNullIsTheNegatedValidity() {
    assertTrue(NullDefinitions.isNull(false));
    assertFalse(NullDefinitions.isNull(true));
  }

  @Test
  void divisionTruncatesAndModuloTakesTheDividendSign() {
    ErrorSink errors = new ErrorSink();
    assertEquals(-3, ArithmeticDefinitions.divide(-7, 2, errors));
    assertEquals(-3, ArithmeticDefinitions.divide(7, -2, errors));
    assertEquals(-1, ArithmeticDefinitions.modulo(-7, 2, errors));
    assertEquals(1, ArithmeticDefinitions.modulo(7, -2, errors));
    assertEquals(Long.MIN_VALUE, ArithmeticDefinitions.divide(Long.MIN_VALUE, 1, errors));
    assertEquals(0, ArithmeticDefinitions.modulo(Long.MIN_VALUE, 2, errors));
    assertFalse(errors.takeFailure());
  }

  @Test
  void arithmeticRecordsOverflowWithoutThrowing() {
    ErrorSink errors = new ErrorSink();
    long max = Long.MAX_VALUE;
    long min = Long.MIN_VALUE;
    ArithmeticDefinitions.add(max, 1, errors);
    assertTrue(errors.takeFailure());
    ArithmeticDefinitions.subtract(min, 1, errors);
    assertTrue(errors.takeFailure());
    ArithmeticDefinitions.multiply(4611686018427387904L, 2, errors);
    assertTrue(errors.takeFailure());
    ArithmeticDefinitions.multiply(min, -1, errors);
    assertTrue(errors.takeFailure());
    ArithmeticDefinitions.divide(min, -1, errors);
    assertTrue(errors.takeFailure());
    ArithmeticDefinitions.modulo(min, -1, errors);
    assertTrue(errors.takeFailure());
    ArithmeticDefinitions.negate(min, errors);
    assertTrue(errors.takeFailure());
    ArithmeticDefinitions.divide(1, 0, errors);
    assertTrue(errors.takeFailure());
    ArithmeticDefinitions.modulo(1, 0, errors);
    assertTrue(errors.takeFailure());
    // In-range edges do not fail.
    assertEquals(max, ArithmeticDefinitions.add(max - 1, 1, errors));
    assertEquals(min, ArithmeticDefinitions.subtract(min + 1, 1, errors));
    assertEquals(min, ArithmeticDefinitions.multiply(min, 1, errors));
    assertEquals(min, ArithmeticDefinitions.multiply(-4611686018427387904L, 2, errors));
    assertEquals(0, ArithmeticDefinitions.multiply(min, 0, errors));
    assertEquals(-max, ArithmeticDefinitions.negate(max, errors));
    assertFalse(errors.takeFailure());
  }

  @Test
  void arithmeticDefinitionsPassTheCheckedShape() {
    for (String method : java.util.List.of("add", "subtract", "multiply", "divide", "modulo")) {
      KernelBody body = KernelBodies.body("ArithmeticDefinitions", method);
      assertTrue(body.fallible(), method);
      assertEquals(java.util.List.of("long", "long", "ErrorSink"), body.parameterTypes(), method);
      assertEquals("long", body.returnType(), method);
    }
    KernelBody negate = KernelBodies.body("ArithmeticDefinitions", "negate");
    assertTrue(negate.fallible());
    assertEquals(java.util.List.of("long", "ErrorSink"), negate.parameterTypes());
  }

  @Test
  void arithmeticDefinitionsEqualTheNativeFixture() {
    int checked = 0;
    ErrorSink errors = new ErrorSink();
    for (String kind : java.util.List.of("arith", "arith-error")) {
      for (String[] record : ExpressionCases.records(kind)) {
        Long left = ExpressionCases.int64(record[1]);
        Long right = ExpressionCases.int64(record[2]);
        String label = String.join(" ", record);
        if (left == null || right == null) {
          // The propagating null rule never calls the definition; native gives null.
          assertEquals("arith", kind, label);
          assertTrue(ExpressionCases.isNull(record[3]), label);
          continue;
        }
        long value =
            switch (record[0]) {
              case "ADD" -> ArithmeticDefinitions.add(left, right, errors);
              case "SUBTRACT" -> ArithmeticDefinitions.subtract(left, right, errors);
              case "MULTIPLY" -> ArithmeticDefinitions.multiply(left, right, errors);
              case "DIVIDE" -> ArithmeticDefinitions.divide(left, right, errors);
              case "MODULO" -> ArithmeticDefinitions.modulo(left, right, errors);
              default -> throw new AssertionError(record[0]);
            };
        boolean failed = errors.takeFailure();
        if (kind.equals("arith")) {
          assertFalse(failed, label);
          assertEquals(ExpressionCases.int64(record[3]), value, label);
        } else {
          assertTrue(failed, label);
          FunctionValueException failure =
              switch (record[0]) {
                case "ADD" -> ArithmeticDefinitions.addFailure(left, right);
                case "SUBTRACT" -> ArithmeticDefinitions.subtractFailure(left, right);
                case "MULTIPLY" -> ArithmeticDefinitions.multiplyFailure(left, right);
                case "DIVIDE" -> ArithmeticDefinitions.divideFailure(left, right);
                default -> ArithmeticDefinitions.moduloFailure(left, right);
              };
          assertEquals(record[3], failure.nativeMessage(), label);
        }
        checked++;
      }
    }
    assertEquals(5 * 81, checked);
    for (String[] record : ExpressionCases.records("negate")) {
      if (!ExpressionCases.isNull(record[0])) {
        assertEquals(
            ExpressionCases.int64(record[1]),
            ArithmeticDefinitions.negate(ExpressionCases.int64(record[0]), errors));
        assertFalse(errors.takeFailure());
      }
    }
    for (String[] record : ExpressionCases.records("negate-error")) {
      long operand = ExpressionCases.int64(record[0]);
      ArithmeticDefinitions.negate(operand, errors);
      assertTrue(errors.takeFailure());
      assertEquals(record[1], ArithmeticDefinitions.negateFailure(operand).nativeMessage());
    }
  }

  @Test
  void orDefinitionEqualsTheNativeFixture() {
    Map<String, String> bools = new LinkedHashMap<>();
    for (String[] row : ExpressionCases.records("row")) {
      bools.put(row[0], row[4]);
    }
    for (String[] record : ExpressionCases.records("or")) {
      Boolean left = ExpressionCases.truth(bools.get(record[0]));
      Boolean right = ExpressionCases.truth(bools.get(record[1]));
      boolean leftValue = left != null && left;
      boolean rightValue = right != null && right;
      boolean valid =
          (left != null && right != null)
              || (left != null && leftValue)
              || (right != null && rightValue);
      Boolean expected = ExpressionCases.truth(record[2]);
      if (expected == null) {
        assertFalse(valid, String.join(" ", record));
      } else {
        assertTrue(valid, String.join(" ", record));
        assertEquals(
            expected, BooleanDefinitions.or(leftValue, rightValue), String.join(" ", record));
      }
    }
  }

  @Test
  void companionsReturnNativeMessages() {
    long max = Long.MAX_VALUE;
    long min = Long.MIN_VALUE;
    assertEquals(
        "Overflow exception: Value 9223372036854775807 + 1 is not within INT64 range.",
        ArithmeticDefinitions.addFailure(max, 1).nativeMessage());
    assertEquals(
        "Overflow exception: Value -9223372036854775808 - 1 is not within INT64 range.",
        ArithmeticDefinitions.subtractFailure(min, 1).nativeMessage());
    assertEquals(
        "Overflow exception: Value 4611686018427387904 * 2 is not within INT64 range.",
        ArithmeticDefinitions.multiplyFailure(4611686018427387904L, 2).nativeMessage());
    assertEquals(
        "Runtime exception: Divide by zero.",
        ArithmeticDefinitions.divideFailure(5, 0).nativeMessage());
    assertEquals(
        "Overflow exception: Value -9223372036854775808 / -1 is not within INT64 range.",
        ArithmeticDefinitions.divideFailure(min, -1).nativeMessage());
    assertEquals(
        "Runtime exception: Modulo by zero.",
        ArithmeticDefinitions.moduloFailure(5, 0).nativeMessage());
    assertEquals(
        "Overflow exception: Value -9223372036854775808 % -1 is not within INT64 range.",
        ArithmeticDefinitions.moduloFailure(min, -1).nativeMessage());
    assertEquals(
        "Overflow exception: Value -9223372036854775808 cannot be negated within INT64 range.",
        ArithmeticDefinitions.negateFailure(min).nativeMessage());
    assertEquals(
        FunctionValueException.Kind.OVERFLOW, ArithmeticDefinitions.addFailure(1, 1).kind());
    assertEquals(
        FunctionValueException.Kind.RUNTIME, ArithmeticDefinitions.divideFailure(1, 0).kind());
  }

  @Test
  void isNotNullMatchesTheNativeFixture() {
    for (String[] record : ExpressionCases.records("is-not-null")) {
      boolean expected = ExpressionCases.truth(record[2]);
      assertEquals(expected, NullDefinitions.isNotNull(expected), String.join(" ", record));
    }
  }

  @Test
  void containsMatchesTheNativeFixture() {
    Map<String, byte[]> strings = new LinkedHashMap<>();
    for (String[] row : ExpressionCases.records("row")) {
      strings.put(row[0], ExpressionCases.bytes(row[3]));
    }
    // A beyond-native record holds native's false and Ladybug4j's true for an empty needle
    // (change 135.17, D4); the expected value is the last field of both kinds.
    List<String[]> records = new ArrayList<>(ExpressionCases.records("contains"));
    List<String[]> beyond = ExpressionCases.records("contains-beyond-native");
    assertEquals(8, beyond.size());
    records.addAll(beyond);
    for (String[] record : records) {
      byte[] haystack = strings.get(record[0]);
      byte[] needle = strings.get(record[1]);
      if (haystack == null || needle == null) {
        continue;
      }
      if (record.length == 4) {
        assertEquals(0, needle.length, String.join(" ", record));
        assertFalse(ExpressionCases.truth(record[2]), String.join(" ", record));
      }
      assertEquals(
          ExpressionCases.truth(record[record.length - 1]),
          StringDefinitions.contains(
              MemorySegment.ofArray(haystack),
              0,
              haystack.length,
              MemorySegment.ofArray(needle),
              0,
              needle.length),
          String.join(" ", record));
    }
  }

  @Test
  void toDateMatchesTheNativeFixtureAndRecordsNoFailureOnSuccess() {
    ErrorSink errors = new ErrorSink();
    for (String[] record : ExpressionCases.records("to-date")) {
      byte[] bytes = ExpressionCases.bytes(record[0]);
      if (bytes == null) {
        continue;
      }
      int days = DateDefinitions.toDate(MemorySegment.ofArray(bytes), 0, bytes.length, errors);
      Integer expected = ExpressionCases.int32(record[1]);
      assertEquals(expected, days, String.join(" ", record));
      assertFalse(errors.takeFailure(), String.join(" ", record));
    }
  }

  @Test
  void fallibleDefinitionRecordsOneFailureWithoutThrowing() {
    byte[] bytes = "1990-13-01".getBytes(java.nio.charset.StandardCharsets.UTF_8);
    ErrorSink errors = new ErrorSink();
    MemorySegment segment = MemorySegment.ofArray(bytes);
    int value = DateDefinitions.toDate(segment, 0, bytes.length, errors);
    assertEquals(DateParser.INVALID, value);
    assertTrue(errors.takeFailure());
    assertFalse(errors.takeFailure(), "takeFailure clears the recorded failure");
    FunctionValueException failure = DateDefinitions.toDateFailure(segment, 0, bytes.length);
    assertEquals(
        "Error occurred during parsing date. Given: \"1990-13-01\"."
            + " Expected format: (YYYY-MM-DD)",
        failure.getMessage());
  }

  private static boolean compareInt64(String operator, long left, long right) {
    return switch (operator) {
      case "EQUALS" -> ComparisonDefinitions.equalsInt64(left, right);
      case "NOT_EQUALS" -> ComparisonDefinitions.notEqualsInt64(left, right);
      case "LESS_THAN" -> ComparisonDefinitions.lessThanInt64(left, right);
      case "LESS_THAN_EQUALS" -> ComparisonDefinitions.lessThanEqualsInt64(left, right);
      case "GREATER_THAN" -> ComparisonDefinitions.greaterThanInt64(left, right);
      case "GREATER_THAN_EQUALS" -> ComparisonDefinitions.greaterThanEqualsInt64(left, right);
      default -> throw new AssertionError(operator);
    };
  }

  private static boolean compareInt32(String operator, int left, int right) {
    return switch (operator) {
      case "EQUALS" -> ComparisonDefinitions.equalsInt32(left, right);
      case "NOT_EQUALS" -> ComparisonDefinitions.notEqualsInt32(left, right);
      case "LESS_THAN" -> ComparisonDefinitions.lessThanInt32(left, right);
      case "LESS_THAN_EQUALS" -> ComparisonDefinitions.lessThanEqualsInt32(left, right);
      case "GREATER_THAN" -> ComparisonDefinitions.greaterThanInt32(left, right);
      case "GREATER_THAN_EQUALS" -> ComparisonDefinitions.greaterThanEqualsInt32(left, right);
      default -> throw new AssertionError(operator);
    };
  }

  private static boolean compareBool(String operator, boolean left, boolean right) {
    return switch (operator) {
      case "EQUALS" -> ComparisonDefinitions.equalsBool(left, right);
      case "NOT_EQUALS" -> ComparisonDefinitions.notEqualsBool(left, right);
      case "LESS_THAN" -> ComparisonDefinitions.lessThanBool(left, right);
      case "LESS_THAN_EQUALS" -> ComparisonDefinitions.lessThanEqualsBool(left, right);
      case "GREATER_THAN" -> ComparisonDefinitions.greaterThanBool(left, right);
      case "GREATER_THAN_EQUALS" -> ComparisonDefinitions.greaterThanEqualsBool(left, right);
      default -> throw new AssertionError(operator);
    };
  }

  private static boolean compareString(String operator, byte[] left, byte[] right) {
    MemorySegment l = MemorySegment.ofArray(left);
    MemorySegment r = MemorySegment.ofArray(right);
    return switch (operator) {
      case "EQUALS" -> ComparisonDefinitions.equalsString(l, 0, left.length, r, 0, right.length);
      case "NOT_EQUALS" ->
          ComparisonDefinitions.notEqualsString(l, 0, left.length, r, 0, right.length);
      case "LESS_THAN" ->
          ComparisonDefinitions.lessThanString(l, 0, left.length, r, 0, right.length);
      case "LESS_THAN_EQUALS" ->
          ComparisonDefinitions.lessThanEqualsString(l, 0, left.length, r, 0, right.length);
      case "GREATER_THAN" ->
          ComparisonDefinitions.greaterThanString(l, 0, left.length, r, 0, right.length);
      case "GREATER_THAN_EQUALS" ->
          ComparisonDefinitions.greaterThanEqualsString(l, 0, left.length, r, 0, right.length);
      default -> throw new AssertionError(operator);
    };
  }

  @Test
  void hashDefinitionsEqualThePinnedKeyHashValues() {
    assertEquals(0, HashDefinitions.hashInteger(0));
    assertEquals(0x4179b061e0c0e0d0L, HashDefinitions.hashBool(true));
    assertEquals(0, HashDefinitions.hashBool(false));
    long minusOne = 0x448e29ced4103459L;
    assertEquals(minusOne, HashDefinitions.hashInteger((byte) -1));
    assertEquals(minusOne, HashDefinitions.hashInteger((short) -1));
    assertEquals(minusOne, HashDefinitions.hashInteger(-1));
    assertEquals(minusOne, HashDefinitions.hashInteger(-1L));
    assertEquals(0xb1f5682a49918b94L, HashDefinitions.hashInteger((byte) -128));
    assertEquals(0, HashDefinitions.hashDouble(0.0));
    assertEquals(0, HashDefinitions.hashDouble(-0.0));
    assertEquals(0x17af14cfd2582833L, HashDefinitions.hashDouble(1.5));
    assertEquals(0, HashDefinitions.hashFloat(0.0f));
    assertEquals(0, HashDefinitions.hashFloat(-0.0f));
    assertEquals(0x54e9ad955a18bd68L, HashDefinitions.hashFloat(-1.0f));
    assertEquals(
        StringKernels.murmurHash64(7) ^ StringKernels.murmurHash64(3),
        HashDefinitions.hashInternalId(3, 7));
    assertEquals(0xbf58476d1ce4e5b9L * 5 ^ 9, HashDefinitions.combine(5, 9));
    byte[] bytes = "abc".getBytes(StandardCharsets.UTF_8);
    MemorySegment segment = MemorySegment.ofArray(bytes);
    assertEquals(
        StringKernels.hash(segment, 0, 3, null), HashDefinitions.hashString(segment, 0, 3));
  }

  @Test
  void floatAndDoubleEqualityIsIeee() {
    assertTrue(ComparisonDefinitions.equalsFloat(-0.0f, 0.0f));
    assertTrue(ComparisonDefinitions.equalsDouble(-0.0, 0.0));
    assertFalse(ComparisonDefinitions.equalsFloat(Float.NaN, Float.NaN));
    assertFalse(ComparisonDefinitions.equalsDouble(Double.NaN, Double.NaN));
    assertTrue(ComparisonDefinitions.equalsDouble(1.5, 1.5));
    assertFalse(ComparisonDefinitions.equalsFloat(1.5f, 1.0f));
  }

  @Test
  void orderKeyNormalizationMatchesTheHandComputedPatterns() {
    assertEquals(Long.MIN_VALUE, OrderKeyDefinitions.normalizeInt64(0, 0));
    assertEquals(0, OrderKeyDefinitions.normalizeInt64(Long.MIN_VALUE, 0));
    assertEquals(~Long.MIN_VALUE, OrderKeyDefinitions.normalizeInt64(0, -1L));
    assertEquals(Integer.MIN_VALUE, OrderKeyDefinitions.normalizeInt32(0, 0));
    assertEquals(0, OrderKeyDefinitions.normalizeInt32(Integer.MIN_VALUE, 0));
    assertEquals(~Integer.MIN_VALUE, OrderKeyDefinitions.normalizeInt32(0, -1));
    assertEquals((short) 0x0001, OrderKeyDefinitions.normalizeBool(true, 0));
    assertEquals((short) 0x0000, OrderKeyDefinitions.normalizeBool(false, 0));
    assertEquals((short) 0xFFFE, OrderKeyDefinitions.normalizeBool(true, 0xFFFF));
    assertEquals((short) 0xFFFF, OrderKeyDefinitions.normalizeBool(false, 0xFFFF));
  }
}
