package io.github.semyonsinchenko.ladybug4j.common.types;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.SerializedLogicalType;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.LogicalTypeUtils;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Lookups, diagnostic names, and native predicates over the contract type tables. */
class LogicalTypeUtilsTest {

  @Test
  void everyRowRoundTripsThroughItsCode() {
    for (LogicalTypeId id : LogicalTypeId.values()) {
      assertSame(id, LogicalTypeUtils.logicalByCode(id.nativeCode()));
      assertEquals(id.name(), LogicalTypeUtils.nameOrUnknown(id.nativeCode()));
    }
    for (PhysicalTypeId id : PhysicalTypeId.values()) {
      assertSame(id, LogicalTypeUtils.physicalByCode(id.nativeCode()));
      assertEquals(id.name(), LogicalTypeUtils.physicalNameOrUnknown(id.nativeCode()));
    }
  }

  @Test
  void unknownCodesFailLookupsAndRenderFallbackNames() {
    int unknownLogical = 0;
    int unknownPhysical = 0;
    for (int code = -1; code <= 256; code++) {
      int value = code;
      if (!SerializedLogicalType.isKnownLogicalCode(code)) {
        unknownLogical++;
        assertNull(LogicalTypeUtils.logicalOrNull(code));
        FormatException e =
            assertThrows(FormatException.class, () -> LogicalTypeUtils.logicalByCode(value));
        assertEquals("unknown logical type code " + code, e.getMessage());
        assertEquals("LOGICAL<" + code + ">", LogicalTypeUtils.nameOrUnknown(code));
      }
      if (!SerializedLogicalType.isKnownPhysicalCode(code)) {
        unknownPhysical++;
        assertNull(LogicalTypeUtils.physicalOrNull(code));
        FormatException e =
            assertThrows(FormatException.class, () -> LogicalTypeUtils.physicalByCode(value));
        assertEquals("unknown physical type code " + code, e.getMessage());
        assertEquals("PHYSICAL<" + code + ">", LogicalTypeUtils.physicalNameOrUnknown(code));
      }
    }
    assertEquals(258 - LogicalTypeId.values().length, unknownLogical);
    assertEquals(258 - PhysicalTypeId.values().length, unknownPhysical);
    assertEquals("LOGICAL<57>", LogicalTypeUtils.nameOrUnknown(57));
    assertEquals("PHYSICAL<18>", LogicalTypeUtils.physicalNameOrUnknown(18));
  }

  @Test
  void validTypeOrderFollowsGetAllValidLogicTypeIds() {
    assertEquals(34, LogicalTypeUtils.ALL_VALID.size());
    assertEquals(LogicalTypeId.INTERNAL_ID, LogicalTypeUtils.ALL_VALID.get(0));
    assertEquals(LogicalTypeId.UNION, LogicalTypeUtils.ALL_VALID.get(33));
    assertEquals(
        new HashSet<>(LogicalTypeUtils.ALL_VALID).size(), LogicalTypeUtils.ALL_VALID.size());
    Set<LogicalTypeId> missing = EnumSet.allOf(LogicalTypeId.class);
    LogicalTypeUtils.ALL_VALID.forEach(missing::remove);
    assertEquals(
        EnumSet.of(LogicalTypeId.ANY, LogicalTypeId.DECIMAL, LogicalTypeId.POINTER), missing);
  }

  @Test
  void nestedAndNumericalFollowNative() {
    Set<LogicalTypeId> nested = EnumSet.noneOf(LogicalTypeId.class);
    Set<LogicalTypeId> numerical = EnumSet.noneOf(LogicalTypeId.class);
    for (LogicalTypeId id : LogicalTypeId.values()) {
      if (LogicalTypeUtils.isNested(id)) {
        nested.add(id);
      }
      if (LogicalTypeUtils.isNumerical(id)) {
        numerical.add(id);
      }
    }
    assertEquals(
        EnumSet.of(
            LogicalTypeId.STRUCT,
            LogicalTypeId.LIST,
            LogicalTypeId.ARRAY,
            LogicalTypeId.UNION,
            LogicalTypeId.MAP,
            LogicalTypeId.NODE,
            LogicalTypeId.REL,
            LogicalTypeId.RECURSIVE_REL),
        nested);
    assertEquals(
        EnumSet.of(
            LogicalTypeId.INT64,
            LogicalTypeId.INT32,
            LogicalTypeId.INT16,
            LogicalTypeId.INT8,
            LogicalTypeId.UINT64,
            LogicalTypeId.UINT32,
            LogicalTypeId.UINT16,
            LogicalTypeId.UINT8,
            LogicalTypeId.INT128,
            LogicalTypeId.UINT128,
            LogicalTypeId.DOUBLE,
            LogicalTypeId.FLOAT,
            LogicalTypeId.SERIAL,
            LogicalTypeId.DECIMAL),
        numerical);
  }
}
