package io.github.semyonsinchenko.ladybug4j.common.types;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.common.compat.StableCodes;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.SerializedLogicalType;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.UnsupportedFormatException;
import java.util.HashSet;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** Native type codes of {@code src/include/common/types/types.h} at {@code v0.21.1} (task 2.1). */
class LogicalTypeTest {

  /** {@code enum class LogicalTypeID}: name, code, and {@code getPhysicalType} result. */
  private static final Object[][] LOGICAL = {
    {"ANY", 0, "ANY"},
    {"NODE", 10, "STRUCT"},
    {"REL", 11, "STRUCT"},
    {"RECURSIVE_REL", 12, "STRUCT"},
    {"SERIAL", 13, "INT64"},
    {"BOOL", 22, "BOOL"},
    {"INT64", 23, "INT64"},
    {"INT32", 24, "INT32"},
    {"INT16", 25, "INT16"},
    {"INT8", 26, "INT8"},
    {"UINT64", 27, "UINT64"},
    {"UINT32", 28, "UINT32"},
    {"UINT16", 29, "UINT16"},
    {"UINT8", 30, "UINT8"},
    {"INT128", 31, "INT128"},
    {"DOUBLE", 32, "DOUBLE"},
    {"FLOAT", 33, "FLOAT"},
    {"DATE", 34, "INT32"},
    {"TIMESTAMP", 35, "INT64"},
    {"TIMESTAMP_SEC", 36, "INT64"},
    {"TIMESTAMP_MS", 37, "INT64"},
    {"TIMESTAMP_NS", 38, "INT64"},
    {"TIMESTAMP_TZ", 39, "INT64"},
    {"INTERVAL", 40, "INTERVAL"},
    {"DECIMAL", 41, null},
    {"INTERNAL_ID", 42, "INTERNAL_ID"},
    {"UINT128", 43, "UINT128"},
    {"STRING", 50, "STRING"},
    {"BLOB", 51, "STRING"},
    {"LIST", 52, "LIST"},
    {"ARRAY", 53, "ARRAY"},
    {"STRUCT", 54, "STRUCT"},
    {"MAP", 55, "LIST"},
    {"UNION", 56, "STRUCT"},
    {"POINTER", 58, "POINTER"},
    {"UUID", 59, "INT128"},
    {"JSON", 60, "JSON"},
  };

  @Test
  void logicalCodesNamesAndPhysicalTypesMatchTheTagHeader() {
    assertEquals(LOGICAL.length, LogicalTypeId.values().length);
    Set<Integer> codes = new HashSet<>();
    for (Object[] row : LOGICAL) {
      LogicalTypeId id = StableCodes.byCode(LogicalTypeId.class, (Integer) row[1]);
      assertEquals(row[0], id.stableName());
      assertEquals(row[0], id.name());
      if (row[2] == null) {
        assertNull(id.physicalType());
      } else {
        assertEquals(row[2], id.physicalType().name(), id.name());
      }
      assertEquals(
          true, SerializedLogicalType.isKnownLogicalCode(id.stableCode()), id + " code is known");
      codes.add(id.stableCode());
    }
    assertEquals(LOGICAL.length, codes.size());
  }

  @Test
  void physicalCodesMatchTheSerializedVocabulary() {
    for (PhysicalTypeId id : PhysicalTypeId.values()) {
      assertEquals(true, SerializedLogicalType.isKnownPhysicalCode(id.stableCode()), id.name());
      assertEquals(
          id.name(),
          new SerializedLogicalType(0, id.stableCode(), 0).physicalName(),
          "physical name of code " + id.stableCode());
    }
    assertEquals(2, PhysicalTypeId.INT64.stableCode());
    assertEquals(14, PhysicalTypeId.INTERNAL_ID.stableCode());
    assertEquals(20, PhysicalTypeId.STRING.stableCode());
  }

  @Test
  void validTypeOrderFollowsGetAllValidLogicTypeIds() {
    assertEquals(34, LogicalTypeId.ALL_VALID.size());
    assertEquals(LogicalTypeId.INTERNAL_ID, LogicalTypeId.ALL_VALID.get(0));
    assertEquals(LogicalTypeId.UNION, LogicalTypeId.ALL_VALID.get(33));
    assertEquals(new HashSet<>(LogicalTypeId.ALL_VALID).size(), LogicalTypeId.ALL_VALID.size());
  }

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
