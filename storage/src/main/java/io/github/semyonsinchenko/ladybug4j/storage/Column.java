package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.SerializedLogicalType;
import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;

/**
 * One column of one checkpointed chunked group: the segment chain of the column chunk plus its per
 * segment null side-chunks, decoding pages into execution vectors exactly like the native {@code
 * Column::scan} responsibility chain ({@code src/storage/table/column.cpp}).
 *
 * <p>Only projected columns are ever opened, so construction already proves the projection
 * contract. The codec of every segment resolves before any page read, so undecodable
 * logical/physical pairings and unsupported codecs fail before side effects. Fixed-width and
 * boolean columns decode through reusable {@code long[]} scratch; string columns decode the
 * dictionary index, offset, and data sub-chunks into byte-oriented UTF-8 appends and never
 * materialize Java strings.
 *
 * <p>Lifetime: one open scan ({@code WORKER_LOCAL}); the column borrows the file and never holds a
 * page lease beyond one segment read.
 */
final class Column {

  private static final MemorySegment EMPTY_SEGMENT = MemorySegment.ofArray(new byte[0]);

  /** The execution value form of one column body. */
  enum ValueForm {
    /** Integers and floating bit patterns, widened into 64-bit slots. */
    INTEGER,
    /** One bit per value booleans. */
    BOOLEAN,
    /** Dictionary-encoded UTF-8 byte views. */
    STRING,
    /** Raw one-byte-per-value bodies (string dictionary data). */
    BYTES,
    /** Eight-byte relationship/node offsets with an injected common table id. */
    INTERNAL_ID,
  }

  private final String tableName;
  private final int columnId;
  private final String columnName;
  private final ValueForm form;
  private final int valueWidth;
  private final boolean signed;
  private final PageFile file;
  private final ScanMetrics metrics;
  private final List<Segment> segments;
  private final long numRows;
  private final String dictionaryLocation;
  private final long commonTableId;
  private final Column dictionaryIndex;
  private final Column dictionaryOffset;
  private final Column dictionaryData;

  private long[] valueScratch;
  private long[] nullScratch;

  private Column(
      String tableName,
      int columnId,
      String columnName,
      ValueForm form,
      int valueWidth,
      boolean signed,
      PageFile file,
      ScanMetrics metrics,
      List<Segment> segments,
      long numRows,
      String dictionaryLocation,
      long commonTableId,
      Column dictionaryIndex,
      Column dictionaryOffset,
      Column dictionaryData) {
    this.dictionaryIndex = dictionaryIndex;
    this.dictionaryOffset = dictionaryOffset;
    this.dictionaryData = dictionaryData;

    this.tableName = tableName;
    this.columnId = columnId;
    this.columnName = columnName;
    this.form = form;
    this.valueWidth = valueWidth;
    this.signed = signed;
    this.file = file;
    this.metrics = metrics;
    this.segments = segments;
    this.numRows = numRows;
    this.dictionaryLocation = dictionaryLocation;
    this.commonTableId = commonTableId;
  }

  /**
   * Opens one column chunk of a chunked group, resolving every segment codec and rejecting
   * undecodable logical/physical pairings before any page is read. {@code expectedRows} is the row
   * count the segment chain must cover exactly (the chunked group's rows for body columns; the
   * sub-chunk's own total for dictionary sub-chunks). String columns open their three dictionary
   * sub-chunks eagerly with the same checks.
   */
  static Column open(
      String tableName,
      int columnId,
      String columnName,
      LogicalTypeFrame type,
      StorageMetadata.ColumnChunk chunk,
      PageFile file,
      long expectedRows,
      ScanMetrics metrics) {
    return open(
        tableName,
        columnId,
        columnName,
        type,
        chunk,
        file,
        expectedRows,
        metrics,
        StorageContracts.NODE_TABLE);
  }

  static Column open(
      String tableName,
      int columnId,
      String columnName,
      LogicalTypeFrame type,
      StorageMetadata.ColumnChunk chunk,
      PageFile file,
      long expectedRows,
      ScanMetrics metrics,
      SupportEntry support) {
    Pairing pairing = pairing(tableName, columnId, columnName, type, support);
    List<Segment> segments =
        openSegments(tableName, columnId, columnName, pairing, chunk, file, metrics);
    long total = 0;
    for (Segment segment : segments) {
      total += segment.numValues();
    }
    if (total != expectedRows) {
      throw new FormatException(
          tableName
              + " column "
              + columnName
              + " (id "
              + columnId
              + "): segments cover "
              + total
              + " values but the chunk declares "
              + expectedRows);
    }
    String dictionaryLocation = null;
    if (pairing.form() == ValueForm.STRING) {
      if (segments.size() != 1) {
        throw new FormatException(
            tableName + " column " + columnName + ": string body expects exactly one segment");
      }
      StorageMetadata.StringChunkData strings = chunk.segments().get(0).stringData();
      if (strings == null) {
        throw new FormatException(
            tableName + " column " + columnName + ": string segment carries no dictionary");
      }
      dictionaryLocation = strings.indexChunk().sourceLocation();
    }
    Column dictionaryIndex = null;
    Column dictionaryOffset = null;
    Column dictionaryData = null;
    if (dictionaryLocation != null) {
      StorageMetadata.StringChunkData strings = chunk.segments().get(0).stringData();
      dictionaryIndex =
          openSingle(
              tableName,
              columnId,
              columnName + "$dictIndex",
              strings.indexChunk(),
              file,
              metrics,
              support,
              false);
      dictionaryOffset =
          openSingle(
              tableName,
              columnId,
              columnName + "$dictOffset",
              strings.dictionaryOffsetChunk(),
              file,
              metrics,
              support,
              false);
      dictionaryData =
          openSingle(
              tableName,
              columnId,
              columnName + "$dictData",
              strings.dictionaryDataChunk(),
              file,
              metrics,
              support,
              true);
    }
    return new Column(
        tableName,
        columnId,
        columnName,
        pairing.form(),
        pairing.valueWidth(),
        pairing.signed(),
        file,
        metrics,
        segments,
        total,
        dictionaryLocation,
        -1L,
        dictionaryIndex,
        dictionaryOffset,
        dictionaryData);
  }

