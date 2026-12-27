package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.Catalog;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CompressionType;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.LogicalTypeUtils;
import io.github.semyonsinchenko.ladybug4j.storage.model.PageRange;
import io.github.semyonsinchenko.ladybug4j.storage.model.RelDirection;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.IntFunction;

/**
 * Decodes the metadata page range of a validated version-49 database into typed records, in native
 * ID-sorted order: the node-table section (node groups, per-column chunk metadata, statistics, and
 * per-table index storage info whose storage buffer stays opaque), the relationship-group section
 * (per inner table the node pair plus its catalog-declared per-direction CSR node-group
 * collections), and the trailing page-manager section consumed as a validated bounded opaque tail.
 * Every record carries the absolute source page and offset it was decoded from, so reports and the
 * column and index readers can navigate without re-deriving layout.
 *
 * <p>Validation (before the snapshot publishes): every storage table ID exists in the decoded
 * catalog, every inner relationship info resolves to node tables, node-group and CSR page ranges
 * fit the file geometry, and every catalog-declared direction collection of each stored
 * relationship table is present. The sections consume their frames exactly; stale bytes after the
 * section end are unverified page tail (native recycles pages without zeroing). Catalog and
 * metadata inspection never touches a column-payload page.
 *
 * <p>Compression codec internals, CSR row layout, and statistics semantics decode at the
 * metadata-record level only; interpreting them for data access is later-stage scope.
 *
 * <p>Lifetime: one decode run ({@code EXECUTION_GLOBAL}); the snapshot outlives it as immutable
 * heap metadata ({@code IMMUTABLE_PLAN}).
 */
public final class StorageMetadataReader {

  /** Maximum node groups or chunks of one collection, bounding allocation before decode. */
  public static final long MAX_GROUPS = 1 << 20;

  /** Maximum segments or child chunks of one column chunk frame. */
  public static final long MAX_SEGMENTS = 1 << 16;

  /** Maximum version vectors of one node group. */
  public static final long MAX_VECTORS = 1 << 16;

  /** Maximum registered indexes of one node table. */
  public static final long MAX_INDEXES = 1 << 16;

  /** Maximum free-range entries of the page-manager tail. */
  public static final long MAX_PAGE_MANAGER_ENTRIES = 1 << 24;

  /** Byte width of one native {@code StorageValue} statistics slot (an int128 union). */
  private static final int STORAGE_VALUE_BYTES = 16;

  /** Byte width of the serialized HyperLogLog register array ({@code 1 << 6}). */
  private static final int HLL_BYTES = 64;

  /** Node-group data format codes (native {@code NodeGroupDataFormat}). */
  public static final int FORMAT_REGULAR = 0;

  public static final int FORMAT_CSR = 1;

  private StorageMetadataReader() {}

  /**
   * Decodes and validates the metadata section of {@code file} against {@code catalog}. The caller
   * must have validated the header and decoded the catalog first: cross-reference validation needs
   * the snapshot.
   */
  public static StorageMetadata read(PageFile file, DatabaseHeader header, Catalog catalog) {
    try (PageRangeReader reader = PageRangeReader.open(file, header.metadataPageRange())) {
      long nodeSectionOffset = reader.position();
      long nodeTableCount = reader.readVectorCount(MAX_GROUPS, 8);
      List<StorageMetadata.NodeTableStorage> nodeTables = new ArrayList<>();
      for (long i = 0; i < nodeTableCount; i++) {
        nodeTables.add(readNodeTable(reader, header, catalog));
      }
      long relSectionOffset = reader.position();
      long relGroupCount = reader.readVectorCount(MAX_GROUPS, 8);
      List<StorageMetadata.RelGroupStorage> relGroups = new ArrayList<>();
      for (long i = 0; i < relGroupCount; i++) {
        relGroups.add(readRelGroup(reader, header, catalog));
      }
      long pageManagerOffset = reader.position();
      long entryCount = reader.readVectorCount(MAX_PAGE_MANAGER_ENTRIES, 8);
      List<PageRange> freeRanges = new ArrayList<>();
      for (long i = 0; i < entryCount; i++) {
        freeRanges.add(new PageRange(reader.readI32(), reader.readI32()));
      }
      long consumedBytes = reader.position();
      requireValidFreeRanges(reader, freeRanges, pageManagerOffset);
      StorageMetadata metadata =
          new StorageMetadata(nodeTables, relGroups, freeRanges, pageManagerOffset, consumedBytes);
      validateCrossReferences(reader, metadata, catalog);
      return metadata;
    }
  }

