package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;

/**
 * The proof that the stale check, the checkpoint fingerprint validation, and the pending-artifact
 * check ran for one read of an open database file. Obtained only through {@link
 * PageFile#acquireReadSnapshot()}; table scans, degree and count helpers, and index-store open
 * require it, so no storage read can start without fresh checks at acquisition and no read repeats
 * them per call. Readers that build durable state from many reads, such as a lazily rebuilt index,
 * validate the fingerprint again through {@link #requireUnchanged} after their last read; query
 * execution does not.
 *
 * <p>This is a storage-local token, not an MVCC snapshot: the file is read-only and checkpointed,
 * so the token carries only its file identity and acquisition sequence.
 *
 * <p>Lifetime: one read ({@code EXECUTION_GLOBAL}); holds no lease, buffer, or handle.
 */
public final class ReadSnapshot {

  private final PageFile file;
  private final long sequence;
  // Whether this snapshot holds the file's shared record lock (change 131.1, exclusive reads).
  private final boolean locked;
  private final java.util.concurrent.atomic.AtomicBoolean released =
      new java.util.concurrent.atomic.AtomicBoolean();

  ReadSnapshot(PageFile file, long sequence) {
    this(file, sequence, false);
  }

  ReadSnapshot(PageFile file, long sequence, boolean locked) {
    this.file = file;
    this.sequence = sequence;
    this.locked = locked;
  }

  /**
   * Whether this snapshot holds the file's shared record lock: no native writer can open the file
   * while it is held, so the fingerprint, validated once at acquisition, cannot change, and later
   * validations only check that the database was not found stale.
   */
  public boolean exclusive() {
    return locked;
  }

  /**
   * Leaves the shared record lock when this snapshot holds it; idempotent. Called when the read
   * that acquired the snapshot ends.
   */
  public void release() {
    if (locked && released.compareAndSet(false, true)) {
      file.releaseReadLock();
    }
  }

  /** The page file this snapshot was acquired on. */
  public PageFile file() {
    return file;
  }

  /** The acquisition sequence number on its file, starting at one. */
  public long sequence() {
    return sequence;
  }

  /**
   * Validates the checkpoint fingerprint of this snapshot's file; see {@link
   * PageFile#requireUnchanged}.
   *
   * @throws CheckpointFingerprint.DatabaseChangedException when the file changed since open or the
   *     database is stale
   */
  public void requireUnchanged(byte[] headerScratch) {
    if (locked) {
      file.requireNotStale();
      return;
    }
    file.requireUnchanged(headerScratch);
  }

  /** {@link #requireUnchanged(byte[])} with a header page lent from the file's pool. */
  public void requireUnchanged() {
    if (locked) {
      file.requireNotStale();
      return;
    }
    file.requireUnchanged();
  }

  /** Rejects a snapshot acquired on another file; an identity check with no file-system call. */
  void requireFile(PageFile expected, String reader) {
    if (file != expected) {
      throw new FormatException(
          reader + ": read snapshot belongs to " + file.path() + ", not " + expected.path());
    }
  }
}
