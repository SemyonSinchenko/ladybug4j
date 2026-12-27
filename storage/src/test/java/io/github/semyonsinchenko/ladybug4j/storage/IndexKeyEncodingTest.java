package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.SerializedLogicalType;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexInfo;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexMetrics;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Key widths follow native value sizes, and an INT32 key is DATE only when the column is DATE. */
class IndexKeyEncodingTest {

  private static final LogicalTypeFrame INT32_TYPE =
      LogicalTypeFrame.scalar(
          LogicalTypeId.INT32.nativeCode(),
          PhysicalTypeId.INT32.nativeCode(),
          SerializedLogicalType.CATEGORY_INTERNAL);

  @Test
  void fixedWidthsFollowNativeValueSizes() {
    // Native PhysicalTypeID code -> sizeof the value type at v0.22.1.
    int[][] widths = {
      {1, 1}, // BOOL
      {2, 8}, // INT64
      {3, 4}, // INT32
      {4, 2}, // INT16
      {5, 1}, // INT8
      {6, 8}, // UINT64
      {7, 4}, // UINT32
      {8, 2}, // UINT16
      {9, 1}, // UINT8
      {10, 16}, // INT128
      {11, 8}, // DOUBLE
      {12, 4}, // FLOAT
      {14, 16}, // INTERNAL_ID
      {17, 16}, // UINT128
    };
    for (int[] entry : widths) {
      IndexKeyEncoding keyType = IndexKeyEncoding.of(entry[0], IndexKeyEncoding.UNKNOWN_LOGICAL);
      assertEquals(entry[1], keyType.fixedWidth(), "code " + entry[0]);
      assertTrue(keyType.isFixedWidth(), "code " + entry[0]);
    }
    assertEquals(
        4,
        IndexKeyEncoding.of(PhysicalTypeId.INT32.nativeCode(), LogicalTypeId.DATE.nativeCode())
            .fixedWidth());
    assertFalse(
        IndexKeyEncoding.of(PhysicalTypeId.STRING.nativeCode(), IndexKeyEncoding.UNKNOWN_LOGICAL)
            .isFixedWidth());
  }

  @Test
  void anInt32KeyIsDateOnlyWhenTheColumnIsLogicallyDate() {
    assertEquals(
        LogicalTypeId.DATE.nativeCode(),
        IndexKeyEncoding.logicalCode(SyntheticScanTable.DATE_TYPE));
    assertEquals(IndexKeyEncoding.UNKNOWN_LOGICAL, IndexKeyEncoding.logicalCode(null));

    IndexKeyEncoding date =
        IndexKeyEncoding.of(PhysicalTypeId.INT32.nativeCode(), LogicalTypeId.DATE.nativeCode());
    assertSame(IndexKeyEncoding.DATE, date);
    assertEquals("DATE", date.displayName());
    assertTrue(date.isDate());
    assertTrue(date.isSupported());
    date.requireSupported("dateKey");

    IndexKeyEncoding int32 =
        IndexKeyEncoding.of(
            PhysicalTypeId.INT32.nativeCode(), IndexKeyEncoding.logicalCode(INT32_TYPE));
    assertEquals("INT32", int32.displayName());
    assertEquals(PhysicalTypeId.INT32.nativeCode(), int32.physicalCode());
    assertFalse(int32.isDate());
    assertFalse(int32.isSupported());
    assertFalse(int32.supportsRebuild());
    FormatException failure =
        assertThrows(FormatException.class, () -> int32.requireSupported("intKey"));
    assertEquals("index intKey declares unsupported key type INT32", failure.getMessage());
  }

  @Test
  void theSupportedKeysAreUnchanged() {
    int int64 = PhysicalTypeId.INT64.nativeCode();
    assertSame(
        IndexKeyEncoding.INT64, IndexKeyEncoding.of(int64, IndexKeyEncoding.UNKNOWN_LOGICAL));
    assertSame(
        IndexKeyEncoding.INT64, IndexKeyEncoding.of(int64, LogicalTypeId.INT64.nativeCode()));
    assertSame(
        IndexKeyEncoding.INT64, IndexKeyEncoding.of(int64, LogicalTypeId.SERIAL.nativeCode()));
    assertSame(
        IndexKeyEncoding.STRING,
        IndexKeyEncoding.of(PhysicalTypeId.STRING.nativeCode(), IndexKeyEncoding.UNKNOWN_LOGICAL));
  }

  /**
   * A physical INT64 key of another logical type, such as a timestamp or {@code DECIMAL(18, 2)}, is
   * not the native INT64 key; its index is unavailable.
   */
  @Test
  void physicalInt64KeysOfOtherLogicalTypesAreUnsupported() {
    for (LogicalTypeId logical :
        List.of(
            LogicalTypeId.TIMESTAMP,
            LogicalTypeId.TIMESTAMP_SEC,
            LogicalTypeId.TIMESTAMP_MS,
            LogicalTypeId.TIMESTAMP_NS,
            LogicalTypeId.TIMESTAMP_TZ,
            LogicalTypeId.DECIMAL)) {
      IndexKeyEncoding keyType =
          IndexKeyEncoding.of(PhysicalTypeId.INT64.nativeCode(), logical.nativeCode());
      assertEquals(logical.name(), keyType.displayName());
      assertFalse(keyType.isSupported(), logical.name());
      assertFalse(keyType.supportsNativeHash(), logical.name());
      assertFalse(keyType.supportsRebuild(), logical.name());
      FormatException failure =
          assertThrows(FormatException.class, () -> keyType.requireSupported("k"));
      assertEquals("index k declares unsupported key type " + logical.name(), failure.getMessage());
    }
  }

  @Test
  void rebuildRejectsANonDateInt32KeyBeforeReadingTheColumn(@TempDir Path tempDir) {
    SyntheticScanTable.Opened opened =
        SyntheticScanTable.named("int32-key")
            .column(
                "id",
                INT32_TYPE,
                new long[] {1, 2, 3},
                null,
                SyntheticScanTable.SegmentCodec.UNCOMPRESSED)
            .build(tempDir);
    MemoryGovernor governor = new MemoryGovernor(64L * 1024 * 1024, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("index-rebuild-int32", ScopeRole.QUERY)) {
      IndexInfo info =
          new IndexInfo(
              "_PK", "HASH", 0, List.of(0), List.of(PhysicalTypeId.INT32.nativeCode()), true, true);
      FormatException failure =
          assertThrows(
              FormatException.class,
              () ->
                  IndexRebuilder.rebuild(
                      TestReads.snapshot(opened.table()),
                      info,
                      opened.table(),
                      governor,
                      scope,
                      new IndexMetrics()));
      assertEquals("index _PK declares unsupported key type INT32", failure.getMessage());
      assertEquals(0, governor.outstandingBytes());
    } finally {
      opened.file().close();
    }
  }
}
