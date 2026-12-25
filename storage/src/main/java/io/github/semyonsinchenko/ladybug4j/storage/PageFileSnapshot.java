package io.github.semyonsinchenko.ladybug4j.storage;

import io.github.semyonsinchenko.ladybug4j.common.compat.ser.FormatException;
import io.github.semyonsinchenko.ladybug4j.storage.spi.ReadSnapshot;

/**
 * The native provider's {@link ReadSnapshot}: the proof that the stale check, the checkpoint
 * fingerprint validation, and the pending-artifact check ran for one read of an open database file.
 * Obtained only through {@link PageFile#acquireReadSnapshot()}; table scans, degree and count
 * helpers, and index-store open require it, so no storage read can start without fresh checks at
 * acquisition and no read repeats them per call. Readers that build durable state from many reads,
 * such as a lazily rebuilt index, validate the fingerprint again through {@link #requireUnchanged}
 * after their last read; query execution does not.
 *
 * <p>This is a storage-local token, not an MVCC snapshot: the file is read-only and checkpointed,
 * so the token carries only its file identity and acquisition sequence.
 *
 * <p>Lifetime: one read ({@code EXECUTION_GLOBAL}); holds no lease, buffer, or handle.
 */
public final class PageFileSnapshot implements ReadSnapshot {

  private final PageFile file;
  private final long sequence;
  // Whether this snapshot holds the file's shared record lock (exclusive reads).
  private final boolean locked;
  private final java.util.concurrent.atomic.AtomicBoolean released =
      new java.util.concurrent.atomic.AtomicBoolean();

  PageFileSnapshot(PageFile file, long sequence) {
    this(file, sequence, false);
  }

  PageFileSnapshot(PageFile file, long sequence, boolean locked) {
    this.file = file;
    this.sequence = sequence;
    this.locked = locked;
  }

  /**
   * Whether this snapshot holds the file's shared record lock: no native writer can open the file
   * while it is held, so the fingerprint, validated once at acquisition, cannot change, and later
   * validations only check that the database was not found stale.
   */
  @Override
  public boolean exclusive() {
    return locked;
  }

  /**
   * Leaves the shared record lock when this snapshot holds it; idempotent. Called when the read
   * that acquired the snapshot ends.
   */
  @Override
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
  @Override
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
  @Override
  public void requireUnchanged() {
    if (locked) {
      file.requireNotStale();
      return;
    }
    file.requireUnchanged();
  }

  /**
   * {@code snapshot} as a snapshot of {@code expected}, for a native reader named {@code reader};
   * an identity check with no file-system call.
   *
   * @throws FormatException when {@code snapshot} is another provider's or another file's
   */
  static PageFileSnapshot of(ReadSnapshot snapshot, PageFile expected, String reader) {
    if (!(snapshot instanceof PageFileSnapshot pageFile)) {
      throw new FormatException(
          reader + ": read snapshot " + snapshot + " is not a snapshot of a native database file");
    }
    if (pageFile.file != expected) {
      throw new FormatException(
          reader
              + ": read snapshot belongs to "
              + pageFile.file.location()
              + ", not "
              + expected.location());
    }
    return pageFile;
  }
}
