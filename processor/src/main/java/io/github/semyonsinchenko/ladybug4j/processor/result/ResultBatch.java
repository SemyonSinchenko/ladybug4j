package io.github.semyonsinchenko.ladybug4j.processor.result;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.PhysicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryMetrics;
import io.github.semyonsinchenko.ladybug4j.common.memory.PublicationRetain;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.common.vector.NestedPublication;
import io.github.semyonsinchenko.ladybug4j.common.vector.ValueVector;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorLayout;
import io.github.semyonsinchenko.ladybug4j.common.vector.VectorView;
import io.github.semyonsinchenko.ladybug4j.function.row.NestedValues;
import io.github.semyonsinchenko.ladybug4j.processor.Cleanup;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultUnit;
import java.lang.foreign.MemorySegment;
import java.math.BigDecimal;
import java.math.BigInteger;
import java.nio.charset.StandardCharsets;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * One batch of a streamed result: at most {@code RESULT_BATCH_ROWS} flat rows that the root result
 * collector published, each column typed by its logical type, with typed accessors indexed by the
 * row within the batch. Typed accessors read the off-heap buffers directly; a {@code String} is
 * created only by {@link #getString}. Every buffer covers only this batch: string offsets start at
 * zero and string bytes hold only this batch's values. A nested column (list, array, struct, map,
 * union; internal construction only, as SQL binding rejects nested types) holds its value tree in
 * canonical base-zero storage that the collector gathered into this batch, read through {@link
 * #nestedView}.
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
public final class ResultBatch implements ResultUnit {

  private static final BigInteger LOW_WORD = BigInteger.ONE.shiftLeft(64).subtract(BigInteger.ONE);

  private final List<String> names;
  private final List<LogicalType> types;
  private final RowBuffer rows;
  private final ResultHolder holder;
  private final AtomicBoolean closed = new AtomicBoolean();

  private ResultBatch(
      List<String> names, List<LogicalType> types, RowBuffer rows, ResultHolder holder) {
    this.names = names;
    this.types = types;
    this.rows = rows;
    this.holder = holder;
  }

  /**
   * Starts an empty batch whose buffers {@code holder} reserves, with a first allocation of {@code
   * initialRows} rows and {@code initialStringBytes} bytes per string column, counting its copies
   * in {@code copies}; takes one holder token. {@code names} and {@code types}, the complete
   * logical types, are immutable lists shared by every batch of a result. Nested columns borrow
   * {@code lent} (see {@link RowBuffer#forResultBatch}) unless it is {@code null}.
   */
  public static ResultBatch start(
      List<String> names,
      List<LogicalType> types,
      List<VectorLayout> layouts,
      ResultHolder holder,
      MemoryMetrics copies,
      long initialRows,
      long initialStringBytes,
      NestedValues[] lent) {
    holder.acquire();
    RowBuffer rows;
    try {
      rows =
          RowBuffer.forResultBatch(
              layouts,
              holder.governor(),
              holder.scope(),
              copies,
              initialRows,
              initialStringBytes,
              lent);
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

  /**
   * An internally constructed batch of rows {@code [0, rows)} of {@code views}, one per column of
   * the complete types {@code types}, collected as the root result collector collects: scalar
   * values copied into result buffers, and nested values gathered once into canonical base-zero
   * result storage through the shared nested operations, every byte counted as a {@code RESULT}
   * copy in the holder's metrics. Reserved by {@code holder}; takes one holder token. The views
   * stay with the caller. For internal producers of results that SQL cannot express yet, such as
   * nested columns, and for tests.
   *
   * @throws IllegalArgumentException if the counts disagree, {@code rows} is outside {@code [1,
   *     16384]}, or a view's layout does not have its column's form, or for a nested column is not
   *     exactly the column's layout
   */
  public static ResultBatch collect(
      List<String> names,
      List<LogicalType> types,
      VectorView[] views,
      int rows,
      ResultHolder holder) {
    if (names.size() != types.size() || views.length != types.size()) {
      throw new IllegalArgumentException(
          names.size() + " names, " + types.size() + " types, and " + views.length + " views");
    }
    if (rows < 1 || rows > ResultCollector.RESULT_BATCH_ROWS) {
      throw new IllegalArgumentException("a result batch holds 1 to 16384 rows, not " + rows);
    }
    List<VectorLayout> layouts = new ArrayList<>(types.size());
    for (int c = 0; c < types.size(); c++) {
      VectorLayout layout = ResultCollector.layoutOf(types.get(c));
      VectorLayout given = views[c].layout();
      if (layout.isNested() ? !given.equals(layout) : given.form() != layout.form()) {
        throw new IllegalArgumentException(
            "column " + c + " view has layout " + given + ", not " + layout);
      }
      layouts.add(layout);
    }
    int[] positions = new int[rows];
    for (int i = 0; i < rows; i++) {
      positions[i] = i;
    }
    ResultBatch batch =
        start(
            List.copyOf(names),
            List.copyOf(types),
            layouts,
            holder,
            holder.governor().metrics(),
            rows,
            RowBuffer.INITIAL_STRING_BYTES,
            null);
    try {
      batch.rows.append(views, new int[views.length], new int[][] {positions}, rows);
    } catch (RuntimeException | Error failure) {
      try {
        batch.close();
      } catch (RuntimeException closeFailure) {
        failure.addSuppressed(closeFailure);
      }
      throw failure;
    }
    return batch;
  }

  /** The row buffer being filled; for the collector that builds this batch. */
  public RowBuffer rows() {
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

  /** The logical type ID of column {@code column}. */
  public LogicalTypeId columnType(int column) {
    return types.get(column).id();
  }

  /** The complete logical type of column {@code column}, with every nested child type. */
  public LogicalType columnLogicalType(int column) {
    return types.get(column);
  }

  /**
   * A read view of nested column {@code column}'s value tree: view row {@code r} is batch row
   * {@code r}, and its root validity equals {@link #isNull}. Borrowed: valid until this batch
   * closes.
   *
   * @throws IllegalStateException if the column is not nested or the batch is closed
   */
  public VectorView nestedView(int column) {
    if (closed.get()) {
      throw new IllegalStateException("result batch is closed");
    }
    ValueVector store = rows.nestedStore(column);
    if (store == null) {
      throw new IllegalStateException("nested column " + column + " has no rows");
    }
    return store.storeView();
  }

  /** The number of rows. */
  @Override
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
   * its two's-complement bits), a {@code DATE} day count, or a timestamp's count since the epoch in
   * its type's unit; for {@code BOOL}, 1 or 0.
   */
  public long getLong(int row, int column) {
    long value = rows.getFixed(checkRow(row), column);
    LogicalTypeId type = types.get(column).id();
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
    return types.get(column).id() == LogicalTypeId.FLOAT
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
   * The exact value of an {@code INT128} or {@code UINT128} column, or the scaled integer of a
   * {@code DECIMAL} column of precision above 18. Allocates per call; for API and diagnostic
   * callers, while value loops use {@link #getInt128Low} and {@link #getInt128High}.
   */
  public BigInteger getBigInteger(int row, int column) {
    long local = checkRow(row);
    long low = rows.int128LowAt(local, column);
    long high = rows.int128HighAt(local, column);
    BigInteger highPart =
        types.get(column).id() == LogicalTypeId.UINT128
            ? new BigInteger(Long.toUnsignedString(high))
            : BigInteger.valueOf(high);
    return highPart.shiftLeft(64).or(BigInteger.valueOf(low).and(LOW_WORD));
  }

  /**
   * The exact value of a {@code DECIMAL(p, s)} column of any precision, at scale {@code s}.
   * Allocates per call; for API and diagnostic callers.
   *
   * @throws IllegalStateException if the column is not a decimal
   */
  public BigDecimal getBigDecimal(int row, int column) {
    LogicalType type = types.get(column);
    if (!(type.extraTypeInfo() instanceof LogicalType.DecimalTypeInfo decimal)) {
      throw new IllegalStateException("column " + column + " is " + type + ", not a decimal");
    }
    BigInteger unscaled =
        type.physicalType() == PhysicalTypeId.INT128
            ? getBigInteger(row, column)
            : BigInteger.valueOf(rows.getFixed(checkRow(row), column));
    return new BigDecimal(unscaled, decimal.scale());
  }

  /**
   * The value of a {@code TIMESTAMP}, {@code TIMESTAMP_SEC}, {@code TIMESTAMP_MS} or {@code
   * TIMESTAMP_NS} column as the exact date and time of its count since 1970-01-01 00:00:00.
   * Allocates per call; for API and diagnostic callers, while value loops use {@link #getLong}.
   *
   * @throws IllegalStateException if the column is not one of those types
   * @throws java.time.DateTimeException for a value beyond {@link LocalDateTime}'s range, such as
   *     an extreme {@code TIMESTAMP_SEC} count; {@link #getLong} reads every value
   */
  public LocalDateTime getLocalDateTime(int row, int column) {
    LogicalTypeId type = types.get(column).id();
    if (type == LogicalTypeId.TIMESTAMP_TZ || unitsPerSecond(type) == 0) {
      throw new IllegalStateException(
          "column " + column + " is " + type + ", not a timestamp without a time zone");
    }
    long value = rows.getFixed(checkRow(row), column);
    long perSecond = unitsPerSecond(type);
    return LocalDateTime.ofEpochSecond(
        Math.floorDiv(value, perSecond),
        (int) (Math.floorMod(value, perSecond) * (1_000_000_000L / perSecond)),
        ZoneOffset.UTC);
  }

  /**
   * The value of a {@code TIMESTAMP_TZ} column as the exact instant of its microseconds since
   * 1970-01-01 00:00:00 UTC. Allocates per call; for API and diagnostic callers.
   *
   * @throws IllegalStateException if the column is not a {@code TIMESTAMP_TZ}
   */
  public Instant getInstant(int row, int column) {
    LogicalTypeId type = types.get(column).id();
    if (type != LogicalTypeId.TIMESTAMP_TZ) {
      throw new IllegalStateException("column " + column + " is " + type + ", not TIMESTAMP_TZ");
    }
    long micros = rows.getFixed(checkRow(row), column);
    return Instant.ofEpochSecond(
        Math.floorDiv(micros, 1_000_000L), Math.floorMod(micros, 1_000_000L) * 1_000L);
  }

  /** The units per second of a timestamp type, or 0 for any other type. */
  private static long unitsPerSecond(LogicalTypeId type) {
    if (type == LogicalTypeId.TIMESTAMP_SEC) {
      return 1;
    }
    if (type == LogicalTypeId.TIMESTAMP_MS) {
      return 1_000;
    }
    if (type == LogicalTypeId.TIMESTAMP || type == LogicalTypeId.TIMESTAMP_TZ) {
      return 1_000_000;
    }
    if (type == LogicalTypeId.TIMESTAMP_NS) {
      return 1_000_000_000;
    }
    return 0;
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
   * form, the bytes a string column uses, and one publication retain per allocated buffer; a nested
   * column publishes its whole value tree through {@link NestedPublication}, every node in Arrow
   * schema preorder. The retains keep the bytes alive and reserved after {@link #close()} until the
   * caller closes each of them exactly once; on failure every retain taken so far, of every column
   * and descendant, is closed and no copy is reported. Every buffer covers only this batch, string
   * offsets start at zero, and every nested node starts at base zero.
   *
   * @throws IllegalStateException if this batch has closed, or a nested column has no store
   */
  public Published publish() {
    if (closed.get()) {
      throw new IllegalStateException("result batch is closed");
    }
    for (int c = 0; c < rows.columnCount(); c++) {
      if (rows.form(c).nested() && rows.nestedStore(c) == null) {
        throw new IllegalStateException("nested column " + c + " of an empty batch has no store");
      }
    }
    List<PublishedColumn> columns = new ArrayList<>(rows.columnCount());
    try {
      for (int c = 0; c < rows.columnCount(); c++) {
        columns.add(publishColumn(c));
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

  private PublishedColumn publishColumn(int c) {
    if (rows.form(c).nested()) {
      NestedPublication tree = NestedPublication.retain(rows.nestedStore(c));
      List<NestedPublication.Node> nodes = tree.nodes();
      tree.transferRetains();
      return new PublishedColumn(ColumnForm.NESTED, 0, 0, null, null, null, null, nodes);
    }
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
            case LIST, FIXED_LIST, STRUCT, DENSE_UNION ->
                throw new AssertionError("nested columns publish their tree above");
          };
    } catch (RuntimeException | Error failure) {
      for (PublishedBuffer buffer : new PublishedBuffer[] {validity, values, offsets, bytes}) {
        if (buffer != null) {
          closeAfter(buffer.retain(), failure);
        }
      }
      throw failure;
    }
    return new PublishedColumn(
        form,
        rows.width(c),
        form == ColumnForm.STRING ? rows.stringBytes(c) : 0,
        validity,
        values,
        offsets,
        bytes,
        null);
  }

  private PublishedBuffer publish(int column, RowBuffer.Part part) {
    MemorySegment segment = rows.segment(column, part);
    if (segment == null) {
      return null;
    }
    // The first buffers of a row buffer are slices of one group, so a buffer
    // starts at its slice offset in the retained allocation; a grown buffer starts at 0.
    RowBuffer.Published published = rows.retainForPublication(column, part);
    return new PublishedBuffer(published.retain(), segment.asReadOnly(), published.offset());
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
    INTERNAL_ID,
    /**
     * A list, fixed-size list, struct, or dense union: {@link PublishedColumn#nodes()} in Arrow
     * schema preorder, each with its bounded buffer ranges in Arrow C Data order (see {@link
     * NestedPublication}); Booleans inside are bit-packed and strings use {@code int32} offsets.
     */
    NESTED
  }

  /**
   * One published buffer: its publication retain, a read-only view of its bytes, and the offset at
   * which they start in the retained allocation; an export view starts there.
   */
  public record PublishedBuffer(PublicationRetain retain, MemorySegment segment, long offset) {}

  /**
   * One published column. Every scalar column has validity, an Arrow-polarity bitmap whose bits
   * past the batch's rows are zero; the other buffers are {@code null} where {@link ColumnForm}
   * names none. {@code width} is the value width of a {@code FIXED} column; {@code stringBytes} the
   * bytes a {@code STRING} column uses. A {@code NESTED} column has only {@code nodes}, the
   * retained value tree in schema preorder whose validity tails are zero at every node; {@code
   * nodes} is {@code null} for scalar columns.
   */
  public record PublishedColumn(
      ColumnForm form,
      int width,
      long stringBytes,
      PublishedBuffer validity,
      PublishedBuffer values,
      PublishedBuffer offsets,
      PublishedBuffer bytes,
      List<NestedPublication.Node> nodes) {

    /** Every publication retain of the column, nested nodes in preorder. */
    public List<PublicationRetain> retains() {
      List<PublicationRetain> retains = new ArrayList<>(4);
      for (PublishedBuffer buffer : new PublishedBuffer[] {validity, values, offsets, bytes}) {
        if (buffer != null) {
          retains.add(buffer.retain());
        }
      }
      if (nodes != null) {
        for (NestedPublication.Node node : nodes) {
          for (NestedPublication.Buffer buffer : node.buffers()) {
            if (buffer.retain() != null) {
              retains.add(buffer.retain());
            }
          }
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
