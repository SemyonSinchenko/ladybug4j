package io.github.semyonsinchenko.ladybug4j.storage.transaction;

import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;

/**
 * A read-only transaction over clean committed files: one storage read snapshot, acquired at open
 * and threaded through every scan and lookup of an execution.
 *
 * <p>Native counterpart: a {@code READ_ONLY} {@code Transaction} of {@code
 * src/include/transaction/transaction.h}. Opening runs the storage snapshot gate ({@link
 * PageFile#acquireReadSnapshot()}): a stale database, or one whose file changed since open, is
 * refused with {@code LBJ-storage-database-changed}, and one with a pending WAL or shadow file with
 * {@code LBJ-storage-pending-artifacts}, before any task starts; nothing is modified, replayed, or
 * repaired. Commit and rollback keep the write-behavior placeholder.
 *
 * <p>Lifetime: one execution ({@code EXECUTION_GLOBAL}); {@link #close()} releases the snapshot
 * idempotently. The page file is borrowed, never closed here.
 */
public final class ReadOnlyTransaction implements Transaction {

  private final Snapshot snapshot;
  private volatile boolean closed;

  private ReadOnlyTransaction(ReadSnapshot storage) {
    this.snapshot = new Snapshot(this, storage);
  }

  /**
   * Opens a read-only transaction over one read of a storage provider, which it releases when it
   * closes; for the native provider, {@code PageFile.acquireQuerySnapshot()} ran the stale,
   * fingerprint and pending-artifact checks.
   */
  public static ReadOnlyTransaction open(ReadSnapshot storage) {
    if (storage == null) {
      throw new IllegalArgumentException("storage");
    }
    return new ReadOnlyTransaction(storage);
  }

  @Override
  public Snapshot snapshot() {
    requireOpen();
    return snapshot;
  }

  /** Whether {@link #close()} has run. */
  public boolean isClosed() {
    return closed;
  }

  /** Releases the snapshot, and with it the file's shared read lock under exclusive reads. */
  @Override
  public void close() {
    if (closed) {
      return;
    }
    // Release before closing: the snapshot's accessor requires an open transaction.
    ReadSnapshot storage = snapshot.storage();
    closed = true;
    storage.release();
  }

  void requireOpen() {
    if (closed) {
      throw new IllegalStateException("read-only transaction is closed");
    }
  }
}