  /**
   * Opens the implicit internal-ID column of a relationship table. The on-disk body is one
   * eight-byte offset per row; decoded values carry {@code commonTableId} (the neighbor table for
   * column 0, the relationship table for column 1). No null side-column is allowed.
   */
  static Column openInternalId(
      String tableName,
      int columnId,
      String columnName,
      LogicalTypeFrame type,
      StorageMetadata.ColumnChunk chunk,
      PageFile file,
      long expectedRows,
      ScanMetrics metrics,
      long commonTableId) {
    return openInternalId(
        tableName,
        columnId,
        columnName,
        type,
        chunk,
        file,
        expectedRows,
        metrics,
        commonTableId,
        StorageContracts.NODE_TABLE);
  }

  static Column openInternalId(
      String tableName,
      int columnId,
      String columnName,
      LogicalTypeFrame type,
      StorageMetadata.ColumnChunk chunk,
      PageFile file,
      long expectedRows,
      ScanMetrics metrics,
      long commonTableId,
      SupportEntry support) {
    Pairing pairing = pairing(tableName, columnId, columnName, type, support);
    if (pairing.form() != ValueForm.INTERNAL_ID) {
      throw new FormatException(
          tableName + " column " + columnName + ": expected an INTERNAL_ID body");
    }
    List<Segment> segments =
        openSegments(tableName, columnId, columnName, pairing, chunk, file, metrics);
    long total = 0;
    for (Segment segment : segments) {
      if (segment.data().nullData() != null) {
        throw new FormatException(
            tableName + " column " + columnName + ": internal-ID column carries a null chunk");
      }
      total += segment.numValues();
    }
    if (total != expectedRows) {
      throw new FormatException(
          tableName
              + " column "
              + columnName
              + ": segments cover "
              + total
              + " values but the chunk declares "
              + expectedRows);
    }
    return new Column(
        tableName,
        columnId,
        columnName,
        pairing.form(),
        pairing.valueWidth(),
        pairing.signed(),
        file,
        metrics,
        segments,
        total,
        null,
        commonTableId,
        null,
        null,
        null);
  }

  /** The declared value total of a sub-chunk, which its own segments must cover exactly. */
  private static long declaredTotal(StorageMetadata.ColumnChunk chunk) {
    long total = 0;
    for (StorageMetadata.ColumnChunkData segment : chunk.segments()) {
      total += segment.numValues();
    }
    return total;
  }

  /**
   * Opens a dictionary sub-column from its single segment record. Sub-chunks serialize one segment
   * each; their declared value count needs no external expectation. Dictionary data bodies read as
   * raw bytes regardless of their uint8 logical identity.
   */
  private static Column openSingle(
      String tableName,
      int columnId,
      String columnName,
      StorageMetadata.ColumnChunkData segmentData,
      PageFile file,
      ScanMetrics metrics,
      SupportEntry support,
      boolean byteBody) {
    Pairing pairing = pairing(tableName, columnId, columnName, segmentData.dataType(), support);
    ValueForm form = byteBody ? ValueForm.BYTES : pairing.form();
    Segment segment =
        new Segment(
            segmentData,
            0,
            Codec.open(
                segmentData.metadata().compression().compressionCode(),
                pairing.valueWidth(),
                pairing.signed(),
                segmentData.metadata(),
                segmentData.sourceLocation()),
            null,
            pairing.valueWidth(),
            file,
            metrics);
    return new Column(
        tableName,
        columnId,
        columnName,
        form,
        pairing.valueWidth(),
        pairing.signed(),
        file,
        metrics,
        List.of(segment),
        segmentData.numValues(),
        null,
        -1L,
        null,
        null,
        null);
  }

  /** The logical/physical pairing of one scanned column, or the stable refusal. */
  private record Pairing(ValueForm form, int valueWidth, boolean signed) {}

  /**
   * The execution layout of one column's logical type, rejecting undecodable pairings before any
   * scan state is built. The layout depends only on the type, so every chunked group's column of
   * one table shares it.
   */
  static VectorLayout layoutOf(
      LogicalTypeFrame type, String tableName, int columnId, String columnName) {
    return layoutOf(type, tableName, columnId, columnName, StorageContracts.NODE_TABLE);
  }

  static VectorLayout layoutOf(
      LogicalTypeFrame type,
      String tableName,
      int columnId,
      String columnName,
      SupportEntry support) {
    Pairing pairing = pairing(tableName, columnId, columnName, type, support);
    return switch (pairing.form()) {
      case INTEGER -> VectorLayout.fixedWidth(pairing.valueWidth(), true);
      case BOOLEAN -> VectorLayout.booleanLayout(true);
      case STRING -> VectorLayout.utf8(true);
      case INTERNAL_ID -> VectorLayout.internalId();
      case BYTES -> throw new IllegalStateException("byte bodies have no execution layout");
    };
  }

