package io.github.semyonsinchenko.ladybug4j.common.contract;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.SerializedLogicalType;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.ArrowFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.ArrowFormatKind;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.TypeSupport;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.jupiter.api.Test;

/**
 * Pins the contract type tables against Ladybug {@code v0.22.1} (citations in {@code
 * fixtures/native-v49/provenance/contract-types-native-facts.md}) and the support assignment
 * against the archived changes.
 */
class TypesTest {

  /**
   * {@code enum class LogicalTypeID}: name, code, {@code getPhysicalType}, and {@code
   * setArrowFormat} format string (or the prefix of a parameterized format).
   */
  private static final Object[][] LOGICAL = {
    {"ANY", 0, "ANY", ""},
    {"NODE", 10, "STRUCT", "+s"},
    {"REL", 11, "STRUCT", "+s"},
    {"RECURSIVE_REL", 12, "STRUCT", "+s"},
    {"SERIAL", 13, "INT64", "l"},
    {"BOOL", 22, "BOOL", "b"},
    {"INT64", 23, "INT64", "l"},
    {"INT32", 24, "INT32", "i"},
    {"INT16", 25, "INT16", "s"},
    {"INT8", 26, "INT8", "c"},
    {"UINT64", 27, "UINT64", "L"},
    {"UINT32", 28, "UINT32", "I"},
    {"UINT16", 29, "UINT16", "S"},
    {"UINT8", 30, "UINT8", "C"},
    {"INT128", 31, "INT128", "d:38,0"},
    {"DOUBLE", 32, "DOUBLE", "g"},
    {"FLOAT", 33, "FLOAT", "f"},
    {"DATE", 34, "INT32", "tdD"},
    {"TIMESTAMP", 35, "INT64", "tsu:"},
    {"TIMESTAMP_SEC", 36, "INT64", "tss:"},
    {"TIMESTAMP_MS", 37, "INT64", "tsm:"},
    {"TIMESTAMP_NS", 38, "INT64", "tsn:"},
    {"TIMESTAMP_TZ", 39, "INT64", "tsu:UTC"},
    {"INTERVAL", 40, "INTERVAL", "tDu"},
    {"DECIMAL", 41, null, "d:"},
    {"INTERNAL_ID", 42, "INTERNAL_ID", "+s"},
    {"UINT128", 43, "UINT128", ""},
    {"STRING", 50, "STRING", "u"},
    {"BLOB", 51, "STRING", "z"},
    {"LIST", 52, "LIST", "+l"},
    {"ARRAY", 53, "ARRAY", "+w:"},
    {"STRUCT", 54, "STRUCT", "+s"},
    {"MAP", 55, "LIST", "+m"},
    {"UNION", 56, "STRUCT", "+ud:"},
    {"POINTER", 58, "POINTER", ""},
    {"UUID", 59, "INT128", "w:16"},
    {"JSON", 60, "JSON", ""},
  };

  /** {@code enum class PhysicalTypeID}: name, code, and {@code getFixedTypeSize} (-1 variable). */
  private static final Object[][] PHYSICAL = {
    {"ANY", 0, -1},
    {"BOOL", 1, 1},
    {"INT64", 2, 8},
    {"INT32", 3, 4},
    {"INT16", 4, 2},
    {"INT8", 5, 1},
    {"UINT64", 6, 8},
    {"UINT32", 7, 4},
    {"UINT16", 8, 2},
    {"UINT8", 9, 1},
    {"INT128", 10, 16},
    {"DOUBLE", 11, 8},
    {"FLOAT", 12, 4},
    {"INTERVAL", 13, 16},
    {"INTERNAL_ID", 14, 16},
    {"ALP_EXCEPTION_FLOAT", 15, 8},
    {"ALP_EXCEPTION_DOUBLE", 16, 12},
    {"UINT128", 17, 16},
    {"STRING", 20, -1},
    {"JSON", 21, 16},
    {"LIST", 22, -1},
    {"ARRAY", 23, -1},
    {"STRUCT", 24, -1},
    {"POINTER", 25, -1},
  };

