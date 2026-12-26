package io.github.semyonsinchenko.ladybug4j.main;

import io.github.semyonsinchenko.ladybug4j.common.contract.Types.LogicalTypeId;
import io.github.semyonsinchenko.ladybug4j.common.types.LogicalType;
import io.github.semyonsinchenko.ladybug4j.processor.PhysicalPlan;
import io.github.semyonsinchenko.ladybug4j.processor.QueryProfile;
import io.github.semyonsinchenko.ladybug4j.processor.result.ArrowResultFormat;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultBatch;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultHolder;
import io.github.semyonsinchenko.ladybug4j.processor.result.ResultStream;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The forward-only stream of one execution's result batches, and its profile.
 *
 * <p>Native counterpart: {@code src/include/main/query_result.h}. {@link #next()} takes the next
 * {@link ResultBatch} while the root pipeline still produces; the consumer's pace bounds the
 * result's memory. Production's resources, such as the snapshot, the query scope, and the
 * connection's execution slot, end with production, not with this result. Every batch taken owns
 * independently retained buffers and stays readable after this result, its query, and its database
 * closed, until the batch is closed. The batches' bytes are held in the {@code CLIENT_RESULTS} pool
 * under the result's holder {@code result <executionId>}, listed in the database's memory status
 * until this result and every batch taken from it closed. Cleaners are never the normal release
 * path.
 *
 * <p>Lifetime: owned by the caller until closed ({@code EXECUTION_GLOBAL}). One consumer at a time
 * calls {@link #next()}; {@link #cancel()} and {@link #close()} may come from any thread.
 */
public final class QueryResult implements AutoCloseable {

  private final ResultStream stream;
  private final ResultHolder holder;
  private final PhysicalPlan plan;
  private final long executionId;
  private final AtomicBoolean consuming = new AtomicBoolean();
  private final AtomicBoolean closed = new AtomicBoolean();
  private final AtomicBoolean exported = new AtomicBoolean();
  private volatile boolean batchTaken;

  QueryResult(ResultStream stream, ResultHolder holder, PhysicalPlan plan, long executionId) {
    this.stream = stream;
    this.holder = holder;
    this.plan = plan;
    this.executionId = executionId;
  }

  /** The ID of the execution that produced this result, as in its holder name. */
  public long executionId() {
    return executionId;
  }

  /** The number of columns. */
  public int columnCount() {
    return stream.columnCount();
  }

  /** The name of column {@code column}. */
  public String columnName(int column) {
    return stream.columnName(column);
  }

  /** The logical type ID of column {@code column}. */
  public LogicalTypeId columnType(int column) {
    return stream.columnType(column);
  }

  /** The complete logical type of column {@code column}, with every nested child type. */
  public LogicalType columnLogicalType(int column) {
    return stream.columnLogicalType(column);
  }

  /**
   * The next result batch in hand-off order, or {@code null} once every batch was taken; the caller
   * owns it until it closes it. Waits at most until the query deadline while production runs.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.processor.QueryExecutionException the execution's
   *     first failure, also on every later call; {@code LBJ-processor-execution-timeout} once the
   *     query deadline passed while production runs
   * @throws IllegalStateException for a call concurrent with another {@code next()}, or after
   *     {@link #close()}
   */
  public ResultBatch next() {
    beginTake();
    try {
      return stream.next();
    } finally {
      consuming.set(false);
    }
  }

  /**
   * The next unit of the result's format in hand-off order, or {@code null} once every unit was
   * taken; as {@link #next()} for any format.
   */
  public ResultUnit nextUnit() {
    beginTake();
    try {
      return stream.nextUnit();
    } finally {
      consuming.set(false);
    }
  }

  /**
   * Whether every unit was handed out and the query ended successfully, so {@link #nextUnit()}
   * returns {@code null} without waiting; never waits.
   */
  public boolean exhausted() {
    return stream.exhausted();
  }

  /** The name of the result format the execution writes. */
  public String format() {
    return stream.format();
  }

  private void beginTake() {
    if (closed.get()) {
      throw new IllegalStateException("query result is closed");
    }
    if (!consuming.compareAndSet(false, true)) {
      throw new IllegalStateException("query result has one consumer; next() is already running");
    }
    batchTaken = true;
  }

  /**
   * Claims this result for one Arrow export, which then takes every batch through {@link #next()}.
   * Until the export commits, {@link #unclaimExport()} gives the result back to the caller
   * unchanged.
   *
   * @throws IllegalStateException if this result is closed, is not in the Arrow format, was already
   *     claimed for an export, or already handed out a batch
   */
  public void claimExport() {
    if (closed.get()) {
      throw new IllegalStateException("query result is closed and cannot be exported");
    }
    if (!ArrowResultFormat.NAME.equals(stream.format())) {
      throw new IllegalStateException(
          "query result is in the " + stream.format() + " format and cannot be read as Arrow");
    }
    if (batchTaken) {
      throw new IllegalStateException(
          "query result already handed out a batch and cannot be exported");
    }
    if (!exported.compareAndSet(false, true)) {
      throw new IllegalStateException("query result was already exported");
    }
  }

  /** Returns a claim of {@link #claimExport()} whose export failed before it took any batch. */
  public void unclaimExport() {
    exported.set(false);
  }

  /**
   * The execution profile.
   *
   * @throws IllegalStateException until production ended
   */
  public QueryProfile profile() {
    return stream.profile();
  }

  /**
   * The physical plan this execution ran: the prepared statement's planned form for this
   * execution's parameter types.
   */
  public PhysicalPlan plan() {
    return plan;
  }

  /**
   * The profile rendered next to the physical plan's operators.
   *
   * @throws IllegalStateException until production ended
   */
  public String renderProfile() {
    return stream.profile().render(plan);
  }

  /** Whether production ended, by any outcome, and released its resources. */
  public boolean productionEnded() {
    return stream.productionEnded();
  }

  /** Whether production ended after publishing every batch. */
  public boolean productionSucceeded() {
    return stream.productionSucceeded();
  }

  /**
   * Runs {@code callback} once production ended, on the thread that ended it, or at once if it
   * already did. The callback must not wait or throw.
   */
  public void whenProductionEnded(Runnable callback) {
    stream.whenProductionEnded(callback);
  }

  /**
   * Waits up to {@code timeoutNanos} for production to end; returns whether it did. Never cancels.
   */
  public boolean awaitProductionEnded(long timeoutNanos) {
    return stream.awaitProductionEnded(timeoutNanos);
  }

  /** Cancels production if it runs, without waiting; batches already taken stay valid. */
  public void cancel() {
    stream.cancel();
  }

  /**
   * The holder of this result's memory, for an in-process consumer such as an Arrow export: it
   * reserves the export's own buffers and holds one token per consumer. Callers take a token before
   * relying on it outliving this result.
   */
  public ResultHolder holder() {
    return holder;
  }

  /**
   * Marks this result's holder as held by a live Arrow export, which the consumer releases on its
   * own schedule: {@link Database#close()} does not report it as a leak.
   */
  public void markLiveExport() {
    holder.governor().holder().markLiveExport();
  }

  /**
   * Lets go without waiting: cancels production if it runs, releases every untaken batch now or
   * when production ends, and releases this result's holder token. Idempotent; callable from an
   * Arrow release callback.
   */
  public void detach() {
    if (closed.compareAndSet(false, true)) {
      try {
        stream.detach();
      } finally {
        holder.release();
      }
    }
  }

  /**
   * Cancels production if it runs, releases every untaken batch, waits up to the join timeout for
   * production to end, and releases this result's holder token; idempotent. Batches already taken
   * stay valid until closed.
   *
   * @throws io.github.semyonsinchenko.ladybug4j.processor.ExecutionTimeoutException if production
   *     did not end within the join timeout; it then releases its state itself
   */
  @Override
  public void close() {
    if (closed.compareAndSet(false, true)) {
      try {
        stream.close();
      } finally {
        holder.release();
      }
    }
  }
}
