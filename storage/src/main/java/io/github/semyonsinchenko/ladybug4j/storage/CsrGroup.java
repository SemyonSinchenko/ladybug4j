package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.SerializedLogicalType;
import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadata.ChunkedGroupBody;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadata.ColumnChunk;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadata.NodeGroupMetadata;
import java.util.List;

/**
 * One durable checkpointed CSR node group of a relationship direction: an optional chunked body
 * plus the immutable CSR offset/length header chunk metadata. Opening validates group geometry,
 * page ranges, and the terminal header offset; it reads no data page and retains no decoded header
 * arrays.
 *
 * <p>The header is decoded selectively per bound-parent window by {@link RelTableScanState}, at
 * most {@code 2,049} entries at a time, so a real relationship table never materializes a
 * 131,072-entry header per group. Data rows include packed-density gap rows; a scan addresses only
 * {@code [start, start + length)}.
 *
 * <p>Lifetime: derived metadata of one open relationship table ({@code EXECUTION_GLOBAL}); the
 * group owns no buffers or leases.
 */
public final class CsrGroup {

  /** The v0.21.1 {@code NODE_GROUP_SIZE}, the maximum number of header node slots. */
  public static final int MAX_HEADER_VALUES = SystemConfig.NODE_GROUP_SIZE;

  /** The support entry for this durable contract. */
  public static final SupportEntry SUPPORT =
      SupportEntry.implemented(
          "storage",
          "CsrGroup",
          "LBJ-storage-csr-group",
          java.util.Set.of(StateOwnership.DURABLE),
          "checkpointed CSR node groups of clean v0.21.1 relationship tables: optional empty "
              + "groups, offset/length header chunks, data-column geometry, packed-density gaps, "
              + "and committed visibility; no writes or checkpoint merging");

  private final String tableName;
  private final RelDirection direction;
  private final long groupIndex;
  private final long dataRows;
  private final ColumnChunk offsetChunk;
  private final ColumnChunk lengthChunk;
  private final List<ColumnChunk> dataChunks;
  private final CommittedVisibility visibility;
  private final PageFile file;

  private CsrGroup(
      String tableName,
      RelDirection direction,
      long groupIndex,
      long dataRows,
      ColumnChunk offsetChunk,
      ColumnChunk lengthChunk,
      List<ColumnChunk> dataChunks,
      CommittedVisibility visibility,
      PageFile file) {
    this.tableName = tableName;
    this.direction = direction;
    this.groupIndex = groupIndex;
    this.dataRows = dataRows;
    this.offsetChunk = offsetChunk;
    this.lengthChunk = lengthChunk;
    this.dataChunks = List.copyOf(dataChunks);
    this.visibility = visibility;
    this.file = file;
  }

