package io.github.semyonsinchenko.ladybug4j.common.types;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.SerializedLogicalType;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.UnsupportedFormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import org.junit.jupiter.api.Test;

/**
 * Mapping of serialized type identities to {@link LogicalType}. The native codes themselves are
 * pinned by {@code common.contract.TypesTest}.
 */
class LogicalTypeTest {

  @Test
  void serializedBenchmarkIdentitiesMap() {
    assertEquals(
        LogicalType.INT64, LogicalType.fromSerialized(new SerializedLogicalType(23, 2, 0)));
    assertEquals(
        LogicalType.STRING, LogicalType.fromSerialized(new SerializedLogicalType(50, 20, 0)));
    assertEquals(LogicalType.DATE, LogicalType.fromSerialized(new SerializedLogicalType(34, 3, 0)));
    assertEquals(
        LogicalType.TIMESTAMP, LogicalType.fromSerialized(new SerializedLogicalType(35, 2, 0)));
    assertEquals(LogicalType.BOOL, LogicalType.fromSerialized(new SerializedLogicalType(22, 1, 0)));
    assertEquals("DATE", LogicalType.DATE.toString());
    assertEquals(PhysicalTypeId.INT32, LogicalType.DATE.physicalType());
  }

  @Test
  void unknownNestedDecimalAndUserDefinedIdentitiesAreRejected() {
    assertThrows(
        FormatException.class,
        () -> LogicalType.fromSerialized(new SerializedLogicalType(57, 0, 0)));
    assertThrows(
        FormatException.class,
        () -> LogicalType.fromSerialized(new SerializedLogicalType(23, 3, 0)));
    for (int nested : new int[] {10, 11, 12, 52, 53, 54, 55, 56}) {
      assertThrows(
          UnsupportedFormatException.class,
          () -> LogicalType.fromSerialized(new SerializedLogicalType(nested, 24, 0)),
          "nested code " + nested);
    }
    assertThrows(
        UnsupportedFormatException.class,
        () -> LogicalType.fromSerialized(new SerializedLogicalType(41, 2, 0)));
    assertThrows(
        UnsupportedFormatException.class,
        () -> LogicalType.fromSerialized(new SerializedLogicalType(23, 2, 1)));
    assertThrows(IllegalArgumentException.class, () -> new LogicalType(LogicalTypeId.LIST));
    assertEquals("NODE", LogicalType.NODE.toString());
  }
}
