package io.github.semyonsinchenko.ladybug4j.main.client;

import io.github.semyonsinchenko.ladybug4j.api.ClientErrorCodes;
import io.github.semyonsinchenko.ladybug4j.api.ClientException;
import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.vector.NestedPublication;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch.PublishedBuffer;
import java.io.IOException;
import java.lang.foreign.MemorySegment;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.arrow.memory.ArrowBuf;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.compression.NoCompressionCodec;
import org.apache.arrow.vector.ipc.ArrowReader;
import org.apache.arrow.vector.ipc.message.ArrowFieldNode;
import org.apache.arrow.vector.ipc.message.ArrowRecordBatch;
import org.apache.arrow.vector.types.pojo.Schema;

/**
 * The Arrow reader behind an exported stream: each batch request takes the next batch from its
 * {@link BatchSource} and exports exactly that batch as one Arrow array. Every buffer of an array
 * is a whole-batch view, starting at offset 0, of a buffer its export holds: a result batch's own
 * buffer, or one the export allocated; a nested column's buffers are the bounded ranges its
 * publication names, node by node in schema preorder. Arrays are loaded through the reader's one
 * reused root and loader; producing one allocates no native memory beyond its packed Boolean
 * bitmaps and widened decimal values, and a constant number of objects per column and per nested
 * schema node.
 *
 * <p>A failure of the source becomes an {@link IOException} whose text starts with the failure's
 * stable diagnostic; Arrow Java's stream exporter reports it as {@code get_next} error {@code EIO}
 * with that text from {@code get_last_error}.
 *
 * <p>Threading: one batch request at a time. A request that starts while another one waits or loads
 * fails at once with the client invalid-state text and leaves the other one alone.
 */
final class ResultStreamReader extends ArrowReader {

  /** How one column's buffers become Arrow buffers. */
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

  private final Schema schema;
  private final ExportedResult export;
  private final AtomicBoolean consuming = new AtomicBoolean();

  /** Reused per batch: the record batch keeps the lists only until it is closed after the load. */
  private final List<ArrowFieldNode> nodes = new ArrayList<>();

  private final List<ArrowBuf> buffers = new ArrayList<>();

  ResultStreamReader(BufferAllocator allocator, Schema schema, ExportedResult export) {
    super(allocator);
    this.schema = schema;
    this.export = export;
  }

  /** The lifetime of the export this reader produces. */
  ExportedResult export() {
    return export;
  }

  @Override
  public boolean loadNextBatch() throws IOException {
    if (!consuming.compareAndSet(false, true)) {
      throw new StreamException(
          ClientErrorCodes.INVALID_STATE + ": another batch request of this stream is in progress");
    }
    try {
      // Initializes the root and the loader on the first call.
      getVectorSchemaRoot();
      ExportedResult.Batch batch = export.begin();
      try {
        Table table;
        try {
          table = export.source().next(batch);
        } catch (RuntimeException failure) {
          throw new StreamException(failure);
        }
        if (table == null) {
          return false;
        }
        load(table, batch);
        return true;
      } finally {
        batch.built();
      }
    } finally {
      consuming.set(false);
    }
  }

  private void load(Table table, ExportedResult.Batch batch) {
    int rows = (int) table.rows();
    ArrowRecordBatch recordBatch;
    try {
      for (Column column : table.columns()) {
        addColumn(column, rows, batch);
      }
      // The record batch takes over the views' first references and drops them when closed.
      recordBatch =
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
      loadRecordBatch(recordBatch);
    } finally {
      nodes.clear();
      buffers.clear();
    }
  }

