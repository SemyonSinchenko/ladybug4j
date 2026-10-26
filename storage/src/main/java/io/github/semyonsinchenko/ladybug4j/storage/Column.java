package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.SerializedLogicalType;
import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.vector.Validity;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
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
 * logical/physical pairings and unsupported codecs fail before side effects. Fixed-width, boolean,
 * and internal-ID columns decode each contiguous run straight from pinned page memory into the
 * output vector's buffers at their physical width, and null side-chunks invert into the output
 * validity a word at a time. String columns decode the dictionary index and offset sub-chunks into
 * reusable native scratch and copy each referenced value's bytes from pinned pages into the output
 * exactly once; they never materialize Java strings.
 *
 * <p>Lifetime: one open scan ({@code WORKER_LOCAL}); the column borrows the scan state's page
 * frames and decode scratch and holds a page pin only for one decoded run.
 */
final class Column {

  /** The execution value form of one column body. */
  enum ValueForm {
    /** Integers and floating bit patterns at their physical width. */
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
  private final PageFrames frames;
  private final DecodeScratch scratch;
  private final ScanMetrics metrics;
  private final List<Segment> segments;
  private final Segment[] segmentArray;
  private final long numRows;
  private final String dictionaryLocation;
  private final long commonTableId;
  private final Column dictionaryIndex;
  private final Column dictionaryOffset;
  private final Column dictionaryData;
  private int lastSegment;

  /**
   * A string morsel decodes its referenced dictionary offsets as one window when the index span is
   * at most this many times its non-null row count; sparser morsels read each row's offset pair.
   */
  private static final int STRING_DENSE_SPAN_FACTOR = 4;

  private Column(
      String tableName,
      int columnId,
      String columnName,
      ValueForm form,
      int valueWidth,
      boolean signed,
      PageFrames frames,
      DecodeScratch scratch,
      ScanMetrics metrics,
      List<Segment> segments,
      long numRows,
      String dictionaryLocation,
      long commonTableId,
      Column dictionaryIndex,
      Column dictionaryOffset,
      Column dictionaryData) {
    this.tableName = tableName;
    this.columnId = columnId;
    this.columnName = columnName;
    this.form = form;
    this.valueWidth = valueWidth;
    this.signed = signed;
    this.frames = frames;
    this.scratch = scratch;
    this.metrics = metrics;
    this.segments = segments;
    this.segmentArray = segments.toArray(new Segment[0]);
    this.numRows = numRows;
    this.dictionaryLocation = dictionaryLocation;
    this.commonTableId = commonTableId;
    this.dictionaryIndex = dictionaryIndex;
    this.dictionaryOffset = dictionaryOffset;
    this.dictionaryData = dictionaryData;
  }