  private static Pairing pairing(
      String tableName,
      int columnId,
      String columnName,
      LogicalTypeFrame type,
      SupportEntry support) {
    int logical = type.logicalCode();
    int physical = type.physicalCode();
    String where = tableName + " column " + columnName + " (id " + columnId + ", " + type + ")";
    switch (logical) {
      case SerializedLogicalType.LOGICAL_INT64:
        requirePhysical(where, physical, SerializedLogicalType.PHYSICAL_INT64);
        return new Pairing(ValueForm.INTEGER, 8, true);
      case SerializedLogicalType.LOGICAL_INT32:
        requirePhysical(where, physical, SerializedLogicalType.PHYSICAL_INT32);
        return new Pairing(ValueForm.INTEGER, 4, true);
      case SerializedLogicalType.LOGICAL_INT16:
        requirePhysical(where, physical, SerializedLogicalType.PHYSICAL_INT16);
        return new Pairing(ValueForm.INTEGER, 2, true);
      case SerializedLogicalType.LOGICAL_INT8:
        requirePhysical(where, physical, SerializedLogicalType.PHYSICAL_INT8);
        return new Pairing(ValueForm.INTEGER, 1, true);
      case SerializedLogicalType.LOGICAL_UINT64:
        requirePhysical(where, physical, SerializedLogicalType.PHYSICAL_UINT64);
        return new Pairing(ValueForm.INTEGER, 8, false);
      case SerializedLogicalType.LOGICAL_UINT32:
        requirePhysical(where, physical, SerializedLogicalType.PHYSICAL_UINT32);
        return new Pairing(ValueForm.INTEGER, 4, false);
      case SerializedLogicalType.LOGICAL_UINT16:
        requirePhysical(where, physical, SerializedLogicalType.PHYSICAL_UINT16);
        return new Pairing(ValueForm.INTEGER, 2, false);
      case SerializedLogicalType.LOGICAL_UINT8:
        requirePhysical(where, physical, SerializedLogicalType.PHYSICAL_UINT8);
        return new Pairing(ValueForm.INTEGER, 1, false);
      case SerializedLogicalType.LOGICAL_DOUBLE:
        requirePhysical(where, physical, SerializedLogicalType.PHYSICAL_DOUBLE);
        return new Pairing(ValueForm.INTEGER, 8, true);
      case SerializedLogicalType.LOGICAL_FLOAT:
        requirePhysical(where, physical, SerializedLogicalType.PHYSICAL_FLOAT);
        return new Pairing(ValueForm.INTEGER, 4, true);
      case 34: // DATE decodes as INT32 day counts through the shared value vocabulary
        requirePhysical(where, physical, SerializedLogicalType.PHYSICAL_INT32);
        return new Pairing(ValueForm.INTEGER, 4, true);
      case SerializedLogicalType.LOGICAL_BOOL:
        requirePhysical(where, physical, SerializedLogicalType.PHYSICAL_BOOL);
        return new Pairing(ValueForm.BOOLEAN, 1, false);
      case SerializedLogicalType.LOGICAL_STRING:
        requirePhysical(where, physical, SerializedLogicalType.PHYSICAL_STRING);
        return new Pairing(ValueForm.STRING, 0, false);
      case 42: // INTERNAL_ID: on disk one eight-byte unsigned offset
        requirePhysical(where, physical, SerializedLogicalType.PHYSICAL_INTERNAL_ID);
        return new Pairing(ValueForm.INTERNAL_ID, 8, false);
      default:
        throw new UnsupportedFeatureException(
            support, where + ": no decodable value body for the logical/physical pairing");
    }
  }

  private static void requirePhysical(String where, int actual, int expected) {
    if (actual != expected) {
      throw new FormatException(
          where + ": physical type " + actual + " does not match the decodable body " + expected);
    }
  }

  /** Opens and validates the segment chain of one column chunk. */
  private static List<Segment> openSegments(
      String tableName,
      int columnId,
      String columnName,
      Pairing pairing,
      StorageMetadata.ColumnChunk chunk,
      PageFile file,
      ScanMetrics metrics) {
    List<Segment> segments = new ArrayList<>(chunk.segments().size());
    long startValue = 0;
    for (StorageMetadata.ColumnChunkData data : chunk.segments()) {
      String location = data.sourceLocation();
      if (data.numValues() < 0) {
        throw new FormatException(location + ": segment declares a negative value count");
      }
      boolean isStringBody = pairing.form() == ValueForm.STRING;
      boolean isByteBody = pairing.form() == ValueForm.BYTES;
      int decodeWidth = isStringBody ? 0 : pairing.valueWidth();
      Codec codec =
          isStringBody
              ? null
              : Codec.open(
                  data.metadata().compression().compressionCode(),
                  pairing.valueWidth(),
                  pairing.signed(),
                  data.metadata(),
                  location);
      Codec nullCodec = null;
      if (data.nullData() != null) {
        if (isByteBody) {
          throw new FormatException(location + ": dictionary data carries a null chunk");
        }
        nullCodec =
            Codec.open(
                data.nullData().compression().compressionCode(),
                1,
                false,
                data.nullData(),
                location);
      }
      segments.add(new Segment(data, startValue, codec, nullCodec, decodeWidth, file, metrics));
      startValue += data.numValues();
    }
    return segments;
  }

