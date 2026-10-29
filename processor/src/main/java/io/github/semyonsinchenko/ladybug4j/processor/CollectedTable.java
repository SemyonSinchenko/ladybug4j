package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import java.lang.foreign.MemorySegment;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * The finalized flat rows of an execution's root result collector: the worker tables in worker
 * order (with one worker, source morsel order then batch order), each column typed by its logical
 * type. Typed accessors read the off-heap buffers directly; a {@code String} is created only by
 * {@link #getString}.
 *
 * <p>Native counterpart: the {@code FactorizedTable} a {@code QueryResult} iterates ({@code
 * src/processor/operator/result_collector.cpp}).
 *
 * <p>Lifetime: owns a {@code RESULT} scope and one retain per transferred allocation, so the rows
 * stay readable after the query scope closed, until {@link #close()} closes the retains and then
 * the result scope exactly once ({@code EXECUTION_GLOBAL}). Reads after close fail.
 */
public final class CollectedTable implements AutoCloseable {

  private final List<String> names;
  private final List<LogicalTypeId> types;
  private final List<RowBuffer> tables;
  private final long[] starts;
  private final MemoryScope resultScope;
  private final List<BufferLease> retains;
  private boolean closed;

  CollectedTable(
      List<String> names,
      List<LogicalTypeId> types,
      List<RowBuffer> tables,
      MemoryScope resultScope,
      List<BufferLease> retains) {
    this.names = List.copyOf(names);
    this.types = List.copyOf(types);
    this.tables = List.copyOf(tables);
    this.resultScope = resultScope;
    this.retains = List.copyOf(retains);
    this.starts = new long[tables.size() + 1];
    for (int i = 0; i < tables.size(); i++) {
      starts[i + 1] = starts[i] + tables.get(i).rows();
    }
  }

  /** The number of result columns. */
  public int columnCount() {
    return names.size();
  }

  /** The name of column {@code column}. */
  public String columnName(int column) {
    return names.get(column);
  }

  /** The logical type of column {@code column}. */
  public LogicalTypeId columnType(int column) {
    return types.get(column);
  }

  /**
   * The budget bytes the rows retain: the size of every transferred allocation, each held by one
   * retain until {@link #close()}.
   */
  public long retainedBytes() {
    long bytes = 0;
    for (BufferLease retain : retains) {
      bytes += retain.size();
    }
    return bytes;
  }

  /** The number of rows. */
  public long rowCount() {
    return starts[starts.length - 1];
  }

  /** Whether the value at ({@code row}, {@code column}) is null. */
  public boolean isNull(long row, int column) {
    int table = table(row);
    return tables.get(table).isNull(row - starts[table], column);
  }

  /**
   * The integer value of a fixed-width column: an integer, a {@code DATE} day count, or a {@code
   * TIMESTAMP} microsecond count; for {@code BOOL}, 1 or 0.
   */
  public long getLong(long row, int column) {
    int table = table(row);
    return tables.get(table).getFixed(row - starts[table], column);
  }

  /** The value of a {@code DOUBLE} column. */
  public double getDouble(long row, int column) {
    return Double.longBitsToDouble(getLong(row, column));
  }

  /** The value of a {@code BOOL} column. */
  public boolean getBoolean(long row, int column) {
    return getLong(row, column) != 0;
  }

  /** The UTF-8 bytes of a {@code STRING} column. */
  public byte[] getBytes(long row, int column) {
    int table = table(row);
    return tables.get(table).bytesAt(row - starts[table], column);
  }

  /** The value of a {@code STRING} column; the only place a {@code String} is created. */
  public String getString(long row, int column) {
    return new String(getBytes(row, column), StandardCharsets.UTF_8);
  }

  /** The value of an {@code INTERNAL_ID} column. */
  public InternalId getInternalId(long row, int column) {
    int table = table(row);
    long local = row - starts[table];
    return new InternalId(
        tables.get(table).tableIdAt(local, column), tables.get(table).offsetAt(local, column));
  }

  private int table(long row) {
    if (closed) {
      throw new IllegalStateException("collected table is closed");
    }
    if (row < 0 || row >= rowCount()) {
      throw new IndexOutOfBoundsException("row " + row + " outside [0, " + rowCount() + ")");
    }
    int low = 0;
    int high = tables.size() - 1;
    while (low < high) {
      int middle = (low + high + 1) >>> 1;
      if (starts[middle] <= row) {
        low = middle;
      } else {
        high = middle - 1;
      }
    }
    return low;
  }

  /**
   * Publishes the buffers of every worker table that has rows, in worker order, for a zero-copy
   * boundary such as an Arrow export: per column its form, the bytes a string column uses, and one
   * publication retain per allocated buffer. The retains keep the bytes alive and accounted after
   * {@link #close()} until the caller closes each of them exactly once; on failure every retain
   * taken so far is closed. The segments are readable only while this table is open.
   *
   * @throws IllegalStateException if this table has closed
   */
  public List<PublishedTable> publish() {
    if (closed) {
      throw new IllegalStateException("collected table is closed");
    }
    List<PublishedTable> published = new ArrayList<>(tables.size());
    try {
      for (RowBuffer table : tables) {
        if (table.rows() == 0) {
          continue;
        }
        List<PublishedColumn> columns = new ArrayList<>(table.columnCount());
        published.add(new PublishedTable(table.rows(), columns));
        for (int c = 0; c < table.columnCount(); c++) {
          PublishedBuffer validity = publish(table, c, RowBuffer.Part.VALIDITY);
          PublishedBuffer values = null;
          PublishedBuffer offsets = null;
          PublishedBuffer bytes = null;
          ColumnForm form;
          try {
            values = publish(table, c, RowBuffer.Part.VALUES);
            offsets = publish(table, c, RowBuffer.Part.OFFSETS);
            bytes = publish(table, c, RowBuffer.Part.BYTES);
            form =
                switch (table.kind(c)) {
                  case FIXED -> ColumnForm.FIXED;
                  case BOOLEAN -> ColumnForm.BOOLEAN;
                  case STRING -> ColumnForm.STRING;
                  case INTERNAL_ID -> ColumnForm.INTERNAL_ID;
                };
          } catch (RuntimeException | Error failure) {
            for (PublishedBuffer buffer :
                new PublishedBuffer[] {validity, values, offsets, bytes}) {
              if (buffer != null) {
                closeAfter(buffer.retain(), failure);
              }
            }
            throw failure;
          }
          columns.add(
              new PublishedColumn(
                  form,
                  table.width(c),
                  form == ColumnForm.STRING ? table.stringBytes(c) : 0,
                  validity,
                  values,
                  offsets,
                  bytes));
        }
      }
    } catch (RuntimeException | Error failure) {
      for (PublishedTable table : published) {
        for (PublicationRetain retain : table.retains()) {
          closeAfter(retain, failure);
        }
      }
      throw failure;
    }
    List<PublishedTable> result = new ArrayList<>(published.size());
    for (PublishedTable table : published) {
      result.add(new PublishedTable(table.rows(), List.copyOf(table.columns())));
    }
    return List.copyOf(result);
  }

  private static PublishedBuffer publish(RowBuffer table, int column, RowBuffer.Part part) {
    MemorySegment segment = table.segment(column, part);
    if (segment == null) {
      return null;
    }
    return new PublishedBuffer(table.retainForPublication(column, part), segment.asReadOnly());
  }

  private static void closeAfter(PublicationRetain retain, Throwable failure) {
    try {
      retain.close();
    } catch (RuntimeException | Error closeFailure) {
      failure.addSuppressed(closeFailure);
    }
  }

  /** How a published column stores its values. */
  public enum ColumnForm {
    /** Little-endian values of {@link PublishedColumn#width()} bytes. */
    FIXED,
    /** One byte per value, 0 or 1. */
    BOOLEAN,
    /** Arrow {@code int64} end offsets, starting with 0, in the offsets buffer, and UTF-8 bytes. */
    STRING,
    /**
     * {@code int64} table IDs in the values buffer and {@code int64} node offsets in the offsets.
     */
    INTERNAL_ID
  }

  /** One published buffer: its publication retain and a read-only view of its bytes. */
  public record PublishedBuffer(PublicationRetain retain, MemorySegment segment) {}

  /**
   * One published column. Every column has validity, an Arrow-polarity bitmap whose bits past the
   * table's rows are zero; the other buffers are {@code null} where {@link ColumnForm} names none.
   * {@code width} is the value width of a {@code FIXED} column; {@code stringBytes} the bytes a
   * {@code STRING} column uses.
   */
  public record PublishedColumn(
      ColumnForm form,
      int width,
      long stringBytes,
      PublishedBuffer validity,
      PublishedBuffer values,
      PublishedBuffer offsets,
      PublishedBuffer bytes) {}

  /** One published worker table: its row count and its columns in result order. */
  public record PublishedTable(long rows, List<PublishedColumn> columns) {

    /** Every publication retain of the table, column by column. */
    public List<PublicationRetain> retains() {
      List<PublicationRetain> retains = new ArrayList<>();
      for (PublishedColumn column : columns) {
        for (PublishedBuffer buffer :
            new PublishedBuffer[] {
              column.validity(), column.values(), column.offsets(), column.bytes()
            }) {
          if (buffer != null) {
            retains.add(buffer.retain());
          }
        }
      }
      return retains;
    }
  }

  /** Releases the rows: the retains, then the result scope; idempotent. */
  @Override
  public void close() {
    if (closed) {
      return;
    }
    closed = true;
    RuntimeException failure = null;
    for (RowBuffer table : tables) {
      failure = Cleanup.close(table, failure);
    }
    for (BufferLease retain : retains) {
      failure = Cleanup.close(retain, failure);
    }
    failure = Cleanup.close(resultScope, failure);
    if (failure != null) {
      throw failure;
    }
  }
}