  /**
   * Validates and builds one checkpointed CSR group. A group without checkpointed data (all rows
   * deleted or never populated) is a valid empty group with zero header values and zero rows.
   *
   * @param columnCount the catalog relationship column count (neighbor ID, {@code _ID}, plus
   *     properties)
   */
  static CsrGroup open(
      String tableName,
      RelDirection direction,
      NodeGroupMetadata metadata,
      int columnCount,
      PageFile file) {
    if (!metadata.isCsr()) {
      throw new FormatException(
          tableName + " group " + metadata.groupIndex() + ": expected a CSR-format node group");
    }
    if (metadata.checkpointed() == null) {
      return new CsrGroup(
          tableName,
          direction,
          metadata.groupIndex(),
          0,
          null,
          null,
          List.of(),
          CommittedVisibility.FULLY_VISIBLE,
          file);
    }
    ChunkedGroupBody body = metadata.checkpointed().body();
    List<ColumnChunk> offsetChunks = metadata.checkpointed().csrOffsetChunks();
    List<ColumnChunk> lengthChunks = metadata.checkpointed().csrLengthChunks();
    if (offsetChunks.size() != 1 || lengthChunks.size() != 1) {
      throw new FormatException(
          tableName
              + " group "
              + metadata.groupIndex()
              + ": a CSR header carries exactly one offset and one length chunk");
    }
    long offsetValues =
        requireHeaderChunk(tableName, metadata, offsetChunks.get(0), "offset", file);
    long lengthValues =
        requireHeaderChunk(tableName, metadata, lengthChunks.get(0), "length", file);
    if (offsetValues != lengthValues) {
      throw new FormatException(
          tableName
              + " group "
              + metadata.groupIndex()
              + ": CSR offset/length header counts disagree: "
              + offsetValues
              + " vs "
              + lengthValues);
    }
    if (body.startRowIdx() != 0) {
      throw new FormatException(
          tableName
              + " group "
              + metadata.groupIndex()
              + ": chunked CSR body starts at row "
              + body.startRowIdx()
              + " instead of 0");
    }
    if (body.chunks().size() != columnCount) {
      throw new FormatException(
          tableName
              + " group "
              + metadata.groupIndex()
              + ": body carries "
              + body.chunks().size()
              + " columns but the catalog declares "
              + columnCount
              + " relationship columns");
    }
    Long rows = null;
    for (int columnId = 0; columnId < body.chunks().size(); columnId++) {
      ColumnChunk chunk = body.chunks().get(columnId);
      if (chunk.segments().isEmpty()) {
        throw new FormatException(
            tableName
                + " group "
                + metadata.groupIndex()
                + " column "
                + columnId
                + ": chunk carries no segments");
      }
      long sum = 0;
      for (StorageMetadata.ColumnChunkData segment : chunk.segments()) {
        sum = Math.addExact(sum, segment.numValues());
        validateSegment(tableName, metadata.groupIndex(), columnId, segment, file);
      }
      if (rows == null) {
        rows = sum;
      } else if (rows != sum) {
        throw new FormatException(
            tableName
                + " group "
                + metadata.groupIndex()
                + " column "
                + columnId
                + ": segments cover "
                + sum
                + " rows but column 0 declares "
                + rows);
      }
    }
    long dataRows = rows == null ? 0 : rows;
    validateTerminalOffset(
        tableName, metadata.groupIndex(), offsetChunks.get(0), offsetValues, dataRows, file);
    return new CsrGroup(
        tableName,
        direction,
        metadata.groupIndex(),
        dataRows,
        offsetChunks.get(0),
        lengthChunks.get(0),
        body.chunks(),
        CommittedVisibility.from(body.versions()),
        file);
  }

  /**
   * The final stored region end must equal the data-row count. Packed-density gaps are inside the
   * final region, so a shorter terminal offset would silently leave trailing rows unaddressed.
   */
  private static void validateTerminalOffset(
      String tableName,
      long groupIndex,
      ColumnChunk offsetChunk,
      long headerValues,
      long dataRows,
      PageFile file) {
    if (headerValues == 0) {
      if (dataRows != 0) {
        throw new FormatException(
            tableName
                + " group "
                + groupIndex
                + ": CSR header holds no offsets but the data body has "
                + dataRows
                + " rows");
      }
      return;
    }
    StorageMetadata.ColumnChunkData first = offsetChunk.segments().get(0);
    Column offsets =
        Column.open(
            tableName,
            0,
            "csrOffset",
            first.dataType(),
            offsetChunk,
            file,
            headerValues,
            new ScanMetrics());
    long[] terminal = new long[1];
    offsets.decodeContiguous(headerValues - 1, 1, terminal, 0);
    if (terminal[0] < 0 || terminal[0] != dataRows) {
      throw new FormatException(
          tableName
              + " group "
              + groupIndex
              + ": final CSR region end "
              + terminal[0]
              + " differs from the "
              + dataRows
              + " data rows");
    }
  }

