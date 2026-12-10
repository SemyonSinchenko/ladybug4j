package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntryId;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntryKind;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntryTags;
import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.catalog.ParsedExpression;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.SerializedLogicalType;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CompressionType;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalTypeUtils;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.EnumMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Authors synthetic CSR relationship databases for tests: real header/data pages in a
 * page-structured temp file, hand-built storage-metadata records, and a catalog relationship-group
 * entry, so CSR geometry, gaps, empty groups, codecs, version records, and corruption cases are
 * testable without oracle fixtures.
 *
 * <p>The builder writes the same production record shapes the metadata reader produces, then tests
 * open it through {@link RelGroup#open}. Header offset/length columns are {@code UINT64}, data
 * columns are the native internal-ID form (column 0 = neighbor, column 1 = relationship {@code
 * _ID}); every bound-node list is addressed by node offset exactly like the native packed scan.
 */
final class SyntheticCsrTable {

  /** The native {@code UINT64} header value type. */
  static final LogicalTypeFrame UINT64_TYPE =
      LogicalTypeFrame.scalar(
          new SerializedLogicalType(
              LogicalTypeId.UINT64.nativeCode(),
              PhysicalTypeId.UINT64.nativeCode(),
              SerializedLogicalType.CATEGORY_INTERNAL));

  /** The native {@code INTERNAL_ID} value type: one eight-byte offset, table ID not on disk. */
  static final LogicalTypeFrame INTERNAL_ID_TYPE =
      LogicalTypeFrame.scalar(
          new SerializedLogicalType(
              42,
              PhysicalTypeId.INTERNAL_ID.nativeCode(),
              SerializedLogicalType.CATEGORY_INTERNAL));

  /** The native {@code UINT8} type of a string dictionary data byte. */
  static final LogicalTypeFrame UINT8_TYPE =
      LogicalTypeFrame.scalar(
          new SerializedLogicalType(
              LogicalTypeId.UINT8.nativeCode(),
              PhysicalTypeId.UINT8.nativeCode(),
              SerializedLogicalType.CATEGORY_INTERNAL));

  /** The INT64 type of the relationship {@code _ID} catalog property frame. */
  private static final LogicalTypeFrame ID_TYPE = SyntheticScanTable.INT64_TYPE;

  /**
   * A catalog-only type with no decodable value body (BLOB, UUID and JSON decode since change 158).
   */
  static final LogicalTypeFrame UNSUPPORTED_TYPE =
      LogicalTypeFrame.scalar(
          new SerializedLogicalType(
              LogicalTypeId.POINTER.nativeCode(),
              PhysicalTypeId.INT128.nativeCode(),
              SerializedLogicalType.CATEGORY_INTERNAL));

  private SyntheticCsrTable() {}

  /** Starts one inner relationship table. */
  static Builder relationship(String name, long relTableId, long srcTableId, long dstTableId) {
    return new Builder(name, relTableId, srcTableId, dstTableId);
  }

  /** A writer codec for header or data columns. */
  enum CodecKind {
    UNCOMPRESSED(CompressionType.UNCOMPRESSED.nativeCode()),
    INTEGER_BITPACKING(CompressionType.INTEGER_BITPACKING.nativeCode()),
    BOOLEAN_BITPACKING(CompressionType.BOOLEAN_BITPACKING.nativeCode()),
    CONSTANT(CompressionType.CONSTANT.nativeCode()),
    /** Native ALP float compression: not a decodable header codec. */
    ALP(4);

    private final int code;

    CodecKind(int code) {
      this.code = code;
    }
  }

  /** Mutable builder; all defaults are valid, and corruption knobs are explicit. */
  static final class Builder {
    private final String name;
    private final long relTableId;
    private final long srcTableId;
    private final long dstTableId;
    private final Map<RelDirection, long[][]> lists = new EnumMap<>(RelDirection.class);
    private final Map<RelDirection, Integer> gaps = new EnumMap<>(RelDirection.class);
    private final Map<RelDirection, Map<Integer, Long>> offsetOverrides =
        new EnumMap<>(RelDirection.class);
    private final Map<RelDirection, Map<Integer, Long>> lengthOverrides =
        new EnumMap<>(RelDirection.class);
    private final Map<RelDirection, List<Long>> hiddenRows = new EnumMap<>(RelDirection.class);
    private int srcRows;
    private int dstRows;
    private long nextRelOffset = -1;
    private boolean nextRelOffsetSet;
    private long statsCardinality = -1;
    private boolean splitNeighborSegmentType;
    private boolean unsupportedPropertyCodec;
    private CodecKind headerCodec = CodecKind.UNCOMPRESSED;
    private LogicalTypeFrame headerType = UINT64_TYPE;
    private CodecKind dataCodec = CodecKind.UNCOMPRESSED;
    private int offsetValueCountDelta;
    private int lengthValueCountDelta;
    private boolean headerNullChunk;
    private boolean headerPageRangePastFile;
    private boolean dataPageRangePastFile;
    private boolean dataPageRangeAbsent;
    private boolean extraDataColumn;
    private boolean omitIdColumn;
    private long dataRowCountOverride = -1;
    private boolean emptyGroups;
    private boolean partitionedEndpoint;
    private boolean partitionChildEndpoint;
    private boolean unknownEndpoint;
    private boolean scanFunction;
    private int storageFormatCode;
    private int storageDirectionOverride = -1;
    private String relationshipPropertyName;
    private LogicalTypeFrame relationshipPropertyType;
    private final Set<Integer> propertyNullRows = new LinkedHashSet<>();

    private Builder(String name, long relTableId, long srcTableId, long dstTableId) {
      this.name = name;
      this.relTableId = relTableId;
      this.srcTableId = srcTableId;
      this.dstTableId = dstTableId;
    }

    /** Sets the per-node adjacency lists of one direction; the array length is the bound rows. */
    Builder direction(RelDirection direction, long[]... perNode) {
      lists.put(direction, perNode);
      if (direction == RelDirection.FWD) {
        srcRows = perNode.length;
      } else {
        dstRows = perNode.length;
      }
      return this;
    }

    /** Sets the bound row counts of both node tables (needed for an empty relationship table). */
    Builder rows(int src, int dst) {
      srcRows = src;
      dstRows = dst;
      return this;
    }

    /** Adds {@code count} packed-density gap rows at the end of every group's header. */
    Builder gaps(RelDirection direction, int count) {
      gaps.put(direction, count);
      return this;
    }

    /** Overrides one stored header offset in one group (group-relative node index). */
    Builder offset(RelDirection direction, int node, long value) {
      offsetOverrides.computeIfAbsent(direction, ignored -> new LinkedHashMap<>()).put(node, value);
      return this;
    }

    /** Overrides one stored header length in one group (group-relative node index). */
    Builder length(RelDirection direction, int node, long value) {
      lengthOverrides.computeIfAbsent(direction, ignored -> new LinkedHashMap<>()).put(node, value);
      return this;
    }

    /** Hides data rows through checkpointed version records. */
    Builder hideRows(RelDirection direction, long... rows) {
      List<Long> out = hiddenRows.computeIfAbsent(direction, ignored -> new ArrayList<>());
      for (long row : rows) {
        out.add(row);
      }
      return this;
    }

    /** Makes both header chunks use {@code codec}. */
    Builder headerCodec(CodecKind codec) {
      headerCodec = codec;
      return this;
    }

    /** Declares both header chunks with a non-{@code UINT64} type (corruption negative). */
    Builder headerType(LogicalTypeFrame type) {
      headerType = type;
      return this;
    }

    /** Makes the neighbor/{@code _ID} data chunks use {@code codec}. */
    Builder dataCodec(CodecKind codec) {
      dataCodec = codec;
      return this;
    }

    /** Adds delta to the declared offset header value count (mismatch negative). */
    Builder offsetValueCountDelta(int delta) {
      offsetValueCountDelta = delta;
      return this;
    }

    /** Adds delta to the declared length header value count (mismatch negative). */
    Builder lengthValueCountDelta(int delta) {
      lengthValueCountDelta = delta;
      return this;
    }

    /** Adds a null side-chunk to the header (invalid for CSR headers). */
    Builder headerNullChunk() {
      headerNullChunk = true;
      return this;
    }

    /** Moves the header page range one page past the file end. */
    Builder headerPageRangePastFile() {
      headerPageRangePastFile = true;
      return this;
    }

    /** Moves the neighbor data page range one page past the file end. */
    Builder dataPageRangePastFile() {
      dataPageRangePastFile = true;
      return this;
    }

    /** Declares the neighbor data segment as non-constant with an absent page range. */
    Builder dataPageRangeAbsent() {
      dataPageRangeAbsent = true;
      return this;
    }

    /** Adds a data column the catalog does not declare (column-count negative). */
    Builder extraDataColumn() {
      extraDataColumn = true;
      return this;
    }

    /** Drops the {@code _ID} data column (column-count negative). */
    Builder omitIdColumn() {
      omitIdColumn = true;
      return this;
    }

    /** Overrides the neighbor column's declared value count (row-count negative). */
    Builder dataRowCount(long count) {
      dataRowCountOverride = count;
      return this;
    }

    /** Writes groups with no checkpointed body (all adjacency space empty). */
    Builder emptyGroups() {
      emptyGroups = true;
      return this;
    }

    /** Declares both node endpoints as partitioned catalog tables (unsupported placeholder). */
    Builder partitionedEndpoint() {
      partitionedEndpoint = true;
      return this;
    }

    /** Declares both node endpoints as partition children (unsupported placeholder). */
    Builder partitionChildEndpoint() {
      partitionChildEndpoint = true;
      return this;
    }

    /** Removes the destination endpoint from the catalog/metadata snapshot. */
    Builder unknownEndpoint() {
      unknownEndpoint = true;
      return this;
    }

    /** Declares the group as a scan-function/foreign storage group. */
    Builder scanFunction() {
      scanFunction = true;
      return this;
    }

    /** Sets a non-native catalog storage-format code. */
    Builder storageFormat(int code) {
      storageFormatCode = code;
      return this;
    }

    /** Sets the native {@code nextRelOffset} stored in the inner table record. */
    Builder nextRelOffset(long value) {
      nextRelOffset = value;
      nextRelOffsetSet = true;
      return this;
    }

    /** Overrides the declared relationship cardinality in the direction statistics. */
    Builder statsCardinality(long value) {
      statsCardinality = value;
      return this;
    }

    /** Appends an empty neighbor segment with a conflicting INT64 type (corruption negative). */
    Builder splitNeighborSegmentType() {
      splitNeighborSegmentType = true;
      return this;
    }

    /** Overrides the catalog storage-direction code without changing the serialized directions. */
    Builder storageDirectionCode(int code) {
      storageDirectionOverride = code;
      return this;
    }

    /** Marks the property value body with unsupported compression code 4 (corruption negative). */
    Builder unsupportedPropertyCodec() {
      unsupportedPropertyCodec = true;
      return this;
    }

    /** Adds one catalog INT64 relationship property at column 2, valued by data-row index. */
    Builder int64Property(String propertyName) {
      return property(propertyName, ID_TYPE);
    }

    /** Adds one catalog relationship property at column 2, valued by data-row index. */
    Builder property(String propertyName, LogicalTypeFrame type) {
      relationshipPropertyName = propertyName;
      relationshipPropertyType = type;
      return this;
    }

    /** Marks one relationship property data row (global, across groups) null. */
    Builder propertyNull(int row) {
      propertyNullRows.add(row);
      return this;
    }

    Built build(Path tempDir) {
      if (lists.isEmpty()) {
        throw new IllegalStateException("a synthetic CSR table needs at least one direction");
      }
      if (srcRows == 0) {
        srcRows = (int) boundRows(RelDirection.FWD);
      }
      if (dstRows == 0) {
        dstRows = (int) boundRows(RelDirection.BWD);
      }
      if (srcRows == 0) {
        srcRows = (int) inferNeighborRows(lists.get(RelDirection.BWD));
      }
      if (dstRows == 0) {
        dstRows = (int) inferNeighborRows(lists.get(RelDirection.FWD));
      }
      if (srcRows == 0 || dstRows == 0) {
        throw new IllegalStateException("a synthetic CSR table needs nonzero endpoint row counts");
      }
      PageImage image = new PageImage();
      List<StorageMetadata.RelDirectionStorage> directions = new ArrayList<>();
      long relationshipRows = 0;
      for (RelDirection direction : List.of(RelDirection.FWD, RelDirection.BWD)) {
        long[][] perNode = lists.get(direction);
        if (perNode == null) {
          continue;
        }
        int bound = direction == RelDirection.FWD ? srcRows : dstRows;
        if (perNode.length != bound) {
          throw new IllegalStateException(
              direction
                  + " lists cover "
                  + perNode.length
                  + " nodes but the bound table has "
                  + bound);
        }
        DirectionBuild built =
            buildDirection(image, direction, perNode, bound, gaps.getOrDefault(direction, 0));
        long declaredCardinality = statsCardinality >= 0 ? statsCardinality : built.children;
        directions.add(
            new StorageMetadata.RelDirectionStorage(
                direction,
                built.groups,
                StorageMetadata.TableStatsMetadata.withoutRanges(
                    declaredCardinality, List.of(), "synthetic stats of " + direction.lowerName()),
                "synthetic direction " + direction.lowerName()));
        relationshipRows += built.children;
      }
      long nextRel = nextRelOffsetSet ? nextRelOffset : relationshipRows + 1;
      StorageMetadata.InnerRelStorage inner =
          new StorageMetadata.InnerRelStorage(
              srcTableId,
              dstTableId,
              relTableId,
              0,
              0,
              nextRel,
              directions,
              "synthetic inner relationship table");
      StorageMetadata.RelGroupStorage storage =
          new StorageMetadata.RelGroupStorage(
              relTableId, List.of(inner), "synthetic relationship-group storage");

      CatalogEntry.RelGroupPayload payload =
          new CatalogEntry.RelGroupPayload(
              "",
              propertyCollection(),
              0,
              0,
              storageDirectionOverride >= 0
                  ? storageDirectionOverride
                  : storageDirectionCode(directions),
              "",
              scanFunction,
              List.of(new CatalogEntry.RelTableInfo(srcTableId, dstTableId, relTableId, 0, 0)),
              storageFormatCode,
              false,
              0);
      CatalogEntry entry =
          new CatalogEntry(
              CatalogEntryTags.REL_GROUP,
              CatalogEntryKind.TABLE,
              name,
              CatalogEntryId.ofUnsigned(relTableId),
              false,
              0,
              payload);
      Path path = tempDir.resolve(name + ".csr.bin");
      try {
        Files.write(path, image.image());
      } catch (IOException e) {
        throw new UncheckedIOException(e);
      }
      PageFile file = PageFile.open(path);
      Map<Long, Long> nodeRows = new LinkedHashMap<>();
      Map<Long, CatalogEntry> nodeEntries = new LinkedHashMap<>();
      nodeRows.put(srcTableId, (long) srcRows);
      nodeEntries.put(srcTableId, nodeEntry(srcTableId));
      nodeRows.put(dstTableId, (long) dstRows);
      nodeEntries.put(dstTableId, nodeEntry(dstTableId));
      if (unknownEndpoint) {
        nodeRows.remove(dstTableId);
        nodeEntries.remove(dstTableId);
      }
      return new Built(
          path, file, TestPageCaches.open(file), entry, storage, nodeRows, nodeEntries);
    }

    private long boundRows(RelDirection direction) {
      long[][] perNode = lists.get(direction);
      return perNode == null ? 0 : perNode.length;
    }

    private static long inferNeighborRows(long[][] perNode) {
      long rows = 1;
      if (perNode != null) {
        for (long[] list : perNode) {
          if (list != null) {
            for (long neighbor : list) {
              rows = Math.max(rows, neighbor + 1);
            }
          }
        }
      }
      return rows;
    }

    private CatalogEntry nodeEntry(long tableId) {
      CatalogEntry.Partitioning partitioning =
          partitionedEndpoint
              ? new CatalogEntry.Partitioning(0, "id", 0, 1, List.of(), List.of())
              : null;
      CatalogEntry.PartitionChild partitionChild =
          partitionChildEndpoint
              ? new CatalogEntry.PartitionChild(1, 0, CatalogEntry.EncodedKey.EMPTY)
              : null;
      CatalogEntry.NodeTablePayload payload =
          new CatalogEntry.NodeTablePayload(
              "",
              new CatalogEntry.PropertyCollection(0, 0, List.of(), Map.of()),
              "id",
              List.of(),
              false,
              0,
              "",
              0,
              partitioning,
              partitionChild);
      return new CatalogEntry(
          CatalogEntryTags.NODE_TABLE,
          CatalogEntryKind.TABLE,
          "node" + tableId,
          CatalogEntryId.ofUnsigned(tableId),
          false,
          0,
          payload);
    }

    private static int storageDirectionCode(List<StorageMetadata.RelDirectionStorage> directions) {
      if (directions.size() == 2) {
        return 2;
      }
      return directions.get(0).direction() == RelDirection.FWD ? 0 : 1;
    }

    private DirectionBuild buildDirection(
        PageImage image, RelDirection direction, long[][] perNode, int bound, int gapRows) {
      List<StorageMetadata.NodeGroupMetadata> groups = new ArrayList<>();
      long children = 0;
      long globalRow = 0;
      int groupCount = (bound + NativeFormat.NODE_GROUP_SIZE - 1) / NativeFormat.NODE_GROUP_SIZE;
      for (int group = 0; group < groupCount; group++) {
        int groupBase = group * NativeFormat.NODE_GROUP_SIZE;
        int headerCount = Math.min(NativeFormat.NODE_GROUP_SIZE, bound - groupBase);
        if (emptyGroups) {
          groups.add(
              new StorageMetadata.NodeGroupMetadata(
                  group,
                  true,
                  StorageMetadataReader.FORMAT_CSR,
                  null,
                  "synthetic empty group " + group));
          continue;
        }
        long[] offsets = new long[headerCount];
        long[] lengths = new long[headerCount];
        long[] neighbors = new long[0];
        long[] ids = new long[0];
        long cursor = 0;
        long[] rowNeighbors =
            new long[(int) estimateRows(perNode, groupBase, headerCount) + gapRows];
        long[] rowIds = new long[rowNeighbors.length];
        for (int node = 0; node < headerCount; node++) {
          long[] list = list(perNode, groupBase + node);
          lengths[node] = list.length;
          for (long neighbor : list) {
            rowNeighbors[(int) cursor] = neighbor;
            rowIds[(int) cursor] = globalRow + cursor;
            cursor++;
          }
          // Packed-CSR region ends carry padding rows; a scan never reads them because it uses
          // [start, start + length).
          if (node == headerCount - 1 && gapRows > 0) {
            cursor += gapRows;
          }
          offsets[node] = cursor;
        }
        lengths = applyOverrides(lengths, lengthOverrides.get(direction));
        offsets = applyOverrides(offsets, offsetOverrides.get(direction));
        children += countChildren(lengths);
        neighbors = java.util.Arrays.copyOf(rowNeighbors, (int) cursor);
        ids = java.util.Arrays.copyOf(rowIds, (int) cursor);

        StorageMetadata.ColumnChunk offsetChunk =
            headerChunk(
                image,
                offsets,
                headerType,
                headerCodec,
                offsetValueCountDelta,
                headerNullChunk,
                headerPageRangePastFile);
        StorageMetadata.ColumnChunk lengthChunk =
            headerChunk(
                image, lengths, headerType, headerCodec, lengthValueCountDelta, false, false);
        List<StorageMetadata.ColumnChunk> dataChunks = new ArrayList<>();
        StorageMetadata.ColumnChunk neighborChunk =
            dataChunk(
                image, neighbors, INTERNAL_ID_TYPE, dataPageRangePastFile, dataRowCountOverride);
        if (splitNeighborSegmentType) {
          StorageMetadata.ColumnChunk wrongType =
              dataChunk(image, new long[0], SyntheticScanTable.INT64_TYPE, false, -1);
          neighborChunk =
              new StorageMetadata.ColumnChunk(
                  true,
                  List.of(neighborChunk.segments().get(0), wrongType.segments().get(0)),
                  "synthetic split neighbor column");
        }
        dataChunks.add(neighborChunk);
        if (!omitIdColumn) {
          dataChunks.add(dataChunk(image, ids, INTERNAL_ID_TYPE, false, -1));
        }
        if (relationshipPropertyName != null) {
          boolean[] propertyNulls = new boolean[(int) cursor];
          for (int i = 0; i < propertyNulls.length; i++) {
            int global = (int) globalRow + i;
            if (propertyNullRows.contains(global)) {
              propertyNulls[i] = true;
            }
          }
          if (relationshipPropertyType.physicalCode() == PhysicalTypeId.STRING.nativeCode()) {
            dataChunks.add(stringPropertyChunk(image, (int) cursor, propertyNulls));
          } else {
            long[] propertyValues = new long[(int) cursor];
            for (int i = 0; i < propertyValues.length; i++) {
              propertyValues[i] = i;
            }
            StorageMetadata.ColumnChunk propertyChunk =
                dataChunk(
                    image, propertyValues, relationshipPropertyType, false, -1, propertyNulls);
            if (unsupportedPropertyCodec) {
              propertyChunk = withUnsupportedCodec(propertyChunk);
            }
            dataChunks.add(propertyChunk);
          }
        }
        if (extraDataColumn) {
          dataChunks.add(dataChunk(image, ids, INTERNAL_ID_TYPE, false, -1));
        }
        StorageMetadata.VersionInfoMetadata versions =
            versionInfo(hiddenRows.get(direction), (int) cursor);
        globalRow += cursor;
        StorageMetadata.ChunkedGroupBody body =
            new StorageMetadata.ChunkedGroupBody(dataChunks, 0, versions);
        groups.add(
            new StorageMetadata.NodeGroupMetadata(
                group,
                true,
                StorageMetadataReader.FORMAT_CSR,
                new StorageMetadata.ChunkedGroupMetadata(
                    List.of(offsetChunk), List.of(lengthChunk), body),
                "synthetic CSR group " + group));
      }
      return new DirectionBuild(groups, children);
    }

    private static long estimateRows(long[][] perNode, int groupBase, int headerCount) {
      long total = 0;
      for (int node = 0; node < headerCount; node++) {
        total += list(perNode, groupBase + node).length;
      }
      return total;
    }

    private static long[] list(long[][] perNode, int node) {
      long[] list = perNode[node];
      return list == null ? new long[0] : list;
    }

    private static long[] applyOverrides(long[] values, Map<Integer, Long> overrides) {
      if (overrides == null) {
        return values;
      }
      for (Map.Entry<Integer, Long> entry : overrides.entrySet()) {
        int index = entry.getKey();
        if (index < 0 || index >= values.length) {
          throw new IllegalStateException(
              "header override node " + index + " is outside the group");
        }
        values[index] = entry.getValue();
      }
      return values;
    }

    private static long countChildren(long[] lengths) {
      long total = 0;
      for (long length : lengths) {
        total += length;
      }
      return total;
    }

    private StorageMetadata.ColumnChunk headerChunk(
        PageImage image,
        long[] values,
        LogicalTypeFrame type,
        CodecKind codec,
        int valueCountDelta,
        boolean nullChunk,
        boolean pagePastFile) {
      long declared = values.length + (long) valueCountDelta;
      if (declared < 0) {
        declared = 0;
      }
      StorageMetadata.ColumnChunkMetadata metadata =
          switch (codec) {
            case UNCOMPRESSED -> uncompressed(image, values, type, declared, pagePastFile, false);
            case INTEGER_BITPACKING -> bitpacked(image, values, type, declared, false);
            case CONSTANT -> constant(values, type, declared);
            case BOOLEAN_BITPACKING, ALP ->
                new StorageMetadata.ColumnChunkMetadata(
                    PageRange.absent(),
                    declared,
                    compression(new Int128(0, 0), new Int128(0, 0), codec.code),
                    "synthetic " + codec + " header");
          };
      StorageMetadata.ColumnChunkMetadata nullData =
          nullChunk ? booleanNullChunk(image, new boolean[values.length]) : null;
      return new StorageMetadata.ColumnChunk(
          true,
          List.of(
              new StorageMetadata.ColumnChunkData(
                  type,
                  metadata,
                  true,
                  nullData,
                  null,
                  null,
                  List.of(),
                  "synthetic CSR header " + codec)),
          "synthetic CSR header");
    }

    private StorageMetadata.ColumnChunk dataChunk(
        PageImage image,
        long[] values,
        LogicalTypeFrame type,
        boolean pagePastFile,
        long countOverride) {
      return dataChunk(image, values, type, pagePastFile, countOverride, null);
    }

    private StorageMetadata.ColumnChunk dataChunk(
        PageImage image,
        long[] values,
        LogicalTypeFrame type,
        boolean pagePastFile,
        long countOverride,
        boolean[] nulls) {
      long declared = countOverride >= 0 ? countOverride : values.length;
      StorageMetadata.ColumnChunkMetadata metadata =
          switch (dataCodec) {
            case UNCOMPRESSED ->
                uncompressed(image, values, type, declared, pagePastFile, dataPageRangeAbsent);
            case INTEGER_BITPACKING -> bitpacked(image, values, type, declared, false);
            case CONSTANT -> constant(values, type, declared);
            case BOOLEAN_BITPACKING, ALP ->
                throw new IllegalStateException(dataCodec + " cannot encode an internal-ID column");
          };
      StorageMetadata.ColumnChunkMetadata nullData =
          anyNull(nulls) ? booleanNullChunk(image, nulls) : null;
      return new StorageMetadata.ColumnChunk(
          true,
          List.of(
              new StorageMetadata.ColumnChunkData(
                  type,
                  metadata,
                  true,
                  nullData,
                  null,
                  null,
                  List.of(),
                  "synthetic CSR data column")),
          "synthetic CSR data column");
    }

    private static StorageMetadata.ColumnChunk withUnsupportedCodec(
        StorageMetadata.ColumnChunk chunk) {
      StorageMetadata.ColumnChunkData segment = chunk.segments().get(0);
      StorageMetadata.ColumnChunkMetadata old = segment.metadata();
      StorageMetadata.CompressionMetadata compression =
          new StorageMetadata.CompressionMetadata(
              old.compression().min(),
              old.compression().max(),
              // A code native does not define; ALP (4) is decoded since change 122.
              5,
              null,
              List.of(),
              old.compression().sourceLocation());
      StorageMetadata.ColumnChunkMetadata metadata =
          new StorageMetadata.ColumnChunkMetadata(
              old.pageRange(), old.numValues(), compression, old.sourceLocation());
      StorageMetadata.ColumnChunkData replaced =
          new StorageMetadata.ColumnChunkData(
              segment.dataType(),
              metadata,
              segment.enableCompression(),
              segment.nullData(),
              segment.stringData(),
              segment.listData(),
              segment.structChildren(),
              segment.sourceLocation());
      return new StorageMetadata.ColumnChunk(
          chunk.enableCompression(), List.of(replaced), chunk.sourceLocation());
    }

    private StorageMetadata.ColumnChunk stringPropertyChunk(
        PageImage image, int rows, boolean[] nulls) {
      long[] indexes = new long[rows];
      long[] offsets = new long[rows];
      byte[][] strings = new byte[rows][];
      int totalBytes = 0;
      for (int i = 0; i < rows; i++) {
        strings[i] = ("s" + i).getBytes(java.nio.charset.StandardCharsets.UTF_8);
        offsets[i] = totalBytes;
        totalBytes += strings[i].length;
        indexes[i] = nulls != null && nulls[i] ? rows + 1024L : i;
      }
      byte[] dataBytes = new byte[totalBytes];
      int cursor = 0;
      for (byte[] string : strings) {
        System.arraycopy(string, 0, dataBytes, cursor, string.length);
        cursor += string.length;
      }
      StorageMetadata.ColumnChunk indexChunk = dataChunk(image, indexes, UINT64_TYPE, false, -1);
      StorageMetadata.ColumnChunk offsetChunk = dataChunk(image, offsets, UINT64_TYPE, false, -1);
      StorageMetadata.ColumnChunk dataChunk = rawBytesChunk(image, dataBytes);
      StorageMetadata.ColumnChunkMetadata bodyMetadata =
          new StorageMetadata.ColumnChunkMetadata(
              PageRange.absent(),
              rows,
              compression(
                  new Int128(0, 0), new Int128(0, 0), CompressionType.UNCOMPRESSED.nativeCode()),
              "synthetic string property body");
      StorageMetadata.ColumnChunkMetadata nullData =
          anyNull(nulls) ? booleanNullChunk(image, nulls) : null;
      return new StorageMetadata.ColumnChunk(
          true,
          List.of(
              new StorageMetadata.ColumnChunkData(
                  SyntheticScanTable.STRING_TYPE,
                  bodyMetadata,
                  true,
                  nullData,
                  new StorageMetadata.StringChunkData(
                      indexChunk.segments().get(0),
                      offsetChunk.segments().get(0),
                      dataChunk.segments().get(0)),
                  null,
                  List.of(),
                  "synthetic string property")),
          "synthetic string property");
    }

    private static StorageMetadata.ColumnChunk rawBytesChunk(PageImage image, byte[] bytes) {
      int startPage = image.append(bytes);
      PageRange range =
          bytes.length == 0
              ? PageRange.absent()
              : new PageRange(startPage, image.pageCountOf(bytes));
      StorageMetadata.ColumnChunkMetadata metadata =
          new StorageMetadata.ColumnChunkMetadata(
              range,
              bytes.length,
              compression(
                  new Int128(0, 0), new Int128(0, 0), CompressionType.UNCOMPRESSED.nativeCode()),
              "synthetic string dictionary data");
      return new StorageMetadata.ColumnChunk(
          true,
          List.of(
              new StorageMetadata.ColumnChunkData(
                  UINT8_TYPE,
                  metadata,
                  true,
                  null,
                  null,
                  null,
                  List.of(),
                  "synthetic string dictionary data")),
          "synthetic string dictionary data");
    }

    private static boolean anyNull(boolean[] nulls) {
      if (nulls == null) {
        return false;
      }
      for (boolean isNull : nulls) {
        if (isNull) {
          return true;
        }
      }
      return false;
    }

    private CatalogEntry.PropertyCollection propertyCollection() {
      List<CatalogEntry.PropertyDefinition> definitions = new ArrayList<>();
      Map<Integer, Integer> columns = new LinkedHashMap<>();
      definitions.add(property(0, "_ID", INTERNAL_ID_TYPE));
      columns.put(0, 1);
      if (relationshipPropertyName != null) {
        definitions.add(property(1, relationshipPropertyName, relationshipPropertyType));
        columns.put(1, 2);
      }
      return new CatalogEntry.PropertyCollection(
          relationshipPropertyName == null ? 2 : 3,
          relationshipPropertyName == null ? 1 : 2,
          definitions,
          columns);
    }

    private static CatalogEntry.PropertyDefinition property(
        int propertyId, String name, LogicalTypeFrame type) {
      return new CatalogEntry.PropertyDefinition(
          propertyId,
          name,
          type,
          new ParsedExpression(
              70,
              "",
              "NULL",
              List.of(),
              new ParsedExpression.Payload.Literal(
                  new ParsedExpression.LiteralValue(type, true, 0, null))));
    }

    private static StorageMetadata.VersionInfoMetadata versionInfo(
        List<Long> hiddenRows, int dataRows) {
      if (hiddenRows == null || hiddenRows.isEmpty()) {
        return null;
      }
      int vectors = 0;
      for (long row : hiddenRows) {
        if (row < 0 || row >= dataRows) {
          throw new IllegalStateException(
              "hidden row " + row + " leaves the " + dataRows + " data rows");
        }
        vectors = Math.max(vectors, (int) (row >> 11) + 1);
      }
      List<StorageMetadata.VectorVersionMetadata> metadata = new ArrayList<>();
      for (int i = 0; i < vectors; i++) {
        metadata.add(null);
      }
      for (long row : hiddenRows) {
        int vector = (int) (row >> 11);
        StorageMetadata.VectorVersionMetadata current = metadata.get(vector);
        long[] deleted;
        if (current == null) {
          deleted = new long[StorageMetadata.VectorVersionMetadata.DELETED_VERSIONS_SLOTS];
          java.util.Arrays.fill(deleted, NativeFormat.INVALID_ID);
          current =
              new StorageMetadata.VectorVersionMetadata(
                  2, 1, NativeFormat.INVALID_ID, deleted, "synthetic versions of vector " + vector);
          metadata.set(vector, current);
        }
        current.deletedVersions()[(int) (row & 2047)] = 1L;
      }
      return new StorageMetadata.VersionInfoMetadata(metadata, "synthetic relationship versions");
    }
  }

  private record DirectionBuild(List<StorageMetadata.NodeGroupMetadata> groups, long children) {}

  /** A built database whose relationship group can be opened through the production reader. */
  record Built(
      Path path,
      PageFile file,
      BufferManager cache,
      CatalogEntry entry,
      StorageMetadata.RelGroupStorage storage,
      Map<Long, Long> nodeRows,
      Map<Long, CatalogEntry> nodeEntries)
      implements AutoCloseable {

    RelGroup open() {
      return RelGroup.open(entry, storage, cache, nodeRows, nodeEntries);
    }

    @Override
    public void close() {
      try {
        cache.close();
      } finally {
        file.close();
      }
    }
  }

  private static StorageMetadata.ColumnChunkMetadata uncompressed(
      PageImage image,
      long[] values,
      LogicalTypeFrame type,
      long declared,
      boolean pagePastFile,
      boolean pageAbsent) {
    int width = widthOf(type);
    byte[] bytes = new byte[values.length * width];
    for (int i = 0; i < values.length; i++) {
      writeLong(bytes, i * width, values[i], width);
    }
    int startPage = image.append(bytes);
    int pages = image.pageCountOf(bytes);
    PageRange range = pages == 0 ? PageRange.absent() : new PageRange(startPage, pages);
    if (pagePastFile) {
      range = new PageRange(range.startPageIdx(), 1_000_000);
    } else if (pageAbsent) {
      range = PageRange.absent();
    }
    return new StorageMetadata.ColumnChunkMetadata(
        range,
        declared,
        compression(
            new Int128(minOf(values), 0),
            new Int128(maxOf(values), 0),
            CompressionType.UNCOMPRESSED.nativeCode()),
        "synthetic uncompressed column");
  }

  private static StorageMetadata.ColumnChunkMetadata constant(
      long[] values, LogicalTypeFrame type, long declared) {
    if (values.length > 0) {
      for (long value : values) {
        if (value != values[0]) {
          throw new IllegalStateException("a constant synthetic column carries distinct values");
        }
      }
    }
    long value = values.length == 0 ? 0 : values[0];
    return new StorageMetadata.ColumnChunkMetadata(
        PageRange.absent(),
        declared,
        compression(
            new Int128(value, 0), new Int128(value, 0), CompressionType.CONSTANT.nativeCode()),
        "synthetic constant column");
  }

  private static StorageMetadata.ColumnChunkMetadata bitpacked(
      PageImage image, long[] values, LogicalTypeFrame type, long declared, boolean signed) {
    int width = widthOf(type);
    long min = minOf(values);
    long max = maxOf(values);
    Codecs.CodecBitpackInfo info =
        Codecs.bitpackInfo(new Int128(min, 0), new Int128(max, 0), signed);
    if (info.bitWidth() == 0) {
      return new StorageMetadata.ColumnChunkMetadata(
          PageRange.absent(),
          declared,
          compression(
              new Int128(min, 0), new Int128(max, 0), CompressionType.CONSTANT.nativeCode()),
          "synthetic zero-width constant column");
    }
    int fieldBits = width >= 4 ? 32 : 8;
    int bitWidth = info.bitWidth();
    int bytesPerChunk = 32 * bitWidth / 8;
    long valuesPerPage = (long) NativeFormat.PAGE_SIZE * 8 / bitWidth;
    int pageCount = (int) ((values.length + valuesPerPage - 1) / valuesPerPage);
    byte[] bytes = new byte[pageCount * NativeFormat.PAGE_SIZE];
    long mask = (1L << bitWidth) - 1;
    for (int i = 0; i < values.length; i++) {
      long page = i / valuesPerPage;
      long posInPage = i % valuesPerPage;
      long packed = (values[i] - info.offset()) & mask;
      for (int bit = 0; bit < bitWidth; bit++) {
        if ((packed >>> bit & 1) == 0) {
          continue;
        }
        long bitInPage = posInPage * bitWidth + bit;
        long bitInChunk = bitInPage % (bytesPerChunk * 8L);
        int chunk = (int) (bitInPage / (bytesPerChunk * 8L));
        int field = (int) (bitInChunk / fieldBits);
        int shift = (int) (bitInChunk % fieldBits);
        int byteIndex =
            (int) page * NativeFormat.PAGE_SIZE
                + chunk * bytesPerChunk
                + field * (fieldBits / 8)
                + shift / 8;
        bytes[byteIndex] |= (byte) (1 << (shift % 8));
      }
    }
    int startPage = image.append(bytes);
    return new StorageMetadata.ColumnChunkMetadata(
        pageCount == 0 ? PageRange.absent() : new PageRange(startPage, pageCount),
        declared,
        compression(
            new Int128(min, 0),
            new Int128(max, 0),
            CompressionType.INTEGER_BITPACKING.nativeCode()),
        "synthetic bit-packed column");
  }

  private static StorageMetadata.ColumnChunkMetadata booleanNullChunk(
      PageImage image, boolean[] nulls) {
    byte[] bytes = new byte[(nulls.length + 63) / 64 * 8];
    for (int i = 0; i < nulls.length; i++) {
      if (nulls[i]) {
        bytes[i / 8] |= (byte) (1 << (i % 8));
      }
    }
    int startPage = image.append(bytes);
    return new StorageMetadata.ColumnChunkMetadata(
        bytes.length == 0 ? PageRange.absent() : new PageRange(startPage, image.pageCountOf(bytes)),
        nulls.length,
        compression(
            new Int128(0, 0), new Int128(1, 0), CompressionType.BOOLEAN_BITPACKING.nativeCode()),
        "synthetic header null chunk");
  }

  private static StorageMetadata.CompressionMetadata compression(Int128 min, Int128 max, int code) {
    return new StorageMetadata.CompressionMetadata(min, max, code, null, List.of(), "synthetic");
  }

  private static int widthOf(LogicalTypeFrame type) {
    return switch (LogicalTypeUtils.physicalByCode(type.physicalCode())) {
      case BOOL, INT8, UINT8 -> 1;
      case INTERNAL_ID -> 8;
      case INT16, UINT16 -> 2;
      case INT32, UINT32 -> 4;
      case INT64, UINT64 -> 8;
      case INT128 -> 16;
      default -> throw new IllegalStateException("unsupported synthetic physical type " + type);
    };
  }

  /** Writes the low {@code width} bytes of {@code value}, sign-extended past 8 bytes. */
  private static void writeLong(byte[] bytes, int offset, long value, int width) {
    for (int i = 0; i < width; i++) {
      bytes[offset + i] = (byte) (i < Long.BYTES ? value >>> (8 * i) : value >> 63);
    }
  }

  private static long minOf(long[] values) {
    long min = values.length == 0 ? 0 : values[0];
    for (long value : values) {
      min = Math.min(min, value);
    }
    return min;
  }

  private static long maxOf(long[] values) {
    long max = values.length == 0 ? 0 : values[0];
    for (long value : values) {
      max = Math.max(max, value);
    }
    return max;
  }

  /** A growable page-structured byte image; page zero is left for a database header. */
  private static final class PageImage {
    private final List<byte[]> pages = new ArrayList<>();

    int append(byte[] bytes) {
      int startPage = pages.size() + 1;
      int full = bytes.length / NativeFormat.PAGE_SIZE;
      int remainder = bytes.length % NativeFormat.PAGE_SIZE;
      for (int i = 0; i < full; i++) {
        pages.add(
            java.util.Arrays.copyOfRange(
                bytes, i * NativeFormat.PAGE_SIZE, (i + 1) * NativeFormat.PAGE_SIZE));
      }
      if (remainder > 0) {
        byte[] tail = new byte[NativeFormat.PAGE_SIZE];
        System.arraycopy(bytes, full * NativeFormat.PAGE_SIZE, tail, 0, remainder);
        pages.add(tail);
      }
      return startPage;
    }

    int pageCountOf(byte[] bytes) {
      return (bytes.length + NativeFormat.PAGE_SIZE - 1) / NativeFormat.PAGE_SIZE;
    }

    byte[] image() {
      byte[] out = new byte[(pages.size() + 1) * NativeFormat.PAGE_SIZE];
      for (int i = 0; i < pages.size(); i++) {
        System.arraycopy(
            pages.get(i), 0, out, (i + 1) * NativeFormat.PAGE_SIZE, NativeFormat.PAGE_SIZE);
      }
      return out;
    }
  }
}
