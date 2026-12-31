package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.SerializedLogicalType;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CompressionType;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryGovernor;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.ScopeRole;
import io.github.semyonsinchenko.ladybug4j.storage.model.PageRange;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Open-time segment geometry checks that keep every page index derived from a value position inside
 * the segment's declared page range. The columns are opened without frames: these checks run before
 * any page is pinned.
 */
class ColumnOpenValidationTest {

  private static final int INT64_PER_PAGE = NativeFormat.PAGE_SIZE / 8;

  @Test
  void valueCountTheDataPagesCannotHoldIsRejected() {
    // Before the check, 2^40 values over one page wrapped page indexes back into the range.
    FormatException failure =
        assertThrows(
            FormatException.class,
            () -> openInt64(segment(metadata(1L << 40, new PageRange(1, 1)), null), 1L << 40));
    assertTrue(failure.getMessage().contains("data body declares"), failure.getMessage());
    assertTrue(failure.getMessage().contains("synthetic segment"), failure.getMessage());
  }

  @Test
  void valueCountOnePageShortIsRejected() {
    long values = INT64_PER_PAGE * 2L + 1;
    FormatException failure =
        assertThrows(
            FormatException.class,
            () -> openInt64(segment(metadata(values, new PageRange(1, 2)), null), values));
    assertTrue(failure.getMessage().contains("needing 3 pages"), failure.getMessage());
  }

  @Test
  void exactlyFullPagesAreAccepted() {
    long values = INT64_PER_PAGE * 2L;
    Column column = openInt64(segment(metadata(values, new PageRange(1, 2)), null), values);
    assertEquals(values, column.numRows());
  }

  @Test
  void nullBodyThePagesCannotHoldIsRejected() {
    long values = NativeFormat.PAGE_SIZE * 8L + 1;
    long dataPages = (values + INT64_PER_PAGE - 1) / INT64_PER_PAGE;
    StorageMetadata.ColumnChunkMetadata nulls =
        new StorageMetadata.ColumnChunkMetadata(
            new PageRange(1, 1),
            values,
            compression(CompressionType.BOOLEAN_BITPACKING.nativeCode(), 0, 1),
            "synthetic null chunk");
    FormatException failure =
        assertThrows(
            FormatException.class,
            () ->
                openInt64(
                    segment(metadata(values, new PageRange(2, (int) dataPages)), nulls), values));
    assertTrue(failure.getMessage().contains("null body declares"), failure.getMessage());
  }

  @Test
  void overflowingSegmentChainIsRejected() {
    long half = Long.MAX_VALUE / 2 + 1;
    StorageMetadata.ColumnChunkMetadata constant =
        new StorageMetadata.ColumnChunkMetadata(
            PageRange.absent(),
            half,
            compression(CompressionType.CONSTANT.nativeCode(), 7, 7),
            "synthetic constant");
    StorageMetadata.ColumnChunk chunk =
        new StorageMetadata.ColumnChunk(
            true, List.of(data(constant, null), data(constant, null)), "synthetic chunk");
    FormatException failure =
        assertThrows(FormatException.class, () -> openInt64(chunk, Long.MAX_VALUE));
    assertTrue(failure.getMessage().contains("overflows"), failure.getMessage());
  }