  private static long requireHeaderChunk(
      String tableName, NodeGroupMetadata metadata, ColumnChunk chunk, String name, PageFile file) {
    if (chunk.segments().isEmpty()) {
      throw new FormatException(
          tableName
              + " group "
              + metadata.groupIndex()
              + ": CSR header "
              + name
              + " chunk carries no segments");
    }
    long values = 0;
    for (StorageMetadata.ColumnChunkData segment : chunk.segments()) {
      LogicalTypeFrame type = segment.dataType();
      if (type.logicalCode() != SerializedLogicalType.LOGICAL_UINT64
          || type.physicalCode() != SerializedLogicalType.PHYSICAL_UINT64) {
        throw new FormatException(
            segment.sourceLocation()
                + ": CSR header "
                + name
                + " stores "
                + type
                + " instead of UINT64");
      }
      if (segment.numValues() < 0) {
        throw new FormatException(
            segment.sourceLocation() + ": CSR header " + name + " declares negative values");
      }
      values = Math.addExact(values, segment.numValues());
      if (segment.nullData() != null) {
        throw new FormatException(
            segment.sourceLocation() + ": CSR header " + name + " carries a null side-chunk");
      }
      int code = segment.metadata().compression().compressionCode();
      if (code == Codecs.BOOLEAN_BITPACKING || code == 4) {
        throw new FormatException(
            segment.sourceLocation()
                + ": CSR header "
                + name
                + " uses unsupported codec "
                + segment.metadata().compression().compressionName());
      }
      PageRange range = segment.metadata().pageRange();
      if (code == Codecs.CONSTANT) {
        if (!range.isAbsent()) {
          throw new FormatException(
              segment.sourceLocation()
                  + ": constant CSR header "
                  + name
                  + " segment must occupy zero pages, got "
                  + range);
        }
      } else if (segment.numValues() > 0 && (range.isAbsent() || range.numPages() == 0)) {
        throw new FormatException(
            segment.sourceLocation()
                + ": non-constant CSR header "
                + name
                + " segment declares no pages");
      } else if (!range.isAbsent() && range.endPageExclusive() > file.filePageCount()) {
        throw new FormatException(
            segment.sourceLocation()
                + ": page range "
                + range
                + " leaves the file's "
                + file.filePageCount()
                + " pages");
      }
    }
    if (values > MAX_HEADER_VALUES) {
      throw new FormatException(
          tableName
              + " group "
              + metadata.groupIndex()
              + ": CSR header "
              + name
              + " holds "
              + values
              + " values over "
              + MAX_HEADER_VALUES);
    }
    return values;
  }

  private static void validateSegment(
      String tableName,
      long groupIndex,
      int columnId,
      StorageMetadata.ColumnChunkData segment,
      PageFile file) {
    if (segment.numValues() < 0) {
      throw new FormatException(
          segment.sourceLocation() + ": segment declares a negative value count");
    }
    ChunkedNodeGroup.validateSegment(
        tableName, "group " + groupIndex, columnId, segment, file.filePageCount());
  }

  /** The relationship table's catalog name. */
  public String tableName() {
    return tableName;
  }

  /** The stored direction of this group. */
  public RelDirection direction() {
    return direction;
  }

  /** The group's position in its direction collection. */
  public long groupIndex() {
    return groupIndex;
  }

  /** The number of decoded data rows, including packed-density gap rows. */
  public long numRows() {
    return dataRows;
  }

  /** The committed visibility of the data rows. */
  public CommittedVisibility visibility() {
    return visibility;
  }

  /** Whether the group has no checkpointed data at all. */
  public boolean isEmpty() {
    return dataChunks.isEmpty();
  }

  /** The per-column chunks in column-id order. */
  List<ColumnChunk> chunks() {
    return dataChunks;
  }

  /** Opens the CSR offset header column for one scan's selective decode. */
  Column openOffsetColumn(ScanMetrics metrics) {
    return openHeaderColumn("csrOffset", offsetChunk, metrics);
  }

  /** Opens the CSR length header column for one scan's selective decode. */
  Column openLengthColumn(ScanMetrics metrics) {
    return openHeaderColumn("csrLength", lengthChunk, metrics);
  }

  private Column openHeaderColumn(String name, ColumnChunk chunk, ScanMetrics metrics) {
    if (chunk == null) {
      return null;
    }
    StorageMetadata.ColumnChunkData first = chunk.segments().get(0);
    long rows = 0;
    for (StorageMetadata.ColumnChunkData segment : chunk.segments()) {
      rows += segment.numValues();
    }
    return Column.open(tableName, 0, name, first.dataType(), chunk, file, rows, metrics);
  }
}
