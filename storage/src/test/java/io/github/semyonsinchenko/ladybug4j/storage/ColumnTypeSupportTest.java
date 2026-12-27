package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.SerializedLogicalType;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.TypeSupport;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.LogicalTypeUtils;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import org.junit.jupiter.api.Test;

/** The column decoder pairs exactly the logical types whose table class is SCAN or QUERY. */
class ColumnTypeSupportTest {

  @Test
  void layoutsExistForExactlyTheScanAndQueryRows() {
    Set<LogicalTypeId> decoded = EnumSet.noneOf(LogicalTypeId.class);
    for (LogicalTypeId id : LogicalTypeId.values()) {
      // DECIMAL has no fixed physical type; INT64 is its physical type at precision 18.
      PhysicalTypeId physical =
          id.physicalType() == null ? PhysicalTypeId.INT64 : id.physicalType();
      LogicalTypeFrame type = frame(id.nativeCode(), physical.nativeCode());
      // A NODE or REL value is assembled from scanned columns, never decoded as one column, so
      // its QUERY row has no column layout.
      boolean graph =
          id == LogicalTypeId.NODE || id == LogicalTypeId.REL || id == LogicalTypeId.RECURSIVE_REL;
      boolean expected =
          !graph && (id.support() == TypeSupport.SCAN || id.support() == TypeSupport.QUERY);
      if (expected) {
        VectorLayout layout = Column.layoutOf(type, "T", 0, "c");
        assertNotNull(layout, id.name());
        decoded.add(id);
      } else {
        UnsupportedFeatureException e =
            assertThrows(
                UnsupportedFeatureException.class,
                () -> Column.layoutOf(type, "T", 0, "c"),
                id.name());
        assertEquals(StorageContracts.NODE_TABLE.diagnosticId(), e.diagnosticId(), id.name());
        assertEquals(
            true,
            e.getMessage()
                .contains(
                    "T column c (id 0, "
                        + type
                        + "): no decodable value body for the logical/physical pairing"),
            e.getMessage());
      }
    }
    assertEquals(
        EnumSet.of(
            LogicalTypeId.INTERNAL_ID,
            LogicalTypeId.BOOL,
            LogicalTypeId.INT64,
            LogicalTypeId.SERIAL,
            LogicalTypeId.STRING,
            LogicalTypeId.DATE,
            LogicalTypeId.INT32,
            LogicalTypeId.INT16,
            LogicalTypeId.INT8,
            LogicalTypeId.UINT64,
            LogicalTypeId.UINT32,
            LogicalTypeId.UINT16,
            LogicalTypeId.UINT8,
            LogicalTypeId.DOUBLE,
            LogicalTypeId.FLOAT,
            LogicalTypeId.INT128,
            LogicalTypeId.UINT128,
            LogicalTypeId.DECIMAL,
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
            LogicalTypeId.JSON),
        decoded);
  }

  /**
   * A list, array, struct, map or union decodes when every descendant does: a scan-only leaf stays
   * decodable inside it, and a catalog-only or result-only descendant refuses the column.
   */
  @Test
  void listsDecodeExactlyOverDecodableDescendants() {
    LogicalType struct =
        LogicalType.struct(List.of(new LogicalType.StructField("a", LogicalType.INT64)));
    for (LogicalType readable :
        List.of(
            LogicalType.list(LogicalType.of(LogicalTypeId.INT32)),
            LogicalType.list(LogicalType.of(LogicalTypeId.TIMESTAMP_NS)),
            LogicalType.list(LogicalType.of(LogicalTypeId.INTERVAL)),
            LogicalType.list(LogicalType.list(LogicalType.STRING)),
            LogicalType.array(LogicalType.list(LogicalType.DATE), 2),
            LogicalType.list(LogicalType.array(LogicalType.BOOL, 3)))) {
      VectorLayout layout = Column.layoutOf(nested(readable), "T", 0, "c");
      assertEquals(
          readable.id() == LogicalTypeId.LIST
              ? VectorLayout.Form.LIST
              : VectorLayout.Form.FIXED_LIST,
          layout.form(),
          readable.toString());
    }
    for (LogicalType readable :
        List.of(
            LogicalType.list(struct),
            LogicalType.array(LogicalType.map(LogicalType.STRING, LogicalType.INT64), 2))) {
      Column.layoutOf(nested(readable), "T", 0, "c");
    }
    for (LogicalType refused :
        List.of(
            LogicalType.list(LogicalType.of(LogicalTypeId.POINTER)),
            LogicalType.list(LogicalType.of(LogicalTypeId.ANY)),
            LogicalType.struct(
                List.of(new LogicalType.StructField("a", LogicalType.of(LogicalTypeId.POINTER)))),
            LogicalType.map(LogicalType.STRING, LogicalType.of(LogicalTypeId.POINTER)),
            LogicalType.union(
                List.of(
                    new LogicalType.StructField("a", LogicalType.INT64),
                    new LogicalType.StructField("b", LogicalType.of(LogicalTypeId.POINTER)))))) {
      UnsupportedFeatureException e =
          assertThrows(
              UnsupportedFeatureException.class,
              () -> Column.layoutOf(nested(refused), "T", 0, "c"),
              refused.toString());
      assertEquals(StorageContracts.NODE_TABLE.diagnosticId(), e.diagnosticId());
    }
  }

  private static LogicalTypeFrame nested(LogicalType type) {
    SerializedLogicalType identity =
        new SerializedLogicalType(
            type.id().nativeCode(),
            type.id().physicalType().nativeCode(),
            SerializedLogicalType.CATEGORY_INTERNAL);
    return new LogicalTypeFrame(
        identity.logicalCode(), identity.physicalCode(), identity.categoryCode(), type);
  }

  @Test
  void fixedWidthLayoutsUseThePhysicalWidth() {
    for (LogicalTypeId id : LogicalTypeId.values()) {
      if (id.support() != TypeSupport.SCAN
          && id != LogicalTypeId.INT64
          && id != LogicalTypeId.DATE) {
        continue;
      }
      VectorLayout layout =
          Column.layoutOf(frame(id.nativeCode(), id.physicalType().nativeCode()), "T", 0, "c");
      assertEquals(id.physicalType().width(), layout.byteWidth(), id.name());
    }
  }

  private static LogicalTypeFrame frame(int logical, int physical) {
    SerializedLogicalType identity =
        new SerializedLogicalType(logical, physical, SerializedLogicalType.CATEGORY_INTERNAL);
    return new LogicalTypeFrame(
        identity.logicalCode(),
        identity.physicalCode(),
        identity.categoryCode(),
        sampleType(LogicalTypeUtils.logicalByCode(logical)));
  }

  /** A representative declared type of {@code id}, with extra information where it needs it. */
  private static LogicalType sampleType(LogicalTypeId id) {
    List<LogicalType.StructField> fields =
        List.of(new LogicalType.StructField("a", LogicalType.INT64));
    return switch (id) {
      case DECIMAL -> LogicalType.decimal(18, 2);
      case LIST -> LogicalType.list(LogicalType.INT64);
      case ARRAY -> LogicalType.array(LogicalType.INT64, 2);
      case STRUCT -> LogicalType.struct(fields);
      case MAP -> LogicalType.map(LogicalType.STRING, LogicalType.INT64);
      case UNION -> LogicalType.union(fields);
      case RECURSIVE_REL ->
          LogicalType.withExtraTypeInfo(id, new LogicalType.StructTypeInfo(List.of()));
      default -> LogicalType.of(id);
    };
  }
}
