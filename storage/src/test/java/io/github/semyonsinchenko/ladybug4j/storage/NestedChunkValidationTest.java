package io.github.semyonsinchenko.ladybug4j.storage;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.SerializedLogicalType;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CompressionType;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.storage.model.PageRange;
import java.util.List;
import org.junit.jupiter.api.Test;

/**
 * Open-time validation of nested column chunks, over synthetic metadata shaped like the native
 * {@code typed-decl-db} fixture: a nested parent stores only its null mask, the list size and
 * offset chunks and every struct field chunk hold one value per parent row, and every child chunk
 * passes the same codec and page-range checks as a top-level chunk.
 */
class NestedChunkValidationTest {

  private static final long FILE_PAGES = 52;
  private static final long ROWS = 3;
  private static final LogicalType INT64_LIST = LogicalType.list(LogicalType.INT64);

  @Test
  void nativeShapedNestedChunksAreAccepted() {
    validate(list(INT64_LIST, ROWS, int64Data(ROWS)));
    validate(
        struct(
            LogicalType.struct(
                List.of(
                    new LogicalType.StructField("a", LogicalType.INT64),
                    new LogicalType.StructField("b", INT64_LIST))),
            ROWS,
            List.of(int64Data(ROWS), list(INT64_LIST, ROWS, int64Data(5)))));
    // The list data chunk holds elements, not rows: an empty list column has no elements.
    validate(list(INT64_LIST, ROWS, int64Data(0)));
  }

  @Test
  void nestedParentOccupyingPagesIsRejected() {
    StorageMetadata.ColumnChunkData parent = list(INT64_LIST, ROWS, int64Data(ROWS));
    StorageMetadata.ColumnChunkData withPages =
        new StorageMetadata.ColumnChunkData(
            parent.dataType(),
            metadata(new PageRange(40, 1), ROWS, CompressionType.UNCOMPRESSED),
            true,
            parent.nullData(),
            null,
            parent.listData(),
            List.of(),
            "synthetic list parent");
    assertFails(
        "T node group 0 column 3: nested body must occupy zero pages, got " + new PageRange(40, 1),
        withPages);
  }

  @Test
  void misalignedListSizeChunkIsRejected() {
    StorageMetadata.ColumnChunkData parent = list(INT64_LIST, ROWS, int64Data(ROWS));
    StorageMetadata.ListChunkData children =
        new StorageMetadata.ListChunkData(
            uint(LogicalTypeId.UINT32, ROWS - 1),
            parent.listData().dataChunk(),
            parent.listData().offsetChunk());
    assertFails(
        "T node group 0 column 3 list size: chunk declares 2 values but its parent declares 3",
        withList(parent, children));
  }

  @Test
  void listOffsetChunkOfTheWrongTypeIsRejected() {
    StorageMetadata.ColumnChunkData parent = list(INT64_LIST, ROWS, int64Data(ROWS));
    StorageMetadata.ListChunkData children =
        new StorageMetadata.ListChunkData(
            parent.listData().sizeChunk(),
            parent.listData().dataChunk(),
            uint(LogicalTypeId.UINT32, ROWS));
    assertFails(
        "T node group 0 column 3 list offset: chunk stores UINT32 instead of UINT64",
        withList(parent, children));
  }

  @Test
  void listDataChunkOfAnotherElementTypeIsRejected() {
    StorageMetadata.ColumnChunkData parent = list(INT64_LIST, ROWS, int64Data(ROWS));
    StorageMetadata.ListChunkData children =
        new StorageMetadata.ListChunkData(
            parent.listData().sizeChunk(),
            uint(LogicalTypeId.UINT32, ROWS),
            parent.listData().offsetChunk());
    assertFails(
        "T node group 0 column 3 list data: chunk stores UINT32 instead of the element type INT64",
        withList(parent, children));
  }

  @Test
  void listDataChunkLeavingTheFileIsRejected() {
    StorageMetadata.ColumnChunkData data =
        chunk(
            LogicalType.INT64,
            metadata(new PageRange(60, 1), ROWS, CompressionType.INTEGER_BITPACKING),
            constantNulls(ROWS));
    assertFails(
        "T node group 0 column 3 list data: page range "
            + new PageRange(60, 1)
            + " leaves the file's 52 pages",
        list(INT64_LIST, ROWS, data));
  }

  @Test
  void structFieldCountDifferentFromItsTypeIsRejected() {
    LogicalType type =
        LogicalType.struct(
            List.of(
                new LogicalType.StructField("a", LogicalType.INT64),
                new LogicalType.StructField("b", LogicalType.INT64)));
    assertFails(
        "T node group 0 column 3: struct chunk carries 1 field chunks but its type declares 2"
            + " fields",
        struct(type, ROWS, List.of(int64Data(ROWS))));
  }