  @Test
  void compressedDictionaryDataIsRejected() {
    StorageMetadata.ColumnChunkData index =
        sub(
            type(LogicalTypeId.UINT32.nativeCode(), PhysicalTypeId.UINT32.nativeCode()),
            new StorageMetadata.ColumnChunkMetadata(
                PageRange.absent(),
                4,
                compression(CompressionType.CONSTANT.nativeCode(), 0, 0),
                "index"));
    StorageMetadata.ColumnChunkData offsets =
        sub(
            type(LogicalTypeId.UINT64.nativeCode(), PhysicalTypeId.UINT64.nativeCode()),
            new StorageMetadata.ColumnChunkMetadata(
                PageRange.absent(),
                1,
                compression(CompressionType.CONSTANT.nativeCode(), 0, 0),
                "offsets"));
    // Native DictionaryChunk writes the data body uncompressed; a bit-packed one must not be
    // copied as raw string bytes.
    StorageMetadata.ColumnChunkData bytes =
        sub(
            type(LogicalTypeId.UINT8.nativeCode(), PhysicalTypeId.UINT8.nativeCode()),
            new StorageMetadata.ColumnChunkMetadata(
                new PageRange(1, 1),
                16,
                compression(CompressionType.INTEGER_BITPACKING.nativeCode(), 0, 255),
                "dictionary data"));
    StorageMetadata.ColumnChunkData body =
        new StorageMetadata.ColumnChunkData(
            SyntheticScanTable.STRING_TYPE,
            new StorageMetadata.ColumnChunkMetadata(
                PageRange.absent(),
                4,
                compression(CompressionType.UNCOMPRESSED.nativeCode(), 0, 0),
                "string body"),
            true,
            null,
            new StorageMetadata.StringChunkData(index, offsets, bytes),
            null,
            List.of(),
            "synthetic string segment");
    MemoryGovernor governor = new MemoryGovernor(1L << 20, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("column-open-validation", ScopeRole.QUERY);
        DecodeScratch scratch = new DecodeScratch(governor, scope)) {
      FormatException failure =
          assertThrows(
              FormatException.class,
              () ->
                  Column.open(
                      "t",
                      0,
                      "s",
                      SyntheticScanTable.STRING_TYPE,
                      new StorageMetadata.ColumnChunk(true, List.of(body), "synthetic chunk"),
                      null,
                      scratch,
                      4,
                      new ScanMetrics()));
      assertTrue(failure.getMessage().contains("must be uncompressed"), failure.getMessage());
      assertTrue(failure.getMessage().contains("dictionary sub-chunk"), failure.getMessage());
    }
  }

  /**
   * A CONSTANT dictionary data body without pages opens, empty or holding its byte count of one
   * repeated byte (native writes one whenever every data byte is equal).
   */
  @Test
  void aPagelessConstantDictionaryDataBodyOpens() {
    MemoryGovernor governor = new MemoryGovernor(1L << 20, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("column-open-validation", ScopeRole.QUERY);
        DecodeScratch scratch = new DecodeScratch(governor, scope)) {
      for (long values : new long[] {0, 16}) {
        Column column =
            Column.open(
                "t",
                0,
                "s",
                SyntheticScanTable.STRING_TYPE,
                stringChunk(0, constantBytes(values, PageRange.absent())),
                null,
                scratch,
                0,
                new ScanMetrics());
        assertEquals(0, column.numRows());
      }
    }
  }

  /** A CONSTANT dictionary data body that declares pages is rejected at open. */
  @Test
  void aConstantDictionaryDataBodyWithPagesIsRejected() {
    MemoryGovernor governor = new MemoryGovernor(1L << 20, new MemoryMetrics());
    try (MemoryScope scope = MemoryScope.create("column-open-validation", ScopeRole.QUERY);
        DecodeScratch scratch = new DecodeScratch(governor, scope)) {
      for (StorageMetadata.ColumnChunkData bytes :
          List.of(constantBytes(16, new PageRange(1, 1)), constantBytes(0, new PageRange(1, 1)))) {
        FormatException failure =
            assertThrows(
                FormatException.class,
                () ->
                    Column.open(
                        "t",
                        0,
                        "s",
                        SyntheticScanTable.STRING_TYPE,
                        stringChunk(0, bytes),
                        null,
                        scratch,
                        0,
                        new ScanMetrics()));
        assertTrue(failure.getMessage().contains("must be uncompressed"), failure.getMessage());
        assertTrue(failure.getMessage().contains("dictionary sub-chunk"), failure.getMessage());
      }
    }
  }

