package io.github.semyonsinchenko.ladybug4j.storage.transaction;

import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;

/**
 * The read view of one read-only transaction over clean committed files: the storage {@link
 * ReadSnapshot} token every scan, count, and index lookup of the execution requires. Visibility is
 * the committed-only selection of the storage layer; there are no uncommitted versions.
 *
 * <p>Native counterpart: the snapshot part of {@code src/include/transaction/transaction.h} (the
 * start timestamp a read transaction scans at).
 *
 * <p>Lifetime: valid while its transaction is open; shared by every worker of the execution ({@code
 * EXECUTION_GLOBAL}). It owns nothing.
 */
public final class Snapshot {

  private final ReadOnlyTransaction transaction;
  private final ReadSnapshot storage;

  Snapshot(ReadOnlyTransaction transaction, ReadSnapshot storage) {
    this.transaction = transaction;
    this.storage = storage;
  }

  /**
   * The storage token handed to scans and lookups.
   *
   * @throws IllegalStateException if the owning transaction has closed
   */
  public ReadSnapshot storage() {
    transaction.requireOpen();
    return storage;
  }

  /** The storage snapshot sequence number of the database file (starts at 1). */
  public long sequence() {
    return storage.sequence();
  }
}
