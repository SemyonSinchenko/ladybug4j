package io.github.semyonsinchenko.ladybug4j.processor.spi;

/**
 * Bytes reserved under a result's memory by {@link ResultContext#lease}.
 *
 * <p>Threading: may be closed from any thread; close never waits.
 */
public interface ResultLease extends AutoCloseable {

  /** The reserved bytes. */
  long bytes();

  /** Returns the bytes and the lease's hold on the result's memory; idempotent. */
  @Override
  void close();
}
