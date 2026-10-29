package io.github.semyonsinchenko.ladybug4j.processor;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.BufferLease;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryScope;
import java.nio.charset.StandardCharsets;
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
