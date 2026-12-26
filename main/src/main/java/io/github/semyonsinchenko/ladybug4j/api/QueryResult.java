package io.github.semyonsinchenko.ladybug4j.api;

import io.github.semyonsinchenko.ladybug4j.main.client.ArrowExport;
import io.github.semyonsinchenko.ladybug4j.main.client.ClientErrors;
import io.github.semyonsinchenko.ladybug4j.processor.spi.ResultUnit;
import java.lang.foreign.MemorySegment;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * The rows of one query run, read once: as an Arrow C stream through {@link #exportArrowStream},
 * or, in any result format, unit by unit through {@link #nextUnit}. The query runs while the rows
 * are read, so reading at your own pace bounds the memory it holds.
 *
 * <p>Close it when done; a result exported as a stream is closed by releasing the stream instead.
 * {@link #cancel()} and {@link #close()} may come from any thread.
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
   * Hands the rows to an Arrow C stream: fills {@code stream}, an {@code ArrowArrayStream} struct
   * you allocated (40 bytes), as the Arrow C stream interface describes. Each batch shares the
   * engine's buffers without copying them. Call it at most once; the stream then owns the rows, and
   * releasing it ends the query.
   *
   * @throws ClientException {@link ClientErrorCodes#INVALID_ARGUMENT} for a struct smaller than 40
   *     bytes; {@link ClientErrorCodes#INVALID_STATE} for a second call, a closed result, a result
   *     in another format, or one whose units were taken; the code of a column type Arrow cannot
   *     represent. A failed call closes the result and leaves {@code stream} untouched
   */
  public void exportArrowStream(MemorySegment stream) {
    if (stream == null || stream.byteSize() < 40) {
      throw new ClientException(
          ClientErrorCodes.INVALID_ARGUMENT, "stream must be an ArrowArrayStream of 40 bytes");
    }
    if (!handedOff.compareAndSet(false, true)) {
      throw new ClientException(
          ClientErrorCodes.INVALID_STATE, "the result was already handed to a stream");
    }
    try {
      try {
        ArrowExport.exportStream(engine, database, stream);
      } catch (IllegalStateException closed) {
        throw new ClientException(ClientErrorCodes.INVALID_STATE, closed.getMessage());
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
   * @throws ClientException {@link ClientErrorCodes#INVALID_STATE} once the result was handed to a
   *     stream or closed; the query's failure, also on every later call
   */
  public ResultUnit nextUnit() {
    if (handedOff.get()) {
      throw new ClientException(
          ClientErrorCodes.INVALID_STATE, "the result was already handed to a stream");
    }
    try {
      return engine.nextUnit();
    } catch (IllegalStateException state) {
      throw new ClientException(ClientErrorCodes.INVALID_STATE, state.getMessage());
    } catch (Throwable failure) {
      throw ClientErrors.map(failure);
    }
  }

  /**
   * Whether every row was handed out and the query ended without failure, so {@link #nextUnit()}
   * would return {@code null} at once. Never waits; {@code false} while rows may still come.
   */
  public boolean isExhausted() {
    return engine.exhausted();
  }

  /** Cancels the query if it still runs, without waiting; rows already read stay valid. */
  public void cancel() {
    engine.cancel();
  }

  /**
   * Cancels the query if it still runs and releases the rows not read yet. Does nothing once the
   * rows were handed to a stream. Idempotent.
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