  private static StorageMetadata.NodeTableStorage readNodeTable(
      PageRangeReader reader, DatabaseHeader header, Catalog catalog) {
    long recordOffset = reader.position();
    long tableId = reader.readU64();
    CatalogEntry entry = requireCatalogTable(reader, catalog, tableId, true, recordOffset);
    long groupCountOffset = reader.position();
    long groupCount = reader.readVectorCount(MAX_GROUPS, 4);
    List<StorageMetadata.NodeGroupMetadata> groups = new ArrayList<>();
    for (long i = 0; i < groupCount; i++) {
      groups.add(readNodeGroup(reader, header));
    }
    requireAscendingGroupIndexes(reader, groups, groupCountOffset, "node table " + tableId);
    CatalogEntry.PropertyCollection properties =
        ((CatalogEntry.NodeTablePayload) entry.payload()).properties();
    StorageMetadata.TableStatsMetadata stats =
        readTableStats(
            reader, "node table " + entry.name(), columnId -> propertyName(properties, columnId));
    long indexCountOffset = reader.position();
    long indexCount = reader.readVectorCount(MAX_INDEXES, 1);
    List<StorageMetadata.IndexStorageInfo> indexes = new ArrayList<>();
    for (long i = 0; i < indexCount; i++) {
      indexes.add(readIndexStorageInfo(reader));
    }
    return new StorageMetadata.NodeTableStorage(
        tableId, groups, stats, indexes, reader.sourceLocation(recordOffset));
  }

  private static StorageMetadata.IndexStorageInfo readIndexStorageInfo(PageRangeReader reader) {
    long recordOffset = reader.position();
    String name = reader.readString(CatalogReader.MAX_STRING_BYTES);
    String indexType = reader.readString(CatalogReader.MAX_STRING_BYTES);
    long tableId = reader.readU64();
    long columnCount = reader.readVectorCount(CatalogReader.MAX_PROPERTIES, 4);
    List<Integer> columnIds = new ArrayList<>();
    for (long i = 0; i < columnCount; i++) {
      columnIds.add(reader.readI32());
    }
    long keyTypeCount = reader.readVectorCount(CatalogReader.MAX_PROPERTIES, 1);
    List<Integer> keyDataTypes = new ArrayList<>();
    for (long i = 0; i < keyTypeCount; i++) {
      keyDataTypes.add(reader.readU8());
    }
    boolean primary = reader.readBool();
    boolean builtin = reader.readBool();
    int bufferOffset = (int) reader.position();
    long bufferSize = reader.readU64();
    if (Long.compareUnsigned(bufferSize, CatalogReader.MAX_INDEX_AUX_BYTES) > 0) {
      throw new FormatException(
          reader.sourceLocation(bufferOffset)
              + ": index storage buffer of "
              + Long.toUnsignedString(bufferSize)
              + " bytes exceeds the configured maximum of "
              + CatalogReader.MAX_INDEX_AUX_BYTES);
    }
    byte[] buffer = reader.readBytes((int) bufferSize);
    return new StorageMetadata.IndexStorageInfo(
        name,
        indexType,
        tableId,
        columnIds,
        keyDataTypes,
        primary,
        builtin,
        buffer,
        reader.sourceLocation(recordOffset));
  }

  private static StorageMetadata.NodeGroupMetadata readNodeGroup(
      PageRangeReader reader, DatabaseHeader header) {
    long recordOffset = reader.position();
    long groupIndex = reader.readU64();
    boolean enableCompression = reader.readBool();
    int format = reader.readU8();
    if (format != FORMAT_REGULAR && format != FORMAT_CSR) {
      throw new FormatException(
          reader.sourceLocation(recordOffset) + ": unknown node group format " + format);
    }
    boolean hasCheckpointedData = reader.readBool();
    StorageMetadata.ChunkedGroupMetadata checkpointed = null;
    if (hasCheckpointedData) {
      StorageMetadata.ChunkedGroupMetadata body;
      if (format == FORMAT_CSR) {
        // The CSR header offset/length columns serialize as full ColumnChunk frames.
        StorageMetadata.ColumnChunk csrOffset = readColumnChunk(reader, header);
        StorageMetadata.ColumnChunk csrLength = readColumnChunk(reader, header);
        body =
            new StorageMetadata.ChunkedGroupMetadata(
                List.of(csrOffset), List.of(csrLength), readChunkedGroupBody(reader, header));
      } else {
        body =
            new StorageMetadata.ChunkedGroupMetadata(
                List.of(), List.of(), readChunkedGroupBody(reader, header));
      }
      checkpointed = body;
    }
    return new StorageMetadata.NodeGroupMetadata(
        groupIndex, enableCompression, format, checkpointed, reader.sourceLocation(recordOffset));
  }

