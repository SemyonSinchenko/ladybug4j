package io.github.semyonsinchenko.ladybug4j.storage.spi;

import io.github.semyonsinchenko.ladybug4j.storage.model.IndexMetrics;

/**
 * One worker's state for index lookups on a {@link NodeTableSource}: created by the source with
 * {@link NodeTableSource#newIndexReadContext}, held by the lookup operator, and passed back to
 * every lookup of that source.
 *
 * <p>Lifetime: worker-local; the caller owns it and closes it. A source receives only contexts it
 * created.
 */
public interface IndexProbeContext extends AutoCloseable {

  /** Whether the last secondary lookup stopped at its result cap. */
  boolean truncated();

  /** The accounting of the lookups made through this context. */
  IndexMetrics metrics();

  /** The native bytes the context holds now. */
  long reservedBytes();

  /**
   * Ends one batch window of probes: releases what the window pinned and keeps reusable scratch.
   */
  void endWindow();

  /** Idempotently releases the context's memory. */
  @Override
  void close();
}