  /** The execution vector layout of this column. */
  VectorLayout layout() {
    return switch (form) {
      case INTEGER -> VectorLayout.fixedWidth(valueWidth, true);
      case BOOLEAN -> VectorLayout.booleanLayout(true);
      case STRING -> VectorLayout.utf8(true);
      case INTERNAL_ID -> VectorLayout.internalId();
      case BYTES -> throw new IllegalStateException("byte bodies have no execution layout");
    };
  }

  /** The row count this column covers. */
  long numRows() {
    return numRows;
  }

  ValueForm form() {
    return form;
  }

  /** The segments in value order, for segment-level zone-map walks. */
  List<Segment> segmentsView() {
    return segments;
  }

  /** The segment holding value {@code position}, or {@code null} past the last segment. */
  Segment segmentOf(long position) {
    for (Segment segment : segments) {
      if (position < segment.startValue + segment.numValues()) {
        return segment;
      }
    }
    return null;
  }

  private Segment requireSegment(long position) {
    Segment segment = segmentOf(position);
    if (segment == null) {
      throw new FormatException(
          tableName
              + " column "
              + columnName
              + ": position "
              + position
              + " leaves the "
              + numRows
              + "-value chunk");
    }
    return segment;
  }

  /** The declared page count of the segment chain, including null side-chunks. */
  long pageCount() {
    long pages = 0;
    for (Segment segment : segments) {
      pages += segment.pageCount();
    }
    return pages;
  }

  /** Whether the merged statistics prove no row of this column satisfies the predicate set. */
  boolean zoneMapProvesIrrelevant(ColumnPredicateSet predicates) {
    if (predicates.checkZoneMap(mergedMin(), mergedMax()).skipScan()) {
      return true;
    }
    return predicates.checkNullZoneMap(hasNullChunk(), nullConstantBit()).skipScan();
  }

  private boolean hasNullChunk() {
    for (Segment segment : segments) {
      if (segment.data().nullData() != null) {
        return true;
      }
    }
    return false;
  }

  /** The merged minimum of the value-body statistics, or {@code null} without usable stats. */
  Long mergedMin() {
    return mergedBound(true);
  }

  /** The merged maximum of the value-body statistics, or {@code null} without usable stats. */
  Long mergedMax() {
    return mergedBound(false);
  }

  private Long mergedBound(boolean min) {
    if (form == ValueForm.STRING || form == ValueForm.BYTES || segments.isEmpty()) {
      return null;
    }
    Long bound = null;
    for (Segment segment : segments) {
      Long value = segment.statisticBound(min, this);
      if (value == null) {
        return null;
      }
      bound = bound == null ? value : (min ? Math.min(bound, value) : Math.max(bound, value));
    }
    return bound;
  }

  /**
   * The merged null-statistics constant bit: {@code 0} when every segment guarantees no nulls,
   * {@code 1} when every segment is all null, {@code -1} when the column cannot prove either.
   */
  int nullConstantBit() {
    int proven = -2;
    for (Segment segment : segments) {
      int bit = segment.nullConstantBit();
      if (bit == -1) {
        return -1;
      }
      if (proven == -2) {
        proven = bit;
      } else if (proven != bit) {
        return -1;
      }
    }
    return proven == -2 ? -1 : proven;
  }

  /**
   * Decodes the values of ascending selected chunk positions into {@code output} at consecutive
   * rows starting {@code outputOffset}, including null markers. String columns decode through
   * {@link #scanStringPositions}. Positions must be ascending and inside the chunk.
   */
  void scanPositions(int[] positions, int count, ValueVector output, int outputOffset) {
    if (form == ValueForm.STRING) {
      throw new IllegalStateException("string columns decode through scanStringPositions");
    }
    int i = 0;
    while (i < count) {
      Segment segment = requireSegment(positions[i]);
      long offsetInSegment = positions[i] - segment.startValue;
      long valuesPerPage = segment.valuesPerPage();
      int runEnd = i + 1;
      while (runEnd < count
          && positions[runEnd] - segment.startValue < segment.numValues()
          && (positions[runEnd] - segment.startValue) / valuesPerPage
              == offsetInSegment / valuesPerPage) {
        runEnd++;
      }
      long first = offsetInSegment;
      int span = (int) (positions[runEnd - 1] - positions[i] + 1);
      long[] values = valueScratch(span);
      segment.decodeValues(first, span, values, 0);
      long[] nulls = nullScratch(span);
      boolean decodeNulls = segment.nullCodec != null;
      if (decodeNulls) {
        segment.decodeNulls(first, span, nulls, 0);
      }
      for (int run = 0; run < runEnd - i; run++) {
        int row = outputOffset + i + run;
        int valueIndex = (int) (positions[i + run] - positions[i]);
        boolean isNull = decodeNulls && nulls[valueIndex] != 0;
        if (isNull) {
          output.setNull(row);
          continue;
        }
        if (form != ValueForm.INTERNAL_ID) {
          output.setNonNull(row);
        }
        if (form == ValueForm.INTERNAL_ID) {
          output.setId(
              row,
              new io.github.semyonsinchenko.ladybug4j.common.compat.InternalId(
                  commonTableId, values[valueIndex]));
        } else if (form == ValueForm.INTEGER) {
          switch (valueWidth) {
            case 8 -> output.setLong(row, values[valueIndex]);
            case 4 -> output.setInt(row, (int) values[valueIndex]);
            case 2 -> output.setShort(row, (short) values[valueIndex]);
            default -> output.setByte(row, (byte) values[valueIndex]);
          }
        } else {
          output.setBoolean(row, values[valueIndex] != 0);
        }
      }
      i = runEnd;
    }
  }