  /**
   * Opens one column chunk of a chunked group, resolving every segment codec and rejecting
   * undecodable logical/physical pairings before any page is read. {@code expectedRows} is the row
   * count the segment chain must cover exactly (the chunked group's rows for body columns; the
   * sub-chunk's own total for dictionary sub-chunks). String columns open their three dictionary
   * sub-chunks eagerly with the same checks and need {@code scratch}; other columns may pass {@code
   * null}.
   */
  static Column open(
      String tableName,
      int columnId,
      String columnName,
      LogicalTypeFrame type,
      StorageMetadata.ColumnChunk chunk,
      PageFrames frames,
      DecodeScratch scratch,
      long expectedRows,
      ScanMetrics metrics) {
    return open(
        tableName,
        columnId,
        columnName,
        type,
        chunk,
        frames,
        scratch,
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
      PageFrames frames,
      DecodeScratch scratch,
      long expectedRows,
      ScanMetrics metrics,
      SupportEntry support) {
    Pairing pairing = pairing(tableName, columnId, columnName, type, support);
    List<Segment> segments =
        openSegments(tableName, columnId, columnName, pairing, chunk, frames, metrics);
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
      if (scratch == null) {
        throw new IllegalArgumentException("string columns need decode scratch");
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
              frames,
              metrics,
              support,
              false);
      dictionaryOffset =
          openSingle(
              tableName,
              columnId,
              columnName + "$dictOffset",
              strings.dictionaryOffsetChunk(),
              frames,
              metrics,
              support,
              false);
      dictionaryData =
          openSingle(
              tableName,
              columnId,
              columnName + "$dictData",
              strings.dictionaryDataChunk(),
              frames,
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
        frames,
        scratch,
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
      PageFrames frames,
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
        openSegments(tableName, columnId, columnName, pairing, chunk, frames, metrics);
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
        frames,
        null,
        metrics,
        segments,
        total,
        null,
        commonTableId,
        null,
        null,
        null);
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
      PageFrames frames,
      ScanMetrics metrics,
      SupportEntry support,
      boolean byteBody) {
    Pairing pairing = pairing(tableName, columnId, columnName, segmentData.dataType(), support);
    ValueForm form = byteBody ? ValueForm.BYTES : pairing.form();
    int compressionCode = segmentData.metadata().compression().compressionCode();
    // Native DictionaryChunk always writes its data body uncompressed; bytes are copied raw.
    if (byteBody && compressionCode != Codecs.UNCOMPRESSED) {
      throw new FormatException(
          segmentData.sourceLocation()
              + ": dictionary data body uses "
              + Codecs.name(compressionCode)
              + " but must be uncompressed");
    }
    Segment segment =
        new Segment(
            segmentData,
            0,
            Codec.open(
                compressionCode,
                pairing.valueWidth(),
                pairing.signed(),
                segmentData.metadata(),
                segmentData.sourceLocation()),
            null,
            pairing.valueWidth(),
            frames,
            metrics);
    return new Column(
        tableName,
        columnId,
        columnName,
        form,
        pairing.valueWidth(),
        pairing.signed(),
        frames,
        null,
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
    switch (logical) {
      case SerializedLogicalType.LOGICAL_INT64:
        requirePhysical(
            tableName, columnId, columnName, type, physical, SerializedLogicalType.PHYSICAL_INT64);
        return new Pairing(ValueForm.INTEGER, 8, true);
      case SerializedLogicalType.LOGICAL_INT32:
        requirePhysical(
            tableName, columnId, columnName, type, physical, SerializedLogicalType.PHYSICAL_INT32);
        return new Pairing(ValueForm.INTEGER, 4, true);
      case SerializedLogicalType.LOGICAL_INT16:
        requirePhysical(
            tableName, columnId, columnName, type, physical, SerializedLogicalType.PHYSICAL_INT16);
        return new Pairing(ValueForm.INTEGER, 2, true);
      case SerializedLogicalType.LOGICAL_INT8:
        requirePhysical(
            tableName, columnId, columnName, type, physical, SerializedLogicalType.PHYSICAL_INT8);
        return new Pairing(ValueForm.INTEGER, 1, true);
      case SerializedLogicalType.LOGICAL_UINT64:
        requirePhysical(
            tableName, columnId, columnName, type, physical, SerializedLogicalType.PHYSICAL_UINT64);
        return new Pairing(ValueForm.INTEGER, 8, false);
      case SerializedLogicalType.LOGICAL_UINT32:
        requirePhysical(
            tableName, columnId, columnName, type, physical, SerializedLogicalType.PHYSICAL_UINT32);
        return new Pairing(ValueForm.INTEGER, 4, false);
      case SerializedLogicalType.LOGICAL_UINT16:
        requirePhysical(
            tableName, columnId, columnName, type, physical, SerializedLogicalType.PHYSICAL_UINT16);
        return new Pairing(ValueForm.INTEGER, 2, false);
      case SerializedLogicalType.LOGICAL_UINT8:
        requirePhysical(
            tableName, columnId, columnName, type, physical, SerializedLogicalType.PHYSICAL_UINT8);
        return new Pairing(ValueForm.INTEGER, 1, false);
      case SerializedLogicalType.LOGICAL_DOUBLE:
        requirePhysical(
            tableName, columnId, columnName, type, physical, SerializedLogicalType.PHYSICAL_DOUBLE);
        return new Pairing(ValueForm.INTEGER, 8, true);
      case SerializedLogicalType.LOGICAL_FLOAT:
        requirePhysical(
            tableName, columnId, columnName, type, physical, SerializedLogicalType.PHYSICAL_FLOAT);
        return new Pairing(ValueForm.INTEGER, 4, true);
      case 34: // DATE decodes as INT32 day counts through the shared value vocabulary
        requirePhysical(
            tableName, columnId, columnName, type, physical, SerializedLogicalType.PHYSICAL_INT32);
        return new Pairing(ValueForm.INTEGER, 4, true);
      case SerializedLogicalType.LOGICAL_BOOL:
        requirePhysical(
            tableName, columnId, columnName, type, physical, SerializedLogicalType.PHYSICAL_BOOL);
        return new Pairing(ValueForm.BOOLEAN, 1, false);
      case SerializedLogicalType.LOGICAL_STRING:
        requirePhysical(
            tableName, columnId, columnName, type, physical, SerializedLogicalType.PHYSICAL_STRING);
        return new Pairing(ValueForm.STRING, 0, false);
      case 42: // INTERNAL_ID: on disk one eight-byte unsigned offset
        requirePhysical(
            tableName,
            columnId,
            columnName,
            type,
            physical,
            SerializedLogicalType.PHYSICAL_INTERNAL_ID);
        return new Pairing(ValueForm.INTERNAL_ID, 8, false);
      default:
        throw new UnsupportedFeatureException(
            support,
            where(tableName, columnId, columnName, type)
                + ": no decodable value body for the logical/physical pairing");
    }
  }

  private static void requirePhysical(
      String tableName,
      int columnId,
      String columnName,
      LogicalTypeFrame type,
      int actual,
      int expected) {
    if (actual != expected) {
      throw new FormatException(
          where(tableName, columnId, columnName, type)
              + ": physical type "
              + actual
              + " does not match the decodable body "
              + expected);
    }
  }

  /** The diagnostic location of one column; built only on failure paths. */
  private static String where(
      String tableName, int columnId, String columnName, LogicalTypeFrame type) {
    return tableName + " column " + columnName + " (id " + columnId + ", " + type + ")";
  }

  /** Opens and validates the segment chain of one column chunk. */
  private static List<Segment> openSegments(
      String tableName,
      int columnId,
      String columnName,
      Pairing pairing,
      StorageMetadata.ColumnChunk chunk,
      PageFrames frames,
      ScanMetrics metrics) {
    List<Segment> segments = new ArrayList<>(chunk.segments().size());
    long startValue = 0;
    for (StorageMetadata.ColumnChunkData data : chunk.segments()) {
      String location = data.sourceLocation();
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
      segments.add(new Segment(data, startValue, codec, nullCodec, decodeWidth, frames, metrics));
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

  /** The segment holding value {@code position}; the last hit is cached for run decoding. */
  private Segment requireSegment(long position) {
    if (segmentArray.length > 0) {
      Segment cached = segmentArray[lastSegment];
      if (position >= cached.startValue && position < cached.endValue) {
        return cached;
      }
      for (int i = 0; i < segmentArray.length; i++) {
        Segment segment = segmentArray[i];
        if (position >= segment.startValue && position < segment.endValue) {
          lastSegment = i;
          return segment;
        }
      }
    }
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

  /**
   * Decodes the values of ascending selected chunk positions into output rows {@code [0, count)} of
   * {@code output}, compacted: output row {@code i} holds position {@code positions[i]}. Maximal
   * runs of consecutive positions decode as one run straight into the vector's buffers.
   */
  void scan(int[] positions, int count, ValueVector output) {
    if (form == ValueForm.STRING) {
      scanStrings(positions, null, count, output);
      return;
    }
    VectorView out = openOutput(output, count);
    int i = 0;
    while (i < count) {
      int runEnd = i + 1;
      while (runEnd < count && positions[runEnd] == positions[runEnd - 1] + 1) {
        runEnd++;
      }
      decodeRun(out, i, positions[i], runEnd - i);
      i = runEnd;
    }
  }

  /** {@link #scan(int[], int, ValueVector)} over CSR data rows, which may exceed the int range. */
  void scan(long[] positions, int count, ValueVector output) {
    if (form == ValueForm.STRING) {
      scanStrings(null, positions, count, output);
      return;
    }
    VectorView out = openOutput(output, count);
    int i = 0;
    while (i < count) {
      int runEnd = i + 1;
      while (runEnd < count && positions[runEnd] == positions[runEnd - 1] + 1) {
        runEnd++;
      }
      decodeRun(out, i, positions[i], runEnd - i);
      i = runEnd;
    }
  }

  /**
   * The write view over output rows {@code [0, count)}, with those rows' validity marked valid
   * first; null side-chunks then clear the null bits run by run.
   */
  private static VectorView openOutput(ValueVector output, int count) {
    VectorView out = output.openWriteView(0, count);
    if (out.layout().nullable()) {
      out.fillAllValid();
    }
    return out;
  }

  /**
   * Decodes the contiguous positions {@code [first, first + count)} into view rows {@code [outRow,
   * outRow + count)}: values at the view's physical width (bits for booleans, the offset component
   * plus the common table id for internal IDs) and, for nullable layouts, inverted null bits.
   */
  void decodeRun(VectorView out, int outRow, long first, int count) {
    long position = first;
    int row = outRow;
    int remaining = count;
    boolean nullable = out.layout().nullable();
    while (remaining > 0) {
      Segment segment = requireSegment(position);
      long inSegment = position - segment.startValue;
      int step = (int) Math.min(remaining, segment.endValue - position);
      long bufferRow = (long) out.base() + row;
      switch (form) {
        case INTEGER ->
            segment.decodeValues(
                inSegment, step, out.data(), bufferRow * valueWidth, valueWidth, false);
        case BOOLEAN -> segment.decodeBooleans(inSegment, step, out.data(), bufferRow);
        case INTERNAL_ID -> {
          segment.decodeValues(inSegment, step, out.idOffsets(), bufferRow << 3, 8, false);
          fillTableIds(out.tableIds(), bufferRow, step);
        }
        default -> throw new IllegalStateException(form + " bodies do not decode into vectors");
      }
      if (nullable) {
        writeValidity(segment, out, bufferRow, inSegment, step);
      }
      position += step;
      row += step;
      remaining -= step;
    }
  }

  /** Writes the validity of {@code count} rows of one segment run; null-free runs fill valid. */
  private static void writeValidity(
      Segment segment, VectorView out, long bufferRow, long inSegment, int count) {
    if (segment.nullCodec == null) {
      Validity.fillRange(out.validity(), bufferRow, bufferRow + count, true);
    } else if (segment.decodeNulls(inSegment, count, out.validity(), bufferRow)) {
      out.declareMayHaveNulls();
    }
  }

  private void fillTableIds(MemorySegment tableIds, long bufferRow, int count) {
    long end = (bufferRow + count) << 3;
    for (long at = bufferRow << 3; at < end; at += 8) {
      tableIds.set(Codecs.LE_LONG, at, commonTableId);
    }
  }

  /**
   * Decodes the contiguous values {@code [first, first + count)} into decode scratch {@code dst} at
   * {@code dstByteOffset}, {@code dstWidth} bytes per value; nulls are not decoded. For CSR header
   * windows and dictionary indexes and offsets; the bytes are counted as scratch decode.
   */
  void decodeTo(long first, int count, MemorySegment dst, long dstByteOffset, int dstWidth) {
    decodeContiguous(first, count, dst, dstByteOffset, dstWidth, true);
  }

  /**
   * Decodes the contiguous values {@code [first, first + count)} into an execution buffer {@code
   * dst} at {@code dstByteOffset} without nulls, counted as a decode copy or decompression; for the
   * CSR neighbor-ID buffer, which the expansion writes directly.
   */
  void decodeValuesInto(
      long first, int count, MemorySegment dst, long dstByteOffset, int dstWidth) {
    decodeContiguous(first, count, dst, dstByteOffset, dstWidth, false);
  }

  private void decodeContiguous(
      long first,
      int count,
      MemorySegment dst,
      long dstByteOffset,
      int dstWidth,
      boolean toScratch) {
    long position = first;
    long at = dstByteOffset;
    int remaining = count;
    while (remaining > 0) {
      Segment segment = requireSegment(position);
      int step = (int) Math.min(remaining, segment.endValue - position);
      segment.decodeValues(position - segment.startValue, step, dst, at, dstWidth, toScratch);
      position += step;
      at += (long) step * dstWidth;
      remaining -= step;
    }
  }

  /**
   * The single value at {@code position}, extended by its stored type's signedness; for open-time
   * checks, sparse header reads, and scattered dictionary offsets.
   */
  long valueAt(long position) {
    Segment segment = requireSegment(position);
    return segment.decodeOne(position - segment.startValue);
  }

  /**
   * Decodes the string values of ascending selected positions (exactly one of {@code intPositions}
   * and {@code longPositions} is non-null) into output rows {@code [0, count)}. The referenced
   * dictionary offsets are validated monotonic and inside the data buffer before any byte is
   * copied; each non-null value's bytes are then copied from pinned pages into the output's UTF-8
   * data exactly once, and nulls stay null with empty values.
   */
  private void scanStrings(
      int[] intPositions, long[] longPositions, int count, ValueVector output) {
    if (count == 0) {
      return;
    }
    long firstPosition = intPositions != null ? intPositions[0] : longPositions[0];
    long lastPosition = intPositions != null ? intPositions[count - 1] : longPositions[count - 1];
    Segment segment = requireSegment(firstPosition);
    if (lastPosition >= segment.endValue) {
      throw new FormatException(
          tableName + " column " + columnName + ": string run crosses the segment boundary");
    }
    VectorView out = openOutput(output, count);
    MemorySegment indexes = scratch.segment(DecodeScratch.DICTIONARY_INDEXES, (long) count * 8);
    int i = 0;
    while (i < count) {
      int runEnd = i + 1;
      if (intPositions != null) {
        while (runEnd < count && intPositions[runEnd] == intPositions[runEnd - 1] + 1) {
          runEnd++;
        }
      } else {
        while (runEnd < count && longPositions[runEnd] == longPositions[runEnd - 1] + 1) {
          runEnd++;
        }
      }
      long first = intPositions != null ? intPositions[i] : longPositions[i];
      int run = runEnd - i;
      writeValidity(segment, out, (long) out.base() + i, first - segment.startValue, run);
      dictionaryIndex.decodeTo(first, run, indexes, (long) i * 8, 8);
      i = runEnd;
    }
    copyStrings(out, indexes, count, output);
  }

  /**
   * Resolves each non-null row's dictionary byte range, validated before any byte is copied, then
   * copies every non-null value's bytes once. A referenced index span that is dense relative to the
   * row count decodes its offsets as one contiguous window; a sparse span decodes only each row's
   * own offset pair, so the cost follows the morsel, not the dictionary size.
   */
  private void copyStrings(VectorView out, MemorySegment indexes, int count, ValueVector output) {
    MemorySegment validity = out.validity();
    long validityBase = out.base();
    long offsetRows = dictionaryOffset.numRows();
    long minIndex = Long.MAX_VALUE;
    long maxIndex = -1;
    int validRows = 0;
    for (int row = 0; row < count; row++) {
      if (!Validity.isValid(validity, validityBase + row)) {
        continue;
      }
      long index = indexes.get(Codecs.LE_LONG, (long) row * 8);
      if (index < 0 || index >= offsetRows) {
        throw new FormatException(
            dictionaryLocation
                + ": dictionary index "
                + index
                + " is outside the offset table of "
                + offsetRows
                + " entries");
      }
      minIndex = Math.min(minIndex, index);
      maxIndex = Math.max(maxIndex, index);
      validRows++;
    }
    // Per-row [start, end) byte ranges, two slots per row.
    MemorySegment ranges = scratch.segment(DecodeScratch.DICTIONARY_RANGES, (long) count * 16);
    if (maxIndex >= 0) {
      long span = maxIndex - minIndex + 2;
      if (span <= (long) STRING_DENSE_SPAN_FACTOR * validRows) {
        resolveDenseRanges(indexes, validity, validityBase, count, minIndex, maxIndex, ranges);
      } else {
        resolveSparseRanges(indexes, validity, validityBase, count, ranges);
      }
    }
    long totalBytes = 0;
    for (int row = 0; row < count; row++) {
      if (Validity.isValid(validity, validityBase + row)) {
        long slot = (long) row * 16;
        long length = ranges.get(Codecs.LE_LONG, slot + 8) - ranges.get(Codecs.LE_LONG, slot);
        totalBytes = MemorySizes.checkedAdd(totalBytes, length);
      }
    }
    long cursor = output.reserveUtf8(0, totalBytes);
    // Reserve may have grown the data region, so the write view is taken after it.
    VectorView write = output.openWriteView(0, count);
    MemorySegment data = write.data();
    MemorySegment endOffsets = write.offsets();
    long offsetBase = write.base();
    for (int row = 0; row < count; row++) {
      if (Validity.isValid(validity, validityBase + row)) {
        long slot = (long) row * 16;
        long start = ranges.get(Codecs.LE_LONG, slot);
        long length = ranges.get(Codecs.LE_LONG, slot + 8) - start;
        dictionaryData.copyBytes(start, length, data, cursor);
        cursor += length;
      }
      endOffsets.set(Codecs.LE_INT, (offsetBase + row + 1) << 2, (int) cursor);
    }
    output.commitUtf8(0, count);
  }

  /**
   * Decodes the offsets of indexes {@code [minIndex, maxIndex + 1]} as one window, validates the
   * window monotonic and inside the data buffer, and writes each non-null row's byte range.
   */
  private void resolveDenseRanges(
      MemorySegment indexes,
      MemorySegment validity,
      long validityBase,
      int count,
      long minIndex,
      long maxIndex,
      MemorySegment ranges) {
    long offsetRows = dictionaryOffset.numRows();
    long dataBytes = dictionaryData.numRows();
    // The offset table holds one start offset per dictionary string; the last string's end is the
    // dictionary data length (native DictionaryChunk::getStringRange).
    int span = Math.toIntExact(maxIndex - minIndex + 2);
    MemorySegment offsets = scratch.segment(DecodeScratch.DICTIONARY_OFFSETS, (long) span * 8);
    dictionaryOffset.decodeTo(minIndex, span - 1, offsets, 0, 8);
    if (maxIndex + 1 >= offsetRows) {
      offsets.set(Codecs.LE_LONG, (long) (span - 1) * 8, dataBytes);
    } else {
      dictionaryOffset.decodeTo(maxIndex + 1, 1, offsets, (long) (span - 1) * 8, 8);
    }
    validateOffsets(offsets, span, dataBytes);
    for (int row = 0; row < count; row++) {
      if (Validity.isValid(validity, validityBase + row)) {
        long slot = (indexes.get(Codecs.LE_LONG, (long) row * 8) - minIndex) * 8;
        ranges.set(Codecs.LE_LONG, (long) row * 16, offsets.get(Codecs.LE_LONG, slot));
        ranges.set(Codecs.LE_LONG, (long) row * 16 + 8, offsets.get(Codecs.LE_LONG, slot + 8));
      }
    }
  }

  /**
   * Reads each non-null row's own offset pair from pinned pages and validates it inside the data
   * buffer with a non-negative length, for morsels whose referenced indexes are scattered.
   */
  private void resolveSparseRanges(
      MemorySegment indexes,
      MemorySegment validity,
      long validityBase,
      int count,
      MemorySegment ranges) {
    long offsetRows = dictionaryOffset.numRows();
    long dataBytes = dictionaryData.numRows();
    for (int row = 0; row < count; row++) {
      if (!Validity.isValid(validity, validityBase + row)) {
        continue;
      }
      long index = indexes.get(Codecs.LE_LONG, (long) row * 8);
      long start = dictionaryOffset.valueAt(index);
      long end = index + 1 >= offsetRows ? dataBytes : dictionaryOffset.valueAt(index + 1);
      if (start < 0 || end > dataBytes || end < start) {
        throw new FormatException(
            dictionaryLocation
                + ": dictionary string "
                + index
                + " spans offsets ["
                + start
                + ", "
                + end
                + ") outside the data buffer of "
                + dataBytes
                + " bytes");
      }
      ranges.set(Codecs.LE_LONG, (long) row * 16, start);
      ranges.set(Codecs.LE_LONG, (long) row * 16 + 8, end);
      metrics.recordBytesDecodedToScratch(16);
    }
  }

  /** Rejects non-monotonic or out-of-buffer dictionary offsets before any byte is copied. */
  private void validateOffsets(MemorySegment offsets, int count, long dataBytes) {
    long previous = -1;
    for (int i = 0; i < count; i++) {
      long offset = offsets.get(Codecs.LE_LONG, (long) i * 8);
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
   * Copies {@code length} dictionary bytes starting at byte position {@code from} from pinned pages
   * into {@code dst} at {@code dstOffset}; one bounded copy per page touched.
   */
  void copyBytes(long from, long length, MemorySegment dst, long dstOffset) {
    if (form != ValueForm.BYTES) {
      throw new IllegalStateException("copyBytes requires a byte body");
    }
    long position = from;
    long copied = 0;
    while (copied < length) {
      Segment segment = requireSegment(position);
      long offsetInSegment = position - segment.startValue;
      long valuesPerPage = segment.valuesPerPage();
      long inSegment = Math.min(segment.endValue - position, length - copied);
      int step = (int) Math.min(inSegment, valuesPerPage - offsetInSegment % valuesPerPage);
      PageRange range = segment.data.metadata().pageRange();
      int pageIdx = range.startPageIdx() + (int) (offsetInSegment / valuesPerPage);
      int frame = frames.pin(pageIdx, range);
      try {
        MemorySegment.copy(
            frames.page(frame), offsetInSegment % valuesPerPage, dst, dstOffset + copied, step);
      } finally {
        frames.unpin(frame);
      }
      metrics.recordBytesCopied(CopyReason.DECODE, step);
      metrics.recordValuesDecoded(step);
      position += step;
      copied += step;
    }
  }

  /**
   * One segment of a column chunk: metadata, resolved codecs, and its position in the value domain.
   * Segment reads pin one page per decoded page run and never hold a pin beyond the call.
   */
  static final class Segment {
    private final StorageMetadata.ColumnChunkData data;
    private final long startValue;
    private final long endValue;
    private final Codec codec;
    private final Codec nullCodec;
    private final int decodeWidth;
    private final PageFrames frames;
    private final ScanMetrics metrics;

    private Segment(
        StorageMetadata.ColumnChunkData data,
        long startValue,
        Codec codec,
        Codec nullCodec,
        int decodeWidth,
        PageFrames frames,
        ScanMetrics metrics) {
      String location = data.sourceLocation();
      if (data.numValues() < 0) {
        throw new FormatException(location + ": segment declares a negative value count");
      }
      if (startValue > Long.MAX_VALUE - data.numValues()) {
        throw new FormatException(
            location + ": segment value range overflows at start value " + startValue);
      }
      if (codec != null) {
        requirePagesHold(codec, data.numValues(), data.metadata().pageRange(), location, "data");
      }
      if (nullCodec != null) {
        requirePagesHold(
            nullCodec, data.numValues(), data.nullData().pageRange(), location, "null");
      }
      this.data = data;
      this.startValue = startValue;
      this.endValue = startValue + data.numValues();
      this.codec = codec;
      this.nullCodec = nullCodec;
      this.decodeWidth = decodeWidth;
      this.frames = frames;
      this.metrics = metrics;
    }

    /**
     * Rejects a declared value count that the page range cannot hold, so every page index derived
     * from a value position stays inside the range and inside the {@code int} page domain.
     */
    private static void requirePagesHold(
        Codec codec, long numValues, PageRange range, String location, String body) {
      long valuesPerPage = codec.numValuesPerPage(SystemConfig.PAGE_SIZE);
      if (valuesPerPage == Long.MAX_VALUE || numValues == 0) {
        return;
      }
      long pagesNeeded = (numValues - 1) / valuesPerPage + 1;
      long pagesDeclared = range.isAbsent() ? 0 : range.numPages();
      if (pagesNeeded > pagesDeclared) {
        throw new FormatException(
            location
                + ": "
                + body
                + " body declares "
                + numValues
                + " values needing "
                + pagesNeeded
                + " pages but its page range "
                + range
                + " holds "
                + pagesDeclared);
      }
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

    /**
     * Decodes {@code count} values starting {@code first} within this segment into {@code dst} at
     * {@code dstByteOffset}, {@code dstWidth} bytes per value, one pinned page per page run. Values
     * landing in decode scratch are counted as scratch bytes; values landing in an execution buffer
     * count as a decode copy (uncompressed) or decompression.
     */
    void decodeValues(
        long first,
        int count,
        MemorySegment dst,
        long dstByteOffset,
        int dstWidth,
        boolean toScratch) {
      long valuesPerPage = valuesPerPage();
      if (valuesPerPage == Long.MAX_VALUE) {
        // Zero-page constant body: fill without touching a page.
        codec.decode(null, 0, count, dst, dstByteOffset, dstWidth);
        metrics.recordValuesDecoded(count);
        if (toScratch) {
          metrics.recordBytesDecodedToScratch((long) count * dstWidth);
        } else {
          metrics.recordBytesDecompressed((long) count * decodeWidth);
        }
        return;
      }
      PageRange range = data.metadata().pageRange();
      long position = first;
      long at = dstByteOffset;
      int decoded = 0;
      while (decoded < count) {
        int offsetInPage = (int) (position % valuesPerPage);
        int inPage = (int) Math.min(valuesPerPage - offsetInPage, count - decoded);
        int frame = frames.pin(range.startPageIdx() + (int) (position / valuesPerPage), range);
        try {
          codec.decode(frames.page(frame), offsetInPage, inPage, dst, at, dstWidth);
        } finally {
          frames.unpin(frame);
        }
        metrics.recordValuesDecoded(inPage);
        if (toScratch) {
          metrics.recordBytesDecodedToScratch((long) inPage * dstWidth);
        } else if (codec.code() == Codecs.UNCOMPRESSED) {
          metrics.recordBytesCopied(CopyReason.DECODE, (long) inPage * decodeWidth);
        } else {
          metrics.recordBytesDecompressed((long) inPage * decodeWidth);
        }
        position += inPage;
        at += (long) inPage * dstWidth;
        decoded += inPage;
      }
    }

    /** Decodes {@code count} boolean values starting {@code first} into the bitmap at a bit. */
    void decodeBooleans(long first, int count, MemorySegment dst, long dstBit) {
      long valuesPerPage = valuesPerPage();
      if (valuesPerPage == Long.MAX_VALUE) {
        codec.decodeBits(null, 0, count, dst, dstBit, false);
        metrics.recordValuesDecoded(count);
        metrics.recordBytesDecompressed((long) count * decodeWidth);
        return;
      }
      PageRange range = data.metadata().pageRange();
      long position = first;
      int decoded = 0;
      while (decoded < count) {
        int offsetInPage = (int) (position % valuesPerPage);
        int inPage = (int) Math.min(valuesPerPage - offsetInPage, count - decoded);
        int frame = frames.pin(range.startPageIdx() + (int) (position / valuesPerPage), range);
        try {
          codec.decodeBits(frames.page(frame), offsetInPage, inPage, dst, dstBit + decoded, false);
        } finally {
          frames.unpin(frame);
        }
        metrics.recordValuesDecoded(inPage);
        // One stored byte becomes one output bit: a conversion, never a byte copy.
        metrics.recordBytesDecompressed((long) inPage * decodeWidth);
        position += inPage;
        decoded += inPage;
      }
    }

    /**
     * Inverts {@code count} native null markers starting {@code first} into Arrow validity at
     * {@code dstBit}; returns whether any row is null.
     */
    boolean decodeNulls(long first, int count, MemorySegment validity, long dstBit) {
      long valuesPerPage = nullCodec.numValuesPerPage(SystemConfig.PAGE_SIZE);
      if (valuesPerPage == Long.MAX_VALUE) {
        metrics.recordBytesDecompressed(count);
        return nullCodec.decodeBits(null, 0, count, validity, dstBit, true);
      }
      PageRange range = data.nullData().pageRange();
      boolean anyNull = false;
      long position = first;
      int decoded = 0;
      while (decoded < count) {
        int offsetInPage = (int) (position % valuesPerPage);
        int inPage = (int) Math.min(valuesPerPage - offsetInPage, count - decoded);
        int frame = frames.pin(range.startPageIdx() + (int) (position / valuesPerPage), range);
        try {
          anyNull |=
              nullCodec.decodeBits(
                  frames.page(frame), offsetInPage, inPage, validity, dstBit + decoded, true);
        } finally {
          frames.unpin(frame);
        }
        metrics.recordBytesDecompressed(inPage);
        position += inPage;
        decoded += inPage;
      }
      return anyNull;
    }

    /** The single value at {@code position} within this segment. */
    long decodeOne(long position) {
      long valuesPerPage = valuesPerPage();
      if (valuesPerPage == Long.MAX_VALUE) {
        metrics.recordValuesDecoded(1);
        return codec.decodeOne(null, 0);
      }
      PageRange range = data.metadata().pageRange();
      int frame = frames.pin(range.startPageIdx() + (int) (position / valuesPerPage), range);
      try {
        metrics.recordValuesDecoded(1);
        return codec.decodeOne(frames.page(frame), (int) (position % valuesPerPage));
      } finally {
        frames.unpin(frame);
      }
    }
  }
}
