package io.github.semyonsinchenko.ladybug4j.api;

import io.github.semyonsinchenko.ladybug4j.main.client.ArrowExport;
import io.github.semyonsinchenko.ladybug4j.main.client.ClientErrors;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.apache.arrow.c.ArrowArrayStream;
import org.apache.arrow.c.Data;
import org.apache.arrow.memory.BufferAllocator;
import org.apache.arrow.vector.ipc.ArrowReader;

/**
 * The rows of one query run, read once: as Arrow batches through {@link #arrowReader}, or, in any
 * result format, unit by unit through {@link #nextUnit}. The query runs while the rows are read, so
 * reading at your own pace bounds the memory it holds.
 *
 * <p>Close it when done; a result handed to an {@link ArrowReader} is closed by closing the reader
 * instead. {@link #cancel()} and {@link #close()} may come from any thread.
 */
public final class QueryResult implements AutoCloseable {

  private final io.github.semyonsinchenko.ladybug4j.main.Database database;
  private final io.github.semyonsinchenko.ladybug4j.main.QueryResult engine;
  private final AtomicBoolean handedOff = new AtomicBoolean();

  QueryResult(
      io.github.semyonsinchenko.ladybug4j.main.Database database,
      io.github.semyonsinchenko.ladybug4j.main.QueryResult engine) {
    this.database = database;
    this.engine = engine;
  }

  /** The number of columns. */
  public int columnCount() {
    return engine.columnCount();
  }

  /** The name of column {@code column}, counted from 0. */
  public String columnName(int column) {
    return engine.columnName(column);
  }

  /** The Cypher type of column {@code column}, such as {@code INT64} or {@code STRING[]}. */
  public String columnType(int column) {
    return engine.columnLogicalType(column).toString();
  }

  /**
   * Hands the rows to an Arrow reader allocated from {@code allocator}; each batch shares the
   * engine's buffers without copying them. Call it at most once; the reader then owns the rows, and
   * closing it ends the query.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_STATE} for a second call, a closed
   *     result, a result in another format, or one whose units were taken; the code of a column
   *     type Arrow cannot represent. A failed call closes the result
   */
  public ArrowReader arrowReader(BufferAllocator allocator) {
    if (allocator == null) {
      throw new ClientException(ClientErrorCodes.INVALID_ARGUMENT, "allocator is null");
    }
    if (!handedOff.compareAndSet(false, true)) {
      throw new ClientException(
          ClientErrorCodes.INVALID_STATE, "the result was already handed to a reader");
    }
    try (ArrowArrayStream stream = ArrowArrayStream.allocateNew(allocator)) {
      try {
        ArrowExport.exportStream(engine, database, stream);
      } catch (IllegalStateException closed) {
        throw new ClientException(ClientErrorCodes.INVALID_STATE, closed.getMessage());
      }
      try {
        return Data.importArrayStream(allocator, stream);
      } catch (Throwable importFailure) {
        stream.release();
        throw importFailure;
      }
    } catch (Throwable failure) {
      engine.detach();
      throw ClientErrors.map(failure);
    }
  }

  /**
   * The next unit of rows in the connection's result format, or {@code null} after the last one.
   * You own each unit until you close it; it stays valid after this result, its connection and its
   * database closed.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_STATE} once the result was handed to an
   *     Arrow reader or closed; the query's failure, also on every later call
   */
  public ResultUnit nextUnit() {
    if (handedOff.get()) {
      throw new ClientException(
          ClientErrorCodes.INVALID_STATE, "the result was already handed to a reader");
    }
    try {
      return engine.nextUnit();
    } catch (IllegalStateException state) {
      throw new ClientException(ClientErrorCodes.INVALID_STATE, state.getMessage());
    } catch (Throwable failure) {
      throw ClientErrors.map(failure);
    }
  }

  /** Cancels the query if it still runs, without waiting; rows already read stay valid. */
  public void cancel() {
    engine.cancel();
  }

  /**
   * Cancels the query if it still runs and releases the rows not read yet. Does nothing once the
   * rows were handed to a reader. Idempotent.
   */
  @Override
  public void close() {
    if (handedOff.get()) {
      return;
    }
    try {
      engine.close();
    } catch (Throwable failure) {
      throw ClientErrors.map(failure);
    }
  }
}
