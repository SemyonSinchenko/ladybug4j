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
    assertEquals(LogicalType.INT64, new SerializedLogicalType(23, 2, 0).toLogicalType());
    assertEquals(LogicalType.STRING, new SerializedLogicalType(50, 20, 0).toLogicalType());
    assertEquals(LogicalType.DATE, new SerializedLogicalType(34, 3, 0).toLogicalType());
    assertEquals(LogicalType.TIMESTAMP, new SerializedLogicalType(35, 2, 0).toLogicalType());
    assertEquals(LogicalType.BOOL, new SerializedLogicalType(22, 1, 0).toLogicalType());
    assertEquals("DATE", LogicalType.DATE.toString());
    assertEquals(PhysicalTypeId.INT32, LogicalType.DATE.physicalType());
  }

  @Test
  void unknownNestedDecimalAndUserDefinedIdentitiesAreRejected() {
    assertThrows(FormatException.class, () -> new SerializedLogicalType(57, 0, 0).toLogicalType());
    assertThrows(FormatException.class, () -> new SerializedLogicalType(23, 3, 0).toLogicalType());
    for (int nested : new int[] {10, 11, 12, 52, 53, 54, 55, 56}) {
      assertThrows(
          UnsupportedFormatException.class,
          () -> new SerializedLogicalType(nested, 24, 0).toLogicalType(),
          "nested code " + nested);
    }
    assertThrows(
        UnsupportedFormatException.class,
        () -> new SerializedLogicalType(41, 2, 0).toLogicalType());
    assertThrows(
        UnsupportedFormatException.class,
        () -> new SerializedLogicalType(23, 2, 1).toLogicalType());
    assertThrows(IllegalArgumentException.class, () -> LogicalType.of(LogicalTypeId.LIST));
    assertEquals("NODE", LogicalType.NODE.toString());
  }
}