  private static final Set<LogicalTypeId> QUERY =
      EnumSet.of(
          LogicalTypeId.NODE,
          LogicalTypeId.REL,
          LogicalTypeId.RECURSIVE_REL,
          LogicalTypeId.INTERNAL_ID,
          LogicalTypeId.BOOL,
          LogicalTypeId.INT64,
          LogicalTypeId.SERIAL,
          LogicalTypeId.INT32,
          LogicalTypeId.INT16,
          LogicalTypeId.INT8,
          LogicalTypeId.UINT64,
          LogicalTypeId.UINT32,
          LogicalTypeId.UINT16,
          LogicalTypeId.UINT8,
          LogicalTypeId.DOUBLE,
          LogicalTypeId.FLOAT,
          LogicalTypeId.DECIMAL,
          LogicalTypeId.INT128,
          LogicalTypeId.UINT128,
          LogicalTypeId.STRING,
          LogicalTypeId.DATE,
          LogicalTypeId.TIMESTAMP,
          LogicalTypeId.TIMESTAMP_SEC,
          LogicalTypeId.TIMESTAMP_MS,
          LogicalTypeId.TIMESTAMP_NS,
          LogicalTypeId.TIMESTAMP_TZ,
          LogicalTypeId.INTERVAL,
          LogicalTypeId.LIST,
          LogicalTypeId.ARRAY,
          LogicalTypeId.STRUCT,
          LogicalTypeId.MAP,
          LogicalTypeId.UNION,
          LogicalTypeId.BLOB,
          LogicalTypeId.UUID,
          LogicalTypeId.JSON);
  // Change 122 made the last scan-only rows queryable; the class stays in the vocabulary.
  private static final Set<LogicalTypeId> SCAN = EnumSet.noneOf(LogicalTypeId.class);
  private static final Set<LogicalTypeId> CATALOG =
      EnumSet.of(LogicalTypeId.ANY, LogicalTypeId.POINTER);
  private static final Set<LogicalTypeId> NONE = EnumSet.noneOf(LogicalTypeId.class);

  private static final Path CHANGES = Path.of("../openspec/changes");

  @Test
  void logicalCodesNamesPhysicalTypesAndArrowFormatsMatchTheTag() {
    assertEquals(LOGICAL.length, LogicalTypeId.values().length);
    Set<Integer> codes = new HashSet<>();
    for (Object[] row : LOGICAL) {
      LogicalTypeId id = LogicalTypeId.valueOf((String) row[0]);
      assertEquals(row[1], id.nativeCode(), id.name());
      if (row[2] == null) {
        assertNull(id.physicalType());
      } else {
        assertEquals(row[2], id.physicalType().name(), id.name());
      }
      assertEquals(row[3], id.arrowFormat().format(), id.name());
      assertTrue(SerializedLogicalType.isKnownLogicalCode(id.nativeCode()), id.name());
      codes.add(id.nativeCode());
    }
    assertEquals(LOGICAL.length, codes.size(), "codes are unique");
  }

  @Test
  void physicalCodesAndWidthsMatchTheTag() {
    assertEquals(PHYSICAL.length, PhysicalTypeId.values().length);
    Set<Integer> codes = new HashSet<>();
    for (Object[] row : PHYSICAL) {
      PhysicalTypeId id = PhysicalTypeId.valueOf((String) row[0]);
      assertEquals(row[1], id.nativeCode(), id.name());
      assertEquals(row[2], id.width(), id.name());
      assertEquals(1, id.alignment(), id.name());
      assertTrue(SerializedLogicalType.isKnownPhysicalCode(id.nativeCode()), id.name());
      codes.add(id.nativeCode());
    }
    assertEquals(PHYSICAL.length, codes.size(), "codes are unique");
    assertEquals(-1, Types.VARIABLE);
  }

  @Test
  void arrowFormatKindsSeparateFixedNestedParameterizedAndNonExportable() {
    for (ArrowFormat format : ArrowFormat.values()) {
      ArrowFormatKind expected =
          switch (format) {
            case NOT_EXPORTABLE -> ArrowFormatKind.NOT_EXPORTABLE;
            case LIST, MAP, STRUCT -> ArrowFormatKind.NESTED;
            case DECIMAL, FIXED_SIZE_LIST, UNION -> ArrowFormatKind.PARAMETERIZED;
            default -> ArrowFormatKind.FIXED;
          };
      assertEquals(expected, format.kind(), format.name());
      assertEquals(format == ArrowFormat.NOT_EXPORTABLE, format.format().isEmpty(), format.name());
    }
    for (LogicalTypeId id :
        List.of(
            LogicalTypeId.ANY, LogicalTypeId.POINTER, LogicalTypeId.UINT128, LogicalTypeId.JSON)) {
      assertEquals(ArrowFormatKind.NOT_EXPORTABLE, id.arrowFormat().kind(), id.name());
    }
    for (LogicalTypeId id :
        List.of(
            LogicalTypeId.DECIMAL,
            LogicalTypeId.LIST,
            LogicalTypeId.ARRAY,
            LogicalTypeId.MAP,
            LogicalTypeId.STRUCT,
            LogicalTypeId.UNION,
            LogicalTypeId.NODE,
            LogicalTypeId.REL,
            LogicalTypeId.RECURSIVE_REL,
            LogicalTypeId.INTERNAL_ID)) {
      ArrowFormatKind kind = id.arrowFormat().kind();
      assertTrue(
          kind == ArrowFormatKind.NESTED || kind == ArrowFormatKind.PARAMETERIZED, id.name());
    }
  }

  @Test
  void statusFollowsTheSupportClass() {
    assertEquals(SupportStatus.IMPLEMENTED, TypeSupport.QUERY.status());
    assertEquals(SupportStatus.PARTIAL, TypeSupport.SCAN.status());
    assertEquals(SupportStatus.PARTIAL, TypeSupport.CATALOG.status());
    assertEquals(SupportStatus.PLACEHOLDER, TypeSupport.NONE.status());
    // Change 123 removed RESULT: no row used it once INT128 became a query type.
    assertEquals(4, TypeSupport.values().length);
    for (TypeSupport support : TypeSupport.values()) {
      assertTrue(!support.scope().isBlank(), support.name());
    }
  }

