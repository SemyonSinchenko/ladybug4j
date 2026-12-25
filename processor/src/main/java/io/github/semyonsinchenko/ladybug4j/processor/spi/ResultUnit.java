package io.github.semyonsinchenko.ladybug4j.processor.spi;

/**
 * One handed-over unit of a result format's output, such as one Arrow result batch.
 *
 * <p>Lifetime: owned by the result's consumer from the moment the stream hands it out, and valid
 * after the stream, the connection and the database closed, until {@link #close()}. Units the
 * consumer never took are closed by the stream. Close may run on any thread and must not wait.
 */
public interface ResultUnit extends AutoCloseable {

  /** The rows in the unit. */
  int rowCount();

  /** Releases the unit's memory; idempotent. */
  @Override
  void close();
}
