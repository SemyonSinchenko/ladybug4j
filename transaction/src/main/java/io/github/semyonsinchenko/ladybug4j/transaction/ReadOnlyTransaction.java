package io.github.semyonsinchenko.ladybug4j.transaction;

import io.github.semyonsinchenko.ladybug4j.storage.PageFile;

/**
 * A read-only transaction over clean committed files: one storage read snapshot, acquired at open
 * and threaded through every scan and lookup of an execution.
 *
 * <p>Native counterpart: a {@code READ_ONLY} {@code Transaction} of {@code
 * src/include/transaction/transaction.h}. Opening runs the storage pending-artifact gate ({@link
 * PageFile#acquireReadSnapshot()}), so a database with a pending WAL or shadow file is refused with
 * {@code LBJ-storage-pending-artifacts} before any task starts; nothing is modified, replayed, or
 * repaired. Commit and rollback keep the write-behavior placeholder.
 *
 * <p>Lifetime: one execution ({@code EXECUTION_GLOBAL}); {@link #close()} releases the snapshot
 * idempotently. The page file is borrowed, never closed here.
 */
public final class ReadOnlyTransaction implements Transaction {

  private final Snapshot snapshot;
  private volatile boolean closed;

  private ReadOnlyTransaction(PageFile file) {
    this.snapshot = new Snapshot(this, file.acquireReadSnapshot());
  }

  /**
   * Opens a read-only transaction over {@code file}.
   *
   * @throws
   *     io.github.semyonsinchenko.ladybug4j.storage.PendingWalArtifacts.PendingArtifactException if
   *     a pending WAL or shadow artifact exists next to the database file
   * @throws io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException if the file is
   *     closed
   */
  public static ReadOnlyTransaction open(PageFile file) {
    if (file == null) {
      throw new IllegalArgumentException("file");
    }
    return new ReadOnlyTransaction(file);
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

  @Override
  public void close() {
    closed = true;
  }

  void requireOpen() {
    if (closed) {
      throw new IllegalStateException("read-only transaction is closed");
    }
  }
}
