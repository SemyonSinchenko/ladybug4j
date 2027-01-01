package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.catalog.LogicalTypeFrame;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.Int128;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat;
import io.github.semyonsinchenko.ladybug4j.common.contract.NativeFormat.CompressionType;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.TypeSupport;
import io.github.semyonsinchenko.ladybug4j.common.memory.CopyReason;
import io.github.semyonsinchenko.ladybug4j.common.memory.accounting.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.LogicalTypeUtils;
import io.github.semyonsinchenko.ladybug4j.common.types.internal.TypeAdmission;
import io.github.semyonsinchenko.ladybug4j.common.vector.DataChunk;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.NestedVectors;
import io.github.semyonsinchenko.ladybug4j.common.vector.internal.Validity;
import io.github.semyonsinchenko.ladybug4j.storage.model.ColumnPredicateSet;
import io.github.semyonsinchenko.ladybug4j.storage.model.PageRange;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanMetrics;
import io.github.semyonsinchenko.ladybug4j.storage.model.ScanRowFilter;
import io.github.semyonsinchenko.ladybug4j.storage.model.StringRangePredicate;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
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
 * exactly once; they never materialize Java strings. Native {@code v0.22.1} gives every segment of
 * a string chunk its own dictionary, and a segment's index values resolve only in that dictionary.
 *
 * <p>Lifetime: one open scan ({@code WORKER_LOCAL}); the column borrows the scan state's page pins
 * and decode scratch and holds a local page pin only for one decoded run.
 */
final class Column {

  /** The execution value form of one column body. */
  enum ValueForm {
    /** Integers at their physical width. */
    INTEGER,
    /** {@code FLOAT} and {@code DOUBLE} IEEE bit patterns at their physical width. */
    FLOATING,
    /**
     * 16-byte {@code INT128}, {@code INT128}-backed {@code DECIMAL} and {@code UINT128} values, low
     * word first.
     */
    WIDE,
    /**
     * 16-byte {@code INTERVAL} values in their stored spelling: months and days in the first word,
     * micros in the second. Native writes them uncompressed and stores placeholder statistics, so
     * this form has its own codec rule and never takes part in a zone-map check.
     */
    INTERVAL,
    /** One bit per value booleans. */
    BOOLEAN,
    /** Dictionary-encoded UTF-8 byte views. */
    STRING,
    /** Raw one-byte-per-value bodies (string dictionary data). */
    BYTES,
    /** Eight-byte relationship/node offsets with an injected common table id. */
    INTERNAL_ID,
    /** A native list or array: size, end-offset, and null chunks over a child column. */
    LIST,
    /** A native struct or union: a null chunk over row-aligned field or member chunks. */
    STRUCT,
  }

  private final String tableName;
  private final int columnId;
  private final String columnName;
  private final ValueForm form;
  private final int valueWidth;
  private final boolean signed;
  private final PagePins frames;
  private final DecodeScratch scratch;
  private final ScanMetrics metrics;
  private final List<Segment> segments;
  private final Segment[] segmentArray;
  private final long numRows;
  private final long commonTableId;

  /** Per-segment dictionaries of a string column, aligned with {@code segmentArray}; else null. */
  private final Dictionary[] dictionaries;

  /** The list reader of a {@link ValueForm#LIST} column; else null. */
  private final ListColumn list;

  /** The struct reader of a {@link ValueForm#STRUCT} column; else null. */
  private final StructColumn struct;

  private int lastSegment;

  // Window offsets of the current dense span; grows to the largest span and is reused.
  private int[] spanOffsets = new int[0];

  // Shared so that opening a column per CSR group allocates no position scratch.
  private static final int[] NO_POSITIONS = new int[0];

  // Int chunk positions of a list or struct column read through CSR data rows; reused.
  private int[] nestedPositions = NO_POSITIONS;

  /**
   * A string morsel decodes its referenced dictionary offsets as one window when the index span is
   * at most this many times its non-null row count; sparser morsels read each row's offset pair.
   */
  private static final int STRING_DENSE_SPAN_FACTOR = 4;

  /**
   * A segment run takes the dictionary gather path only with at least this many non-null rows: a
   * few rows a semi-mask or selection left over cost less to decode than the gather's per-run
   * passes, gathered decode and evaluation call.
   */
  private static final int GATHER_MIN_ROWS = 64;

  /**
   * Ascending node or CSR positions whose gaps are at most this many values decode as one span
   * through decode scratch and a gather, rather than as one run per gap: a run's setup (segment,
   * page pin, codec bounds, per-value unpack up to the next block, ALP exception search, validity)
   * costs about as much as decoding a block-aligned window of this many values. This holds while
   * positions are dense: a batch whose positions are sparser than one in {@link
   * #SPARSE_SPAN_SPACING} bridges gaps of at most {@link #SPARSE_SPAN_GAP}, since there a span
   * decodes mostly values no position reads.
   */
  private static final int DENSE_SPAN_GAP = 64;

  /** The largest gap a span bridges in a batch of sparse positions. */
  private static final int SPARSE_SPAN_GAP = 8;

  /**
   * Positions spread over at least this many values per position are sparse. Interpreted hub
   * filters on c7i: at 2 % survivors gap {@link #SPARSE_SPAN_GAP} decodes in 0.85-0.87 of the dense
   * gap's time, at 3 % in 0.98-1.05, at 5 % in 1.15-1.34.
   */
  private static final int SPARSE_SPAN_SPACING = 32;

  /** Dictionary byte runs at least this long copy in bulk; shorter runs by word accesses. */
  private static final int SHORT_RUN_BYTES = 64;

  /** The most values one dense span covers, which bounds its decode scratch. */
  private static final int DENSE_SPAN_VALUES = 4096;

  private Column(
      String tableName,
      int columnId,
      String columnName,
      ValueForm form,
      int valueWidth,
      boolean signed,
      PagePins frames,
      DecodeScratch scratch,
      ScanMetrics metrics,
      List<Segment> segments,
      long numRows,
      long commonTableId,
      Dictionary[] dictionaries) {
    this(
        tableName,
        columnId,
        columnName,
        form,
        valueWidth,
        signed,
        frames,
        scratch,
        metrics,
        segments,
        numRows,
        commonTableId,
        dictionaries,
        null,
        null);
  }

  private Column(
      String tableName,
      int columnId,
      String columnName,
      ValueForm form,
      int valueWidth,
      boolean signed,
      PagePins frames,
      DecodeScratch scratch,
      ScanMetrics metrics,
      List<Segment> segments,
      long numRows,
      long commonTableId,
      Dictionary[] dictionaries,
      ListColumn list,
      StructColumn struct) {
    this.list = list;
    this.struct = struct;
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
    this.commonTableId = commonTableId;
    this.dictionaries = dictionaries;
  }

  /**
   * The dictionary of one string segment: its index, dictionary-offset, and dictionary-data
   * sub-columns, each covering only that segment. {@code location} names the table, column, and
   * segment for diagnostics.
   */
  private record Dictionary(Column index, Column offsets, Column data, String location) {}