  /**
   * Decodes the string values of ascending selected chunk positions into the UTF-8 {@code output}.
   * Dictionary offsets validate monotonic and inside the data buffer before any byte view is
   * published, and nulls stay null with empty views.
   */
  void scanStringPositions(int[] positions, int count, ValueVector output, int outputOffset) {
    if (form != ValueForm.STRING) {
      throw new IllegalStateException("scanStringPositions requires a string column");
    }
    if (count == 0) {
      return;
    }
    Segment segment = requireSegment(positions[0]);
    if (positions[count - 1] - segment.startValue >= segment.numValues()) {
      throw new FormatException(
          tableName + " column " + columnName + ": string run crosses the segment boundary");
    }

    long first = positions[0] - segment.startValue;
    int span = positions[count - 1] - positions[0] + 1;
    long[] nulls = null;
    boolean decodeNulls = segment.nullCodec != null;
    if (decodeNulls) {
      nulls = nullScratch(span);
      segment.decodeNulls(first, span, nulls, 0);
    }
    int[] nonNullPositions = new int[count];
    int nonNullCount = 0;
    for (int i = 0; i < count; i++) {
      if (!decodeNulls || nulls[positions[i] - positions[0]] == 0) {
        nonNullPositions[nonNullCount++] = positions[i];
      }
    }
    if (nonNullCount == 0) {
      for (int i = 0; i < count; i++) {
        int row = outputOffset + i;
        output.appendUtf8(row, EMPTY_SEGMENT, 0, 0);
        output.setNull(row);
      }
      return;
    }

    long[] indexes = new long[nonNullCount];
    dictionaryIndex.decodeSelected(nonNullPositions, nonNullCount, indexes, 0);
    long minIndex = Long.MAX_VALUE;
    long maxIndex = Long.MIN_VALUE;
    for (int i = 0; i < nonNullCount; i++) {
      if (indexes[i] < 0 || indexes[i] >= dictionaryOffset.numRows()) {
        throw new FormatException(
            dictionaryLocation
                + ": dictionary index "
                + indexes[i]
                + " is outside the offset table of "
                + dictionaryOffset.numRows()
                + " entries");
      }
      minIndex = Math.min(minIndex, indexes[i]);
      maxIndex = Math.max(maxIndex, indexes[i]);
    }
    // The offset table holds one entry per dictionary string; the last string's end offset is the
    // dictionary data length (native DictionaryChunk::getStringRange).
    boolean needTerminalOffset = maxIndex + 1 >= dictionaryOffset.numRows();
    long[] offsets = new long[(int) (maxIndex - minIndex + 2)];
    dictionaryOffset.decodeContiguous(minIndex, offsets.length - 1, offsets, 0);
    if (needTerminalOffset) {
      offsets[offsets.length - 1] = dictionaryData.numRows();
    } else {
      dictionaryOffset.decodeContiguous(maxIndex + 1, 1, offsets, offsets.length - 1);
    }
    validateOffsets(offsets, dictionaryData.numRows());

    long fromByte = offsets[0];
    long toByte = offsets[offsets.length - 1];
    int dataLength = (int) (toByte - fromByte);
    byte[] data = new byte[dataLength];
    dictionaryData.readBytes(fromByte, dataLength, data, 0);
    MemorySegment dataView = MemorySegment.ofArray(data);
    int nonNull = 0;
    for (int i = 0; i < count; i++) {
      int row = outputOffset + i;
      if (decodeNulls && nulls[positions[i] - positions[0]] != 0) {
        output.appendUtf8(row, EMPTY_SEGMENT, 0, 0);
        output.setNull(row);
        continue;
      }
      int index = (int) (indexes[nonNull++] - minIndex);
      int start = (int) (offsets[index] - fromByte);
      int end = (int) (offsets[index + 1] - fromByte);
      output.appendUtf8(row, dataView, start, end - start);
      output.setNonNull(row);
    }
  }

  /** Rejects non-monotonic or out-of-buffer dictionary offsets before any view is published. */
  private void validateOffsets(long[] offsets, long dataBytes) {
    int count = offsets.length;
    if (count == 0) {
      return;
    }
    long previous = -1;
    for (int i = 0; i < count; i++) {
      long offset = offsets[i];
      if (offset < 0 || offset > dataBytes) {
        throw new FormatException(
            dictionaryLocation
                + ": dictionary offset "
                + offset
                + " leaves the data buffer of "
                + dataBytes
                + " bytes");
      }
      if (offset < previous) {
        throw new FormatException(
            dictionaryLocation + ": dictionary offset " + offset + " decreases below " + previous);
      }
      previous = offset;
    }
  }