  private static StorageMetadata.ColumnChunkData constantBytes(long values, PageRange range) {
    return sub(
        type(LogicalTypeId.UINT8.nativeCode(), PhysicalTypeId.UINT8.nativeCode()),
        new StorageMetadata.ColumnChunkMetadata(
            range,
            values,
            compression(CompressionType.CONSTANT.nativeCode(), 0, 0),
            "dictionary data"));
  }

  private static StorageMetadata.ColumnChunk stringChunk(
      long rows, StorageMetadata.ColumnChunkData bytes) {
    StorageMetadata.ColumnChunkData index =
        sub(
            type(LogicalTypeId.UINT32.nativeCode(), PhysicalTypeId.UINT32.nativeCode()),
            new StorageMetadata.ColumnChunkMetadata(
                PageRange.absent(),
                rows,
                compression(CompressionType.CONSTANT.nativeCode(), 0, 0),
                "index"));
    StorageMetadata.ColumnChunkData offsets =
        sub(
            type(LogicalTypeId.UINT64.nativeCode(), PhysicalTypeId.UINT64.nativeCode()),
            new StorageMetadata.ColumnChunkMetadata(
                PageRange.absent(),
                0,
                compression(CompressionType.CONSTANT.nativeCode(), 0, 0),
                "offsets"));
    StorageMetadata.ColumnChunkData body =
        new StorageMetadata.ColumnChunkData(
            SyntheticScanTable.STRING_TYPE,
            new StorageMetadata.ColumnChunkMetadata(
                PageRange.absent(),
                rows,
                compression(CompressionType.CONSTANT.nativeCode(), 0, 0),
                "string body"),
            true,
            null,
            new StorageMetadata.StringChunkData(index, offsets, bytes),
            null,
            List.of(),
            "synthetic string segment");
    return new StorageMetadata.ColumnChunk(true, List.of(body), "synthetic chunk");
  }

  private static Column openInt64(StorageMetadata.ColumnChunk chunk, long expectedRows) {
    return Column.open(
        "t",
        0,
        "c",
        SyntheticScanTable.INT64_TYPE,
        chunk,
        null,
        null,
        expectedRows,
        new ScanMetrics());
  }

  private static StorageMetadata.ColumnChunk segment(
      StorageMetadata.ColumnChunkMetadata metadata, StorageMetadata.ColumnChunkMetadata nulls) {
    return new StorageMetadata.ColumnChunk(true, List.of(data(metadata, nulls)), "synthetic chunk");
  }

  private static StorageMetadata.ColumnChunkData data(
      StorageMetadata.ColumnChunkMetadata metadata, StorageMetadata.ColumnChunkMetadata nulls) {
    return new StorageMetadata.ColumnChunkData(
        SyntheticScanTable.INT64_TYPE,
        metadata,
        true,
        nulls,
        null,
        null,
        List.of(),
        "synthetic segment");
  }

  private static StorageMetadata.ColumnChunkData sub(
      LogicalTypeFrame type, StorageMetadata.ColumnChunkMetadata metadata) {
    return new StorageMetadata.ColumnChunkData(
        type, metadata, true, null, null, null, List.of(), "synthetic dictionary sub-chunk");
  }

  private static StorageMetadata.ColumnChunkMetadata metadata(long values, PageRange range) {
    return new StorageMetadata.ColumnChunkMetadata(
        range,
        values,
        compression(CompressionType.UNCOMPRESSED.nativeCode(), 0, 0),
        "synthetic metadata");
  }

  private static StorageMetadata.CompressionMetadata compression(int code, long min, long max) {
    return new StorageMetadata.CompressionMetadata(
        new Int128(min, 0), new Int128(max, 0), code, null, List.of(), "synthetic compression");
  }

  private static LogicalTypeFrame type(int logical, int physical) {
    return LogicalTypeFrame.scalar(logical, physical, SerializedLogicalType.CATEGORY_INTERNAL);
  }
}
