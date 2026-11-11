package io.github.semyonsinchenko.ladybug4j.function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.function.scalar.FunctionValueException;
import io.github.semyonsinchenko.ladybug4j.function.scalar.TimestampScalars;
import io.github.semyonsinchenko.ladybug4j.function.testing.ExpressionCases;
import org.junit.jupiter.api.Test;

/**
 * Bind-time folding of the temporal casts (change 124) against the native expression fixture: every
 * {@code temporal-cast} value and, beyond native, every {@code temporal-cast-beyond-native}
 * message.
 */
class TimestampScalarsTest {

  @Test
  void everyFixtureCastFoldsAsNative() {
    int checked = 0;
    for (String[] record : ExpressionCases.records("temporal-cast")) {
      if (ExpressionCases.isNull(record[2])) {
        continue;
      }
      assertEquals(
          Long.parseLong(record[3]),
          TimestampScalars.cast(
              LogicalTypeId.valueOf(record[0]),
              LogicalTypeId.valueOf(record[1]),
              Long.parseLong(record[2])),
          String.join(" ", record));
      checked++;
    }
    for (String[] record : ExpressionCases.records("temporal-cast-beyond-native")) {
      FunctionValueException failure =
          assertThrows(
              FunctionValueException.class,
              () ->
                  TimestampScalars.cast(
                      LogicalTypeId.valueOf(record[0]),
                      LogicalTypeId.valueOf(record[1]),
                      Long.parseLong(record[2])),
              String.join(" ", record));
      assertEquals(record[5], failure.nativeMessage(), String.join(" ", record));
      checked++;
    }
    assertEquals(465, checked);
  }

  @Test
  void identityAndNonTemporalTypes() {
    assertEquals(
        -5, TimestampScalars.cast(LogicalTypeId.TIMESTAMP_NS, LogicalTypeId.TIMESTAMP_NS, -5));
    assertEquals(7, TimestampScalars.cast(LogicalTypeId.TIMESTAMP_TZ, LogicalTypeId.TIMESTAMP, 7));
    assertThrows(
        IllegalArgumentException.class,
        () -> TimestampScalars.cast(LogicalTypeId.INT64, LogicalTypeId.TIMESTAMP, 0));
  }
}
