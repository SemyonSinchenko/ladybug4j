package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import java.lang.foreign.MemorySegment;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One batch of a streamed result: at most {@code RESULT_BATCH_ROWS} flat rows that the root result
 * collector published, each column typed by its logical type, with typed accessors indexed by the
 * row within the batch. Typed accessors read the off-heap buffers directly; a {@code String} is
 * created only by {@link #getString}. Every buffer covers only this batch: string offsets start at
 * zero and string bytes hold only this batch's values.
 *
 * <p>Native counterpart: one chunk of the {@code FactorizedTable} a {@code QueryResult} iterates
 * ({@code src/processor/operator/result_collector.cpp}).
 *
 * <p>Lifetime: owns its buffers, registered in its result's {@code RESULT} scope and reserved by
 * its {@link ResultHolder}, and one holder token. It stays readable after its stream, its query,
 * and its database closed, until {@link #close()} releases the buffers and the token exactly once.
 * Reads after close fail. Single-threaded reads; it is handed between threads only through the
 * stream's hand-off.
 */
public final class ResultBatch implements AutoCloseable {

  private static final BigInteger LOW_WORD = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);

  private final List<String> names;
  private final List<LogicalTypeId> types;
  private final RowBuffer rows;
  private final ResultHolder holder;
  private final AtomicBoolean closed = new AtomicBoolean();

  private ResultBatch(
      List<String> names, List<LogicalTypeId> types, RowBuffer rows, ResultHolder holder) {
    this.names = names;
    this.types = types;
    this.rows = rows;
    this.holder = holder;
  }

  /**
   * Starts an empty batch whose buffers {@code holder} reserves, with a first allocation of {@code
   * initialRows} rows and {@code initialStringBytes} bytes per string column, counting its copies
   * in {@code copies}; takes one holder token. {@code names} and {@code types} are immutable lists
   * shared by every batch of a result.
   */
  static ResultBatch start(
      List<String> names,
      List<LogicalTypeId> types,
      List<VectorLayout> layouts,
      ResultHolder holder,
      MemoryMetrics copies,
      long initialRows,
      long initialStringBytes) {
    holder.acquire();
    RowBuffer rows;
    try {
      rows =
          RowBuffer.forResultBatch(
              layouts, holder.governor(), holder.scope(), copies, initialRows, initialStringBytes);
    } catch (RuntimeException | Error failure) {
      try {
        holder.release();
      } catch (RuntimeException releaseFailure) {
        failure.addSuppressed(releaseFailure);
      }
      throw failure;
    }
    return new ResultBatch(names, types, rows, holder);
  }

  /** The row buffer being filled; for the collector that builds this batch. */
  RowBuffer rows() {
    return rows;
  }

  /** The number of columns. */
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

  /** The number of rows. */
  public int rowCount() {
    return (int) rows.rows();
  }

  /** The native bytes this batch's buffers hold. */
  public long retainedBytes() {
    return rows.allocatedBytes();
  }

  /** Whether the value at ({@code row}, {@code column}) is null. */
  public boolean isNull(int row, int column) {
    return rows.isNull(checkRow(row), column);
  }

  /**
   * The integer value of a fixed-width column: a signed or unsigned integer (a {@code UINT64} as
   * its two's-complement bits), a {@code DATE} day count, or a {@code TIMESTAMP} microsecond count;
   * for {@code BOOL}, 1 or 0.
   */
  public long getLong(int row, int column) {
    long value = rows.getFixed(checkRow(row), column);
    LogicalTypeId type = types.get(column);
    if (type == LogicalTypeId.UINT32) {
      return value & 0xFFFF_FFFFL;
    }
    if (type == LogicalTypeId.UINT16) {
      return value & 0xFFFFL;
    }
    if (type == LogicalTypeId.UINT8) {
      return value & 0xFFL;
    }
    return value;
  }

  /** The value of a {@code DOUBLE} or {@code FLOAT} column. */
  public double getDouble(int row, int column) {
    long bits = rows.getFixed(checkRow(row), column);
    return types.get(column) == LogicalTypeId.FLOAT
        ? Float.intBitsToFloat((int) bits)
        : Double.longBitsToDouble(bits);
  }

  /** The low 64 bits of the two's complement value of an {@code INT128} column. */
  public long getInt128Low(int row, int column) {
    return rows.int128LowAt(checkRow(row), column);
  }

  /** The high 64 bits, sign included, of the value of an {@code INT128} column. */
  public long getInt128High(int row, int column) {
    return rows.int128HighAt(checkRow(row), column);
  }

  /**
   * The exact value of an {@code INT128} column. Allocates per call; for API and diagnostic
   * callers, while value loops use {@link #getInt128Low} and {@link #getInt128High}.
   */
  public BigInteger getBigInteger(int row, int column) {
    long local = checkRow(row);
    long low = rows.int128LowAt(local, column);
    long high = rows.int128HighAt(local, column);
    return BigInteger.valueOf(high).shiftLeft(64).or(BigInteger.valueOf(low).and(LOW_WORD));
  }

  /** The value of a {@code BOOL} column. */
  public boolean getBoolean(int row, int column) {
    return rows.getFixed(checkRow(row), column) != 0;
  }

  /** The UTF-8 bytes of a {@code STRING} column. */
  public byte[] getBytes(int row, int column) {
    return rows.bytesAt(checkRow(row), column);
  }

  /** The value of a {@code STRING} column; the only place a {@code String} is created. */
  public String getString(int row, int column) {
    return new String(getBytes(row, column), StandardCharsets.UTF_8);
  }

  /** The value of an {@code INTERNAL_ID} column. */
  public InternalId getInternalId(int row, int column) {
    long local = checkRow(row);
    return new InternalId(rows.tableIdAt(local, column), rows.offsetAt(local, column));
  }

  private long checkRow(int row) {
    if (closed.get()) {
      throw new IllegalStateException("result batch is closed");
    }
    if (row < 0 || row >= rows.rows()) {
      throw new IndexOutOfBoundsException("row " + row + " outside [0, " + rows.rows() + ")");
    }
    return row;
  }

  /**
   * Publishes this batch's buffers for a zero-copy boundary such as an Arrow export: per column its
   * form, the bytes a string column uses, and one publication retain per allocated buffer. The
   * retains keep the bytes alive and reserved after {@link #close()} until the caller closes each
   * of them exactly once; on failure every retain taken so far is closed. Every buffer covers only
   * this batch, and string offsets start at zero.
   *
   * @throws IllegalStateException if this batch has closed
   */
  public Published publish() {
    if (closed.get()) {
      throw new IllegalStateException("result batch is closed");
    }
    List<PublishedColumn> columns = new ArrayList<>(rows.columnCount());
    try {
      for (int c = 0; c < rows.columnCount(); c++) {
        PublishedBuffer validity = publish(c, RowBuffer.Part.VALIDITY);
        PublishedBuffer values = null;
        PublishedBuffer offsets = null;
        PublishedBuffer bytes = null;
        ColumnForm form;
        try {
          values = publish(c, RowBuffer.Part.VALUES);
          offsets = publish(c, RowBuffer.Part.OFFSETS);
          bytes = publish(c, RowBuffer.Part.BYTES);
          form =
              switch (rows.form(c)) {
                case FIXED_1, FIXED_2, FIXED_4, FIXED_8, FIXED_16 -> ColumnForm.FIXED;
                case BOOLEAN -> ColumnForm.BOOLEAN;
                case UTF8 -> ColumnForm.STRING;
                case INTERNAL_ID -> ColumnForm.INTERNAL_ID;
              };
        } catch (RuntimeException | Error failure) {
          for (PublishedBuffer buffer : new PublishedBuffer[] {validity, values, offsets, bytes}) {
            if (buffer != null) {
              closeAfter(buffer.retain(), failure);
            }
          }
          throw failure;
        }
        columns.add(
            new PublishedColumn(
                form,
                rows.width(c),
                form == ColumnForm.STRING ? rows.stringBytes(c) : 0,
                validity,
                values,
                offsets,
                bytes));
      }
    } catch (RuntimeException | Error failure) {
      for (PublishedColumn column : columns) {
        for (PublicationRetain retain : column.retains()) {
          closeAfter(retain, failure);
        }
      }
      throw failure;
    }
    return new Published(rows.rows(), List.copyOf(columns));
  }

  private PublishedBuffer publish(int column, RowBuffer.Part part) {
    MemorySegment segment = rows.segment(column, part);
    if (segment == null) {
      return null;
    }
    // A result batch owns every buffer, so each starts at offset 0 of its retained allocation.
    return new PublishedBuffer(
        rows.retainForPublication(column, part).retain(), segment.asReadOnly());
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
   * batch's rows are zero; the other buffers are {@code null} where {@link ColumnForm} names none.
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
      PublishedBuffer bytes) {

    /** Every publication retain of the column. */
    public List<PublicationRetain> retains() {
      List<PublicationRetain> retains = new ArrayList<>(4);
      for (PublishedBuffer buffer : new PublishedBuffer[] {validity, values, offsets, bytes}) {
        if (buffer != null) {
          retains.add(buffer.retain());
        }
      }
      return retains;
    }
  }

  /** One published batch: its row count and its columns in result order. */
  public record Published(long rows, List<PublishedColumn> columns) {

    /** Every publication retain of the batch, column by column. */
    public List<PublicationRetain> retains() {
      List<PublicationRetain> retains = new ArrayList<>();
      for (PublishedColumn column : columns) {
        retains.addAll(column.retains());
      }
      return retains;
    }
  }

  /** Releases the buffers and then the holder token, exactly once; idempotent. */
  @Override
  public void close() {
    if (!closed.compareAndSet(false, true)) {
      return;
    }
    RuntimeException failure = Cleanup.close(rows, null);
    try {
      holder.release();
    } catch (RuntimeException | Error releaseFailure) {
      failure = Cleanup.attach(failure, releaseFailure);
    }
    if (failure != null) {
      throw failure;
    }
  }
}