  /**
   * Decodes ascending selected positions that may exceed the inline int window (a CSR data group is
   * not bounded by {@code NODE_GROUP_SIZE}). Each contiguous same-page run is at most one page of
   * values, so the relative span stays an int.
   */
  void scanLongPositions(long[] positions, int count, ValueVector output, int outputOffset) {
    if (form == ValueForm.STRING) {
      throw new IllegalStateException("string columns decode through scanStringLongPositions");
    }
    int i = 0;
    while (i < count) {
      Segment segment = requireSegment(positions[i]);
      long offsetInSegment = positions[i] - segment.startValue;
      long valuesPerPage = segment.valuesPerPage();
      int runEnd = i + 1;
      while (runEnd < count
          && positions[runEnd] - segment.startValue < segment.numValues()
          && (positions[runEnd] - segment.startValue) / valuesPerPage
              == offsetInSegment / valuesPerPage) {
        runEnd++;
      }
      long first = offsetInSegment;
      int span = (int) (positions[runEnd - 1] - positions[i] + 1);
      long[] values = valueScratch(span);
      segment.decodeValues(first, span, values, 0);
      long[] nulls = nullScratch(span);
      boolean decodeNulls = segment.nullCodec != null;
      if (decodeNulls) {
        segment.decodeNulls(first, span, nulls, 0);
      }
      for (int run = 0; run < runEnd - i; run++) {
        int row = outputOffset + i + run;
        int valueIndex = (int) (positions[i + run] - positions[i]);
        boolean isNull = decodeNulls && nulls[valueIndex] != 0;
        if (isNull) {
          output.setNull(row);
          continue;
        }
        if (form != ValueForm.INTERNAL_ID) {
          output.setNonNull(row);
        }
        if (form == ValueForm.INTERNAL_ID) {
          output.setId(
              row,
              new io.github.semyonsinchenko.ladybug4j.common.compat.InternalId(
                  commonTableId, values[valueIndex]));
        } else if (form == ValueForm.INTEGER) {
          switch (valueWidth) {
            case 8 -> output.setLong(row, values[valueIndex]);
            case 4 -> output.setInt(row, (int) values[valueIndex]);
            case 2 -> output.setShort(row, (short) values[valueIndex]);
            default -> output.setByte(row, (byte) values[valueIndex]);
          }
        } else {
          output.setBoolean(row, values[valueIndex] != 0);
        }
      }
      i = runEnd;
    }
  }

  /** String long-base variant of {@link #scanStringPositions}. */
  void scanStringLongPositions(long[] positions, int count, ValueVector output, int outputOffset) {
    if (form != ValueForm.STRING) {
      throw new IllegalStateException("scanStringLongPositions requires a string column");
    }
    if (count == 0) {
      return;
    }
    Segment segment = requireSegment(positions[0]);
    if (positions[count - 1] - segment.startValue >= segment.numValues()) {
      throw new FormatException(
          tableName + " column " + columnName + ": string run crosses the segment boundary");
    }

    long first = positions[0] - segment.startValue;
    int span = (int) (positions[count - 1] - positions[0] + 1);
    long[] nulls = null;
    boolean decodeNulls = segment.nullCodec != null;
    if (decodeNulls) {
      nulls = nullScratch(span);
      segment.decodeNulls(first, span, nulls, 0);
    }
    long[] nonNullPositions = new long[count];
    int nonNullCount = 0;
    for (int i = 0; i < count; i++) {
      if (!decodeNulls || nulls[(int) (positions[i] - positions[0])] == 0) {
        nonNullPositions[nonNullCount++] = positions[i];
      }
    }
    if (nonNullCount == 0) {
      for (int i = 0; i < count; i++) {
        int row = outputOffset + i;
        output.appendUtf8(row, EMPTY_SEGMENT, 0, 0);
        output.setNull(row);
      }
      return;
    }

    long[] indexes = new long[nonNullCount];
    dictionaryIndex.decodeSelectedLong(nonNullPositions, nonNullCount, indexes, 0);
    long minIndex = Long.MAX_VALUE;
    long maxIndex = Long.MIN_VALUE;
    for (int i = 0; i < nonNullCount; i++) {
      if (indexes[i] < 0 || indexes[i] >= dictionaryOffset.numRows()) {
        throw new FormatException(
            dictionaryLocation + ": dictionary index " + indexes[i] + " leaves the offset table");
      }
      minIndex = Math.min(minIndex, indexes[i]);
      maxIndex = Math.max(maxIndex, indexes[i]);
    }
    boolean needTerminalOffset = maxIndex + 1 >= dictionaryOffset.numRows();
    long[] offsets = new long[(int) (maxIndex - minIndex + 2)];
    dictionaryOffset.decodeContiguous(minIndex, offsets.length - 1, offsets, 0);
    if (needTerminalOffset) {
      offsets[offsets.length - 1] = dictionaryData.numRows();
    } else {
      dictionaryOffset.decodeContiguous(maxIndex + 1, 1, offsets, offsets.length - 1);
    }
    validateOffsets(offsets, dictionaryData.numRows());
    long fromByte = offsets[0];
    long toByte = offsets[offsets.length - 1];
    int dataLength = (int) (toByte - fromByte);
    byte[] data = new byte[dataLength];
    dictionaryData.readBytes(fromByte, dataLength, data, 0);
    MemorySegment dataView = MemorySegment.ofArray(data);
    int nonNull = 0;
    for (int i = 0; i < count; i++) {
      int row = outputOffset + i;
      if (decodeNulls && nulls[(int) (positions[i] - positions[0])] != 0) {
        output.appendUtf8(row, EMPTY_SEGMENT, 0, 0);
        output.setNull(row);
        continue;
      }
      int index = (int) (indexes[nonNull++] - minIndex);
      int start = (int) (offsets[index] - fromByte);
      int end = (int) (offsets[index + 1] - fromByte);
      output.appendUtf8(row, dataView, start, end - start);
      output.setNonNull(row);
    }
  }

