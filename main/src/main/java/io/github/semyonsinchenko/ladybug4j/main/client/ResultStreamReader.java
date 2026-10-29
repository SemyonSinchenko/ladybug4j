package io.github.semyonsinchenko.ladybug4j.main.client;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.processor.CollectedTable.PublishedBuffer;
import io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.compression.NoCompressionCodec;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.ipc.message.ArrowFieldNode;
import org.apache.arrow.vector.ipc.message.ArrowRecordBatch;
import org.apache.arrow.vector.types.pojo.Schema;

/**
 * The Arrow reader behind an exported stream: it walks the export's tables in order and cuts each
 * into batches of at most {@link #EXPORT_BATCH_ROWS} rows, never spanning two tables. Every buffer
 * of a batch is a view of an export-held buffer, loaded through the reader's one reused root and
 * loader; producing a batch allocates no native memory and a constant number of objects per column.
 *
 * <p>A batch starts at a multiple of 64 rows of its table, so its validity and bit buffers start at
 * a byte boundary and its values at a word boundary, as Arrow Java needs: it exports every buffer
 * with offset 0. String offsets stay absolute, so a string batch's bytes view starts at the table's
 * first byte and its first offset is generally not zero, which the Arrow format allows.
 *
 * <p>Threading: batches are produced on the consumer's calling thread, one at a time.
 */
final class ResultStreamReader extends ArrowReader {

  /** The maximum rows of a batch; a multiple of 64. */
  static final int EXPORT_BATCH_ROWS = 65_536;

  /** How one column's buffers become Arrow buffers. */
  enum Layout {
    /** {@code int64}: validity and 8-byte values. */
    FIXED_8,
    /** {@code int32} or {@code date32}: validity and 4-byte values. */
    FIXED_4,
    /** {@code bool}: validity and packed value bits. */
    BITS,
    /** {@code large_utf8}: validity, absolute {@code int64} offsets, and bytes. */
    LARGE_UTF8,
    /** {@code struct<offset: int64, table: int64>}: validity; children with all-valid bitmaps. */
    ID_STRUCT
  }

  /**
   * One column of an exported table. {@code values} holds the fixed-width values, the packed bits,
   * the string bytes, or the node offsets of an internal ID; {@code offsets} the string offsets;
   * {@code tableIds} and {@code childValidity} the table IDs and the all-valid child bitmap of an
   * internal ID. Buffers a layout does not use are {@code null}.
   */
  record Column(
      Layout layout,
      PublishedBuffer validity,
      PublishedBuffer values,
      PublishedBuffer offsets,
      PublishedBuffer tableIds,
      PublishedBuffer childValidity) {}

  /** One exported table with at least one row; its columns follow the schema's fields. */
  record Table(long rows, List<Column> columns) {}

  private final Schema schema;
  private final List<Table> tables;
  private final ExportedResult export;

  /** Reused per batch: the record batch keeps the lists only until it is closed after the load. */
  private final List<ArrowFieldNode> nodes = new ArrayList<>();

  private final List<ArrowBuf> buffers = new ArrayList<>();
  private int table;
  private long start;

  ResultStreamReader(
      BufferAllocator allocator, Schema schema, List<Table> tables, ExportedResult export) {
    super(allocator);
    this.schema = schema;
    this.tables = List.copyOf(tables);
    this.export = export;
  }

  /** The lifetime of the export this reader produces. */
  ExportedResult export() {
    return export;
  }

  @Override
  public boolean loadNextBatch() throws IOException {
    if (export.cancelled()) {
      throw new CancelledException();
    }
    // Initializes the root and the loader on the first call.
    getVectorSchemaRoot();
    if (table == tables.size()) {
      return false;
    }
    Table current = tables.get(table);
    int rows = (int) Math.min(EXPORT_BATCH_ROWS, current.rows() - start);
    ArrowRecordBatch batch;
    try {
      for (Column column : current.columns()) {
        addColumn(column, start, rows);
      }
      // The record batch takes over the views' first references and drops them when closed.
      batch =
          new ArrowRecordBatch(
              rows, nodes, buffers, NoCompressionCodec.DEFAULT_BODY_COMPRESSION, null, true, false);
    } catch (RuntimeException | Error failure) {
      for (ArrowBuf buffer : buffers) {
        buffer.close();
      }
      nodes.clear();
      buffers.clear();
      throw failure;
    }
    try {
      loadRecordBatch(batch);
    } finally {
      nodes.clear();
      buffers.clear();
    }
    start += rows;
    if (start == current.rows()) {
      table++;
      start = 0;
    }
    return true;
  }

  /** Appends the field nodes and buffer views of rows {@code [s, s + n)} of {@code column}. */
  private void addColumn(Column column, long s, int n) {
    long bitmapStart = s >>> 3;
    long bitmapBytes = (n + 7L) >>> 3;
    nodes.add(new ArrowFieldNode(n, n - validCount(column.validity().segment(), s, n)));
    buffers.add(export.view(column.validity().retain(), bitmapStart, bitmapBytes));
    switch (column.layout()) {
      case FIXED_8 -> buffers.add(export.view(column.values().retain(), s << 3, (long) n << 3));
      case FIXED_4 -> buffers.add(export.view(column.values().retain(), s << 2, (long) n << 2));
      case BITS -> buffers.add(export.view(column.values().retain(), bitmapStart, bitmapBytes));
      case LARGE_UTF8 -> {
        long end = column.offsets().segment().get(NativeLayouts.LE_LONG, (s + n) << 3);
        buffers.add(export.view(column.offsets().retain(), s << 3, (n + 1L) << 3));
        buffers.add(export.view(column.values().retain(), 0, end));
      }
      case ID_STRUCT -> {
        nodes.add(new ArrowFieldNode(n, 0));
        buffers.add(export.view(column.childValidity().retain(), bitmapStart, bitmapBytes));
        buffers.add(export.view(column.values().retain(), s << 3, (long) n << 3));
        nodes.add(new ArrowFieldNode(n, 0));
        buffers.add(export.view(column.childValidity().retain(), bitmapStart, bitmapBytes));
        buffers.add(export.view(column.tableIds().retain(), s << 3, (long) n << 3));
      }
    }
  }

  /**
   * The set bits of {@code validity} in {@code [s, s + n)}, word at a time; {@code s} is a multiple
   * of 64, and bits past a table's rows are zero, so the last partial word needs no mask.
   */
  static long validCount(MemorySegment validity, long s, int n) {
    long first = s >>> 6;
    long words = (n + 63L) >>> 6;
    long valid = 0;
    for (long w = 0; w < words; w++) {
      valid += Long.bitCount(validity.get(NativeLayouts.LE_LONG, (first + w) << 3));
    }
    return valid;
  }

  /**
   * The failure of a batch request after a cancel. Arrow Java's stream exporter reports it as
   * {@code get_next} error {@code EIO} with {@code toString()} as the {@code get_last_error} text,
   * so that text is the message alone and starts with the stable diagnostic.
   */
  private static final class CancelledException extends IOException {

    CancelledException() {
      super(QueryExecutionException.CANCELLED + ": the exported result was cancelled");
    }

    @Override
    public String toString() {
      return getMessage();
    }
  }

  @Override
  public long bytesRead() {
    return 0;
  }

  @Override
  protected void closeReadSource() {
    export.streamReleased();
  }

  @Override
  protected Schema readSchema() {
    return schema;
  }
}
