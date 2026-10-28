package io.github.semyonsinchenko.ladybug4j.common.compat.ser;

import static org.junit.jupiter.api.Assertions.assertEquals;

import java.util.Map;
import org.junit.jupiter.api.Test;

/**
 * Known-code ranges, names, and payload widths of the serialized type vocabulary for every {@code
 * uint8} code. The expected values are the pre-table definitions, kept literal so that backing the
 * vocabulary with the contract tables provably changes nothing.
 */
class SerializedLogicalTypeTest {

  private static final Map<Integer, String> LOGICAL_NAMES =
      Map.ofEntries(
          Map.entry(0, "ANY"),
          Map.entry(10, "NODE"),
          Map.entry(11, "REL"),
          Map.entry(12, "RECURSIVE_REL"),
          Map.entry(13, "SERIAL"),
          Map.entry(22, "BOOL"),
          Map.entry(23, "INT64"),
          Map.entry(24, "INT32"),
          Map.entry(25, "INT16"),
          Map.entry(26, "INT8"),
          Map.entry(27, "UINT64"),
          Map.entry(28, "UINT32"),
          Map.entry(29, "UINT16"),
          Map.entry(30, "UINT8"),
          Map.entry(31, "INT128"),
          Map.entry(32, "DOUBLE"),
          Map.entry(33, "FLOAT"),
          Map.entry(34, "DATE"),
          Map.entry(35, "TIMESTAMP"),
          Map.entry(36, "TIMESTAMP_SEC"),
          Map.entry(37, "TIMESTAMP_MS"),
          Map.entry(38, "TIMESTAMP_NS"),
          Map.entry(39, "TIMESTAMP_TZ"),
          Map.entry(40, "INTERVAL"),
          Map.entry(41, "DECIMAL"),
          Map.entry(42, "INTERNAL_ID"),
          Map.entry(43, "UINT128"),
          Map.entry(50, "STRING"),
          Map.entry(51, "BLOB"),
          Map.entry(52, "LIST"),
          Map.entry(53, "ARRAY"),
          Map.entry(54, "STRUCT"),
          Map.entry(55, "MAP"),
          Map.entry(56, "UNION"),
          Map.entry(58, "POINTER"),
          Map.entry(59, "UUID"),
          Map.entry(60, "JSON"));

  private static final Map<Integer, String> PHYSICAL_NAMES =
      Map.ofEntries(
          Map.entry(0, "ANY"),
          Map.entry(1, "BOOL"),
          Map.entry(2, "INT64"),
          Map.entry(3, "INT32"),
          Map.entry(4, "INT16"),
          Map.entry(5, "INT8"),
          Map.entry(6, "UINT64"),
          Map.entry(7, "UINT32"),
          Map.entry(8, "UINT16"),
          Map.entry(9, "UINT8"),
          Map.entry(10, "INT128"),
          Map.entry(11, "DOUBLE"),
          Map.entry(12, "FLOAT"),
          Map.entry(13, "INTERVAL"),
          Map.entry(14, "INTERNAL_ID"),
          Map.entry(15, "ALP_EXCEPTION_FLOAT"),
          Map.entry(16, "ALP_EXCEPTION_DOUBLE"),
          Map.entry(17, "UINT128"),
          Map.entry(20, "STRING"),
          Map.entry(21, "JSON"),
          Map.entry(22, "LIST"),
          Map.entry(23, "ARRAY"),
          Map.entry(24, "STRUCT"),
          Map.entry(25, "POINTER"));

  private static boolean previousKnownLogical(int code) {
    return code == 0
        || code >= 10 && code <= 13
        || code >= 22 && code <= 43
        || code >= 50 && code <= 56
        || code >= 58 && code <= 60;
  }

  private static boolean previousKnownPhysical(int code) {
    return code >= 0 && code <= 17 || code >= 20 && code <= 25;
  }

  private static int previousFixedPayloadBytes(int code) {
    return switch (code) {
      case 1, 5, 9 -> 1;
      case 4, 8 -> 2;
      case 12, 3, 7 -> 4;
      case 11, 2, 6 -> 8;
      default -> -1;
    };
  }

  @Test
  void everyByteCodeKeepsItsKnownStatusNameAndWidth() {
    for (int code = 0; code <= 255; code++) {
      assertEquals(
          previousKnownLogical(code), SerializedLogicalType.isKnownLogicalCode(code), "" + code);
      assertEquals(
          previousKnownPhysical(code), SerializedLogicalType.isKnownPhysicalCode(code), "" + code);
      SerializedLogicalType type = new SerializedLogicalType(code, code, 0);
      assertEquals(LOGICAL_NAMES.getOrDefault(code, "LOGICAL<" + code + ">"), type.logicalName());
      assertEquals(
          PHYSICAL_NAMES.getOrDefault(code, "PHYSICAL<" + code + ">"), type.physicalName());
      assertEquals(
          previousFixedPayloadBytes(code),
          SerializedLogicalType.fixedPayloadBytes(code),
          "" + code);
    }
    assertEquals(LOGICAL_NAMES.size(), countKnown(true));
    assertEquals(PHYSICAL_NAMES.size(), countKnown(false));
  }

  @Test
  void onlyInt64AndStringBodiesAreDecodable() {
    assertEquals(true, new SerializedLogicalType(23, 2, 0).decodableValueBody());
    assertEquals(true, new SerializedLogicalType(50, 20, 0).decodableValueBody());
    assertEquals(false, new SerializedLogicalType(23, 2, 1).decodableValueBody());
    assertEquals(false, new SerializedLogicalType(23, 3, 0).decodableValueBody());
    assertEquals(false, new SerializedLogicalType(34, 3, 0).decodableValueBody());
    assertEquals("DATE(INT32)", new SerializedLogicalType(34, 3, 0).toString());
  }

  private static int countKnown(boolean logical) {
    int count = 0;
    for (int code = 0; code <= 255; code++) {
      if (logical
          ? SerializedLogicalType.isKnownLogicalCode(code)
          : SerializedLogicalType.isKnownPhysicalCode(code)) {
        count++;
      }
    }
    return count;
  }
}