  private static StorageMetadata.ChunkedGroupBody readChunkedGroupBody(
      PageRangeReader reader, DatabaseHeader header) {
    long chunkVectorOffset = reader.position();
    long chunkCount = reader.readVectorCount(MAX_SEGMENTS, 1);
    List<StorageMetadata.ColumnChunk> chunks = new ArrayList<>();
    for (long i = 0; i < chunkCount; i++) {
      chunks.add(readColumnChunk(reader, header));
    }
    if (chunks.isEmpty()) {
      throw new FormatException(
          reader.sourceLocation(chunkVectorOffset) + ": checkpointed group declares no columns");
    }
    long startRowIdx = reader.readU64();
    boolean hasVersionInfo = reader.readBool();
    StorageMetadata.VersionInfoMetadata versions = hasVersionInfo ? readVersionInfo(reader) : null;
    return new StorageMetadata.ChunkedGroupBody(chunks, startRowIdx, versions);
  }

  private static StorageMetadata.ColumnChunk readColumnChunk(
      PageRangeReader reader, DatabaseHeader header) {
    long recordOffset = reader.position();
    boolean enableCompression = reader.readBool();
    long segmentCount = reader.readVectorCount(MAX_SEGMENTS, 1);
    List<StorageMetadata.ColumnChunkData> segments = new ArrayList<>();
    for (long i = 0; i < segmentCount; i++) {
      segments.add(readColumnChunkData(reader, header));
    }
    return new StorageMetadata.ColumnChunk(
        enableCompression, segments, reader.sourceLocation(recordOffset));
  }

  private static StorageMetadata.ColumnChunkData readColumnChunkData(
      PageRangeReader reader, DatabaseHeader header) {
    long recordOffset = reader.position();
    var type = CatalogReader.readLogicalType(reader, "column chunk");
    StorageMetadata.ColumnChunkMetadata metadata = readChunkMetadata(reader, header);
    boolean enableCompression = reader.readBool();
    boolean hasNull = reader.readBool();
    // Native NullChunkData::serialize writes only the metadata frame: the null column's type is
    // implied BOOL and carries no enable-compression or has-null fields of its own.
    StorageMetadata.ColumnChunkMetadata nullData =
        hasNull ? readChunkMetadata(reader, header) : null;
    StorageMetadata.StringChunkData stringData = null;
    StorageMetadata.ListChunkData listData = null;
    List<StorageMetadata.ColumnChunkData> structChildren = List.of();
    // readLogicalType has rejected unknown physical codes with a located FormatException.
    switch (LogicalTypeUtils.physicalByCode(type.physicalCode())) {
      case STRING, JSON -> {
        StorageMetadata.ColumnChunkData index = readColumnChunkData(reader, header);
        StorageMetadata.ColumnChunkData dictionaryOffset = readColumnChunkData(reader, header);
        StorageMetadata.ColumnChunkData dictionaryData = readColumnChunkData(reader, header);
        stringData = new StorageMetadata.StringChunkData(index, dictionaryOffset, dictionaryData);
      }
      case LIST, ARRAY -> {
        StorageMetadata.ColumnChunkData size = readColumnChunkData(reader, header);
        StorageMetadata.ColumnChunkData data = readColumnChunkData(reader, header);
        StorageMetadata.ColumnChunkData offset = readColumnChunkData(reader, header);
        listData = new StorageMetadata.ListChunkData(size, data, offset);
      }
      case STRUCT -> {
        long childCount = reader.readVectorCount(MAX_SEGMENTS, 1);
        List<StorageMetadata.ColumnChunkData> children = new ArrayList<>();
        for (long i = 0; i < childCount; i++) {
          children.add(readColumnChunkData(reader, header));
        }
        structChildren = children;
      }
      case ANY,
          BOOL,
          INT64,
          INT32,
          INT16,
          INT8,
          UINT64,
          UINT32,
          UINT16,
          UINT8,
          INT128,
          DOUBLE,
          FLOAT,
          INTERVAL,
          INTERNAL_ID,
          ALP_EXCEPTION_FLOAT,
          ALP_EXCEPTION_DOUBLE,
          UINT128,
          POINTER -> {
        // Fixed-width and opaque payloads carry no child frames.
      }
    }
    return new StorageMetadata.ColumnChunkData(
        type,
        metadata,
        enableCompression,
        nullData,
        stringData,
        listData,
        structChildren,
        reader.sourceLocation(recordOffset));
  }

