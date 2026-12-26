package io.github.semyonsinchenko.ladybug4j.main.client;

import io.github.semyonsinchenko.ladybug4j.api.ClientErrorCodes;
import io.github.semyonsinchenko.ladybug4j.api.ClientException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.memory.ArrowCData;
import io.github.semyonsinchenko.ladybug4j.common.vector.NestedPublication;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch.PublishedBuffer;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The producer behind an exported stream: each {@code get_next} takes the next batch from its
 * {@link BatchSource} and exports exactly that batch as one {@code +s} array of its columns. Every
 * buffer of an array is a range of a buffer its export holds: a result batch's own buffer, or one
 * the export allocated; a nested column's buffers are the bounded ranges its publication names,
 * node by node in schema preorder. Producing one array allocates no native memory beyond its packed
 * Boolean bitmaps, converted values, and one block of C structs, and a constant number of objects
 * per column and per nested schema node.
 *
 * <p>A failure of the source becomes the {@code get_next} error {@code EIO} whose {@code
 * get_last_error} text starts with the failure's stable diagnostic.
 *
 * <p>Threading: one batch request at a time. A request that starts while another one runs fails at
 * once with the client invalid-state text and leaves the other one alone.
 */
final class ResultStream implements ArrowCData.Stream {

  /** How one column's buffers become C Data buffers. */
  enum Layout {
    /** {@code decimal128(p, s)}, {@code INT128} included: validity and 16-byte values. */
    FIXED_16,
    /** {@code int64}, {@code uint64}, {@code float64}, or a timestamp: validity and 8 bytes. */
    FIXED_8,
    /** {@code int32}, {@code uint32}, {@code float32}, or {@code date32}: validity and 4 bytes. */
    FIXED_4,
    /** {@code int16} or {@code uint16}: validity and 2-byte values. */
    FIXED_2,
    /** {@code int8} or {@code uint8}: validity and 1-byte values. */
    FIXED_1,
    /** {@code bool}: validity and packed value bits. */
    BITS,
    /** {@code large_utf8}: validity, {@code int64} offsets from zero, and bytes. */
    LARGE_UTF8,
    /** {@code struct<offset: int64, table: int64>}: validity; children with all-valid bitmaps. */
    ID_STRUCT,
    /**
     * A list, fixed-size list, struct, or dense union: {@link Column#nodes()} in schema preorder;
     * an internal-ID node becomes the {@code ID_STRUCT} struct with {@code childValidity} children.
     */
    NESTED
  }

  /**
   * One column of an exported batch. {@code values} holds the fixed-width values, the packed bits,
   * the string bytes, or the node offsets of an internal ID; {@code offsets} the string offsets;
   * {@code tableIds} and {@code childValidity} the table IDs and the all-valid child bitmap of an
   * internal ID. Buffers a layout does not use are {@code null}. {@code bytes} is the length of a
   * string column's bytes. {@code nodes} is the published value tree of a {@code NESTED} column,
   * whose internal-ID leaves use {@code childValidity}, sized for the longest of them.
   */
  record Column(
      Layout layout,
      PublishedBuffer validity,
      PublishedBuffer values,
      PublishedBuffer offsets,
      PublishedBuffer tableIds,
      PublishedBuffer childValidity,
      long bytes,
      List<NestedPublication.Node> nodes) {

    /** A scalar column. */
    Column(
        Layout layout,
        PublishedBuffer validity,
        PublishedBuffer values,
        PublishedBuffer offsets,
        PublishedBuffer tableIds,
        PublishedBuffer childValidity,
        long bytes) {
      this(layout, validity, values, offsets, tableIds, childValidity, bytes, null);
    }
  }

  /** One exported batch; its columns follow the schema's fields. */
  record Table(long rows, List<Column> columns) {}

  private final ArrowCData.Schema schema;
  private final ExportedResult export;
  private final AtomicBoolean consuming = new AtomicBoolean();

  ResultStream(ArrowCData.Schema schema, ExportedResult export) {
    this.schema = schema;
    this.export = export;
  }

  /** The lifetime of the export this stream produces. */
  ExportedResult export() {
    return export;
  }

  @Override
  public ArrowCData.Schema schema() {
    return schema;
  }

  @Override
  public ArrowCData.Batch next() {
    if (!consuming.compareAndSet(false, true)) {
      throw new StreamException(
          ClientErrorCodes.INVALID_STATE + ": another batch request of this stream is in progress");
    }
    try {
      ExportedResult.Batch batch = export.begin();
      try {
        Table table;
        try {
          table = export.source().next(batch);
        } catch (RuntimeException failure) {
          throw new StreamException(failure);
        }
        if (table == null) {
          return null;
        }
        return batch.exported(array(table, batch));
      } finally {
        batch.built();
      }
    } finally {
      consuming.set(false);
    }
  }

  @Override
  public void release() {
    export.streamReleased();
  }

  private static ArrowCData.Array array(Table table, ExportedResult.Batch batch) {
    long rows = table.rows();
    List<ArrowCData.Array> columns = new ArrayList<>(table.columns().size());
    for (Column column : table.columns()) {
      columns.add(column(column, rows));
    }
    return new ArrowCData.Array(rows, 0, List.of(ArrowCData.Buffer.NONE), columns);
  }

