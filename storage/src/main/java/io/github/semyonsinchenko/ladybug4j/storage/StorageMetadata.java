package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.storage.model.IndexStorageInfo;
import io.github.semyonsinchenko.ladybug4j.storage.model.PageRange;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The immutable decoded storage-metadata snapshot of one database: the ID-sorted node-table
 * section, the relationship-group section, and the consumed page-manager tail. Every record carries
 * the absolute source location ({@code page p offset o} inside the metadata page range) it was
 * decoded from, so the column and index readers navigate without re-deriving layout.
 *
 * <p>The page-manager tail is consumed and reported but never interpreted; index storage buffers
 * and HyperLogLog registers stay bounded opaque bytes. {@link #consumedBytes()} is the exact number
 * of section bytes the decoder consumed; bytes after it are unverified recycled-page padding.
 *
 * <p>Lifetime: immutable metadata ({@code IMMUTABLE_PLAN}); the records describe persisted state
 * ({@code DURABLE}) but own no buffers, leases, or mapped pages.
 */
public record StorageMetadata(
    List<NodeTableStorage> nodeTables,
    List<RelGroupStorage> relGroups,
    List<PageRange> pageManagerFreeRanges,
    long pageManagerOffset,
    long consumedBytes) {

  public StorageMetadata {
    nodeTables = List.copyOf(nodeTables);
    relGroups = List.copyOf(relGroups);
    pageManagerFreeRanges = List.copyOf(pageManagerFreeRanges);
  }

  /** The storage of one node table: node groups, table statistics, and index storage info. */
  public record NodeTableStorage(
      long tableId,
      List<NodeGroupMetadata> nodeGroups,
      TableStatsMetadata stats,
      List<IndexStorageInfo> indexes,
      String sourceLocation) {

    public NodeTableStorage {
      nodeGroups = List.copyOf(nodeGroups);
      indexes = List.copyOf(indexes);
    }

    /** The total rows across checkpointed node groups as declared by the table statistics. */
    public long declaredCardinality() {
      return stats.cardinality();
    }
  }

  /** One typed index-info prefix followed by the size-prefixed opaque storage buffer. */
  public record IndexStorageInfo(
      String name,
      String indexType,
      long tableId,
      List<Integer> columnIds,
      List<Integer> keyDataTypeCodes,
      boolean primary,
      boolean builtin,
      byte[] opaqueStorageBuffer,
      String sourceLocation) {

    public IndexStorageInfo {
      columnIds = List.copyOf(columnIds);
      keyDataTypeCodes = List.copyOf(keyDataTypeCodes);
      opaqueStorageBuffer = opaqueStorageBuffer == null ? new byte[0] : opaqueStorageBuffer.clone();
    }

    /** The opaque storage buffer size in bytes; contents are never interpreted. */
    public int opaqueStorageBufferSize() {
      return opaqueStorageBuffer.length;
    }

    /** Content equality: array identity would break the repeated-decode snapshot contract. */
    @Override
    public boolean equals(Object other) {
      return other instanceof IndexStorageInfo that
          && name.equals(that.name)
          && indexType.equals(that.indexType)
          && tableId == that.tableId
          && columnIds.equals(that.columnIds)
          && keyDataTypeCodes.equals(that.keyDataTypeCodes)
          && primary == that.primary
          && builtin == that.builtin
          && java.util.Arrays.equals(opaqueStorageBuffer, that.opaqueStorageBuffer)
          && sourceLocation.equals(that.sourceLocation);
    }

    @Override
    public int hashCode() {
      int result = name.hashCode();
      result = 31 * result + indexType.hashCode();
      result = 31 * result + Long.hashCode(tableId);
      result = 31 * result + columnIds.hashCode();
      result = 31 * result + keyDataTypeCodes.hashCode();
      result = 31 * result + (primary ? 1 : 0);
      result = 31 * result + (builtin ? 1 : 0);
      result = 31 * result + java.util.Arrays.hashCode(opaqueStorageBuffer);
      result = 31 * result + sourceLocation.hashCode();
      return result;
    }
  }

  /** One node group: identity, compression flag, format, and its checkpointed chunked group. */
  public record NodeGroupMetadata(
      long groupIndex,
      boolean enableCompression,
      int formatCode,
      ChunkedGroupMetadata checkpointed,
      String sourceLocation) {

    /** Whether the group carries CSR headers (native {@code NodeGroupDataFormat::CSR}). */
    public boolean isCsr() {
      return formatCode == StorageMetadataReader.FORMAT_CSR;
    }
  }

  /**
   * One checkpointed chunked group: the CSR offset/length header chunk vectors for CSR-format
   * groups, plus the chunked-group body.
   */
  public record ChunkedGroupMetadata(
      List<ColumnChunk> csrOffsetChunks, List<ColumnChunk> csrLengthChunks, ChunkedGroupBody body) {

    public ChunkedGroupMetadata {
      csrOffsetChunks = List.copyOf(csrOffsetChunks);
      csrLengthChunks = List.copyOf(csrLengthChunks);
    }
  }

  /** The chunked-group body: column chunks, first row index, and optional version info. */
  public record ChunkedGroupBody(
      List<ColumnChunk> chunks, long startRowIdx, VersionInfoMetadata versions) {

    public ChunkedGroupBody {
      chunks = List.copyOf(chunks);
    }
  }

  /** One column chunk: compression flag and its metadata-carrying segments. */
  public record ColumnChunk(
      boolean enableCompression, List<ColumnChunkData> segments, String sourceLocation) {

    public ColumnChunk {
      segments = List.copyOf(segments);
    }
  }

  /**
   * One column chunk segment: the column's logical type, on-disk metadata, and the child frames the
   * physical type embeds (null chunk, string dictionary, list children, struct children).
   */
  public record ColumnChunkData(
      LogicalTypeFrame dataType,
      ColumnChunkMetadata metadata,
      boolean enableCompression,
      ColumnChunkMetadata nullData,
      StringChunkData stringData,
      ListChunkData listData,
      List<ColumnChunkData> structChildren,
      String sourceLocation) {

    public ColumnChunkData {
      structChildren = List.copyOf(structChildren);
    }

    /** The page range holding the segment's data pages. */
    public PageRange pageRange() {
      return metadata.pageRange();
    }

    /** The number of values the segment declares. */
    public long numValues() {
      return metadata.numValues();
    }

    /** The string sub-chunks, or {@code null} when the physical type is not string-like. */
    public StringChunkData stringData() {
      return stringData;
    }
  }

  /** The string chunk children: index chunk plus the dictionary offset and data chunks. */
  public record StringChunkData(
      ColumnChunkData indexChunk,
      ColumnChunkData dictionaryOffsetChunk,
      ColumnChunkData dictionaryDataChunk) {}

  /** The list chunk children: size, data, and offset chunks (native order). */
  public record ListChunkData(
      ColumnChunkData sizeChunk, ColumnChunkData dataChunk, ColumnChunkData offsetChunk) {}

  /** On-disk chunk metadata: page range, value count, and compression metadata. */
  public record ColumnChunkMetadata(
      PageRange pageRange,
      long numValues,
      CompressionMetadata compression,
      String sourceLocation) {}

  /** One compression metadata frame: statistics bounds, algorithm, and optional ALP extras. */
  public record CompressionMetadata(
      Int128 min,
      Int128 max,
      int compressionCode,
      AlpMetadata alp,
      List<CompressionMetadata> children,
      String sourceLocation) {

    public CompressionMetadata {
      children = List.copyOf(children);
    }

    /** Whether the frame claims constant compression. */
    public boolean isConstant() {
      return compressionCode == 3;
    }
  }

  /**
   * A column's persisted {@code [min, max]} as native {@code ColumnStats} doubles in the physical
   * domain: integers widened, {@code DATE} as days, timestamps as their raw {@code int64}. Equality
   * compares bit patterns, so {@code -0.0} and NaN payloads stay distinct.
   */
  public record ColumnRange(double min, double max) {

    @Override
    public boolean equals(Object other) {
      return other instanceof ColumnRange that
          && Double.doubleToRawLongBits(min) == Double.doubleToRawLongBits(that.min)
          && Double.doubleToRawLongBits(max) == Double.doubleToRawLongBits(that.max);
    }

    @Override
    public int hashCode() {
      return 31 * Long.hashCode(Double.doubleToRawLongBits(min))
          + Long.hashCode(Double.doubleToRawLongBits(max));
    }
  }

  /** The ALP float-compression extras (exponent, factor, exception bookkeeping). */
  public record AlpMetadata(int exponent, int factor, int exceptionCount, int exceptionCapacity) {}

  /**
   * Table statistics: declared cardinality plus, per column, one HyperLogLog slot ({@code null} for
   * a column the native writer kept without HyperLogLog, nested types) and one persisted value
   * range ({@code null} when native wrote none: untracked types and columns without a non-null
   * value).
   */
  public record TableStatsMetadata(
      long cardinality,
      List<byte[]> hyperLogLogs,
      List<ColumnRange> ranges,
      String sourceLocation) {

    public TableStatsMetadata {
      hyperLogLogs = Collections.unmodifiableList(new ArrayList<>(hyperLogLogs));
      ranges = Collections.unmodifiableList(new ArrayList<>(ranges));
      if (ranges.size() != hyperLogLogs.size()) {
        throw new IllegalArgumentException(
            "statistics carry "
                + hyperLogLogs.size()
                + " columns but "
                + ranges.size()
                + " ranges");
      }
    }

    /** Statistics whose columns carry no persisted range. */
    public static TableStatsMetadata withoutRanges(
        long cardinality, List<byte[]> hyperLogLogs, String sourceLocation) {
      return new TableStatsMetadata(
          cardinality,
          hyperLogLogs,
          Collections.nCopies(hyperLogLogs.size(), null),
          sourceLocation);
    }

    /** The number of per-column statistic slots. */
    public int columnCount() {
      return hyperLogLogs.size();
    }

    /** Content equality: array identity would break the repeated-decode snapshot contract. */
    @Override
    public boolean equals(Object other) {
      if (!(other instanceof TableStatsMetadata that)
          || cardinality != that.cardinality
          || hyperLogLogs.size() != that.hyperLogLogs.size()
          || !ranges.equals(that.ranges)) {
        return false;
      }
      for (int i = 0; i < hyperLogLogs.size(); i++) {
        if (!java.util.Arrays.equals(hyperLogLogs.get(i), that.hyperLogLogs.get(i))) {
          return false;
        }
      }
      return true;
    }

    @Override
    public int hashCode() {
      int result = 31 * Long.hashCode(cardinality) + ranges.hashCode();
      for (byte[] hyperLogLog : hyperLogLogs) {
        result = 31 * result + java.util.Arrays.hashCode(hyperLogLog);
      }
      return result;
    }
  }

  /** Visibility/version metadata of one checkpointed group. */
  public record VersionInfoMetadata(List<VectorVersionMetadata> vectors, String sourceLocation) {

    public VersionInfoMetadata {
      // Null entries mark untracked slots (native resizes with nullptrs), so this list cannot use
      // List.copyOf, which rejects null elements.
      vectors = Collections.unmodifiableList(new ArrayList<>(vectors));
    }

    /** The number of tracked vectors ({@code null} entries mark untracked slots). */
    public int vectorCount() {
      return vectors.size();
    }
  }

  /**
   * One vector's version metadata: insertion and deletion status codes, the shared deletion version
   * when tracked, and whether the full per-slot deletion array (consumed as opaque) followed.
   * Native {@code InsertionStatus}: {@code 0} none, {@code 1} check-version, {@code 2}
   * always-inserted; {@code DeletionStatus}: {@code 0} none, {@code 1} check-version.
   */
  public record VectorVersionMetadata(
      int insertionStatusCode,
      int deletionStatusCode,
      Long sameDeletionVersion,
      long[] deletedVersions,
      String sourceLocation) {

    /**
     * The fixed per-slot deletion array length: native {@code DEFAULT_VECTOR_CAPACITY} words of the
     * pinned build, a format fact independent of the execution vector capacity.
     */
    public static final int DELETED_VERSIONS_SLOTS = 2048;

    /** Whether any deletion versions are tracked for this vector. */
    public boolean hasDeletions() {
      return deletionStatusCode == 1;
    }

    /**
     * The per-slot deletion version of one vector slot: a committed transaction stamp marks the row
     * deleted, {@code INVALID_TRANSACTION} (all bits set) marks it not deleted. Only present when
     * {@code sameDeletionVersion} is {@code INVALID_TRANSACTION}.
     */
    public long deletedVersionAt(int slot) {
      if (deletedVersions == null) {
        throw new IllegalStateException("vector carries no per-slot deletion array");
      }
      return deletedVersions[slot];
    }

    /** Content equality: array identity would break the repeated-decode snapshot contract. */
    @Override
    public boolean equals(Object other) {
      return other instanceof VectorVersionMetadata that
          && insertionStatusCode == that.insertionStatusCode
          && deletionStatusCode == that.deletionStatusCode
          && java.util.Objects.equals(sameDeletionVersion, that.sameDeletionVersion)
          && java.util.Arrays.equals(deletedVersions, that.deletedVersions)
          && sourceLocation.equals(that.sourceLocation);
    }

    @Override
    public int hashCode() {
      int result = insertionStatusCode;
      result = 31 * result + deletionStatusCode;
      result = 31 * result + java.util.Objects.hashCode(sameDeletionVersion);
      result = 31 * result + java.util.Arrays.hashCode(deletedVersions);
      result = 31 * result + sourceLocation.hashCode();
      return result;
    }
  }

  /**
   * One relationship group's storage: per inner table the node pair and its declared directions.
   */
  public record RelGroupStorage(long groupId, List<InnerRelStorage> inners, String sourceLocation) {

    public RelGroupStorage {
      inners = List.copyOf(inners);
    }
  }

  /**
   * One stored inner relationship table: the resolved node pair, its relationship table ID, the
   * endpoint multiplicities, the next relationship offset, and exactly the per-direction CSR
   * collections the catalog declares stored (in native {@code FWD}, {@code BWD} order).
   */
  public record InnerRelStorage(
      long srcTableId,
      long dstTableId,
      long relTableId,
      int srcMultiplicityCode,
      int dstMultiplicityCode,
      long nextRelOffset,
      List<RelDirectionStorage> directions,
      String sourceLocation) {

    public InnerRelStorage {
      directions = List.copyOf(directions);
    }

    /** The collection for {@code direction}, or {@code null} when the table does not store it. */
    public RelDirectionStorage direction(RelDirection direction) {
      for (RelDirectionStorage storage : directions) {
        if (storage.direction() == direction) {
          return storage;
        }
      }
      return null;
    }
  }

  /** One per-direction CSR collection: direction tag, node groups, and table statistics. */
  public record RelDirectionStorage(
      RelDirection direction,
      List<NodeGroupMetadata> nodeGroups,
      TableStatsMetadata stats,
      String sourceLocation) {

    public RelDirectionStorage {
      nodeGroups = List.copyOf(nodeGroups);
    }

    /** The direction's declared row count from its table statistics (may lag deletes). */
    public long declaredCardinality() {
      return stats.cardinality();
    }
  }
}