  private static StorageMetadata.ColumnChunkMetadata readChunkMetadata(
      PageRangeReader reader, DatabaseHeader header) {
    long recordOffset = reader.position();
    int startPageIdx = reader.readI32();
    int numPages = reader.readI32();
    long numValues = reader.readU64();
    PageRange pageRange = new PageRange(startPageIdx, numPages);
    if (!pageRange.isAbsent()) {
      long endPageExclusive = pageRange.endPageExclusive();
      if (endPageExclusive > header.dataFileNumPages()) {
        throw new FormatException(
            reader.sourceLocation(recordOffset)
                + ": chunk page range "
                + pageRange
                + " leaves the header's "
                + (header.dataFileNumPages() & 0xFFFFFFFFL)
                + " data-file pages");
      }
    }
    StorageMetadata.CompressionMetadata compression = readCompressionMetadata(reader);
    return new StorageMetadata.ColumnChunkMetadata(
        pageRange, numValues, compression, reader.sourceLocation(recordOffset));
  }

  private static StorageMetadata.CompressionMetadata readCompressionMetadata(
      PageRangeReader reader) {
    long recordOffset = reader.position();
    Int128 min = readStorageValue(reader);
    Int128 max = readStorageValue(reader);
    int compressionCode = reader.readU8();
    CompressionType compressionType = Codecs.compressionType(compressionCode);
    if (compressionType == null) {
      throw new FormatException(
          reader.sourceLocation(recordOffset) + ": unknown compression type " + compressionCode);
    }
    StorageMetadata.AlpMetadata alp = null;
    if (compressionType == CompressionType.ALP) {
      alp =
          new StorageMetadata.AlpMetadata(
              reader.readU8(), reader.readU8(), (int) reader.readU32(), (int) reader.readU32());
    }
    int childCount = compressionType == CompressionType.ALP ? 1 : 0;
    List<StorageMetadata.CompressionMetadata> children = new ArrayList<>(childCount);
    for (int i = 0; i < childCount; i++) {
      children.add(readCompressionMetadata(reader));
    }
    return new StorageMetadata.CompressionMetadata(
        min, max, compressionCode, alp, children, reader.sourceLocation(recordOffset));
  }

  private static Int128 readStorageValue(PageRangeReader reader) {
    return Int128.fromNativeBytes(java.nio.ByteBuffer.wrap(reader.readBytes(STORAGE_VALUE_BYTES)));
  }

  private static StorageMetadata.VersionInfoMetadata readVersionInfo(PageRangeReader reader) {
    long recordOffset = reader.position();
    long vectorCount = reader.readVectorCount(MAX_VECTORS, 1);
    List<StorageMetadata.VectorVersionMetadata> vectors = new ArrayList<>();
    for (long i = 0; i < vectorCount; i++) {
      long vectorOffset = reader.position();
      boolean hasVector = reader.readBool();
      if (!hasVector) {
        vectors.add(null);
        continue;
      }
      int insertionStatus = reader.readU8();
      int deletionStatus = reader.readU8();
      if (insertionStatus > 2) {
        throw new FormatException(
            reader.sourceLocation(vectorOffset) + ": unknown insertion status " + insertionStatus);
      }
      if (deletionStatus > 1) {
        throw new FormatException(
            reader.sourceLocation(vectorOffset) + ": unknown deletion status " + deletionStatus);
      }
      Long sameDeletionVersion = null;
      long[] deletedVersions = null;
      if (deletionStatus == 1) {
        sameDeletionVersion = reader.readU64();
        if (sameDeletionVersion == NativeFormat.INVALID_ID) {
          // The full per-slot deletion version array follows: one transaction word per vector
          // slot, where INVALID_TRANSACTION marks a row that is not deleted.
          deletedVersions = new long[StorageMetadata.VectorVersionMetadata.DELETED_VERSIONS_SLOTS];
          for (int slot = 0; slot < deletedVersions.length; slot++) {
            deletedVersions[slot] = reader.readU64();
          }
        }
      }
      vectors.add(
          new StorageMetadata.VectorVersionMetadata(
              insertionStatus,
              deletionStatus,
              sameDeletionVersion,
              deletedVersions,
              reader.sourceLocation(vectorOffset)));
    }
    return new StorageMetadata.VersionInfoMetadata(vectors, reader.sourceLocation(recordOffset));
  }

