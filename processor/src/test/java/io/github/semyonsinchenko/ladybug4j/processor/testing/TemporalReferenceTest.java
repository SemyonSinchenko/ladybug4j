package io.github.semyonsinchenko.ladybug4j.processor.testing;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.function.testing.ExpressionCases;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RowReferenceEvaluator.Date;
import io.github.semyonsinchenko.ladybug4j.processor.testing.RowReferenceEvaluator.Timestamp;
import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * The row oracle's temporal casts (change 124, design D7) against the native expression fixture:
 * every {@code temporal-cast} value, every {@code temporal-cast-beyond-native} message, and every
 * {@code temporal-mixed} comparison through native's common type.
 */
class TemporalReferenceTest {

  /** Native's common type of each mixed pair the fixture compares. */
  private static final Map<String, LogicalTypeId> COMMON =
      Map.of(
          "DATE TIMESTAMP", LogicalTypeId.TIMESTAMP,
          "DATE TIMESTAMP_NS", LogicalTypeId.TIMESTAMP_NS,
          "DATE TIMESTAMP_SEC", LogicalTypeId.TIMESTAMP_SEC,
          "DATE TIMESTAMP_TZ", LogicalTypeId.TIMESTAMP_TZ,
          "TIMESTAMP_MS TIMESTAMP_NS", LogicalTypeId.TIMESTAMP_NS,
          "TIMESTAMP_NS TIMESTAMP", LogicalTypeId.TIMESTAMP,
          "TIMESTAMP_SEC TIMESTAMP_MS", LogicalTypeId.TIMESTAMP_MS,
          "TIMESTAMP_TZ TIMESTAMP", LogicalTypeId.TIMESTAMP,
          "TIMESTAMP_TZ TIMESTAMP_NS", LogicalTypeId.TIMESTAMP_NS);

  @Test
  void castsEqualTheNativeFixture() {
    int checked = 0;
    for (String[] record : ExpressionCases.records("temporal-cast")) {
      if (ExpressionCases.isNull(record[2])) {
        continue;
      }
      Object result =
          TemporalReference.cast(
              value(LogicalTypeId.valueOf(record[0]), Long.parseLong(record[2])),
              LogicalTypeId.valueOf(record[1]));
      assertEquals(Long.parseLong(record[3]), raw(result), String.join(" ", record));
      checked++;
    }
    for (String[] record : ExpressionCases.records("temporal-cast-beyond-native")) {
      Object operand = value(LogicalTypeId.valueOf(record[0]), Long.parseLong(record[2]));
      FunctionValueException failure =
          assertThrows(
              FunctionValueException.class,
              () -> TemporalReference.cast(operand, LogicalTypeId.valueOf(record[1])),
              String.join(" ", record));
      assertEquals(record[5], failure.nativeMessage(), String.join(" ", record));
      checked++;
    }
    assertEquals(465, checked);
  }

  @Test
  void mixedComparisonsEqualTheNativeFixture() {
    int checked = 0;
    for (String[] record : ExpressionCases.records("temporal-mixed")) {
      if (ExpressionCases.isNull(record[3]) || ExpressionCases.isNull(record[4])) {
        continue;
      }
      LogicalTypeId left = LogicalTypeId.valueOf(record[0]);
      LogicalTypeId right = LogicalTypeId.valueOf(record[1]);
      LogicalTypeId common = COMMON.get(record[0] + " " + record[1]);
      long l = raw(common(value(left, Long.parseLong(record[3])), left, common));
      long r = raw(common(value(right, Long.parseLong(record[4])), right, common));
      int order = Long.compare(l, r);
      boolean result =
          switch (record[2]) {
            case "EQUALS" -> order == 0;
            case "NOT_EQUALS" -> order != 0;
            case "LESS_THAN" -> order < 0;
            case "LESS_THAN_EQUALS" -> order <= 0;
            case "GREATER_THAN" -> order > 0;
            case "GREATER_THAN_EQUALS" -> order >= 0;
            default -> throw new AssertionError(record[2]);
          };
      assertEquals(ExpressionCases.truth(record[5]), result, String.join(" ", record));
      checked++;
    }
    assertEquals(864, checked);
  }

  @Test
  void valuesBeforeTheEpochTruncateOrFloor() {
    assertEquals(
        new Timestamp(LogicalTypeId.TIMESTAMP_MS, 0),
        TemporalReference.cast(
            new Timestamp(LogicalTypeId.TIMESTAMP, -1), LogicalTypeId.TIMESTAMP_MS));
    assertEquals(
        new Date(-1),
        TemporalReference.cast(new Timestamp(LogicalTypeId.TIMESTAMP, -1), LogicalTypeId.DATE));
    assertEquals(
        new Date(0),
        TemporalReference.cast(new Timestamp(LogicalTypeId.TIMESTAMP_NS, -1), LogicalTypeId.DATE));
  }

  private static Object common(Object value, LogicalTypeId type, LogicalTypeId common) {
    return type == common ? value : TemporalReference.cast(value, common);
  }

  private static Object value(LogicalTypeId type, long raw) {
    return type == LogicalTypeId.DATE ? new Date(Math.toIntExact(raw)) : new Timestamp(type, raw);
  }

  private static long raw(Object value) {
    return switch (value) {
      case Date date -> date.days();
      case Timestamp timestamp -> timestamp.value();
      default -> throw new AssertionError(value);
    };
  }
}
