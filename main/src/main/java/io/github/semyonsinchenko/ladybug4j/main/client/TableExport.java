package io.github.semyonsinchenko.ladybug4j.main.client;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.NativeLayouts;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemorySizes;
import io.github.semyonsinchenko.ladybug4j.processor.ResultBatch.PublishedBuffer;
import io.github.semyonsinchenko.ladybug4j.processor.ResultHolder;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * Writes a {@link ClientTable} into Arrow-layout buffers owned by an export, so session tables
 * reach the consumer through the same stream path as query results: {@code INT64} values, {@code
 * BOOL} bits, and {@code STRING} {@code int64} offsets plus UTF-8 bytes, each with a validity
 * bitmap whose bits past the rows are zero. The table is diagnostics-sized, so it is written in one
 * pass from the heap into one batch, and these copies are not counted as result copies.
 */
final class TableExport {

  private TableExport() {}

  /**
   * The stream of {@code table}, whose bytes are held in {@code CLIENT_RESULTS} under {@code export
   * <name>} until the stream and its batches are released. A table without rows allocates nothing
   * and yields only its schema.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException {@link
   *     io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException#MEMORY_LIMIT} if the
   *     bytes are denied; nothing stays allocated
   */
  static ResultStreamReader stream(ClientTable table, String name, MemoryManager memory) {
    List<String> names = new ArrayList<>(table.columns().size());
    List<LogicalTypeId> types = new ArrayList<>(table.columns().size());
    for (ClientTable.Column column : table.columns()) {
      names.add(column.name());
      types.add(
          switch (column.type()) {
            case STRING -> LogicalTypeId.STRING;
            case INT64 -> LogicalTypeId.INT64;
            case BOOL -> LogicalTypeId.BOOL;
          });
    }
    var schema = ArrowExport.schema(names, types);
    ArrowExport.ensureLoaded();
    ResultHolder holder = ArrowExport.openHolder(memory, "export " + name);
    FixedSource source = new FixedSource();
    ExportedResult export = new ExportedResult(memory, source, holder, ArrowExport.allocator());
    try {
      source.table = table.rowCount() == 0 ? null : write(table, export);
      return new ResultStreamReader(ArrowExport.allocator(), schema, export);
    } catch (RuntimeException | Error failure) {
      export.abandon(false);
      throw ArrowExport.managed(failure);
    }
  }

  /** The one batch of a session table, whose buffers the export owns until it closes. */
  private static final class FixedSource implements BatchSource {

    private ResultStreamReader.Table table;

    @Override
    public ResultStreamReader.Table next(ExportedResult.Batch into) {
      ResultStreamReader.Table next = table;
      table = null;
      return next;
    }

    @Override
    public void release() {}
  }

  private static ResultStreamReader.Table write(ClientTable table, ExportedResult export) {
    int rows = table.rowCount();
    List<ResultStreamReader.Column> columns = new ArrayList<>(table.columns().size());
    for (ClientTable.Column column : table.columns()) {
      PublishedBuffer validity = export.allocate(ArrowExport.bitmapBytes(rows));
      columns.add(
          switch (column.type()) {
            case INT64 -> {
              ArrowExport.setValid(validity.segment(), rows);
              long[] values = (long[]) column.values();
              PublishedBuffer buffer = export.allocate((long) rows * Long.BYTES);
              MemorySegment segment = buffer.segment();
              for (int row = 0; row < rows; row++) {
                segment.set(NativeLayouts.LE_LONG, (long) row * Long.BYTES, values[row]);
              }
              yield new ResultStreamReader.Column(
                  ResultStreamReader.Layout.FIXED_8, validity, buffer, null, null, null, 0);
            }
            case BOOL -> {
              ArrowExport.setValid(validity.segment(), rows);
              boolean[] values = (boolean[]) column.values();
              PublishedBuffer bits = export.allocate(ArrowExport.bitmapBytes(rows));
              MemorySegment segment = bits.segment();
              for (int row = 0; row < rows; row++) {
                if (values[row]) {
                  long at = row >>> 3;
                  byte current = segment.get(ValueLayout.JAVA_BYTE, at);
                  segment.set(ValueLayout.JAVA_BYTE, at, (byte) (current | (1 << (row & 7))));
                }
              }
              yield new ResultStreamReader.Column(
                  ResultStreamReader.Layout.BITS, validity, bits, null, null, null, 0);
            }
            case STRING -> strings((String[]) column.values(), validity, export);
          });
    }
    return new ResultStreamReader.Table(rows, columns);
  }

  private static ResultStreamReader.Column strings(
      String[] values, PublishedBuffer validity, ExportedResult export) {
    int rows = values.length;
    byte[][] encoded = new byte[rows][];
    long total = 0;
    for (int row = 0; row < rows; row++) {
      if (values[row] != null) {
        encoded[row] = values[row].getBytes(StandardCharsets.UTF_8);
        total = MemorySizes.checkedAdd(total, encoded[row].length);
      }
    }
    PublishedBuffer offsets = export.allocate(((long) rows + 1) * Long.BYTES);
    // At least one byte, so a column of empty or null strings still has a buffer to view.
    PublishedBuffer bytes = export.allocate(Math.max(1, total));
    MemorySegment validBits = validity.segment();
    MemorySegment offsetSegment = offsets.segment();
    MemorySegment byteSegment = bytes.segment();
    long cursor = 0;
    for (int row = 0; row < rows; row++) {
      byte[] value = encoded[row];
      if (value != null) {
        long at = row >>> 3;
        byte current = validBits.get(ValueLayout.JAVA_BYTE, at);
        validBits.set(ValueLayout.JAVA_BYTE, at, (byte) (current | (1 << (row & 7))));
        MemorySegment.copy(value, 0, byteSegment, ValueLayout.JAVA_BYTE, cursor, value.length);
        cursor += value.length;
      }
      offsetSegment.set(NativeLayouts.LE_LONG, ((long) row + 1) * Long.BYTES, cursor);
    }
    return new ResultStreamReader.Column(
        ResultStreamReader.Layout.LARGE_UTF8, validity, bytes, offsets, null, null, total);
  }
}
