package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.common.compat.InternalId;
import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.memory.MemoryManager;
import io.github.semyonsinchenko.ladybug4j.processor.CollectedTable;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import java.util.List;

/**
 * The flat rows of one execution with typed column accessors, and its profile.
 *
 * <p>Native counterpart: {@code src/include/main/query_result.h}. The result owns independently
 * retained leases in its own result scope, so it stays readable after the query scope was cleaned
 * up, until {@link #close()}. Its bytes are held in the {@code CLIENT_RESULTS} pool under its own
 * holder {@code result <executionId>}, listed in the database's memory status while the result is
 * open. Cleaners are never the normal release path.
 *
 * <p>Lifetime: owned by the caller until closed ({@code EXECUTION_GLOBAL}); single-threaded reads.
 */
public final class QueryResult implements AutoCloseable {

  private final CollectedTable rows;
  private final MemoryManager.Holder holder;
  private final QueryProfile profile;
  private final PhysicalPlan plan;
  private final long executionId;

  QueryResult(
      CollectedTable rows,
      MemoryManager.Holder holder,
      QueryProfile profile,
      PhysicalPlan plan,
      long executionId) {
    this.rows = rows;
    this.holder = holder;
    this.profile = profile;
    this.plan = plan;
    this.executionId = executionId;
  }

  /** The ID of the execution that produced this result, as in its holder name. */
  public long executionId() {
    return executionId;
  }

  /** The number of rows. */
  public long rowCount() {
    return rows.rowCount();
  }

  /** The number of columns. */
  public int columnCount() {
    return rows.columnCount();
  }

  /** The name of column {@code column}. */
  public String columnName(int column) {
    return plan.columnNames().get(column);
  }

  /** The logical type of column {@code column}. */
  public LogicalTypeId columnType(int column) {
    return rows.columnType(column);
  }

  /** Whether the value is null. */
  public boolean isNull(long row, int column) {
    return rows.isNull(row, column);
  }

  /** An integer, {@code DATE} day count, or {@code TIMESTAMP} microsecond value. */
  public long getLong(long row, int column) {
    return rows.getLong(row, column);
  }

  /** A {@code DOUBLE} value. */
  public double getDouble(long row, int column) {
    return rows.getDouble(row, column);
  }

  /** A {@code BOOL} value. */
  public boolean getBoolean(long row, int column) {
    return rows.getBoolean(row, column);
  }

  /** A {@code STRING} value. */
  public String getString(long row, int column) {
    return rows.getString(row, column);
  }

  /** An {@code INTERNAL_ID} value. */
  public InternalId getInternalId(long row, int column) {
    return rows.getInternalId(row, column);
  }

  /** The execution profile. */
  public QueryProfile profile() {
    return profile;
  }

  /** The profile rendered next to the physical plan's operators. */
  public String renderProfile() {
    return profile.render(plan);
  }

  /**
   * Publishes the rows' buffers for an Arrow export: per worker table that has rows, every column's
   * form and one publication retain per buffer. Each retain keeps its bytes alive and held under
   * this result's {@code CLIENT_RESULTS} holder, also after {@link #close()}, until the caller
   * closes it exactly once; the published segments are readable only until this result closes.
   *
   * @throws IllegalStateException if the result has closed
   */
  public List<CollectedTable.PublishedTable> publish() {
    return rows.publish();
  }

  /**
   * Marks this result's holder as held by a live Arrow export, which the consumer releases on its
   * own schedule: {@link Database#close()} does not report it as a leak.
   */
  public void markLiveExport() {
    holder.markLiveExport();
  }

  /** Releases the rows exactly once, then closes the result's holder; idempotent. */
  @Override
  public void close() {
    try {
      rows.close();
    } finally {
      holder.close();
    }
  }

  /** The rows; for tests in this package. */
  CollectedTable rows() {
    return rows;
  }
}