  /** Appends the field nodes and whole-batch buffer views of {@code column}. */
  private void addColumn(Column column, int n, ExportedResult.Batch batch) {
    if (column.layout() == Layout.NESTED) {
      addNested(column, batch);
      return;
    }
    long bitmapBytes = (n + 7L) >>> 3;
    nodes.add(new ArrowFieldNode(n, n - validCount(column.validity().segment(), n)));
    buffers.add(view(column.validity(), batch, bitmapBytes));
    switch (column.layout()) {
      case FIXED_16 -> buffers.add(view(column.values(), batch, (long) n << 4));
      case FIXED_8 -> buffers.add(view(column.values(), batch, (long) n << 3));
      case FIXED_4 -> buffers.add(view(column.values(), batch, (long) n << 2));
      case FIXED_2 -> buffers.add(view(column.values(), batch, (long) n << 1));
      case FIXED_1 -> buffers.add(view(column.values(), batch, n));
      case BITS -> buffers.add(view(column.values(), batch, bitmapBytes));
      case LARGE_UTF8 -> {
        buffers.add(view(column.offsets(), batch, (n + 1L) << 3));
        buffers.add(view(column.values(), batch, column.bytes()));
      }
      case ID_STRUCT -> {
        nodes.add(new ArrowFieldNode(n, 0));
        buffers.add(view(column.childValidity(), batch, bitmapBytes));
        buffers.add(view(column.values(), batch, (long) n << 3));
        nodes.add(new ArrowFieldNode(n, 0));
        buffers.add(view(column.childValidity(), batch, bitmapBytes));
        buffers.add(view(column.tableIds(), batch, (long) n << 3));
      }
      case NESTED -> throw new AssertionError("nested columns are added by addNested");
    }
  }

  /**
   * Appends the field nodes and bounded buffer views of a nested column, node by node in schema
   * preorder: each node's published null count and its buffers in C Data order. An absent validity
   * slot of a non-nullable node is Arrow's empty buffer; an internal-ID leaf becomes a struct of
   * its {@code offset} and {@code table} arrays over the shared all-valid child bitmap.
   */
  private void addNested(Column column, ExportedResult.Batch batch) {
    for (NestedPublication.Node node : column.nodes()) {
      long length = node.length();
      List<NestedPublication.Buffer> parts = node.buffers();
      nodes.add(new ArrowFieldNode(length, node.nullCount()));
      switch (node.layout().form()) {
        case INTERNAL_ID -> {
          long bitmapBytes = (length + 7) >>> 3;
          buffers.add(view(parts.get(0), batch));
          nodes.add(new ArrowFieldNode(length, 0));
          buffers.add(view(column.childValidity(), batch, bitmapBytes));
          buffers.add(view(parts.get(2), batch));
          nodes.add(new ArrowFieldNode(length, 0));
          buffers.add(view(column.childValidity(), batch, bitmapBytes));
          buffers.add(view(parts.get(1), batch));
        }
        case FIXED_WIDTH, BOOLEAN, UTF8, LIST, FIXED_LIST, STRUCT, DENSE_UNION -> {
          for (int b = 0; b < parts.size(); b++) {
            buffers.add(view(parts.get(b), batch));
          }
        }
        case UNSUPPORTED -> throw new AssertionError("unsupported layouts are never published");
      }
    }
  }

  /** A view of the first {@code length} bytes of {@code buffer}, at its offset in its retain. */
  private static ArrowBuf view(PublishedBuffer buffer, ExportedResult.Batch batch, long length) {
    return batch.view(buffer.retain(), buffer.offset(), length);
  }

  private ArrowBuf view(NestedPublication.Buffer part, ExportedResult.Batch batch) {
    return part.retain() == null
        ? allocator.getEmpty()
        : batch.view(part.retain(), part.offset(), part.length());
  }

  /**
   * The set bits of {@code validity} in {@code [0, n)}, word at a time; bits past a batch's rows
   * are zero, so the last partial word needs no mask.
   */
  static long validCount(MemorySegment validity, int n) {
    long words = (n + 63L) >>> 6;
    long valid = 0;
    for (long w = 0; w < words; w++) {
      valid += Long.bitCount(validity.get(NativeLayouts.LE_LONG, w << 3));
    }
    return valid;
  }

  /**
   * The failure of a batch request. Arrow Java's stream exporter reports it as {@code get_next}
   * error {@code EIO} with {@code toString()} as the {@code get_last_error} text, so that text is
   * the message alone and starts with the stable diagnostic.
   */
  static final class StreamException extends IOException {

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