  /**
   * Reads native {@code TableStats}: per column {@code bool hasHll [u8[64]]} then the version-48
   * range block {@code bool hasMinMax [f64 min, f64 max]} ({@code column_stats.h} at the tag).
   */
  private static StorageMetadata.TableStatsMetadata readTableStats(
      PageRangeReader reader, String owner, IntFunction<String> columnName) {
    long recordOffset = reader.position();
    long cardinality = reader.readU64();
    long columnCount = reader.readVectorCount(CatalogReader.MAX_PROPERTIES, 2);
    List<byte[]> hyperLogLogs = new ArrayList<>();
    List<StorageMetadata.ColumnRange> ranges = new ArrayList<>();
    for (int columnId = 0; columnId < columnCount; columnId++) {
      hyperLogLogs.add(reader.readBool() ? reader.readBytes(HLL_BYTES) : null);
      long flagOffset = reader.position();
      int hasRange = reader.readU8();
      if (hasRange == 0) {
        ranges.add(null);
        continue;
      }
      if (hasRange != 1) {
        throw new FormatException(
            reader.sourceLocation(flagOffset)
                + ": "
                + owner
                + " "
                + columnName.apply(columnId)
                + ": statistics range flag "
                + hasRange
                + " is neither 0 nor 1");
      }
      double min = Double.longBitsToDouble(reader.readU64());
      double max = Double.longBitsToDouble(reader.readU64());
      // NaN compares false and stays: native float columns can persist it.
      if (min > max) {
        throw new FormatException(
            reader.sourceLocation(flagOffset)
                + ": "
                + owner
                + " "
                + columnName.apply(columnId)
                + ": statistics minimum "
                + min
                + " exceeds maximum "
                + max);
      }
      ranges.add(new StorageMetadata.ColumnRange(min, max));
    }
    return new StorageMetadata.TableStatsMetadata(
        cardinality, hyperLogLogs, ranges, reader.sourceLocation(recordOffset));
  }

  private static String propertyName(CatalogEntry.PropertyCollection properties, int columnId) {
    for (CatalogEntry.PropertyDefinition definition : properties.definitions()) {
      if (properties.columnIdOf(definition.propertyId()) == columnId) {
        return "column " + definition.name();
      }
    }
    return "column " + columnId;
  }