  /** Long-base variant of {@link #decodeSelected}. */
  void decodeSelectedLong(long[] positions, int count, long[] dst, int dstOffset) {
    int i = 0;
    while (i < count) {
      Segment segment = requireSegment(positions[i]);
      long offsetInSegment = positions[i] - segment.startValue;
      long valuesPerPage = segment.valuesPerPage();
      int runEnd = i + 1;
      while (runEnd < count
          && positions[runEnd] - segment.startValue < segment.numValues()
          && (positions[runEnd] - segment.startValue) / valuesPerPage
              == offsetInSegment / valuesPerPage) {
        runEnd++;
      }
      long first = offsetInSegment;
      int span = (int) (positions[runEnd - 1] - positions[i] + 1);
      long[] scratch = valueScratch(span);
      segment.decodeValues(first, span, scratch, 0);
      for (int run = 0; run < runEnd - i; run++) {
        dst[dstOffset + i + run] = scratch[(int) (positions[i + run] - positions[i])];
      }
      i = runEnd;
    }
  }

  /** Decodes the values of ascending selected positions into {@code dst[dstOffset..]}. */
  void decodeSelected(int[] positions, int count, long[] dst, int dstOffset) {
    int i = 0;
    while (i < count) {
      Segment segment = requireSegment(positions[i]);
      long offsetInSegment = positions[i] - segment.startValue;
      long valuesPerPage = segment.valuesPerPage();
      int runEnd = i + 1;
      while (runEnd < count
          && positions[runEnd] - segment.startValue < segment.numValues()
          && (positions[runEnd] - segment.startValue) / valuesPerPage
              == offsetInSegment / valuesPerPage) {
        runEnd++;
      }
      long first = offsetInSegment;
      int span = (int) (positions[runEnd - 1] - positions[i] + 1);
      long[] scratch = valueScratch(span);
      segment.decodeValues(first, span, scratch, 0);
      for (int run = 0; run < runEnd - i; run++) {
        dst[dstOffset + i + run] = scratch[(int) (positions[i + run] - positions[i])];
      }
      i = runEnd;
    }
  }

  /** Decodes {@code count} contiguous values starting at absolute position {@code first}. */
  void decodeContiguous(long first, int count, long[] dst, int dstOffset) {
    long position = first;
    int decoded = 0;
    while (decoded < count) {
      Segment segment = requireSegment(position);
      long offsetInSegment = position - segment.startValue;
      long inSegment = Math.min(segment.numValues() - offsetInSegment, (long) count - decoded);
      long valuesPerPage = segment.valuesPerPage();
      long inPage = Math.min(inSegment, valuesPerPage - offsetInSegment % valuesPerPage);
      int step = (int) inPage;
      segment.decodeValues(offsetInSegment, step, dst, dstOffset + decoded);
      position += step;
      decoded += step;
    }
  }

  /** Reads {@code length} dictionary bytes starting at byte position {@code from}. */
  void readBytes(long from, int length, byte[] dst, int dstOffset) {
    if (form != ValueForm.BYTES) {
      throw new IllegalStateException("readBytes requires a byte body");
    }
    if (length == 0) {
      return;
    }
    long position = from;
    int filled = 0;
    while (filled < length) {
      Segment segment = requireSegment(position);
      long offsetInSegment = position - segment.startValue;
      long inSegment = Math.min(segment.numValues() - offsetInSegment, (long) length - filled);
      long valuesPerPage = segment.valuesPerPage();
      int step = (int) Math.min(inSegment, valuesPerPage - offsetInSegment % valuesPerPage);
      int pageIdx =
          segment.data.metadata().pageRange().startPageIdx()
              + (int) (offsetInSegment / valuesPerPage);
      try (PageFile.Lease lease = file.leasePage(pageIdx)) {
        byte[] page = lease.readPage(0);
        metrics.recordPageRead();
        metrics.recordBytesRead(SystemConfig.PAGE_SIZE);
        System.arraycopy(
            page, (int) (offsetInSegment % valuesPerPage), dst, dstOffset + filled, step);
        metrics.recordBytesCopied(CopyReason.DECODE, step);
        metrics.recordValuesDecoded(step);
      }
      position += step;
      filled += step;
    }
  }

  private long[] valueScratch(int span) {
    if (valueScratch == null || valueScratch.length < span) {
      valueScratch = new long[Math.max(span, 2048)];
    }
    return valueScratch;
  }

  private long[] nullScratch(int span) {
    if (nullScratch == null || nullScratch.length < span) {
      nullScratch = new long[Math.max(span, 2048)];
    }
    return nullScratch;
  }

  /**
   * One segment of a column chunk: metadata, resolved codecs, and its position in the value domain.
   * Segment reads lease exactly one page at a time and never outlive the call.
   */
  static final class Segment {
    private final StorageMetadata.ColumnChunkData data;
    private final long startValue;
    private final Codec codec;
    private final Codec nullCodec;
    private final int decodeWidth;
    private final PageFile file;
    private final ScanMetrics metrics;