  @Test
  void structFieldOfAnotherTypeOrRowCountIsRejected() {
    LogicalType type =
        LogicalType.union(List.of(new LogicalType.StructField("x", LogicalType.INT64)));
    assertFails(
        "T node group 0 column 3 field tag: chunk stores INT64 instead of the field type UINT16",
        struct(type, ROWS, List.of(int64Data(ROWS), int64Data(ROWS))));
    LogicalType plain =
        LogicalType.struct(List.of(new LogicalType.StructField("a", LogicalType.INT64)));
    assertFails(
        "T node group 0 column 3 field a: chunk declares 2 values but its parent declares 3",
        struct(plain, ROWS, List.of(int64Data(ROWS - 1))));
  }

  @Test
  void failuresInsideDeepNestingNameTheChildPath() {
    // STRUCT(a INT64[])[]: the inner list's size chunk is misaligned with its struct row.
    LogicalType inner = LogicalType.struct(List.of(new LogicalType.StructField("a", INT64_LIST)));
    StorageMetadata.ColumnChunkData innerList = list(INT64_LIST, 1, int64Data(2));
    StorageMetadata.ColumnChunkData badInnerList =
        withList(
            innerList,
            new StorageMetadata.ListChunkData(
                uint(LogicalTypeId.UINT32, 2),
                innerList.listData().dataChunk(),
                innerList.listData().offsetChunk()));
    StorageMetadata.ColumnChunkData elements = struct(inner, 1, List.of(badInnerList));
    assertFails(
        "T node group 0 column 3 list data field a list size: chunk declares 2 values but its"
            + " parent declares 1",
        list(LogicalType.list(inner), ROWS, elements));
  }

  private static void validate(StorageMetadata.ColumnChunkData segment) {
    ChunkedNodeGroup.validateSegment("T", "node group 0", 3, segment, FILE_PAGES);
  }

  private static void assertFails(String message, StorageMetadata.ColumnChunkData segment) {
    FormatException failure = assertThrows(FormatException.class, () -> validate(segment));
    assertEquals(message, failure.getMessage());
  }

  private static StorageMetadata.ColumnChunkData list(
      LogicalType type, long rows, StorageMetadata.ColumnChunkData data) {
    return new StorageMetadata.ColumnChunkData(
        frame(type),
        metadata(PageRange.absent(), rows, CompressionType.UNCOMPRESSED),
        true,
        bitpackedNulls(rows),
        null,
        new StorageMetadata.ListChunkData(
            uint(LogicalTypeId.UINT32, rows), data, uint(LogicalTypeId.UINT64, rows)),
        List.of(),
        "synthetic list parent");
  }

  private static StorageMetadata.ColumnChunkData withList(
      StorageMetadata.ColumnChunkData parent, StorageMetadata.ListChunkData children) {
    return new StorageMetadata.ColumnChunkData(
        parent.dataType(),
        parent.metadata(),
        true,
        parent.nullData(),
        null,
        children,
        List.of(),
        parent.sourceLocation());
  }

  private static StorageMetadata.ColumnChunkData struct(
      LogicalType type, long rows, List<StorageMetadata.ColumnChunkData> fields) {
    return new StorageMetadata.ColumnChunkData(
        frame(type),
        metadata(PageRange.absent(), rows, CompressionType.UNCOMPRESSED),
        true,
        bitpackedNulls(rows),
        null,
        null,
        fields,
        "synthetic struct parent");
  }

  private static StorageMetadata.ColumnChunkData int64Data(long values) {
    return chunk(
        LogicalType.INT64,
        metadata(new PageRange(11, 1), values, CompressionType.INTEGER_BITPACKING),
        constantNulls(values));
  }

  /** A size or offset chunk: constant, so it occupies no pages, and without a null chunk. */
  private static StorageMetadata.ColumnChunkData uint(LogicalTypeId id, long values) {
    return chunk(
        LogicalType.of(id), metadata(PageRange.absent(), values, CompressionType.CONSTANT), null);
  }

  private static StorageMetadata.ColumnChunkData chunk(
      LogicalType type,
      StorageMetadata.ColumnChunkMetadata metadata,
      StorageMetadata.ColumnChunkMetadata nulls) {
    return new StorageMetadata.ColumnChunkData(
        frame(type), metadata, true, nulls, null, null, List.of(), "synthetic child");
  }

  private static StorageMetadata.ColumnChunkMetadata bitpackedNulls(long values) {
    return metadata(new PageRange(9, 1), values, CompressionType.BOOLEAN_BITPACKING);
  }

  private static StorageMetadata.ColumnChunkMetadata constantNulls(long values) {
    return metadata(PageRange.absent(), values, CompressionType.CONSTANT);
  }

  private static StorageMetadata.ColumnChunkMetadata metadata(
      PageRange range, long values, CompressionType compression) {
    return new StorageMetadata.ColumnChunkMetadata(
        range,
        values,
        new StorageMetadata.CompressionMetadata(
            new Int128(0, 0),
            new Int128(0, 0),
            compression.nativeCode(),
            null,
            List.of(),
            "synthetic compression"),
        "synthetic metadata");
  }

  private static LogicalTypeFrame frame(LogicalType type) {
    return new LogicalTypeFrame(
        type.id().nativeCode(),
        type.physicalType().nativeCode(),
        SerializedLogicalType.CATEGORY_INTERNAL,
        type);
  }
}
