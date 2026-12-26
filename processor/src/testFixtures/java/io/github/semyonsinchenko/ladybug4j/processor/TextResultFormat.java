package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.support.SupportEntry;
import io.github.semyonsinchenko.ladybug4j.common.support.UnsupportedFeatureException;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultContext;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultFormat;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultLease;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultUnit;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultWriter;
import java.lang.foreign.MemorySegment;
import java.lang.foreign.ValueLayout;
import java.nio.charset.StandardCharsets;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * A test result format that proves the result-format SPI from outside the engine's own format: one
 * text line per row, values separated by {@code |} ({@code INT64} as a number, {@code STRING} as
 * its text, an internal ID as {@code table:offset}, a null as {@code null}), at most {@code
 * unitRows} rows per unit. Each unit holds its UTF-8 bytes on the heap under a lease of their size.
 * Its column check rejects every other type with {@link #UNSUPPORTED_COLUMN}.
 */
public final class TextResultFormat implements ResultFormat {

  /** The diagnostic of a column the text format cannot write. */
  public static final SupportEntry UNSUPPORTED_COLUMN =
      SupportEntry.placeholder("processor", "TextResultColumn", "LBJ-processor-text-result-column");

  private final String name;
  private final int unitRows;

  public TextResultFormat(String name, int unitRows) {
    if (unitRows <= 0) {
      throw new IllegalArgumentException("unitRows must be positive: " + unitRows);
    }
    this.name = name;
    this.unitRows = unitRows;
  }

  @Override
  public String name() {
    return name;
  }

  @Override
  public void check(List<String> columnNames, List<LogicalType> columnTypes) {
    for (int c = 0; c < columnTypes.size(); c++) {
      LogicalTypeId type = columnTypes.get(c).id();
      if (type != LogicalTypeId.INT64
          && type != LogicalTypeId.STRING
          && type != LogicalTypeId.INTERNAL_ID) {
        throw new UnsupportedFeatureException(
            UNSUPPORTED_COLUMN,
            "column '" + columnNames.get(c) + "' has logical type " + columnTypes.get(c));
      }
    }
  }

  @Override
  public ResultWriter open(ResultContext context) {
    return new Writer(context, unitRows);
  }

  /** One unit: its text, row count and lease. */
  public static final class TextUnit implements ResultUnit {

    private final byte[] bytes;
    private final int rows;
    private final ResultLease lease;
    private final AtomicBoolean closed = new AtomicBoolean();

    TextUnit(byte[] bytes, int rows, ResultLease lease) {
      this.bytes = bytes;
      this.rows = rows;
      this.lease = lease;
    }

    @Override
    public int rowCount() {
      return rows;
    }

    /** The unit's lines. */
    public List<String> lines() {
      if (closed.get()) {
        throw new IllegalStateException("text unit is closed");
      }
      String text = new String(bytes, StandardCharsets.UTF_8);
      return text.isEmpty() ? List.of() : List.of(text.split("\n"));
    }

    /** The bytes the unit's lease reserved. */
    public long leasedBytes() {
      return lease.bytes();
    }

    @Override
    public void close() {
      if (closed.compareAndSet(false, true)) {
        lease.close();
      }
    }
  }

  private static final class Writer implements ResultWriter {

    private final ResultContext context;
    private final int unitRows;
    private final LogicalTypeId[] types;
    private final StringBuilder text = new StringBuilder();
    private int rows;
    private long copied;

    Writer(ResultContext context, int unitRows) {
      this.context = context;
      this.unitRows = unitRows;
      List<LogicalType> columnTypes = context.columnTypes();
      this.types = new LogicalTypeId[columnTypes.size()];
      for (int c = 0; c < types.length; c++) {
        types[c] = columnTypes.get(c).id();
      }
    }

    @Override
    public void append(VectorView[] columns, int[] groupOf, int[][] positions, int count) {
      if (count > room()) {
        throw new IllegalArgumentException(count + " rows exceed the room " + room());
      }
      int before = text.length();
      for (int r = 0; r < count; r++) {
        for (int c = 0; c < columns.length; c++) {
          if (c > 0) {
            text.append('|');
          }
          appendValue(columns[c], types[c], positions[groupOf[c]][r]);
        }
        text.append('\n');
      }
      rows += count;
      copied += text.length() - before;
    }

    private void appendValue(VectorView view, LogicalTypeId type, int position) {
      if (!view.isValid(position)) {
        text.append("null");
      } else if (type == LogicalTypeId.INT64) {
        text.append(view.getLong(position));
      } else if (type == LogicalTypeId.STRING) {
        long start = view.utf8Start(position);
        long end = view.utf8End(position);
        MemorySegment bytes = view.data().asSlice(start, end - start);
        text.append(new String(bytes.toArray(ValueLayout.JAVA_BYTE), StandardCharsets.UTF_8));
      } else if (type == LogicalTypeId.INTERNAL_ID) {
        text.append(view.tableIdAt(position)).append(':').append(view.offsetAt(position));
      } else {
        throw new IllegalArgumentException("the text test format has no " + type + " values");
      }
    }

    @Override
    public int room() {
      return unitRows - rows;
    }

    @Override
    public boolean full() {
      return rows >= unitRows;
    }

    @Override
    public int rowCount() {
      return rows;
    }

    @Override
    public ResultUnit take() {
      if (rows == 0) {
        throw new IllegalStateException("no text unit is open");
      }
      byte[] bytes = text.toString().getBytes(StandardCharsets.UTF_8);
      ResultLease lease = context.lease(bytes.length);
      TextUnit unit = new TextUnit(bytes, rows, lease);
      text.setLength(0);
      rows = 0;
      return unit;
    }

    @Override
    public long copiedBytes() {
      return copied;
    }

    @Override
    public void close() {
      text.setLength(0);
      rows = 0;
    }
  }
}
