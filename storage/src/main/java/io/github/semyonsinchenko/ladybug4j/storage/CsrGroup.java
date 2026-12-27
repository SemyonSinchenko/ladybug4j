package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CompressionType;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.StateOwnership;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadata.ChunkedGroupBody;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadata.ColumnChunk;
import io.github.semyonsinchenko.ladybug4j.storage.StorageMetadata.NodeGroupMetadata;
import io.github.semyonsinchenko.ladybug4j.storage.model.PageRange;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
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

  /** The v0.22.1 {@code NODE_GROUP_SIZE}, the maximum number of header node slots. */
  public static final int MAX_HEADER_VALUES = NativeFormat.NODE_GROUP_SIZE;

  /** The support entry for this durable contract. */
  public static final SupportEntry SUPPORT =
      SupportEntry.implemented(
          "storage",
          "CsrGroup",
          "LBJ-storage-csr-group",
          java.util.Set.of(StateOwnership.DURABLE),
          "checkpointed CSR node groups of clean v0.22.1 relationship tables: optional empty "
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
  // Data columns at their column IDs, then the offset and the length header.
  private final SegmentCache segments;
  // Header windows that passed the CSR header rule; a count sums their lengths only.
  private final HeaderWindowMask validatedHeaderWindows = new HeaderWindowMask();

  /** Header entries per validation bit; {@code NODE_GROUP_SIZE / HEADER_WINDOW} is 64. */
  static final int HEADER_WINDOW = HeaderWindowMask.WINDOW;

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
    this.segments = new SegmentCache(this.dataChunks.size() + 2);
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
      BufferManager cache) {
    PageFile file = cache.file();
    String where = tableName + " " + direction.lowerName() + " group " + metadata.groupIndex();
    if (!metadata.isCsr()) {
      throw new FormatException(
          metadata.sourceLocation() + ": " + where + ": expected a CSR-format node group");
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
          metadata.sourceLocation()
              + ": "
              + where
              + ": a CSR header carries exactly one offset and one length chunk");
    }
    long offsetValues = requireHeaderChunk(where, offsetChunks.get(0), "offset", file);
    long lengthValues = requireHeaderChunk(where, lengthChunks.get(0), "length", file);
    if (offsetValues != lengthValues) {
      throw new FormatException(
          offsetChunks.get(0).sourceLocation()
              + ": "
              + where
              + ": CSR offset/length header counts disagree: "
              + offsetValues
              + " vs "
              + lengthValues);
    }
    if (body.startRowIdx() != 0) {
      throw new FormatException(
          metadata.sourceLocation()
              + ": "
              + where
              + ": chunked CSR body starts at row "
              + body.startRowIdx()
              + " instead of 0");
    }
    if (body.chunks().size() != columnCount) {
      throw new FormatException(
          metadata.sourceLocation()
              + ": "
              + where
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
            chunk.sourceLocation()
                + ": "
                + where
                + " column "
                + columnId
                + ": chunk carries no segments");
      }
      long sum = 0;
      for (StorageMetadata.ColumnChunkData segment : chunk.segments()) {
        sum = Math.addExact(sum, segment.numValues());
        if (columnId >= 2) {
          requireSupportedPropertyCodecs(where, columnId, segment);
        }
        validateSegment(where, columnId, segment, file);
      }
      if (rows == null) {
        rows = sum;
      } else if (rows != sum) {
        throw new FormatException(
            chunk.sourceLocation()
                + ": "
                + where
                + " column "
                + columnId
                + ": segments cover "
                + sum
                + " rows but column 0 declares "
                + rows);
      }
    }
    long dataRows = rows == null ? 0 : rows;
    validateTerminalOffset(tableName, where, offsetChunks.get(0), offsetValues, dataRows, cache);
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
   * Rejects an unknown codec on a relationship property column as an unsupported feature, before
   * any page read. Neighbor and {@code _ID} columns keep the format-level rejection: a corrupt core
   * column is a malformed database, not an unsupported property body.
   */
  private static void requireSupportedPropertyCodecs(
      String where, int columnId, StorageMetadata.ColumnChunkData segment) {
    requireSupportedPropertyCodec(where, columnId, segment, segment.metadata());
    if (segment.nullData() != null) {
      requireSupportedPropertyCodec(where, columnId, segment, segment.nullData());
    }
    StorageMetadata.StringChunkData strings = segment.stringData();
    if (strings != null) {
      requireSupportedPropertyCodec(where, columnId, segment, strings.indexChunk().metadata());
      requireSupportedPropertyCodec(
          where, columnId, segment, strings.dictionaryOffsetChunk().metadata());
      requireSupportedPropertyCodec(
          where, columnId, segment, strings.dictionaryDataChunk().metadata());
    }
  }

  private static void requireSupportedPropertyCodec(
      String where,
      int columnId,
      StorageMetadata.ColumnChunkData segment,
      StorageMetadata.ColumnChunkMetadata metadata) {
    int code = metadata.compression().compressionCode();
    if (!Codecs.isSupported(code)) {
      throw new UnsupportedFeatureException(
          StorageContracts.REL_TABLE,
          metadata.sourceLocation()
              + ": "
              + where
              + " relationship property column "
              + columnId
              + " uses unsupported codec "
              + Codecs.name(code));
    }
  }

  /**
   * The final stored region end must equal the data-row count. Packed-density gaps are inside the
   * final region, so a shorter terminal offset would silently leave trailing rows unaddressed.
   */
  private static void validateTerminalOffset(
      String tableName,
      String where,
      ColumnChunk offsetChunk,
      long headerValues,
      long dataRows,
      BufferManager cache) {
    if (headerValues == 0) {
      if (dataRows != 0) {
        throw new FormatException(
            offsetChunk.sourceLocation()
                + ": "
                + where
                + ": CSR header holds no offsets but the data body has "
                + dataRows
                + " rows");
      }
      return;
    }
    StorageMetadata.ColumnChunkData first = offsetChunk.segments().get(0);
    long terminal;
    ScanMetrics metrics = new ScanMetrics();
    try (PagePins frames = cache.openPins(1, metrics)) {
      Column offsets =
          Column.open(
              tableName,
              0,
              "csrOffset",
              first.dataType(),
              offsetChunk,
              frames,
              null,
              headerValues,
              metrics);
      terminal = offsets.valueAt(headerValues - 1);
    }
    if (terminal < 0 || terminal != dataRows) {
      throw new FormatException(
          first.sourceLocation()
              + ": "
              + where
              + ": final CSR region end "
              + terminal
              + " differs from the "
              + dataRows
              + " data rows");
    }
  }

  private static long requireHeaderChunk(
      String where, ColumnChunk chunk, String name, PageFile file) {
    if (chunk.segments().isEmpty()) {
      throw new FormatException(
          chunk.sourceLocation()
              + ": "
              + where
              + ": CSR header "
              + name
              + " chunk carries no segments");
    }
    long values = 0;
    for (StorageMetadata.ColumnChunkData segment : chunk.segments()) {
      LogicalTypeFrame type = segment.dataType();
      if (type.logicalCode() != LogicalTypeId.UINT64.nativeCode()
          || type.physicalCode() != PhysicalTypeId.UINT64.nativeCode()) {
        throw new FormatException(
            segment.sourceLocation()
                + ": "
                + where
                + ": CSR header "
                + name
                + " stores "
                + type
                + " instead of UINT64");
      }
      if (segment.numValues() < 0) {
        throw new FormatException(
            segment.sourceLocation()
                + ": "
                + where
                + ": CSR header "
                + name
                + " declares negative values");
      }
      values = Math.addExact(values, segment.numValues());
      if (segment.nullData() != null) {
        throw new FormatException(
            segment.sourceLocation()
                + ": "
                + where
                + ": CSR header "
                + name
                + " carries a null side-chunk");
      }
      int code = segment.metadata().compression().compressionCode();
      if (code == CompressionType.BOOLEAN_BITPACKING.nativeCode()
          || code == CompressionType.ALP.nativeCode()) {
        throw new FormatException(
            segment.sourceLocation()
                + ": "
                + where
                + ": CSR header "
                + name
                + " uses unsupported codec "
                + Codecs.name(segment.metadata().compression().compressionCode()));
      }
      PageRange range = segment.metadata().pageRange();
      if (code == CompressionType.CONSTANT.nativeCode()) {
        if (!range.isAbsent()) {
          throw new FormatException(
              segment.sourceLocation()
                  + ": "
                  + where
                  + ": constant CSR header "
                  + name
                  + " segment must occupy zero pages, got "
                  + range);
        }
      } else if (segment.numValues() > 0 && (range.isAbsent() || range.numPages() == 0)) {
        throw new FormatException(
            segment.sourceLocation()
                + ": "
                + where
                + ": non-constant CSR header "
                + name
                + " segment declares no pages");
      } else if (!range.isAbsent() && range.endPageExclusive() > file.filePageCount()) {
        throw new FormatException(
            segment.sourceLocation()
                + ": "
                + where
                + ": page range "
                + range
                + " leaves the file's "
                + file.filePageCount()
                + " pages");
      }
    }
    if (values > MAX_HEADER_VALUES) {
      throw new FormatException(
          chunk.sourceLocation()
              + ": "
              + where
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
      String where, int columnId, StorageMetadata.ColumnChunkData segment, PageFile file) {
    if (segment.numValues() < 0) {
      throw new FormatException(
          segment.sourceLocation()
              + ": "
              + where
              + " column "
              + columnId
              + ": segment declares a negative value count");
    }
    ChunkedNodeGroup.validateSegment(where, "chunk", columnId, segment, file.filePageCount());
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

  /** Whether header entries {@code [from, to)} all lie in windows that passed the header rule. */
  boolean headerWindowsValidated(int from, int to) {
    return validatedHeaderWindows.covers(from, to);
  }

  /** Records that the whole header window starting at {@code from} passed the header rule. */
  void markHeaderWindowValidated(int from) {
    validatedHeaderWindows.markPassed(from);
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

  /**
   * The decoded segments of this group's data columns, shared by every scan; a data column's cache
   * index is its column ID.
   */
  SegmentCache segmentCache() {
    return segments;
  }

  /** The source location of the offset header chunk, or {@code "unknown source"}. */
  String offsetSourceLocation() {
    return chunkSource(offsetChunk);
  }

  /** The CSR offset header chunk, or {@code null} for an empty group. */
  ColumnChunk offsetChunk() {
    return offsetChunk;
  }

  /** The CSR length header chunk, or {@code null} for an empty group. */
  ColumnChunk lengthChunk() {
    return lengthChunk;
  }

  /** The source location of the length header chunk, or {@code "unknown source"}. */
  String lengthSourceLocation() {
    return chunkSource(lengthChunk);
  }

  /** The source location of one data column chunk. */
  String columnSourceLocation(int columnId) {
    return chunkSource(dataChunks.get(columnId));
  }

  private static String chunkSource(ColumnChunk chunk) {
    return chunk == null ? "unknown source" : chunk.sourceLocation();
  }

  /** Opens the CSR offset header column over one scan's page pins. */
  Column openOffsetColumn(PagePins frames, ScanMetrics metrics) {
    return openHeaderColumn("csrOffset", offsetChunk, dataChunks.size(), frames, metrics);
  }

  /** Opens the CSR length header column over one scan's page pins. */
  Column openLengthColumn(PagePins frames, ScanMetrics metrics) {
    return openHeaderColumn("csrLength", lengthChunk, dataChunks.size() + 1, frames, metrics);
  }

  private Column openHeaderColumn(
      String name, ColumnChunk chunk, int cacheIndex, PagePins frames, ScanMetrics metrics) {
    if (chunk == null) {
      return null;
    }
    StorageMetadata.ColumnChunkData first = chunk.segments().get(0);
    long rows = 0;
    for (StorageMetadata.ColumnChunkData segment : chunk.segments()) {
      rows += segment.numValues();
    }
    return Column.open(
        tableName,
        0,
        name,
        first.dataType(),
        chunk,
        frames,
        null,
        rows,
        metrics,
        StorageContracts.NODE_TABLE,
        0,
        segments,
        cacheIndex);
  }
}