    private Segment(
        StorageMetadata.ColumnChunkData data,
        long startValue,
        Codec codec,
        Codec nullCodec,
        int decodeWidth,
        PageFile file,
        ScanMetrics metrics) {
      this.data = data;
      this.startValue = startValue;
      this.codec = codec;
      this.nullCodec = nullCodec;
      this.decodeWidth = decodeWidth;
      this.file = file;
      this.metrics = metrics;
    }

    long numValues() {
      return data.numValues();
    }

    /** The first value position of this segment inside the column's value domain. */
    long startValue() {
      return startValue;
    }

    StorageMetadata.ColumnChunkData data() {
      return data;
    }

    /** Values fully held by one page of the main codec; constant segments report max. */
    long valuesPerPage() {
      if (codec == null) {
        return Long.MAX_VALUE;
      }
      return codec.numValuesPerPage(SystemConfig.PAGE_SIZE);
    }

    /** The narrowed statistics bound of the segment's value body. */
    Long statisticBound(boolean min, Column owner) {
      if (owner.form != ValueForm.INTEGER) {
        return null;
      }
      Int128 value =
          min ? data.metadata().compression().min() : data.metadata().compression().max();
      return Codecs.narrow(value, owner.signed);
    }

    /** The declared page count of this segment including its null side-chunk. */
    long pageCount() {
      long pages = 0;
      if (codec != null && codec.code() != Codecs.CONSTANT) {
        pages += data.metadata().pageRange().numPages();
      }
      if (data.nullData() != null
          && data.nullData().compression().compressionCode() != Codecs.CONSTANT) {
        pages += data.nullData().pageRange().numPages();
      }
      return pages;
    }

    /** Whether this segment's statistics prove the predicate set matches none of its rows. */
    boolean skippableBy(ColumnPredicateSet predicates, Column owner) {
      if (predicates
          .checkZoneMap(statisticBound(true, owner), statisticBound(false, owner))
          .skipScan()) {
        return true;
      }
      int nullBit = nullConstantBit();
      boolean hasNullChunk = data.nullData() != null;
      return predicates.checkNullZoneMap(hasNullChunk, hasNullChunk ? nullBit : -1).skipScan();
    }

    /** The constant null bit of the null side-chunk, or {@code -1} when not provable. */
    int nullConstantBit() {
      if (data.nullData() == null) {
        return 0;
      }
      if (data.nullData().compression().compressionCode() != Codecs.CONSTANT) {
        return -1;
      }
      return (int) (Codecs.narrow(data.nullData().compression().min(), false) & 1);
    }

    /** Decodes {@code span} values starting {@code first} within this segment into {@code dst}. */
    void decodeValues(long first, int span, long[] dst, int dstOffset) {
      long position = first;
      int decoded = 0;
      while (decoded < span) {
        long valuesPerPage = valuesPerPage();
        if (valuesPerPage == Long.MAX_VALUE) {
          // Zero-page constant (or string) body: fill without touching a page.
          codec.decodePage(null, 0, span - decoded, dst, dstOffset + decoded);
          metrics.recordValuesDecoded(span - decoded);
          metrics.recordBytesDecompressed((long) (span - decoded) * decodeWidth);
          return;
        }
        int offsetInPage = (int) (position % valuesPerPage);
        int inPage = (int) Math.min(valuesPerPage - offsetInPage, span - decoded);
        int pageIdx = data.metadata().pageRange().startPageIdx() + (int) (position / valuesPerPage);
        byte[] page = readPage(pageIdx);
        codec.decodePage(page, offsetInPage, inPage, dst, dstOffset + decoded);
        metrics.recordValuesDecoded(inPage);
        if (codec.code() == Codecs.UNCOMPRESSED) {
          metrics.recordBytesCopied(CopyReason.DECODE, (long) inPage * decodeWidth);
        } else {
          metrics.recordBytesDecompressed((long) inPage * decodeWidth);
        }
        position += inPage;
        decoded += inPage;
      }
    }

    /** Decodes {@code span} null markers starting {@code first} into {@code dst} (1 = null). */
    void decodeNulls(long first, int span, long[] dst, int dstOffset) {
      long position = first;
      int decoded = 0;
      while (decoded < span) {
        long valuesPerPage = nullCodec.numValuesPerPage(SystemConfig.PAGE_SIZE);
        int offsetInPage = (int) (position % valuesPerPage);
        int inPage = (int) Math.min(valuesPerPage - offsetInPage, span - decoded);
        if (nullCodec.code() == Codecs.CONSTANT) {
          nullCodec.decodePage(null, 0, inPage, dst, dstOffset + decoded);
          metrics.recordBytesDecompressed(inPage);
        } else {
          int pageIdx =
              data.nullData().pageRange().startPageIdx() + (int) (position / valuesPerPage);
          byte[] page = readPage(pageIdx);
          nullCodec.decodePage(page, offsetInPage, inPage, dst, dstOffset + decoded);
          metrics.recordBytesDecompressed(inPage);
        }
        position += inPage;
        decoded += inPage;
      }
    }

    private byte[] readPage(int pageIdx) {
      try (PageFile.Lease lease = file.leasePage(pageIdx)) {
        byte[] page = lease.readPage(0);
        metrics.recordPageRead();
        metrics.recordBytesRead(SystemConfig.PAGE_SIZE);
        return page;
      }
    }
  }
}