  private static StorageMetadata.RelGroupStorage readRelGroup(
      PageRangeReader reader, DatabaseHeader header, Catalog catalog) {
    long recordOffset = reader.position();
    long groupId = reader.readU64();
    CatalogEntry entry = requireCatalogTable(reader, catalog, groupId, false, recordOffset);
    if (!(entry.payload() instanceof CatalogEntry.RelGroupPayload relPayload)) {
      throw new FormatException(
          reader.sourceLocation(recordOffset)
              + ": storage rel section names group ID "
              + Long.toUnsignedString(groupId)
              + " which is not a relationship group");
    }
    long innerCount = reader.readVectorCount(CatalogReader.MAX_REL_INFOS, 28);
    List<StorageMetadata.InnerRelStorage> inners = new ArrayList<>();
    for (long i = 0; i < innerCount; i++) {
      long innerOffset = reader.position();
      long srcTableId = reader.readU64();
      long dstTableId = reader.readU64();
      long relTableId = reader.readU64();
      int srcMultiplicity = reader.readU8();
      int dstMultiplicity = reader.readU8();
      if (srcMultiplicity > 1 || dstMultiplicity > 1) {
        throw new FormatException(
            reader.sourceLocation(innerOffset + 16)
                + ": inner relationship table "
                + Long.toUnsignedString(relTableId)
                + " declares unknown multiplicity tags "
                + srcMultiplicity
                + "/"
                + dstMultiplicity);
      }
      long nextRelOffset = reader.readU64();
      if (relPayload.storageFormatCode() != 0) {
        throw new UnsupportedFeatureException(
            StorageContracts.STORAGE_TABLE,
            reader.sourceLocation(innerOffset)
                + ": relationship group "
                + Long.toUnsignedString(groupId)
                + " uses non-native storage format "
                + relPayload.storageFormatCode());
      }
      List<RelDirection> storedDirections;
      try {
        storedDirections = RelDirection.storedDirections(relPayload);
      } catch (FormatException failure) {
        throw new FormatException(reader.sourceLocation(innerOffset) + ": " + failure.getMessage());
      }
      List<StorageMetadata.RelDirectionStorage> directions = new ArrayList<>();
      for (RelDirection direction : storedDirections) {
        directions.add(readRelDirection(reader, header, direction));
      }
      inners.add(
          new StorageMetadata.InnerRelStorage(
              srcTableId,
              dstTableId,
              relTableId,
              srcMultiplicity,
              dstMultiplicity,
              nextRelOffset,
              directions,
              reader.sourceLocation(innerOffset)));
    }
    return new StorageMetadata.RelGroupStorage(
        groupId, inners, reader.sourceLocation(recordOffset));
  }

  private static StorageMetadata.RelDirectionStorage readRelDirection(
      PageRangeReader reader, DatabaseHeader header, RelDirection direction) {
    long recordOffset = reader.position();
    long groupCount = reader.readVectorCount(MAX_GROUPS, 4);
    List<StorageMetadata.NodeGroupMetadata> groups = new ArrayList<>();
    for (long i = 0; i < groupCount; i++) {
      groups.add(readNodeGroup(reader, header));
    }
    String owner = "relationship direction " + direction.lowerName();
    requireAscendingGroupIndexes(reader, groups, recordOffset, owner);
    StorageMetadata.TableStatsMetadata stats =
        readTableStats(reader, owner, columnId -> "column " + columnId);
    return new StorageMetadata.RelDirectionStorage(
        direction, groups, stats, reader.sourceLocation(recordOffset));
  }

  private static void requireAscendingGroupIndexes(
      PageRangeReader reader,
      List<StorageMetadata.NodeGroupMetadata> groups,
      long offset,
      String what) {
    for (int i = 1; i < groups.size(); i++) {
      if (groups.get(i).groupIndex() <= groups.get(i - 1).groupIndex()) {
        throw new FormatException(
            reader.sourceLocation(offset)
                + ": "
                + what
                + " node group indexes are not ascending at group "
                + groups.get(i).groupIndex());
      }
    }
  }

  private static CatalogEntry requireCatalogTable(
      PageRangeReader reader, Catalog catalog, long tableId, boolean requireNode, long offset) {
    CatalogEntry entry = catalog.tableEntriesById().get(tableId);
    if (entry == null) {
      throw new FormatException(
          reader.sourceLocation(offset)
              + ": storage section names table ID "
              + Long.toUnsignedString(tableId)
              + " which the catalog does not declare");
    }
    if (requireNode && !(entry.payload() instanceof CatalogEntry.NodeTablePayload)) {
      throw new FormatException(
          reader.sourceLocation(offset)
              + ": storage node section names table ID "
              + Long.toUnsignedString(tableId)
              + " which is not a node table");
    }
    return entry;
  }

  /**
   * Validates the page-manager free list as bounded, pairwise-disjoint ranges (a page cannot be
   * free twice; native free lists may legitimately reserve ranges beyond the current file end, so
   * no file-geometry bound applies). The ranges themselves stay opaque.
   */
  private static void requireValidFreeRanges(
      PageRangeReader reader, List<PageRange> freeRanges, long offset) {
    List<PageRange> sorted = new ArrayList<>(freeRanges);
    sorted.sort(Comparator.comparingLong(range -> range.startPageIdx() & 0xFFFFFFFFL));
    Long previousEnd = null;
    for (PageRange range : sorted) {
      if (range.isAbsent() || range.numPages() < 0) {
        throw new FormatException(
            reader.sourceLocation(offset)
                + ": page-manager free range "
                + range
                + " is not a bounded page range");
      }
      long start = range.startPageIdx() & 0xFFFFFFFFL;
      long end = start + (long) range.numPages();
      if (previousEnd != null && start < previousEnd) {
        throw new FormatException(
            reader.sourceLocation(offset)
                + ": page-manager free range "
                + range
                + " overlaps the preceding free range ending at page "
                + previousEnd);
      }
      previousEnd = end;
    }
  }

