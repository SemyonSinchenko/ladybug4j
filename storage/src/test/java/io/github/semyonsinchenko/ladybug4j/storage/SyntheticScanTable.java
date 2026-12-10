package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntry;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntryId;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntryKind;
import io.github.semyonsinchenko.ladybug4j.catalog.CatalogEntryTags;
import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.catalog.ParsedExpression;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.SerializedLogicalType;
import io.github.semyonsinchenko.ladybug4j.common.contract.Limits;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CompressionType;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalTypeUtils;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Authors synthetic node-table databases for scan tests: real pages in a real page-structured temp
 * file, hand-built storage-metadata records, and a catalog entry, so codec, geometry, visibility,
 * predicate, and morsel behavior is testable without oracle fixtures.
 *
 * <p>The bit-packing writer derives its frame-of-reference parameters from the production {@link
 * Codecs#bitpackInfo}, so unit tests pin the decoder against the documented wire layout; the
 * fixture differential tests pin both against the native oracle.
 */
final class SyntheticScanTable {

  /** The DATE logical type frame (INT32 physical, day counts). */
  static final LogicalTypeFrame DATE_TYPE =
      LogicalTypeFrame.scalar(
          new SerializedLogicalType(
              34, PhysicalTypeId.INT32.nativeCode(), SerializedLogicalType.CATEGORY_INTERNAL));

  /** The INT64 logical type frame. */
  static final LogicalTypeFrame INT64_TYPE =
      LogicalTypeFrame.scalar(
          new SerializedLogicalType(
              LogicalTypeId.INT64.nativeCode(),
              PhysicalTypeId.INT64.nativeCode(),
              SerializedLogicalType.CATEGORY_INTERNAL));

  /** The BOOL logical type frame. */
  static final LogicalTypeFrame BOOL_TYPE =
      LogicalTypeFrame.scalar(
          new SerializedLogicalType(
              LogicalTypeId.BOOL.nativeCode(),
              PhysicalTypeId.BOOL.nativeCode(),
              SerializedLogicalType.CATEGORY_INTERNAL));

  /** The STRING logical type frame. */
  static final LogicalTypeFrame STRING_TYPE =
      LogicalTypeFrame.scalar(
          new SerializedLogicalType(
              LogicalTypeId.STRING.nativeCode(),
              PhysicalTypeId.STRING.nativeCode(),
              SerializedLogicalType.CATEGORY_INTERNAL));

  /** One authored column: values with null markers and the codec each segment uses. */
  record ColumnSpec(
      String name, LogicalTypeFrame type, long[] values, boolean[] nullMask, SegmentCodec codec) {

    /** The declared row count. */
    int rows() {
      return values.length;
    }
  }

  /** The codec strategy of one authored segment. */
  enum SegmentCodec {
    UNCOMPRESSED,
    CONSTANT,
    BITPACKED,
    BOOLEAN_BITPACKED,
    /** String columns author their dictionary sub-chunks directly. */
    DICTIONARY,
  }

  /**
   * A catalog-only type with no decodable value body (BLOB, UUID and JSON decode since change 158).
   */
  static final LogicalTypeFrame UNSUPPORTED_TYPE =
      LogicalTypeFrame.scalar(
          new SerializedLogicalType(
              LogicalTypeId.POINTER.nativeCode(),
              PhysicalTypeId.INT128.nativeCode(),
              SerializedLogicalType.CATEGORY_INTERNAL));

  private final String tableName;
  private final long tableId;
  private final List<ColumnSpec> columns = new ArrayList<>();
  private int rowsPerChunkedGroup = Limits.DEFAULT_VECTOR_CAPACITY;
  private int segmentsPerChunk = 1;
  private StorageMetadata.VersionInfoMetadata versionInfo;
  private SegmentCodec dictionaryOffsetCodec = SegmentCodec.BITPACKED;
  private boolean dictionaryEndOffset = true;
  private int corruptOffsetIndex = -1;
  private long corruptOffsetValue;

  private SyntheticScanTable(String tableName, long tableId) {
    this.tableName = tableName;
    this.tableId = tableId;
  }

  static SyntheticScanTable named(String tableName) {
    return new SyntheticScanTable(tableName, 0);
  }

  static SyntheticScanTable named(String tableName, long tableId) {
    return new SyntheticScanTable(tableName, tableId);
  }

  SyntheticScanTable column(
      String name, LogicalTypeFrame type, long[] values, boolean[] nullMask, SegmentCodec codec) {
    if (nullMask == null) {
      nullMask = new boolean[values.length];
    }
    columns.add(new ColumnSpec(name, type, values, nullMask, codec));
    return this;
  }

  SyntheticScanTable rowsPerChunkedGroup(int rows) {
    this.rowsPerChunkedGroup = rows;
    return this;
  }

  /** Splits every column chunk into {@code count} value-contiguous segments. */
  SyntheticScanTable segmentsPerChunk(int count) {
    this.segmentsPerChunk = count;
    return this;
  }

  /**
   * Authors string dictionary offsets with {@code codec} ({@code BITPACKED} or {@code
   * UNCOMPRESSED}). Without {@code endOffset}, the offset table holds one start offset per string
   * like native {@code DictionaryChunk}, so the last string ends at the data length; with it, a
   * terminal entry holding the data length follows.
   */
  SyntheticScanTable dictionaryOffsets(SegmentCodec codec, boolean endOffset) {
    if (codec != SegmentCodec.BITPACKED && codec != SegmentCodec.UNCOMPRESSED) {
      throw new IllegalArgumentException("dictionary offsets are bit-packed or uncompressed");
    }
    this.dictionaryOffsetCodec = codec;
    this.dictionaryEndOffset = endOffset;
    return this;
  }

  /** Overwrites dictionary offset {@code index} with {@code value}, for negative fixtures. */
  SyntheticScanTable corruptDictionaryOffset(int index, long value) {
    this.corruptOffsetIndex = index;
    this.corruptOffsetValue = value;
    return this;
  }

  SyntheticScanTable versionInfo(StorageMetadata.VersionInfoMetadata versionInfo) {
    this.versionInfo = versionInfo;
    return this;
  }

  /** The built table with its backing file and page cache; the caller closes both. */
  record Opened(
      Path path,
      PageFile file,
      BufferManager cache,
      NodeTable table,
      List<ColumnSpec> columns,
      CatalogEntry entry,
      StorageMetadata.NodeTableStorage storage)
      implements AutoCloseable {

    @Override
    public void close() {
      try {
        cache.close();
      } finally {
        file.close();
      }
    }
  }

  /**
   * Builds the database: every chunked group's segments are authored page by page into one
   * page-structured image, then the metadata records point at the written ranges.
   */
  Opened build(Path tempDir) {
    if (columns.isEmpty()) {
      throw new IllegalStateException("a synthetic table needs columns");
    }
    int rows = columns.get(0).rows();
    for (ColumnSpec spec : columns) {
      if (spec.rows() != rows) {
        throw new IllegalStateException("all columns must declare the same row count");
      }
    }
    PageImage image = new PageImage();
    List<StorageMetadata.NodeGroupMetadata> groups = new ArrayList<>();
    int nodeGroups = (rows + NativeFormat.NODE_GROUP_SIZE - 1) / NativeFormat.NODE_GROUP_SIZE;
    for (int nodeGroup = 0; nodeGroup < nodeGroups; nodeGroup++) {
      int groupFrom = nodeGroup * NativeFormat.NODE_GROUP_SIZE;
      int groupTo = Math.min(rows, groupFrom + NativeFormat.NODE_GROUP_SIZE);
      if (groupTo == groupFrom) {
        continue;
      }
      // v0.22.1 checkpoints serialize exactly one chunked group per node group, holding all of
      // the group's rows with one segment per authored column.
      List<StorageMetadata.ColumnChunk> chunks = new ArrayList<>();
      for (ColumnSpec spec : columns) {
        chunks.add(
            segmentsPerChunk > 1
                ? encodeMultiSegmentColumn(image, spec, groupFrom, groupTo, segmentsPerChunk)
                : encodeColumn(image, spec, groupFrom, groupTo));
      }
      StorageMetadata.ChunkedGroupBody body =
          new StorageMetadata.ChunkedGroupBody(chunks, 0, nodeGroup == 0 ? versionInfo : null);
      groups.add(
          new StorageMetadata.NodeGroupMetadata(
              nodeGroup,
              true,
              0,
              new StorageMetadata.ChunkedGroupMetadata(List.of(), List.of(), body),
              "synthetic node group " + nodeGroup));
    }
    StorageMetadata.TableStatsMetadata stats =
        StorageMetadata.TableStatsMetadata.withoutRanges(rows, List.of(), "synthetic stats");
    StorageMetadata.NodeTableStorage storage =
        new StorageMetadata.NodeTableStorage(
            tableId, groups, stats, List.of(), "synthetic storage");

    CatalogEntry.Payload payload =
        new CatalogEntry.NodeTablePayload(
            "",
            propertyCollection(),
            columns.get(0).name(),
            List.of(),
            false,
            0,
            "",
            0,
            null,
            null);
    CatalogEntry entry =
        new CatalogEntry(
            CatalogEntryTags.NODE_TABLE,
            CatalogEntryKind.TABLE,
            tableName,
            CatalogEntryId.ofUnsigned(tableId),
            false,
            0,
            payload);
    Path path = tempDir.resolve(tableName.replace(' ', '_') + ".bin");
    try {
      Files.write(path, image.image());
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
    PageFile file = PageFile.open(path);
    BufferManager cache = TestPageCaches.open(file);
    NodeTable table = NodeTable.open(entry, storage, cache);
    return new Opened(path, file, cache, table, columns, entry, storage);
  }

  private CatalogEntry.PropertyCollection propertyCollection() {
    List<CatalogEntry.PropertyDefinition> definitions = new ArrayList<>();
    Map<Integer, Integer> columnIds = new java.util.TreeMap<>();
    for (int i = 0; i < columns.size(); i++) {
      ColumnSpec spec = columns.get(i);
      definitions.add(
          new CatalogEntry.PropertyDefinition(
              i,
              spec.name(),
              spec.type(),
              new ParsedExpression(
                  70,
                  "",
                  "NULL",
                  List.of(),
                  new ParsedExpression.Payload.Literal(
                      new ParsedExpression.LiteralValue(spec.type(), true, 0, null)))));
      columnIds.put(i, i);
    }
    return new CatalogEntry.PropertyCollection(
        columns.size(), columns.size(), definitions, columnIds);
  }

  private StorageMetadata.ColumnChunk encodeColumn(
      PageImage image, ColumnSpec spec, int from, int to) {
    if (spec.type() == STRING_TYPE) {
      return encodeStringColumn(image, spec, from, to);
    }
    long[] slice = new long[to - from];
    boolean[] nulls = new boolean[to - from];
    for (int i = 0; i < slice.length; i++) {
      slice[i] = spec.values()[from + i];
      nulls[i] = spec.nullMask()[from + i];
    }
    StorageMetadata.ColumnChunkMetadata metadata;
    switch (spec.codec()) {
      case CONSTANT -> {
        for (long value : slice) {
          if (value != slice[0]) {
            throw new IllegalStateException("CONSTANT column carries distinct values");
          }
        }
        metadata = constantMetadata(slice[0], physicalWidth(spec.type()), slice.length);
      }
      case BITPACKED ->
          metadata = bitpackedMetadata(image, slice, physicalWidth(spec.type()), true);
      case BOOLEAN_BITPACKED -> {
        if (spec.type() != BOOL_TYPE) {
          throw new IllegalStateException("BOOLEAN_BITPACKED authors BOOL columns only");
        }
        metadata = booleanBitpackedMetadata(image, slice);
      }
      default -> metadata = uncompressedMetadata(image, slice, physicalWidth(spec.type()));
    }
    StorageMetadata.ColumnChunkMetadata nullChunk =
        hasAnyNull(nulls) ? booleanNullChunk(image, nulls) : null;
    return new StorageMetadata.ColumnChunk(
        true,
        List.of(
            new StorageMetadata.ColumnChunkData(
                spec.type(),
                metadata,
                true,
                nullChunk,
                null,
                null,
                List.of(),
                "synthetic segment of " + spec.name())),
        "synthetic chunk of " + spec.name());
  }

  /** Authors one column chunk split into value-contiguous segments (fixed-width bodies only). */
  StorageMetadata.ColumnChunk encodeMultiSegmentColumn(
      PageImage image, ColumnSpec spec, int from, int to, int segmentCount) {
    int width = physicalWidth(spec.type());
    int total = to - from;
    int perSegment = (total + segmentCount - 1) / segmentCount;
    List<StorageMetadata.ColumnChunkData> segments = new ArrayList<>();
    long covered = 0;
    for (int s = 0; s < segmentCount && covered < total; s++) {
      int segFrom = from + s * perSegment;
      int segTo = Math.min(to, segFrom + perSegment);
      long[] slice = new long[segTo - segFrom];
      boolean[] nulls = new boolean[slice.length];
      for (int i = 0; i < slice.length; i++) {
        slice[i] = spec.values()[segFrom + i];
        nulls[i] = spec.nullMask()[segFrom + i];
      }
      StorageMetadata.ColumnChunkMetadata metadata;
      switch (spec.codec()) {
        case CONSTANT -> metadata = constantMetadata(slice[0], width, slice.length);
        case BITPACKED -> metadata = bitpackedMetadata(image, slice, width, true);
        default -> metadata = uncompressedMetadata(image, slice, width);
      }
      StorageMetadata.ColumnChunkMetadata nullChunk =
          hasAnyNull(nulls) ? booleanNullChunk(image, nulls) : null;
      segments.add(
          new StorageMetadata.ColumnChunkData(
              spec.type(),
              metadata,
              true,
              nullChunk,
              null,
              null,
              List.of(),
              "synthetic segment " + s + " of " + spec.name()));
      covered += slice.length;
    }
    return new StorageMetadata.ColumnChunk(true, segments, "synthetic chunk of " + spec.name());
  }

  private StorageMetadata.ColumnChunk encodeStringColumn(
      PageImage image, ColumnSpec spec, int from, int to) {
    // Dictionary in first-appearance order; null rows carry index 0 and no bytes.
    Map<String, Integer> dictionary = new LinkedHashMap<>();
    int[] indexPerRow = new int[to - from];
    for (int i = from; i < to; i++) {
      if (spec.nullMask()[i]) {
        indexPerRow[i - from] = 0;
        continue;
      }
      String value = decodeString(spec.values()[i]);
      Integer index = dictionary.get(value);
      if (index == null) {
        index = dictionary.size();
        dictionary.put(value, index);
      }
      indexPerRow[i - from] = index;
    }
    long[] indexValues = new long[to - from];
    for (int i = 0; i < indexPerRow.length; i++) {
      indexValues[i] = indexPerRow[i];
    }
    byte[][] unique = new byte[dictionary.size()][];
    for (Map.Entry<String, Integer> entry : dictionary.entrySet()) {
      unique[entry.getValue()] = entry.getKey().getBytes(StandardCharsets.UTF_8);
    }
    long[] offsetValues = new long[dictionary.size() + (dictionaryEndOffset ? 1 : 0)];
    long running = 0;
    for (int i = 0; i < dictionary.size(); i++) {
      offsetValues[i] = running;
      running += unique[i].length;
    }
    if (dictionaryEndOffset) {
      offsetValues[dictionary.size()] = running;
    }
    if (corruptOffsetIndex >= 0) {
      offsetValues[corruptOffsetIndex] = corruptOffsetValue;
    }
    byte[] dataBytes = new byte[(int) running];
    int filled = 0;
    for (byte[] value : unique) {
      System.arraycopy(value, 0, dataBytes, filled, value.length);
      filled += value.length;
    }

    StorageMetadata.ColumnChunkMetadata indexMetadata =
        bitpackedMetadata(image, indexValues, 4, false);
    StorageMetadata.ColumnChunkMetadata offsetMetadata =
        dictionaryOffsetCodec == SegmentCodec.UNCOMPRESSED
            ? uncompressedMetadata(image, offsetValues, 8)
            : bitpackedMetadata(image, offsetValues, 8, false);
    StorageMetadata.ColumnChunkMetadata dataMetadata =
        uncompressedMetadata(image, bytesToLongs(dataBytes), 1);
    boolean[] nulls = new boolean[to - from];
    for (int i = 0; i < nulls.length; i++) {
      nulls[i] = spec.nullMask()[from + i];
    }
    StorageMetadata.ColumnChunkMetadata nullChunk =
        hasAnyNull(nulls) ? booleanNullChunk(image, nulls) : null;
    StorageMetadata.ColumnChunkData mainSegment =
        new StorageMetadata.ColumnChunkData(
            STRING_TYPE,
            zeroPageMetadata(to - from),
            true,
            nullChunk,
            new StorageMetadata.StringChunkData(
                singleChunkData(uint32Type(), indexMetadata),
                singleChunkData(uint64Type(), offsetMetadata),
                singleChunkData(uint8Type(), dataMetadata)),
            null,
            List.of(),
            "synthetic string segment of " + spec.name());
    return new StorageMetadata.ColumnChunk(
        true, List.of(mainSegment), "synthetic chunk of " + spec.name());
  }

  private static LogicalTypeFrame uint32Type() {
    return LogicalTypeFrame.scalar(
        new SerializedLogicalType(
            LogicalTypeId.UINT32.nativeCode(),
            PhysicalTypeId.UINT32.nativeCode(),
            SerializedLogicalType.CATEGORY_INTERNAL));
  }

  private static LogicalTypeFrame uint64Type() {
    return LogicalTypeFrame.scalar(
        new SerializedLogicalType(
            LogicalTypeId.UINT64.nativeCode(),
            PhysicalTypeId.UINT64.nativeCode(),
            SerializedLogicalType.CATEGORY_INTERNAL));
  }

  private static LogicalTypeFrame uint8Type() {
    return LogicalTypeFrame.scalar(
        new SerializedLogicalType(
            LogicalTypeId.UINT8.nativeCode(),
            PhysicalTypeId.UINT8.nativeCode(),
            SerializedLogicalType.CATEGORY_INTERNAL));
  }

  /** Decodes the string an authored column row carries: bytes are the low 8 of the long. */
  static String decodeString(long encoded) {
    byte[] bytes = new byte[8];
    for (int i = 0; i < 8; i++) {
      bytes[i] = (byte) (encoded >>> (8 * i));
    }
    int length = 0;
    while (length < 8 && bytes[length] != 0) {
      length++;
    }
    return new String(bytes, 0, length, StandardCharsets.UTF_8);
  }

  /** Encodes up to 8 UTF-8 bytes of one string into a long for authoring. */
  static long encodeString(String value) {
    byte[] bytes = value.getBytes(StandardCharsets.UTF_8);
    if (bytes.length > 8) {
      throw new IllegalArgumentException("synthetic strings hold at most 8 bytes: " + value);
    }
    long out = 0;
    for (int i = 0; i < bytes.length; i++) {
      out |= (bytes[i] & 0xFFL) << (8 * i);
    }
    return out;
  }

  private StorageMetadata.ColumnChunkData singleChunkData(
      LogicalTypeFrame type, StorageMetadata.ColumnChunkMetadata metadata) {
    return new StorageMetadata.ColumnChunkData(
        type, metadata, true, null, null, null, List.of(), "synthetic dictionary sub-chunk");
  }

  private static StorageMetadata.ColumnChunkMetadata zeroPageMetadata(long numValues) {
    return new StorageMetadata.ColumnChunkMetadata(
        PageRange.absent(),
        numValues,
        compression(new Int128(0, 0), new Int128(0, 0), CompressionType.UNCOMPRESSED.nativeCode()),
        "synthetic zero-page string body");
  }

  private static StorageMetadata.CompressionMetadata compression(Int128 min, Int128 max, int code) {
    return new StorageMetadata.CompressionMetadata(min, max, code, null, List.of(), "synthetic");
  }

  private StorageMetadata.ColumnChunkMetadata uncompressedMetadata(
      PageImage image, long[] values, int width) {
    byte[] bytes = new byte[values.length * width];
    for (int i = 0; i < values.length; i++) {
      byte[] encoded = longBytes(values[i], width);
      System.arraycopy(encoded, 0, bytes, i * width, width);
    }
    int startPage = image.append(bytes);
    return new StorageMetadata.ColumnChunkMetadata(
        new PageRange(startPage, image.pageCountOf(bytes)),
        values.length,
        compression(
            new Int128(minOf(values), 0),
            new Int128(maxOf(values), 0),
            CompressionType.UNCOMPRESSED.nativeCode()),
        "synthetic uncompressed segment");
  }

  private StorageMetadata.ColumnChunkMetadata constantMetadata(
      long value, int width, long numValues) {
    return new StorageMetadata.ColumnChunkMetadata(
        PageRange.absent(),
        numValues,
        compression(
            new Int128(value, 0), new Int128(value, 0), CompressionType.CONSTANT.nativeCode()),
        "synthetic constant segment");
  }

  private StorageMetadata.ColumnChunkMetadata bitpackedMetadata(
      PageImage image, long[] values, int width, boolean signed) {
    long min = minOf(values);
    long max = maxOf(values);
    Codecs.CodecBitpackInfo info =
        Codecs.bitpackInfo(new Int128(min, 0), new Int128(max, 0), signed);
    if (info.bitWidth() == 0) {
      return new StorageMetadata.ColumnChunkMetadata(
          PageRange.absent(),
          values.length,
          compression(
              new Int128(min, 0),
              new Int128(max, 0),
              CompressionType.INTEGER_BITPACKING.nativeCode()),
          "synthetic zero-width bit-packed segment");
    }
    int fieldBits = width >= 4 ? 32 : 8;
    int bitWidth = info.bitWidth();
    int bytesPerChunk = 32 * bitWidth / 8;
    long valuesPerPage = (long) NativeFormat.PAGE_SIZE * 8 / bitWidth;
    int pageCount = (int) ((values.length + valuesPerPage - 1) / valuesPerPage);
    byte[] bytes = new byte[pageCount * NativeFormat.PAGE_SIZE];
    long mask = (1L << bitWidth) - 1;
    for (int i = 0; i < values.length; i++) {
      // Pages restart the bit stream at a value boundary; page tails stay unused.
      long page = i / valuesPerPage;
      long posInPage = i % valuesPerPage;
      long pageBaseBit = page * (long) NativeFormat.PAGE_SIZE * 8;
      long packed = (values[i] - info.offset()) & mask;
      for (int bit = 0; bit < bitWidth; bit++) {
        if ((packed >>> bit & 1) == 0) {
          continue;
        }
        long bitInPage = posInPage * bitWidth + bit;
        long absoluteBit = pageBaseBit + bitInPage;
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
        new PageRange(startPage, pageCount),
        values.length,
        compression(
            new Int128(min, 0),
            new Int128(max, 0),
            CompressionType.INTEGER_BITPACKING.nativeCode()),
        "synthetic bit-packed segment");
  }

  private StorageMetadata.ColumnChunkMetadata booleanBitpackedMetadata(
      PageImage image, long[] bits) {
    byte[] bytes = new byte[(bits.length + 63) / 64 * 8];
    for (int i = 0; i < bits.length; i++) {
      if (bits[i] != 0) {
        bytes[i / 8] |= (byte) (1 << (i % 8));
      }
    }
    int startPage = image.append(bytes);
    return new StorageMetadata.ColumnChunkMetadata(
        new PageRange(startPage, image.pageCountOf(bytes)),
        bits.length,
        compression(
            new Int128(minOf(bits), 0),
            new Int128(maxOf(bits), 0),
            CompressionType.BOOLEAN_BITPACKING.nativeCode()),
        "synthetic boolean-bit-packed segment");
  }

  /** The null side-chunk: one bit per row, 1 = null (native NullMask polarity). */
  private StorageMetadata.ColumnChunkMetadata booleanNullChunk(
      PageImage image, boolean[] nullMask) {
    long[] bits = new long[nullMask.length];
    for (int i = 0; i < bits.length; i++) {
      bits[i] = nullMask[i] ? 1 : 0;
    }
    return booleanBitpackedMetadata(image, bits);
  }

  private static boolean hasAnyNull(boolean[] nullMask) {
    for (boolean isNull : nullMask) {
      if (isNull) {
        return true;
      }
    }
    return false;
  }

  private static long[] bytesToLongs(byte[] bytes) {
    long[] out = new long[bytes.length];
    for (int i = 0; i < bytes.length; i++) {
      out[i] = bytes[i] & 0xFFL;
    }
    return out;
  }

  private static int physicalWidth(LogicalTypeFrame type) {
    return switch (LogicalTypeUtils.physicalByCode(type.physicalCode())) {
      case BOOL, INT8, UINT8 -> 1;
      case INT16, UINT16 -> 2;
      case INT32, UINT32 -> 4;
      case INT64, UINT64 -> 8;
      case INT128 -> 16;
      default -> throw new IllegalStateException("unsupported synthetic physical type " + type);
    };
  }

  /** The low {@code width} bytes of {@code value}, sign-extended past 8 bytes. */
  private static byte[] longBytes(long value, int width) {
    byte[] out = new byte[width];
    for (int i = 0; i < width; i++) {
      out[i] = (byte) (i < Long.BYTES ? value >>> (8 * i) : value >> 63);
    }
    return out;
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

  /** A growable page-structured byte image. */
  private static final class PageImage {
    private final List<byte[]> pages = new ArrayList<>();

    /** Appends {@code bytes}, page-padded, and returns the first page index. */
    int append(byte[] bytes) {
      int startPage = pages.size() + 1; // page zero is the dummy header page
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

    /** The page count {@code bytes} occupies. */
    int pageCountOf(byte[] bytes) {
      return (bytes.length + NativeFormat.PAGE_SIZE - 1) / NativeFormat.PAGE_SIZE;
    }

    /** The full image: a dummy page zero plus the appended pages. */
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