  @Test
  void supportClassAssignmentIsUnchanged() {
    for (LogicalTypeId id : LogicalTypeId.values()) {
      TypeSupport expected =
          QUERY.contains(id)
              ? TypeSupport.QUERY
              : SCAN.contains(id)
                  ? TypeSupport.SCAN
                  : CATALOG.contains(id) ? TypeSupport.CATALOG : TypeSupport.NONE;
      assertEquals(expected, id.support(), id.name());
    }
    assertEquals(
        LogicalTypeId.values().length, QUERY.size() + SCAN.size() + CATALOG.size() + NONE.size());
    for (LogicalTypeId id : NONE) {
      assertEquals(TypeSupport.NONE, id.support(), id.name());
    }
  }

  @Test
  void provenanceNamesExactlyOneChangeDirectory() throws IOException {
    List<String> directories = new ArrayList<>();
    try (Stream<Path> archived = Files.list(CHANGES.resolve("archive"));
        Stream<Path> active = Files.list(CHANGES)) {
      archived.filter(Files::isDirectory).forEach(p -> directories.add(p.getFileName() + ""));
      active.filter(Files::isDirectory).forEach(p -> directories.add(p.getFileName() + ""));
    }
    for (LogicalTypeId id : LogicalTypeId.values()) {
      String change = id.since().replace('.', '-');
      String pattern = "(\\d{4}-\\d{2}-\\d{2}-)?" + change + "-[a-z].*";
      long matches = directories.stream().filter(name -> name.matches(pattern)).count();
      assertEquals(1, matches, id.name() + " since " + id.since());
    }
    assertEquals("19", LogicalTypeId.BOOL.since());
    for (LogicalTypeId id : List.of(LogicalTypeId.DOUBLE, LogicalTypeId.FLOAT)) {
      assertEquals("122", id.since(), id.name());
      assertEquals(TypeSupport.QUERY, id.support(), id.name());
    }
    for (LogicalTypeId id :
        List.of(
            LogicalTypeId.SERIAL,
            LogicalTypeId.INT32,
            LogicalTypeId.INT16,
            LogicalTypeId.INT8,
            LogicalTypeId.UINT64,
            LogicalTypeId.UINT32,
            LogicalTypeId.UINT16,
            LogicalTypeId.UINT8)) {
      assertEquals("121", id.since(), id.name());
      assertEquals(TypeSupport.QUERY, id.support(), id.name());
    }
    for (LogicalTypeId id :
        List.of(
            LogicalTypeId.TIMESTAMP,
            LogicalTypeId.TIMESTAMP_SEC,
            LogicalTypeId.TIMESTAMP_MS,
            LogicalTypeId.TIMESTAMP_NS,
            LogicalTypeId.TIMESTAMP_TZ)) {
      assertEquals("124", id.since(), id.name());
      assertEquals(TypeSupport.QUERY, id.support(), id.name());
    }
    assertEquals("109", LogicalTypeId.LIST.since());
    assertEquals("109", LogicalTypeId.ARRAY.since());
    assertEquals("112", LogicalTypeId.STRUCT.since());
    assertEquals("112", LogicalTypeId.MAP.since());
    assertEquals("112", LogicalTypeId.UNION.since());
    assertEquals("113", LogicalTypeId.NODE.since());
    assertEquals("113", LogicalTypeId.REL.since());
    assertEquals("114", LogicalTypeId.RECURSIVE_REL.since());
    assertEquals(TypeSupport.QUERY, LogicalTypeId.RECURSIVE_REL.support());
    for (LogicalTypeId id :
        List.of(LogicalTypeId.DECIMAL, LogicalTypeId.INT128, LogicalTypeId.UINT128)) {
      assertEquals("123", id.since(), id.name());
      assertEquals(TypeSupport.QUERY, id.support(), id.name());
    }
    // Change 144's one contract edit: INTERVAL's support and provenance; its native format stays.
    assertEquals("144", LogicalTypeId.INTERVAL.since());
    assertEquals(TypeSupport.QUERY, LogicalTypeId.INTERVAL.support());
    assertEquals(PhysicalTypeId.INTERVAL, LogicalTypeId.INTERVAL.physicalType());
    assertEquals(ArrowFormat.DURATION_MICRO, LogicalTypeId.INTERVAL.arrowFormat());
    // Change 158's contract edit: BLOB, UUID and JSON become QUERY; their native formats stay.
    for (LogicalTypeId id : List.of(LogicalTypeId.BLOB, LogicalTypeId.UUID, LogicalTypeId.JSON)) {
      assertEquals("158", id.since(), id.name());
      assertEquals(TypeSupport.QUERY, id.support(), id.name());
    }
    assertEquals(ArrowFormat.UUID, LogicalTypeId.UUID.arrowFormat());
  }
}
