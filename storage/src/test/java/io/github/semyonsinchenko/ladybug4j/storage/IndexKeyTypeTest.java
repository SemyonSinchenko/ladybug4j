package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.SerializedLogicalType;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import java.nio.file.Path;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** Key widths follow native value sizes, and an INT32 key is DATE only when the column is DATE. */
class IndexKeyTypeTest {

  private static final LogicalTypeFrame INT32_TYPE =
      new LogicalTypeFrame(
          new SerializedLogicalType(
              SerializedLogicalType.LOGICAL_INT32,
              SerializedLogicalType.PHYSICAL_INT32,
              SerializedLogicalType.CATEGORY_INTERNAL),
          LogicalTypeFrame.ExtraTypeInfo.None.NONE);

  @Test
  void fixedWidthsFollowNativeValueSizes() {
    // Native PhysicalTypeID code -> sizeof the value type at v0.21.1.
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
      IndexKeyType keyType = IndexKeyType.of(entry[0], false);
      assertEquals(entry[1], keyType.fixedWidth(), "code " + entry[0]);
      assertTrue(keyType.isFixedWidth(), "code " + entry[0]);
    }
    assertEquals(4, IndexKeyType.of(IndexKeyType.PHYSICAL_INT32, true).fixedWidth());
    assertFalse(IndexKeyType.of(IndexKeyType.PHYSICAL_STRING, false).isFixedWidth());
  }

  @Test
  void anInt32KeyIsDateOnlyWhenTheColumnIsLogicallyDate() {
    assertTrue(IndexKeyType.isLogicalDate(SyntheticScanTable.DATE_TYPE));
    assertFalse(IndexKeyType.isLogicalDate(INT32_TYPE));
    assertFalse(IndexKeyType.isLogicalDate(null));

    IndexKeyType date = IndexKeyType.of(IndexKeyType.PHYSICAL_INT32, true);
    assertSame(IndexKeyType.DATE, date);
    assertEquals("DATE", date.displayName());
    assertTrue(date.isDate());
    assertTrue(date.isSupported());
    date.requireSupported("dateKey");

    IndexKeyType int32 = IndexKeyType.of(IndexKeyType.PHYSICAL_INT32, false);
    assertEquals("INT32", int32.displayName());
    assertEquals(IndexKeyType.PHYSICAL_INT32, int32.physicalCode());
    assertFalse(int32.isDate());
    assertFalse(int32.isSupported());
    assertFalse(int32.supportsRebuild());
    FormatException failure =
        assertThrows(FormatException.class, () -> int32.requireSupported("intKey"));
    assertEquals("index intKey declares unsupported key type INT32", failure.getMessage());
  }

  @Test
  void theSupportedKeysAreUnchanged() {
    assertSame(IndexKeyType.INT64, IndexKeyType.of(IndexKeyType.PHYSICAL_INT64, false));
    assertSame(IndexKeyType.STRING, IndexKeyType.of(IndexKeyType.PHYSICAL_STRING, false));
    assertSame(IndexKeyType.INT64, IndexKeyType.of(IndexKeyType.PHYSICAL_INT64, true));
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
              "_PK", "HASH", 0, List.of(0), List.of(IndexKeyType.PHYSICAL_INT32), true, true);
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