  private static void validateCrossReferences(
      PageRangeReader reader, StorageMetadata metadata, Catalog catalog) {
    Set<Long> nodeTableIds = new HashSet<>();
    for (StorageMetadata.NodeTableStorage nodeTable : metadata.nodeTables()) {
      nodeTableIds.add(nodeTable.tableId());
    }
    // Native StorageManager::serialize sorts both sections by table ID (unsigned), parents erased,
    // partition children included; every stored record must appear exactly once, in order.
    Long previousTableId = null;
    for (StorageMetadata.NodeTableStorage nodeTable : metadata.nodeTables()) {
      if (previousTableId != null
          && Long.compareUnsigned(nodeTable.tableId(), previousTableId) <= 0) {
        throw new FormatException(
            nodeTable.sourceLocation()
                + ": table ID "
                + Long.toUnsignedString(nodeTable.tableId())
                + " repeats or descends in the ID-sorted node storage section");
      }
      previousTableId = nodeTable.tableId();
    }
    Long previousGroupId = null;
    for (StorageMetadata.RelGroupStorage relGroup : metadata.relGroups()) {
      if (previousGroupId != null
          && Long.compareUnsigned(relGroup.groupId(), previousGroupId) <= 0) {
        throw new FormatException(
            relGroup.sourceLocation()
                + ": group ID "
                + Long.toUnsignedString(relGroup.groupId())
                + " repeats or descends in the ID-sorted rel storage section");
      }
      previousGroupId = relGroup.groupId();
      CatalogEntry entry = catalog.tableEntriesById().get(relGroup.groupId());
      if (!(entry != null && entry.payload() instanceof CatalogEntry.RelGroupPayload payload)) {
        throw new FormatException(
            relGroup.sourceLocation()
                + ": storage rel section names group ID "
                + Long.toUnsignedString(relGroup.groupId())
                + " which the catalog does not declare as a rel group");
      }
      for (StorageMetadata.InnerRelStorage inner : relGroup.inners()) {
        if (!nodeTableIds.contains(inner.srcTableId())) {
          throw new FormatException(
              inner.sourceLocation()
                  + ": relationship group "
                  + Long.toUnsignedString(relGroup.groupId())
                  + " references source node table "
                  + Long.toUnsignedString(inner.srcTableId())
                  + " outside the metadata node section");
        }
        if (!nodeTableIds.contains(inner.dstTableId())) {
          throw new FormatException(
              inner.sourceLocation()
                  + ": relationship group "
                  + Long.toUnsignedString(relGroup.groupId())
                  + " references destination node table "
                  + Long.toUnsignedString(inner.dstTableId())
                  + " outside the metadata node section");
        }
        CatalogEntry.RelGroupPayload relPayload = payload;
        boolean matched = false;
        for (CatalogEntry.RelTableInfo info : relPayload.relTableInfos()) {
          if (info.relTableOid() == inner.relTableId()) {
            if (info.srcTableId() != inner.srcTableId()
                || info.dstTableId() != inner.dstTableId()) {
              throw new FormatException(
                  inner.sourceLocation()
                      + ": stored inner relationship table "
                      + Long.toUnsignedString(inner.relTableId())
                      + " pairs node tables "
                      + Long.toUnsignedString(inner.srcTableId())
                      + "->"
                      + Long.toUnsignedString(inner.dstTableId())
                      + " but catalog group "
                      + Long.toUnsignedString(relGroup.groupId())
                      + " declares "
                      + Long.toUnsignedString(info.srcTableId())
                      + "->"
                      + Long.toUnsignedString(info.dstTableId()));
            }
            matched = true;
            break;
          }
        }
        if (!matched) {
          throw new FormatException(
              inner.sourceLocation()
                  + ": stored inner relationship table "
                  + Long.toUnsignedString(inner.relTableId())
                  + " is not declared by catalog group "
                  + Long.toUnsignedString(relGroup.groupId()));
        }
      }
    }
  }
}