  /**
   * Opens one column chunk of a chunked group, resolving every segment codec and rejecting
   * undecodable logical/physical pairings before any page is read. {@code expectedRows} is the row
   * count the segment chain must cover exactly (the chunked group's rows for body columns; the
   * sub-chunk's own total for dictionary sub-chunks). String columns open the three dictionary
   * sub-chunks of every segment eagerly with the same checks and need {@code scratch}; other
   * columns may pass {@code null}.
   */
  static Column open(
      String tableName,
      int columnId,
      String columnName,
      LogicalTypeFrame type,
      StorageMetadata.ColumnChunk chunk,
      PagePins frames,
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
      PagePins frames,
      DecodeScratch scratch,
      long expectedRows,
      ScanMetrics metrics,
      SupportEntry support) {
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
        support,
        0);
  }

  /** {@link #open} of a column at list nesting depth {@code depth}, zero for a table column. */
  static Column open(
      String tableName,
      int columnId,
      String columnName,
      LogicalTypeFrame type,
      StorageMetadata.ColumnChunk chunk,
      PagePins frames,
      DecodeScratch scratch,
      long expectedRows,
      ScanMetrics metrics,
      SupportEntry support,
      int depth) {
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
        support,
        depth,
        null,
        -1);
  }

  /**
   * {@link #open} that takes a flat column's segments from {@code segmentCache} at {@code
   * cacheIndex} when a scan built them already, and stores the segments it builds there. Segments
   * hold no scan state, so every scan of the chunk shares them; a {@code null} cache builds them
   * for this scan only.
   */
  static Column open(
      String tableName,
      int columnId,
      String columnName,
      LogicalTypeFrame type,
      StorageMetadata.ColumnChunk chunk,
      PagePins frames,
      DecodeScratch scratch,
      long expectedRows,
      ScanMetrics metrics,
      SupportEntry support,
      int depth,
      SegmentCache segmentCache,
      int cacheIndex) {
    Pairing pairing = pairing(tableName, columnId, columnName, type, support);
    if (pairing.form() == ValueForm.STRUCT) {
      if (scratch == null) {
        throw new IllegalArgumentException("struct columns need decode scratch");
      }
      StructColumn struct =
          StructColumn.open(
              tableName,
              columnId,
              columnName,
              type,
              chunk,
              frames,
              scratch,
              expectedRows,
              metrics,
              support,
              depth);
      return new Column(
          tableName,
          columnId,
          columnName,
          ValueForm.STRUCT,
          0,
          false,
          frames,
          scratch,
          metrics,
          List.of(),
          expectedRows,
          -1L,
          null,
          null,
          struct);
    }
    if (pairing.form() == ValueForm.LIST) {
      if (scratch == null) {
        throw new IllegalArgumentException("list columns need decode scratch");
      }
      ListColumn list =
          ListColumn.open(
              tableName,
              columnId,
              columnName,
              type,
              chunk,
              frames,
              scratch,
              expectedRows,
              metrics,
              support,
              depth);
      return new Column(
          tableName,
          columnId,
          columnName,
          ValueForm.LIST,
          0,
          false,
          frames,
          scratch,
          metrics,
          List.of(),
          expectedRows,
          -1L,
          null,
          list,
          null);
    }
    List<Segment> segments = segmentCache == null ? null : segmentCache.get(cacheIndex);
    if (segments == null) {
      segments = openSegments(tableName, columnId, columnName, pairing, chunk, frames, metrics);
      if (segmentCache != null) {
        segments = segmentCache.publish(cacheIndex, segments);
      }
    }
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
    Dictionary[] dictionaries = null;
    if (pairing.form() == ValueForm.STRING) {
      if (scratch == null) {
        throw new IllegalArgumentException("string columns need decode scratch");
      }
      dictionaries = new Dictionary[segments.size()];
      for (int i = 0; i < dictionaries.length; i++) {
        dictionaries[i] =
            openDictionary(
                tableName,
                columnId,
                columnName,
                i,
                chunk.segments().get(i),
                frames,
                metrics,
                support);
      }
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
        -1L,
        dictionaries);
  }

  /**
   * Opens the dictionary of string segment {@code segmentIndex}, rejecting a segment without one or
   * whose index sub-chunk does not hold exactly one entry per segment value, before any page read.
   */
  private static Dictionary openDictionary(
      String tableName,
      int columnId,
      String columnName,
      int segmentIndex,
      StorageMetadata.ColumnChunkData segmentData,
      PagePins frames,
      ScanMetrics metrics,
      SupportEntry support) {
    String location = tableName + " column " + columnName + " segment " + segmentIndex;
    StorageMetadata.StringChunkData strings = segmentData.stringData();
    if (strings == null) {
      throw new FormatException(
          location
              + " ("
              + segmentData.sourceLocation()
              + "): string segment carries no dictionary");
    }
    if (strings.indexChunk().numValues() != segmentData.numValues()) {
      throw new FormatException(
          location
              + " ("
              + strings.indexChunk().sourceLocation()
              + "): index sub-chunk declares "
              + strings.indexChunk().numValues()
              + " values but the segment holds "
              + segmentData.numValues());
    }
    Column index =
        openSingle(
            tableName,
            columnId,
            columnName + "$dictIndex",
            strings.indexChunk(),
            frames,
            metrics,
            support,
            false);
    Column offsets =
        openSingle(
            tableName,
            columnId,
            columnName + "$dictOffset",
            strings.dictionaryOffsetChunk(),
            frames,
            metrics,
            support,
            false);
    Column data =
        openSingle(
            tableName,
            columnId,
            columnName + "$dictData",
            strings.dictionaryDataChunk(),
            frames,
            metrics,
            support,
            true);
    return new Dictionary(
        index,
        offsets,
        data,
        location + " dictionary (" + strings.indexChunk().sourceLocation() + ")");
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
      PagePins frames,
      DecodeScratch scratch,
      long expectedRows,
      ScanMetrics metrics,
      long commonTableId,
      SupportEntry support,
      SegmentCache segmentCache) {
    Pairing pairing = pairing(tableName, columnId, columnName, type, support);
    if (pairing.form() != ValueForm.INTERNAL_ID) {
      throw new FormatException(
          tableName + " column " + columnName + ": expected an INTERNAL_ID body");
    }
    List<Segment> segments = segmentCache.get(columnId);
    if (segments == null) {
      segments =
          segmentCache.publish(
              columnId,
              openSegments(tableName, columnId, columnName, pairing, chunk, frames, metrics));
    }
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
        scratch,
        metrics,
        segments,
        total,
        commonTableId,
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
      PagePins frames,
      ScanMetrics metrics,
      SupportEntry support,
      boolean byteBody) {
    Pairing pairing = pairing(tableName, columnId, columnName, segmentData.dataType(), support);
    ValueForm form = byteBody ? ValueForm.BYTES : pairing.form();
    int compressionCode = segmentData.metadata().compression().compressionCode();
    // Native DictionaryChunk writes a data body uncompressed unless all its bytes are equal: then
    // GetCompressionMetadata picks CONSTANT (column_chunk_metadata.cpp:61) with no pages, and the
    // body is that byte repeated, empty included. Bytes are copied raw from either.
    if (byteBody
        && compressionCode != CompressionType.UNCOMPRESSED.nativeCode()
        && !isPagelessConstant(segmentData.metadata())) {
      throw new FormatException(
          segmentData.sourceLocation()
              + ": dictionary data body uses "
              + Codecs.name(compressionCode)
              + " with "
              + segmentData.numValues()
              + " values but must be uncompressed, or CONSTANT with no pages");
    }
    Segment segment =
        new Segment(
            segmentData,
            0,
            openValueCodec(
                form,
                compressionCode,
                pairing,
                segmentData.metadata(),
                tableName + " column " + columnName,
                segmentData.sourceLocation()),
            null,
            pairing.valueWidth());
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
        -1L,
        null);
  }

  private static boolean isPagelessConstant(StorageMetadata.ColumnChunkMetadata metadata) {
    PageRange range = metadata.pageRange();
    return metadata.compression().compressionCode() == CompressionType.CONSTANT.nativeCode()
        && (range.isAbsent() || range.numPages() == 0);
  }

  /** The logical/physical pairing of one scanned column, or the stable refusal. */
  private record Pairing(
      ValueForm form, int valueWidth, boolean signed, SupportEntry intervalSupport) {

    Pairing(ValueForm form, int valueWidth, boolean signed) {
      this(form, valueWidth, signed, null);
    }
  }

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
      case INTEGER, FLOATING, WIDE, INTERVAL -> VectorLayout.fixedWidth(pairing.valueWidth(), true);
      case BOOLEAN -> VectorLayout.booleanLayout(true);
      case STRING -> VectorLayout.utf8(true);
      case INTERNAL_ID -> VectorLayout.internalId();
      case LIST, STRUCT -> NestedVectors.layoutOf(type.type());
      case BYTES -> throw new IllegalStateException("byte bodies have no execution layout");
    };
  }

  private static Pairing pairing(
      String tableName,
      int columnId,
      String columnName,
      LogicalTypeFrame type,
      SupportEntry support) {
    LogicalTypeId id = LogicalTypeUtils.logicalOrNull(type.logicalCode());
    if (id == null || id.support() != TypeSupport.SCAN && id.support() != TypeSupport.QUERY) {
      throw noDecodableBody(tableName, columnId, columnName, type, support);
    }
    int physical = type.physicalCode();
    if (id == LogicalTypeId.LIST || id == LogicalTypeId.ARRAY || id == LogicalTypeId.MAP) {
      // Lists and maps decode on node and relationship scans when every descendant is a list, an
      // array, a struct, a union, or a decodable scalar; a parent's support row never admits its
      // children.
      if (!nestedScan(support) || !TypeAdmission.isStorageReadable(type.type())) {
        throw noDecodableBody(tableName, columnId, columnName, type, support);
      }
      requirePhysical(tableName, columnId, columnName, type, physical, id.physicalType());
      return new Pairing(ValueForm.LIST, 0, false);
    }
    if (id == LogicalTypeId.STRUCT || id == LogicalTypeId.UNION) {
      // A struct is one null chunk over row-aligned field chunks; a union adds a leading UINT16
      // tag child. Both decode on node and relationship scans.
      if (!nestedScan(support) || !TypeAdmission.isStorageReadable(type.type())) {
        throw noDecodableBody(tableName, columnId, columnName, type, support);
      }
      requirePhysical(tableName, columnId, columnName, type, physical, id.physicalType());
      return new Pairing(ValueForm.STRUCT, 0, false);
    }
    return switch (id) {
      // SERIAL is a stored INT64 column filled from a sequence; its values are read as stored.
      // Timestamps are stored INT64 counts in their unit; native picks the codec by physical type.
      case INT64,
          SERIAL,
          INT32,
          INT16,
          INT8,
          DATE,
          TIMESTAMP,
          TIMESTAMP_SEC,
          TIMESTAMP_MS,
          TIMESTAMP_NS,
          TIMESTAMP_TZ -> {
        requirePhysical(tableName, columnId, columnName, type, physical, id.physicalType());
        yield new Pairing(ValueForm.INTEGER, id.physicalType().width(), true);
      }
      case DOUBLE, FLOAT -> {
        requirePhysical(tableName, columnId, columnName, type, physical, id.physicalType());
        yield new Pairing(ValueForm.FLOATING, id.physicalType().width(), true);
      }
      case UINT64, UINT32, UINT16, UINT8 -> {
        requirePhysical(tableName, columnId, columnName, type, physical, id.physicalType());
        yield new Pairing(ValueForm.INTEGER, id.physicalType().width(), false);
      }
      case BOOL -> {
        requirePhysical(tableName, columnId, columnName, type, physical, id.physicalType());
        yield new Pairing(ValueForm.BOOLEAN, 1, false);
      }
      // BLOB and JSON are string chunks; JSON keeps its own physical code.
      case STRING, BLOB, JSON -> {
        requirePhysical(tableName, columnId, columnName, type, physical, id.physicalType());
        yield new Pairing(ValueForm.STRING, 0, false);
      }
      case INTERNAL_ID -> {
        requirePhysical(tableName, columnId, columnName, type, physical, id.physicalType());
        // On disk one eight-byte unsigned offset, not the 16-byte in-memory internalID_t.
        yield new Pairing(ValueForm.INTERNAL_ID, 8, false);
      }
      // A UUID is a stored INT128 whose top bit native flips, so signed order is text order.
      case INT128, UINT128, UUID -> {
        requirePhysical(tableName, columnId, columnName, type, physical, id.physicalType());
        yield new Pairing(ValueForm.WIDE, 16, id != LogicalTypeId.UINT128);
      }
      case INTERVAL -> {
        requirePhysical(tableName, columnId, columnName, type, physical, id.physicalType());
        yield new Pairing(ValueForm.INTERVAL, id.physicalType().width(), false, support);
      }
      case DECIMAL -> {
        // A decimal is a scaled integer of the physical type its precision selects.
        PhysicalTypeId decimalPhysical = type.type().physicalType();
        requirePhysical(tableName, columnId, columnName, type, physical, decimalPhysical);
        yield decimalPhysical == PhysicalTypeId.INT128
            ? new Pairing(ValueForm.WIDE, 16, true)
            : new Pairing(ValueForm.INTEGER, decimalPhysical.width(), true);
      }
      case ANY, NODE, REL, RECURSIVE_REL, LIST, ARRAY, STRUCT, UNION, MAP, POINTER ->
          throw noDecodableBody(tableName, columnId, columnName, type, support);
    };
  }

  /**
   * Whether nested columns decode under {@code support}: node and relationship table scans, whose
   * list and struct chunks have the same native layout ({@code list_column.cpp}, {@code
   * struct_column.cpp} serve both table kinds at {@code v0.22.1}).
   */
  private static boolean nestedScan(SupportEntry support) {
    return support == StorageContracts.NODE_TABLE || support == StorageContracts.REL_TABLE;
  }

  private static UnsupportedFeatureException noDecodableBody(
      String tableName,
      int columnId,
      String columnName,
      LogicalTypeFrame type,
      SupportEntry support) {
    return new UnsupportedFeatureException(
        support,
        where(tableName, columnId, columnName, type)
            + ": no decodable value body for the logical/physical pairing");
  }

  private static void requirePhysical(
      String tableName,
      int columnId,
      String columnName,
      LogicalTypeFrame type,
      int actual,
      PhysicalTypeId expectedType) {
    int expected = expectedType.nativeCode();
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

  /** The value-body codec of one segment: floating bodies admit only native's floating codecs. */
  private static Codec openValueCodec(
      ValueForm form,
      int compressionCode,
      Pairing pairing,
      StorageMetadata.ColumnChunkMetadata metadata,
      String column,
      String location) {
    return switch (form) {
      case FLOATING ->
          Codecs.openFloating(compressionCode, pairing.valueWidth(), metadata, location);
      // A 16-byte codec failure names the column as well: the codec alone is legal elsewhere.
      case WIDE ->
          Codecs.openWide(compressionCode, pairing.signed(), metadata, column + ", " + location);
      case INTERVAL ->
          Codecs.openInterval(
              compressionCode, metadata, pairing.intervalSupport(), column + ", " + location);
      case INTEGER, BOOLEAN, STRING, BYTES, INTERNAL_ID, LIST, STRUCT ->
          Codec.open(compressionCode, pairing.valueWidth(), pairing.signed(), metadata, location);
    };
  }

  /** Opens and validates the segment chain of one column chunk. */
  private static List<Segment> openSegments(
      String tableName,
      int columnId,
      String columnName,
      Pairing pairing,
      StorageMetadata.ColumnChunk chunk,
      PagePins frames,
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
              : openValueCodec(
                  pairing.form(),
                  data.metadata().compression().compressionCode(),
                  pairing,
                  data.metadata(),
                  tableName + " column " + columnName,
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
      segments.add(new Segment(data, startValue, codec, nullCodec, decodeWidth));
      startValue += data.numValues();
    }
    return segments;
  }

  /** The execution vector layout of this column. */
  VectorLayout layout() {
    return switch (form) {
      case INTEGER, FLOATING, WIDE, INTERVAL -> VectorLayout.fixedWidth(valueWidth, true);
      case BOOLEAN -> VectorLayout.booleanLayout(true);
      case STRING -> VectorLayout.utf8(true);
      case INTERNAL_ID -> VectorLayout.internalId();
      case LIST -> list.layout();
      case STRUCT -> struct.layout();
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

  /**
   * Keeps, in place, the ascending chunk positions {@code positions[0, count)} that lie in segments
   * whose statistics do not prove {@code predicates} irrelevant; returns the kept count. Visits
   * only the segments the positions fall in, from the first one's (a binary search), and moves
   * positions only after a dropped segment, so a batch inside one kept segment costs one statistics
   * check.
   */
  int keepRelevantSegments(
      ColumnPredicateSet predicates, int[] positions, int count, ScanMetrics metrics) {
    if (count == 0 || segmentArray.length == 0) {
      return count;
    }
    int index = segmentIndexAtOrBefore(positions[0]);
    int kept = 0;
    int i = 0;
    while (i < count && index < segmentArray.length) {
      Segment segment = segmentArray[index++];
      int end = firstAtOrAfter(positions, i, count, segment.endValue);
      if (segment.skippableBy(predicates, this)) {
        metrics.recordSegmentSkipped();
      } else if (kept != i) {
        System.arraycopy(positions, i, positions, kept, end - i);
        kept += end - i;
      } else {
        kept = end;
      }
      i = end;
    }
    // Positions past the last segment are left to the decoder, which rejects them.
    if (i < count) {
      System.arraycopy(positions, i, positions, kept, count - i);
      kept += count - i;
    }
    return kept;
  }

  /** The index of the last segment starting at or before {@code position}, or 0. */
  private int segmentIndexAtOrBefore(long position) {
    int low = 0;
    int high = segmentArray.length - 1;
    while (low < high) {
      int middle = (low + high + 1) >>> 1;
      if (segmentArray[middle].startValue <= position) {
        low = middle;
      } else {
        high = middle - 1;
      }
    }
    return low;
  }

  /** The first slot of ascending {@code positions[from, count)} at or above {@code value}. */
  private static int firstAtOrAfter(int[] positions, int from, int count, long value) {
    int low = from;
    int high = count;
    while (low < high) {
      int middle = (low + high) >>> 1;
      if (positions[middle] < value) {
        low = middle + 1;
      } else {
        high = middle;
      }
    }
    return low;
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
    if (form == ValueForm.INTERVAL) {
      return false;
    }
    if (predicates.checkZoneMap(mergedMin(), mergedMax()).skipScan()
        || mergedFloatingSkip(predicates)
        || mergedWideSkip(predicates)) {
      return true;
    }
    return predicates.checkNullZoneMap(hasNullChunk(), nullConstantBit()).skipScan();
  }

  /**
   * Whether the merged floating bounds of every segment prove the predicate set irrelevant. A NaN
   * segment bound (a segment of only NaN values) makes the merged bound NaN, which never skips.
   */
  private boolean mergedFloatingSkip(ColumnPredicateSet predicates) {
    if (form != ValueForm.FLOATING || segments.isEmpty()) {
      return false;
    }
    double min = Double.POSITIVE_INFINITY;
    double max = Double.NEGATIVE_INFINITY;
    for (Segment segment : segments) {
      min = Math.min(min, segment.floatingBound(true));
      max = Math.max(max, segment.floatingBound(false));
    }
    return predicates.skipsFloatingRange(min, max);
  }

  /** Whether the merged signed 128-bit bounds of every segment prove the set irrelevant. */
  private boolean mergedWideSkip(ColumnPredicateSet predicates) {
    if (form != ValueForm.WIDE || !signed || segments.isEmpty()) {
      return false;
    }
    Int128 min = null;
    Int128 max = null;
    for (Segment segment : segments) {
      Int128 segmentMin = segment.data.metadata().compression().min();
      Int128 segmentMax = segment.data.metadata().compression().max();
      if (min == null || wideOrder(segmentMin, min) < 0) {
        min = segmentMin;
      }
      if (max == null || wideOrder(segmentMax, max) > 0) {
        max = segmentMax;
      }
    }
    return predicates.skipsWideRange(min.low(), min.high(), max.low(), max.high());
  }

  /** Signed 128-bit order of two statistics values. */
  private static int wideOrder(Int128 left, Int128 right) {
    int high = Long.compare(left.high(), right.high());
    return high != 0 ? high : Long.compareUnsigned(left.low(), right.low());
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
    // 16-byte statistics do not fit a long, and native fills UINT128 statistics with placeholders.
    if (form == ValueForm.STRING
        || form == ValueForm.BYTES
        || form == ValueForm.WIDE
        || form == ValueForm.INTERVAL
        || segments.isEmpty()) {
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
    return segmentArray[requireSegmentIndex(position)];
  }

  /** The index in {@code segmentArray} of the segment holding value {@code position}. */
  private int requireSegmentIndex(long position) {
    if (segmentArray.length > 0) {
      Segment cached = segmentArray[lastSegment];
      if (position >= cached.startValue && position < cached.endValue) {
        return lastSegment;
      }
      for (int i = 0; i < segmentArray.length; i++) {
        Segment segment = segmentArray[i];
        if (position >= segment.startValue && position < segment.endValue) {
          lastSegment = i;
          return i;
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
    if (form == ValueForm.LIST) {
      list.scan(positions, count, output);
      return;
    }
    if (form == ValueForm.STRUCT) {
      struct.scan(positions, count, output);
      return;
    }
    scanAt(positions, count, output, 0);
  }

  /**
   * {@link #scan(int[], int, ValueVector)} into output rows {@code [outRow, outRow + count)}; a
   * string output appends there, so {@code outRow} is its next unwritten row.
   */
  void scanAt(int[] positions, int count, ValueVector output, int outRow) {
    if (form == ValueForm.STRING) {
      scanStrings(positions, null, 0, count, output, outRow);
      return;
    }
    if (form == ValueForm.LIST) {
      list.scanAt(positions, count, output, outRow);
      return;
    }
    if (form == ValueForm.STRUCT) {
      struct.scanAt(positions, count, output, outRow);
      return;
    }
    VectorView out = openOutput(output, outRow, count);
    boolean spans = decodesSpans();
    int spanGap = count == 0 ? DENSE_SPAN_GAP : spanGap(count, positions[0], positions[count - 1]);
    int i = 0;
    while (i < count) {
      int first = positions[i];
      int runEnd = i + 1;
      while (runEnd < count && positions[runEnd] == positions[runEnd - 1] + 1) {
        runEnd++;
      }
      int spanEnd = runEnd;
      if (spans) {
        while (spanEnd < count) {
          int gap = positions[spanEnd] - positions[spanEnd - 1];
          if (gap <= 0 || gap > spanGap || positions[spanEnd] - first >= DENSE_SPAN_VALUES) {
            break;
          }
          spanEnd++;
        }
      }
      if (spanEnd == runEnd) {
        decodeRun(out, i, first, runEnd - i);
      } else {
        long windowFirst = spanWindowFirst(first);
        int span = (int) (spanWindowEnd(positions[spanEnd - 1]) - windowFirst);
        int[] offsets = spanOffsets(spanEnd - i);
        for (int k = i; k < spanEnd; k++) {
          offsets[k - i] = (int) (positions[k] - windowFirst);
        }
        decodeSpan(out, i, windowFirst, span, offsets, spanEnd - i);
      }
      i = spanEnd;
    }
  }

  /**
   * The largest gap a span of this batch bridges, from its exact position count and range;
   * descending positions (which form no span) count as dense.
   */
  static int spanGap(int count, long first, long last) {
    long range = last - first + 1;
    return range >= (long) count * SPARSE_SPAN_SPACING ? SPARSE_SPAN_GAP : DENSE_SPAN_GAP;
  }

  /** {@link #scan(int[], int, ValueVector)} over CSR data rows, which may exceed the int range. */
  void scan(long[] positions, int count, ValueVector output) {
    if (form == ValueForm.STRING) {
      scanStrings(null, positions, 0, count, output, 0);
      return;
    }
    if (form == ValueForm.LIST || form == ValueForm.STRUCT) {
      int[] rows = nestedPositions(positions, count);
      if (form == ValueForm.LIST) {
        list.scan(rows, count, output);
      } else {
        struct.scan(rows, count, output);
      }
      return;
    }
    VectorView out = openOutput(output, 0, count);
    boolean spans = decodesSpans();
    int spanGap = count == 0 ? DENSE_SPAN_GAP : spanGap(count, positions[0], positions[count - 1]);
    int i = 0;
    while (i < count) {
      long first = positions[i];
      int runEnd = i + 1;
      while (runEnd < count && positions[runEnd] == positions[runEnd - 1] + 1) {
        runEnd++;
      }
      int spanEnd = runEnd;
      if (spans) {
        while (spanEnd < count) {
          long gap = positions[spanEnd] - positions[spanEnd - 1];
          if (gap <= 0 || gap > spanGap || positions[spanEnd] - first >= DENSE_SPAN_VALUES) {
            break;
          }
          spanEnd++;
        }
      }
      if (spanEnd == runEnd) {
        decodeRun(out, i, first, runEnd - i);
      } else {
        long windowFirst = spanWindowFirst(first);
        int span = (int) (spanWindowEnd(positions[spanEnd - 1]) - windowFirst);
        int[] offsets = spanOffsets(spanEnd - i);
        for (int k = i; k < spanEnd; k++) {
          offsets[k - i] = (int) (positions[k] - windowFirst);
        }
        decodeSpan(out, i, windowFirst, span, offsets, spanEnd - i);
      }
      i = spanEnd;
    }
  }

  /** The scan state's bit-packed block staging, or null for a column opened without scratch. */
  private UnpackScratch unpackScratch() {
    // Internal-ID columns take decode scratch only for span windows; their runs unpack directly.
    return scratch == null || form == ValueForm.INTERNAL_ID ? null : scratch.unpack();
  }

  /** Whether sparse ascending positions of this column may decode as dense spans. */
  private boolean decodesSpans() {
    return scratch != null
        && (form == ValueForm.INTEGER
            || form == ValueForm.FLOATING
            || form == ValueForm.WIDE
            || form == ValueForm.INTERVAL
            || form == ValueForm.INTERNAL_ID);
  }

  /**
   * The first position of the span window holding {@code first}: {@code first} moved down to the
   * start of its decode block, so the window's first page decodes through whole blocks.
   */
  private long spanWindowFirst(long first) {
    Segment segment = requireSegment(first);
    return segment.startValue + segment.blockStart(first - segment.startValue);
  }

  /**
   * The exclusive end of the span window holding {@code last}: past {@code last}, moved up to the
   * end of its decode block inside its page and segment.
   */
  private long spanWindowEnd(long last) {
    Segment segment = requireSegment(last);
    return segment.startValue + segment.blockEnd(last + 1 - segment.startValue);
  }

  /**
   * The CSR data rows {@code positions[0, count)} as the int chunk positions the list and struct
   * readers take, in reused scratch. A row past the int range fails as unsupported before any read:
   * it needs one CSR group of more than 2^31 relationships.
   */
  private int[] nestedPositions(long[] positions, int count) {
    if (nestedPositions.length < count) {
      nestedPositions = new int[Math.max(count, nestedPositions.length * 2)];
    }
    int[] rows = nestedPositions;
    for (int i = 0; i < count; i++) {
      long row = positions[i];
      if (row > Integer.MAX_VALUE) {
        throw new UnsupportedFeatureException(
            StorageContracts.REL_TABLE,
            tableName
                + " column "
                + columnName
                + " (id "
                + columnId
                + "): nested relationship property at CSR data row "
                + row
                + " past the int range");
      }
      rows[i] = (int) row;
    }
    return rows;
  }

  /** The reused window offsets of a span of {@code count} positions. */
  private int[] spanOffsets(int count) {
    if (spanOffsets.length < count) {
      spanOffsets = new int[Math.max(count, spanOffsets.length * 2)];
    }
    return spanOffsets;
  }

  /**
   * Decodes the window {@code [windowFirst, windowFirst + span)}, which holds the {@code count}
   * ascending positions {@code windowFirst + offsets[k]}, once into decode scratch, one segment and
   * page run at a time, and gathers the positions' values and validity into output rows from {@code
   * outRow}. The window starts and ends on decode blocks where it can, so its pages decode through
   * whole blocks.
   */
  private void decodeSpan(
      VectorView out, int outRow, long windowFirst, int span, int[] offsets, int count) {
    MemorySegment values = scratch.segment(DecodeScratch.SPAN_VALUES, (long) span * valueWidth);
    boolean nullable = out.layout().nullable();
    MemorySegment nulls =
        nullable ? scratch.segment(DecodeScratch.SPAN_VALIDITY, Validity.paddedBytes(span)) : null;
    boolean anyNull = false;
    long position = windowFirst;
    int done = 0;
    while (done < span) {
      Segment segment = requireSegment(position);
      long inSegment = position - segment.startValue;
      int step = (int) Math.min(span - done, segment.endValue - position);
      segment.decodeValues(
          frames,
          metrics,
          inSegment,
          step,
          values,
          (long) done * valueWidth,
          valueWidth,
          true,
          unpackScratch());
      if (nullable && segment.nullCodec != null) {
        anyNull |= segment.decodeNulls(frames, metrics, inSegment, step, nulls, done);
      } else if (nullable) {
        Validity.fillRange(nulls, done, done + step, true);
      }
      position += step;
      done += step;
    }
    long row = (long) out.base() + outRow;
    if (form == ValueForm.INTERNAL_ID) {
      gatherSpanValues(values, out.idOffsets(), row, offsets, count);
      fillTableIds(out.tableIds(), row, count);
    } else {
      gatherSpanValues(values, out.data(), row, offsets, count);
    }
    metrics.recordBytesCopied(CopyReason.DECODE, (long) count * valueWidth);
    if (!nullable) {
      return;
    }
    // Written in full: an earlier run's null copy clears the bits after it up to a word boundary.
    MemorySegment validity = out.validity();
    if (anyNull) {
      for (int k = 0; k < count; k++) {
        if (Validity.isValid(nulls, offsets[k])) {
          Validity.setValid(validity, row + k);
        } else {
          Validity.setNull(validity, row + k);
        }
      }
      out.declareMayHaveNulls();
    } else {
      Validity.fillRange(validity, row, row + count, true);
    }
  }

  /** Copies the span values at window offsets {@code offsets[0, count)} to output rows from row. */
  private void gatherSpanValues(
      MemorySegment values, MemorySegment data, long row, int[] offsets, int count) {
    switch (valueWidth) {
      case 8 -> {
        for (int k = 0; k < count; k++) {
          data.set(
              NativeLayouts.LE_LONG,
              (row + k) << 3,
              values.get(NativeLayouts.LE_LONG, (long) offsets[k] << 3));
        }
      }
      case 4 -> {
        for (int k = 0; k < count; k++) {
          data.set(
              NativeLayouts.LE_INT,
              (row + k) << 2,
              values.get(NativeLayouts.LE_INT, (long) offsets[k] << 2));
        }
      }
      case 16 -> {
        for (int k = 0; k < count; k++) {
          long from = (long) offsets[k] << 4;
          long to = (row + k) << 4;
          data.set(NativeLayouts.LE_LONG, to, values.get(NativeLayouts.LE_LONG, from));
          data.set(NativeLayouts.LE_LONG, to + 8, values.get(NativeLayouts.LE_LONG, from + 8));
        }
      }
      default -> {
        for (int k = 0; k < count; k++) {
          MemorySegment.copy(
              values, (long) offsets[k] * valueWidth, data, (row + k) * valueWidth, valueWidth);
        }
      }
    }
  }

  /**
   * Decodes the contiguous positions {@code [first, first + count)} into output rows {@code
   * [outRow, outRow + count)}, as a list column's element range does; a string output appends
   * there, so {@code outRow} is its next unwritten row.
   */
  void scanRange(long first, int count, ValueVector output, int outRow) {
    if (count == 0) {
      return;
    }
    switch (form) {
      case STRING -> scanStrings(null, null, first, count, output, outRow);
      case LIST -> list.scanRange(first, count, output, outRow);
      case STRUCT -> struct.scanRange(first, count, output, outRow);
      case INTEGER, FLOATING, WIDE, INTERVAL, BOOLEAN, INTERNAL_ID -> {
        VectorView out = openOutput(output, outRow, count);
        decodeRun(out, 0, first, count);
      }
      case BYTES -> throw new IllegalStateException("byte bodies do not decode into vectors");
    }
  }

  /**
   * Whether a list parent must {@link #preflightRange preflight} this element column's ranges
   * before copying payload: list bodies, whose ranges, and string bodies, whose dictionary indexes
   * and offsets, can be invalid, and struct bodies that are unions, whose tags can be invalid, or
   * hold such a field. Fixed-width bodies carry nothing beyond the checks made at open.
   */
  boolean preflights() {
    return form == ValueForm.LIST
        || form == ValueForm.STRING
        || (form == ValueForm.STRUCT && struct.preflights());
  }

  /**
   * Validates the values {@code [first, first + count)} exactly as a scan of them would, without
   * writing any output or copying payload: a list body's ranges recursively, adding each nesting
   * level's element count to {@code levelTotals}, and a string body's dictionary indexes and
   * offsets. Only decode scratch is written.
   *
   * @throws FormatException for the first invalid value, as the scan would raise it
   */
  void preflightRange(long first, int count, long[] levelTotals) {
    if (count == 0) {
      return;
    }
    switch (form) {
      case LIST -> list.preflightRange(first, count, levelTotals);
      case STRUCT -> struct.preflightRange(first, count, levelTotals);
      case STRING ->
          levelTotals[ListColumn.STRING_BYTES] =
              MemorySizes.checkedAdd(
                  levelTotals[ListColumn.STRING_BYTES], preflightStrings(first, count));
      case INTEGER, FLOATING, WIDE, INTERVAL, BOOLEAN, INTERNAL_ID -> {}
      case BYTES -> throw new IllegalStateException("byte bodies are not list elements");
    }
  }

  /**
   * Whether this column's values decode straight into a caller's write view, without an output
   * cursor: fixed-width, Boolean, and internal-ID bodies.
   */
  boolean decodesInPlace() {
    return form == ValueForm.INTEGER
        || form == ValueForm.FLOATING
        || form == ValueForm.WIDE
        || form == ValueForm.INTERVAL
        || form == ValueForm.BOOLEAN
        || form == ValueForm.INTERNAL_ID;
  }

  /**
   * Decodes the contiguous positions {@code [first, first + count)} into rows {@code [row, row +
   * count)} of {@code out}, a write view the caller opened once for the batch; for columns that
   * {@link #decodesInPlace()}. No object is allocated.
   */
  void decodeRangeInto(VectorView out, int row, long first, int count) {
    if (!decodesInPlace()) {
      throw new IllegalStateException(form + " bodies decode through an output cursor");
    }
    if (count > 0) {
      decodeRun(out, row, first, count);
    }
  }

  /**
   * Writes {@code count} null placeholder rows of {@code out} from {@code row} in place, for
   * columns that {@link #decodesInPlace()}: their validity bits only; values stay masked.
   */
  void nullsInto(VectorView out, int row, int count) {
    if (!decodesInPlace()) {
      throw new IllegalStateException(form + " bodies write placeholders through a cursor");
    }
    if (count > 0) {
      long bit = (long) out.base() + row;
      Validity.fillRange(out.validity(), bit, bit + count, false);
      out.declareMayHaveNulls();
    }
  }

  /**
   * Writes {@code count} null placeholder rows at {@code [outRow, outRow + count)}: the masked
   * slots of a null fixed-size array, which native stores no values for. Strings append empty
   * values and lists empty lists, so offsets stay monotonic; no page is read.
   */
  void writeNulls(ValueVector output, int outRow, int count) {
    if (count == 0) {
      return;
    }
    switch (form) {
      case STRUCT -> {
        struct.writeNulls(output, outRow, count);
        return;
      }
      case STRING -> {
        long cursor = output.reserveUtf8(outRow, 0);
        MemorySegment ends = output.utf8AppendOffsets(outRow + count);
        for (int i = 0; i < count; i++) {
          ends.set(NativeLayouts.LE_INT, ((long) outRow + i + 1) << 2, (int) cursor);
        }
        output.commitUtf8(outRow, count);
      }
      case LIST -> list.writeNulls(output, outRow, count);
      case INTEGER, FLOATING, WIDE, INTERVAL, BOOLEAN, INTERNAL_ID -> {}
      case BYTES -> throw new IllegalStateException("byte bodies do not decode into vectors");
    }
    VectorView out = output.openWriteView(outRow, outRow + count);
    for (int i = 0; i < count; i++) {
      out.setNull(i);
    }
  }

  /**
   * The write view over output rows {@code [outRow, outRow + count)}, with those rows' validity
   * marked valid first; null side-chunks then clear the null bits run by run.
   */
  private static VectorView openOutput(ValueVector output, int outRow, int count) {
    VectorView out = output.openWriteView(outRow, outRow + count);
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
        case INTEGER, FLOATING, WIDE, INTERVAL ->
            segment.decodeValues(
                frames,
                metrics,
                inSegment,
                step,
                out.data(),
                bufferRow * valueWidth,
                valueWidth,
                false,
                unpackScratch());
        case BOOLEAN ->
            segment.decodeBooleans(frames, metrics, inSegment, step, out.data(), bufferRow);
        case INTERNAL_ID -> {
          segment.decodeValues(
              frames,
              metrics,
              inSegment,
              step,
              out.idOffsets(),
              bufferRow << 3,
              8,
              false,
              unpackScratch());
          fillTableIds(out.tableIds(), bufferRow, step);
        }
        case STRING, BYTES, LIST, STRUCT ->
            throw new IllegalStateException(form + " bodies do not decode into vectors");
      }
      if (nullable && writeValidity(segment, out.validity(), bufferRow, inSegment, step)) {
        out.declareMayHaveNulls();
      }
      position += step;
      row += step;
      remaining -= step;
    }
  }

  /**
   * Writes the validity of {@code count} rows of one segment run from bit {@code bufferRow}; null-
   * free runs fill valid. Returns whether any row is null.
   */
  private boolean writeValidity(
      Segment segment, MemorySegment validity, long bufferRow, long inSegment, int count) {
    if (segment.nullCodec == null) {
      Validity.fillRange(validity, bufferRow, bufferRow + count, true);
      return false;
    }
    return segment.decodeNulls(frames, metrics, inSegment, count, validity, bufferRow);
  }

  private void fillTableIds(MemorySegment tableIds, long bufferRow, int count) {
    long end = (bufferRow + count) << 3;
    for (long at = bufferRow << 3; at < end; at += 8) {
      tableIds.set(NativeLayouts.LE_LONG, at, commonTableId);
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
      segment.decodeValues(
          frames,
          metrics,
          position - segment.startValue,
          step,
          dst,
          at,
          dstWidth,
          toScratch,
          unpackScratch());
      position += step;
      at += (long) step * dstWidth;
      remaining -= step;
    }
  }

  /**
   * The single value at {@code position}, extended by its stored type's signedness; for open-time
   * checks and sparse header reads.
   */
  long valueAt(long position) {
    Segment segment = requireSegment(position);
    return segment.decodeOne(frames, metrics, position - segment.startValue);
  }

  /**
   * Decodes the values at the positions held as little-endian longs in slots {@code [0, count)} of
   * {@code positions} into the same slots of {@code dst}, each extended like {@link #valueAt}; for
   * scattered dictionary offsets. Consecutive positions in the same page of the same segment form
   * one group that takes one page pin and one codec call. The position slots are consumed
   * (rewritten to in-page offsets), so {@code dst} may be {@code positions} itself.
   */
  void gatherValues(MemorySegment positions, int count, MemorySegment dst) {
    int from = 0;
    while (from < count) {
      Segment segment = requireSegment(positions.get(NativeLayouts.LE_LONG, (long) from * 8));
      from = segment.gather(frames, metrics, positions, from, count, dst);
    }
  }

  /**
   * Decodes the string values of ascending selected positions (exactly one of {@code intPositions}
   * and {@code longPositions} is non-null) into output rows {@code [0, count)}. The positions split
   * into segment runs, and each run resolves through its own segment's dictionary. Every run's
   * indexes and dictionary offsets are validated before any byte of the morsel is copied; each
   * non-null value's bytes are then copied from pinned pages into the output's UTF-8 data exactly
   * once, and nulls stay null with empty values.
   */
  private void scanStrings(
      int[] intPositions,
      long[] longPositions,
      long rangeFirst,
      int count,
      ValueVector output,
      int outRow) {
    if (count == 0) {
      return;
    }
    VectorView out = openOutput(output, outRow, count);
    MemorySegment indexes = scratch.segment(DecodeScratch.DICTIONARY_INDEXES, (long) count * 8);
    // Per-row [start, end) byte ranges, two slots per row.
    MemorySegment ranges = scratch.segment(DecodeScratch.DICTIONARY_RANGES, (long) count * 16);
    if (resolveStrings(
        intPositions,
        longPositions,
        rangeFirst,
        count,
        out.validity(),
        out.base(),
        indexes,
        ranges)) {
      out.declareMayHaveNulls();
    }
    copyStrings(intPositions, longPositions, rangeFirst, count, out, ranges, output, outRow);
  }

  /**
   * Keeps the rows at ascending chunk positions {@code positions[0, count)} that are null when
   * {@code keepNulls}, else those that are not, reading only the column's null chunks: no value,
   * offset, dictionary entry or child is decoded. Writes their indices ascending into {@code kept}
   * and returns their count.
   */
  int keepByValidity(int[] positions, int count, int[] kept, boolean keepNulls) {
    MemorySegment validity =
        scratch.segment(DecodeScratch.STRING_VALIDITY, (((long) count + 63) >>> 6) << 3);
    if (form == ValueForm.LIST) {
      list.validityAt(positions, count, validity);
    } else if (form == ValueForm.STRUCT) {
      struct.validityAt(positions, count, validity);
    } else {
      validityAt(positions, count, validity);
    }
    return keepByBits(validity, count, kept, keepNulls);
  }

  private void validityAt(int[] positions, int count, MemorySegment validity) {
    int i = 0;
    while (i < count) {
      Segment segment = requireSegment(positions[i]);
      int end = i + 1;
      while (end < count
          && positions[end] == positions[end - 1] + 1
          && positions[end] < segment.endValue) {
        end++;
      }
      writeValidity(segment, validity, i, positions[i] - segment.startValue, end - i);
      i = end;
    }
  }

  /**
   * Writes the validity of rows {@code [local, local + run)} of a nested column's row segment into
   * bits {@code [bit, bit + run)}: valid where the segment has no null chunk.
   */
  static void rowValidity(
      Segment rows,
      PagePins frames,
      ScanMetrics metrics,
      long local,
      int run,
      MemorySegment validity,
      long bit) {
    if (rows.hasNulls()) {
      rows.decodeNulls(frames, metrics, local, run, validity, bit);
    } else {
      Validity.fillRange(validity, bit, bit + run, true);
    }
  }

  /**
   * Writes into {@code kept} the ascending indices in {@code [0, count)} whose validity bit is
   * clear when {@code keepNulls}, else set, a 64-bit word at a time; returns their count.
   */
  static int keepByBits(MemorySegment validity, int count, int[] kept, boolean keepNulls) {
    int passing = 0;
    int words = (count + 63) >>> 6;
    for (int word = 0; word < words; word++) {
      long bits = validity.get(NativeLayouts.LE_LONG, (long) word << 3);
      if (keepNulls) {
        bits = ~bits;
      }
      int base = word << 6;
      if (count - base < 64) {
        bits &= (1L << (count - base)) - 1;
      }
      while (bits != 0) {
        kept[passing++] = base + Long.numberOfTrailingZeros(bits);
        bits &= bits - 1;
      }
    }
    return passing;
  }

  /** Whether this column holds strings, every segment with its own dictionary. */
  boolean dictionaryStrings() {
    return form == ValueForm.STRING;
  }

  /**
   * Keeps the rows at ascending chunk positions {@code positions[0, count)} whose value passes
   * stage {@code stage} of {@code rowFilter}, a {@link ScanRowFilter#dictionarySlot dictionary
   * stage} over output slot {@code slot}: writes their indices ascending into {@code kept} and
   * returns their count. Every index is validated first. Each referenced dictionary entry not yet
   * evaluated for its segment is then decoded into the slot's vector and evaluated once ({@link
   * ScanRowFilter#filterValues}), and a null row takes the stage's outcome for a null value; a
   * segment run evaluates either its referenced index window or only its distinct referenced
   * entries ({@link #dictionaryPath}). Returns -1, having evaluated nothing, when a segment's
   * dictionary has more than half as many entries as rows, or a segment run's rows reference too
   * many distinct unevaluated entries, where decoding the rows costs less. Afterwards the slot's
   * vector holds dictionary entries, not rows.
   */
  int filterByDictionary(
      int[] positions,
      int count,
      int[] kept,
      DictionaryVerdicts verdicts,
      ScanRowFilter rowFilter,
      int stage,
      DataChunk output,
      int slot) {
    MemorySegment validity =
        scratch.segment(DecodeScratch.STRING_VALIDITY, ((long) count + 63) / 64 * 8);
    MemorySegment indexes = scratch.segment(DecodeScratch.DICTIONARY_INDEXES, (long) count * 8);
    boolean[] gathers = verdicts.runGathers(count);
    int run = 0;
    int from = 0;
    while (from < count) {
      int segmentIndex = requireSegmentIndex(positions[from]);
      int to = segmentRunEnd(positions, from, count, segmentIndex);
      if (!dictionaryShared(segmentIndex)) {
        return -1;
      }
      decodeIndexRuns(segmentIndex, positions, null, 0, from, to, validity, 0, indexes);
      int path = dictionaryPath(segmentIndex, from, to, validity, indexes, verdicts);
      if (path == ROW_PATH) {
        return -1;
      }
      gathers[run++] = path == GATHER_PATH;
      from = to;
    }
    verdicts.bind(rowFilter, stage, output, slot);
    int passing = 0;
    run = 0;
    from = 0;
    while (from < count) {
      int segmentIndex = requireSegmentIndex(positions[from]);
      int to = segmentRunEnd(positions, from, count, segmentIndex);
      passing =
          keepByDictionary(
              segmentIndex, from, to, validity, indexes, kept, passing, verdicts, gathers[run++]);
      from = to;
    }
    return passing;
  }

  /**
   * Keeps the rows at ascending chunk positions {@code positions[0, count)} whose value passes
   * {@code predicate}, evaluated on each value's bytes in its segment's dictionary data, with no
   * copy into an output vector: writes their indices ascending into {@code kept} and returns their
   * count. Every index and dictionary offset is validated first, as {@link #scanStrings} does; a
   * null row never passes. Each call pins one dictionary data page at a time, only while it is
   * evaluated, so nothing borrows page bytes after it returns.
   */
  int filterByRanges(int[] positions, int count, int[] kept, StringRangePredicate predicate) {
    return filterByRanges(positions, null, count, kept, predicate);
  }

  /**
   * {@link #filterByRanges(int[], int, int[], StringRangePredicate)} at ascending relationship data
   * rows {@code rows[0, count)}, as a relationship scan reads them.
   */
  int filterByRanges(long[] rows, int count, int[] kept, StringRangePredicate predicate) {
    return filterByRanges(null, rows, count, kept, predicate);
  }

  private int filterByRanges(
      int[] intPositions,
      long[] longPositions,
      int count,
      int[] kept,
      StringRangePredicate predicate) {
    MemorySegment validity =
        scratch.segment(DecodeScratch.STRING_VALIDITY, ((long) count + 63) / 64 * 8);
    MemorySegment indexes = scratch.segment(DecodeScratch.DICTIONARY_INDEXES, (long) count * 8);
    MemorySegment ranges = scratch.segment(DecodeScratch.DICTIONARY_RANGES, (long) count * 16);
    Validity.fillRange(validity, 0, count, true);
    resolveStrings(intPositions, longPositions, 0, count, validity, 0, indexes, ranges);
    int passing = 0;
    int from = 0;
    while (from < count) {
      int segmentIndex = requireSegmentIndex(position(intPositions, longPositions, 0, from));
      long segmentEnd = segmentArray[segmentIndex].endValue;
      int to = from + 1;
      while (to < count && position(intPositions, longPositions, 0, to) < segmentEnd) {
        to++;
      }
      passing =
          dictionaries[segmentIndex]
              .data()
              .filterRanges(ranges, validity, from, to, predicate, kept, passing, scratch);
      from = to;
    }
    metrics.recordValuesEvaluatedInPlace(count);
    return passing;
  }

  /**
   * Whether segment {@code segmentIndex}'s rows share dictionary entries: at most half as many
   * entries as rows. Nearly unique values gain nothing from evaluating entries, and the check needs
   * no page read.
   */
  private boolean dictionaryShared(int segmentIndex) {
    Segment segment = segmentArray[segmentIndex];
    long rows = segment.endValue - segment.startValue;
    return dictionaries[segmentIndex].offsets().numRows() * 2 <= rows;
  }

  /** The end of the run of {@code positions} from {@code from} inside segment {@code segment}. */
  private int segmentRunEnd(int[] positions, int from, int count, int segmentIndex) {
    long end = segmentArray[segmentIndex].endValue;
    int to = from + 1;
    while (to < count && positions[to] < end) {
      to++;
    }
    return to;
  }

  /** A segment run decodes its rows: the dictionary path does not pay. */
  private static final int ROW_PATH = 0;

  /** A segment run evaluates every unevaluated entry of its referenced index window. */
  private static final int WINDOW_PATH = 1;

  /** A segment run evaluates only the distinct unevaluated entries its rows reference. */
  private static final int GATHER_PATH = 2;

  /**
   * Validates the non-null rows' indexes of one segment run and chooses its path from exact counts.
   * The window path, which decodes the referenced index span contiguously, runs when that span is
   * at most {@value #STRING_DENSE_SPAN_FACTOR} times the run's non-null rows and the span's entries
   * still to evaluate are at most half of them. Otherwise, with at least {@value #GATHER_MIN_ROWS}
   * non-null rows, the gather path runs when the distinct referenced entries still to evaluate are
   * at most three quarters of the non-null rows: it resolves each such entry as the row path
   * resolves each row (a gathered offset pair and one copy) and evaluates it once, so it evaluates
   * at least a quarter fewer values than the row path at the same per-value cost, and its outcomes
   * serve the rest of the segment. Else the rows decode.
   */
  private int dictionaryPath(
      int segmentIndex,
      int from,
      int to,
      MemorySegment validity,
      MemorySegment indexes,
      DictionaryVerdicts verdicts) {
    Dictionary dictionary = dictionaries[segmentIndex];
    long offsetRows = dictionary.offsets().numRows();
    long minIndex = Long.MAX_VALUE;
    long maxIndex = -1;
    int validRows = 0;
    for (int row = from; row < to; row++) {
      if (Validity.isValid(validity, row)) {
        long index = checkedIndex(dictionary, indexes, row, offsetRows);
        minIndex = Math.min(minIndex, index);
        maxIndex = Math.max(maxIndex, index);
        validRows++;
      }
    }
    if (maxIndex < 0) {
      return WINDOW_PATH;
    }
    long span = maxIndex - minIndex + 1;
    if (span <= (long) STRING_DENSE_SPAN_FACTOR * validRows) {
      long unevaluated =
          verdicts.covers(this, segmentIndex) ? verdicts.unevaluated(minIndex, maxIndex) : span;
      if (unevaluated * 2 <= validRows) {
        return WINDOW_PATH;
      }
    }
    if (validRows < GATHER_MIN_ROWS) {
      return ROW_PATH;
    }
    long referenced =
        verdicts.unevaluatedReferenced(this, segmentIndex, offsetRows, indexes, validity, from, to);
    return referenced * 4 <= (long) validRows * 3 ? GATHER_PATH : ROW_PATH;
  }

  /**
   * Evaluates the run's missing outcomes, then appends the indices of the run's passing rows to
   * {@code kept} from {@code passing}; returns the new count. The indexes are validated.
   */
  private int keepByDictionary(
      int segmentIndex,
      int from,
      int to,
      MemorySegment validity,
      MemorySegment indexes,
      int[] kept,
      int passing,
      DictionaryVerdicts verdicts,
      boolean gather) {
    Dictionary dictionary = dictionaries[segmentIndex];
    verdicts.select(this, segmentIndex, dictionary.offsets().numRows());
    long minIndex = Long.MAX_VALUE;
    long maxIndex = -1;
    boolean anyNull = false;
    for (int row = from; row < to; row++) {
      if (Validity.isValid(validity, row)) {
        long index = indexes.get(NativeLayouts.LE_LONG, (long) row * 8);
        minIndex = Math.min(minIndex, index);
        maxIndex = Math.max(maxIndex, index);
      } else {
        anyNull = true;
      }
    }
    if (anyNull && !verdicts.nullKnown()) {
      evaluateNull(dictionary, verdicts);
    }
    if (maxIndex >= 0) {
      if (gather) {
        int entries =
            verdicts.gatherUnevaluated(dictionary.offsets().numRows(), indexes, validity, from, to);
        evaluateGathered(dictionary, entries, verdicts);
      } else {
        evaluateEntries(dictionary, minIndex, maxIndex, verdicts);
      }
    }
    if (verdicts.anyFailed() || verdicts.nullFailure() != null) {
      raiseAtFirstFailingRow(from, to, validity, indexes, verdicts);
    }
    for (int row = from; row < to; row++) {
      boolean passes =
          Validity.isValid(validity, row)
              ? verdicts.passes(indexes.get(NativeLayouts.LE_LONG, (long) row * 8))
              : verdicts.nullPasses();
      if (passes) {
        kept[passing++] = row;
      }
    }
    return passing;
  }

  /**
   * Raises, at the first row of {@code [from, to)} whose value's evaluation failed, the error the
   * row path raises there; returns when no row of the run references a failing value.
   */
  private static void raiseAtFirstFailingRow(
      int from,
      int to,
      MemorySegment validity,
      MemorySegment indexes,
      DictionaryVerdicts verdicts) {
    for (int row = from; row < to; row++) {
      RuntimeException failure =
          Validity.isValid(validity, row)
              ? verdicts.failure(indexes.get(NativeLayouts.LE_LONG, (long) row * 8))
              : verdicts.nullFailure();
      if (failure != null) {
        throw verdicts.rowFilter().rowFailure(failure, row);
      }
    }
  }

  /**
   * Evaluates every entry of {@code [minIndex, maxIndex]} not yet evaluated, in runs of at most the
   * output's capacity, each decoded into the stage's slot.
   */
  private void evaluateEntries(
      Dictionary dictionary, long minIndex, long maxIndex, DictionaryVerdicts verdicts) {
    DataChunk output = verdicts.output();
    int capacity = output.capacity();
    long entry = minIndex;
    while (entry <= maxIndex) {
      if (verdicts.evaluated(entry)) {
        entry++;
        continue;
      }
      long end = entry + 1;
      while (end <= maxIndex && !verdicts.evaluated(end) && end - entry < capacity) {
        end++;
      }
      int values = (int) (end - entry);
      decodeEntries(dictionary, entry, values, output.vector(verdicts.slot()));
      int[] passed = verdicts.entryKept(values, capacity);
      int passing;
      try {
        passing = evaluateValues(verdicts, values, passed);
      } catch (RuntimeException failure) {
        if (verdicts.rowFilter().rowFailure(failure, 0) == null) {
          throw failure;
        }
        evaluateEntriesOneByOne(dictionary, entry, values, verdicts);
        entry = end;
        continue;
      }
      verdicts.markEvaluated(entry, values);
      for (int i = 0; i < passing; i++) {
        verdicts.markPassed(entry + passed[i]);
      }
      metrics.recordDictionaryValuesEvaluated(values);
      entry = end;
    }
  }

  /**
   * Evaluates the {@code count} gathered entries of {@link DictionaryVerdicts#gathered}, ascending,
   * in runs of at most the output's capacity, each run's entries resolved by a gather of their
   * offset pairs and decoded into the stage's slot.
   */
  private void evaluateGathered(Dictionary dictionary, int count, DictionaryVerdicts verdicts) {
    long[] entries = verdicts.gathered();
    DataChunk output = verdicts.output();
    int capacity = output.capacity();
    for (int first = 0; first < count; first += capacity) {
      int values = Math.min(capacity, count - first);
      decodeGathered(dictionary, entries, first, values, output.vector(verdicts.slot()));
      int[] passed = verdicts.entryKept(values, capacity);
      int passing;
      try {
        passing = evaluateValues(verdicts, values, passed);
      } catch (RuntimeException failure) {
        if (verdicts.rowFilter().rowFailure(failure, 0) == null) {
          throw failure;
        }
        for (int i = first; i < first + values; i++) {
          evaluateEntriesOneByOne(dictionary, entries[i], 1, verdicts);
        }
        continue;
      }
      for (int i = first; i < first + values; i++) {
        verdicts.markEvaluated(entries[i], 1);
      }
      for (int i = 0; i < passing; i++) {
        verdicts.markPassed(entries[first + passed[i]]);
      }
      metrics.recordDictionaryValuesEvaluated(values);
    }
  }

  /**
   * Decodes entries {@code entries[first, first + count)}, ascending, into rows {@code [0, count)}
   * of {@code vector} as non-null strings: their offset pairs are gathered and validated inside the
   * dictionary's data buffer before any byte is copied.
   */
  private void decodeGathered(
      Dictionary dictionary, long[] entries, int first, int count, ValueVector vector) {
    vector.resetForBatch(0);
    Column offsetColumn = dictionary.offsets();
    long offsetRows = offsetColumn.numRows();
    MemorySegment pairs = scratch.segment(DecodeScratch.DICTIONARY_OFFSETS, (long) count * 16);
    int slots = 0;
    for (int k = 0; k < count; k++) {
      long entry = entries[first + k];
      pairs.set(NativeLayouts.LE_LONG, (long) slots++ * 8, entry);
      // The last string's end is the data length, not a stored offset.
      if (entry + 1 < offsetRows) {
        pairs.set(NativeLayouts.LE_LONG, (long) slots++ * 8, entry + 1);
      }
    }
    offsetColumn.gatherValues(pairs, slots, pairs);
    MemorySegment ranges = scratch.segment(DecodeScratch.DICTIONARY_RANGES, (long) count * 16);
    long bytes = writeGatheredRanges(dictionary, entries, first, count, pairs, ranges, offsetRows);
    metrics.recordBytesDecodedToScratch((long) count * 16);
    copyEntryRanges(dictionary, count, bytes, ranges, vector, false);
  }

  /**
   * Writes each gathered entry's validated byte range from its gathered offset pair; returns the
   * bytes they span.
   */
  private static long writeGatheredRanges(
      Dictionary dictionary,
      long[] entries,
      int first,
      int count,
      MemorySegment pairs,
      MemorySegment ranges,
      long offsetRows) {
    long dataBytes = dictionary.data().numRows();
    long bytes = 0;
    int slot = 0;
    for (int k = 0; k < count; k++) {
      long entry = entries[first + k];
      long start = pairs.get(NativeLayouts.LE_LONG, (long) slot++ * 8);
      long end =
          entry + 1 >= offsetRows ? dataBytes : pairs.get(NativeLayouts.LE_LONG, (long) slot++ * 8);
      if (start < 0 || end > dataBytes || end < start) {
        throw new FormatException(
            dictionary.location()
                + ": dictionary string "
                + entry
                + " spans offsets ["
                + start
                + ", "
                + end
                + ") outside the data buffer of "
                + dataBytes
                + " bytes");
      }
      ranges.set(NativeLayouts.LE_LONG, (long) k * 16, start);
      ranges.set(NativeLayouts.LE_LONG, (long) k * 16 + 8, end);
      bytes = MemorySizes.checkedAdd(bytes, end - start);
    }
    return bytes;
  }

  /**
   * Evaluates entries {@code [first, first + count)} one at a time after their batch raised a value
   * error, so each failing entry keeps its own error and the others their outcomes. Failure path
   * only.
   */
  private void evaluateEntriesOneByOne(
      Dictionary dictionary, long first, int count, DictionaryVerdicts verdicts) {
    ValueVector vector = verdicts.output().vector(verdicts.slot());
    int[] passed = verdicts.entryKept(1, verdicts.output().capacity());
    for (long entry = first; entry < first + count; entry++) {
      decodeEntries(dictionary, entry, 1, vector);
      verdicts.markEvaluated(entry, 1);
      try {
        if (evaluateValues(verdicts, 1, passed) == 1) {
          verdicts.markPassed(entry);
        }
      } catch (RuntimeException failure) {
        if (verdicts.rowFilter().rowFailure(failure, 0) == null) {
          throw failure;
        }
        verdicts.markFailed(entry, failure);
      }
    }
    metrics.recordDictionaryValuesEvaluated(count);
  }

  /** Evaluates the stage over values {@code [0, values)} of its slot; returns the passing count. */
  private static int evaluateValues(DictionaryVerdicts verdicts, int values, int[] passed) {
    DataChunk output = verdicts.output();
    output.selectAll(values);
    output.vector(verdicts.slot()).setBaseAndCount(0, values);
    int passing = verdicts.rowFilter().filterValues(verdicts.stage(), output, values, passed);
    if (passing < 0 || passing > values) {
      throw new IllegalStateException(
          "dictionary stage kept " + passing + " of " + values + " values");
    }
    return passing;
  }

  /**
   * Decodes dictionary entries {@code [first, first + count)} into rows {@code [0, count)} of
   * {@code vector} as non-null strings, after validating their offset window.
   */
  private void decodeEntries(Dictionary dictionary, long first, int count, ValueVector vector) {
    vector.resetForBatch(0);
    MemorySegment offsets = denseOffsets(dictionary, first, first + count - 1);
    MemorySegment ranges = scratch.segment(DecodeScratch.DICTIONARY_RANGES, (long) count * 16);
    for (int k = 0; k < count; k++) {
      long slot = (long) k * 8;
      ranges.set(NativeLayouts.LE_LONG, slot * 2, offsets.get(NativeLayouts.LE_LONG, slot));
      ranges.set(NativeLayouts.LE_LONG, slot * 2 + 8, offsets.get(NativeLayouts.LE_LONG, slot + 8));
    }
    long bytes =
        offsets.get(NativeLayouts.LE_LONG, (long) count * 8)
            - offsets.get(NativeLayouts.LE_LONG, 0);
    copyEntryRanges(dictionary, count, bytes, ranges, vector, false);
  }

  /** The stage's outcome for a null value, from one null row decoded into its slot. */
  private void evaluateNull(Dictionary dictionary, DictionaryVerdicts verdicts) {
    ValueVector vector = verdicts.output().vector(verdicts.slot());
    vector.resetForBatch(0);
    MemorySegment ranges = scratch.segment(DecodeScratch.DICTIONARY_RANGES, 16);
    ranges.set(NativeLayouts.LE_LONG, 0, 0L);
    ranges.set(NativeLayouts.LE_LONG, 8, 0L);
    copyEntryRanges(dictionary, 1, 0, ranges, vector, true);
    int[] passed = verdicts.entryKept(1, verdicts.output().capacity());
    try {
      verdicts.nullVerdict(evaluateValues(verdicts, 1, passed) == 1);
    } catch (RuntimeException failure) {
      if (verdicts.rowFilter().rowFailure(failure, 0) == null) {
        throw failure;
      }
      verdicts.nullFails(failure);
    }
  }

  /**
   * Writes rows {@code [0, count)} of {@code vector} from their byte ranges in the dictionary's
   * data, {@code bytes} in total; {@code nulls} makes every row null instead.
   */
  private static void copyEntryRanges(
      Dictionary dictionary,
      int count,
      long bytes,
      MemorySegment ranges,
      ValueVector vector,
      boolean nulls) {
    VectorView out = openOutput(vector, 0, count);
    if (nulls) {
      Validity.fillRange(out.validity(), out.base(), out.base() + count, false);
      out.declareMayHaveNulls();
    }
    long cursor = vector.reserveUtf8(0, bytes);
    VectorView write = vector.openWriteView(0, count);
    dictionary.data().copyRanges(ranges, out.validity(), out.base(), 0, count, write, cursor);
    vector.commitUtf8(0, count);
  }

  /**
   * Resolves and validates rows {@code [0, count)} segment run by segment run, writing their
   * validity from bit {@code validityBase} and their byte ranges; returns whether any row is null.
   */
  private boolean resolveStrings(
      int[] intPositions,
      long[] longPositions,
      long rangeFirst,
      int count,
      MemorySegment validity,
      long validityBase,
      MemorySegment indexes,
      MemorySegment ranges) {
    boolean anyNull = false;
    int runStart = 0;
    while (runStart < count) {
      int segmentIndex =
          requireSegmentIndex(position(intPositions, longPositions, rangeFirst, runStart));
      long segmentEnd = segmentArray[segmentIndex].endValue;
      int runEnd = runStart + 1;
      while (runEnd < count
          && position(intPositions, longPositions, rangeFirst, runEnd) < segmentEnd) {
        runEnd++;
      }
      anyNull |=
          resolveSegmentRun(
              segmentIndex,
              intPositions,
              longPositions,
              rangeFirst,
              runStart,
              runEnd,
              validity,
              validityBase,
              indexes,
              ranges);
      runStart = runEnd;
    }
    return anyNull;
  }

  /**
   * {@link #scanStrings} of {@code [first, first + count)} up to the copy: every index and
   * dictionary offset is validated into decode scratch, and no output is written. Returns the UTF-8
   * bytes the copy would write: the sum of the non-null rows' resolved ranges.
   */
  private long preflightStrings(long first, int count) {
    MemorySegment validity =
        scratch.segment(DecodeScratch.STRING_VALIDITY, ((long) count + 63) / 64 * 8);
    MemorySegment indexes = scratch.segment(DecodeScratch.DICTIONARY_INDEXES, (long) count * 8);
    MemorySegment ranges = scratch.segment(DecodeScratch.DICTIONARY_RANGES, (long) count * 16);
    Validity.fillRange(validity, 0, count, true);
    resolveStrings(null, null, first, count, validity, 0, indexes, ranges);
    long bytes = 0;
    for (int row = 0; row < count; row++) {
      if (Validity.isValid(validity, row)) {
        long slot = (long) row * 16;
        bytes +=
            ranges.get(NativeLayouts.LE_LONG, slot + 8) - ranges.get(NativeLayouts.LE_LONG, slot);
      }
    }
    return bytes;
  }

  /**
   * Output row {@code row}'s chunk position: from the int or long position array, or, when both are
   * null, the contiguous range starting at {@code rangeFirst}.
   */
  private static long position(int[] intPositions, long[] longPositions, long rangeFirst, int row) {
    return intPositions != null
        ? intPositions[row]
        : longPositions != null ? longPositions[row] : rangeFirst + row;
  }

  /**
   * Resolves output rows {@code [from, to)}, whose positions all lie in segment {@code
   * segmentIndex}: writes their validity from bit {@code validityBase} (returning whether any row
   * is null), decodes their dictionary indexes at segment-relative positions, validates each
   * non-null index against that segment's offset table, and writes each non-null row's byte range.
   * A referenced index span that is dense relative to the run's row count decodes its offsets as
   * one contiguous window; a sparse span decodes only each row's own offset pair, so the cost
   * follows the run, not the dictionary size.
   */
  private boolean resolveSegmentRun(
      int segmentIndex,
      int[] intPositions,
      long[] longPositions,
      long rangeFirst,
      int from,
      int to,
      MemorySegment validity,
      long validityBase,
      MemorySegment indexes,
      MemorySegment ranges) {
    Dictionary dictionary = dictionaries[segmentIndex];
    boolean anyNull =
        decodeIndexRuns(
            segmentIndex,
            intPositions,
            longPositions,
            rangeFirst,
            from,
            to,
            validity,
            validityBase,
            indexes);
    long offsetRows = dictionary.offsets().numRows();
    long minIndex = Long.MAX_VALUE;
    long maxIndex = -1;
    int validRows = 0;
    for (int row = from; row < to; row++) {
      if (!Validity.isValid(validity, validityBase + row)) {
        continue;
      }
      long index = checkedIndex(dictionary, indexes, row, offsetRows);
      minIndex = Math.min(minIndex, index);
      maxIndex = Math.max(maxIndex, index);
      validRows++;
    }
    if (maxIndex < 0) {
      return anyNull;
    }
    long span = maxIndex - minIndex + 2;
    if (span <= (long) STRING_DENSE_SPAN_FACTOR * validRows) {
      resolveDenseRanges(
          dictionary, indexes, validity, validityBase, from, to, minIndex, maxIndex, ranges);
    } else {
      resolveSparseRanges(dictionary, indexes, validity, validityBase, from, to, ranges);
    }
    return anyNull;
  }

  /**
   * Writes the validity of output rows {@code [from, to)}, whose positions all lie in segment
   * {@code segmentIndex}, from bit {@code validityBase}, and decodes their dictionary indexes (8
   * bytes per row at row {@code i}'s slot) at segment-relative positions, one call per run of
   * consecutive positions. Returns whether any row is null. The indexes are not validated yet.
   */
  private boolean decodeIndexRuns(
      int segmentIndex,
      int[] intPositions,
      long[] longPositions,
      long rangeFirst,
      int from,
      int to,
      MemorySegment validity,
      long validityBase,
      MemorySegment indexes) {
    Segment segment = segmentArray[segmentIndex];
    Dictionary dictionary = dictionaries[segmentIndex];
    boolean anyNull = false;
    int i = from;
    while (i < to) {
      long first = position(intPositions, longPositions, rangeFirst, i);
      int runEnd = i + 1;
      while (runEnd < to
          && position(intPositions, longPositions, rangeFirst, runEnd) == first + runEnd - i) {
        runEnd++;
      }
      int run = runEnd - i;
      long inSegment = first - segment.startValue;
      anyNull |= writeValidity(segment, validity, validityBase + i, inSegment, run);
      dictionary.index().decodeTo(inSegment, run, indexes, (long) i * 8, 8);
      i = runEnd;
    }
    return anyNull;
  }

  /** Row {@code row}'s decoded dictionary index, checked inside the offset table. */
  private static long checkedIndex(
      Dictionary dictionary, MemorySegment indexes, int row, long offsetRows) {
    long index = indexes.get(NativeLayouts.LE_LONG, (long) row * 8);
    if (index < 0 || index >= offsetRows) {
      throw new FormatException(
          dictionary.location()
              + ": dictionary index "
              + index
              + " is outside the offset table of "
              + offsetRows
              + " entries");
    }
    return index;
  }

  /**
   * Copies every non-null row's resolved byte range once, from the dictionary data of the row's own
   * segment. All rows are resolved and validated before this runs, so a failure leaves no copied
   * bytes in the output.
   */
  private void copyStrings(
      int[] intPositions,
      long[] longPositions,
      long rangeFirst,
      int count,
      VectorView out,
      MemorySegment ranges,
      ValueVector output,
      int outRow) {
    MemorySegment validity = out.validity();
    long validityBase = out.base();
    long totalBytes = 0;
    for (int row = 0; row < count; row++) {
      if (Validity.isValid(validity, validityBase + row)) {
        long slot = (long) row * 16;
        long length =
            ranges.get(NativeLayouts.LE_LONG, slot + 8) - ranges.get(NativeLayouts.LE_LONG, slot);
        totalBytes = MemorySizes.checkedAdd(totalBytes, length);
      }
    }
    long cursor = output.reserveUtf8(outRow, totalBytes);
    // Reserve may have grown the data region, so the write view is taken after it.
    VectorView write = output.openWriteView(outRow, outRow + count);
    int row = 0;
    while (row < count) {
      int segmentIndex =
          requireSegmentIndex(position(intPositions, longPositions, rangeFirst, row));
      long segmentEnd = segmentArray[segmentIndex].endValue;
      int runEnd = row + 1;
      while (runEnd < count
          && position(intPositions, longPositions, rangeFirst, runEnd) < segmentEnd) {
        runEnd++;
      }
      cursor =
          dictionaries[segmentIndex]
              .data()
              .copyRanges(ranges, validity, validityBase, row, runEnd, write, cursor);
      row = runEnd;
    }
    output.commitUtf8(outRow, count);
  }

  /**
   * Decodes the offsets of indexes {@code [minIndex, maxIndex + 1]} of one segment's dictionary as
   * one window, validates the window monotonic and inside that dictionary's data buffer, and writes
   * the byte range of each non-null row in {@code [from, to)}.
   */
  private void resolveDenseRanges(
      Dictionary dictionary,
      MemorySegment indexes,
      MemorySegment validity,
      long validityBase,
      int from,
      int to,
      long minIndex,
      long maxIndex,
      MemorySegment ranges) {
    MemorySegment offsets = denseOffsets(dictionary, minIndex, maxIndex);
    // The per-row loop is its own small method, so C2 never compiles this method,
    // with the offset decode inlined, on stack replacement (62-88 KB of code in a slow fork).
    writeDenseRanges(indexes, validity, validityBase, from, to, minIndex, offsets, ranges);
  }

  /**
   * Decodes the offsets of indexes {@code [minIndex, maxIndex + 1]} of one segment's dictionary
   * into decode scratch as one window and validates it monotonic and inside the dictionary's data
   * buffer: entry {@code minIndex + k} spans bytes {@code [offsets[k], offsets[k + 1])}.
   */
  private MemorySegment denseOffsets(Dictionary dictionary, long minIndex, long maxIndex) {
    Column offsetColumn = dictionary.offsets();
    long offsetRows = offsetColumn.numRows();
    long dataBytes = dictionary.data().numRows();
    // The offset table holds one start offset per dictionary string; the last string's end is the
    // dictionary data length (native DictionaryChunk::getStringRange).
    int span = Math.toIntExact(maxIndex - minIndex + 2);
    MemorySegment offsets = scratch.segment(DecodeScratch.DICTIONARY_OFFSETS, (long) span * 8);
    offsetColumn.decodeTo(minIndex, span - 1, offsets, 0, 8);
    if (maxIndex + 1 >= offsetRows) {
      offsets.set(NativeLayouts.LE_LONG, (long) (span - 1) * 8, dataBytes);
    } else {
      offsetColumn.decodeTo(maxIndex + 1, 1, offsets, (long) (span - 1) * 8, 8);
    }
    validateOffsets(dictionary, offsets, span, dataBytes);
    return offsets;
  }

  /**
   * Writes each non-null row's byte range in {@code [from, to)} from the validated offset window
   * that starts at dictionary index {@code minIndex}.
   */
  private static void writeDenseRanges(
      MemorySegment indexes,
      MemorySegment validity,
      long validityBase,
      int from,
      int to,
      long minIndex,
      MemorySegment offsets,
      MemorySegment ranges) {
    for (int row = from; row < to; row++) {
      if (Validity.isValid(validity, validityBase + row)) {
        long slot = (indexes.get(NativeLayouts.LE_LONG, (long) row * 8) - minIndex) * 8;
        ranges.set(
            NativeLayouts.LE_LONG, (long) row * 16, offsets.get(NativeLayouts.LE_LONG, slot));
        ranges.set(
            NativeLayouts.LE_LONG,
            (long) row * 16 + 8,
            offsets.get(NativeLayouts.LE_LONG, slot + 8));
      }
    }
  }

  /**
   * Reads each non-null row's own offset pair from one segment's dictionary and validates it inside
   * that dictionary's data buffer with a non-negative length, for runs whose referenced indexes are
   * scattered. The pairs' positions are gathered in row order, so rows whose offsets share an
   * offset page share one pin and one codec call.
   */
  private void resolveSparseRanges(
      Dictionary dictionary,
      MemorySegment indexes,
      MemorySegment validity,
      long validityBase,
      int from,
      int to,
      MemorySegment ranges) {
    Column offsetColumn = dictionary.offsets();
    long offsetRows = offsetColumn.numRows();
    long dataBytes = dictionary.data().numRows();
    // Two position slots per row; the gather replaces each position with its offset in place.
    MemorySegment pairs =
        scratch.segment(DecodeScratch.DICTIONARY_OFFSETS, (long) (to - from) * 16);
    int slots = 0;
    for (int row = from; row < to; row++) {
      if (!Validity.isValid(validity, validityBase + row)) {
        continue;
      }
      long index = indexes.get(NativeLayouts.LE_LONG, (long) row * 8);
      pairs.set(NativeLayouts.LE_LONG, (long) slots++ * 8, index);
      // The last string's end is the data length, not a stored offset.
      if (index + 1 < offsetRows) {
        pairs.set(NativeLayouts.LE_LONG, (long) slots++ * 8, index + 1);
      }
    }
    offsetColumn.gatherValues(pairs, slots, pairs);
    int slot = 0;
    int validRows = 0;
    for (int row = from; row < to; row++) {
      if (!Validity.isValid(validity, validityBase + row)) {
        continue;
      }
      long index = indexes.get(NativeLayouts.LE_LONG, (long) row * 8);
      long start = pairs.get(NativeLayouts.LE_LONG, (long) slot++ * 8);
      long end =
          index + 1 >= offsetRows ? dataBytes : pairs.get(NativeLayouts.LE_LONG, (long) slot++ * 8);
      if (start < 0 || end > dataBytes || end < start) {
        throw new FormatException(
            dictionary.location()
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
      ranges.set(NativeLayouts.LE_LONG, (long) row * 16, start);
      ranges.set(NativeLayouts.LE_LONG, (long) row * 16 + 8, end);
      validRows++;
    }
    metrics.recordBytesDecodedToScratch((long) validRows * 16);
  }

  /** Rejects non-monotonic or out-of-buffer dictionary offsets before any byte is copied. */
  private static void validateOffsets(
      Dictionary dictionary, MemorySegment offsets, int count, long dataBytes) {
    long previous = -1;
    for (int i = 0; i < count; i++) {
      long offset = offsets.get(NativeLayouts.LE_LONG, (long) i * 8);
      if (offset < 0 || offset > dataBytes) {
        throw new FormatException(
            dictionary.location()
                + ": dictionary offset "
                + offset
                + " leaves the data buffer of "
                + dataBytes
                + " bytes");
      }
      if (offset < previous) {
        throw new FormatException(
            dictionary.location()
                + ": dictionary offset "
                + offset
                + " decreases below "
                + previous);
      }
      previous = offset;
    }
  }

  /**
   * Copies the resolved byte ranges of the non-null rows {@code [from, to)} of a string morsel from
   * this dictionary data column into the UTF-8 data of {@code write} at {@code cursor}, writes
   * every row's end offset, and returns the advanced cursor. Rows are walked in output order with
   * one page pinned at a time: consecutive values whose bytes lie in one page share its pin and one
   * counter update, ranges contiguous in the dictionary merge into one bulk copy, and a range that
   * crosses a page boundary is split there. Every range is bounded against the data once, before
   * the copy loop.
   */
  long copyRanges(
      MemorySegment ranges,
      MemorySegment validity,
      long validityBase,
      int from,
      int to,
      VectorView write,
      long cursor) {
    if (form != ValueForm.BYTES) {
      throw new IllegalStateException("copyRanges requires a byte body");
    }
    // Dictionary data sub-chunks serialize exactly one segment (openSingle).
    Segment segment = segmentArray[0];
    long dataBytes = segment.endValue;
    for (int row = from; row < to; row++) {
      if (Validity.isValid(validity, validityBase + row)) {
        long start = ranges.get(NativeLayouts.LE_LONG, (long) row * 16);
        long end = ranges.get(NativeLayouts.LE_LONG, (long) row * 16 + 8);
        if (start < 0 || end < start || end > dataBytes) {
          throw new FormatException(
              tableName
                  + " column "
                  + columnName
                  + ": byte range ["
                  + start
                  + ", "
                  + end
                  + ") leaves the "
                  + dataBytes
                  + "-byte dictionary data");
        }
      }
    }
    MemorySegment data = write.data();
    MemorySegment endOffsets = write.offsets();
    long offsetBase = write.base();
    long pageBytes = segment.valuesPerPage();
    if (pageBytes == Long.MAX_VALUE) {
      return copyConstantRanges(
          segment, ranges, validity, validityBase, from, to, data, endOffsets, offsetBase, cursor);
    }
    PageRange pageRange = segment.data.metadata().pageRange();
    int frame = -1;
    MemorySegment page = null;
    long pageStart = 0;
    long pageEnd = 0;
    // The pending bulk copy: page bytes [runStart, runStart + runLength) to data at runTarget.
    long runStart = 0;
    long runLength = 0;
    long runTarget = cursor;
    long pageRunBytes = 0;
    try {
      for (int row = from; row < to; row++) {
        if (Validity.isValid(validity, validityBase + row)) {
          long position = ranges.get(NativeLayouts.LE_LONG, (long) row * 16);
          long end = ranges.get(NativeLayouts.LE_LONG, (long) row * 16 + 8);
          while (position < end) {
            if (frame < 0 || position < pageStart || position >= pageEnd) {
              if (frame >= 0) {
                copyRun(page, runStart, data, runTarget, runLength);
                frames.unpin(frame);
                frame = -1;
                recordPageRun(pageRunBytes);
              }
              pageStart = position - position % pageBytes;
              pageEnd = pageStart + pageBytes;
              frame =
                  frames.pin(pageRange.startPageIdx() + (int) (pageStart / pageBytes), pageRange);
              page = frames.page(frame);
              runStart = position - pageStart;
              runLength = 0;
              runTarget = cursor;
              pageRunBytes = 0;
            } else if (position - pageStart != runStart + runLength) {
              copyRun(page, runStart, data, runTarget, runLength);
              runStart = position - pageStart;
              runLength = 0;
              runTarget = cursor;
            }
            long step = Math.min(end, pageEnd) - position;
            runLength += step;
            pageRunBytes += step;
            cursor += step;
            position += step;
          }
        }
        endOffsets.set(NativeLayouts.LE_INT, (offsetBase + row + 1) << 2, (int) cursor);
      }
      if (frame >= 0) {
        copyRun(page, runStart, data, runTarget, runLength);
        recordPageRun(pageRunBytes);
      }
    } finally {
      if (frame >= 0) {
        frames.unpin(frame);
      }
    }
    return cursor;
  }

  /**
   * {@link #copyRanges} over a CONSTANT data body: every value is its range's length of the one
   * byte, written without a page pin. The ranges were bounded by the caller.
   */
  private long copyConstantRanges(
      Segment segment,
      MemorySegment ranges,
      MemorySegment validity,
      long validityBase,
      int from,
      int to,
      MemorySegment data,
      MemorySegment endOffsets,
      long offsetBase,
      long cursor) {
    long start = cursor;
    for (int row = from; row < to; row++) {
      if (Validity.isValid(validity, validityBase + row)) {
        cursor +=
            ranges.get(NativeLayouts.LE_LONG, (long) row * 16 + 8)
                - ranges.get(NativeLayouts.LE_LONG, (long) row * 16);
      }
      endOffsets.set(NativeLayouts.LE_INT, (offsetBase + row + 1) << 2, (int) cursor);
    }
    // Every copied byte is the same, so the rows' contiguous bytes fill in one call.
    if (cursor > start) {
      fillBytes(data, start, cursor - start, (byte) segment.decodeOne(frames, metrics, 0));
    }
    recordPageRun(cursor - start);
    return cursor;
  }

  /**
   * Evaluates {@code predicate} over rows {@code [from, to)} of a string morsel on their resolved
   * byte ranges in this dictionary data column, appending the passing rows to {@code kept} from
   * {@code passing}, and returns the new count. Rows are walked in order with one page pinned at a
   * time: consecutive values inside one page are evaluated on the page itself in one call, an empty
   * value on an empty segment, and a value that crosses a page boundary on a copy of its bytes in
   * {@code crossing}'s scratch (a counted copy). Every range is bounded against the data first.
   */
  int filterRanges(
      MemorySegment ranges,
      MemorySegment validity,
      int from,
      int to,
      StringRangePredicate predicate,
      int[] kept,
      int passing,
      DecodeScratch crossing) {
    if (form != ValueForm.BYTES) {
      throw new IllegalStateException("filterRanges requires a byte body");
    }
    Segment segment = segmentArray[0];
    checkRanges(ranges, validity, from, to, segment.endValue);
    long pageBytes = segment.valuesPerPage();
    if (pageBytes == Long.MAX_VALUE) {
      return filterConstantRanges(
          segment, ranges, validity, from, to, predicate, kept, passing, crossing);
    }
    PageRange pageRange = segment.data.metadata().pageRange();
    int frame = -1;
    long pageStart = 0;
    long pageEnd = 0;
    int groupStart = from;
    try {
      for (int row = from; row < to; row++) {
        if (!Validity.isValid(validity, row)) {
          continue;
        }
        long start = ranges.get(NativeLayouts.LE_LONG, (long) row * 16);
        long end = ranges.get(NativeLayouts.LE_LONG, (long) row * 16 + 8);
        if (frame >= 0 && start >= pageStart && end <= pageEnd) {
          continue;
        }
        if (frame >= 0) {
          passing =
              predicate.filter(
                  frames.page(frame),
                  pageStart,
                  ranges,
                  validity,
                  0,
                  groupStart,
                  row,
                  kept,
                  passing);
          frames.unpin(frame);
          frame = -1;
        }
        long firstPage = start / pageBytes;
        if (end > start && (end - 1) / pageBytes == firstPage) {
          pageStart = firstPage * pageBytes;
          pageEnd = pageStart + pageBytes;
          frame = frames.pin(pageRange.startPageIdx() + (int) firstPage, pageRange);
          groupStart = row;
        } else {
          passing = filterOutsidePage(ranges, validity, row, predicate, kept, passing, crossing);
          groupStart = row + 1;
        }
      }
      if (frame >= 0) {
        passing =
            predicate.filter(
                frames.page(frame), pageStart, ranges, validity, 0, groupStart, to, kept, passing);
      }
    } finally {
      if (frame >= 0) {
        frames.unpin(frame);
      }
    }
    return passing;
  }

  /**
   * {@link #filterRanges} over a CONSTANT data body: the byte is written once into {@code
   * crossing}'s scratch, as long as the longest value, and each row is evaluated on it as if its
   * range started there. The fill is counted as a decode copy.
   */
  private int filterConstantRanges(
      Segment segment,
      MemorySegment ranges,
      MemorySegment validity,
      int from,
      int to,
      StringRangePredicate predicate,
      int[] kept,
      int passing,
      DecodeScratch crossing) {
    long longest = 0;
    for (int row = from; row < to; row++) {
      if (Validity.isValid(validity, row)) {
        longest =
            Math.max(
                longest,
                ranges.get(NativeLayouts.LE_LONG, (long) row * 16 + 8)
                    - ranges.get(NativeLayouts.LE_LONG, (long) row * 16));
      }
    }
    MemorySegment bytes = crossing.segment(DecodeScratch.STRING_CROSSING, Math.max(1, longest));
    fillBytes(bytes, 0, longest, (byte) segment.decodeOne(frames, metrics, 0));
    metrics.recordBytesCopied(CopyReason.DECODE, longest);
    for (int row = from; row < to; row++) {
      if (Validity.isValid(validity, row)) {
        long start = ranges.get(NativeLayouts.LE_LONG, (long) row * 16);
        passing = predicate.filter(bytes, start, ranges, validity, 0, row, row + 1, kept, passing);
      }
    }
    return passing;
  }

  /**
   * Writes {@code length} copies of {@code value} at {@code offset}, a word at a time; unlike a
   * slice's {@code fill}, it allocates no segment.
   */
  private static void fillBytes(MemorySegment target, long offset, long length, byte value) {
    long word = (value & 0xFFL) * 0x0101010101010101L;
    long end = offset + length;
    long at = offset;
    for (; at + Long.BYTES <= end; at += Long.BYTES) {
      target.set(ValueLayout.JAVA_LONG_UNALIGNED, at, word);
    }
    for (; at < end; at++) {
      target.set(ValueLayout.JAVA_BYTE, at, value);
    }
  }

  /** Bounds every non-null row's byte range of {@code [from, to)} against the data's length. */
  private void checkRanges(
      MemorySegment ranges, MemorySegment validity, int from, int to, long dataBytes) {
    for (int row = from; row < to; row++) {
      if (Validity.isValid(validity, row)) {
        long start = ranges.get(NativeLayouts.LE_LONG, (long) row * 16);
        long end = ranges.get(NativeLayouts.LE_LONG, (long) row * 16 + 8);
        if (start < 0 || end < start || end > dataBytes) {
          throw new FormatException(
              tableName
                  + " column "
                  + columnName
                  + ": byte range ["
                  + start
                  + ", "
                  + end
                  + ") leaves the "
                  + dataBytes
                  + "-byte dictionary data");
        }
      }
    }
  }

  /**
   * Evaluates row {@code row} alone on a copy of its bytes: an empty value, or one that crosses a
   * page boundary, copied page by page into decode scratch and counted as a decode copy.
   */
  private int filterOutsidePage(
      MemorySegment ranges,
      MemorySegment validity,
      int row,
      StringRangePredicate predicate,
      int[] kept,
      int passing,
      DecodeScratch crossing) {
    long start = ranges.get(NativeLayouts.LE_LONG, (long) row * 16);
    long end = ranges.get(NativeLayouts.LE_LONG, (long) row * 16 + 8);
    MemorySegment bytes = crossing.segment(DecodeScratch.STRING_CROSSING, Math.max(1, end - start));
    Segment segment = segmentArray[0];
    PageRange pageRange = segment.data.metadata().pageRange();
    long pageBytes = segment.valuesPerPage();
    long position = start;
    while (position < end) {
      long pageStart = position - position % pageBytes;
      long step = Math.min(end, pageStart + pageBytes) - position;
      int frame = frames.pin(pageRange.startPageIdx() + (int) (pageStart / pageBytes), pageRange);
      try {
        MemorySegment.copy(frames.page(frame), position - pageStart, bytes, position - start, step);
      } finally {
        frames.unpin(frame);
      }
      position += step;
    }
    if (end > start) {
      metrics.recordBytesCopied(CopyReason.DECODE, end - start);
    }
    return predicate.filter(bytes, start, ranges, validity, 0, row, row + 1, kept, passing);
  }

  /**
   * Copies one merged run of contiguous dictionary bytes out of a pinned page. A run shorter than
   * {@link #SHORT_RUN_BYTES} - a typical dictionary string - copies by two overlapping word or int
   * accesses that cover exactly its bytes, or by whole words and one overlapping last word: a bulk
   * copy of a few bytes spends most of its time in its overlap check (10 % of scenario node-bool),
   * and a byte loop costs a checked access per byte.
   */
  private static void copyRun(
      MemorySegment page, long offsetInPage, MemorySegment data, long target, long length) {
    if (length >= SHORT_RUN_BYTES) {
      MemorySegment.copy(page, offsetInPage, data, target, length);
    } else if (length >= Long.BYTES) {
      long last = length - Long.BYTES;
      for (long at = 0; at < last; at += Long.BYTES) {
        data.set(
            NativeLayouts.LE_LONG, target + at, page.get(NativeLayouts.LE_LONG, offsetInPage + at));
      }
      data.set(
          NativeLayouts.LE_LONG,
          target + last,
          page.get(NativeLayouts.LE_LONG, offsetInPage + last));
    } else if (length >= Integer.BYTES) {
      long last = length - Integer.BYTES;
      int first = page.get(NativeLayouts.LE_INT, offsetInPage);
      int end = page.get(NativeLayouts.LE_INT, offsetInPage + last);
      data.set(NativeLayouts.LE_INT, target, first);
      data.set(NativeLayouts.LE_INT, target + last, end);
    } else {
      for (long at = 0; at < length; at++) {
        data.set(
            ValueLayout.JAVA_BYTE, target + at, page.get(ValueLayout.JAVA_BYTE, offsetInPage + at));
      }
    }
  }

  /** Records one page run's copied bytes; a dictionary data value is one byte. */
  private void recordPageRun(long bytes) {
    metrics.recordBytesCopied(CopyReason.DECODE, bytes);
    metrics.recordValuesDecoded(bytes);
  }

  /**
   * The value-less segment of a list column chunk segment: its row domain and, when native stores
   * one, its null chunk; the values live in the list's child chunks.
   */
  static Segment parentSegment(
      StorageMetadata.ColumnChunkData data, long startValue, PagePins frames, ScanMetrics metrics) {
    Codec nullCodec =
        data.nullData() == null
            ? null
            : Codec.open(
                data.nullData().compression().compressionCode(),
                1,
                false,
                data.nullData(),
                data.sourceLocation());
    return new Segment(data, startValue, null, nullCodec, 0);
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

    /** The main codec's values per page, {@code Long.MAX_VALUE} for a zero-page body. */
    private final Codec nullCodec;

    private final int decodeWidth;

    /**
     * This ALP segment's validated exception index, {@code null} until the first patch; once per
     * segment. Segments are shared by every scan of the chunk. The field is plain on purpose: the
     * index is built from immutable file pages deterministically, a failing check throws without
     * setting it, a scan that misses another scan's write only builds it again, and its final
     * fields publish the array safely, so decoding takes no volatile access.
     */
    private AlpExceptionIndex exceptionIndex;

    private Segment(
        StorageMetadata.ColumnChunkData data,
        long startValue,
        Codec codec,
        Codec nullCodec,
        int decodeWidth) {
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
    }

    /**
     * Rejects a declared value count that the page range cannot hold, so every page index derived
     * from a value position stays inside the range and inside the {@code int} page domain.
     */
    private static void requirePagesHold(
        Codec codec, long numValues, PageRange range, String location, String body) {
      long valuesPerPage = codec.numValuesPerPage(NativeFormat.PAGE_SIZE);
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

    /** Whether native stores a null chunk for this segment. */
    boolean hasNulls() {
      return nullCodec != null;
    }

    /** The diagnostic source location of this segment. */
    String sourceLocation() {
      return data.sourceLocation();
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
      return codec.numValuesPerPage(NativeFormat.PAGE_SIZE);
    }

    /**
     * The segment position at or below {@code inSegment} where a decode block of the main codec
     * starts within its page ({@link Codec#blockValues()}); {@code inSegment} itself for a codec
     * without blocks or a zero-page body.
     */
    long blockStart(long inSegment) {
      int block = codec == null ? 1 : codec.blockValues();
      long perPage = valuesPerPage();
      if (block == 1 || perPage == Long.MAX_VALUE) {
        return inSegment;
      }
      return inSegment - inSegment % perPage % block;
    }

    /**
     * The segment position at or above the exclusive end {@code end} where a decode block of the
     * main codec ends, never past {@code end}'s page or the segment; {@code end} itself for a codec
     * without blocks or a zero-page body.
     */
    long blockEnd(long end) {
      int block = codec == null ? 1 : codec.blockValues();
      long perPage = valuesPerPage();
      if (block == 1 || perPage == Long.MAX_VALUE) {
        return end;
      }
      long offsetInPage = end % perPage;
      long partial = offsetInPage % block;
      if (partial == 0) {
        return end;
      }
      long pageEnd = end - offsetInPage + perPage;
      return Math.min(Math.min(end + block - partial, pageEnd), numValues());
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
      if (codec != null && codec.code() != CompressionType.CONSTANT.nativeCode()) {
        pages += data.metadata().pageRange().numPages();
      }
      if (data.nullData() != null
          && data.nullData().compression().compressionCode()
              != CompressionType.CONSTANT.nativeCode()) {
        pages += data.nullData().pageRange().numPages();
      }
      return pages;
    }

    /**
     * The floating statistics bound of a {@code FLOAT} or {@code DOUBLE} segment: native stores the
     * minimum and maximum of the non-null, non-NaN values as doubles in the low word whatever the
     * codec, a NaN for a segment of only NaN values, and zeros for one of only nulls.
     */
    double floatingBound(boolean min) {
      Int128 value =
          min ? data.metadata().compression().min() : data.metadata().compression().max();
      return Double.longBitsToDouble(value.low());
    }

    /**
     * Whether this segment's statistics prove the predicate set matches none of its rows. Bounds
     * are read as primitives in the column's value form; {@code UINT128} statistics are native
     * placeholders and never used.
     */
    boolean skippableBy(ColumnPredicateSet predicates, Column owner) {
      boolean skip =
          switch (owner.form) {
            case INTEGER -> {
              Int128 min = data.metadata().compression().min();
              Int128 max = data.metadata().compression().max();
              yield predicates.skipsIntegerRange(
                  Codecs.narrow(min, owner.signed), Codecs.narrow(max, owner.signed));
            }
            case FLOATING ->
                predicates.skipsFloatingRange(floatingBound(true), floatingBound(false));
            case WIDE -> {
              Int128 min = data.metadata().compression().min();
              Int128 max = data.metadata().compression().max();
              yield owner.signed
                  && predicates.skipsWideRange(min.low(), min.high(), max.low(), max.high());
            }
            case INTERVAL, BOOLEAN, STRING, BYTES, INTERNAL_ID, LIST, STRUCT -> false;
          };
      if (skip) {
        return true;
      }
      if (owner.form == ValueForm.INTERVAL) {
        return false;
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
      if (data.nullData().compression().compressionCode()
          != CompressionType.CONSTANT.nativeCode()) {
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
        PagePins frames,
        ScanMetrics metrics,
        long first,
        int count,
        MemorySegment dst,
        long dstByteOffset,
        int dstWidth,
        boolean toScratch) {
      decodeValues(frames, metrics, first, count, dst, dstByteOffset, dstWidth, toScratch, null);
    }

    /**
     * {@link #decodeValues(PagePins, ScanMetrics, long, int, MemorySegment, long, int, boolean)}
     * with the scan state's heap staging for bit-packed blocks ({@code unpack}, may be null).
     */
    void decodeValues(
        PagePins frames,
        ScanMetrics metrics,
        long first,
        int count,
        MemorySegment dst,
        long dstByteOffset,
        int dstWidth,
        boolean toScratch,
        UnpackScratch unpack) {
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
        patchAlpExceptions(frames, first, count, dst, dstByteOffset);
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
          codec.decode(frames.page(frame), offsetInPage, inPage, dst, at, dstWidth, unpack);
        } finally {
          frames.unpin(frame);
        }
        metrics.recordValuesDecoded(inPage);
        if (toScratch) {
          metrics.recordBytesDecodedToScratch((long) inPage * dstWidth);
        } else if (codec.code() == CompressionType.UNCOMPRESSED.nativeCode()) {
          metrics.recordBytesCopied(CopyReason.DECODE, (long) inPage * decodeWidth);
        } else {
          metrics.recordBytesDecompressed((long) inPage * decodeWidth);
        }
        position += inPage;
        at += (long) inPage * dstWidth;
        decoded += inPage;
      }
      patchAlpExceptions(frames, first, count, dst, dstByteOffset);
    }

    /**
     * Replaces the values of segment positions {@code [first, first + count)} that are ALP
     * exceptions, decoded at {@code dst} from {@code dstByteOffset}, with the exception records'
     * values. The first record at or past {@code first} is found by a binary search over the record
     * pages' first positions and then inside one pinned page; the records in range then follow in a
     * merge walk with one page pin per record page.
     */
    private void patchAlpExceptions(
        PagePins frames, long first, int count, MemorySegment dst, long dstByteOffset) {
      if (!(codec instanceof Codecs.Alp alp) || alp.exceptionCount() == 0 || count == 0) {
        return;
      }
      AlpExceptionIndex index = exceptionIndex;
      if (index == null) {
        index = validateAlpExceptions(frames, alp);
        exceptionIndex = index;
      }
      long end = first + count;
      long[] pageFirsts = index.pageFirstPositions();
      if (end <= pageFirsts[0] || first > index.lastPosition()) {
        return;
      }
      int width = alp.valueWidth();
      int perPage = alp.recordsPerPage();
      int recordBytes = Codecs.Alp.recordBytes(width);
      // The last record page starting below first holds the first record at or past it, or that
      // record starts the next page; one pin finds it.
      int pagesBelow = 0;
      int pagesAbove = pageFirsts.length;
      while (pagesBelow < pagesAbove) {
        int middle = (pagesBelow + pagesAbove) >>> 1;
        if (pageFirsts[middle] < first) {
          pagesBelow = middle + 1;
        } else {
          pagesAbove = middle;
        }
      }
      int record = Math.max(0, pagesBelow - 1) * perPage;
      int recordsEnd = Math.min(alp.exceptionCount(), record + perPage);
      PageRange range = data.metadata().pageRange();
      int searchFrame = frames.pin(exceptionPage(alp, record), range);
      try {
        MemorySegment searchPage = frames.page(searchFrame);
        int high = recordsEnd;
        while (record < high) {
          int middle = (record + high) >>> 1;
          long at = (long) (middle % perPage) * recordBytes + width;
          if ((searchPage.get(NativeLayouts.LE_INT, at) & 0xFFFFFFFFL) < first) {
            record = middle + 1;
          } else {
            high = middle;
          }
        }
      } finally {
        frames.unpin(searchFrame);
      }
      while (record < alp.exceptionCount()) {
        int frame = frames.pin(exceptionPage(alp, record), range);
        try {
          MemorySegment page = frames.page(frame);
          int pageEnd = Math.min(alp.exceptionCount(), (record / perPage + 1) * perPage);
          for (; record < pageEnd; record++) {
            long at = (long) (record % perPage) * recordBytes;
            long position = page.get(NativeLayouts.LE_INT, at + width) & 0xFFFFFFFFL;
            if (position >= end) {
              return;
            }
            long target = dstByteOffset + (position - first) * width;
            // One typed access per exception: a bulk copy of 4 or 8 bytes spends most of its time
            // in its overlap check (20 % of scenario node-double).
            if (width == Long.BYTES) {
              dst.set(NativeLayouts.LE_LONG, target, page.get(NativeLayouts.LE_LONG, at));
            } else if (width == Integer.BYTES) {
              dst.set(NativeLayouts.LE_INT, target, page.get(NativeLayouts.LE_INT, at));
            } else {
              MemorySegment.copy(page, at, dst, target, width);
            }
          }
        } finally {
          frames.unpin(frame);
        }
      }
    }

    /** The page index holding exception record {@code record}. */
    private int exceptionPage(Codecs.Alp alp, int record) {
      PageRange range = data.metadata().pageRange();
      return range.startPageIdx()
          + range.numPages()
          - alp.exceptionPages()
          + record / alp.recordsPerPage();
    }

    /**
     * The first exception position of every exception record page and the last position, built
     * while the records are validated.
     */
    private record AlpExceptionIndex(long[] pageFirstPositions, long lastPosition) {}

    /**
     * Native keeps exception records sorted by position (InMemoryExceptionChunk::finalize) and
     * rejects a position past the chunk; the merge walk relies on both, so they are checked over
     * every record before the first patch, which also indexes the record pages.
     */
    private AlpExceptionIndex validateAlpExceptions(PagePins frames, Codecs.Alp alp) {
      PageRange range = data.metadata().pageRange();
      int perPage = alp.recordsPerPage();
      int recordBytes = Codecs.Alp.recordBytes(alp.valueWidth());
      long[] pageFirsts = new long[Math.ceilDiv(alp.exceptionCount(), perPage)];
      long previous = -1;
      int record = 0;
      while (record < alp.exceptionCount()) {
        int frame = frames.pin(exceptionPage(alp, record), range);
        try {
          MemorySegment page = frames.page(frame);
          int pageEnd = Math.min(alp.exceptionCount(), (record / perPage + 1) * perPage);
          for (; record < pageEnd; record++) {
            long at = (long) (record % perPage) * recordBytes + alp.valueWidth();
            long position = page.get(NativeLayouts.LE_INT, at) & 0xFFFFFFFFL;
            if (position <= previous || position >= data.numValues()) {
              throw new FormatException(
                  data.sourceLocation()
                      + ": ALP exception "
                      + record
                      + " at position "
                      + position
                      + (position >= data.numValues()
                          ? " lies past the segment's " + data.numValues() + " values"
                          : " does not follow position " + previous));
            }
            if (record % perPage == 0) {
              pageFirsts[record / perPage] = position;
            }
            previous = position;
          }
        } finally {
          frames.unpin(frame);
        }
      }
      return new AlpExceptionIndex(pageFirsts, previous);
    }

    /** Decodes {@code count} boolean values starting {@code first} into the bitmap at a bit. */
    void decodeBooleans(
        PagePins frames,
        ScanMetrics metrics,
        long first,
        int count,
        MemorySegment dst,
        long dstBit) {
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
    boolean decodeNulls(
        PagePins frames,
        ScanMetrics metrics,
        long first,
        int count,
        MemorySegment validity,
        long dstBit) {
      long valuesPerPage = nullCodec.numValuesPerPage(NativeFormat.PAGE_SIZE);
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

    /**
     * Decodes the group of column positions starting at slot {@code from} of {@code positions} that
     * lie in the page of this segment holding the first one, into the same slots of {@code dst},
     * with one pin and one codec call; returns the slot after the group. The group's slots are
     * rewritten to in-page offsets before the codec reads them.
     */
    int gather(
        PagePins frames,
        ScanMetrics metrics,
        MemorySegment positions,
        int from,
        int count,
        MemorySegment dst) {
      long valuesPerPage = valuesPerPage();
      long first = positions.get(NativeLayouts.LE_LONG, (long) from * 8) - startValue;
      // A constant body is one zero-page group spanning the whole segment.
      long pageFirst = valuesPerPage == Long.MAX_VALUE ? 0 : first - first % valuesPerPage;
      long pageStart = startValue + pageFirst;
      long pageEnd =
          valuesPerPage == Long.MAX_VALUE
              ? endValue
              : Math.min(endValue, pageStart + valuesPerPage);
      int end = from;
      while (end < count) {
        long position = positions.get(NativeLayouts.LE_LONG, (long) end * 8);
        if (position < pageStart || position >= pageEnd) {
          break;
        }
        positions.set(NativeLayouts.LE_LONG, (long) end * 8, position - pageStart);
        end++;
      }
      int group = end - from;
      if (valuesPerPage == Long.MAX_VALUE) {
        // Zero-page constant body: fill without touching a page.
        codec.gather(null, positions, from, group, dst, (long) from * 8);
      } else {
        PageRange range = data.metadata().pageRange();
        int frame = frames.pin(range.startPageIdx() + (int) (pageFirst / valuesPerPage), range);
        try {
          codec.gather(frames.page(frame), positions, from, group, dst, (long) from * 8);
        } finally {
          frames.unpin(frame);
        }
      }
      metrics.recordValuesDecoded(group);
      return end;
    }

    /** The single value at {@code position} within this segment. */
    long decodeOne(PagePins frames, ScanMetrics metrics, long position) {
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