  /** The array of {@code column} over the buffers its batch holds. */
  private static ArrowCData.Array column(Column column, long n) {
    if (column.layout() == Layout.NESTED) {
      int[] next = {0};
      return nested(column, next);
    }
    long bitmapBytes = (n + 7) >>> 3;
    long nullCount = n - validCount(column.validity().segment(), n);
    ArrowCData.Buffer validity = buffer(column.validity(), bitmapBytes);
    return switch (column.layout()) {
      case FIXED_16 -> fixed(n, nullCount, validity, buffer(column.values(), n << 4));
      case FIXED_8 -> fixed(n, nullCount, validity, buffer(column.values(), n << 3));
      case FIXED_4 -> fixed(n, nullCount, validity, buffer(column.values(), n << 2));
      case FIXED_2 -> fixed(n, nullCount, validity, buffer(column.values(), n << 1));
      case FIXED_1 -> fixed(n, nullCount, validity, buffer(column.values(), n));
      case BITS -> fixed(n, nullCount, validity, buffer(column.values(), bitmapBytes));
      case LARGE_UTF8 ->
          new ArrowCData.Array(
              n,
              nullCount,
              List.of(
                  validity,
                  buffer(column.offsets(), (n + 1) << 3),
                  buffer(column.values(), column.bytes())),
              List.of());
      case ID_STRUCT ->
          internalId(
              n,
              nullCount,
              validity,
              buffer(column.childValidity(), bitmapBytes),
              buffer(column.values(), n << 3),
              buffer(column.tableIds(), n << 3));
      case NESTED -> throw new AssertionError("nested columns are built by nested");
    };
  }

  private static ArrowCData.Array fixed(
      long n, long nullCount, ArrowCData.Buffer validity, ArrowCData.Buffer values) {
    return new ArrowCData.Array(n, nullCount, List.of(validity, values), List.of());
  }

  /** {@code struct<offset: int64, table: int64>} over the shared all-valid child bitmap. */
  private static ArrowCData.Array internalId(
      long n,
      long nullCount,
      ArrowCData.Buffer validity,
      ArrowCData.Buffer childValidity,
      ArrowCData.Buffer offsets,
      ArrowCData.Buffer tables) {
    return new ArrowCData.Array(
        n,
        nullCount,
        List.of(validity),
        List.of(
            new ArrowCData.Array(n, 0, List.of(childValidity, offsets), List.of()),
            new ArrowCData.Array(n, 0, List.of(childValidity, tables), List.of())));
  }

  /**
   * The array of the published node {@code next[0]} of a nested column and its descendants, which
   * follow it in schema preorder; each node's buffers are in C Data order, an absent validity slot
   * of a non-nullable node the {@code NULL} pointer.
   */
  private static ArrowCData.Array nested(Column column, int[] next) {
    NestedPublication.Node node = column.nodes().get(next[0]++);
    long length = node.length();
    List<NestedPublication.Buffer> parts = node.buffers();
    return switch (node.layout().form()) {
      case INTERNAL_ID ->
          internalId(
              length,
              node.nullCount(),
              buffer(parts.get(0)),
              buffer(column.childValidity(), (length + 7) >>> 3),
              buffer(parts.get(2)),
              buffer(parts.get(1)));
      case FIXED_WIDTH, BOOLEAN, UTF8, LIST, FIXED_LIST, STRUCT, DENSE_UNION -> {
        List<ArrowCData.Buffer> buffers = new ArrayList<>(parts.size());
        for (NestedPublication.Buffer part : parts) {
          buffers.add(buffer(part));
        }
        int childCount = node.layout().children().size();
        List<ArrowCData.Array> children = new ArrayList<>(childCount);
        for (int c = 0; c < childCount; c++) {
          children.add(nested(column, next));
        }
        yield new ArrowCData.Array(length, node.nullCount(), buffers, children);
      }
      case UNSUPPORTED -> throw new AssertionError("unsupported layouts are never published");
    };
  }

  /** The first {@code length} bytes of {@code buffer}, at its offset in its retain. */
  private static ArrowCData.Buffer buffer(PublishedBuffer buffer, long length) {
    return new ArrowCData.Buffer(buffer.retain(), buffer.offset(), length);
  }

  private static ArrowCData.Buffer buffer(NestedPublication.Buffer part) {
    return part.retain() == null
        ? ArrowCData.Buffer.NONE
        : new ArrowCData.Buffer(part.retain(), part.offset(), part.length());
  }

  /**
   * The set bits of {@code validity} in {@code [0, n)}, word at a time; bits past a batch's rows
   * are zero, so the last partial word needs no mask.
   */
  static long validCount(MemorySegment validity, long n) {
    long words = (n + 63L) >>> 6;
    long valid = 0;
    for (long w = 0; w < words; w++) {
      valid += Long.bitCount(validity.get(NativeLayouts.LE_LONG, w << 3));
    }
    return valid;
  }

  /**
   * The failure of a batch request; its message is the {@code get_last_error} text, which starts
   * with the stable diagnostic.
   */
  static final class StreamException extends RuntimeException {

    StreamException(String message) {
      super(message);
    }

    StreamException(RuntimeException failure) {
      super(text(failure), failure);
    }

    private static String text(RuntimeException failure) {
      ClientException client = ClientErrors.map(failure);
      String message = client.getMessage() == null ? "" : client.getMessage();
      return message.startsWith(client.code()) ? message : client.code() + ": " + message;
    }

    @Override
    public String toString() {
      return getMessage();
    }
  }
}
